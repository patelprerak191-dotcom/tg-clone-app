# TG Clone Pro - Engine v2
import io
import os
import re
import json
import time
import random
import asyncio
import threading
import urllib.request
import urllib.parse
import urllib.error
from datetime import datetime, timezone, timedelta
from email.utils import parsedate_to_datetime

from telethon import TelegramClient, events
from telethon.sessions import StringSession
from telethon.tl.functions.channels import (
    CreateChannelRequest,
    ToggleForumRequest,
    GetForumTopicsRequest,
    CreateForumTopicRequest,
    EditAdminRequest
)
from telethon.tl.types import (
    MessageMediaWebPage,
    ChatAdminRights,
    DocumentAttributeVideo,
    DocumentAttributeFilename
)
from telethon.errors import (
    SessionPasswordNeededError,
    PhoneCodeInvalidError,
    PhoneCodeExpiredError,
    PasswordHashInvalidError,
    FloodWaitError
)
from FastTelethon import download_file, upload_file, stream_transfer_file, get_flood_wait_seconds
try:
    from FastTelethon import stream_from_async_chunks
except ImportError:
    async def stream_from_async_chunks(
        ul_client,
        chunk_iter,
        file_size,
        file_name,
        progress_callback=None,
        safe_mode=True,
    ):
        import hashlib
        import inspect
        from telethon import helpers, utils
        from telethon.tl.types import InputFile, InputFileBig
        from FastTelethon import ParallelTransferrer

        max_conn = 3 if safe_mode else 6
        conn = min(max_conn, ParallelTransferrer._get_connection_count(file_size, max_conn))
        part_size_kb = int(utils.get_appropriated_part_size(file_size))
        part_size = part_size_kb * 1024

        file_id = helpers.generate_random_long()
        uploader = ParallelTransferrer(ul_client)
        _, part_count, is_big = await uploader.init_upload(
            file_id, file_size, part_size_kb=part_size_kb, connection_count=conn
        )

        uploaded_bytes = 0
        buffer = bytearray()
        hash_md5 = hashlib.md5()

        try:
            async for chunk in chunk_iter:
                if not chunk:
                    continue
                if not is_big:
                    hash_md5.update(chunk)
                if len(buffer) == 0 and len(chunk) == part_size:
                    await uploader.upload(chunk)
                    uploaded_bytes += len(chunk)
                    if progress_callback:
                        r = progress_callback(uploaded_bytes, file_size)
                        if inspect.isawaitable(r):
                            await r
                else:
                    buffer.extend(chunk)
                    while len(buffer) >= part_size:
                        piece = bytes(buffer[:part_size])
                        del buffer[:part_size]
                        await uploader.upload(piece)
                        uploaded_bytes += len(piece)
                        if progress_callback:
                            r = progress_callback(uploaded_bytes, file_size)
                            if inspect.isawaitable(r):
                                await r

            if len(buffer) > 0:
                rem = bytes(buffer)
                buffer.clear()
                await uploader.upload(rem)
                uploaded_bytes += len(rem)
                if progress_callback:
                    r = progress_callback(uploaded_bytes, file_size)
                    if inspect.isawaitable(r):
                        await r

            await uploader.finish_upload()
        except BaseException:
            try:
                await uploader._cleanup()
            except Exception:
                pass
            raise

        if is_big:
            return InputFileBig(file_id, part_count, file_name)
        return InputFile(file_id, part_count, file_name, hash_md5.hexdigest())

LINK_PATTERN = re.compile(r"https?://t\.me/c/(\d+)/(?:(\d+)/)?(\d+)")
PUBLIC_LINK_PATTERN = re.compile(r"https?://t\.me/([A-Za-z0-9_]+)/(?:(\d+)/)?(\d+)")
MENTION_RE = re.compile(r"@[A-Za-z0-9_]{3,}")
URL_RE = re.compile(r"(?:https?://|t\.me/)\S+", re.IGNORECASE)

BUILTIN_API_ID = 2040
BUILTIN_API_HASH = "b18441a1ff607e10a989891a5462e627"

API_ID = 0
API_HASH = ""
ADMIN_SECRET = "admin1234"
SUPABASE_URL = ""
SUPABASE_KEY = ""
DEVICE_ID = ""
DEVICE_NAME = "Android Device"
DB_PATH = ""
TEMP_DIR = ""
DOWNLOAD_DIR = ""

loop = None
user_client = None
upload_user_client = None   # Linked Account B (Target Uploader ID)
chat_browser_clients = {}   # acc_id_str -> TelegramClient for in-app Chats tab
stream_server_port = 0
stream_doc_cache = {}       # (acc_id, chat_id, msg_id) -> Document
bot_clients = {}       # username_lower -> TelegramClient
bot_rr_index = 0
login_client = None
login_phone = ""
login_hash = ""
qr_login_obj = None
qr_login_task = None
qr_login_status = {"status": "idle", "msg": "QR login not started"}

current_task = None
pause_event = None
monitor_queue = None
monitor_lock = None
monitor_busy = False
last_finish_time = 0
pending_preview = None
server_time_offset = 0.0

status_line = "Initializing..."
progress_pct = 0
progress_detail = ""
logs = []

db = {
    "license": None,
    "session": None,
    "active_account_id": "",
    "upload_account_id": "",
    "accounts": [],
    "custom_api_id": 0,
    "custom_api_hash": "",
    "bot_token": None,
    "bot_session": None,
    "bot_username": None,
    "bot_pool": [],
    "safe_mode": True,
    "dest_chat": None,
    "caption_rules": {
        "strip_links": False,
        "strip_mentions": False,
        "find_text": "",
        "replace_text": "",
        "footer": ""
    },
    "filters": {
        "only_videos": False,
        "min_size_mb": 0,
        "skip_duplicates": True
    },
    "seen_media_ids": [],
    "clone_job": None,
    "monitors": {}
}


def get_effective_api():
    cid = int(db.get("custom_api_id") or 0)
    chash = (db.get("custom_api_hash") or "").strip()
    if cid and chash:
        return cid, chash
    bid = int(API_ID or 0)
    bhash = (API_HASH or "").strip()
    if bid and bhash:
        return bid, bhash
    return BUILTIN_API_ID, BUILTIN_API_HASH


def ui_clear_custom_api():
    db["custom_api_id"] = 0
    db["custom_api_hash"] = ""
    save_db()
    return json.dumps({"ok": True, "msg": "Switched to Direct Number + OTP mode!"})


def set_progress(pct, detail=""):
    global progress_pct, progress_detail
    progress_pct = max(0, min(100, int(pct)))
    progress_detail = detail


def add_log(msg):
    global status_line
    ts = time.strftime("%H:%M:%S")
    status_line = msg
    logs.append(f"[{ts}] {msg}")
    if len(logs) > 100:
        logs.pop(0)


def save_db():
    if not DB_PATH:
        return
    try:
        os.makedirs(os.path.dirname(DB_PATH), exist_ok=True)
        tmp = DB_PATH + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(db, f, ensure_ascii=False, indent=2)
        os.replace(tmp, DB_PATH)
    except Exception as e:
        print(f"DB save error: {e}")


def load_db():
    global db
    if DB_PATH and os.path.exists(DB_PATH):
        try:
            with open(DB_PATH, "r", encoding="utf-8") as f:
                loaded = json.load(f)
                db.update(loaded)
        except Exception as e:
            print(f"DB load error: {e}")

    # Migrate legacy single bot_token into bot_pool seamlessly
    if db.get("bot_token") and not db.get("bot_pool"):
        db["bot_pool"] = [{
            "token": db["bot_token"],
            "session": db.get("bot_session") or "",
            "username": db.get("bot_username") or ""
        }]
    db.setdefault("caption_rules", {
        "strip_links": False,
        "strip_mentions": False,
        "find_text": "",
        "replace_text": "",
        "footer": ""
    })
    db.setdefault("filters", {
        "only_videos": False,
        "min_size_mb": 0,
        "skip_duplicates": True
    })
    db.setdefault("seen_media_ids", [])
    db.setdefault("accounts", [])


def is_safe_mode():
    return bool(db.get("safe_mode", True))


def now_server_ts():
    return time.time() + server_time_offset


# ---------------- SMART CAPTION CLEANER & BRANDING ----------------
def apply_caption_rules(raw_text, is_media=True):
    rules = db.get("caption_rules") or {}
    txt = raw_text or ""

    if rules.get("strip_mentions"):
        txt = MENTION_RE.sub("", txt)
    if rules.get("strip_links"):
        txt = URL_RE.sub("", txt)

    find_t = (rules.get("find_text") or "").strip()
    repl_t = rules.get("replace_text") or ""
    if find_t:
        txt = txt.replace(find_t, repl_t)

    # Clean extra spaces left by stripping mentions/links
    lines = [re.sub(r"[ \t]{2,}", " ", ln).strip() for ln in txt.splitlines()]
    txt = "\n".join([ln for ln in lines if ln != "" or len(lines) <= 1]).strip()

    footer = (rules.get("footer") or "").strip()
    if footer:
        txt = f"{txt}\n\n{footer}".strip() if txt else footer

    max_len = 1020 if is_media else 4090
    if len(txt) > max_len:
        txt = txt[:max_len - 3] + "..."
    return txt


def sanitize_filename(custom_name, fallback_name, default_ext=".mp4"):
    raw = (custom_name or "").strip()
    if not raw:
        return fallback_name
    cleaned = re.sub(r'[\\/:*?"<>|\r\n]+', "_", raw).strip(" .")
    if not cleaned:
        return fallback_name
    base, ext = os.path.splitext(cleaned)
    if ext.lower() in (".mp4", ".mkv", ".mov", ".webm", ".avi", ".m4v", ".pdf", ".zip", ".jpg", ".png", ".mp3", ".m4a"):
        return cleaned
    return f"{cleaned}{default_ext}"


# ---------------- MEDIA FILTERS & DUPLICATE SKIPPER ----------------
def get_media_unique_id(msg):
    if getattr(msg, "document", None) and getattr(msg.document, "id", None):
        return f"doc_{msg.document.id}"
    if getattr(msg, "photo", None) and getattr(msg.photo, "id", None):
        return f"pho_{msg.photo.id}"
    return ""


def is_video_message(msg):
    if getattr(msg, "video", None):
        return True
    ext = (getattr(getattr(msg, "file", None), "ext", None) or "").lower()
    return ext in (".mp4", ".mkv", ".mov", ".webm", ".avi", ".m4v")


def should_skip_message(msg, check_duplicate=True):
    flt = db.get("filters") or {}
    only_vids = bool(flt.get("only_videos", False))
    min_mb = float(flt.get("min_size_mb") or 0)
    skip_dups = bool(flt.get("skip_duplicates", True))

    is_media = bool(msg.media and not isinstance(msg.media, MessageMediaWebPage))

    if only_vids:
        if not is_media or not is_video_message(msg):
            return True, "Filtered (Only Videos ON)"

    if is_media and min_mb > 0:
        sz = int(getattr(getattr(msg, "file", None), "size", 0) or 0)
        if sz > 0 and sz < int(min_mb * 1024 * 1024):
            return True, f"Filtered (< {min_mb:.0f} MB)"

    if check_duplicate and is_media and skip_dups:
        uid = get_media_unique_id(msg)
        if uid and uid in db.get("seen_media_ids", []):
            return True, "Duplicate Skipped"

    return False, ""


def mark_media_seen(msg):
    uid = get_media_unique_id(msg)
    if not uid:
        return
    seen = db.setdefault("seen_media_ids", [])
    if uid not in seen:
        seen.append(uid)
        if len(seen) > 5000:
            del seen[:len(seen) - 5000]


# ---------------- HARDWARE AES ACCELERATOR ----------------
def patch_fast_aes():
    try:
        from com.tgclone.app import FastAes
        from telethon.crypto import aes as tg_aes

        test_key = b"0123456789abcdef0123456789abcdef"
        test_iv = b"abcdef0123456789fedcba9876543210"
        test_pt = b"HelloFastTG12345" * 4

        ref_ct = tg_aes.AES.encrypt_ige(test_pt, test_key, test_iv)
        fast_ct = bytes(FastAes.encryptIge(test_pt, test_key, test_iv))
        fast_pt = bytes(FastAes.decryptIge(fast_ct, test_key, test_iv))

        if fast_ct == ref_ct and fast_pt == test_pt:
            def _run_ige_safe(buf_bytes, key_bytes, iv_bytes, encrypt=True):
                raw = bytes(buf_bytes)
                if not raw:
                    return b""
                rem = len(raw) % 16
                if rem == 0:
                    if encrypt:
                        return bytes(FastAes.encryptIge(raw, bytes(key_bytes), bytes(iv_bytes)))
                    return bytes(FastAes.decryptIge(raw, bytes(key_bytes), bytes(iv_bytes)))
                pad_len = 16 - rem
                padded = raw + (b"\x00" * pad_len)
                if encrypt:
                    out = bytes(FastAes.encryptIge(padded, bytes(key_bytes), bytes(iv_bytes)))
                else:
                    out = bytes(FastAes.decryptIge(padded, bytes(key_bytes), bytes(iv_bytes)))
                return out[:len(raw)]

            def _enc(plain_text, key, iv):
                return _run_ige_safe(plain_text, key, iv, encrypt=True)

            def _dec(cipher_text, key, iv):
                return _run_ige_safe(cipher_text, key, iv, encrypt=False)

            tg_aes.AES.encrypt_ige = staticmethod(_enc)
            tg_aes.AES.decrypt_ige = staticmethod(_dec)
            add_log("⚡ Hardware AES + Live RAM Pipe Ready!")
            return True
    except Exception as e:
        add_log(f"⚠️ FastAES fallback: {e}")
    return False


# ---------------- SUPABASE DEVICE-LOCKED LICENSE SYSTEM ----------------
def _sb_request(method, path, payload=None):
    global server_time_offset
    if not SUPABASE_URL or not SUPABASE_KEY:
        raise RuntimeError("Supabase config missing in APK!")

    url = SUPABASE_URL.rstrip("/") + "/rest/v1/" + path.lstrip("/")
    headers = {
        "apikey": SUPABASE_KEY,
        "Authorization": f"Bearer {SUPABASE_KEY}",
        "Content-Type": "application/json",
        "Prefer": "return=representation"
    }
    data = json.dumps(payload).encode("utf-8") if payload is not None else None
    req = urllib.request.Request(url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=15) as resp:
            date_hdr = resp.headers.get("Date")
            if date_hdr:
                try:
                    srv_dt = parsedate_to_datetime(date_hdr)
                    server_time_offset = srv_dt.timestamp() - time.time()
                except Exception:
                    pass
            raw = resp.read().decode("utf-8")
            return json.loads(raw) if raw.strip() else []
    except urllib.error.HTTPError as e:
        err_body = e.read().decode("utf-8", errors="ignore")
        raise RuntimeError(f"Server Error ({e.code}): {err_body[:120]}")


def _parse_iso_ts(iso_str):
    if not iso_str:
        return 0
    try:
        s = iso_str.replace("Z", "+00:00")
        return int(datetime.fromisoformat(s).timestamp())
    except Exception:
        return 0


def format_remaining_time(expiry_ts):
    if not expiry_ts or expiry_ts <= 0:
        return "♾️ Lifetime Active"
    rem = int(expiry_ts - now_server_ts())
    if rem <= 0:
        return "⏰ Expired"
    days = rem // 86400
    hours = (rem % 86400) // 3600
    mins = (rem % 3600) // 60
    if days > 0:
        return f"⏳ {days}d {hours}h remaining"
    elif hours > 0:
        return f"⏳ {hours}h {mins}m remaining"
    return f"⏳ {mins}m remaining"


async def force_expire_logout(reason):
    global current_task, user_client
    had_license = bool(db.get("license"))
    had_session = bool(db.get("session"))
    db["license"] = None
    db["session"] = None
    db["clone_job"] = None
    for m in db.get("monitors", {}).values():
        m["paused"] = True
    save_db()

    if current_task and not current_task.done():
        current_task.cancel()
        current_task = None

    if user_client:
        try:
            await user_client.disconnect()
        except Exception:
            pass
        user_client = None

    if had_license or had_session:
        add_log(reason)


def _activate_owner_master():
    now_dt = datetime.fromtimestamp(now_server_ts(), tz=timezone.utc)
    owner_tok = f"TG-OWNER-{DEVICE_ID[-6:]}" if DEVICE_ID else "TG-OWNER-MASTER"
    if SUPABASE_URL and SUPABASE_KEY and DEVICE_ID:
        try:
            q_dev = urllib.parse.quote(DEVICE_ID, safe="")
            _sb_request(
                "PATCH",
                f"app_licenses?device_id=eq.{q_dev}",
                {"device_id": None, "device_name": ""}
            )
        except Exception:
            pass
        try:
            q_tok = urllib.parse.quote(owner_tok, safe="")
            existing = _sb_request("GET", f"app_licenses?token=eq.{q_tok}&select=token")
            if existing:
                _sb_request(
                    "PATCH",
                    f"app_licenses?token=eq.{q_tok}",
                    {
                        "duration_hours": 0,
                        "label": "Owner Lifetime",
                        "device_id": DEVICE_ID,
                        "device_name": DEVICE_NAME,
                        "activated_at": now_dt.isoformat(),
                        "expires_at": None,
                        "is_revoked": False
                    }
                )
            else:
                _sb_request(
                    "POST",
                    "app_licenses",
                    {
                        "token": owner_tok,
                        "duration_hours": 0,
                        "label": "Owner Lifetime",
                        "device_id": DEVICE_ID,
                        "device_name": DEVICE_NAME,
                        "activated_at": now_dt.isoformat(),
                        "expires_at": None,
                        "is_revoked": False
                    }
                )
        except Exception:
            pass

    db["license"] = {
        "token": owner_tok,
        "device_id": DEVICE_ID,
        "expiry": 0,
        "label": "Owner Lifetime",
        "owner_master": True
    }
    save_db()
    add_log("👑 Owner Master Activated (♾️ Lifetime)")
    return json.dumps({"ok": True, "msg": "👑 Owner Master Activated! (♾️ Lifetime)"})


def sync_device_license_blocking():
    cur_lic = db.get("license") or {}
    if cur_lic.get("owner_master"):
        return "active", "♾️ Owner Lifetime Active"

    if not SUPABASE_URL or not SUPABASE_KEY or not DEVICE_ID:
        return "offline", ""

    q_dev = urllib.parse.quote(DEVICE_ID, safe="")
    rows = _sb_request("GET", f"app_licenses?device_id=eq.{q_dev}&select=*")
    if not rows:
        if db.get("license"):
            return "expired", "🚫 Token removed or unlocked by Admin. Auto-logged out!"
        return "none", ""

    now_ts = now_server_ts()
    valid_row = None
    last_reason = ""
    for row in rows:
        if row.get("is_revoked"):
            last_reason = "🚫 Admin ne aapka access revoke kar diya hai!"
            continue
        exp_ts = _parse_iso_ts(row.get("expires_at"))
        if exp_ts > 0 and now_ts >= exp_ts:
            last_reason = "⏰ Aapke Token ki time limit khatam ho gayi hai! Auto-logged out."
            continue
        valid_row = row
        break

    if not valid_row:
        return "expired", last_reason or "⏰ Token expired!"

    exp_ts = _parse_iso_ts(valid_row.get("expires_at"))
    db["license"] = {
        "token": valid_row.get("token"),
        "device_id": DEVICE_ID,
        "expiry": exp_ts,
        "label": valid_row.get("label", "")
    }
    save_db()
    return "active", format_remaining_time(exp_ts)


