import os
import math
import time
import asyncio
from telethon.network import MTProtoSender
from telethon.tl.functions.upload import (
    GetFileRequest,
    SaveFilePartRequest,
    SaveBigFilePartRequest
)
from telethon.tl.types import (
    Document,
    InputDocumentFileLocation,
    InputFile,
    InputFileBig
)
from telethon.tl.types.upload import FileCdnRedirect
from telethon.errors import FloodWaitError, FileReferenceExpiredError, FileMigrateError

# Reusable connection pool per (client_id, dc_id) -> {"senders": [...], "ts": float}
_SENDER_POOL = {}
_POOL_TTL = 120


async def _close_senders(senders):
    for s in senders:
        try:
            await s.disconnect()
        except Exception:
            pass


async def _discard_pool(client, dc_id):
    key = (id(client), dc_id)
    entry = _SENDER_POOL.pop(key, None)
    if entry:
        await _close_senders(entry["senders"])


async def _get_parallel_senders(client, dc_id, count):
    key = (id(client), dc_id)
    now = time.time()
    entry = _SENDER_POOL.get(key)

    if entry and (now - entry["ts"] < _POOL_TTL):
        alive = [s for s in entry["senders"] if s.is_connected()]
        if len(alive) >= count:
            entry["ts"] = now
            return alive[:count]
        await _discard_pool(client, dc_id)

    dc = await client._get_dc(dc_id)
    senders = []
    try:
        if dc_id != client.session.dc_id:
            first_sender = await client._create_exported_sender(dc_id)
            senders.append(first_sender)
            auth_key = first_sender.auth_key
        else:
            auth_key = client.session.auth_key

        async def _connect_one():
            sender = MTProtoSender(auth_key, loggers=client._log)
            conn = client._connection(
                dc.ip_address,
                dc.port,
                dc.id,
                loggers=client._log,
                proxy=client._proxy,
                local_addr=client._local_addr
            )
            await sender.connect(conn)
            return sender

        needed = count - len(senders)
        if needed > 0:
            extra = await asyncio.gather(*[_connect_one() for _ in range(needed)])
            senders.extend(extra)

        _SENDER_POOL[key] = {"senders": senders, "ts": time.time()}
        return senders
    except Exception:
        await _close_senders(senders)
        raise


async def _fallback_download(client, location, out, progress_callback=None):
    out.seek(0)
    out.truncate(0)
    size = getattr(location, "size", 0) or 0
    downloaded = 0
    async for chunk in client.iter_download(location, request_size=512 * 1024):
        out.write(chunk)
        downloaded += len(chunk)
        if progress_callback:
            res = progress_callback(downloaded, size)
            if asyncio.iscoroutine(res):
                await res
    return out


async def download_file(client, location, out, progress_callback=None):
    size = getattr(location, "size", 0) or 0
    dc_id = getattr(location, "dc_id", None)

    if not isinstance(location, Document) or not dc_id or size < 1024 * 1024:
        return await _fallback_download(client, location, out, progress_callback)

    input_loc = InputDocumentFileLocation(
        id=location.id,
        access_hash=location.access_hash,
        file_reference=location.file_reference,
        thumb_size=""
    )

    # Telegram max allowed chunk for GetFileRequest = 1 MB (1048576 bytes)
    part_size = 1024 * 1024
    part_count = math.ceil(size / part_size)
    conn_count = min(part_count, 4 if size < 10 * 1024 * 1024 else 8)
    pipeline_per_conn = 2 if part_count > conn_count else 1

    try:
        senders = await _get_parallel_senders(client, dc_id, conn_count)
        next_part = 0
        downloaded = 0

        async def worker(sender):
            nonlocal next_part, downloaded
            while True:
                if next_part >= part_count:
                    break
                part_idx = next_part
                next_part += 1
                offset = part_idx * part_size

                retries = 0
                while True:
                    try:
                        res = await sender.send(
                            GetFileRequest(
                                location=input_loc,
                                offset=offset,
                                limit=part_size
                            )
                        )
                        if isinstance(res, FileCdnRedirect):
                            raise RuntimeError("CDN redirect")
                        data = res.bytes
                        if data:
                            out.seek(offset)
                            out.write(data)
                            downloaded += len(data)
                            if progress_callback:
                                cb_res = progress_callback(min(downloaded, size), size)
                                if asyncio.iscoroutine(cb_res):
                                    await cb_res
                        break
                    except FloodWaitError as fw:
                        await asyncio.sleep(fw.seconds + 2)
                    except (FileReferenceExpiredError, FileMigrateError, asyncio.CancelledError):
                        raise
                    except Exception:
                        retries += 1
                        if retries >= 3:
                            raise
                        await asyncio.sleep(1.5)

        tasks = [
            asyncio.create_task(worker(s))
            for s in senders
            for _ in range(pipeline_per_conn)
        ]
        try:
            await asyncio.gather(*tasks)
        except BaseException:
            for t in tasks:
                if not t.done():
                    t.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
            raise

        out.seek(0, os.SEEK_END)
        return out

    except (FileReferenceExpiredError, asyncio.CancelledError):
        raise
    except Exception:
        await _discard_pool(client, dc_id)
        return await _fallback_download(client, location, out, progress_callback)


