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
from telethon import TelegramClient, events
from telethon.sessions import StringSession
from telethon.tl.functions.channels import (
    CreateChannelRequest,
    ToggleForumRequest,
    GetForumTopicsRequest,
    CreateForumTopicRequest
)
from telethon.tl.types import MessageMediaWebPage
from telethon.errors import (
    SessionPasswordNeededError,
    PhoneCodeInvalidError,
    PhoneCodeExpiredError,
    PasswordHashInvalidError,
    FloodWaitError
)
from FastTelethon import download_file, upload_file

LINK_PATTERN = re.compile(r"https?://t\.me/c/(\d+)/(?:(\d+)/)?(\d+)")

API_ID = 0
API_HASH = ""
ADMIN_SECRET = "admin1234"
DB_PATH = ""
TEMP_DIR = ""
DOWNLOAD_DIR = ""

loop = None
user_client = None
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

status_line = "Initializing..."
logs = []

db = {
    "license": None,
    "session": None,
    "clone_job": None,
    "monitors": {}
}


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


# ---------------- OFFLINE SIGNED KEY SYSTEM ----------------
def generate_access_key(days_int):
    days = int(days_int)
    expiry = 0 if days <= 0 else int(time.time() + days * 86400)
    nonce = secrets.token_hex(2).upper()
    raw = f"{days}:{expiry}:{nonce}".encode("utf-8")
    sig = hmac.new(ADMIN_SECRET.encode("utf-8"), raw, hashlib.sha256).hexdigest()[:8].upper()
    return f"TG24-{days}-{expiry}-{nonce}-{sig}"


def verify_and_activate_key(key_str):
    key = (key_str or "").strip().upper()
    parts = key.split("-")
    if len(parts) != 5 or parts[0] != "TG24":
        return json.dumps({"ok": False, "msg": "Invalid Key Format!"})
    try:
        days = int(parts[1])
        expiry = int(parts[2])
        nonce = parts[3]
        sig = parts[4]
    except ValueError:
        return json.dumps({"ok": False, "msg": "Corrupted Key!"})

    raw = f"{days}:{expiry}:{nonce}".encode("utf-8")
    expected = hmac.new(ADMIN_SECRET.encode("utf-8"), raw, hashlib.sha256).hexdigest()[:8].upper()
    if not hmac.compare_digest(sig, expected):
        return json.dumps({"ok": False, "msg": "Invalid Key Signature!"})

    if expiry > 0 and time.time() > expiry:
        return json.dumps({"ok": False, "msg": "Ye Key Expire ho chuki hai!"})

    db["license"] = {"key": key, "days": days, "expiry": expiry}
    save_db()
    add_log("✅ App Activated!")
    return json.dumps({"ok": True, "msg": "App Activated Successfully!"})


def is_licensed():
    lic = db.get("license")
    if not lic:
        return False
    expiry = lic.get("expiry", 0)
    if expiry > 0 and time.time() > expiry:
        db["license"] = None
        save_db()
        return False
    return True


def verify_admin_secret(secret_input):
    return hmac.compare_digest((secret_input or "").strip(), ADMIN_SECRET)


# ---------------- FORUM / TOPIC HELPERS ----------------
def get_msg_topic_id(msg):
    if getattr(msg, "reply_to", None) and getattr(msg.reply_to, "forum_topic", False):
        return msg.reply_to.reply_to_top_id or msg.reply_to.reply_to_msg_id
    return 1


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

    topic_map = {"1": 1}
    try:
        res = await user_client(GetForumTopicsRequest(
            channel=source_id, offset_date=0, offset_id=0, offset_topic=0, limit=100
        ))
        for t in reversed(res.topics):
            if t.id == 1:
                continue
            try:
                upd = await user_client(CreateForumTopicRequest(channel=dest_chat, title=t.title))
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


def make_progress_cb(prefix):
    last_t = [0]
    start_t = [time.time()]

    async def cb(curr, tot):
        if pause_event and not pause_event.is_set():
            add_log(f"⏸️ PAUSED ({prefix})")
            await pause_event.wait()
        now = time.time()
        if now - last_t[0] >= 2 or curr == tot:
            last_t[0] = now
            pct = (curr / tot * 100) if tot else 0
            c_mb = curr / (1024 * 1024)
            t_mb = tot / (1024 * 1024)
            elapsed = max(0.1, now - start_t[0])
            speed = c_mb / elapsed
            add_log(f"{prefix}: {pct:.1f}% ({c_mb:.1f}/{t_mb:.1f} MB) ⚡ {speed:.2f} MB/s")

    return cb


async def ensure_user_connected():
    global user_client
    if not user_client:
        if db.get("session"):
            await connect_saved_session()
        else:
            return False
    if user_client and not user_client.is_connected():
        await user_client.connect()
    return bool(user_client and await user_client.is_user_authorized())


