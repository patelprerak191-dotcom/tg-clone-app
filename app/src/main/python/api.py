import asyncio
import json
import os
import re
import threading
import time

from storage import AppStorage
from license import LicenseManager
from telegram_session import SessionManager
from stream_server import AuthenticatedLocalStreamServer
from chat_api import ChatBrowserApi
from clone_worker import CloneEngine
from monitors import MonitorEngine
from external_transfer import ExternalUrlTransfer, is_drm_url
from utils import LINK_PATTERN, apply_caption_rules, make_response


class OTGramEngine:
    def __init__(self):
        self.loop = None
        self.storage = None
        self.license_mgr = None
        self.session_mgr = None
        self.stream_srv = None
        self.chat_api = None
        self.clone_engine = None
        self.monitor_engine = None
        self.ext_transfer = None

        self.status_line = "Initializing..."
        self.progress_pct = 0
        self.progress_detail = ""
        self.state_listener = None

    def set_state_listener(self, listener):
        self.state_listener = listener

    def _notify_ui(self, event_type: str = "state_changed"):
        if self.state_listener:
            try:
                self.state_listener.onEngineEvent(event_type)
            except Exception:
                pass

    def log(self, msg: str, level: str = "INFO"):
        if self.storage:
            formatted = self.storage.add_log(msg, level)
            self.status_line = formatted
        else:
            self.status_line = msg
        self._notify_ui("log")

    def set_progress(self, pct: int, detail: str = ""):
        self.progress_pct = max(0, min(100, int(pct)))
        self.progress_detail = detail
        self._notify_ui("progress")

    def _patch_fast_aes(self):
        try:
            from com.tgclone.app import FastAes
            from telethon.crypto import aes as tg_aes

            tk = b"0123456789abcdef0123456789abcdef"
            ti = b"abcdef0123456789fedcba9876543210"
            tp = b"HelloFastTG12345" * 4
            if bytes(FastAes.encryptIge(tp, tk, ti)) == tg_aes.AES.encrypt_ige(tp, tk, ti):
                tg_aes.AES.encrypt_ige = staticmethod(lambda pt, k, iv: bytes(FastAes.encryptIge(bytes(pt), bytes(k), bytes(iv))))
                tg_aes.AES.decrypt_ige = staticmethod(lambda ct, k, iv: bytes(FastAes.decryptIge(bytes(ct), bytes(k), bytes(iv))))
                self.log("Hardware AES-IGE + Authenticated RAM Pipe Ready", "INFO")
        except Exception:
            pass

    def init(
        self,
        api_id_str: str,
        api_hash: str,
        license_api_url: str,
        license_signing_secret: str,
        device_id: str,
        device_name: str,
        db_path: str,
        temp_dir: str,
        download_dir: str,
    ):
        if self.loop is not None:
            return
        os.makedirs(temp_dir, exist_ok=True)
        os.makedirs(download_dir, exist_ok=True)

        # Migrate legacy JSON filename to SQLite path cleanly
        sqlite_path = db_path if db_path.endswith(".db") else os.path.join(os.path.dirname(db_path), "otgram.db")
        self.storage = AppStorage(sqlite_path)
        self.license_mgr = LicenseManager(self.storage, license_api_url, license_signing_secret, device_id, device_name)
        self.session_mgr = SessionManager(
            self.storage,
            self.license_mgr,
            int(str(api_id_str or "0").strip() or 0),
            api_hash,
            self.log,
            self._notify_ui,
        )
        self.stream_srv = AuthenticatedLocalStreamServer(self.session_mgr.get_client_for_account, self.log)
        self.chat_api = ChatBrowserApi(self.storage, self.session_mgr, self.stream_srv, self.log)
        self.clone_engine = CloneEngine(
            self.storage,
            self.license_mgr,
            self.session_mgr,
            download_dir,
            self.log,
            self.set_progress,
            self._notify_ui,
        )
        self.monitor_engine = MonitorEngine(
            self.storage,
            self.license_mgr,
            self.session_mgr,
            self.clone_engine,
            self.log,
            self._notify_ui,
        )
        self.ext_transfer = ExternalUrlTransfer(
            self.storage,
            self.license_mgr,
            self.session_mgr,
            self.clone_engine,
            temp_dir,
            download_dir,
            self.log,
            self.set_progress,
        )
        self.session_mgr.on_incoming_msg_cb = self.monitor_engine.on_incoming_message
        # Temporarily disabled: diagnose Telegram account connection crashes in the custom AES-IGE patch.
        # self._patch_fast_aes()

        def _bg_loop():
            self.loop = asyncio.new_event_loop()
            asyncio.set_event_loop(self.loop)
            self.loop.create_task(self.stream_srv.start())
            self.loop.create_task(self._startup_sequence())
            self.loop.create_task(self._license_watchdog())
            self.loop.create_task(self.monitor_engine.backfill_loop())
            self.loop.create_task(self.monitor_engine.live_loop())
            self.loop.run_forever()

        t = threading.Thread(target=_bg_loop, daemon=True)
        t.start()
        time.sleep(0.3)

    async def _startup_sequence(self):
        if self.license_mgr.is_licensed():
            ok = await self.session_mgr.connect_active_account()
            if ok:
                asyncio.create_task(self.chat_api.preload_all_accounts_bg())
                # Interrupted tasks remain checkpointed. Resume only after the user presses Resume.

    async def _license_watchdog(self):
        await asyncio.sleep(2.0)
        while True:
            try:
                status, info = await asyncio.to_thread(self.license_mgr.sync_with_server)
                if status == "expired":
                    self.log(f"License expired or revoked: {info}", "WARN")
                    if self.clone_engine.current_task and not self.clone_engine.current_task.done():
                        self.clone_engine.current_task.cancel()
                    self._notify_ui("license_expired")
                elif status == "active":
                    self._notify_ui("license_synced")
            except Exception as e:
                self.log(f"License check warning: {e}", "WARN")
            await asyncio.sleep(300)  # Check every 5 minutes (48h offline grace supported)

    def run_coro(self, coro, timeout: int = 35):
        for _ in range(30):
            if self.loop is not None:
                break
            time.sleep(0.1)
        if self.loop is None:
            raise RuntimeError("Engine starting — please wait 1 second")
        fut = asyncio.run_coroutine_threadsafe(coro, self.loop)
        return fut.result(timeout=timeout)

    def shutdown(self):
        if self.stream_srv:
            self.stream_srv.stop()