async def upload_file(client, file, name=None, progress_callback=None):
    file.seek(0, os.SEEK_END)
    file_size = file.tell()
    file.seek(0)

    file_name = name or os.path.basename(getattr(file, "name", "file.mp4"))
    # Telegram max allowed chunk for SaveBigFilePartRequest = 512 KB
    part_size = 512 * 1024
    part_count = max(1, math.ceil(file_size / part_size))
    is_big = file_size > 10 * 1024 * 1024
    file_id = int.from_bytes(os.urandom(8), "big", signed=True)

    if file_size < 2 * 1024 * 1024:
        uploaded = 0
        for idx in range(part_count):
            chunk = file.read(part_size)
            if not chunk:
                break
            if is_big:
                await client(SaveBigFilePartRequest(file_id, idx, part_count, chunk))
            else:
                await client(SaveFilePartRequest(file_id, idx, chunk))
            uploaded += len(chunk)
            if progress_callback:
                cb_res = progress_callback(min(uploaded, file_size), file_size)
                if asyncio.iscoroutine(cb_res):
                    await cb_res
        return InputFileBig(file_id, part_count, file_name) if is_big else InputFile(file_id, part_count, file_name, "")

    dc_id = client.session.dc_id
    conn_count = min(part_count, 6)
    pipeline_per_conn = 2 if part_count > conn_count else 1

    try:
        senders = await _get_parallel_senders(client, dc_id, conn_count)
        next_part = 0
        uploaded = 0

        async def worker(sender):
            nonlocal next_part, uploaded
            while True:
                if next_part >= part_count:
                    break
                part_idx = next_part
                next_part += 1

                file.seek(part_idx * part_size)
                chunk = file.read(part_size)
                if not chunk:
                    break

                retries = 0
                while True:
                    try:
                        if is_big:
                            await sender.send(SaveBigFilePartRequest(file_id, part_idx, part_count, chunk))
                        else:
                            await sender.send(SaveFilePartRequest(file_id, part_idx, chunk))
                        uploaded += len(chunk)
                        if progress_callback:
                            cb_res = progress_callback(min(uploaded, file_size), file_size)
                            if asyncio.iscoroutine(cb_res):
                                await cb_res
                        break
                    except FloodWaitError as fw:
                        await asyncio.sleep(fw.seconds + 2)
                    except asyncio.CancelledError:
                        raise
                    except Exception:
                        retries += 1
                        if retries >= 3:
                            raise
                        await asyncio.sleep(1.5)

        tasks = [
            asyncio.create_task(worker(s))
            for s in senders
            for _ in range(pipeline_per_conn)
        ]
        try:
            await asyncio.gather(*tasks)
        except BaseException:
            for t in tasks:
                if not t.done():
                    t.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
            raise

        return InputFileBig(file_id, part_count, file_name) if is_big else InputFile(file_id, part_count, file_name, "")
    except asyncio.CancelledError:
        raise
    except Exception:
        await _discard_pool(client, dc_id)
        raise
