import os
import re
import json
import time
import hmac
import random
import hashlib
import secrets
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
from FastTelethon import download_file, upload_file, get_flood_wait_seconds

LINK_PATTERN = re.compile(r"https?://t\.me/c/(\d+)/(?:(\d+)/)?(\d+)")
PUBLIC_LINK_PATTERN = re.compile(r"https?://t\.me/([A-Za-z0-9_]+)/(?:(\d+)/)?(\d+)")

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
bot_client = None
login_client = None
login_phone = ""
login_hash = ""

current_task = None
pause_event = None
monitor_queue = None
monitor_lock = None
monitor_busy = False
last_finish_time = 0
pending_preview = None
server_time_offset = 0.0  # server_ts - local_ts

status_line = "Initializing..."
logs = []

db = {
    "license": None,
    "session": None,
    "custom_api_id": 0,
    "custom_api_hash": "",
    "bot_token": None,
    "bot_session": None,
    "bot_username": None,
    "safe_mode": True,
    "dest_chat": None,
    "clone_job": None,
    "monitors": {}
}


def get_effective_api():
    aid = int(db.get("custom_api_id") or 0) or int(API_ID or 0)
    ahash = (db.get("custom_api_hash") or "").strip() or (API_HASH or "").strip()
    return aid, ahash


def add_log(msg):
    global status_line
    ts = time.strftime("%H:%M:%S")
    status_line = msg
    logs.append(f"[{ts}] {msg}")
    if len(logs) > 80:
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


def is_safe_mode():
    return bool(db.get("safe_mode", True))


def now_server_ts():
    return time.time() + server_time_offset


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
            def _enc(plain_text, key, iv):
                return bytes(FastAes.encryptIge(bytes(plain_text), bytes(key), bytes(iv)))

            def _dec(cipher_text, key, iv):
                return bytes(FastAes.decryptIge(bytes(cipher_text), bytes(key), bytes(iv)))

            tg_aes.AES.encrypt_ige = staticmethod(_enc)
            tg_aes.AES.decrypt_ige = staticmethod(_dec)
            add_log("⚡ Hardware AES Accelerator Active!")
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


def sync_device_license_blocking():
    """
    Checks Supabase for this DEVICE_ID.
    1. If this device already has an active token in cloud -> auto-activates (even after reinstall!).
    2. If token expired or revoked -> returns ('expired', reason) so watchdog logs user out.
    """
    if not SUPABASE_URL or not SUPABASE_KEY or not DEVICE_ID:
        return "offline", ""

    q_dev = urllib.parse.quote(DEVICE_ID, safe="")
    rows = _sb_request("GET", f"app_licenses?device_id=eq.{q_dev}&select=*")
    if not rows:
        if db.get("license"):
            return "expired", "🚫 Token removed or unlocked by Admin. Auto-logged out!"
        return "none", ""

    # Pick the latest non-revoked valid row if multiple exist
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
    token = (key_str or "").strip().upper()
    if not token:
        return json.dumps({"ok": False, "msg": "Token paste karein!"})

    if not SUPABASE_URL or not SUPABASE_KEY:
        return json.dumps({"ok": False, "msg": "Server config missing!"})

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
            # First time activation: lock strictly to this device & start timer
            dur_hours = int(row.get("duration_hours") or 0)
            now_dt = datetime.fromtimestamp(now_ts, tz=timezone.utc)
            if dur_hours > 0:
                exp_dt = now_dt + timedelta(hours=dur_hours)
                exp_iso = exp_dt.isoformat()
                exp_ts = int(exp_dt.timestamp())
            else:
                exp_iso = None
                exp_ts = 0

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
    lic = db.get("license")
    if not lic:
        return False
    if lic.get("device_id") and DEVICE_ID and lic.get("device_id") != DEVICE_ID:
        return False
    expiry = lic.get("expiry", 0)
    if expiry > 0 and now_server_ts() >= expiry:
        return False
    return True