def verify_and_activate_key(key_str):
    raw_in = (key_str or "").strip()
    if not raw_in:
        return json.dumps({"ok": False, "msg": "Token ya Owner Admin Password dalein!"})

    # Direct Owner Master bypass using ADMIN_SECRET (No Supabase browser needed!)
    if ADMIN_SECRET and raw_in == ADMIN_SECRET:
        return _activate_owner_master()

    token = raw_in.upper()
    if not SUPABASE_URL or not SUPABASE_KEY:
        return json.dumps({"ok": False, "msg": "Server config missing! Owner Admin Password use karein."})

    try:
        q_tok = urllib.parse.quote(token, safe="")
        rows = _sb_request("GET", f"app_licenses?token=eq.{q_tok}&select=*")
        if not rows:
            return json.dumps({"ok": False, "msg": "❌ Invalid Token! Admin se sahi token lein."})

        row = rows[0]
        if row.get("is_revoked"):
            return json.dumps({"ok": False, "msg": "🚫 Ye Token block/revoke ho chuka hai!"})

        locked_dev = (row.get("device_id") or "").strip()
        if locked_dev and locked_dev != DEVICE_ID:
            dev_label = row.get("device_name") or "another phone"
            return json.dumps({
                "ok": False,
                "msg": f"🔒 Ye Token pehle se kisi aur device ({dev_label}) par lock hai!"
            })

        now_ts = now_server_ts()
        exp_ts = _parse_iso_ts(row.get("expires_at"))

        if locked_dev == DEVICE_ID:
            if exp_ts > 0 and now_ts >= exp_ts:
                return json.dumps({"ok": False, "msg": "⏰ Ye Token expire ho chuka hai! Naya token lein."})
        else:
            dur_hours = int(row.get("duration_hours") or 0)
            now_dt = datetime.fromtimestamp(now_ts, tz=timezone.utc)
            if dur_hours > 0:
                exp_dt = now_dt + timedelta(hours=dur_hours)
                exp_iso = exp_dt.isoformat()
                exp_ts = int(exp_dt.timestamp())
            else:
                exp_iso = None
                exp_ts = 0

            if DEVICE_ID:
                try:
                    q_dev_clean = urllib.parse.quote(DEVICE_ID, safe="")
                    _sb_request(
                        "PATCH",
                        f"app_licenses?device_id=eq.{q_dev_clean}",
                        {"device_id": None, "device_name": ""}
                    )
                except Exception:
                    pass
            updated = _sb_request(
                "PATCH",
                f"app_licenses?token=eq.{q_tok}&device_id=is.null",
                {
                    "device_id": DEVICE_ID,
                    "device_name": DEVICE_NAME,
                    "activated_at": now_dt.isoformat(),
                    "expires_at": exp_iso
                }
            )
            if not updated:
                return json.dumps({"ok": False, "msg": "🔒 Token abhi kisi aur device ne lock kar liya!"})

        db["license"] = {
            "token": token,
            "device_id": DEVICE_ID,
            "expiry": exp_ts,
            "label": row.get("label", "")
        }
        save_db()
        rem_txt = format_remaining_time(exp_ts)
        add_log(f"✅ Device Locked & Activated ({rem_txt})")
        return json.dumps({"ok": True, "msg": f"✅ Activated! ({rem_txt})"})
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


def is_licensed():
    # oT gram is owner-configured; no device license/token gate.
    return True


async def license_watchdog_worker():
    await asyncio.sleep(1.0)
    while True:
        try:
            lic = db.get("license")
            if lic:
                exp = lic.get("expiry", 0)
                if exp > 0 and now_server_ts() >= exp:
                    await force_expire_logout("⏰ Token time limit khatam! Auto-logged out.")
                    await asyncio.sleep(30)
                    continue

            status, info = await asyncio.to_thread(sync_device_license_blocking)
            if status == "expired":
                await force_expire_logout(info)
            elif status == "active" and not lic:
                add_log(f"🔓 Auto-Verified Device ({info})")
                if db.get("session") and (not user_client or not user_client.is_connected()):
                    await connect_saved_session()
        except Exception:
            pass

        await asyncio.sleep(60)


# ---------------- LINK PARSER ----------------
async def parse_msg_link(link):
    s = (link or "").strip()
    m = LINK_PATTERN.search(s)
    if m:
        chat_id = int(f"-100{m.group(1)}")
        topic_id = int(m.group(2)) if m.group(2) else None
        msg_id = int(m.group(3))
        return chat_id, topic_id, msg_id
    pm = PUBLIC_LINK_PATTERN.search(s)
    if pm and pm.group(1).lower() != "c":
        ent = await user_client.get_entity(pm.group(1))
        chat_id = int(f"-100{ent.id}") if (hasattr(ent, "broadcast") or hasattr(ent, "megagroup")) else ent.id
        topic_id = int(pm.group(2)) if pm.group(2) else None
        msg_id = int(pm.group(3))
        return chat_id, topic_id, msg_id
    return None, None, None


# ---------------- MULTI-BOT UPLOAD POOL & ADMIN VERIFICATION ----------------
async def connect_single_bot_entry(entry):
    tok = (entry.get("token") or "").strip()
    if not tok:
        return None
    aid, ahash = get_effective_api()
    if not aid or not ahash:
        return None
    try:
        sess_str = entry.get("session") or ""
        cli = TelegramClient(StringSession(sess_str), aid, ahash)
        await cli.start(bot_token=tok)
        bme = await cli.get_me()
        uname = bme.username or str(bme.id)
        entry["session"] = cli.session.save()
        entry["username"] = uname
        bot_clients[uname.lower()] = cli

        @cli.on(events.NewMessage())
        async def _cache_entity(event):
            pass

        return uname
    except Exception as e:
        add_log(f"⚠️ Bot connect warn: {e}")
        return None


async def connect_all_bots():
    pool = db.get("bot_pool") or []
    if not pool:
        return 0
    connected = 0
    for entry in pool:
        uname = entry.get("username", "").lower()
        if uname and uname in bot_clients and bot_clients[uname].is_connected():
            connected += 1
            continue
        res = await connect_single_bot_entry(entry)
        if res:
            connected += 1
    if connected > 0:
        save_db()
        names = ", ".join(f"@{e['username']}" for e in pool if e.get("username"))
        add_log(f"🤖 Bot Pool Active ({connected}): {names}")
    return connected


async def ensure_bots_connected():
    pool = db.get("bot_pool") or []
    if not pool:
        return False
    return (await connect_all_bots()) > 0


async def ensure_bot_admin_in_chat(dest_id, specific_cli=None):
    if not await ensure_bots_connected():
        return False, "Koi Bot Token add nahi hai"

    clients_to_check = [specific_cli] if specific_cli else list(bot_clients.values())
    verified_names = []
    last_err = ""

    for cli in clients_to_check:
        if not cli:
            continue
        try:
            if not cli.is_connected():
                await cli.connect()
            bme = await cli.get_me()
            try:
                await cli.get_input_entity(dest_id)
            except Exception:
                try:
                    ent = await user_client.get_entity(dest_id)
                    if getattr(ent, "username", None):
                        await cli.get_input_entity(ent.username)
                    else:
                        ping = await user_client.send_message(dest_id, ".")
                        await asyncio.sleep(1.2)
                        try:
                            await user_client.delete_messages(dest_id, [ping.id])
                        except Exception:
                            pass
                        await cli.get_input_entity(dest_id)
                except Exception:
                    pass

            perms = await user_client.get_permissions(dest_id, bme.id)
            if perms.is_admin:
                verified_names.append(f"@{bme.username}")
            else:
                last_err = f"@{bme.username} is group me Admin nahi hai!"
        except Exception as e:
            last_err = f"Bot admin check error: {e}"

    if verified_names:
        return True, f"🤖 Admin Verified: {', '.join(verified_names)}"
    return False, last_err or "Bot is group me Admin nahi hai!"


async def ensure_linked_uploader_connected():
    global upload_user_client
    up_id = str(db.get("upload_account_id") or "").strip()
    act_id = str(db.get("active_account_id") or "").strip()
    if not up_id or up_id == act_id:
        if up_id and up_id == act_id:
            db["upload_account_id"] = ""
            save_db()
        if upload_user_client:
            try:
                await upload_user_client.disconnect()
            except Exception:
                pass
            upload_user_client = None
        return None

    if upload_user_client:
        try:
            if not upload_user_client.is_connected():
                await upload_user_client.connect()
            if await upload_user_client.is_user_authorized():
                return upload_user_client
        except Exception:
            pass

    await connect_linked_uploader()
    if upload_user_client and upload_user_client.is_connected():
        try:
            if await upload_user_client.is_user_authorized():
                return upload_user_client
        except Exception:
            pass
    return None


async def pick_next_uploader(dest_id, prefer_bot=True):
    """
    1. If a second Telegram ID is linked as Uploader (Cross-Account RAM Pipe), use it.
    2. Otherwise round-robin rotates across connected admin bots in bot_pool.
    3. Falls back to user_client.
    """
    global bot_rr_index
    linked_ul = await ensure_linked_uploader_connected()
    if linked_ul:
        return linked_ul, False

    if not prefer_bot or not db.get("bot_pool"):
        return user_client, False

    await ensure_bots_connected()
    active_list = [c for c in bot_clients.values() if c and c.is_connected()]
    if not active_list:
        return user_client, False

    n = len(active_list)
    for offset in range(n):
        idx = (bot_rr_index + offset) % n
        cand = active_list[idx]
        try:
            await cand.get_input_entity(dest_id)
            bot_rr_index = (idx + 1) % n
            return cand, True
        except Exception:
            ok, _ = await ensure_bot_admin_in_chat(dest_id, cand)
            if ok:
                bot_rr_index = (idx + 1) % n
                return cand, True

    return user_client, False


async def try_promote_bots_in_new_chat(dest_id):
    if not await ensure_bots_connected():
        return False
    promoted_any = False
    rights = ChatAdminRights(
        post_messages=True,
        edit_messages=True,
        delete_messages=True,
        manage_topics=True,
        invite_users=True
    )
    for cli in list(bot_clients.values()):
        try:
            bme = await cli.get_me()
            await user_client(EditAdminRequest(
                channel=dest_id,
                user_id=bme.username or bme.id,
                admin_rights=rights,
                rank="Uploader"
            ))
            await asyncio.sleep(1.0)
            ok, _ = await ensure_bot_admin_in_chat(dest_id, cli)
            if ok:
                promoted_any = True
        except Exception as e:
            add_log(f"ℹ️ Bot auto-admin skipped: {e}")
    return promoted_any


# ---------------- FORUM / TOPIC HELPERS ----------------
def get_msg_topic_id(msg):
    if getattr(msg, "reply_to", None) and getattr(msg.reply_to, "forum_topic", False):
        return msg.reply_to.reply_to_top_id or msg.reply_to.reply_to_msg_id
    return 1


async def sync_topics_to_forum(source_id, dest_id, dest_client=None):
    dcli = dest_client or user_client
    topic_map = {"1": 1}
    try:
        existing_dest = {}
        try:
            d_res = await dcli(GetForumTopicsRequest(
                channel=dest_id, offset_date=0, offset_id=0, offset_topic=0, limit=100
            ))
            for dt in d_res.topics:
                existing_dest[dt.title.strip().lower()] = dt.id
        except Exception:
            pass

        res = await user_client(GetForumTopicsRequest(
            channel=source_id, offset_date=0, offset_id=0, offset_topic=0, limit=100
        ))
        for t in reversed(res.topics):
            if t.id == 1:
                continue
            key_title = t.title.strip().lower()
            if key_title in existing_dest:
                topic_map[str(t.id)] = existing_dest[key_title]
                continue
            try:
                upd = await dcli(CreateForumTopicRequest(channel=dest_id, title=t.title))
                new_tid = 1
                for u in upd.updates:
                    if hasattr(u, "message") and hasattr(u.message, "id"):
                        new_tid = u.message.id
                        break
                    elif hasattr(u, "id"):
                        new_tid = u.id
                        break
                topic_map[str(t.id)] = new_tid
                await asyncio.sleep(1.5)
            except Exception as e:
                add_log(f"⚠️ Topic create warn: {e}")
    except Exception as e:
        add_log(f"⚠️ Topics fetch warn: {e}")
    return topic_map


async def create_forum_and_topics(source_id, new_title, orig_title, dest_client=None):
    dcli = dest_client or user_client
    created = await dcli(CreateChannelRequest(
        title=new_title,
        about=f"Auto backup of {orig_title}",
        megagroup=True
    ))
    dest_chat = created.chats[0]
    dest_id = int(f"-100{dest_chat.id}")

    await dcli(ToggleForumRequest(channel=dest_chat, enabled=True))
    await asyncio.sleep(2)
    topic_map = await sync_topics_to_forum(source_id, dest_id, dest_client=dcli)
    return dest_id, topic_map


async def get_dest_topic_id(source_id, dest_id, msg, topic_map, dest_client=None):
    dcli = dest_client or user_client
    src_tid = str(get_msg_topic_id(msg))
    if src_tid in topic_map:
        return topic_map[src_tid]
    try:
        res = await user_client(GetForumTopicsRequest(
            channel=source_id, offset_date=0, offset_id=0, offset_topic=0, limit=100
        ))
        title = f"Topic {src_tid}"
        for t in res.topics:
            if str(t.id) == src_tid:
                title = t.title
                break
        upd = await dcli(CreateForumTopicRequest(channel=dest_id, title=title))
        new_tid = 1
        for u in upd.updates:
            if hasattr(u, "message") and hasattr(u.message, "id"):
                new_tid = u.message.id
                break
            elif hasattr(u, "id"):
                new_tid = u.id
                break
        topic_map[src_tid] = new_tid
        save_db()
        return new_tid
    except Exception:
        return 1


