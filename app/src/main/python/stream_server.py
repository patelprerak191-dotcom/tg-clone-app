import asyncio
import io
import secrets
import urllib.parse
from collections import OrderedDict

from utils import get_flood_wait_seconds

STREAM_BLOCK_SIZE = 512 * 1024  # 512 KB aligned to 4096 bytes


class AuthenticatedLocalStreamServer:
    def __init__(self, get_client_fn, log_fn):
        self.get_client_fn = get_client_fn
        self.log_fn = log_fn
        self.auth_token = secrets.token_hex(32)
        self.port = 0
        self._server = None
        self.doc_cache = OrderedDict()
        self.thumb_cache = OrderedDict()
        self.block_cache = OrderedDict()
        self.inflight_locks = {}

    def _is_authorized(self, headers: dict, qs: dict) -> bool:
        host = headers.get("host", "").split(":")[0].strip().lower()
        if host not in ("127.0.0.1", "localhost"):
            return False
        provided = headers.get("x-stream-token", "").strip()
        if not provided:
            provided = (qs.get("token") or [""])[0].strip()
        return bool(provided) and secrets.compare_digest(provided, self.auth_token)

    async def _fetch_aligned_block(self, cli, resolved_acc, chat_id, msg_id, doc, block_idx):
        bkey = (resolved_acc, chat_id, msg_id, block_idx)
        cached = self.block_cache.get(bkey)
        if cached is not None:
            self.block_cache.move_to_end(bkey)
            return cached

        lock = self.inflight_locks.get(bkey)
        if lock is None:
            lock = asyncio.Lock()
            self.inflight_locks[bkey] = lock

        async with lock:
            cached2 = self.block_cache.get(bkey)
            if cached2 is not None:
                self.block_cache.move_to_end(bkey)
                return cached2

            total_size = int(getattr(doc, "size", 0) or 0)
            offset = block_idx * STREAM_BLOCK_SIZE
            if offset >= total_size:
                return b""
            want_len = min(STREAM_BLOCK_SIZE, total_size - offset)

            buf = bytearray()
            retries = 0
            while len(buf) < want_len and retries < 3:
                cur_off = offset + len(buf)
                aligned_off = (cur_off // 4096) * 4096
                trim_head = cur_off - aligned_off
                rem_len = want_len - len(buf) + trim_head
                aligned_lim = ((rem_len + 4095) // 4096) * 4096
                try:
                    got_any = False
                    async for chunk in cli.iter_download(
                        doc,
                        offset=aligned_off,
                        limit=aligned_lim,
                        request_size=STREAM_BLOCK_SIZE,
                    ):
                        if not chunk:
                            break
                        got_any = True
                        if trim_head > 0:
                            chunk = chunk[trim_head:]
                            trim_head = 0
                        need = want_len - len(buf)
                        if need <= 0:
                            break
                        buf.extend(chunk[:need])
                        if len(buf) >= want_len:
                            break
                    if not got_any:
                        retries += 1
                        await asyncio.sleep(0.3)
                except Exception as e:
                    wait_s = get_flood_wait_seconds(e)
                    if wait_s is not None:
                        await asyncio.sleep(min(wait_s + 1, 15))
                    else:
                        retries += 1
                        await asyncio.sleep(0.3)

            data = bytes(buf)
            if data:
                self.block_cache[bkey] = data
                while len(self.block_cache) > 64:
                    self.block_cache.popitem(last=False)
            self.inflight_locks.pop(bkey, None)
            return data

    async def _prefetch_blocks(self, cli, resolved_acc, chat_id, msg_id, doc, start_block, count=2):
        total_size = int(getattr(doc, "size", 0) or 0)
        max_block = (total_size - 1) // STREAM_BLOCK_SIZE
        for b in range(start_block, min(max_block + 1, start_block + count)):
            bkey = (resolved_acc, chat_id, msg_id, b)
            if bkey not in self.block_cache and bkey not in self.inflight_locks:
                try:
                    await self._fetch_aligned_block(cli, resolved_acc, chat_id, msg_id, doc, b)
                except Exception:
                    break

    async def _handle_client(self, reader, writer):
        try:
            req_line = await asyncio.wait_for(reader.readline(), timeout=10)
            if not req_line:
                return
            parts = req_line.decode("utf-8", errors="ignore").strip().split()
            if len(parts) < 2:
                return
            method, raw_target = parts[0].upper(), parts[1]

            headers = {}
            while True:
                hline = await asyncio.wait_for(reader.readline(), timeout=10)
                if not hline or hline in (b"\r\n", b"\n"):
                    break
                dec = hline.decode("utf-8", errors="ignore").strip()
                if ":" in dec:
                    k, v = dec.split(":", 1)
                    headers[k.strip().lower()] = v.strip()

            parsed = urllib.parse.urlparse(raw_target)
            qs = urllib.parse.parse_qs(parsed.query)

            # P0 1.5: Strict session token + localhost Host check
            if not self._is_authorized(headers, qs):
                writer.write(b"HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                await writer.drain()
                return

            acc_id = (qs.get("acc_id") or [""])[0]
            chat_id = int((qs.get("chat_id") or ["0"])[0])
            msg_id = int((qs.get("msg_id") or ["0"])[0])
            full_img = (qs.get("full") or ["0"])[0] == "1"

            cli, resolved_acc = await self.get_client_fn(acc_id)
            if not cli:
                writer.write(b"HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                await writer.drain()
                return

            if parsed.path == "/thumb":
                tkey = (resolved_acc, chat_id, msg_id, full_img)
                img_data = self.thumb_cache.get(tkey)
                if img_data is None:
                    msg = await cli.get_messages(chat_id, ids=msg_id)
                    if not msg:
                        writer.write(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                        await writer.drain()
                        return
                    buf = io.BytesIO()
                    if msg.photo and full_img:
                        await cli.download_media(msg, file=buf)
                    else:
                        await cli.download_media(msg, thumb=-1, file=buf)
                    img_data = buf.getvalue()
                    if img_data:
                        self.thumb_cache[tkey] = img_data
                        while len(self.thumb_cache) > 160:
                            self.thumb_cache.popitem(last=False)
                else:
                    self.thumb_cache.move_to_end(tkey)

                if not img_data:
                    writer.write(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                    await writer.drain()
                    return

                hdr = (
                    f"HTTP/1.1 200 OK\r\n"
                    f"Content-Type: image/jpeg\r\n"
                    f"Content-Length: {len(img_data)}\r\n"
                    f"Connection: close\r\n\r\n"
                ).encode("utf-8")
                writer.write(hdr)
                if method != "HEAD":
                    writer.write(img_data)
                await writer.drain()
                return

            if parsed.path != "/stream":
                writer.write(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                await writer.drain()
                return

            ckey = (resolved_acc, chat_id, msg_id)
            doc = self.doc_cache.get(ckey)
            if not doc:
                msg = await cli.get_messages(chat_id, ids=msg_id)
                if not msg or not getattr(msg, "document", None):
                    writer.write(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                    await writer.drain()
                    return
                doc = msg.document
                self.doc_cache[ckey] = doc
                while len(self.doc_cache) > 80:
                    self.doc_cache.popitem(last=False)

            total_size = int(getattr(doc, "size", 0) or 0)
            if total_size <= 0:
                writer.write(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                await writer.drain()
                return

            mime = (getattr(doc, "mime_type", None) or "video/mp4").lower()
            if not mime.startswith("video/"):
                mime = "video/mp4"

            range_hdr = headers.get("range", "")
            start = 0
            end = total_size - 1
            is_partial = False

            if range_hdr.startswith("bytes="):
                is_partial = True
                rng = range_hdr[6:].split(",")[0].strip()
                s_part, e_part = rng.split("-", 1)
                if s_part.strip():
                    start = max(0, int(s_part.strip()))
                if e_part.strip():
                    end = min(total_size - 1, int(e_part.strip()))
                if start > end or start >= total_size:
                    writer.write(
                        f"HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */{total_size}\r\nConnection: close\r\n\r\n".encode("utf-8")
                    )
                    await writer.drain()
                    return

            length = (end - start) + 1
            if is_partial:
                hdr = (
                    f"HTTP/1.1 206 Partial Content\r\n"
                    f"Content-Type: {mime}\r\n"
                    f"Accept-Ranges: bytes\r\n"
                    f"Content-Length: {length}\r\n"
                    f"Content-Range: bytes {start}-{end}/{total_size}\r\n"
                    f"Connection: close\r\n\r\n"
                ).encode("utf-8")
            else:
                hdr = (
                    f"HTTP/1.1 200 OK\r\n"
                    f"Content-Type: {mime}\r\n"
                    f"Accept-Ranges: bytes\r\n"
                    f"Content-Length: {length}\r\n"
                    f"Connection: close\r\n\r\n"
                ).encode("utf-8")

            writer.write(hdr)
            await writer.drain()
            if method == "HEAD":
                return

            cur_pos = start
            while cur_pos <= end:
                blk_idx = cur_pos // STREAM_BLOCK_SIZE
                blk_offset = cur_pos % STREAM_BLOCK_SIZE
                blk_data = await self._fetch_aligned_block(cli, resolved_acc, chat_id, msg_id, doc, blk_idx)
                if not blk_data or blk_offset >= len(blk_data):
                    break
                take_end = min(len(blk_data), blk_offset + (end - cur_pos + 1))
                slice_bytes = blk_data[blk_offset:take_end]
                if not slice_bytes:
                    break
                writer.write(slice_bytes)
                await writer.drain()
                cur_pos += len(slice_bytes)
                if (cur_pos - start) >= STREAM_BLOCK_SIZE:
                    asyncio.create_task(self._prefetch_blocks(cli, resolved_acc, chat_id, msg_id, doc, blk_idx + 1, 2))
        except Exception:
            pass
        finally:
            try:
                writer.close()
            except Exception:
                pass

    async def start(self):
        try:
            self._server = await asyncio.start_server(self._handle_client, "127.0.0.1", 0)
            sock = self._server.sockets[0]
            self.port = int(sock.getsockname()[1])
            async with self._server:
                await self._server.serve_forever()
        except Exception as e:
            self.log_fn(f"Local stream server warning: {e}", "WARN")

    def stop(self):
        if self._server:
            try:
                self._server.close()
            except Exception:
                pass
            self._server = None