async def license_watchdog_worker():
    """
    1. On startup: checks if this device already has a valid token in Supabase (auto-login after reinstall).
    2. Every 60s: checks expiry & remote revocation; auto-logs out immediately when expired/revoked.
    """
    await asyncio.sleep(1.0)
    while True:
        try:
            # Fast local expiry check first
            lic = db.get("license")
            if lic:
                exp = lic.get("expiry", 0)
                if exp > 0 and now_server_ts() >= exp:
                    await force_expire_logout("⏰ Token time limit khatam! Auto-logged out.")
                    await asyncio.sleep(30)
                    continue

            # Online sync with Supabase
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


# ---------------- BOT CLIENT & ADMIN VERIFICATION ----------------
async def connect_saved_bot():
    global bot_client
    token = db.get("bot_token")
    if not token:
        return False
    try:
        if bot_client:
            try:
                await bot_client.disconnect()
            except Exception:
                pass
            bot_client = None

        sess_str = db.get("bot_session") or ""
        aid, ahash = get_effective_api()
        bot_client = TelegramClient(StringSession(sess_str), aid, ahash)
        await bot_client.start(bot_token=token)
        bme = await bot_client.get_me()
        db["bot_session"] = bot_client.session.save()
        db["bot_username"] = bme.username or str(bme.id)
        save_db()

        @bot_client.on(events.NewMessage())
        async def _cache_entity(event):
            pass

        add_log(f"🤖 Bot Connected: @{db['bot_username']}")
        return True
    except Exception as e:
        add_log(f"⚠️ Bot connect failed: {e}")
        bot_client = None
        return False


async def ensure_bot_connected():
    if not db.get("bot_token"):
        return False
    if not bot_client:
        return await connect_saved_bot()
    if not bot_client.is_connected():
        try:
            await bot_client.connect()
        except Exception:
            return await connect_saved_bot()
    return True


async def ensure_bot_admin_in_chat(dest_id):
    if not await ensure_bot_connected():
        return False, "Bot Token set nahi hai"
    try:
        bme = await bot_client.get_me()
        try:
            await bot_client.get_input_entity(dest_id)
        except Exception:
            try:
                ent = await user_client.get_entity(dest_id)
                if getattr(ent, "username", None):
                    await bot_client.get_input_entity(ent.username)
                else:
                    ping = await user_client.send_message(dest_id, ".")
                    await asyncio.sleep(1.5)
                    try:
                        await user_client.delete_messages(dest_id, [ping.id])
                    except Exception:
                        pass
                    await bot_client.get_input_entity(dest_id)
            except Exception:
                pass

        perms = await user_client.get_permissions(dest_id, bme.id)
        if not perms.is_admin:
            return False, f"@{bme.username} is group me Admin nahi hai! Pehle Admin banayein (Post + Delete permission ke sath)."

        db["bot_session"] = bot_client.session.save()
        save_db()
        return True, f"🤖 Bot @{bme.username} Admin Verified!"
    except Exception as e:
        return False, f"Bot admin check error: {e}"


async def try_promote_bot_in_new_chat(dest_id):
    if not await ensure_bot_connected():
        return False
    try:
        bme = await bot_client.get_me()
        rights = ChatAdminRights(
            post_messages=True,
            edit_messages=True,
            delete_messages=True,
            manage_topics=True,
            invite_users=True
        )
        await user_client(EditAdminRequest(
            channel=dest_id,
            user_id=bme.username or bme.id,
            admin_rights=rights,
            rank="Uploader"
        ))
        await asyncio.sleep(1.5)
        ok, _ = await ensure_bot_admin_in_chat(dest_id)
        return ok
    except Exception as e:
        add_log(f"ℹ️ Bot auto-admin skipped: {e}")
        return False


# ---------------- FORUM / TOPIC HELPERS ----------------
def get_msg_topic_id(msg):
    if getattr(msg, "reply_to", None) and getattr(msg.reply_to, "forum_topic", False):
        return msg.reply_to.reply_to_top_id or msg.reply_to.reply_to_msg_id
    return 1


