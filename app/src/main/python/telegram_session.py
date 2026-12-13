import asyncio
import re
from telethon import TelegramClient, events
from telethon.sessions import StringSession
from telethon.errors import (
    SessionPasswordNeededError,
    PhoneCodeInvalidError,
    PhoneCodeExpiredError,
    PasswordHashInvalidError,
)
from telethon.tl.functions.channels import EditAdminRequest
from telethon.tl.types import ChatAdminRights


class SessionManager:
    def __init__(self, storage, license_mgr, build_api_id: int, build_api_hash: str, log_fn, notify_ui_fn):
        self.storage = storage
        self.license_mgr = license_mgr
        self.build_api_id = int(build_api_id or 0)
        self.build_api_hash = (build_api_hash or "").strip()
        self.log_fn = log_fn
        self.notify_ui_fn = notify_ui_fn

        self.user_client = None
        self.upload_client = None
        self.browser_clients = {}
        self.bot_clients = {}
        self.bot_rr_index = 0

        self.login_client = None
        self.login_phone = ""
        self.login_hash = ""
        self.on_incoming_msg_cb = None

    def get_effective_api(self):
        # P0 1.8: No hardcoded public Telegram Desktop credentials (2040).
        # Uses user's custom my.telegram.org API ID/Hash or developer's build secrets.
        cid = int(self.storage.get_setting("custom_api_id", 0) or 0)
        chash = (self.storage.get_setting("custom_api_hash", "") or "").strip()
        if cid > 0 and chash:
            return cid, chash
        if self.build_api_id > 0 and self.build_api_hash:
            return self.build_api_id, self.build_api_hash
        return 0, ""

    def set_custom_api(self, api_id_str: str, api_hash_str: str):
        cid = int(re.sub(r"\D", "", str(api_id_str or "0")) or 0)
        chash = str(api_hash_str or "").strip()
        self.storage.set_setting("custom_api_id", cid)
        self.storage.set_setting("custom_api_hash", chash)
        return cid > 0 and bool(chash)

    async def connect_active_account(self):
        if not self.license_mgr.is_licensed():
            self.log_fn("License locked — activate key first", "WARN")
            return False

        active_acc = self.storage.get_active_account()
        if not active_acc or not active_acc.get("session"):
            self.log_fn("Ready — please connect a Telegram account", "INFO")
            return False

        aid, ahash = self.get_effective_api()
        if not aid or not ahash:
            self.log_fn("API ID & Hash required from my.telegram.org", "WARN")
            return False

        try:
            if self.user_client:
                try:
                    await self.user_client.disconnect()
                except Exception:
                    pass
                self.user_client = None

            cli = TelegramClient(StringSession(active_acc["session"]), aid, ahash)
            await cli.connect()
            if not await cli.is_user_authorized():
                self.storage.remove_account(active_acc["id"])
                self.log_fn("Telegram session expired — please login again", "WARN")
                return False

            @cli.on(events.NewMessage(incoming=True))
            async def _on_msg(event):
                if self.on_incoming_msg_cb:
                    await self.on_incoming_msg_cb(event)

            me = await cli.get_me()
            uid_str = str(me.id)
            full_name = f"{me.first_name or ''} {me.last_name or ''}".strip() or uid_str
            phone_str = f"+{me.phone}" if getattr(me, "phone", None) else active_acc.get("phone", "")
            self.storage.upsert_account(uid_str, full_name, phone_str, active_acc["session"], set_active=True)
            self.user_client = cli
            self.log_fn(f"Connected: {full_name} ({phone_str})", "INFO")

            await self.connect_linked_uploader()
            await self.connect_all_bots()
            self.notify_ui_fn("account_connected")
            return True
        except Exception as e:
            self.log_fn(f"Connect error: {e}", "ERROR")
            return False

    async def ensure_user_connected(self) -> bool:
        if not self.license_mgr.is_licensed():
            return False
        if not self.user_client:
            return await self.connect_active_account()
        if not self.user_client.is_connected():
            await self.user_client.connect()
        return bool(await self.user_client.is_user_authorized())

    async def connect_linked_uploader(self):
        up_acc = self.storage.get_uploader_account()
        if not up_acc or not up_acc.get("session"):
            if self.upload_client:
                try:
                    await self.upload_client.disconnect()
                except Exception:
                    pass
                self.upload_client = None
            return None

        if self.upload_client and self.upload_client.is_connected():
            try:
                if await self.upload_client.is_user_authorized():
                    return self.upload_client
            except Exception:
                pass

        aid, ahash = self.get_effective_api()
        if not aid or not ahash:
            return None
        try:
            cli = TelegramClient(StringSession(up_acc["session"]), aid, ahash)
            await cli.connect()
            if not await cli.is_user_authorized():
                self.storage.set_uploader_account("")
                return None
            self.upload_client = cli
            self.log_fn(f"Linked Uploader active: {up_acc.get('name', up_acc['id'])}", "INFO")
            return cli
        except Exception:
            return None

    async def get_client_for_account(self, acc_id: str = ""):
        target_id = str(acc_id or "").strip()
        active_acc = self.storage.get_active_account()
        active_id = str(active_acc["id"]) if active_acc else ""

        if not target_id or target_id == active_id:
            if await self.ensure_user_connected():
                return self.user_client, active_id
            return None, ""

        up_acc = self.storage.get_uploader_account()
        if up_acc and str(up_acc["id"]) == target_id:
            ucli = await self.connect_linked_uploader()
            if ucli:
                return ucli, target_id

        existing = self.browser_clients.get(target_id)
        if existing:
            try:
                if not existing.is_connected():
                    await existing.connect()
                if await existing.is_user_authorized():
                    return existing, target_id
            except Exception:
                pass

        all_accs = self.storage.list_accounts()
        entry = next((a for a in all_accs if str(a["id"]) == target_id), None)
        if not entry or not entry.get("session"):
            if await self.ensure_user_connected():
                return self.user_client, active_id
            return None, ""

        aid, ahash = self.get_effective_api()
        if not aid or not ahash:
            return None, ""
        cli = TelegramClient(StringSession(entry["session"]), aid, ahash)
        await cli.connect()
        if not await cli.is_user_authorized():
            return None, ""
        self.browser_clients[target_id] = cli
        return cli, target_id

    async def send_otp(self, phone: str, custom_id_str: str = "", custom_hash_str: str = ""):
        if not self.license_mgr.is_licensed():
            return False, "LICENSE_REQUIRED", "Activate your license key first", {}

        p = (phone or "").replace(" ", "").strip()
        if not p.startswith("+") or len(p) < 10:
            return False, "INVALID_PHONE", "Enter valid phone number with country code (e.g. +919876543210)", {}

        if custom_id_str or custom_hash_str:
            self.set_custom_api(custom_id_str, custom_hash_str)

        aid, ahash = self.get_effective_api()
        if not aid or not ahash:
            return (
                False,
                "API_CREDENTIALS_REQUIRED",
                "Enter your API ID & API Hash from my.telegram.org",
                {"need_api": True},
            )

        if self.login_client:
            try:
                await self.login_client.disconnect()
            except Exception:
                pass

        self.login_client = TelegramClient(StringSession(), aid, ahash)
        await self.login_client.connect()
        sent = await self.login_client.send_code_request(p)
        self.login_phone = p
        self.login_hash = sent.phone_code_hash
        self.log_fn(f"OTP sent to {p}", "INFO")
        return True, "OTP_SENT", "Verification code sent to your Telegram app", {}

    async def verify_otp(self, code_str: str):
        if not self.login_client:
            return False, "NO_LOGIN_SESSION", "Request OTP first", {"need_2fa": False}
        code = (code_str or "").replace(" ", "").replace("-", "").strip()
        if not code:
            return False, "INVALID_OTP", "Enter the OTP code", {"need_2fa": False}
        try:
            await self.login_client.sign_in(phone=self.login_phone, code=code, phone_code_hash=self.login_hash)
            sess_str = self.login_client.session.save()
            me = await self.login_client.get_me()
            uid_str = str(me.id)
            full_name = f"{me.first_name or ''} {me.last_name or ''}".strip() or uid_str
            phone_str = f"+{me.phone}" if getattr(me, "phone", None) else self.login_phone
            self.storage.upsert_account(uid_str, full_name, phone_str, sess_str, set_active=True)
            await self.login_client.disconnect()
            self.login_client = None
            await self.connect_active_account()
            return True, "LOGGED_IN", f"Logged in as {full_name}", {"need_2fa": False}
        except SessionPasswordNeededError:
            return True, "NEED_2FA", "Two-Step Verification password required", {"need_2fa": True}
        except (PhoneCodeInvalidError, PhoneCodeExpiredError):
            return False, "INVALID_OTP", "Invalid or expired OTP code", {"need_2fa": False}

    async def verify_2fa(self, password: str):
        if not self.login_client:
            return False, "NO_LOGIN_SESSION", "Session expired — send OTP again", {}
        try:
            await self.login_client.sign_in(password=password)
            sess_str = self.login_client.session.save()
            me = await self.login_client.get_me()
            uid_str = str(me.id)
            full_name = f"{me.first_name or ''} {me.last_name or ''}".strip() or uid_str
            phone_str = f"+{me.phone}" if getattr(me, "phone", None) else self.login_phone
            self.storage.upsert_account(uid_str, full_name, phone_str, sess_str, set_active=True)
            await self.login_client.disconnect()
            self.login_client = None
            await self.connect_active_account()
            return True, "LOGGED_IN", f"Logged in as {full_name}", {}
        except PasswordHashInvalidError:
            return False, "INVALID_2FA", "Incorrect 2FA password", {}

    async def logout_account(self, acc_id: str = ""):
        # P0 1.6: Terminate session on Telegram server via log_out() AND wipe local record
        target_id = str(acc_id or "").strip()
        if not target_id:
            act = self.storage.get_active_account()
            target_id = str(act["id"]) if act else ""
        if not target_id:
            return True, "LOGGED_OUT", "No active account"

        cli, _ = await self.get_client_for_account(target_id)
        if cli:
            try:
                await cli.log_out()
            except Exception:
                try:
                    await cli.disconnect()
                except Exception:
                    pass

        if self.user_client and cli is self.user_client:
            self.user_client = None
        if self.upload_client and cli is self.upload_client:
            self.upload_client = None
        self.browser_clients.pop(target_id, None)

        self.storage.remove_account(target_id)
        self.log_fn("Logged out & terminated Telegram session", "INFO")
        if self.storage.get_active_account():
            await self.connect_active_account()
        self.notify_ui_fn("account_logged_out")
        return True, "LOGGED_OUT", "Account logged out and server session terminated"

    # ---- Multi-Bot Pool ----
    async def add_bot(self, token: str):
        tok = (token or "").strip()
        if ":" not in tok:
            return False, "INVALID_BOT_TOKEN", "Enter valid @BotFather token"
        aid, ahash = self.get_effective_api()
        if not aid or not ahash:
            return False, "API_CREDENTIALS_REQUIRED", "Configure Telegram API ID & Hash first"
        cli = TelegramClient(StringSession(), aid, ahash)
        await cli.start(bot_token=tok)
        bme = await cli.get_me()
        uname = bme.username or str(bme.id)
        self.bot_clients[uname.lower()] = cli
        self.storage.upsert_bot(uname, tok, cli.session.save())
        self.log_fn(f"Added bot @{uname} to pool", "INFO")
        return True, "BOT_ADDED", f"Bot @{uname} added to pool"

    async def connect_all_bots(self):
        bots = self.storage.list_bots()
        if not bots:
            return 0
        aid, ahash = self.get_effective_api()
        if not aid or not ahash:
            return 0
        ok_cnt = 0
        for b in bots:
            uname = b["username"].lower()
            if uname in self.bot_clients and self.bot_clients[uname].is_connected():
                ok_cnt += 1
                continue
            try:
                cli = TelegramClient(StringSession(b.get("session") or ""), aid, ahash)
                await cli.start(bot_token=b["token"])
                self.bot_clients[uname] = cli
                ok_cnt += 1
            except Exception:
                pass
        return ok_cnt

    async def pick_next_uploader(self, dest_id: int, prefer_bot: bool = True):
        linked = await self.connect_linked_uploader()
        if linked:
            return linked, False
        if not prefer_bot or not self.storage.list_bots():
            return self.user_client, False
        await self.connect_all_bots()
        active_bots = [c for c in self.bot_clients.values() if c and c.is_connected()]
        if not active_bots:
            return self.user_client, False
        n = len(active_bots)
        for offset in range(n):
            idx = (self.bot_rr_index + offset) % n
            cand = active_bots[idx]
            try:
                await cand.get_input_entity(dest_id)
                self.bot_rr_index = (idx + 1) % n
                return cand, True
            except Exception:
                continue
        return self.user_client, False

    async def try_promote_bots(self, dest_id: int) -> bool:
        await self.connect_all_bots()
        rights = ChatAdminRights(
            post_messages=True,
            edit_messages=True,
            delete_messages=True,
            manage_topics=True,
            invite_users=True,
        )
        promoted = False
        for cli in list(self.bot_clients.values()):
            try:
                bme = await cli.get_me()
                await self.user_client(
                    EditAdminRequest(
                        channel=dest_id,
                        user_id=bme.username or bme.id,
                        admin_rights=rights,
                        rank="Uploader",
                    )
                )
                promoted = True
            except Exception:
                pass
        return promoted

    async def disconnect_all(self):
        for cli in [self.user_client, self.upload_client, self.login_client]:
            if cli:
                try:
                    await cli.disconnect()
                except Exception:
                    pass
        for cli in list(self.browser_clients.values()) + list(self.bot_clients.values()):
            if cli:
                try:
                    await cli.disconnect()
                except Exception:
                    pass
