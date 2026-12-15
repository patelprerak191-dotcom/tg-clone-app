import asyncio
import random
from telethon.errors import FloodWaitError
from telethon.tl.functions.channels import CreateChannelRequest, ToggleForumRequest
from clone_worker import get_msg_topic_id
from utils import get_flood_wait_seconds


class MonitorEngine:
    def __init__(self, storage, license_mgr, session_mgr, clone_engine, log_fn, notify_ui_fn):
        self.storage = storage
        self.license_mgr = license_mgr
        self.session_mgr = session_mgr
        self.clone_engine = clone_engine
        self.log_fn = log_fn
        self.notify_ui_fn = notify_ui_fn
        self.queue = asyncio.Queue()
        self.lock = asyncio.Lock()
        self.busy = False

    async def on_incoming_message(self, event):
        if not event.chat_id or event.message.action or not self.license_mgr.is_licensed():
            return
        for mon in self.storage.list_monitors():
            if int(mon["source_id"]) != int(event.chat_id):
                continue
            if mon["paused"] or mon.get("cancelled"):
                continue
            if mon["mode"] == "only_topic" and int(get_msg_topic_id(event.message)) != int(mon.get("topic_id") or 0):
                continue
            # Queue messages arriving during the initial scan too; live_loop
            # waits for backfill_done so no message is lost during the hand-off.
            await self.queue.put((mon["mkey"], int(event.message.id)))

    async def add_monitor(self, mode: str, range_mode: str, link: str):
        if not await self.session_mgr.ensure_user_connected():
            raise RuntimeError("Connect Telegram account first")
        src_id, topic_id, anchor_id = await self.clone_engine.parse_msg_link(link)
        if not src_id or not anchor_id:
            raise ValueError("Invalid Telegram message link")
        # Infer scope from the actual Telegram link. A topic message link always
        # means topic-only monitoring; a group/channel link means group scope.
        # Preserve explicit all_topics mode when the user selected it for a forum.
        if topic_id:
            mode = "only_topic"
        elif mode == "only_topic":
            raise ValueError("Paste a message link from inside the exact forum topic")
        else:
            mode = "all_topics" if mode == "all_topics" else "no_topics"

        mkey = f"{src_id}_{topic_id if mode == 'only_topic' else mode}"
        if self.storage.get_monitor(mkey):
            raise ValueError("Already monitoring this source")

        ent = await self.session_mgr.user_client.get_entity(src_id)
        title = getattr(ent, "title", "Live Source")
        dest_cfg = self.storage.get_setting("dest_chat")
        linked_ul = await self.session_mgr.connect_linked_uploader()
        dcli = linked_ul or self.session_mgr.user_client
        use_bot = False
        dest_topic = None
        dest_is_forum = False

        if dest_cfg:
            dest_id = int(dest_cfg["id"])
            new_title = dest_cfg["title"]
            dest_topic = dest_cfg.get("topic_id")
            dest_is_forum = bool(dest_cfg.get("is_forum", False))
            tmap = await self.clone_engine.sync_topics(src_id, dest_id, dcli) if (mode == "all_topics" and dest_is_forum) else {}
            if not linked_ul and self.storage.list_bots():
                use_bot = True
        else:
            if mode == "all_topics":
                new_title = f"{title} (Live Topics)"
                cr = await dcli(CreateChannelRequest(title=new_title, about="oT gram 24/7 Live", megagroup=True))
                dest_id = int(f"-100{cr.chats[0].id}")
                await dcli(ToggleForumRequest(channel=cr.chats[0], enabled=True))
                await asyncio.sleep(1.5)
                tmap = await self.clone_engine.sync_topics(src_id, dest_id, dcli)
                dest_is_forum = True
            else:
                suf = f"Topic {topic_id} (Live)" if mode == "only_topic" else "(Live)"
                new_title = f"{title} {suf}"
                cr = await dcli(CreateChannelRequest(title=new_title, about="oT gram 24/7 Live", megagroup=False))
                dest_id = int(f"-100{cr.chats[0].id}")
                tmap = {}
            if not linked_ul and self.storage.list_bots():
                use_bot = await self.session_mgr.try_promote_bots(dest_id)

        # Persist a scan window based on the pasted message link.
        # "below" = link message and newer; "above" = older messages up to link.
        start_from = max(0, anchor_id - 1) if (range_mode or "").lower() == "below" else 0
        mon = {
            "mkey": mkey,
            "source_id": src_id,
            "source_title": title,
            "dest_id": dest_id,
            "dest_title": new_title,
            "dest_topic_id": dest_topic,
            "dest_is_forum": dest_is_forum,
            "use_bot": use_bot,
            "mode": mode,
            "topic_id": topic_id,
            "anchor_id": int(anchor_id),
            "range_mode": (range_mode or "all").lower(),
            "topic_map": tmap,
            "paused": False,
            "backfill_done": False,
            "last_msg_id": start_from,
        }
        self.storage.upsert_monitor(mon)
        self.log_fn(f"24/7 Monitor started: {title} -> {new_title}", "INFO")
        self.notify_ui_fn("monitors_updated")
        return mon

    async def _process_one(self, mon: dict, msg_id: int) -> bool:
        retries = 0
        while retries < 3:
            if not self.license_mgr.is_licensed():
                return False
            try:
                if not await self.session_mgr.ensure_user_connected():
                    return False
                reply_to = mon.get("dest_topic_id")
                if mon.get("mode") == "only_topic":
                    fresh = await self.session_mgr.user_client.get_messages(mon["source_id"], ids=msg_id)
                    if not fresh or fresh.action or int(get_msg_topic_id(fresh)) != int(mon.get("topic_id") or 0):
                        return True
                    if mon.get("dest_topic_id"):
                        reply_to = int(mon["dest_topic_id"])
                if mon.get("mode") == "all_topics" and mon.get("dest_is_forum"):
                    fresh = await self.session_mgr.user_client.get_messages(mon["source_id"], ids=msg_id)
                    if not fresh or fresh.action:
                        return True
                    stid = str(get_msg_topic_id(fresh))
                    reply_to = (mon.get("topic_map") or {}).get(stid, 1)

                kind, _ = await self.clone_engine.transfer_single_message(
                    mon["source_id"],
                    msg_id,
                    mon["dest_id"],
                    reply_to,
                    bool(mon.get("use_bot")),
                    f"Monitor #{msg_id}",
                    source_title=mon.get("source_title", ""),
                )
                if kind == "media":
                    await asyncio.sleep(random.randint(10, 16))
                elif kind in ("cloud", "text"):
                    await asyncio.sleep(2)
                return True
            except FloodWaitError as fw:
                await asyncio.sleep(fw.seconds + 5)
            except Exception as e:
                ws = get_flood_wait_seconds(e)
                if ws is not None:
                    await asyncio.sleep(ws + 2)
                    continue
                retries += 1
                await asyncio.sleep(4)
        return False

    async def backfill_loop(self):
        while True:
            if not self.license_mgr.is_licensed() or not self.storage.get_active_account():
                await asyncio.sleep(4)
                continue
            found = False
            for mon in self.storage.list_monitors():
                if mon["paused"] or mon["backfill_done"]:
                    continue
                if not await self.session_mgr.ensure_user_connected():
                    await asyncio.sleep(5)
                    continue
                found = True
                mkey = mon["mkey"]
                kw = {"min_id": int(mon["last_msg_id"]), "reverse": True}
                if (mon.get("range_mode") or "").lower() == "above":
                    kw = {"max_id": int(mon.get("anchor_id") or 0) + 1, "reverse": True}
                if mon["mode"] == "only_topic" and mon.get("topic_id"):
                    kw["reply_to"] = int(mon["topic_id"])
                interrupted = False
                try:
                    async for msg in self.session_mgr.user_client.iter_messages(mon["source_id"], **kw):
                        cur = self.storage.get_monitor(mkey)
                        if not cur or cur["paused"] or cur.get("cancelled") or not self.license_mgr.is_licensed():
                            interrupted = True
                            break
                        while self.clone_engine.current_task and not self.clone_engine.current_task.done():
                            await asyncio.sleep(3)
                        if mon["mode"] == "only_topic" and mon.get("topic_id") and int(get_msg_topic_id(msg)) != int(mon["topic_id"]):
                            cur["last_msg_id"] = msg.id
                            self.storage.upsert_monitor(cur)
                            continue
                        if msg.action:
                            cur["last_msg_id"] = msg.id
                            self.storage.upsert_monitor(cur)
                            continue
                        async with self.lock:
                            self.busy = True
                            try:
                                await self._process_one(cur, msg.id)
                            finally:
                                self.busy = False
                        cur = self.storage.get_monitor(mkey)
                        if cur:
                            cur["last_msg_id"] = msg.id
                            self.storage.upsert_monitor(cur)
                    if not interrupted:
                        cur = self.storage.get_monitor(mkey)
                        if cur and not cur["paused"] and not cur.get("cancelled"):
                            cur["backfill_done"] = True
                            self.storage.upsert_monitor(cur)
                            self.log_fn(f"Monitor synced & 24/7 live: {cur['source_title']}", "INFO")
                            self.notify_ui_fn("monitors_updated")
                except Exception as e:
                    self.log_fn(f"Monitor sync warning: {e}", "WARN")
                    await asyncio.sleep(6)
            await asyncio.sleep(5 if not found else 2)

    async def live_loop(self):
        while True:
            mkey, msg_id = await self.queue.get()
            mon = self.storage.get_monitor(mkey)
            while mon and not mon["paused"] and not mon.get("cancelled") and not mon["backfill_done"]:
                await asyncio.sleep(1)
                mon = self.storage.get_monitor(mkey)
            while self.clone_engine.current_task and not self.clone_engine.current_task.done():
                await asyncio.sleep(3)
            mon = self.storage.get_monitor(mkey)
            if not mon or mon["paused"] or mon.get("cancelled") or not self.license_mgr.is_licensed() or msg_id <= mon["last_msg_id"]:
                self.queue.task_done()
                continue
            async with self.lock:
                self.busy = True
                try:
                    await self._process_one(mon, msg_id)
                    cur = self.storage.get_monitor(mkey)
                    if cur:
                        cur["last_msg_id"] = msg_id
                        self.storage.upsert_monitor(cur)
                finally:
                    self.busy = False
            self.queue.task_done()