def make_progress_cb(prefix, group_updater=None):
    last_t = [0.0]
    last_g = [0.0]
    start_t = [time.time()]

    async def cb(curr, tot):
        if not is_licensed():
            raise asyncio.CancelledError("License expired")
        if pause_event and not pause_event.is_set():
            add_log(f"⏸️ PAUSED ({prefix})")
            set_progress(progress_pct, f"⏸️ PAUSED • {prefix}")
            if group_updater:
                await group_updater(f"⏸️ **PAUSED**\n{prefix}")
            await pause_event.wait()
        now = time.time()
        pct = (curr / tot * 100) if tot else 0
        c_mb = curr / (1024 * 1024)
        t_mb = tot / (1024 * 1024)
        elapsed = max(0.1, now - start_t[0])
        speed = c_mb / elapsed
        set_progress(pct, f"{prefix} • {pct:.1f}% ({c_mb:.1f}/{t_mb:.1f} MB) • {speed:.2f} MB/s")
        if now - last_t[0] >= 2 or curr == tot:
            last_t[0] = now
            add_log(f"{prefix}: {pct:.1f}% ({c_mb:.1f}/{t_mb:.1f} MB) ⚡ {speed:.2f} MB/s")
        if group_updater and (now - last_g[0] >= 5 or curr == tot):
            last_g[0] = now
            filled = int(pct // 10)
            bar = "█" * filled + "░" * (10 - filled)
            txt = (
                f"{prefix}\n"
                f"[{bar}] {pct:.1f}%\n"
                f"📦 {c_mb:.1f} / {t_mb:.1f} MB | ⚡ {speed:.2f} MB/s"
            )
            await group_updater(txt)

    return cb


def make_wait_cb():
    def _w(sec):
        add_log(f"⏳ TG Free Limit Wait: {sec}s (No skip, resuming...)")
    return _w


async def ensure_user_connected():
    global user_client
    if not is_licensed():
        return False
    if not user_client:
        if db.get("session"):
            await connect_saved_session()
        else:
            return False
    if user_client and not user_client.is_connected():
        await user_client.connect()
    return bool(user_client and await user_client.is_user_authorized())


async def delete_temp_status(uploader, dest_id, status_msg):
    if not status_msg:
        return
    try:
        await uploader.delete_messages(dest_id, [status_msg.id])
        return
    except Exception:
        pass
    try:
        if user_client and user_client.is_connected():
            await user_client.delete_messages(dest_id, [status_msg.id])
    except Exception:
        pass


# ---------------- ZERO-STORAGE LIVE RAM PIPE + CLOUD COPY ----------------
async def transfer_single_message(source_id, msg_id, dest_id, reply_to_id, use_bot, label, temp_prefix="vid", check_duplicate=True, custom_name=""):
    fresh = await user_client.get_messages(source_id, ids=msg_id)
    if not fresh or fresh.action:
        return "empty"

    skip, skip_reason = should_skip_message(fresh, check_duplicate=check_duplicate)
    if skip:
        add_log(f"⏭️ {label}: {skip_reason}")
        return "skipped"

    uploader, is_bot_up = await pick_next_uploader(dest_id, prefer_bot=use_bot)
    is_cross_user = (uploader is not user_client) and not is_bot_up
    safe = is_safe_mode()
    is_media = bool(fresh.media and not isinstance(fresh.media, MessageMediaWebPage))
    clean_caption = apply_caption_rules(fresh.text or "", is_media=is_media)

    if is_media and (fresh.document or fresh.photo):
        # 1. Fast Path: 0-Data Cloud Copy ONLY when same account & group allows forwarding
        if not is_bot_up and not is_cross_user and not (custom_name or "").strip() and not getattr(fresh, "noforwards", False):
            try:
                await user_client.send_file(
                    dest_id,
                    fresh.media,
                    caption=clean_caption,
                    reply_to=reply_to_id
                )
                mark_media_seen(fresh)
                set_progress(100, f"⚡ Cloud Copied {label} (0 MB Data)")
                add_log(f"⚡ Cloud Copied {label} (0 Storage / 0 Data)")
                return "cloud"
            except Exception:
                # Restricted group or forward blocked -> fall through to Zero-Storage RAM Pipe
                pass

        # 2. Zero-Storage Live RAM Pipe (0 Bytes written to Phone Disk!)
        status_msg = None
        try:
            try:
                status_msg = await uploader.send_message(
                    dest_id,
                    f"⚡ RAM Streaming {label}...",
                    reply_to=reply_to_id
                )
            except Exception:
                status_msg = None

            async def update_group_status(text):
                if not status_msg:
                    return
                try:
                    await uploader.edit_message(dest_id, status_msg.id, text)
                except Exception:
                    pass

            orig_ext = (getattr(fresh.file, "ext", None) or (".jpg" if fresh.photo else ".mp4")).lower()
            orig_name = getattr(fresh.file, "name", None) or f"{temp_prefix}_{fresh.id}{orig_ext}"
            is_video = is_video_message(fresh)

            if is_video and orig_ext != ".mp4":
                base_no_ext = os.path.splitext(orig_name)[0]
                default_up_name = f"{base_no_ext}.mp4"
            else:
                default_up_name = orig_name
            upload_name = sanitize_filename(custom_name, default_up_name, ".mp4" if is_video else orig_ext)

            send_kwargs = {
                "caption": clean_caption,
                "reply_to": reply_to_id
            }

            if fresh.document:
                attrs = []
                has_vid_attr = False
                for a in (getattr(fresh.document, "attributes", None) or []):
                    if isinstance(a, DocumentAttributeVideo):
                        has_vid_attr = True
                        attrs.append(DocumentAttributeVideo(
                            duration=a.duration,
                            w=a.w,
                            h=a.h,
                            round_message=getattr(a, "round_message", False),
                            supports_streaming=True
                        ))
                    elif not isinstance(a, DocumentAttributeFilename):
                        attrs.append(a)

                if is_video and not has_vid_attr:
                    attrs.append(DocumentAttributeVideo(duration=0, w=0, h=0, supports_streaming=True))
                attrs.append(DocumentAttributeFilename(file_name=upload_name))

                send_kwargs["attributes"] = attrs
                send_kwargs["supports_streaming"] = is_video

                # Thumbnail in RAM (BytesIO - 0 disk storage)
                if getattr(fresh.document, "thumbs", None):
                    try:
                        thumb_buf = io.BytesIO()
                        await user_client.download_media(fresh, thumb=-1, file=thumb_buf)
                        if thumb_buf.tell() > 0:
                            thumb_buf.seek(0)
                            thumb_buf.name = "thumb.jpg"
                            send_kwargs["thumb"] = thumb_buf
                    except Exception:
                        pass

                if is_cross_user:
                    stream_prefix = f"🔗⚡ {label} Cross-ID RAM"
                elif is_bot_up:
                    stream_prefix = f"🤖⚡ {label} RAM Pipe"
                else:
                    stream_prefix = f"⚡ {label} RAM Pipe"
                stream_cb = make_progress_cb(stream_prefix, update_group_status)

                up = await stream_transfer_file(
                    user_client,
                    uploader,
                    fresh.document,
                    file_name=upload_name,
                    progress_callback=stream_cb,
                    safe_mode=safe
                )
                await update_group_status(f"📤 Finalizing {label}...")
                await uploader.send_file(dest_id, up, **send_kwargs)
            else:
                # Photo transferred purely in RAM via BytesIO
                photo_buf = io.BytesIO()
                dl_cb = make_progress_cb(f"⚡ {label} Photo RAM", update_group_status)
                await user_client.download_media(fresh, file=photo_buf, progress_callback=dl_cb)
                photo_buf.seek(0)
                photo_buf.name = upload_name
                await uploader.send_file(dest_id, photo_buf, **send_kwargs)

            mark_media_seen(fresh)
            set_progress(100, f"✅ Completed {label}")
            return "media"
        finally:
            await delete_temp_status(uploader, dest_id, status_msg)

    elif fresh.text:
        if clean_caption:
            await uploader.send_message(dest_id, clean_caption, reply_to=reply_to_id)
            return "text"

    return "empty"


# ---------------- 24/7 MONITOR WORKERS ----------------
async def copy_monitor_msg(mon, msg_id):
    source_id = mon["source_id"]
    dest_id = mon["dest_id"]
    mode = mon.get("mode", "no_topics")
    use_bot = bool(mon.get("use_bot", False))
    dest_topic = mon.get("dest_topic_id")
    retries = 0

    while retries < 3:
        if not is_licensed():
            return False
        try:
            if not await ensure_user_connected():
                return False
            fresh = await user_client.get_messages(source_id, ids=msg_id)
            if not fresh or fresh.action:
                return True

            reply_to_id = dest_topic
            if mode == "all_topics" and mon.get("dest_is_forum", True):
                dcli = await ensure_linked_uploader_connected() or user_client
                reply_to_id = await get_dest_topic_id(source_id, dest_id, fresh, mon.setdefault("topic_map", {"1": 1}), dest_client=dcli)

            kind = await transfer_single_message(
                source_id, msg_id, dest_id, reply_to_id, use_bot, f"Mon #{msg_id}", "mon"
            )
            if kind == "media":
                add_log(f"✅ Monitor Streamed Msg {msg_id}")
                await asyncio.sleep(random.randint(10, 18))
            elif kind == "cloud":
                await asyncio.sleep(random.randint(2, 4))
            elif kind == "text":
                await asyncio.sleep(random.randint(2, 4))
            return True

        except FloodWaitError as fw:
            add_log(f"🛡️ FloodWait: waiting {fw.seconds + 5}s")
            await asyncio.sleep(fw.seconds + 5)
        except Exception as e:
            wait_s = get_flood_wait_seconds(e)
            if wait_s is not None:
                add_log(f"🛡️ TG Limit Wait: {wait_s + 2}s...")
                await asyncio.sleep(wait_s + 2)
                continue
            retries += 1
            add_log(f"⚠️ Monitor retry {retries}/3: {e}")
            await asyncio.sleep(5)
    return False


async def monitor_backfill_worker():
    global monitor_busy
    while True:
        if not db.get("session") or not is_licensed():
            await asyncio.sleep(4)
            continue

        found = False
        for mkey in list(db.get("monitors", {}).keys()):
            mon = db.get("monitors", {}).get(mkey)
            if not mon or mon.get("paused") or mon.get("backfill_done", True):
                continue

            if not await ensure_user_connected():
                await asyncio.sleep(5)
                continue

            found = True
            src_id = mon["source_id"]
            last_id = mon.get("last_msg_id", 0)
            kwargs = {"min_id": last_id, "reverse": True}
            if mon.get("mode") == "only_topic" and mon.get("topic_id"):
                kwargs["reply_to"] = mon["topic_id"]

            interrupted = False
            try:
                async for msg in user_client.iter_messages(src_id, **kwargs):
                    cur = db.get("monitors", {}).get(mkey)
                    if not cur or cur.get("paused") or not is_licensed():
                        interrupted = True
                        break
                    while current_task and not current_task.done():
                        await asyncio.sleep(3)
                    if msg.action:
                        cur["last_msg_id"] = msg.id
                        continue

                    async with monitor_lock:
                        monitor_busy = True
                        try:
                            await copy_monitor_msg(cur, msg.id)
                        finally:
                            monitor_busy = False

                    cur = db.get("monitors", {}).get(mkey)
                    if cur:
                        cur["last_msg_id"] = msg.id
                        save_db()

                if not interrupted:
                    cur = db.get("monitors", {}).get(mkey)
                    if cur and not cur.get("paused"):
                        cur["backfill_done"] = True
                        save_db()
                        add_log(f"🟢 {cur['source_title']} synced! Now 24/7 Live.")
            except Exception as e:
                add_log(f"⚠️ Backfill err: {e}")
                await asyncio.sleep(8)

        await asyncio.sleep(5 if not found else 2)


async def monitor_live_worker():
    global monitor_busy
    while True:
        mkey, msg_id = await monitor_queue.get()
        while current_task and not current_task.done():
            await asyncio.sleep(3)
        mon = db.get("monitors", {}).get(mkey)
        if not mon or mon.get("paused") or not is_licensed() or msg_id <= mon.get("last_msg_id", 0):
            monitor_queue.task_done()
            continue

        async with monitor_lock:
            monitor_busy = True
            try:
                await copy_monitor_msg(mon, msg_id)
                cur = db.get("monitors", {}).get(mkey)
                if cur:
                    cur["last_msg_id"] = msg_id
                    save_db()
            finally:
                monitor_busy = False
        monitor_queue.task_done()


# ---------------- CLONER & SINGLE DOWNLOADS ----------------
async def safe_rest(seconds):
    for rem in range(seconds, 0, -1):
        if not is_licensed():
            raise asyncio.CancelledError("Expired")
        if pause_event and not pause_event.is_set():
            add_log("⏸️ Paused during Safe Mode rest")
            await pause_event.wait()
        if rem % 30 == 0 or rem <= 5:
            add_log(f"🛡️ Safe Mode Rest: {rem}s remaining...")
            set_progress(0, f"🛡️ Safe Mode Rest: {rem}s")
        await asyncio.sleep(1)


async def run_clone_task():
    global current_task
    pause_event.set()
    job = db.get("clone_job")
    if not job:
        return

    if not await ensure_user_connected():
        add_log("❌ Not logged in or Token expired!")
        current_task = None
        return

    src_id = job["source_id"]
    dest_id = job["dest_id"]
    dest_title = job["dest_title"]
    mode = job.get("mode", "no_topics")
    topic_id = job.get("topic_id")
    dest_topic = job.get("dest_topic_id")
    use_bot = bool(job.get("use_bot", False))
    dest_is_forum = bool(job.get("dest_is_forum", mode == "all_topics"))
    last_id = job.get("last_msg_id", 0)
    max_msg_id = job.get("max_msg_id")
    copied = job.get("copied_count", 0)
    total = job.get("total_count", "?")
    media_since_rest = 0

    bot_cnt = len(db.get("bot_pool") or [])
    tag = f"🤖 Bot Pool ({bot_cnt}) RAM Pipe" if (use_bot and bot_cnt > 0) else "⚡ Direct RAM Pipe"
    range_note = job.get("range_label", "All")
    add_log(f"📦 Cloning [{range_note}] -> {dest_title} [{tag}] ({copied}/{total})")
    kwargs = {"min_id": last_id, "reverse": True}
    if mode == "only_topic" and topic_id:
        kwargs["reply_to"] = topic_id

    try:
        async for msg in user_client.iter_messages(src_id, **kwargs):
            if not is_licensed():
                break
            if max_msg_id and msg.id > max_msg_id:
                break

            if not pause_event.is_set():
                add_log(f"⏸️ Clone Paused at {copied}/{total}")
                await pause_event.wait()

            if msg.action:
                job["last_msg_id"] = msg.id
                continue

            retries = 0
            gap = 0
            kind = "empty"

            while True:
                try:
                    if not await ensure_user_connected():
                        await asyncio.sleep(5)
                        continue
                    fresh = await user_client.get_messages(src_id, ids=msg.id)
                    if not fresh:
                        job["last_msg_id"] = msg.id
                        break

                    reply_to_id = dest_topic
                    if mode == "all_topics" and dest_is_forum:
                        dcli = await ensure_linked_uploader_connected() or user_client
                        reply_to_id = await get_dest_topic_id(src_id, dest_id, fresh, job.setdefault("topic_map", {"1": 1}), dest_client=dcli)

                    kind = await transfer_single_message(
                        src_id, fresh.id, dest_id, reply_to_id, use_bot, f"[{copied+1}/{total}]", "cln"
                    )
                    if kind == "media":
                        gap = random.randint(12, 20)
                        copied += 1
                        media_since_rest += 1
                    elif kind == "cloud":
                        gap = random.randint(2, 4)
                        copied += 1
                    elif kind == "text":
                        gap = random.randint(2, 4)
                        copied += 1
                    elif kind == "skipped":
                        gap = 0

                    job["last_msg_id"] = fresh.id
                    job["copied_count"] = copied
                    save_db()
                    break

                except FloodWaitError as fw:
                    add_log(f"🛡️ FloodWait: {fw.seconds + 5}s")
                    await asyncio.sleep(fw.seconds + 5)
                except asyncio.CancelledError:
                    raise
                except Exception as e:
                    wait_s = get_flood_wait_seconds(e)
                    if wait_s is not None:
                        add_log(f"🛡️ TG Limit Wait: {wait_s + 2}s...")
                        await asyncio.sleep(wait_s + 2)
                        continue
                    retries += 1
                    if retries < 3:
                        add_log(f"⚠️ Retry {retries}/3 (Msg {msg.id}): {e}")
                        await asyncio.sleep(5)
                    else:
                        add_log(f"❌ Skipped Msg {msg.id}: {e}")
                        job["last_msg_id"] = msg.id
                        save_db()
                        gap = 4
                        break

            if is_safe_mode() and media_since_rest >= 25:
                media_since_rest = 0
                add_log("🛡️ Safe Mode: 25 videos streamed! 5-min auto rest...")
                await safe_rest(300)
            elif gap > 0:
                add_log(f"✅ Copied {copied}/{total} | Gap {gap}s...")
                await asyncio.sleep(gap)

        if is_licensed():
            db["clone_job"] = None
            save_db()
            set_progress(100, f"🎉 Clone Complete ({copied}/{total})")
            add_log(f"🎉 Clone Complete! Total {copied}/{total} -> {dest_title}")
    except asyncio.CancelledError:
        add_log(f"🛑 Clone Stopped at {copied}/{total}")
    except Exception as e:
        add_log(f"❌ Clone Error: {e}")
    finally:
        current_task = None


async def run_single_download(chat_id, msg_id, custom_name=""):
    global current_task, last_finish_time
    pause_event.set()
    try:
        if not await ensure_user_connected():
            add_log("❌ Not logged in or Token expired!")
            return

        elapsed = time.time() - last_finish_time
        if last_finish_time > 0 and elapsed < 10:
            w = int(10 - elapsed) + 1
            add_log(f"⏳ Security Cooldown: {w}s...")
            await asyncio.sleep(w)

        msg = await user_client.get_messages(chat_id, ids=msg_id)
        if not msg:
            add_log("❌ Message not found! Check group membership.")
            return

        is_media = bool(msg.media and not isinstance(msg.media, MessageMediaWebPage))
        if is_media:
            os.makedirs(DOWNLOAD_DIR, exist_ok=True)
            ext = (getattr(msg.file, "ext", None) or (".jpg" if msg.photo else ".mp4")).lower()
            if msg.video or ext in (".mkv", ".mov", ".webm", ".avi"):
                ext = ".mp4"
            default_fname = f"TG_{msg_id}_{int(time.time())}{ext}"
            final_fname = sanitize_filename(custom_name, default_fname, ext)
            out_path = os.path.join(DOWNLOAD_DIR, final_fname)
            dl_cb = make_progress_cb("⬇️ Phone Save")
            if msg.document:
                with open(out_path, "wb") as out:
                    await download_file(
                        user_client, msg.document, out,
                        progress_callback=dl_cb,
                        wait_callback=make_wait_cb(),
                        safe_mode=is_safe_mode()
                    )
            else:
                out_path = await user_client.download_media(msg, file=out_path, progress_callback=dl_cb)
            add_log(f"✅ Saved to Download/TGClone: {os.path.basename(out_path)}")
        else:
            add_log(f"💬 Text: {(msg.text or '')[:80]}")
    except asyncio.CancelledError:
        add_log("🛑 Single download cancelled.")
    except Exception as e:
        add_log(f"❌ Download error: {e}")
    finally:
        last_finish_time = time.time()
        current_task = None


async def run_single_to_group(src_id, msg_id, custom_name=""):
    global current_task, last_finish_time
    pause_event.set()
    try:
        if not await ensure_user_connected():
            add_log("❌ Not logged in or Token expired!")
            return

        dest = db.get("dest_chat")
        if not dest:
            add_log("❌ Pehle Target Group select karein!")
            return

        dest_id = dest["id"]
        dest_topic = dest.get("topic_id")
        use_bot = bool(db.get("bot_pool"))

        elapsed = time.time() - last_finish_time
        if last_finish_time > 0 and elapsed < 10:
            w = int(10 - elapsed) + 1
            add_log(f"⏳ Security Cooldown: {w}s...")
            await asyncio.sleep(w)

        kind = await transfer_single_message(
            src_id, msg_id, dest_id, dest_topic, use_bot, f"Single #{msg_id}", "sng", check_duplicate=False, custom_name=custom_name
        )
        if kind in ("media", "cloud", "text"):
            add_log(f"✅ Single streamed to {dest['title']} (0 Phone Storage used!)")
        elif kind == "skipped":
            add_log("⏭️ Skipped by active filter.")
        else:
            add_log("❌ Message khali hai ya nahi mila.")
    except asyncio.CancelledError:
        add_log("🛑 Single upload cancelled.")
    except Exception as e:
        add_log(f"❌ Single upload error: {e}")
    finally:
        last_finish_time = time.time()
        current_task = None


# ---------------- TELEGRAM CLIENT INIT & MULTI-ACCOUNT AUTH ----------------
async def connect_saved_session():
    global user_client
    if not is_licensed():
        add_log("🔒 Please Activate Device Token.")
        return

    sess = db.get("session")
    if not sess:
        add_log("⚪ Ready. Please Login Telegram.")
        return

    aid, ahash = get_effective_api()
    if not aid or not ahash:
        add_log("⚠️ API ID/Hash missing. Enter in Accounts tab.")
        return

    try:
        if user_client:
            try:
                await user_client.disconnect()
            except Exception:
                pass
            user_client = None

        user_client = TelegramClient(StringSession(sess), aid, ahash)
        await user_client.connect()
        if not await user_client.is_user_authorized():
            db["session"] = None
            save_db()
            add_log("⚠️ Session expired. Please login again.")
            return

        @user_client.on(events.NewMessage(incoming=True))
        async def on_new_msg(event):
            if not event.chat_id or event.message.action or not is_licensed():
                return
            for mkey, mon in list(db.get("monitors", {}).items()):
                if mon.get("source_id") != event.chat_id:
                    continue
                if mon.get("paused") or not mon.get("backfill_done", True):
                    continue
                if mon.get("mode") == "only_topic" and get_msg_topic_id(event.message) != mon.get("topic_id"):
                    continue
                await monitor_queue.put((mkey, event.message.id))

        me = await user_client.get_me()
        uid_str = str(me.id)
        full_name = f"{me.first_name or ''} {me.last_name or ''}".strip() or uid_str
        phone_str = f"+{me.phone}" if getattr(me, "phone", None) else ""

        # Sync into multi-account list
        accs = db.setdefault("accounts", [])
        found = False
        for a in accs:
            if a.get("id") == uid_str:
                a["name"] = full_name
                a["phone"] = phone_str or a.get("phone", "")
                a["session"] = sess
                found = True
                break
        if not found:
            accs.append({
                "id": uid_str,
                "name": full_name,
                "phone": phone_str,
                "session": sess
            })
        db["active_account_id"] = uid_str
        save_db()

        add_log(f"🟢 Connected: {full_name} ({phone_str}) • 24/7 Active")

        if db.get("upload_account_id"):
            await connect_linked_uploader()

        if db.get("bot_pool"):
            await connect_all_bots()

        # Preload all joined channels, groups & archived chats immediately in background
        asyncio.create_task(_preload_all_accounts_dialogs_bg())

        if db.get("clone_job") and db["clone_job"].get("active") and is_licensed():
            global current_task
            if not current_task or current_task.done():
                current_task = asyncio.create_task(run_clone_task())
    except Exception as e:
        add_log(f"❌ Connect error: {e}")


def init_engine(*args):
    global API_ID, API_HASH, ADMIN_SECRET, SUPABASE_URL, SUPABASE_KEY, DEVICE_ID, DEVICE_NAME
    global DB_PATH, TEMP_DIR, DOWNLOAD_DIR, loop, pause_event, monitor_queue, monitor_lock
    if loop is not None:
        return
    if len(args) >= 10:
        api_id_str, api_hash, admin_secret, sb_url, sb_key, dev_id, dev_name, db_path, temp_dir, download_dir = args[:10]
    elif len(args) == 6:
        api_id_str, api_hash, admin_secret, db_path, temp_dir, download_dir = args
        sb_url, sb_key, dev_id, dev_name = "", "", "", "Android"
    else:
        raise ValueError(f"Invalid init_engine args count: {len(args)}")
    API_ID = int(str(api_id_str or "0").strip() or 0)
    API_HASH = str(api_hash or "").strip()
    ADMIN_SECRET = str(admin_secret or "admin1234").strip()
    SUPABASE_URL = str(sb_url or "").strip()
    SUPABASE_KEY = str(sb_key or "").strip()
    DEVICE_ID = str(dev_id or "").strip()
    DEVICE_NAME = str(dev_name or "Android").strip()
    DB_PATH = db_path
    TEMP_DIR = temp_dir
    DOWNLOAD_DIR = download_dir
    os.makedirs(TEMP_DIR, exist_ok=True)
    load_db()
    patch_fast_aes()

    def thread_target():
        global loop, pause_event, monitor_queue, monitor_lock
        loop = asyncio.new_event_loop()
        asyncio.set_event_loop(loop)
        pause_event = asyncio.Event()
        pause_event.set()
        monitor_queue = asyncio.Queue()
        monitor_lock = asyncio.Lock()
        loop.create_task(start_local_stream_server())
        loop.create_task(connect_saved_session())
        loop.create_task(monitor_backfill_worker())
        loop.create_task(monitor_live_worker())
        loop.run_forever()

    t = threading.Thread(target=thread_target, daemon=True)
    t.start()
    time.sleep(0.5)


def run_coro(coro, timeout=30):
    for _ in range(30):
        if loop is not None:
            break
        time.sleep(0.1)
    if loop is None:
        raise RuntimeError("Engine starting, try again in 2 seconds")
    fut = asyncio.run_coroutine_threadsafe(coro, loop)
    return fut.result(timeout=timeout)


def _make_tg_client(session_str, aid, ahash, conn_mode=0):
    from telethon.network import connection as tg_conn
    kw = dict(
        connection_retries=2,
        retry_delay=1,
        request_retries=2,
        timeout=12,
    )
    if conn_mode == 2 and hasattr(tg_conn, "ConnectionTcpIntermediate"):
        kw["connection"] = tg_conn.ConnectionTcpIntermediate
    elif conn_mode == 3 and hasattr(tg_conn, "ConnectionTcpFull"):
        kw["connection"] = tg_conn.ConnectionTcpFull
    elif conn_mode == 4 and hasattr(tg_conn, "ConnectionTcpObfuscated"):
        kw["connection"] = tg_conn.ConnectionTcpObfuscated
    return TelegramClient(
        StringSession(session_str or ""),
        aid,
        ahash,
        **kw,
    )


# ---------------- UI BRIDGE FUNCTIONS ----------------
def ui_send_code(phone, custom_id_str="", custom_hash_str=""):
    if not is_licensed():
        msg = "Pehle Token activate karein!"
        add_log(f"❌ {msg}")
        return json.dumps({"ok": False, "msg": msg})
    p = (phone or "").replace(" ", "").strip()
    if not p.startswith("+") or len(p) < 10:
        msg = "Country code ke sath number dalein (e.g. +919876543210)"
        add_log(f"❌ {msg}")
        return json.dumps({"ok": False, "msg": msg})

    cid_clean = re.sub(r"\D", "", str(custom_id_str or ""))
    chash_clean = str(custom_hash_str or "").strip()
    if cid_clean and chash_clean:
        db["custom_api_id"] = int(cid_clean)
        db["custom_api_hash"] = chash_clean
        save_db()
    elif custom_id_str == "__DIRECT__":
        db["custom_api_id"] = 0
        db["custom_api_hash"] = ""
        save_db()

    aid, ahash = get_effective_api()
    if not aid or not ahash:
        msg = f"API ID ({aid}) ya API Hash empty hai! my.telegram.org se lekar dalein."
        add_log(f"❌ {msg}")
        return json.dumps({"ok": False, "need_api": True, "msg": msg})

    async def _task():
        global login_client, login_phone, login_hash
        old_cli = login_client
        login_client = None
        if old_cli:
            try:
                await asyncio.wait_for(old_cli.disconnect(), timeout=4)
            except Exception:
                pass

        last_err = "Telegram MTProto connection error"
        modes = (0, 2, 4)
        transport_labels = {0: "Default", 2: "TcpIntermediate", 4: "TcpObfuscated"}
        for idx, mode_id in enumerate(modes, 1):
            t_name = transport_labels.get(mode_id, str(mode_id))
            cli = _make_tg_client("", aid, ahash, conn_mode=mode_id)
            step_name = "connect"
            try:
                add_log(f"⏳ Connecting [{t_name}] ({idx}/{len(modes)}, API:{aid})...")
                connected = await asyncio.wait_for(cli.connect(), timeout=12)
                if connected is False and not cli.is_connected():
                    raise ConnectionError(f"{t_name} TCP connect returned False")
                step_name = "send_code"
                add_log(f"📩 Requesting OTP for {p} [{t_name}] ({idx}/{len(modes)})...")
                sent = await asyncio.wait_for(cli.send_code_request(p), timeout=22)
                login_client = cli
                login_phone = p
                login_hash = sent.phone_code_hash
                delivery = type(getattr(sent, "type", None)).__name__ if getattr(sent, "type", None) else "Telegram"
                add_log(f"✅ OTP requested via {delivery} [{t_name}] for {p}")
                return {"ok": True, "msg": f"OTP sent ({delivery})! Code check karein."}
            except asyncio.TimeoutError:
                try:
                    await asyncio.wait_for(cli.disconnect(), timeout=2.5)
                except Exception:
                    pass
                last_err = f"{t_name} {step_name} timeout ({idx}/{len(modes)})"
                add_log(f"⚠️ {last_err}")
                if idx < len(modes):
                    await asyncio.sleep(0.8)
            except Exception as exc:
                try:
                    await asyncio.wait_for(cli.disconnect(), timeout=2.5)
                except Exception:
                    pass
                last_err = f"[{t_name}/{step_name}]: {exc}"
                add_log(f"⚠️ {last_err}")
                if idx < len(modes):
                    await asyncio.sleep(0.8)

        err_msg = f"OTP error {last_err}"
        add_log(f"❌ {err_msg}")
        return {"ok": False, "msg": err_msg}

    try:
        return json.dumps(run_coro(_task(), 100))
    except Exception as e:
        err_msg = f"OTP request failed: {e}"
        add_log(f"❌ {err_msg}")
        return json.dumps({"ok": False, "msg": err_msg})
def ui_verify_otp(code_str):
    if not login_client:
        return json.dumps({"ok": False, "need_2fa": False, "msg": "Pehle Send OTP dabayein!"})

    async def _task():
        code = (code_str or "").replace(" ", "").replace("-", "").strip()
        try:
            await login_client.sign_in(phone=login_phone, code=code, phone_code_hash=login_hash)
            db["session"] = login_client.session.save()
            save_db()
            await login_client.disconnect()
            await connect_saved_session()
            return {"ok": True, "need_2fa": False, "msg": "Login Successful!"}
        except SessionPasswordNeededError:
            return {"ok": True, "need_2fa": True, "msg": "2FA Password Required"}
        except (PhoneCodeInvalidError, PhoneCodeExpiredError):
            return {"ok": False, "need_2fa": False, "msg": "Invalid or Expired OTP"}

    try:
        return json.dumps(run_coro(_task(), 25))
    except Exception as e:
        return json.dumps({"ok": False, "need_2fa": False, "msg": str(e)})


def ui_verify_2fa(password):
    if not login_client:
        return json.dumps({"ok": False, "msg": "Session expired, dobara OTP bhejein!"})

    async def _task():
        try:
            await login_client.sign_in(password=password)
            db["session"] = login_client.session.save()
            save_db()
            await login_client.disconnect()
            await connect_saved_session()
            return {"ok": True, "msg": "Login Successful!"}
        except PasswordHashInvalidError:
            return {"ok": False, "msg": "Wrong 2FA Password!"}

    try:
        return json.dumps(run_coro(_task(), 25))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


async def connect_linked_uploader():
    global upload_user_client
    up_id = str(db.get("upload_account_id") or "").strip()
    act_id = str(db.get("active_account_id") or "").strip()
    if not up_id or up_id == act_id:
        if upload_user_client:
            try:
                await upload_user_client.disconnect()
            except Exception:
                pass
            upload_user_client = None
        return False

    target = None
    for a in db.get("accounts", []):
        if str(a.get("id")) == up_id:
            target = a
            break
    if not target or not target.get("session"):
        db["upload_account_id"] = ""
        save_db()
        return False

    aid, ahash = get_effective_api()
    if not aid or not ahash:
        return False

    try:
        if upload_user_client:
            try:
                await upload_user_client.disconnect()
            except Exception:
                pass
            upload_user_client = None

        cli = TelegramClient(StringSession(target["session"]), aid, ahash)
        await cli.connect()
        if not await cli.is_user_authorized():
            add_log(f"⚠️ Linked Uploader ({target.get('name', up_id)}) session expired.")
            db["upload_account_id"] = ""
            save_db()
            return False

        upload_user_client = cli
        add_log(f"🔗 Linked Uploader Active: {target.get('name', up_id)} ({target.get('phone', '')})")
        return True
    except Exception as e:
        add_log(f"⚠️ Linked Uploader error: {e}")
        return False


def ui_set_upload_account(acc_id):
    if (current_task and not current_task.done()) or monitor_busy:
        return json.dumps({"ok": False, "msg": "Pehle chal raha task Pause/Stop karein!"})

    aid_str = str(acc_id or "").strip()
    if aid_str == str(db.get("active_account_id") or "").strip():
        return json.dumps({"ok": False, "msg": "Ye ID pehle se Reader (Source) hai! Doosri ID ko Uploader link karein."})

    target = None
    for a in db.get("accounts", []):
        if str(a.get("id")) == aid_str:
            target = a
            break
    if not target:
        return json.dumps({"ok": False, "msg": "Account nahi mila!"})

    async def _task():
        db["upload_account_id"] = aid_str
        save_db()
        ok = await connect_linked_uploader()
        if ok:
            return {"ok": True, "msg": f"🔗 Linked {target['name']} as Target Uploader!"}
        return {"ok": False, "msg": "Uploader account connect nahi ho paya (dobara login karein)."}

    try:
        return json.dumps(run_coro(_task(), 25))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


def ui_clear_upload_account():
    async def _task():
        global upload_user_client
        if upload_user_client:
            try:
                await upload_user_client.disconnect()
            except Exception:
                pass
            upload_user_client = None
        db["upload_account_id"] = ""
        save_db()
        add_log("🔓 Linked Uploader ID unlinked.")
        return {"ok": True, "msg": "Uploader ID unlinked!"}

    try:
        return json.dumps(run_coro(_task(), 12))
    except Exception as e:
        db["upload_account_id"] = ""
        save_db()
        return json.dumps({"ok": True, "msg": f"Unlinked ({e})"})


def ui_switch_account(acc_id):
    if (current_task and not current_task.done()) or monitor_busy:
        return json.dumps({"ok": False, "msg": "Pehle chal raha task Pause/Stop karein!"})

    target = None
    for a in db.get("accounts", []):
        if str(a.get("id")) == str(acc_id):
            target = a
            break
    if not target:
        return json.dumps({"ok": False, "msg": "Account nahi mila!"})

    async def _task():
        db["session"] = target["session"]
        db["active_account_id"] = str(target["id"])
        if str(db.get("upload_account_id") or "") == str(target["id"]):
            db["upload_account_id"] = ""
        save_db()
        await connect_saved_session()
        return {"ok": True, "msg": f"Switched Reader to {target['name']}!"}

    try:
        return json.dumps(run_coro(_task(), 25))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


def ui_remove_account(acc_id):
    accs = db.get("accounts", [])
    db["accounts"] = [a for a in accs if str(a.get("id")) != str(acc_id)]
    if str(db.get("upload_account_id")) == str(acc_id):
        db["upload_account_id"] = ""
    if str(db.get("active_account_id")) == str(acc_id):
        if db["accounts"]:
            db["session"] = db["accounts"][0]["session"]
            db["active_account_id"] = db["accounts"][0]["id"]
        else:
            db["session"] = None
            db["active_account_id"] = ""
    save_db()

    async def _task():
        global user_client
        if user_client:
            try:
                await user_client.disconnect()
            except Exception:
                pass
            user_client = None
        if db.get("session"):
            await connect_saved_session()
        return {"ok": True, "msg": "Account removed!"}

    try:
        return json.dumps(run_coro(_task(), 15))
    except Exception as e:
        return json.dumps({"ok": True, "msg": f"Removed ({e})"})


def ui_logout():
    async def _task():
        global user_client
        if user_client:
            try:
                await user_client.disconnect()
            except Exception:
                pass
            user_client = None
        db["session"] = None
        db["active_account_id"] = ""
        save_db()
        add_log("🔓 Logged out.")
        return {"ok": True, "msg": "Logged out!"}

    try:
        return json.dumps(run_coro(_task(), 10))
    except Exception as e:
        db["session"] = None
        save_db()
        return json.dumps({"ok": True, "msg": f"Logged out ({e})"})


def ui_set_bot_token(token):
    tok = (token or "").strip()
    if not tok or ":" not in tok:
        return json.dumps({"ok": False, "msg": "Sahi Bot Token dalein (@BotFather se mila hua)!"})

    async def _task():
        pool = db.setdefault("bot_pool", [])
        for e in pool:
            if e.get("token") == tok:
                return {"ok": False, "msg": f"Ye Bot (@{e.get('username')}) pehle se pool me hai!"}
        entry = {"token": tok, "session": "", "username": ""}
        uname = await connect_single_bot_entry(entry)
        if not uname:
            return {"ok": False, "msg": "Invalid Bot Token! Connect nahi hua."}
        pool.append(entry)
        db["bot_token"] = tok
        db["bot_username"] = uname
        save_db()
        add_log(f"🤖 Added @{uname} to Bot Pool (Total: {len(pool)})")
        return {"ok": True, "msg": f"🤖 Bot @{uname} Added to Pool! (Total: {len(pool)})"}

    try:
        return json.dumps(run_coro(_task(), 25))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


def ui_remove_bot_token(uname):
    target = (uname or "").strip().lstrip("@").lower()

    async def _task():
        cli = bot_clients.pop(target, None)
        if cli:
            try:
                await cli.disconnect()
            except Exception:
                pass
        pool = db.get("bot_pool") or []
        db["bot_pool"] = [e for e in pool if (e.get("username") or "").lower() != target]
        if not db["bot_pool"]:
            db["bot_token"] = None
            db["bot_username"] = None
        save_db()
        add_log(f"🗑️ Removed @{target} from Bot Pool")
        return {"ok": True, "msg": f"Removed @{target}"}

    try:
        return json.dumps(run_coro(_task(), 12))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


def ui_clear_bot_token():
    async def _task():
        for cli in list(bot_clients.values()):
            try:
                await cli.disconnect()
            except Exception:
                pass
        bot_clients.clear()
        db["bot_pool"] = []
        db["bot_token"] = None
        db["bot_session"] = None
        db["bot_username"] = None
        save_db()
        add_log("🤖 All Bots removed (Direct RAM Pipe active)")
        return {"ok": True, "msg": "All bots removed!"}

    try:
        return json.dumps(run_coro(_task(), 12))
    except Exception as e:
        db["bot_pool"] = []
        db["bot_token"] = None
        save_db()
        return json.dumps({"ok": True, "msg": "Bots cleared!"})


def ui_set_safe_mode(enabled_str):
    val = str(enabled_str).lower() in ("true", "1", "yes")
    db["safe_mode"] = val
    save_db()
    add_log("🛡️ Safe Mode ON (3 Conn + 5m Rest/25 Vids)" if val else "⚡ Turbo Mode ON (6 Conn High Speed)")
    return json.dumps({"ok": True, "msg": "Safe Mode ON" if val else "Turbo Mode ON"})


def ui_set_caption_rules(strip_links_s, strip_mentions_s, find_t, replace_t, footer_t):
    db["caption_rules"] = {
        "strip_links": str(strip_links_s).lower() in ("true", "1", "yes"),
        "strip_mentions": str(strip_mentions_s).lower() in ("true", "1", "yes"),
        "find_text": str(find_t or ""),
        "replace_text": str(replace_t or ""),
        "footer": str(footer_t or "")
    }
    save_db()
    add_log("✍️ Caption Cleaner & Branding rules saved!")
    return json.dumps({"ok": True, "msg": "Caption rules saved!"})


def ui_set_filters(only_vids_s, min_mb_s, skip_dups_s):
    try:
        min_mb = max(0.0, float(str(min_mb_s or "0").strip() or 0))
    except Exception:
        min_mb = 0.0
    db["filters"] = {
        "only_videos": str(only_vids_s).lower() in ("true", "1", "yes"),
        "min_size_mb": min_mb,
        "skip_duplicates": str(skip_dups_s).lower() in ("true", "1", "yes")
    }
    save_db()
    add_log(f"🎛️ Filters updated (OnlyVids={db['filters']['only_videos']}, Min={min_mb}MB, SkipDup={db['filters']['skip_duplicates']})")
    return json.dumps({"ok": True, "msg": "Media filters updated!"})


def ui_clear_duplicate_history():
    cnt = len(db.get("seen_media_ids", []))
    db["seen_media_ids"] = []
    save_db()
    add_log(f"🧹 Duplicate history cleared ({cnt} records)")
    return json.dumps({"ok": True, "msg": f"Cleared {cnt} duplicate records!"})


def ui_export_backup():
    payload = {
        "version": 2,
        "bot_pool": db.get("bot_pool", []),
        "caption_rules": db.get("caption_rules", {}),
        "filters": db.get("filters", {}),
        "safe_mode": db.get("safe_mode", True),
        "dest_chat": db.get("dest_chat"),
        "monitors": db.get("monitors", {})
    }
    return json.dumps({"ok": True, "backup": json.dumps(payload, ensure_ascii=False)})


def ui_import_backup(raw_json):
    try:
        data = json.loads((raw_json or "").strip())
        if not isinstance(data, dict) or "monitors" not in data:
            return json.dumps({"ok": False, "msg": "Invalid backup JSON!"})
        if "bot_pool" in data:
            db["bot_pool"] = data["bot_pool"]
        if "caption_rules" in data:
            db["caption_rules"] = data["caption_rules"]
        if "filters" in data:
            db["filters"] = data["filters"]
        if "safe_mode" in data:
            db["safe_mode"] = bool(data["safe_mode"])
        if "dest_chat" in data:
            db["dest_chat"] = data["dest_chat"]
        if isinstance(data.get("monitors"), dict):
            db["monitors"].update(data["monitors"])
        save_db()
        if loop:
            asyncio.run_coroutine_threadsafe(connect_all_bots(), loop)
        add_log("📥 Backup restored successfully!")
        return json.dumps({"ok": True, "msg": "Backup restored!"})
    except Exception as e:
        return json.dumps({"ok": False, "msg": f"Restore error: {e}"})


def ui_get_dialogs():
    async def _task():
        if not await ensure_user_connected():
            return {"ok": False, "msg": "Login first!", "chats": []}
        chats = []
        seen_ids = set()
        linked_ul = await ensure_linked_uploader_connected()
        if linked_ul:
            async for d in linked_ul.iter_dialogs(limit=80):
                if d.is_group or d.is_channel:
                    cid_s = str(d.id)
                    seen_ids.add(cid_s)
                    chats.append({"id": cid_s, "title": f"📤 [Uploader ID] {d.name or cid_s}"})
        async for d in user_client.iter_dialogs(limit=80):
            if d.is_group or d.is_channel:
                cid_s = str(d.id)
                if cid_s in seen_ids:
                    continue
                seen_ids.add(cid_s)
                prefix = "📥 [Reader ID] " if linked_ul else ""
                chats.append({"id": cid_s, "title": f"{prefix}{d.name or cid_s}"})
        return {"ok": True, "chats": chats}

    try:
        return json.dumps(run_coro(_task(), 30))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e), "chats": []})