ENGINE = OTGramEngine()


def init_engine(*args):
    if len(args) >= 9:
        ENGINE.init(*args[:9])
    elif len(args) == 10:
        # Backward-compatible 10-arg signature (ignores legacy unused admin_secret)
        api_id, api_hash, _unused, lic_url, lic_sig, dev_id, dev_name, db_path, temp_dir, dl_dir = args[:10]
        ENGINE.init(api_id, api_hash, lic_url, lic_sig, dev_id, dev_name, db_path, temp_dir, dl_dir)


def set_state_listener(listener):
    ENGINE.set_state_listener(listener)


def shutdown_engine():
    ENGINE.shutdown()
    return make_response(True, "SHUTDOWN", "Engine stopped")


# ---------------- LICENSE ENDPOINTS (P0 1.1) ----------------
def verify_and_activate_key(key_str: str) -> str:
    try:
        ok, code, msg = ENGINE.license_mgr.activate_token(key_str)
        if ok and ENGINE.loop:
            asyncio.run_coroutine_threadsafe(ENGINE._startup_sequence(), ENGINE.loop)
        return make_response(ok, code, msg, ENGINE.license_mgr.get_license_summary())
    except Exception as e:
        return make_response(False, "ERROR", str(e))


def ui_request_device_reset(token_str: str) -> str:
    try:
        ok, msg = ENGINE.license_mgr.request_device_reset(token_str)
        return make_response(ok, "RESET_REQUESTED" if ok else "ERROR", msg)
    except Exception as e:
        return make_response(False, "ERROR", str(e))


# ---------------- AUTH & MULTI-ACCOUNT ENDPOINTS ----------------
def ui_send_code(phone: str, custom_id_str: str = "", custom_hash_str: str = "") -> str:
    try:
        ok, code, msg, data = ENGINE.run_coro(ENGINE.session_mgr.send_otp(phone, custom_id_str, custom_hash_str), 25)
        return make_response(ok, code, msg, data)
    except Exception as e:
        return make_response(False, "OTP_ERROR", str(e))


