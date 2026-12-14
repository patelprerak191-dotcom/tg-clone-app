import asyncio
import json
import os
from send_safety import safe_send
import re
import time
import urllib.parse
import urllib.request

from telethon.tl.types import DocumentAttributeVideo, DocumentAttributeFilename
from FastTelethon import upload_file, stream_from_async_chunks
from utils import apply_caption_rules, sanitize_filename


def is_drm_url(url: str) -> bool:
    low = (url or "").strip().lower()
    clean = low.split("?", 1)[0]
    return (
        clean.endswith(".tsc")
        or clean.endswith(".mpd")
        or ".tsc?" in low
        or "hls-drm" in low
        or "widevine" in low
        or "fairplay" in low
        or "skd://" in low
    )


def build_http_headers(headers_json: str = "") -> dict:
    headers = {
        "User-Agent": "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36",
        "Accept": "*/*",
    }
    if headers_json:
        try:
            extra = json.loads(headers_json)
            if isinstance(extra, dict):
                for k, v in extra.items():
                    if k and v:
                        headers[str(k)] = str(v)
        except Exception:
            pass
    return headers


class ExternalUrlTransfer:
    def __init__(self, storage, license_mgr, session_mgr, clone_engine, temp_dir: str, download_dir: str, log_fn, progress_fn):
        self.storage = storage
        self.license_mgr = license_mgr
        self.session_mgr = session_mgr
        self.clone_engine = clone_engine
        self.temp_dir = temp_dir
        self.download_dir = download_dir
        self.log_fn = log_fn
        self.progress_fn = progress_fn

    async def transfer_url(self, url: str, custom_name: str = "", mode: str = "telegram", headers_json: str = ""):
        clean_url = (url or "").strip()
        if is_drm_url(clean_url):
            raise PermissionError("DRM-protected streams (.tsc / Widevine / FairPlay) are not supported")
        if not clean_url.startswith(("http://", "https://")):
            raise ValueError("Enter a valid http:// or https:// URL")

        to_tg = (mode or "telegram").strip().lower() == "telegram"
        dest_id = None
        dest_topic = None
        uploader = None
        if to_tg:
            if not await self.session_mgr.ensure_user_connected():
                raise RuntimeError("Connect Telegram account first")
            dest = self.storage.get_setting("dest_chat")
            if not dest:
                raise RuntimeError("Select a Target Group first")
            dest_id = int(dest["id"])
            dest_topic = dest.get("topic_id")
            uploader, _ = await self.session_mgr.pick_next_uploader(dest_id, prefer_bot=bool(self.storage.list_bots()))

        headers = build_http_headers(headers_json)
        parsed_path = urllib.parse.urlparse(clean_url).path
        url_base = os.path.basename(parsed_path) or f"Video_{int(time.time())}.mp4"
        if "." not in url_base:
            url_base += ".mp4"
        final_name = sanitize_filename(custom_name, url_base, ".mp4")

        req = urllib.request.Request(clean_url, headers=headers)
        resp = await asyncio.to_thread(urllib.request.urlopen, req, timeout=25)
        total_size = int(resp.headers.get("Content-Length") or 0)

        if not to_tg:
            os.makedirs(self.download_dir, exist_ok=True)
            out_path = os.path.join(self.download_dir, final_name)
            dl_bytes = 0
            with open(out_path, "wb") as out_f:
                while True:
                    chunk = await asyncio.to_thread(resp.read, 256 * 1024)
                    if not chunk:
                        break
                    out_f.write(chunk)
                    dl_bytes += len(chunk)
                    pct = int((dl_bytes * 100) / total_size) if total_size > 0 else 50
                    self.progress_fn(pct, f"Downloading {final_name} ({dl_bytes / (1024*1024):.1f} MB)")
            resp.close()
            self.progress_fn(100, f"Saved: {final_name}")
            self.log_fn(f"Saved file: {final_name}", "INFO")
            return

        rules = self.storage.get_setting("caption_rules", {}) or {}
        cap = apply_caption_rules(os.path.splitext(final_name)[0], rules, is_media=True)
        attrs = [
            DocumentAttributeVideo(duration=0, w=0, h=0, supports_streaming=True),
            DocumentAttributeFilename(file_name=final_name),
        ]

        if total_size > 0:
            async def _chunks():
                try:
                    while True:
                        if not self.license_mgr.is_licensed():
                            raise asyncio.CancelledError("License expired")
                        chunk = await asyncio.to_thread(resp.read, 512 * 1024)
                        if not chunk:
                            break
                        yield chunk
                finally:
                    try:
                        resp.close()
                    except Exception:
                        pass

            cb = self.clone_engine._make_progress_cb(f"RAM Stream {final_name}")
            up = await stream_from_async_chunks(
                uploader,
                _chunks(),
                total_size,
                final_name,
                progress_callback=cb,
                safe_mode=self.clone_engine.is_safe_mode(),
            )
            await safe_send(uploader, "send_file", dest_id, up, caption=cap, reply_to=dest_topic, supports_streaming=True, attributes=attrs)
            self.storage.record_transfer_stat(total_size)
        else:
            os.makedirs(self.temp_dir, exist_ok=True)
            tmp_path = os.path.join(self.temp_dir, f"ext_{int(time.time())}.mp4")
            try:
                written = 0
                with open(tmp_path, "wb") as out_f:
                    while True:
                        chunk = await asyncio.to_thread(resp.read, 256 * 1024)
                        if not chunk:
                            break
                        out_f.write(chunk)
                        written += len(chunk)
                resp.close()
                with open(tmp_path, "rb") as rf:
                    up = await upload_file(uploader, rf, name=final_name, safe_mode=self.clone_engine.is_safe_mode())
                await safe_send(uploader, "send_file", dest_id, up, caption=cap, reply_to=dest_topic, supports_streaming=True, attributes=attrs)
                self.storage.record_transfer_stat(written)
            finally:
                if os.path.exists(tmp_path):
                    try:
                        os.remove(tmp_path)
                    except Exception:
                        pass

        self.progress_fn(100, f"Streamed: {final_name}")
        self.log_fn(f"External URL transferred: {final_name}", "INFO")