def ui_set_dest_group(dest_input):
    raw = (dest_input or "").strip()
    if not raw:
        db["dest_chat"] = None
        save_db()
        add_log("📂 Target Group cleared (Auto-create mode)")
        return json.dumps({"ok": True, "msg": "Auto-create mode set!"})

    async def _task():
        if not await ensure_user_connected():
            return {"ok": False, "msg": "Login first!"}
        linked_ul = await ensure_linked_uploader_connected()
        resolver = linked_ul or user_client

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
            try:
                ent = await resolver.get_entity(clean)
            except Exception:
                ent = await user_client.get_entity(clean)
            dest_id = int(f"-100{ent.id}") if (hasattr(ent, "broadcast") or hasattr(ent, "megagroup")) else ent.id

        try:
            ent = await resolver.get_entity(dest_id)
        except Exception:
            ent = await user_client.get_entity(dest_id)
        title = getattr(ent, "title", str(dest_id))
        is_forum = bool(getattr(ent, "forum", False))

        bot_ok = False
        if linked_ul:
            up_acc = next((a for a in db.get("accounts", []) if str(a.get("id")) == str(db.get("upload_account_id"))), {})
            bot_note = f"🔗 Cross-ID RAM Uploader: {up_acc.get('name', 'Linked Account')}"
        elif db.get("bot_pool"):
            bot_ok, bot_note = await ensure_bot_admin_in_chat(dest_id)
        else:
            bot_note = "No Bots in Pool (Direct RAM Pipe)"

        db["dest_chat"] = {
            "id": dest_id,
            "title": title,
            "topic_id": dest_topic,
            "is_forum": is_forum,
            "bot_admin": bot_ok
        }
        save_db()
        add_log(f"🎯 Target Group: {title} | {bot_note}")
        return {"ok": True, "msg": f"Selected: {title}\n{bot_note}"}

    try:
        return json.dumps(run_coro(_task(), 30))
    except Exception as e:
        return json.dumps({"ok": False, "msg": f"Group error: {e}"})