def ui_verify_otp(code_str: str) -> str:
    try:
        ok, code, msg, data = ENGINE.run_coro(ENGINE.session_mgr.verify_otp(code_str), 25)
        if ok and not data.get("need_2fa") and ENGINE.loop:
            asyncio.run_coroutine_threadsafe(ENGINE.chat_api.preload_all_accounts_bg(), ENGINE.loop)
        return make_response(ok, code, msg, data)
    except Exception as e:
        return make_response(False, "VERIFY_ERROR", str(e))


def ui_verify_2fa(password: str) -> str:
    try:
        ok, code, msg, data = ENGINE.run_coro(ENGINE.session_mgr.verify_2fa(password), 25)
        if ok and ENGINE.loop:
            asyncio.run_coroutine_threadsafe(ENGINE.chat_api.preload_all_accounts_bg(), ENGINE.loop)
        return make_response(ok, code, msg, data)
    except Exception as e:
        return make_response(False, "2FA_ERROR", str(e))


def ui_switch_account(acc_id: str) -> str:
    if (ENGINE.clone_engine.current_task and not ENGINE.clone_engine.current_task.done()) or ENGINE.monitor_engine.busy:
        return make_response(False, "BUSY", "Pause or stop active transfer first")
    try:
        ENGINE.storage.set_active_account(acc_id)
        ok = ENGINE.run_coro(ENGINE.session_mgr.connect_active_account(), 25)
        return make_response(ok, "SWITCHED" if ok else "ERROR", "Switched active account" if ok else "Could not connect account")
    except Exception as e:
        return make_response(False, "ERROR", str(e))


def ui_set_upload_account(acc_id: str) -> str:
    try:
        ENGINE.storage.set_uploader_account(acc_id)
        cli = ENGINE.run_coro(ENGINE.session_mgr.connect_linked_uploader(), 25)
        ok = cli is not None
        return make_response(ok, "LINKED" if ok else "ERROR", "Linked uploader account" if ok else "Failed to link uploader")
    except Exception as e:
        return make_response(False, "ERROR", str(e))


def ui_clear_upload_account() -> str:
    try:
        ENGINE.storage.set_uploader_account("")
        ENGINE.run_coro(ENGINE.session_mgr.connect_linked_uploader(), 15)
        return make_response(True, "UNLINKED", "Unlinked uploader account")
    except Exception as e:
        return make_response(False, "ERROR", str(e))


def ui_remove_account(acc_id: str) -> str:
    try:
        ok, code, msg = ENGINE.run_coro(ENGINE.session_mgr.logout_account(acc_id), 20)
        return make_response(ok, code, msg)
    except Exception as e:
        return make_response(False, "ERROR", str(e))


# ---------------- BOTS, CAPTION PREVIEW, FILTERS & DUPLICATES ----------------
def ui_set_bot_token(token: str) -> str:
    try:
        ok, code, msg = ENGINE.run_coro(ENGINE.session_mgr.add_bot(token), 25)
        return make_response(ok, code, msg)
    except Exception as e:
        return make_response(False, "BOT_ERROR", str(e))


def ui_remove_bot_token(uname: str) -> str:
    ENGINE.storage.remove_bot(uname.lstrip("@"))
    return make_response(True, "REMOVED", f"Removed @{uname.lstrip('@')}")


def ui_clear_bot_token() -> str:
    ENGINE.storage.clear_bots()
    return make_response(True, "CLEARED", "Cleared all bots")


def ui_set_safe_mode(enabled_str: str) -> str:
    val = str(enabled_str).lower() in ("true", "1", "yes")
    ENGINE.storage.set_setting("safe_mode", val)
    return make_response(True, "UPDATED", "Safe Mode ON" if val else "Turbo Mode ON")