async def sync_topics_to_forum(source_id, dest_id):
    topic_map = {"1": 1}
    try:
        existing_dest = {}
        try:
            d_res = await user_client(GetForumTopicsRequest(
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
                upd = await user_client(CreateForumTopicRequest(channel=dest_id, title=t.title))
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


async def create_forum_and_topics(source_id, new_title, orig_title):
    created = await user_client(CreateChannelRequest(
        title=new_title,
        about=f"Auto backup of {orig_title}",
        megagroup=True
    ))
    dest_chat = created.chats[0]
    dest_id = int(f"-100{dest_chat.id}")

    await user_client(ToggleForumRequest(channel=dest_chat, enabled=True))
    await asyncio.sleep(2)
    topic_map = await sync_topics_to_forum(source_id, dest_id)
    return dest_id, topic_map


async def get_dest_topic_id(source_id, dest_id, msg, topic_map):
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
        upd = await user_client(CreateForumTopicRequest(channel=dest_id, title=title))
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
            if group_updater:
                await group_updater(f"⏸️ **PAUSED**\n{prefix}")
            await pause_event.wait()
        now = time.time()
        pct = (curr / tot * 100) if tot else 0
        c_mb = curr / (1024 * 1024)
        t_mb = tot / (1024 * 1024)
        elapsed = max(0.1, now - start_t[0])
        speed = c_mb / elapsed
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


# ---------------- UNIFIED HYBRID MEDIA TRANSFER (MP4 + THUMBNAIL) ----------------
async def transfer_single_message(source_id, msg_id, dest_id, reply_to_id, use_bot, label, temp_prefix="vid"):
    fresh = await user_client.get_messages(source_id, ids=msg_id)
    if not fresh or fresh.action:
        return "empty"

    uploader = user_client
    if use_bot and await ensure_bot_connected():
        try:
            await bot_client.get_input_entity(dest_id)
            uploader = bot_client
        except Exception:
            ok, _ = await ensure_bot_admin_in_chat(dest_id)
            if ok:
                uploader = bot_client

    safe = is_safe_mode()
    is_media = bool(fresh.media and not isinstance(fresh.media, MessageMediaWebPage))

    if is_media and (fresh.document or fresh.photo):
        file_path = None
        thumb_path = None
        status_msg = None
        try:
            try:
                status_msg = await uploader.send_message(
                    dest_id,
                    f"⏳ Starting {label}...",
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
            is_video = bool(fresh.video or orig_ext in (".mp4", ".mkv", ".mov", ".webm", ".avi"))

            if is_video and orig_ext != ".mp4":
                base_no_ext = os.path.splitext(orig_name)[0]
                upload_name = f"{base_no_ext}.mp4"
                save_ext = ".mp4"
            else:
                upload_name = orig_name
                save_ext = orig_ext

            file_path = os.path.join(TEMP_DIR, f"{temp_prefix}_{fresh.id}_{int(time.time())}{save_ext}")

            dl_cb = make_progress_cb(f"⬇️ {label} DL", update_group_status)
            if fresh.document:
                with open(file_path, "wb") as out:
                    await download_file(
                        user_client, fresh.document, out,
                        progress_callback=dl_cb,
                        wait_callback=make_wait_cb(),
                        safe_mode=safe
                    )
            else:
                file_path = await user_client.download_media(fresh, file=file_path, progress_callback=dl_cb)

            send_kwargs = {
                "caption": fresh.text or "",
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

                if getattr(fresh.document, "thumbs", None):
                    try:
                        tp = os.path.join(TEMP_DIR, f"th_{fresh.id}_{int(time.time())}.jpg")
                        thumb_path = await user_client.download_media(fresh, thumb=-1, file=tp)
                        if thumb_path and os.path.exists(thumb_path):
                            send_kwargs["thumb"] = thumb_path
                    except Exception:
                        thumb_path = None

            ul_prefix = f"🤖⬆️ {label} UL" if uploader is bot_client else f"⬆️ {label} UL"
            ul_cb = make_progress_cb(ul_prefix, update_group_status)
            with open(file_path, "rb") as f:
                up = await upload_file(
                    uploader, f, name=upload_name,
                    progress_callback=ul_cb,
                    wait_callback=make_wait_cb(),
                    safe_mode=safe
                )

            await update_group_status(f"📤 Finalizing {label}...")
            await uploader.send_file(dest_id, up, **send_kwargs)
            return "media"
        finally:
            if file_path and os.path.exists(file_path):
                try:
                    os.remove(file_path)
                except Exception:
                    pass
            if thumb_path and os.path.exists(thumb_path):
                try:
                    os.remove(thumb_path)
                except Exception:
                    pass
            await delete_temp_status(uploader, dest_id, status_msg)

    elif fresh.text:
        await uploader.send_message(dest_id, fresh.text, reply_to=reply_to_id)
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
                reply_to_id = await get_dest_topic_id(source_id, dest_id, fresh, mon.setdefault("topic_map", {"1": 1}))

            kind = await transfer_single_message(
                source_id, msg_id, dest_id, reply_to_id, use_bot, f"Mon #{msg_id}", "mon"
            )
            if kind == "media":
                add_log(f"✅ Monitor Copied Msg {msg_id}")
                await asyncio.sleep(random.randint(12, 20))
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

    tag = "🤖 Hybrid Bot" if use_bot else "👤 Direct"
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
                        reply_to_id = await get_dest_topic_id(src_id, dest_id, fresh, job.setdefault("topic_map", {"1": 1}))

                    kind = await transfer_single_message(
                        src_id, fresh.id, dest_id, reply_to_id, use_bot, f"[{copied+1}/{total}]", "cln"
                    )
                    if kind == "media":
                        gap = random.randint(15, 25)
                        copied += 1
                        media_since_rest += 1
                    elif kind == "text":
                        gap = random.randint(3, 5)
                        copied += 1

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
                        gap = 5
                        break

            if is_safe_mode() and media_since_rest >= 25:
                media_since_rest = 0
                add_log("🛡️ Safe Mode: 25 videos done! 5-min auto rest...")
                await safe_rest(300)
            elif gap > 0:
                add_log(f"✅ Copied {copied}/{total} | Gap {gap}s...")
                await asyncio.sleep(gap)

        if is_licensed():
            db["clone_job"] = None
            save_db()
            add_log(f"🎉 Clone Complete! Total {copied}/{total} -> {dest_title}")
    except asyncio.CancelledError:
        add_log(f"🛑 Clone Stopped at {copied}/{total}")
    except Exception as e:
        add_log(f"❌ Clone Error: {e}")
    finally:
        current_task = None


async def run_single_download(chat_id, msg_id):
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
            out_path = os.path.join(DOWNLOAD_DIR, f"TG_{msg_id}_{int(time.time())}{ext}")
            dl_cb = make_progress_cb("⬇️ Phone DL")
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


async def run_single_to_group(src_id, msg_id):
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
        use_bot = False
        if db.get("bot_token"):
            ok, bmsg = await ensure_bot_admin_in_chat(dest_id)
            if ok:
                use_bot = True
            else:
                add_log(f"⚠️ {bmsg} (Using direct upload)")

        elapsed = time.time() - last_finish_time
        if last_finish_time > 0 and elapsed < 10:
            w = int(10 - elapsed) + 1
            add_log(f"⏳ Security Cooldown: {w}s...")
            await asyncio.sleep(w)

        kind = await transfer_single_message(
            src_id, msg_id, dest_id, dest_topic, use_bot, f"Single #{msg_id}", "sng"
        )
        if kind != "empty":
            add_log(f"✅ Single video uploaded to {dest['title']} (Progress msg deleted!)")
        else:
            add_log("❌ Message khali hai ya nahi mila.")
    except asyncio.CancelledError:
        add_log("🛑 Single upload cancelled.")
    except Exception as e:
        add_log(f"❌ Single upload error: {e}")
    finally:
        last_finish_time = time.time()
        current_task = None


# ---------------- TELEGRAM CLIENT INIT & AUTH ----------------
async def connect_saved_session():
    global user_client
    if not is_licensed():
        add_log("🔒 Please Activate Device Token.")
        return

    sess = db.get("session")
    if not sess:
        add_log("⚪ Ready. Please Login Telegram.")
        return

    try:
        aid, ahash = get_effective_api()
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
        add_log(f"🟢 Connected as {me.first_name} (24/7 Active)")

        if db.get("bot_token"):
            await connect_saved_bot()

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
        loop.create_task(license_watchdog_worker())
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


# ---------------- UI BRIDGE FUNCTIONS ----------------
def ui_send_code(phone, custom_id_str="", custom_hash_str=""):
    if not is_licensed():
        return json.dumps({"ok": False, "msg": "Pehle Token activate karein!"})
    p = (phone or "").replace(" ", "").strip()
    if not p.startswith("+") or len(p) < 10:
        return json.dumps({"ok": False, "msg": "Country code ke sath number dalein (e.g. +919876543210)"})

    cid_clean = re.sub(r"\D", "", str(custom_id_str or ""))
    chash_clean = str(custom_hash_str or "").strip()
    if cid_clean and chash_clean:
        db["custom_api_id"] = int(cid_clean)
        db["custom_api_hash"] = chash_clean
        save_db()

    aid, ahash = get_effective_api()
    if not aid or not ahash:
        return json.dumps({
            "ok": False,
            "need_api": True,
            "msg": f"API ID ({aid}) ya API Hash (len={len(ahash)}) empty hai! Neeche my.telegram.org ka API ID aur Hash dalein."
        })

    async def _task():
        global login_client, login_phone, login_hash
        login_client = TelegramClient(StringSession(), aid, ahash)
        await login_client.connect()
        sent = await login_client.send_code_request(p)
        login_phone = p
        login_hash = sent.phone_code_hash
        return {"ok": True, "msg": "OTP sent to Telegram!"}

    try:
        return json.dumps(run_coro(_task(), 25))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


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
        db["bot_token"] = tok
        db["bot_session"] = None
        db["bot_username"] = None
        save_db()
        ok = await connect_saved_bot()
        if not ok:
            db["bot_token"] = None
            save_db()
            return {"ok": False, "msg": "Invalid Bot Token! Connect nahi hua."}
        return {"ok": True, "msg": f"🤖 Bot @{db['bot_username']} Connected!"}

    try:
        return json.dumps(run_coro(_task(), 25))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


def ui_clear_bot_token():
    async def _task():
        global bot_client
        if bot_client:
            try:
                await bot_client.disconnect()
            except Exception:
                pass
            bot_client = None
        db["bot_token"] = None
        db["bot_session"] = None
        db["bot_username"] = None
        save_db()
        add_log("🤖 Bot Token removed (Direct Upload active)")
        return {"ok": True, "msg": "Bot removed!"}

    try:
        return json.dumps(run_coro(_task(), 10))
    except Exception:
        db["bot_token"] = None
        save_db()
        return json.dumps({"ok": True, "msg": "Bot removed!"})


def ui_set_safe_mode(enabled_str):
    val = str(enabled_str).lower() in ("true", "1", "yes")
    db["safe_mode"] = val
    save_db()
    add_log("🛡️ Safe Mode ON (2-3 conn + 5m auto-rest)" if val else "⚡ Turbo Mode ON (High speed)")
    return json.dumps({"ok": True, "msg": "Safe Mode ON" if val else "Turbo Mode ON"})


def ui_get_dialogs():
    async def _task():
        if not await ensure_user_connected():
            return {"ok": False, "msg": "Login first!", "chats": []}
        chats = []
        async for d in user_client.iter_dialogs(limit=80):
            if d.is_group or d.is_channel:
                chats.append({"id": str(d.id), "title": d.name or str(d.id)})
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
            ent = await user_client.get_entity(clean)
            dest_id = int(f"-100{ent.id}") if (hasattr(ent, "broadcast") or hasattr(ent, "megagroup")) else ent.id

        ent = await user_client.get_entity(dest_id)
        title = getattr(ent, "title", str(dest_id))
        is_forum = bool(getattr(ent, "forum", False))

        bot_ok = False
        bot_note = "No Bot set (Direct Upload)"
        if db.get("bot_token"):
            bot_ok, bot_note = await ensure_bot_admin_in_chat(dest_id)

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
        return {"ok": True, "msg": f"Uploading single video -> {db['dest_chat']['title']}!"}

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
        kwargs = {"min_id": start_min_id, "reverse": True}
        if mode == "only_topic" and topic_id:
            kwargs["reply_to"] = topic_id

        v = d = p = t = tot = 0
        async for m in user_client.iter_messages(src_id, **kwargs):
            if max_msg_id and m.id > max_msg_id:
                break
            if m.action:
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
                f"Total: {tot} (Videos: {v}, Files: {d}, Photos: {p}, Text: {t})"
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

        if dest_cfg:
            dest_id = dest_cfg["id"]
            new_title = dest_cfg["title"]
            dest_topic = dest_cfg.get("topic_id")
            dest_is_forum = bool(dest_cfg.get("is_forum", False))
            if mode == "all_topics" and dest_is_forum:
                tmap = await sync_topics_to_forum(pv["source_id"], dest_id)
            else:
                tmap = {}
            if db.get("bot_token"):
                ok, bmsg = await ensure_bot_admin_in_chat(dest_id)
                use_bot = ok
                if not ok:
                    add_log(f"⚠️ {bmsg} (Using direct upload)")
        else:
            if mode == "all_topics":
                new_title = f"{pv['orig_title']} (Backup Topics)"
                dest_id, tmap = await create_forum_and_topics(pv["source_id"], new_title, pv["orig_title"])
                dest_is_forum = True
            else:
                suf = f"Topic {pv['topic_id']} (Backup)" if mode == "only_topic" else "(Backup)"
                new_title = f"{pv['orig_title']} {suf}"
                cr = await user_client(CreateChannelRequest(title=new_title, about="Auto Backup", megagroup=False))
                dest_id = int(f"-100{cr.chats[0].id}")
                tmap = {}
            if db.get("bot_token"):
                use_bot = await try_promote_bot_in_new_chat(dest_id)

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
        return {"ok": True, "msg": f"Clone Started -> {new_title}!"}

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

        if dest_cfg:
            dest_id = dest_cfg["id"]
            new_title = dest_cfg["title"]
            dest_topic = dest_cfg.get("topic_id")
            dest_is_forum = bool(dest_cfg.get("is_forum", False))
            if mode == "all_topics" and dest_is_forum:
                tmap = await sync_topics_to_forum(src_id, dest_id)
            else:
                tmap = {}
            if db.get("bot_token"):
                ok, _ = await ensure_bot_admin_in_chat(dest_id)
                use_bot = ok
        else:
            if mode == "all_topics":
                new_title = f"{title} (Live Topics)"
                dest_id, tmap = await create_forum_and_topics(src_id, new_title, title)
                dest_is_forum = True
            else:
                suf = f"Topic {topic_id} (Live)" if mode == "only_topic" else "(Live)"
                new_title = f"{title} {suf}"
                cr = await user_client(CreateChannelRequest(title=new_title, about="24/7 Live Backup", megagroup=False))
                dest_id = int(f"-100{cr.chats[0].id}")
                tmap = {}
            if db.get("bot_token"):
                use_bot = await try_promote_bot_in_new_chat(dest_id)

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
        badge = "🤖 Bot Admin OK" if dest.get("bot_admin") else "👤 Direct"
        dest_label = f"{dest['title']} ({badge})"

    bot_user = db.get("bot_username")
    bot_label = f"🤖 Connected: @{bot_user}" if bot_user else "⚪ No Bot Token (Direct Mode)"

    lic = db.get("license") or {}
    lic_status = format_remaining_time(lic.get("expiry", 0)) if is_licensed() else "🔒 Locked"

    aid, ahash = get_effective_api()
    return json.dumps({
        "licensed": is_licensed(),
        "has_api": bool(aid and ahash),
        "api_id_preview": str(aid) if aid else "",
        "license_info": lic_status,
        "logged_in": bool(db.get("session")),
        "status": status_line,
        "bot_label": bot_label,
        "dest_label": dest_label,
        "safe_mode": is_safe_mode(),
        "has_clone": bool(db.get("clone_job")),
        "running": bool(current_task and not current_task.done()),
        "monitors": mons,
        "logs": "\n".join(logs[-18:])
    })