def ui_single_download(link):
    if (current_task and not current_task.done()) or monitor_busy:
        return json.dumps({"ok": False, "msg": "Another task is running!"})

    async def _prep():
        if not await ensure_user_connected():
            return {"ok": False, "msg": "Login first!"}
        chat_id, _, msg_id = await parse_msg_link(link)
        if not chat_id or not msg_id:
            return {"ok": False, "msg": "Invalid link! Use https://t.me/c/..."}
        global current_task
        current_task = asyncio.create_task(run_single_download(chat_id, msg_id))
        return {"ok": True, "msg": "Phone download started!"}

    try:
        return json.dumps(run_coro(_prep(), 20))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


def ui_single_to_group(link):
    if (current_task and not current_task.done()) or monitor_busy:
        return json.dumps({"ok": False, "msg": "Another task is running!"})
    if not db.get("dest_chat"):
        return json.dumps({"ok": False, "msg": "Pehle Target Group select karein!"})

    async def _prep():
        if not await ensure_user_connected():
            return {"ok": False, "msg": "Login first!"}
        chat_id, _, msg_id = await parse_msg_link(link)
        if not chat_id or not msg_id:
            return {"ok": False, "msg": "Invalid link! Use https://t.me/c/..."}
        global current_task
        current_task = asyncio.create_task(run_single_to_group(chat_id, msg_id))
        return {"ok": True, "msg": f"Streaming single -> {db['dest_chat']['title']}!"}

    try:
        return json.dumps(run_coro(_prep(), 20))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


def ui_scan_clone(mode, range_mode, link):
    async def _scan():
        global pending_preview
        if not await ensure_user_connected():
            return {"ok": False, "msg": "Telegram disconnected or Token expired!"}

        src_id, topic_id, anchor_id = await parse_msg_link(link)
        if not src_id or not anchor_id:
            return {"ok": False, "msg": "Invalid link! Sahi message link paste karein."}
        if mode == "only_topic" and not topic_id:
            return {"ok": False, "msg": "Only Topic ke liye topic ke andar ka link dalein (2 numbers wala)."}

        rmode = (range_mode or "all").strip().lower()
        if rmode == "below":
            start_min_id = max(0, anchor_id - 1)
            max_msg_id = None
            range_label = f"Msg #{anchor_id} -> End (Neeche)"
        elif rmode == "above":
            start_min_id = 0
            max_msg_id = anchor_id
            range_label = f"Start -> Msg #{anchor_id} (Upar)"
        else:
            start_min_id = 0
            max_msg_id = None
            range_label = "All Messages (Poora)"

        ent = await user_client.get_entity(src_id)
        title = getattr(ent, "title", "Backup")
        db["last_source_chat"] = {"id": src_id, "title": title}
        save_db()
        kwargs = {"min_id": start_min_id, "reverse": True}
        if mode == "only_topic" and topic_id:
            kwargs["reply_to"] = topic_id

        v = d = p = t = tot = skipped = 0
        async for m in user_client.iter_messages(src_id, **kwargs):
            if max_msg_id and m.id > max_msg_id:
                break
            if m.action:
                continue
            sk, _ = should_skip_message(m, check_duplicate=True)
            if sk:
                skipped += 1
                continue
            is_m = bool(m.media and not isinstance(m.media, MessageMediaWebPage))
            if is_m:
                if m.video:
                    v += 1; tot += 1
                elif m.document:
                    d += 1; tot += 1
                elif m.photo:
                    p += 1; tot += 1
                elif m.text:
                    t += 1; tot += 1
            elif m.text:
                t += 1; tot += 1

        pending_preview = {
            "source_id": src_id,
            "orig_title": title,
            "mode": mode,
            "topic_id": topic_id,
            "start_min_id": start_min_id,
            "max_msg_id": max_msg_id,
            "range_label": range_label,
            "total": tot
        }
        dest_info = db["dest_chat"]["title"] if db.get("dest_chat") else "Auto-Create New Backup"
        return {
            "ok": True,
            "msg": (
                f"Source: {title}\n"
                f"Target: {dest_info}\n"
                f"Range: {range_label}\n"
                f"Ready: {tot} (Videos: {v}, Files: {d}, Photos: {p}, Text: {t})\n"
                f"Filtered/Duplicates Skipped: {skipped} • Storage Used: 0 MB (RAM Pipe)"
            )
        }

    try:
        return json.dumps(run_coro(_scan(), 90))
    except Exception as e:
        return json.dumps({"ok": False, "msg": f"Scan error: {e}"})


def ui_confirm_clone():
    if not pending_preview:
        return json.dumps({"ok": False, "msg": "Scan first!"})
    if current_task and not current_task.done():
        return json.dumps({"ok": False, "msg": "Another task is running!"})

    async def _start_clone():
        global pending_preview, current_task
        if not await ensure_user_connected():
            return {"ok": False, "msg": "Telegram disconnected or Token expired!"}
        pv = pending_preview
        pending_preview = None
        mode = pv["mode"]
        dest_cfg = db.get("dest_chat")

        use_bot = False
        dest_topic = None
        dest_is_forum = False

        linked_ul = await ensure_linked_uploader_connected()
        dcli = linked_ul or user_client

        if dest_cfg:
            dest_id = dest_cfg["id"]
            new_title = dest_cfg["title"]
            dest_topic = dest_cfg.get("topic_id")
            dest_is_forum = bool(dest_cfg.get("is_forum", False))
            if mode == "all_topics" and dest_is_forum:
                tmap = await sync_topics_to_forum(pv["source_id"], dest_id, dest_client=dcli)
            else:
                tmap = {}
            if not linked_ul and db.get("bot_pool"):
                ok, bmsg = await ensure_bot_admin_in_chat(dest_id)
                use_bot = ok
                if not ok:
                    add_log(f"⚠️ {bmsg} (Using Direct RAM Pipe)")
        else:
            if mode == "all_topics":
                new_title = f"{pv['orig_title']} (Backup Topics)"
                dest_id, tmap = await create_forum_and_topics(pv["source_id"], new_title, pv["orig_title"], dest_client=dcli)
                dest_is_forum = True
            else:
                suf = f"Topic {pv['topic_id']} (Backup)" if mode == "only_topic" else "(Backup)"
                new_title = f"{pv['orig_title']} {suf}"
                cr = await dcli(CreateChannelRequest(title=new_title, about="Auto Backup", megagroup=False))
                dest_id = int(f"-100{cr.chats[0].id}")
                tmap = {}
            if not linked_ul and db.get("bot_pool"):
                use_bot = await try_promote_bots_in_new_chat(dest_id)

        db["clone_job"] = {
            "active": True,
            "source_id": pv["source_id"],
            "dest_id": dest_id,
            "dest_title": new_title,
            "dest_topic_id": dest_topic,
            "dest_is_forum": dest_is_forum,
            "use_bot": use_bot,
            "mode": mode,
            "topic_id": pv["topic_id"],
            "topic_map": tmap,
            "last_msg_id": pv.get("start_min_id", 0),
            "max_msg_id": pv.get("max_msg_id"),
            "range_label": pv.get("range_label", "All"),
            "copied_count": 0,
            "total_count": pv["total"]
        }
        save_db()
        current_task = asyncio.create_task(run_clone_task())
        return {"ok": True, "msg": f"RAM Stream Clone Started -> {new_title}!"}

    try:
        return json.dumps(run_coro(_start_clone(), 60))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


def ui_add_monitor(mode, range_mode, link):
    async def _add():
        if not await ensure_user_connected():
            return {"ok": False, "msg": "Telegram disconnected or Token expired!"}

        src_id, topic_id, anchor_id = await parse_msg_link(link)
        if not src_id or not anchor_id:
            return {"ok": False, "msg": "Invalid link! Sahi message link paste karein."}
        if mode == "only_topic" and not topic_id:
            return {"ok": False, "msg": "Only Topic ke liye topic ke andar ka link dalein."}

        mkey = f"{src_id}_{topic_id or mode}"
        if mkey in db.get("monitors", {}):
            return {"ok": False, "msg": "Already monitoring!"}

        ent = await user_client.get_entity(src_id)
        title = getattr(ent, "title", "Live")
        dest_cfg = db.get("dest_chat")

        use_bot = False
        dest_topic = None
        dest_is_forum = False

        linked_ul = await ensure_linked_uploader_connected()
        dcli = linked_ul or user_client

        if dest_cfg:
            dest_id = dest_cfg["id"]
            new_title = dest_cfg["title"]
            dest_topic = dest_cfg.get("topic_id")
            dest_is_forum = bool(dest_cfg.get("is_forum", False))
            if mode == "all_topics" and dest_is_forum:
                tmap = await sync_topics_to_forum(src_id, dest_id, dest_client=dcli)
            else:
                tmap = {}
            if not linked_ul and db.get("bot_pool"):
                ok, _ = await ensure_bot_admin_in_chat(dest_id)
                use_bot = ok
        else:
            if mode == "all_topics":
                new_title = f"{title} (Live Topics)"
                dest_id, tmap = await create_forum_and_topics(src_id, new_title, title, dest_client=dcli)
                dest_is_forum = True
            else:
                suf = f"Topic {topic_id} (Live)" if mode == "only_topic" else "(Live)"
                new_title = f"{title} {suf}"
                cr = await dcli(CreateChannelRequest(title=new_title, about="24/7 Live Backup", megagroup=False))
                dest_id = int(f"-100{cr.chats[0].id}")
                tmap = {}
            if not linked_ul and db.get("bot_pool"):
                use_bot = await try_promote_bots_in_new_chat(dest_id)

        rmode = (range_mode or "all").strip().lower()
        start_from = max(0, anchor_id - 1) if rmode == "below" else 0

        db["monitors"][mkey] = {
            "source_id": src_id,
            "source_title": title,
            "dest_id": dest_id,
            "dest_title": new_title,
            "dest_topic_id": dest_topic,
            "dest_is_forum": dest_is_forum,
            "use_bot": use_bot,
            "mode": mode,
            "topic_id": topic_id,
            "topic_map": tmap,
            "paused": False,
            "backfill_done": False,
            "last_msg_id": start_from
        }
        save_db()
        add_log(f"📡 Added 24/7 Monitor -> {new_title}")
        return {"ok": True, "msg": f"24/7 Monitor Started -> {new_title}!"}

    try:
        return json.dumps(run_coro(_add(), 60))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


def ui_task_control(action):
    msg_out = "Done"

    def _ctrl():
        global current_task
        if action == "pause":
            if pause_event:
                pause_event.clear()
            add_log("⏸️ Pausing task...")
        elif action == "resume":
            if not is_licensed():
                add_log("🔒 Token expired! Cannot resume.")
                return
            if pause_event:
                pause_event.set()
            if (not current_task or current_task.done()) and db.get("clone_job"):
                current_task = asyncio.create_task(run_clone_task())
                add_log("▶️ Resuming saved clone...")
            elif current_task and not current_task.done():
                add_log("▶️ Resumed!")
            else:
                add_log("ℹ️ Resume karne ke liye koi pending task nahi hai.")
        elif action == "stop":
            if pause_event:
                pause_event.set()
            if current_task and not current_task.done():
                current_task.cancel()
                add_log("🛑 Stopping task (progress saved)...")
            elif db.get("clone_job"):
                db["clone_job"] = None
                save_db()
                set_progress(0, "")
                add_log("🗑️ Saved clone job cleared.")
            else:
                add_log("ℹ️ Koi task nahi chal raha.")

    if loop:
        loop.call_soon_threadsafe(_ctrl)
        msg_out = f"Task {action} triggered!"
    return json.dumps({"ok": True, "msg": msg_out})


def ui_monitor_control(mkey, action):
    if mkey not in db.get("monitors", {}):
        return json.dumps({"ok": False, "msg": "Monitor not found!"})

    def _mctrl():
        if mkey not in db.get("monitors", {}):
            return
        if action == "pause":
            db["monitors"][mkey]["paused"] = True
            add_log(f"⏸️ Monitor paused: {db['monitors'][mkey]['source_title']}")
        elif action == "resume":
            if not is_licensed():
                add_log("🔒 Token expired!")
                return
            db["monitors"][mkey]["paused"] = False
            add_log(f"▶️ Monitor resumed: {db['monitors'][mkey]['source_title']}")
        elif action == "stop":
            title = db["monitors"][mkey]["source_title"]
            db["monitors"].pop(mkey, None)
            add_log(f"🛑 Monitor stopped: {title}")
        save_db()

    if loop:
        loop.call_soon_threadsafe(_mctrl)
    else:
        _mctrl()
    return json.dumps({"ok": True, "msg": f"Monitor {action}d!"})


def ui_get_state():
    mons = []
    for k, m in db.get("monitors", {}).items():
        st = "Paused" if m.get("paused") else ("Syncing Old" if not m.get("backfill_done", True) else "24/7 Live")
        mons.append({
            "key": k,
            "title": m.get("dest_title", ""),
            "status": st,
            "paused": bool(m.get("paused"))
        })
    dest = db.get("dest_chat")
    dest_label = "Auto-Create New Channel"
    if dest:
        badge = "🤖 Bot Admin OK" if dest.get("bot_admin") else "⚡ Direct RAM"
        dest_label = f"{dest['title']} ({badge})"

    pool = db.get("bot_pool") or []
    bot_names = [e.get("username") for e in pool if e.get("username")]
    if bot_names:
        bot_label = f"🤖 Pool ({len(bot_names)}): " + ", ".join(f"@{u}" for u in bot_names)
    else:
        bot_label = "⚡ Direct RAM Pipe (No Bot)"

    lic = db.get("license") or {}
    lic_status = format_remaining_time(lic.get("expiry", 0)) if is_licensed() else "🔒 Locked"
    aid, ahash = get_effective_api()

    accs_out = []
    active_id = str(db.get("active_account_id") or "")
    upload_id = str(db.get("upload_account_id") or "")
    reader_name = ""
    uploader_name = ""
    for a in db.get("accounts", []):
        aid_s = str(a.get("id"))
        is_act = (aid_s == active_id)
        is_up = (aid_s == upload_id) and not is_act
        if is_act:
            reader_name = a.get("name", aid_s)
        if is_up:
            uploader_name = a.get("name", aid_s)
        accs_out.append({
            "id": aid_s,
            "name": a.get("name", ""),
            "phone": a.get("phone", ""),
            "active": is_act,
            "is_uploader": is_up
        })

    cross_label = ""
    if reader_name and uploader_name:
        cross_label = f"🔗 Cross-ID RAM: {reader_name} (Reader) → {uploader_name} (Uploader)"
        if dest:
            dest_label = f"{dest['title']} (🔗 {uploader_name})"

    return json.dumps({
        "licensed": is_licensed(),
        "license_info": lic_status,
        "has_api": bool(aid and ahash),
        "logged_in": bool(db.get("session")),
        "status": status_line,
        "progress_pct": progress_pct,
        "progress_detail": progress_detail,
        "bot_label": bot_label,
        "bot_usernames": bot_names,
        "dest_label": dest_label,
        "cross_account_label": cross_label,
        "safe_mode": is_safe_mode(),
        "caption_rules": db.get("caption_rules", {}),
        "filters": db.get("filters", {}),
        "seen_count": len(db.get("seen_media_ids", [])),
        "accounts": accs_out,
        "stream_port": stream_server_port,
        "preloaded_chats": len((db.get("cached_dialogs") or {}).get(active_id, [])),
        "has_clone": bool(db.get("clone_job")),
        "running": bool(current_task and not current_task.done()),
        "monitors": mons,
        "logs": "\n".join(logs[-25:])
    })