def ui_set_caption_rules(strip_links_s: str, strip_mentions_s: str, find_t: str, replace_t: str, footer_t: str, tpl_t: str = "") -> str:
    rules = {
        "strip_links": str(strip_links_s).lower() in ("true", "1", "yes"),
        "strip_mentions": str(strip_mentions_s).lower() in ("true", "1", "yes"),
        "find_text": str(find_t or ""),
        "replace_text": str(replace_t or ""),
        "footer": str(footer_t or ""),
    }
    ENGINE.storage.set_setting("caption_rules", rules)
    ENGINE.storage.set_setting("filename_template", str(tpl_t or "").strip())
    sample_in = "Check out @SourceChannel https://t.me/example/12 Lecture 01"
    sample_out = apply_caption_rules(sample_in, rules, is_media=True)
    return make_response(True, "SAVED", "Caption & filename rules saved", {"preview_before": sample_in, "preview_after": sample_out})


def ui_set_filters(only_vids_s: str, min_mb_s: str, skip_dups_s: str) -> str:
    try:
        min_mb = max(0.0, float(str(min_mb_s or "0").strip() or 0))
    except Exception:
        min_mb = 0.0
    flt = {
        "only_videos": str(only_vids_s).lower() in ("true", "1", "yes"),
        "min_size_mb": min_mb,
        "skip_duplicates": str(skip_dups_s).lower() in ("true", "1", "yes"),
    }
    ENGINE.storage.set_setting("filters", flt)
    return make_response(True, "SAVED", "Media filters saved")


def ui_clear_duplicate_history(chat_id: str = "") -> str:
    cnt = ENGINE.storage.clear_seen_media(chat_id)
    return make_response(True, "CLEARED", f"Cleared {cnt} duplicate records")


# ---------------- DEST GROUP, CLONE, TASKS & MONITORS ----------------
def ui_get_dialogs() -> str:
    async def _fetch():
        if not await ENGINE.session_mgr.ensure_user_connected():
            raise RuntimeError("Connect Telegram account first")
        chats = []
        seen = set()
        linked = await ENGINE.session_mgr.connect_linked_uploader()
        if linked:
            async for d in linked.iter_dialogs(limit=100):
                if d.is_group or d.is_channel:
                    seen.add(str(d.id))
                    chats.append({"id": str(d.id), "title": f"[Uploader] {d.name or d.id}"})
        async for d in ENGINE.session_mgr.user_client.iter_dialogs(limit=100):
            if (d.is_group or d.is_channel) and str(d.id) not in seen:
                seen.add(str(d.id))
                chats.append({"id": str(d.id), "title": d.name or str(d.id)})
        return {"chats": chats}

    try:
        return make_response(True, "OK", "Loaded", ENGINE.run_coro(_fetch(), 30))
    except Exception as e:
        return make_response(False, "ERROR", str(e), {"chats": []})


def ui_set_dest_group(dest_input: str) -> str:
    raw = (dest_input or "").strip()
    if not raw:
        ENGINE.storage.set_setting("dest_chat", None)
        return make_response(True, "CLEARED", "Auto-Create New Channel mode set")

    async def _set():
        if not await ENGINE.session_mgr.ensure_user_connected():
            raise RuntimeError("Connect Telegram account first")
        linked = await ENGINE.session_mgr.connect_linked_uploader()
        resolver = linked or ENGINE.session_mgr.user_client
        dest_id = None
        dest_topic = None
        m = LINK_PATTERN.search(raw)
        if m:
            dest_id = int(f"-100{m.group(1)}")
            dest_topic = int(m.group(2)) if m.group(2) else None
        elif re.fullmatch(r"-?\d+", raw):
            dest_id = int(raw)
        else:
            clean = raw.replace("https://t.me/", "").replace("http://t.me/", "").strip("/@")
            ent = await resolver.get_entity(clean)
            dest_id = int(f"-100{ent.id}") if (hasattr(ent, "broadcast") or hasattr(ent, "megagroup")) else ent.id
        ent = await resolver.get_entity(dest_id)
        title = getattr(ent, "title", str(dest_id))
        info = {
            "id": dest_id,
            "title": title,
            "topic_id": dest_topic,
            "is_forum": bool(getattr(ent, "forum", False)),
        }
        ENGINE.storage.set_setting("dest_chat", info)
        ENGINE.log(f"Target Group set: {title}", "INFO")
        return info

    try:
        data = ENGINE.run_coro(_set(), 25)
        return make_response(True, "TARGET_SET", f"Target set: {data['title']}", data)
    except Exception as e:
        return make_response(False, "TARGET_ERROR", str(e))