# ---------------- 24/7 MONITOR WORKERS ----------------
async def copy_monitor_msg(mon, msg_id):
    source_id = mon["source_id"]
    dest_id = mon["dest_id"]
    mode = mon.get("mode", "no_topics")
    file_path = None
    retries = 0

    while retries < 3:
        try:
            if not await ensure_user_connected():
                return False
            fresh = await user_client.get_messages(source_id, ids=msg_id)
            if not fresh or fresh.action:
                return True

            reply_to_id = None
            if mode == "all_topics":
                reply_to_id = await get_dest_topic_id(source_id, dest_id, fresh, mon.setdefault("topic_map", {"1": 1}))

            is_media = bool(fresh.media and not isinstance(fresh.media, MessageMediaWebPage))
            if is_media:
                if fresh.document or fresh.photo:
                    ext = getattr(fresh.file, "ext", None) or (".jpg" if fresh.photo else ".mp4")
                    file_path = os.path.join(TEMP_DIR, f"mon_{msg_id}_{int(time.time())}{ext}")

                    dl_cb = make_progress_cb(f"📡 Mon DL {msg_id}")
                    if fresh.document:
                        with open(file_path, "wb") as out:
                            await download_file(user_client, fresh.document, out, progress_callback=dl_cb)
                    else:
                        file_path = await user_client.download_media(fresh, file=file_path, progress_callback=dl_cb)

                    ul_cb = make_progress_cb(f"📡 Mon UL {msg_id}")
                    with open(file_path, "rb") as f:
                        up = await upload_file(user_client, f, name=os.path.basename(file_path), progress_callback=ul_cb)

                    await user_client.send_file(
                        dest_id, up, caption=fresh.text or "", supports_streaming=True, reply_to=reply_to_id
                    )
                    add_log(f"✅ Monitor Copied Msg {msg_id}")
                    await asyncio.sleep(random.randint(10, 18))
                elif fresh.text:
                    await user_client.send_message(dest_id, fresh.text, reply_to=reply_to_id)
                    await asyncio.sleep(random.randint(2, 4))
            elif fresh.text:
                await user_client.send_message(dest_id, fresh.text, reply_to=reply_to_id)
                await asyncio.sleep(random.randint(2, 4))
            return True

        except FloodWaitError as fw:
            add_log(f"🛡️ FloodWait: waiting {fw.seconds + 5}s")
            await asyncio.sleep(fw.seconds + 5)
        except Exception as e:
            retries += 1
            add_log(f"⚠️ Monitor retry {retries}/3: {e}")
            await asyncio.sleep(5)
        finally:
            if file_path and os.path.exists(file_path):
                os.remove(file_path)
                file_path = None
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
                    if not cur or cur.get("paused"):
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
        if not mon or mon.get("paused") or msg_id <= mon.get("last_msg_id", 0):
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