# ---------------- FLOATING POPUP: NAMED TG TRANSFER & EXTERNAL COURSE STREAMER ----------------
def ui_single_to_group_named(link, custom_name=""):
    if (current_task and not current_task.done()) or monitor_busy:
        return json.dumps({"ok": False, "msg": "Another task is running!"})
    if not db.get("dest_chat"):
        return json.dumps({"ok": False, "msg": "Pehle Target Group select karein!"})

    async def _prep():
        if not await ensure_user_connected():
            return {"ok": False, "msg": "Login first!"}
        chat_id, _, msg_id = await parse_msg_link(link)
        if not chat_id or not msg_id:
            return {"ok": False, "msg": "Invalid Telegram link!"}
        try:
            ent = await user_client.get_entity(chat_id)
            db["last_source_chat"] = {"id": chat_id, "title": getattr(ent, "title", str(chat_id))}
            save_db()
        except Exception:
            pass
        global current_task
        current_task = asyncio.create_task(run_single_to_group(chat_id, msg_id, custom_name))
        return {"ok": True, "msg": f"⚡ RAM Streaming -> {db['dest_chat']['title']}!"}

    try:
        return json.dumps(run_coro(_prep(), 20))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


def ui_single_download_named(link, custom_name=""):
    if (current_task and not current_task.done()) or monitor_busy:
        return json.dumps({"ok": False, "msg": "Another task is running!"})

    async def _prep():
        if not await ensure_user_connected():
            return {"ok": False, "msg": "Login first!"}
        chat_id, _, msg_id = await parse_msg_link(link)
        if not chat_id or not msg_id:
            return {"ok": False, "msg": "Invalid Telegram link!"}
        global current_task
        current_task = asyncio.create_task(run_single_download(chat_id, msg_id, custom_name))
        return {"ok": True, "msg": "⬇️ Saving to Download/TGClone..."}

    try:
        return json.dumps(run_coro(_prep(), 20))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


def ui_get_recent_tg_videos(chat_input="", limit=12):
    async def _fetch():
        if not await ensure_user_connected():
            return {"ok": False, "msg": "Telegram login required!", "videos": [], "chat_title": ""}

        raw = (chat_input or "").strip()
        target_ids = []
        chosen_title = ""

        if raw:
            cid, _, _ = await parse_msg_link(raw)
            if not cid:
                if re.fullmatch(r"-?\d+", raw):
                    cid = int(raw)
                else:
                    clean = raw.replace("https://t.me/", "").replace("http://t.me/", "").strip("/@")
                    ent = await user_client.get_entity(clean)
                    cid = int(f"-100{ent.id}") if (hasattr(ent, "broadcast") or hasattr(ent, "megagroup")) else ent.id
            ent = await user_client.get_entity(cid)
            chosen_title = getattr(ent, "title", str(cid))
            db["last_source_chat"] = {"id": cid, "title": chosen_title}
            save_db()
            target_ids.append((cid, chosen_title))
        elif db.get("last_source_chat"):
            lsc = db["last_source_chat"]
            target_ids.append((lsc["id"], lsc.get("title", "Saved Source")))
            chosen_title = lsc.get("title", "Saved Source")
        else:
            async for d in user_client.iter_dialogs(limit=15):
                if d.is_channel or d.is_group:
                    target_ids.append((d.id, d.name or str(d.id)))
                    if len(target_ids) >= 6:
                        break
            chosen_title = "Recent Channels & Groups"

        videos = []
        per_chat = max(4, int(limit) // max(1, len(target_ids)))
        for cid, ctitle in target_ids:
            try:
                async for m in user_client.iter_messages(cid, limit=40):
                    if m.action:
                        continue
                    is_m = bool(m.media and not isinstance(m.media, MessageMediaWebPage))
                    if not is_m or not (m.video or is_video_message(m)):
                        continue
                    sz_mb = round((getattr(getattr(m, "file", None), "size", 0) or 0) / (1024 * 1024), 1)
                    fname = getattr(getattr(m, "file", None), "name", None) or ""
                    cap_line = (m.text or "").strip().splitlines()[0][:55] if (m.text or "").strip() else ""
                    disp_name = fname or cap_line or f"Video_#{m.id}.mp4"
                    raw_cid = str(cid)
                    if raw_cid.startswith("-100"):
                        link_str = f"https://t.me/c/{raw_cid[4:]}/{m.id}"
                    else:
                        link_str = f"https://t.me/c/{abs(cid)}/{m.id}"
                    videos.append({
                        "chat_id": str(cid),
                        "chat_title": ctitle,
                        "msg_id": m.id,
                        "link": link_str,
                        "name": disp_name,
                        "size_mb": sz_mb
                    })
                    if len([v for v in videos if v["chat_id"] == str(cid)]) >= per_chat:
                        break
            except Exception:
                continue

        return {"ok": True, "chat_title": chosen_title, "videos": videos[:int(limit)]}

    try:
        return json.dumps(run_coro(_fetch(), 35))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e), "videos": [], "chat_title": ""})


def _build_http_headers(headers_json=""):
    headers = {
        "User-Agent": "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36",
        "Accept": "*/*"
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


def _http_fetch_bytes(url, headers, timeout=25):
    req = urllib.request.Request(url, headers=headers)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read(), resp.headers


def is_drm_url(url):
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


def _resolve_m3u8_segments(m3u8_url, headers):
    if is_drm_url(m3u8_url):
        raise RuntimeError("DRM-protected stream (.tsc / Widevine) cannot be downloaded.")

    raw_bytes, _ = _http_fetch_bytes(m3u8_url, headers, timeout=20)
    text = raw_bytes.decode("utf-8", errors="ignore")
    if "#EXTM3U" not in text:
        raise RuntimeError("Invalid M3U8 playlist")

    low_text = text.lower()
    if (
        "sample-aes" in low_text
        or "com.widevine" in low_text
        or "edef8ba9-79d6-4ace-a3c8-27dcd51d21ed" in low_text
        or "skd://" in low_text
        or ".tsc" in low_text
    ):
        raise RuntimeError("DRM-protected stream (.tsc / Widevine / FairPlay) cannot be downloaded.")

    lines = [ln.strip() for ln in text.splitlines() if ln.strip()]

    if any(ln.startswith("#EXT-X-STREAM-INF") for ln in lines):
        variants = []
        cur_bw = 0
        for ln in lines:
            if ln.startswith("#EXT-X-STREAM-INF"):
                m = re.search(r"BANDWIDTH=(\d+)", ln)
                cur_bw = int(m.group(1)) if m else 0
            elif not ln.startswith("#"):
                variants.append((cur_bw, urllib.parse.urljoin(m3u8_url, ln)))
                cur_bw = 0
        if not variants:
            raise RuntimeError("No playable streams inside M3U8 master playlist")
        variants.sort(key=lambda x: x[0], reverse=True)
        return _resolve_m3u8_segments(variants[0][1], headers)

    segments = []
    for ln in lines:
        if ln.startswith("#EXT-X-MAP:"):
            m = re.search(r'URI="([^"]+)"', ln)
            if m:
                segments.append(urllib.parse.urljoin(m3u8_url, m.group(1)))
        elif not ln.startswith("#"):
            segments.append(urllib.parse.urljoin(m3u8_url, ln))

    if not segments:
        raise RuntimeError("No video segments found in M3U8 playlist")
    return segments


async def run_external_url_transfer(url, custom_name, mode, headers_json):
    global current_task, last_finish_time
    pause_event.set()
    temp_hls_path = None
    status_msg = None
    uploader = None
    dest_id = None

    try:
        clean_url = (url or "").strip()
        if not clean_url.startswith(("http://", "https://")):
            add_log("❌ Valid http/https video link dalein!")
            return

        to_telegram = (mode or "telegram").strip().lower() == "telegram"
        if to_telegram:
            if not await ensure_user_connected():
                add_log("❌ Pehle Telegram login karein!")
                return
            dest = db.get("dest_chat")
            if not dest:
                add_log("❌ Pehle Target Group select karein!")
                return
            dest_id = dest["id"]
            dest_topic = dest.get("topic_id")
            use_bot = bool(db.get("bot_pool"))
            uploader, _ = await pick_next_uploader(dest_id, prefer_bot=use_bot)
        else:
            dest_topic = None

        headers = _build_http_headers(headers_json)
        parsed_path = urllib.parse.urlparse(clean_url).path
        url_base = os.path.basename(parsed_path) or f"Course_Video_{int(time.time())}.mp4"
        if "." not in url_base or url_base.lower().endswith(".m3u8"):
            url_base = os.path.splitext(url_base)[0] + ".mp4"
        final_name = sanitize_filename(custom_name, url_base, ".mp4")

        is_hls = ".m3u8" in clean_url.lower()
        if not is_hls:
            try:
                head_req = urllib.request.Request(clean_url, headers=headers, method="HEAD")
                with urllib.request.urlopen(head_req, timeout=12) as hresp:
                    ctype = (hresp.headers.get("Content-Type") or "").lower()
                    if "mpegurl" in ctype:
                        is_hls = True
            except Exception:
                pass

        if is_hls:
            add_log(f"🎬 Detecting HLS Course Stream: {final_name}...")
            segments = await asyncio.to_thread(_resolve_m3u8_segments, clean_url, headers)
            tot_segs = len(segments)
            add_log(f"📦 Found {tot_segs} stream segments. Downloading...")

            if to_telegram:
                os.makedirs(TEMP_DIR, exist_ok=True)
                target_file = os.path.join(TEMP_DIR, f"hls_{int(time.time())}.mp4")
                temp_hls_path = target_file
            else:
                os.makedirs(DOWNLOAD_DIR, exist_ok=True)
                target_file = os.path.join(DOWNLOAD_DIR, final_name)

            dl_bytes = 0
            start_t = time.time()
            with open(target_file, "wb") as out_f:
                for idx, seg_url in enumerate(segments, 1):
                    if not is_licensed():
                        raise asyncio.CancelledError("License expired")
                    if pause_event and not pause_event.is_set():
                        await pause_event.wait()
                    seg_data, _ = await asyncio.to_thread(_http_fetch_bytes, seg_url, headers, 25)
                    out_f.write(seg_data)
                    dl_bytes += len(seg_data)
                    pct = int((idx * 100) / tot_segs)
                    mb = dl_bytes / (1024 * 1024)
                    spd = mb / max(0.1, time.time() - start_t)
                    set_progress(pct if not to_telegram else pct // 2, f"⬇️ Stream {idx}/{tot_segs} ({mb:.1f} MB • {spd:.1f} MB/s)")
                    if idx % 10 == 0 or idx == tot_segs:
                        add_log(f"⬇️ Stream {idx}/{tot_segs} ({mb:.1f} MB) ⚡ {spd:.1f} MB/s")

            if not to_telegram:
                set_progress(100, f"✅ Saved: {final_name}")
                add_log(f"✅ Course Video Saved to Download/TGClone: {final_name}")
                return

            try:
                status_msg = await uploader.send_message(
                    dest_id,
                    f"📤 Uploading Course Video: **{final_name}**...",
                    reply_to=dest_topic
                )
            except Exception:
                status_msg = None

            async def _upd_grp(txt):
                if status_msg:
                    try:
                        await uploader.edit_message(dest_id, status_msg.id, txt)
                    except Exception:
                        pass

            ul_cb = make_progress_cb(f"⬆️ {final_name}", _upd_grp)
            with open(target_file, "rb") as rf:
                up = await upload_file(
                    uploader, rf, name=final_name,
                    progress_callback=ul_cb,
                    safe_mode=is_safe_mode()
                )
            cap = apply_caption_rules(os.path.splitext(final_name)[0], is_media=True)
            await uploader.send_file(
                dest_id,
                up,
                caption=cap,
                reply_to=dest_topic,
                supports_streaming=True,
                attributes=[
                    DocumentAttributeVideo(duration=0, w=0, h=0, supports_streaming=True),
                    DocumentAttributeFilename(file_name=final_name)
                ]
            )
            set_progress(100, f"✅ Uploaded: {final_name}")
            add_log(f"✅ Course Video Transferred -> {db['dest_chat']['title']}: {final_name}")

        else:
            req = urllib.request.Request(clean_url, headers=headers)
            resp = await asyncio.to_thread(urllib.request.urlopen, req, timeout=25)
            total_size = int(resp.headers.get("Content-Length") or 0)

            if not to_telegram:
                os.makedirs(DOWNLOAD_DIR, exist_ok=True)
                out_path = os.path.join(DOWNLOAD_DIR, final_name)
                dl_bytes = 0
                start_t = time.time()
                with open(out_path, "wb") as out_f:
                    while True:
                        if pause_event and not pause_event.is_set():
                            await pause_event.wait()
                        chunk = await asyncio.to_thread(resp.read, 256 * 1024)
                        if not chunk:
                            break
                        out_f.write(chunk)
                        dl_bytes += len(chunk)
                        mb = dl_bytes / (1024 * 1024)
                        spd = mb / max(0.1, time.time() - start_t)
                        pct = int((dl_bytes * 100) / total_size) if total_size > 0 else 50
                        set_progress(pct, f"⬇️ Saving {final_name} ({mb:.1f} MB • {spd:.1f} MB/s)")
                resp.close()
                set_progress(100, f"✅ Saved: {final_name}")
                add_log(f"✅ Saved to Download/TGClone: {final_name}")
                return

            if total_size > 0:
                try:
                    status_msg = await uploader.send_message(
                        dest_id,
                        f"⚡ RAM Streaming **{final_name}**...",
                        reply_to=dest_topic
                    )
                except Exception:
                    status_msg = None

                async def _upd_grp(txt):
                    if status_msg:
                        try:
                            await uploader.edit_message(dest_id, status_msg.id, txt)
                        except Exception:
                            pass

                async def _http_async_chunks():
                    try:
                        while True:
                            if not is_licensed():
                                raise asyncio.CancelledError("License expired")
                            if pause_event and not pause_event.is_set():
                                await pause_event.wait()
                            chunk = await asyncio.to_thread(resp.read, 512 * 1024)
                            if not chunk:
                                break
                            yield chunk
                    finally:
                        try:
                            resp.close()
                        except Exception:
                            pass

                ul_cb = make_progress_cb(f"⚡ {final_name}", _upd_grp)
                up = await stream_from_async_chunks(
                    uploader,
                    _http_async_chunks(),
                    total_size,
                    final_name,
                    progress_callback=ul_cb,
                    safe_mode=is_safe_mode()
                )
                cap = apply_caption_rules(os.path.splitext(final_name)[0], is_media=True)
                await uploader.send_file(
                    dest_id,
                    up,
                    caption=cap,
                    reply_to=dest_topic,
                    supports_streaming=True,
                    attributes=[
                        DocumentAttributeVideo(duration=0, w=0, h=0, supports_streaming=True),
                        DocumentAttributeFilename(file_name=final_name)
                    ]
                )
                set_progress(100, f"✅ RAM Streamed: {final_name}")
                add_log(f"✅ RAM Streamed (0 Storage) -> {db['dest_chat']['title']}: {final_name}")
            else:
                os.makedirs(TEMP_DIR, exist_ok=True)
                temp_hls_path = os.path.join(TEMP_DIR, f"ext_{int(time.time())}.mp4")
                with open(temp_hls_path, "wb") as out_f:
                    while True:
                        chunk = await asyncio.to_thread(resp.read, 256 * 1024)
                        if not chunk:
                            break
                        out_f.write(chunk)
                resp.close()
                ul_cb = make_progress_cb(f"⬆️ {final_name}")
                with open(temp_hls_path, "rb") as rf:
                    up = await upload_file(uploader, rf, name=final_name, progress_callback=ul_cb, safe_mode=is_safe_mode())
                cap = apply_caption_rules(os.path.splitext(final_name)[0], is_media=True)
                await uploader.send_file(
                    dest_id,
                    up,
                    caption=cap,
                    reply_to=dest_topic,
                    supports_streaming=True,
                    attributes=[
                        DocumentAttributeVideo(duration=0, w=0, h=0, supports_streaming=True),
                        DocumentAttributeFilename(file_name=final_name)
                    ]
                )
                set_progress(100, f"✅ Uploaded: {final_name}")
                add_log(f"✅ Uploaded -> {db['dest_chat']['title']}: {final_name}")

    except asyncio.CancelledError:
        add_log("🛑 External video transfer cancelled.")
    except Exception as e:
        add_log(f"❌ Course/URL Video Error: {e}")
    finally:
        if temp_hls_path and os.path.exists(temp_hls_path):
            try:
                os.remove(temp_hls_path)
            except Exception:
                pass
        if uploader and dest_id and status_msg:
            await delete_temp_status(uploader, dest_id, status_msg)
        last_finish_time = time.time()
        current_task = None


def ui_transfer_external_url(url, custom_name="", mode="telegram", headers_json=""):
    if is_drm_url(url):
        return json.dumps({"ok": False, "msg": "🔒 DRM Protected Stream (.tsc/DRM) download nahi ho sakta."})
    if (current_task and not current_task.done()) or monitor_busy:
        return json.dumps({"ok": False, "msg": "Another task is running!"})
    if (mode or "telegram").strip().lower() == "telegram" and not db.get("dest_chat"):
        return json.dumps({"ok": False, "msg": "Pehle Target Group select karein!"})

    async def _prep():
        global current_task
        current_task = asyncio.create_task(
            run_external_url_transfer(url, custom_name, mode, headers_json)
        )
        return {"ok": True, "msg": "🚀 Video transfer started!"}

    try:
        return json.dumps(run_coro(_prep(), 15))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


# ---------------- IN-APP OWNER ADMIN PANEL (ZERO SUPABASE WEBSITE NEEDED) ----------------
def _check_admin_pass(secret_str):
    sec = (secret_str or "").strip()
    return bool(ADMIN_SECRET and sec == ADMIN_SECRET)


def ui_admin_verify(secret_str):
    if _check_admin_pass(secret_str):
        return json.dumps({"ok": True, "msg": "👑 Owner Admin Verified!"})
    return json.dumps({"ok": False, "msg": "❌ Wrong Admin Password!"})


def ui_admin_create_token(secret_str, hours_str, label_str):
    if not _check_admin_pass(secret_str):
        return json.dumps({"ok": False, "msg": "❌ Wrong Admin Password!"})
    if not SUPABASE_URL or not SUPABASE_KEY:
        return json.dumps({"ok": False, "msg": "Supabase URL/Key missing in APK!"})

    try:
        hrs = int(str(hours_str or "0").strip() or 0)
        lbl = (label_str or "").strip() or ("Lifetime" if hrs == 0 else f"{hrs}h Plan")
        rand_hex = "".join(random.choice("ABCDEFGHJKLMNPQRSTUVWXYZ23456789") for _ in range(8))
        new_tok = f"TG-{rand_hex}"

        rows = _sb_request(
            "POST",
            "app_licenses",
            {
                "token": new_tok,
                "duration_hours": hrs,
                "label": lbl,
                "is_revoked": False
            }
        )
        if not rows:
            return json.dumps({"ok": False, "msg": "Token create nahi hua (Check Supabase permissions)."})
        add_log(f"👑 Created Token: {new_tok} ({lbl})")
        return json.dumps({
            "ok": True,
            "token": new_tok,
            "label": lbl,
            "msg": f"✅ Created & Copied: {new_tok} ({lbl})"
        })
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


def ui_admin_list_tokens(secret_str):
    if not _check_admin_pass(secret_str):
        return json.dumps({"ok": False, "msg": "❌ Wrong Admin Password!", "items": []})
    if not SUPABASE_URL or not SUPABASE_KEY:
        return json.dumps({"ok": False, "msg": "Supabase URL/Key missing!", "items": []})

    try:
        rows = _sb_request("GET", "app_licenses?select=*&order=created_at.desc&limit=50")
        now_ts = now_server_ts()
        items = []
        for r in (rows or []):
            tok = r.get("token", "")
            lbl = r.get("label") or f"{r.get('duration_hours', 0)}h"
            dev_id = (r.get("device_id") or "").strip()
            dev_name = (r.get("device_name") or "").strip()
            revoked = bool(r.get("is_revoked", False))
            exp_ts = _parse_iso_ts(r.get("expires_at"))

            if revoked:
                st = "🚫 Revoked"
            elif not dev_id:
                st = "⚪ Unused"
            elif exp_ts > 0 and now_ts >= exp_ts:
                st = "⏰ Expired"
            else:
                st = f"🟢 Active ({format_remaining_time(exp_ts)})"

            items.append({
                "token": tok,
                "label": lbl,
                "status": st,
                "device_name": dev_name or ("Locked" if dev_id else "Not locked yet"),
                "locked": bool(dev_id),
                "revoked": revoked
            })
        return json.dumps({"ok": True, "items": items})
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e), "items": []})