def ui_scan_clone(mode: str, range_mode: str, link: str) -> str:
    try:
        pv = ENGINE.run_coro(ENGINE.clone_engine.scan_clone_preview(mode, range_mode, link), 90)
        return make_response(True, "PREVIEW_READY", f"Ready: {pv['total']} items ({pv['total_mb']} MB, {pv['eta']})", pv)
    except Exception as e:
        return make_response(False, "SCAN_ERROR", str(e))


def ui_confirm_clone() -> str:
    try:
        t = ENGINE.run_coro(ENGINE.clone_engine.start_confirmed_clone(), 60)
        return make_response(True, "CLONE_STARTED", f"Started: {t['title']}", t)
    except Exception as e:
        return make_response(False, "CLONE_ERROR", str(e))


def ui_retry_failed_task(task_id: str) -> str:
    try:
        t = ENGINE.run_coro(ENGINE.clone_engine.retry_failed_task(task_id), 25)
        return make_response(True, "RETRY_STARTED", f"Retrying {t['total_count']} failed items", t)
    except Exception as e:
        return make_response(False, "RETRY_ERROR", str(e))


def ui_task_control(action: str) -> str:
    act = (action or "").strip().lower()
    if act == "pause":
        ENGINE.clone_engine.pause_event.clear()
        return make_response(True, "PAUSED", "Task paused")
    elif act == "resume":
        ENGINE.clone_engine.pause_event.set()
        if ENGINE.loop:
            asyncio.run_coroutine_threadsafe(ENGINE.clone_engine.resume_checkpoint_if_any(), ENGINE.loop)
        return make_response(True, "RESUMED", "Task resumed")
    elif act == "stop":
        ENGINE.clone_engine.pause_event.set()
        if ENGINE.clone_engine.current_task and not ENGINE.clone_engine.current_task.done():
            ENGINE.loop.call_soon_threadsafe(ENGINE.clone_engine.current_task.cancel)
        return make_response(True, "STOPPED", "Task stopped")
    return make_response(False, "INVALID_ACTION", "Unknown action")


def ui_single_to_group(link: str, custom_name: str = "") -> str:
    dest = ENGINE.storage.get_setting("dest_chat")
    if not dest:
        return make_response(False, "NO_TARGET", "Select a Target Group first")

    async def _run():
        if not await ENGINE.session_mgr.ensure_user_connected():
            raise RuntimeError("Connect Telegram account first")
        cid, _, mid = await ENGINE.clone_engine.parse_msg_link(link)
        if not cid or not mid:
            raise ValueError("Invalid message link")
        await ENGINE.clone_engine.transfer_single_message(
            cid, mid, int(dest["id"]), dest.get("topic_id"), bool(ENGINE.storage.list_bots()),
            f"Single #{mid}", check_duplicate=False, custom_name=custom_name
        )

    try:
        ENGINE.run_coro(_run(), 180)
        return make_response(True, "TRANSFERRED", f"Streamed to {dest['title']}")
    except Exception as e:
        return make_response(False, "TRANSFER_ERROR", str(e))


def ui_single_download(link: str, custom_name: str = "") -> str:
    async def _run():
        if not await ENGINE.session_mgr.ensure_user_connected():
            raise RuntimeError("Connect Telegram account first")
        cid, _, mid = await ENGINE.clone_engine.parse_msg_link(link)
        if not cid or not mid:
            raise ValueError("Invalid message link")
        return await ENGINE.clone_engine.save_single_to_phone(cid, mid, custom_name)

    try:
        path = ENGINE.run_coro(_run(), 180)
        return make_response(True, "SAVED", f"Saved: {os.path.basename(path)}", {"path": path})
    except Exception as e:
        return make_response(False, "DOWNLOAD_ERROR", str(e))