# ---------------- CLONER & SINGLE DOWNLOAD ----------------
async def run_clone_task():
    global current_task
    pause_event.set()
    job = db.get("clone_job")
    if not job:
        return

    if not await ensure_user_connected():
        add_log("❌ Not logged in! Please login first.")
        current_task = None
        return

    src_id = job["source_id"]
    dest_id = job["dest_id"]
    dest_title = job["dest_title"]
    mode = job.get("mode", "no_topics")
    topic_id = job.get("topic_id")
    last_id = job.get("last_msg_id", 0)
    copied = job.get("copied_count", 0)
    total = job.get("total_count", "?")

    add_log(f"📦 Cloning {dest_title} ({copied}/{total})...")
    kwargs = {"min_id": last_id, "reverse": True}
    if mode == "only_topic" and topic_id:
        kwargs["reply_to"] = topic_id

    try:
        async for msg in user_client.iter_messages(src_id, **kwargs):
            if not pause_event.is_set():
                add_log(f"⏸️ Clone Paused at {copied}/{total}")
                await pause_event.wait()

            if msg.action:
                job["last_msg_id"] = msg.id
                continue

            file_path = None
            retries = 0
            gap = 0

            while True:
                try:
                    if not await ensure_user_connected():
                        await asyncio.sleep(5)
                        continue
                    fresh = await user_client.get_messages(src_id, ids=msg.id)
                    if not fresh:
                        job["last_msg_id"] = msg.id
                        break

                    reply_to_id = None
                    if mode == "all_topics":
                        reply_to_id = await get_dest_topic_id(src_id, dest_id, fresh, job.setdefault("topic_map", {"1": 1}))

                    is_media = bool(fresh.media and not isinstance(fresh.media, MessageMediaWebPage))
                    if is_media:
                        if fresh.document or fresh.photo:
                            ext = getattr(fresh.file, "ext", None) or (".jpg" if fresh.photo else ".mp4")
                            file_path = os.path.join(TEMP_DIR, f"cln_{fresh.id}_{int(time.time())}{ext}")

                            dl_cb = make_progress_cb(f"⬇️ [{copied+1}/{total}] DL")
                            if fresh.document:
                                with open(file_path, "wb") as out:
                                    await download_file(user_client, fresh.document, out, progress_callback=dl_cb)
                            else:
                                file_path = await user_client.download_media(fresh, file=file_path, progress_callback=dl_cb)

                            ul_cb = make_progress_cb(f"⬆️ [{copied+1}/{total}] UL")
                            with open(file_path, "rb") as f:
                                up = await upload_file(user_client, f, name=os.path.basename(file_path), progress_callback=ul_cb)

                            await user_client.send_file(
                                dest_id, up, caption=fresh.text or "", supports_streaming=True, reply_to=reply_to_id
                            )
                            gap = random.randint(15, 25)
                        elif fresh.text:
                            await user_client.send_message(dest_id, fresh.text, reply_to=reply_to_id)
                            gap = random.randint(3, 5)
                        else:
                            job["last_msg_id"] = fresh.id
                            save_db()
                            break
                    elif fresh.text:
                        await user_client.send_message(dest_id, fresh.text, reply_to=reply_to_id)
                        gap = random.randint(3, 5)
                    else:
                        job["last_msg_id"] = fresh.id
                        break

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
                finally:
                    if file_path and os.path.exists(file_path):
                        os.remove(file_path)
                        file_path = None

            if gap > 0:
                add_log(f"✅ Copied {copied}/{total} | Gap {gap}s...")
                await asyncio.sleep(gap)

        db["clone_job"] = None
        save_db()
        add_log(f"🎉 Clone Complete! Total {copied}/{total} copied to {dest_title}")
    except asyncio.CancelledError:
        add_log(f"🛑 Clone Stopped at {copied}/{total} (Progress Saved! Tap Resume anytime)")
    except Exception as e:
        add_log(f"❌ Clone Error: {e}")
    finally:
        current_task = None


async def run_single_download(chat_id, msg_id):
    global current_task, last_finish_time
    pause_event.set()
    try:
        if not await ensure_user_connected():
            add_log("❌ Not logged in! Please login first.")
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
            ext = getattr(msg.file, "ext", None) or (".jpg" if msg.photo else ".mp4")
            out_path = os.path.join(DOWNLOAD_DIR, f"TG_{msg_id}_{int(time.time())}{ext}")
            dl_cb = make_progress_cb("⬇️ Downloading")
            if msg.document:
                with open(out_path, "wb") as out:
                    await download_file(user_client, msg.document, out, progress_callback=dl_cb)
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


# ---------------- TELEGRAM CLIENT INIT & AUTH ----------------
async def connect_saved_session():
    global user_client
    sess = db.get("session")
    if not sess:
        add_log("⚪ Ready. Please Login Telegram.")
        return

    try:
        user_client = TelegramClient(StringSession(sess), API_ID, API_HASH)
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

        if db.get("clone_job") and db["clone_job"].get("active") and is_licensed():
            global current_task
            if not current_task or current_task.done():
                current_task = asyncio.create_task(run_clone_task())
    except Exception as e:
        add_log(f"❌ Connect error: {e}")


def init_engine(api_id_str, api_hash, admin_secret, db_path, temp_dir, download_dir):
    global API_ID, API_HASH, ADMIN_SECRET, DB_PATH, TEMP_DIR, DOWNLOAD_DIR, loop, pause_event, monitor_queue, monitor_lock
    if loop is not None:
        return
    API_ID = int(api_id_str or 0)
    API_HASH = api_hash or ""
    ADMIN_SECRET = admin_secret or "admin1234"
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
def ui_send_code(phone):
    p = (phone or "").replace(" ", "").strip()
    if not p.startswith("+") or len(p) < 10:
        return json.dumps({"ok": False, "msg": "Country code ke sath number dalein (e.g. +919876543210)"})

    async def _task():
        global login_client, login_phone, login_hash
        login_client = TelegramClient(StringSession(), API_ID, API_HASH)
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


def ui_single_download(link):
    match = LINK_PATTERN.search(link or "")
    if not match:
        return json.dumps({"ok": False, "msg": "Invalid link! Use https://t.me/c/..."})
    if (current_task and not current_task.done()) or monitor_busy:
        return json.dumps({"ok": False, "msg": "Another task is running!"})

    chat_id = int(f"-100{match.group(1)}")
    msg_id = int(match.group(3))

    def _start():
        global current_task
        current_task = asyncio.create_task(run_single_download(chat_id, msg_id))

    if loop:
        loop.call_soon_threadsafe(_start)
    return json.dumps({"ok": True, "msg": "Single download started!"})