def ui_admin_manage_token(secret_str, token_str, action):
    if not _check_admin_pass(secret_str):
        return json.dumps({"ok": False, "msg": "❌ Wrong Admin Password!"})
    tok = (token_str or "").strip().upper()
    if not tok:
        return json.dumps({"ok": False, "msg": "Token missing!"})

    try:
        q_tok = urllib.parse.quote(tok, safe="")
        act = (action or "").strip().lower()
        if act == "reset_device":
            _sb_request(
                "PATCH",
                f"app_licenses?token=eq.{q_tok}",
                {"device_id": None, "device_name": ""}
            )
            return json.dumps({"ok": True, "msg": f"🔓 Device lock reset for {tok}!"})
        elif act == "revoke":
            _sb_request(
                "PATCH",
                f"app_licenses?token=eq.{q_tok}",
                {"is_revoked": True}
            )
            return json.dumps({"ok": True, "msg": f"🚫 Revoked {tok}!"})
        elif act == "unrevoke":
            _sb_request(
                "PATCH",
                f"app_licenses?token=eq.{q_tok}",
                {"is_revoked": False}
            )
            return json.dumps({"ok": True, "msg": f"✅ Restored {tok}!"})
        elif act == "delete":
            _sb_request("DELETE", f"app_licenses?token=eq.{q_tok}")
            return json.dumps({"ok": True, "msg": f"🗑️ Deleted {tok}!"})
        return json.dumps({"ok": False, "msg": "Unknown action"})
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


# ---------------- IN-APP TELEGRAM CHATS BROWSER & LOCAL LOOPBACK STREAMER ----------------
from collections import OrderedDict
from telethon.tl.functions.channels import JoinChannelRequest, LeaveChannelRequest
from telethon.tl.functions.messages import UpdatePinnedMessageRequest
from telethon.tl.functions.account import UpdateNotifySettingsRequest
from telethon.tl.types import (
    InputPeerNotifySettings,
    InputMessagesFilterVideo,
    InputMessagesFilterDocument,
    InputMessagesFilterPhotos,
    InputMessagesFilterPinned,
)

thumb_bytes_cache = OrderedDict()     # (acc_id, chat_id, msg_id, full_img) -> bytes
STREAM_BLOCK_SIZE = 512 * 1024        # 512 KB (exact multiple of 4096 for MTProto alignment)
stream_block_cache = OrderedDict()    # (acc_id, chat_id, msg_id, block_idx) -> bytes
stream_inflight_locks = {}            # key -> asyncio.Lock
dialogs_preload_running = False


async def get_browser_client(acc_id=""):
    target_id = str(acc_id or "").strip()
    active_id = str(db.get("active_account_id") or "").strip()
    upload_id = str(db.get("upload_account_id") or "").strip()

    if not target_id or target_id == active_id:
        if await ensure_user_connected():
            return user_client, active_id
        return None, ""

    if target_id == upload_id:
        ucli = await ensure_linked_uploader_connected()
        if ucli:
            return ucli, upload_id

    existing = chat_browser_clients.get(target_id)
    if existing:
        try:
            if not existing.is_connected():
                await existing.connect()
            if await existing.is_user_authorized():
                return existing, target_id
        except Exception:
            pass

    acc_entry = None
    for a in db.get("accounts", []):
        if str(a.get("id")) == target_id:
            acc_entry = a
            break
    if not acc_entry or not acc_entry.get("session"):
        if await ensure_user_connected():
            return user_client, active_id
        return None, ""

    aid, ahash = get_effective_api()
    if not aid or not ahash:
        return None, ""

    cli = TelegramClient(StringSession(acc_entry["session"]), aid, ahash)
    await cli.connect()
    if not await cli.is_user_authorized():
        return None, ""
    chat_browser_clients[target_id] = cli
    return cli, target_id


def _format_duration(sec_val):
    try:
        s = int(sec_val or 0)
        if s <= 0:
            return ""
        h, rem = divmod(s, 3600)
        m, sec = divmod(rem, 60)
        if h > 0:
            return f"{h}:{m:02d}:{sec:02d}"
        return f"{m}:{sec:02d}"
    except Exception:
        return ""


async def _fetch_aligned_stream_block(cli, resolved_acc, chat_id, msg_id, doc, block_idx):
    """
    Fetches an exact 512 KB aligned block from Telegram MTProto (offset % 4096 == 0)
    and stores it in a bounded RAM LRU cache (~32 MB max) so MediaPlayer seeking &
    moov-atom probing never hit Telethon alignment errors or re-download data.
    """
    bkey = (resolved_acc, chat_id, msg_id, block_idx)
    cached = stream_block_cache.get(bkey)
    if cached is not None:
        stream_block_cache.move_to_end(bkey)
        return cached

    lock = stream_inflight_locks.get(bkey)
    if lock is None:
        lock = asyncio.Lock()
        stream_inflight_locks[bkey] = lock

    async with lock:
        cached2 = stream_block_cache.get(bkey)
        if cached2 is not None:
            stream_block_cache.move_to_end(bkey)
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
            # Ensure cur_off is always 4096-byte aligned
            aligned_off = (cur_off // 4096) * 4096
            trim_head = cur_off - aligned_off
            rem_len = want_len - len(buf) + trim_head
            # Round limit up to 4096 multiple for strict MTProto compatibility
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
                    await asyncio.sleep(0.4)
            except Exception as e:
                wait_s = get_flood_wait_seconds(e)
                if wait_s is not None:
                    await asyncio.sleep(min(wait_s + 1, 15))
                else:
                    retries += 1
                    await asyncio.sleep(0.4)

        data = bytes(buf)
        if data:
            stream_block_cache[bkey] = data
            while len(stream_block_cache) > 64:
                stream_block_cache.popitem(last=False)
        stream_inflight_locks.pop(bkey, None)
        return data


async def _prefetch_next_blocks(cli, resolved_acc, chat_id, msg_id, doc, start_block, count=2):
    total_size = int(getattr(doc, "size", 0) or 0)
    max_block = (total_size - 1) // STREAM_BLOCK_SIZE
    for b in range(start_block, min(max_block + 1, start_block + count)):
        bkey = (resolved_acc, chat_id, msg_id, b)
        if bkey not in stream_block_cache and bkey not in stream_inflight_locks:
            try:
                await _fetch_aligned_stream_block(cli, resolved_acc, chat_id, msg_id, doc, b)
            except Exception:
                break


async def _handle_stream_http_client(reader, writer):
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
        acc_id = (qs.get("acc_id") or [""])[0]
        chat_id = int((qs.get("chat_id") or ["0"])[0])
        msg_id = int((qs.get("msg_id") or ["0"])[0])
        full_img = (qs.get("full") or ["0"])[0] == "1"

        cli, resolved_acc = await get_browser_client(acc_id)
        if not cli:
            writer.write(b"HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            await writer.drain()
            return

        # Endpoint 1: Photo / Video Thumbnail Preview in RAM
        if parsed.path == "/thumb":
            tkey = (resolved_acc, chat_id, msg_id, full_img)
            img_data = thumb_bytes_cache.get(tkey)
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
                    thumb_bytes_cache[tkey] = img_data
                    while len(thumb_bytes_cache) > 160:
                        thumb_bytes_cache.popitem(last=False)
            else:
                thumb_bytes_cache.move_to_end(tkey)

            if not img_data:
                writer.write(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                await writer.drain()
                return

            resp_hdr = (
                f"HTTP/1.1 200 OK\r\n"
                f"Content-Type: image/jpeg\r\n"
                f"Content-Length: {len(img_data)}\r\n"
                f"Connection: close\r\n\r\n"
            ).encode("utf-8")
            writer.write(resp_hdr)
            if method != "HEAD":
                writer.write(img_data)
            await writer.drain()
            return

        # Endpoint 2: HTTP Range Video Streamer with 512 KB Aligned Block Cache
        if parsed.path != "/stream":
            writer.write(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
            await writer.drain()
            return

        cache_key = (resolved_acc, chat_id, msg_id)
        doc = stream_doc_cache.get(cache_key)
        if not doc:
            msg = await cli.get_messages(chat_id, ids=msg_id)
            if not msg or not getattr(msg, "document", None):
                writer.write(b"HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                await writer.drain()
                return
            doc = msg.document
            if len(stream_doc_cache) > 80:
                stream_doc_cache.pop(next(iter(stream_doc_cache)))
            stream_doc_cache[cache_key] = doc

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
                resp_hdr = (
                    f"HTTP/1.1 416 Range Not Satisfiable\r\n"
                    f"Content-Range: bytes */{total_size}\r\n"
                    f"Connection: close\r\n\r\n"
                ).encode("utf-8")
                writer.write(resp_hdr)
                await writer.drain()
                return

        length = (end - start) + 1
        if is_partial:
            resp_hdr = (
                f"HTTP/1.1 206 Partial Content\r\n"
                f"Content-Type: {mime}\r\n"
                f"Accept-Ranges: bytes\r\n"
                f"Content-Length: {length}\r\n"
                f"Content-Range: bytes {start}-{end}/{total_size}\r\n"
                f"Connection: close\r\n\r\n"
            ).encode("utf-8")
        else:
            resp_hdr = (
                f"HTTP/1.1 200 OK\r\n"
                f"Content-Type: {mime}\r\n"
                f"Accept-Ranges: bytes\r\n"
                f"Content-Length: {length}\r\n"
                f"Connection: close\r\n\r\n"
            ).encode("utf-8")

        writer.write(resp_hdr)
        await writer.drain()

        if method == "HEAD":
            return

        cur_pos = start
        while cur_pos <= end:
            blk_idx = cur_pos // STREAM_BLOCK_SIZE
            blk_offset = cur_pos % STREAM_BLOCK_SIZE
            blk_data = await _fetch_aligned_stream_block(cli, resolved_acc, chat_id, msg_id, doc, blk_idx)
            if not blk_data or blk_offset >= len(blk_data):
                break

            take_end = min(len(blk_data), blk_offset + (end - cur_pos + 1))
            slice_bytes = blk_data[blk_offset:take_end]
            if not slice_bytes:
                break

            writer.write(slice_bytes)
            await writer.drain()
            cur_pos += len(slice_bytes)

            # Prefetch next 2 blocks in background when streaming forward
            if (cur_pos - start) >= STREAM_BLOCK_SIZE:
                asyncio.create_task(_prefetch_next_blocks(cli, resolved_acc, chat_id, msg_id, doc, blk_idx + 1, 2))

    except (ConnectionResetError, BrokenPipeError, asyncio.CancelledError):
        pass
    except Exception:
        pass
    finally:
        try:
            writer.close()
        except Exception:
            pass


async def start_local_stream_server():
    global stream_server_port
    try:
        server = await asyncio.start_server(_handle_stream_http_client, "127.0.0.1", 0)
        sock = server.sockets[0]
        stream_server_port = int(sock.getsockname()[1])
        async with server:
            await server.serve_forever()
    except Exception as e:
        add_log(f"⚠️ Local player server warn: {e}")


def _classify_entity_dialog(ent, is_chan_flag=False, is_grp_flag=False):
    is_forum = bool(getattr(ent, "forum", False))
    if getattr(ent, "broadcast", False) or (is_chan_flag and not is_grp_flag and not getattr(ent, "megagroup", False)):
        return "channel", is_forum
    if getattr(ent, "megagroup", False) or is_grp_flag or hasattr(ent, "participants_count"):
        return "group", is_forum
    return "private", False


async def _fetch_all_dialogs_for_client(cli, resolved_id):
    out = []
    seen_ids = set()

    async def _collect_folder(folder_id, is_archived):
        try:
            async for d in cli.iter_dialogs(limit=None, folder=folder_id):
                cid_s = str(d.id)
                if cid_s in seen_ids:
                    continue
                seen_ids.add(cid_s)

                ctype, is_forum = _classify_entity_dialog(d.entity, d.is_channel, d.is_group)
                title = (d.name or cid_s).strip()

                last_txt = ""
                last_time = ""
                if getattr(d, "message", None):
                    m = d.message
                    if getattr(m, "date", None):
                        try:
                            last_time = m.date.astimezone().strftime("%H:%M")
                        except Exception:
                            pass
                    if getattr(m, "video", None) or is_video_message(m):
                        last_txt = "🎬 Video" + (f": {m.text.splitlines()[0][:35]}" if (m.text or "").strip() else "")
                    elif getattr(m, "photo", None):
                        last_txt = "🖼️ Photo"
                    elif getattr(m, "document", None):
                        fname = getattr(getattr(m, "file", None), "name", None) or "File"
                        last_txt = f"📄 {fname[:35]}"
                    elif (m.text or "").strip():
                        last_txt = m.text.strip().splitlines()[0][:45]

                out.append({
                    "id": cid_s,
                    "title": title,
                    "username": getattr(d.entity, "username", None) or "",
                    "type": ctype,
                    "is_forum": is_forum,
                    "archived": is_archived,
                    "pinned": bool(getattr(d, "pinned", False)),
                    "unread": int(getattr(d, "unread_count", 0) or 0),
                    "last_msg": last_txt,
                    "last_time": last_time,
                    "restricted": bool(getattr(d.entity, "noforwards", False))
                })
        except Exception:
            pass

    await _collect_folder(0, False)
    await _collect_folder(1, True)

    cache_map = db.setdefault("cached_dialogs", {})
    cache_map[str(resolved_id)] = out
    save_db()
    return out


async def _preload_all_accounts_dialogs_bg():
    global dialogs_preload_running
    if dialogs_preload_running:
        return
    dialogs_preload_running = True
    try:
        await asyncio.sleep(1.5)
        if not is_licensed():
            return
        accs = list(db.get("accounts") or [])
        if not accs and db.get("session"):
            cli, rid = await get_browser_client("")
            if cli and rid:
                items = await _fetch_all_dialogs_for_client(cli, rid)
                add_log(f"💬 Preloaded {len(items)} chats & channels!")
            return

        for a in accs:
            aid_s = str(a.get("id") or "")
            if not aid_s:
                continue
            try:
                cli, rid = await get_browser_client(aid_s)
                if cli and rid:
                    items = await _fetch_all_dialogs_for_client(cli, rid)
                    add_log(f"💬 Preloaded {len(items)} chats ({a.get('name', rid)})")
            except Exception:
                continue
    finally:
        dialogs_preload_running = False


def ui_chat_get_dialogs(acc_id="", filter_type="all", search_q="", use_cache_only="false"):
    """
    Returns preloaded cached dialogs instantaneously (0ms) when requested,
    or syncs fresh from Telegram (Main + Archived, limit=None) and updates cache.
    """
    cache_only = str(use_cache_only).lower() in ("true", "1", "yes")
    ftype = (filter_type or "all").strip().lower()
    raw_q = (search_q or "").strip()
    q = raw_q.lower()

    def _filter_list(items):
        res_list = []
        for item in items:
            ctype = item.get("type", "group")
            is_arch = bool(item.get("archived", False))
            if ftype == "archived":
                if not is_arch:
                    continue
            elif ftype in ("channel", "group", "private"):
                if ctype != ftype:
                    continue
            title = item.get("title", "")
            uname = item.get("username", "").lower()
            cid_s = item.get("id", "")
            if q and (q not in title.lower()) and (q not in uname) and (q not in cid_s):
                continue
            res_list.append(item)
        return res_list

    if cache_only:
        target_id = str(acc_id or db.get("active_account_id") or "").strip()
        cached_all = (db.get("cached_dialogs") or {}).get(target_id, [])
        return json.dumps({
            "ok": True,
            "acc_id": target_id,
            "from_cache": True,
            "total_count": len(cached_all),
            "stream_port": stream_server_port,
            "chats": _filter_list(cached_all)
        })

    async def _fetch():
        cli, resolved_id = await get_browser_client(acc_id)
        if not cli:
            return {"ok": False, "msg": "Please login Telegram first!", "acc_id": "", "chats": []}

        all_items = await _fetch_all_dialogs_for_client(cli, resolved_id)
        filtered = _filter_list(all_items)
        seen_ids = {x["id"] for x in filtered}

        # Direct resolve if user searched a link, @username, or channel ID
        if raw_q:
            try:
                target_ent = None
                m = LINK_PATTERN.search(raw_q)
                if m:
                    cid = int(f"-100{m.group(1)}")
                    target_ent = await cli.get_entity(cid)
                elif re.fullmatch(r"-?\d+", raw_q):
                    target_ent = await cli.get_entity(int(raw_q))
                elif "t.me/" in q or raw_q.startswith("@"):
                    clean = raw_q.replace("https://t.me/", "").replace("http://t.me/", "").strip("/@").split("/")[0]
                    if clean and clean.lower() != "c":
                        target_ent = await cli.get_entity(clean)

                if target_ent is not None:
                    full_id = int(f"-100{target_ent.id}") if (hasattr(target_ent, "broadcast") or hasattr(target_ent, "megagroup")) else int(target_ent.id)
                    if str(full_id) not in seen_ids:
                        ctype, is_forum = _classify_entity_dialog(target_ent)
                        title = (getattr(target_ent, "title", None) or f"{getattr(target_ent, 'first_name', '')} {getattr(target_ent, 'last_name', '')}").strip() or str(full_id)
                        filtered.insert(0, {
                            "id": str(full_id),
                            "title": title,
                            "username": getattr(target_ent, "username", None) or "",
                            "type": ctype,
                            "is_forum": is_forum,
                            "archived": False,
                            "pinned": False,
                            "unread": 0,
                            "last_msg": "🔗 Direct Channel / Chat Match",
                            "last_time": "",
                            "restricted": bool(getattr(target_ent, "noforwards", False))
                        })
            except Exception:
                pass

        return {
            "ok": True,
            "acc_id": resolved_id,
            "from_cache": False,
            "total_count": len(all_items),
            "stream_port": stream_server_port,
            "chats": filtered
        }

    try:
        return json.dumps(run_coro(_fetch(), 45))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e), "acc_id": "", "chats": []})


def ui_chat_get_messages(acc_id="", chat_id="", offset_id=0, topic_id=0, media_filter="all", search_q="", limit=40):
    async def _fetch():
        cli, resolved_id = await get_browser_client(acc_id)
        if not cli:
            return {"ok": False, "msg": "Account not connected!", "messages": []}

        cid = int(str(chat_id).strip())
        ent = await cli.get_entity(cid)
        chat_title = getattr(ent, "title", None) or (
            f"{getattr(ent, 'first_name', '')} {getattr(ent, 'last_name', '')}".strip() or str(cid)
        )
        uname = getattr(ent, "username", None) or ""
        members_cnt = getattr(ent, "participants_count", None) or 0
        is_forum = bool(getattr(ent, "forum", False))
        is_left = bool(getattr(ent, "left", False))
        is_restricted = bool(getattr(ent, "noforwards", False))

        sub_info_parts = []
        if members_cnt:
            sub_info_parts.append(f"{members_cnt:,} members")
        elif getattr(ent, "status", None):
            st_name = type(ent.status).__name__.replace("UserStatus", "")
            if st_name:
                sub_info_parts.append(st_name)
        if is_restricted:
            sub_info_parts.append("🔒 Protected")
        if uname:
            sub_info_parts.append(f"@{uname}")

        topics_out = []
        if is_forum:
            try:
                tres = await cli(GetForumTopicsRequest(
                    channel=cid, offset_date=0, offset_id=0, offset_topic=0, limit=100
                ))
                for t in tres.topics:
                    topics_out.append({
                        "id": int(t.id),
                        "title": getattr(t, "title", f"Topic #{t.id}")
                    })
            except Exception:
                pass

        pinned_preview = ""
        try:
            pin_list = await cli.get_messages(cid, filter=InputMessagesFilterPinned(), limit=1)
            if pin_list and len(pin_list) > 0:
                pmsg = pin_list[0]
                ptxt = (pmsg.text or "").strip().splitlines()[0][:55] if (pmsg.text or "").strip() else "Pinned Media"
                pinned_preview = f"📌 #{int(pmsg.id)}: {ptxt}"
        except Exception:
            pass

        kwargs = {"limit": int(limit)}
        if int(offset_id or 0) > 0:
            kwargs["offset_id"] = int(offset_id)
        if int(topic_id or 0) > 0:
            kwargs["reply_to"] = int(topic_id)

        mfilter = (media_filter or "all").strip().lower()
        if mfilter == "video":
            kwargs["filter"] = InputMessagesFilterVideo()
        elif mfilter == "file":
            kwargs["filter"] = InputMessagesFilterDocument()
        elif mfilter == "photo":
            kwargs["filter"] = InputMessagesFilterPhotos()

        sq = (search_q or "").strip()
        if sq:
            kwargs["search"] = sq

        raw_msgs = []
        async for m in cli.iter_messages(cid, **kwargs):
            if m.action:
                continue

            sender_name = ""
            if m.out:
                sender_name = "You"
            elif getattr(m, "sender", None):
                s = m.sender
                sender_name = getattr(s, "title", None) or (
                    f"{getattr(s, 'first_name', '')} {getattr(s, 'last_name', '')}".strip()
                )
            if not sender_name:
                sender_name = chat_title

            fwd_from = ""
            if getattr(m, "fwd_from", None):
                fwd_from = getattr(m.fwd_from, "from_name", None) or "Forwarded Channel/User"

            reply_preview = ""
            if getattr(m, "reply_to", None) and getattr(m.reply_to, "reply_to_msg_id", None):
                r_mid = int(m.reply_to.reply_to_msg_id)
                if r_mid != int(topic_id or 0):
                    reply_preview = f"Reply to #{r_mid}"

            t_str = ""
            if getattr(m, "date", None):
                try:
                    t_str = m.date.astimezone().strftime("%d/%m %H:%M")
                except Exception:
                    pass

            mtype = ""
            fname = ""
            sz_mb = 0.0
            dur_str = ""
            has_thumb = False

            is_m = bool(m.media and not isinstance(m.media, MessageMediaWebPage))
            if is_m:
                if m.video or is_video_message(m):
                    mtype = "video"
                    sz_mb = round((getattr(getattr(m, "file", None), "size", 0) or 0) / (1024 * 1024), 1)
                    fname = getattr(getattr(m, "file", None), "name", None) or f"Video_{m.id}.mp4"
                    dur_str = _format_duration(getattr(getattr(m, "file", None), "duration", 0))
                    has_thumb = bool(getattr(getattr(m, "document", None), "thumbs", None))
                    if getattr(m, "document", None):
                        stream_doc_cache[(resolved_id, cid, int(m.id))] = m.document
                elif m.document:
                    mtype = "file"
                    sz_mb = round((getattr(getattr(m, "file", None), "size", 0) or 0) / (1024 * 1024), 1)
                    fname = getattr(getattr(m, "file", None), "name", None) or f"File_{m.id}"
                    has_thumb = bool(getattr(m.document, "thumbs", None))
                elif m.photo:
                    mtype = "photo"
                    fname = f"Photo_{m.id}.jpg"
                    has_thumb = True

            raw_cid = str(cid)
            if uname:
                msg_link = f"https://t.me/{uname}/{m.id}"
            elif raw_cid.startswith("-100"):
                msg_link = f"https://t.me/c/{raw_cid[4:]}/{m.id}"
            else:
                msg_link = ""

            raw_msgs.append({
                "id": int(m.id),
                "out": bool(m.out),
                "sender": sender_name[:32],
                "fwd_from": fwd_from[:36],
                "reply_preview": reply_preview,
                "time": t_str,
                "text": (m.text or "").strip(),
                "media_type": mtype,
                "file_name": fname,
                "size_mb": sz_mb,
                "duration": dur_str,
                "has_thumb": has_thumb,
                "msg_link": msg_link,
                "views": int(getattr(m, "views", 0) or 0)
            })

        raw_msgs.reverse()  # Oldest at top, newest at bottom
        return {
            "ok": True,
            "acc_id": resolved_id,
            "chat_id": str(cid),
            "chat_title": chat_title,
            "sub_info": " • ".join(sub_info_parts),
            "is_forum": is_forum,
            "is_left": is_left,
            "topics": topics_out,
            "pinned_preview": pinned_preview,
            "stream_port": stream_server_port,
            "messages": raw_msgs
        }

    try:
        return json.dumps(run_coro(_fetch(), 40))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e), "messages": []})