def ui_add_monitor(mode: str, range_mode: str, link: str) -> str:
    try:
        mon = ENGINE.run_coro(ENGINE.monitor_engine.add_monitor(mode, range_mode, link), 60)
        return make_response(True, "MONITOR_ADDED", f"24/7 Monitor active: {mon['dest_title']}", mon)
    except Exception as e:
        return make_response(False, "MONITOR_ERROR", str(e))


def ui_cancel_process(process_type: str, process_id: str) -> str:
    kind = (process_type or "").strip().lower()
    pid = (process_id or "").strip()
    if kind == "task":
        task = ENGINE.storage.get_task(pid)
        if not task:
            return make_response(False, "NOT_FOUND", "Task not found")
        if task.get("status") in ("completed", "failed", "cancelled"):
            return make_response(False, "NOT_ACTIVE", "Task is already finished")
        task["status"] = "cancelled"
        ENGINE.storage.upsert_task(task)
        if ENGINE.clone_engine.active_task_id == pid and ENGINE.clone_engine.current_task and not ENGINE.clone_engine.current_task.done():
            ENGINE.clone_engine.pause_event.set()
            ENGINE.loop.call_soon_threadsafe(ENGINE.clone_engine.current_task.cancel)
        ENGINE._notify_ui("task_updated")
        return make_response(True, "CANCELLED", "Task permanently cancelled")
    if kind == "monitor":
        mon = ENGINE.storage.get_monitor(pid)
        if not mon:
            return make_response(False, "NOT_FOUND", "Monitor not found")
        mon["paused"] = True
        ENGINE.storage.delete_monitor(pid)
        ENGINE._notify_ui("monitors_updated")
        return make_response(True, "CANCELLED", "Monitor stopped and removed")
    return make_response(False, "INVALID_TYPE", "Unsupported process type")


def ui_cancel_all_processes() -> str:
    count = 0
    for task in ENGINE.storage.list_tasks(1000):
        if task.get("status") in ("queued", "running", "paused", "stopped"):
            task["status"] = "cancelled"
            ENGINE.storage.upsert_task(task)
            count += 1
    for mon in ENGINE.storage.list_monitors():
        ENGINE.storage.delete_monitor(mon["mkey"])
        count += 1
    active = ENGINE.clone_engine.current_task
    if active and not active.done():
        ENGINE.clone_engine.pause_event.set()
        ENGINE.loop.call_soon_threadsafe(active.cancel)
    ENGINE._notify_ui("processes_cancelled")
    return make_response(True, "CANCELLED_ALL", "Cancelled " + str(count) + " process(es)")

def ui_monitor_control(mkey: str, action: str) -> str:
    mon = ENGINE.storage.get_monitor(mkey)
    if not mon:
        return make_response(False, "NOT_FOUND", "Monitor not found")
    act = (action or "").strip().lower()
    if act == "pause":
        mon["paused"] = True
        ENGINE.storage.upsert_monitor(mon)
    elif act == "resume":
        mon["paused"] = False
        ENGINE.storage.upsert_monitor(mon)
    elif act == "stop":
        ENGINE.storage.delete_monitor(mkey)
    return make_response(True, "UPDATED", f"Monitor {act}d")


# ---------------- IN-APP CHATS & STREAMER ENDPOINTS ----------------
def ui_chat_get_dialogs(acc_id: str = "", filter_type: str = "all", search_q: str = "", use_cache_only: str = "false") -> str:
    try:
        cache_only = str(use_cache_only).lower() in ("true", "1", "yes")
        data = ENGINE.run_coro(ENGINE.chat_api.get_dialogs(acc_id, filter_type, search_q, cache_only), 45)
        return make_response(True, "OK", "Loaded chats", data)
    except Exception as e:
        return make_response(False, "CHAT_LIST_ERROR", str(e), {"chats": []})


def ui_chat_get_messages(acc_id: str, chat_id: str, offset_id: int = 0, topic_id: int = 0, media_filter: str = "all", search_q: str = "", limit: int = 40) -> str:
    try:
        data = ENGINE.run_coro(ENGINE.chat_api.get_messages(acc_id, chat_id, offset_id, topic_id, media_filter, search_q, limit), 40)
        return make_response(True, "OK", "Loaded messages", data)
    except Exception as e:
        return make_response(False, "CHAT_MSGS_ERROR", str(e), {"messages": []})