def ui_scan_clone(mode, link):
    match = LINK_PATTERN.search(link or "")
    if not match:
        return json.dumps({"ok": False, "msg": "Invalid link!"})
    src_id = int(f"-100{match.group(1)}")
    topic_id = int(match.group(2)) if match.group(2) else None
    if mode == "only_topic" and not topic_id:
        return json.dumps({"ok": False, "msg": "Only Topic ke liye topic ke andar ka link dalein (2 numbers wala)."})

    async def _scan():
        global pending_preview
        if not await ensure_user_connected():
            return {"ok": False, "msg": "Telegram disconnected! Check internet."}
        ent = await user_client.get_entity(src_id)
        title = getattr(ent, "title", "Backup")
        kwargs = {"reply_to": topic_id} if (mode == "only_topic" and topic_id) else {}
        v = d = p = t = tot = 0
        async for m in user_client.iter_messages(src_id, **kwargs):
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
        pending_preview = {"source_id": src_id, "orig_title": title, "mode": mode, "topic_id": topic_id, "total": tot}
        return {"ok": True, "msg": f"Title: {title}\nTotal: {tot} (Videos: {v}, Files: {d}, Photos: {p}, Text: {t})"}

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
            return {"ok": False, "msg": "Telegram disconnected!"}
        pv = pending_preview
        pending_preview = None
        mode = pv["mode"]
        if mode == "all_topics":
            new_title = f"{pv['orig_title']} (Backup Topics)"
            dest_id, tmap = await create_forum_and_topics(pv["source_id"], new_title, pv["orig_title"])
        else:
            suf = f"Topic {pv['topic_id']} (Backup)" if mode == "only_topic" else "(Backup)"
            new_title = f"{pv['orig_title']} {suf}"
            cr = await user_client(CreateChannelRequest(title=new_title, about="Auto Backup", megagroup=False))
            dest_id = int(f"-100{cr.chats[0].id}")
            tmap = {}

        db["clone_job"] = {
            "active": True,
            "source_id": pv["source_id"],
            "dest_id": dest_id,
            "dest_title": new_title,
            "mode": mode,
            "topic_id": pv["topic_id"],
            "topic_map": tmap,
            "last_msg_id": 0,
            "copied_count": 0,
            "total_count": pv["total"]
        }
        save_db()
        current_task = asyncio.create_task(run_clone_task())
        return {"ok": True, "msg": "Clone Started!"}

    try:
        return json.dumps(run_coro(_start_clone(), 60))
    except Exception as e:
        return json.dumps({"ok": False, "msg": str(e)})


def ui_add_monitor(mode, link):
    match = LINK_PATTERN.search(link or "")
    if not match:
        return json.dumps({"ok": False, "msg": "Invalid link!"})
    src_id = int(f"-100{match.group(1)}")
    topic_id = int(match.group(2)) if match.group(2) else None
    if mode == "only_topic" and not topic_id:
        return json.dumps({"ok": False, "msg": "Only Topic ke liye topic ke andar ka link dalein."})

    mkey = f"{src_id}_{topic_id or mode}"
    if mkey in db.get("monitors", {}):
        return json.dumps({"ok": False, "msg": "Already monitoring!"})

    async def _add():
        if not await ensure_user_connected():
            return {"ok": False, "msg": "Telegram disconnected!"}
        ent = await user_client.get_entity(src_id)
        title = getattr(ent, "title", "Live")
        if mode == "all_topics":
            new_title = f"{title} (Live Topics)"
            dest_id, tmap = await create_forum_and_topics(src_id, new_title, title)
        else:
            suf = f"Topic {topic_id} (Live)" if mode == "only_topic" else "(Live)"
            new_title = f"{title} {suf}"
            cr = await user_client(CreateChannelRequest(title=new_title, about="24/7 Live Backup", megagroup=False))
            dest_id = int(f"-100{cr.chats[0].id}")
            tmap = {}

        db["monitors"][mkey] = {
            "source_id": src_id,
            "source_title": title,
            "dest_id": dest_id,
            "dest_title": new_title,
            "mode": mode,
            "topic_id": topic_id,
            "topic_map": tmap,
            "paused": False,
            "backfill_done": False,
            "last_msg_id": 0
        }
        save_db()
        add_log(f"📡 Added 24/7 Monitor: {new_title}")
        return {"ok": True, "msg": "24/7 Monitor Started!"}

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
    return json.dumps({
        "licensed": is_licensed(),
        "logged_in": bool(db.get("session")),
        "status": status_line,
        "has_clone": bool(db.get("clone_job")),
        "running": bool(current_task and not current_task.done()),
        "monitors": mons,
        "logs": "\n".join(logs[-18:])
    })