def ui_chat_send_text(acc_id="", chat_id="", text="", reply_to_id=0):
    body = (text or "").strip()
    if not body:
        return json.dumps({"ok": False, "msg": "Message khali hai!"})

    async def _send():
        cli, _ = await get_browser_client(acc_id)
        if not cli:
            return {"ok": False, "msg": "Account not connected!"}
        cid = int(str(chat_id).strip())
        r_id = int(reply_to_id or 0) or None
        await cli.send_message(cid, body, reply_to=r_id)
        return {"ok": True, "msg": "Sent!"}

    try:
        return json.dumps(run_coro(_send(), 20))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


def ui_chat_send_file(acc_id="", chat_id="", file_path="", caption="", reply_to_id=0):
    fpath = (file_path or "").strip()
    if not fpath or not os.path.exists(fpath):
        return json.dumps({"ok": False, "msg": "File nahi mili!"})

    async def _send_file():
        cli, _ = await get_browser_client(acc_id)
        if not cli:
            return {"ok": False, "msg": "Account not connected!"}
        cid = int(str(chat_id).strip())
        r_id = int(reply_to_id or 0) or None
        fname = os.path.basename(fpath)
        cap = (caption or "").strip()
        add_log(f"📤 Sending file to chat: {fname}...")
        cb = make_progress_cb(f"📤 {fname}")
        await cli.send_file(
            cid,
            fpath,
            caption=cap,
            reply_to=r_id,
            supports_streaming=fname.lower().endswith((".mp4", ".mkv", ".mov", ".webm")),
            progress_callback=cb
        )
        set_progress(100, f"✅ Sent: {fname}")
        try:
            os.remove(fpath)
        except Exception:
            pass
        return {"ok": True, "msg": f"✅ Sent: {fname}"}

    try:
        return json.dumps(run_coro(_send_file(), 180))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


def ui_chat_msg_action(acc_id="", chat_id="", msg_id=0, action="", extra_arg=""):
    async def _act():
        cli, _ = await get_browser_client(acc_id)
        if not cli:
            return {"ok": False, "msg": "Account not connected!"}
        cid = int(str(chat_id).strip())
        mid = int(msg_id or 0)
        act = (action or "").strip().lower()

        if act == "delete":
            await cli.delete_messages(cid, [mid])
            return {"ok": True, "msg": "🗑️ Message deleted!"}
        elif act == "edit":
            new_txt = (extra_arg or "").strip()
            if not new_txt:
                return {"ok": False, "msg": "New text khali hai!"}
            await cli.edit_message(cid, mid, new_txt)
            return {"ok": True, "msg": "✏️ Message edited!"}
        elif act == "pin":
            await cli(UpdatePinnedMessageRequest(peer=cid, id=mid, silent=True))
            return {"ok": True, "msg": "📌 Message pinned!"}
        elif act == "forward":
            target_cid = int(str(extra_arg).strip())
            await cli.forward_messages(target_cid, [mid], cid)
            return {"ok": True, "msg": "↪️ Forwarded!"}
        elif act == "join":
            await cli(JoinChannelRequest(cid))
            return {"ok": True, "msg": "✅ Joined channel/group!"}
        elif act == "leave":
            await cli(LeaveChannelRequest(cid))
            return {"ok": True, "msg": "🚪 Left channel/group!"}
        elif act == "mute":
            await cli(UpdateNotifySettingsRequest(
                peer=cid,
                settings=InputPeerNotifySettings(mute_until=2147483647)
            ))
            return {"ok": True, "msg": "🔇 Chat muted!"}
        elif act == "unmute":
            await cli(UpdateNotifySettingsRequest(
                peer=cid,
                settings=InputPeerNotifySettings(mute_until=0)
            ))
            return {"ok": True, "msg": "🔔 Chat unmuted!"}
        return {"ok": False, "msg": "Unknown action"}

    try:
        return json.dumps(run_coro(_act(), 25))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


async def _run_chat_media_transfer(acc_id, src_chat_id, msg_id, mode, custom_name):
    global current_task, last_finish_time
    pause_event.set()
    status_msg = None
    uploader = None
    dest_id = None

    try:
        cli, _ = await get_browser_client(acc_id)
        if not cli:
            add_log("❌ Source account not connected!")
            return

        msg = await cli.get_messages(src_chat_id, ids=msg_id)
        if not msg or not msg.media or isinstance(msg.media, MessageMediaWebPage):
            add_log("❌ Media message nahi mila!")
            return

        to_telegram = (mode or "telegram").strip().lower() == "telegram"
        if not to_telegram:
            os.makedirs(DOWNLOAD_DIR, exist_ok=True)
            ext = (getattr(msg.file, "ext", None) or (".jpg" if msg.photo else ".mp4")).lower()
            if msg.video or ext in (".mkv", ".mov", ".webm", ".avi"):
                ext = ".mp4"
            default_fname = getattr(msg.file, "name", None) or f"TG_{msg_id}_{int(time.time())}{ext}"
            final_fname = sanitize_filename(custom_name, default_fname, ext)
            out_path = os.path.join(DOWNLOAD_DIR, final_fname)
            dl_cb = make_progress_cb(f"⬇️ {final_fname}")
            if msg.document:
                with open(out_path, "wb") as out:
                    await download_file(
                        cli, msg.document, out,
                        progress_callback=dl_cb,
                        wait_callback=make_wait_cb(),
                        safe_mode=is_safe_mode()
                    )
            else:
                out_path = await cli.download_media(msg, file=out_path, progress_callback=dl_cb)
            set_progress(100, f"✅ Saved: {os.path.basename(out_path)}")
            add_log(f"✅ Saved to Download/TGClone: {os.path.basename(out_path)}")
            return

        dest = db.get("dest_chat")
        if not dest:
            add_log("❌ Pehle Clone tab me Target Group select karein!")
            return

        dest_id = dest["id"]
        dest_topic = dest.get("topic_id")
        use_bot = bool(db.get("bot_pool"))
        uploader, is_bot_up = await pick_next_uploader(dest_id, prefer_bot=use_bot)
        safe = is_safe_mode()

        orig_ext = (getattr(msg.file, "ext", None) or (".jpg" if msg.photo else ".mp4")).lower()
        orig_name = getattr(msg.file, "name", None) or f"Video_{msg.id}{orig_ext}"
        is_video = is_video_message(msg)
        default_up_name = f"{os.path.splitext(orig_name)[0]}.mp4" if (is_video and orig_ext != ".mp4") else orig_name
        upload_name = sanitize_filename(custom_name, default_up_name, ".mp4" if is_video else orig_ext)
        clean_caption = apply_caption_rules(msg.text or "", is_media=True)

        try:
            status_msg = await uploader.send_message(
                dest_id,
                f"⚡ RAM Streaming **{upload_name}**...",
                reply_to=dest_topic
            )
        except Exception:
            status_msg = None

        async def _upd_grp(txt):
            if status_msg:
                try:
                    await uploader.edit_message(dest_id, status_msg.id, txt)
                except Exception:
                    pass

        send_kwargs = {"caption": clean_caption, "reply_to": dest_topic}
        if msg.document:
            attrs = []
            has_vid_attr = False
            for a in (getattr(msg.document, "attributes", None) or []):
                if isinstance(a, DocumentAttributeVideo):
                    has_vid_attr = True
                    attrs.append(DocumentAttributeVideo(
                        duration=a.duration, w=a.w, h=a.h,
                        round_message=getattr(a, "round_message", False),
                        supports_streaming=True
                    ))
                elif not isinstance(a, DocumentAttributeFilename):
                    attrs.append(a)
            if is_video and not has_vid_attr:
                attrs.append(DocumentAttributeVideo(duration=0, w=0, h=0, supports_streaming=True))
            attrs.append(DocumentAttributeFilename(file_name=upload_name))
            send_kwargs["attributes"] = attrs
            send_kwargs["supports_streaming"] = is_video

            if getattr(msg.document, "thumbs", None):
                try:
                    tbuf = io.BytesIO()
                    await cli.download_media(msg, thumb=-1, file=tbuf)
                    if tbuf.tell() > 0:
                        tbuf.seek(0)
                        tbuf.name = "thumb.jpg"
                        send_kwargs["thumb"] = tbuf
                except Exception:
                    pass

            stream_cb = make_progress_cb(f"⚡ {upload_name} RAM", _upd_grp)
            up = await stream_transfer_file(
                cli, uploader, msg.document,
                file_name=upload_name,
                progress_callback=stream_cb,
                safe_mode=safe
            )
            await uploader.send_file(dest_id, up, **send_kwargs)
        else:
            pbuf = io.BytesIO()
            await cli.download_media(msg, file=pbuf)
            pbuf.seek(0)
            pbuf.name = upload_name
            await uploader.send_file(dest_id, pbuf, **send_kwargs)

        set_progress(100, f"✅ Sent: {upload_name}")
        add_log(f"✅ Streamed -> {dest['title']}: {upload_name} (0 Storage)")
    except asyncio.CancelledError:
        add_log("🛑 Transfer cancelled.")
    except Exception as e:
        add_log(f"❌ Chat transfer error: {e}")
    finally:
        if uploader and dest_id and status_msg:
            await delete_temp_status(uploader, dest_id, status_msg)
        last_finish_time = time.time()
        current_task = None


def ui_chat_transfer_msg(acc_id="", chat_id="", msg_id=0, mode="telegram", custom_name=""):
    if (current_task and not current_task.done()) or monitor_busy:
        return json.dumps({"ok": False, "msg": "Another transfer is running!"})
    if (mode or "telegram").strip().lower() == "telegram" and not db.get("dest_chat"):
        return json.dumps({"ok": False, "msg": "Pehle 🎯 Clone tab me Target Group select karein!"})

    async def _prep():
        global current_task
        current_task = asyncio.create_task(
            _run_chat_media_transfer(acc_id, int(str(chat_id).strip()), int(msg_id), mode, custom_name)
        )
        return {"ok": True, "msg": "🚀 Started! Top bar me progress dekhein."}

    try:
        return json.dumps(run_coro(_prep(), 15))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


def ui_start_qr_login():
    """Start Telegram's official QR authorization flow and return its temporary tg:// URL."""
    if not is_licensed():
        return json.dumps({"ok": False, "msg": "Pehle Token activate karein!"})

    async def _task():
        global login_client, login_phone, login_hash
        global qr_login_obj, qr_login_task, qr_login_status
        if qr_login_task and not qr_login_task.done():
            qr_login_task.cancel()
        if login_client:
            try:
                await login_client.disconnect()
            except Exception:
                pass
        aid, ahash = get_effective_api()
        if not aid or not ahash:
            return {"ok": False, "msg": "Telegram API ID/Hash available nahi hai."}
        cli = _make_tg_client("", aid, ahash)
        try:
            await asyncio.wait_for(cli.connect(), timeout=20)
            if await cli.is_user_authorized():
                await cli.disconnect()
                return {"ok": False, "msg": "Is device par Telegram account pehle se logged in hai."}
            qr = await cli.qr_login()
            login_client = cli
            login_phone = ""
            login_hash = ""
            qr_login_obj = qr
            qr_login_status = {"status": "pending", "msg": "QR scan ka wait ho raha hai..."}
            qr_login_task = asyncio.create_task(_wait_for_qr_login(qr, cli))
            add_log("🔳 Telegram QR login QR generated. Scan from Telegram Devices.")
            return {"ok": True, "url": qr.url, "expires": qr.expires, "msg": "QR ready. Telegram app ke Devices section se scan karein."}
        except Exception as exc:
            try:
                await cli.disconnect()
            except Exception:
                pass
            qr_login_obj = None
            qr_login_status = {"status": "error", "msg": str(exc)}
            return {"ok": False, "msg": f"QR login start failed: {exc}"}

    try:
        return json.dumps(run_coro(_task(), 35))
    except Exception as exc:
        return json.dumps({"ok": False, "msg": str(exc)})


async def _wait_for_qr_login(qr, cli):
    global qr_login_status
    try:
        await qr.wait()
        db["session"] = cli.session.save()
        save_db()
        await cli.disconnect()
        await connect_saved_session()
        qr_login_status = {"status": "success", "msg": "✅ Telegram QR login successful!"}
        add_log("✅ Telegram QR login successful.")
    except SessionPasswordNeededError:
        qr_login_status = {"status": "need_2fa", "msg": "Telegram 2-Step Verification password required."}
        add_log("🔐 QR login requires Telegram 2-Step Verification password.")
    except asyncio.TimeoutError:
        qr_login_status = {"status": "expired", "msg": "QR expire ho gaya. Naya QR generate karein."}
        try:
            await cli.disconnect()
        except Exception:
            pass
    except asyncio.CancelledError:
        raise
    except Exception as exc:
        qr_login_status = {"status": "error", "msg": f"QR login failed: {exc}"}
        add_log(f"❌ QR login failed: {exc}")
        try:
            await cli.disconnect()
        except Exception:
            pass


def ui_qr_status():
    return json.dumps(dict(qr_login_status))