def ui_chat_send_text(acc_id: str, chat_id: str, text: str, reply_to_id: int = 0) -> str:
    try:
        ENGINE.run_coro(ENGINE.chat_api.send_text(acc_id, chat_id, text, reply_to_id), 20)
        return make_response(True, "SENT", "Message sent")
    except Exception as e:
        return make_response(False, "SEND_ERROR", str(e))


def ui_chat_send_file(acc_id: str, chat_id: str, file_path: str, caption: str = "", reply_to_id: int = 0) -> str:
    try:
        cb = ENGINE.clone_engine._make_progress_cb(f"Uploading {os.path.basename(file_path)}")
        ENGINE.run_coro(ENGINE.chat_api.send_file(acc_id, chat_id, file_path, caption, reply_to_id, cb), 180)
        return make_response(True, "FILE_SENT", "Attachment sent")
    except Exception as e:
        return make_response(False, "UPLOAD_ERROR", str(e))


def ui_chat_msg_action(acc_id: str, chat_id: str, msg_id: int, action: str, extra_arg: str = "") -> str:
    try:
        msg = ENGINE.run_coro(ENGINE.chat_api.msg_action(acc_id, chat_id, msg_id, action, extra_arg), 25)
        return make_response(True, "ACTION_OK", msg)
    except Exception as e:
        return make_response(False, "ACTION_ERROR", str(e))


def ui_chat_transfer_msg(acc_id: str, chat_id: str, msg_id: int, mode: str = "telegram", custom_name: str = "") -> str:
    async def _run():
        cli, _ = await ENGINE.session_mgr.get_client_for_account(acc_id)
        if not cli:
            raise RuntimeError("Account not connected")
        cid = int(str(chat_id).strip())
        mid = int(msg_id)
        if (mode or "telegram").strip().lower() == "phone":
            return await ENGINE.clone_engine.save_single_to_phone(cid, mid, custom_name, src_client=cli)
        dest = ENGINE.storage.get_setting("dest_chat")
        if not dest:
            raise RuntimeError("Select a Target Group first")
        await ENGINE.clone_engine.transfer_single_message(
            cid, mid, int(dest["id"]), dest.get("topic_id"), bool(ENGINE.storage.list_bots()),
            f"Chat #{mid}", check_duplicate=False, custom_name=custom_name, src_client=cli
        )
        return dest["title"]

    try:
        res = ENGINE.run_coro(_run(), 180)
        return make_response(True, "DONE", f"Completed: {res}")
    except Exception as e:
        return make_response(False, "TRANSFER_ERROR", str(e))


def ui_save_playback_pos(media_key: str, pos_ms: int, dur_ms: int) -> str:
    ENGINE.storage.save_playback_pos(media_key, pos_ms, dur_ms)
    return make_response(True, "SAVED", "Playback position saved")


# ---------------- EXTERNAL URL TRANSFER ----------------
def ui_transfer_external_url(url: str, custom_name: str = "", mode: str = "telegram", headers_json: str = "") -> str:
    if is_drm_url(url):
        return make_response(False, "DRM_PROTECTED", "DRM-protected streams (.tsc/DRM) cannot be downloaded")
    try:
        ENGINE.run_coro(ENGINE.ext_transfer.transfer_url(url, custom_name, mode, headers_json), 180)
        return make_response(True, "TRANSFERRED", "External media transfer complete")
    except Exception as e:
        return make_response(False, "EXTERNAL_ERROR", str(e))


# ---------------- BACKUP EXPORT / IMPORT (For Kotlin AES-GCM Encryption) ----------------
def ui_export_backup() -> str:
    payload = {
        "schema_version": 2,
        "bots": ENGINE.storage.list_bots(),
        "caption_rules": ENGINE.storage.get_setting("caption_rules", {}),
        "filename_template": ENGINE.storage.get_setting("filename_template", ""),
        "filters": ENGINE.storage.get_setting("filters", {}),
        "safe_mode": bool(ENGINE.storage.get_setting("safe_mode", True)),
        "dest_chat": ENGINE.storage.get_setting("dest_chat"),
        "monitors": ENGINE.storage.list_monitors(),
    }
    return make_response(True, "EXPORTED", "Backup prepared", {"backup_json": json.dumps(payload, ensure_ascii=False)})


def ui_import_backup(raw_json: str) -> str:
    try:
        data = json.loads((raw_json or "").strip())
        if not isinstance(data, dict) or int(data.get("schema_version", 0)) < 1:
            return make_response(False, "INVALID_SCHEMA", "Invalid backup file format")
        for b in data.get("bots") or []:
            if b.get("username") and b.get("token"):
                ENGINE.storage.upsert_bot(b["username"], b["token"], b.get("session", ""))
        if isinstance(data.get("caption_rules"), dict):
            ENGINE.storage.set_setting("caption_rules", data["caption_rules"])
        if isinstance(data.get("filters"), dict):
            ENGINE.storage.set_setting("filters", data["filters"])
        if "filename_template" in data:
            ENGINE.storage.set_setting("filename_template", str(data["filename_template"] or ""))
        if "safe_mode" in data:
            ENGINE.storage.set_setting("safe_mode", bool(data["safe_mode"]))
        if "dest_chat" in data:
            ENGINE.storage.set_setting("dest_chat", data["dest_chat"])
        for m in data.get("monitors") or []:
            if m.get("mkey") and m.get("source_id") and m.get("dest_id"):
                ENGINE.storage.upsert_monitor(m)
        ENGINE.log("Backup restored successfully", "INFO")
        return make_response(True, "RESTORED", "Settings and monitors restored")
    except Exception as e:
        return make_response(False, "RESTORE_ERROR", str(e))


# ---------------- UNIFIED UI STATE ----------------
def ui_get_state(log_level: str = "ALL") -> str:
    lic = ENGINE.license_mgr.get_license_summary()
    accs = ENGINE.storage.list_accounts()
    active_acc = ENGINE.storage.get_active_account()
    up_acc = ENGINE.storage.get_uploader_account()
    dest = ENGINE.storage.get_setting("dest_chat")
    bots = ENGINE.storage.list_bots()
    mons = ENGINE.storage.list_monitors()
    tasks = ENGINE.storage.list_tasks(15)
    today = ENGINE.storage.get_today_stats()
    aid, ahash = ENGINE.session_mgr.get_effective_api()

    data = {
        "licensed": lic["licensed"],
        "license": lic,
        "has_api": bool(aid and ahash),
        "logged_in": bool(active_acc),
        "status": ENGINE.status_line,
        "progress_pct": ENGINE.progress_pct,
        "progress_detail": ENGINE.progress_detail,
        "stream_port": ENGINE.stream_srv.port if ENGINE.stream_srv else 0,
        "stream_token": ENGINE.stream_srv.auth_token if ENGINE.stream_srv else "",
        "dest_chat": dest,
        "accounts": [
            {
                "id": a["id"],
                "name": a["name"],
                "phone": a["phone"],
                "active": bool(a["is_active"]),
                "is_uploader": bool(a["is_uploader"]),
            }
            for a in accs
        ],
        "cross_link": {
            "active": bool(active_acc and up_acc),
            "reader": active_acc["name"] if active_acc else "",
            "uploader": up_acc["name"] if up_acc else "",
        },
        "bots": [b["username"] for b in bots],
        "safe_mode": bool(ENGINE.storage.get_setting("safe_mode", True)),
        "caption_rules": ENGINE.storage.get_setting("caption_rules", {}),
        "filename_template": ENGINE.storage.get_setting("filename_template", ""),
        "filters": ENGINE.storage.get_setting("filters", {}),
        "seen_count": ENGINE.storage.count_seen_media(),
        "monitors": mons,
        "tasks": tasks,
        "running": bool(ENGINE.clone_engine.current_task and not ENGINE.clone_engine.current_task.done()),
        "today_stats": {
            "files_count": today["files_count"],
            "total_mb": round(today["bytes_total"] / (1024 * 1024), 1),
            "active_monitors": len([m for m in mons if not m["paused"]]),
        },
        "logs": "\n".join(ENGINE.storage.get_logs(50, log_level)),
    }
    return make_response(True, "OK", "State synced", data)
