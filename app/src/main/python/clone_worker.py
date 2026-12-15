import asyncio
import io
import os
import random
import time
import uuid

from telethon.errors import FloodWaitError
from telethon.tl.functions.channels import (
    CreateChannelRequest,
    ToggleForumRequest,
    GetForumTopicsRequest,
    CreateForumTopicRequest,
)
from telethon.tl.types import (
    MessageMediaWebPage,
    DocumentAttributeVideo,
    DocumentAttributeFilename,
)
from FastTelethon import download_file, stream_transfer_file
from chat_api import is_video_msg
from utils import (
    LINK_PATTERN,
    PUBLIC_LINK_PATTERN,
    apply_caption_rules,
    apply_filename_template,
    format_eta,
    get_flood_wait_seconds,
)


def get_media_uid(msg) -> str:
    if getattr(msg, "document", None) and getattr(msg.document, "id", None):
        return f"doc_{msg.document.id}"
    if getattr(msg, "photo", None) and getattr(msg.photo, "id", None):
        return f"pho_{msg.photo.id}"
    return ""


def get_msg_topic_id(msg) -> int:
    # Topic-creation service messages are the topic root themselves.
    action = getattr(msg, "action", None)
    if action and action.__class__.__name__ == "MessageActionTopicCreate":
        return int(getattr(msg, "id", 1) or 1)
    header = getattr(msg, "reply_to", None)
    if header:
        top_id = getattr(header, "reply_to_top_id", None)
        if top_id:
            return int(top_id)
        reply_id = getattr(header, "reply_to_msg_id", None)
        if reply_id and getattr(header, "forum_topic", False):
            return int(reply_id)
    # Telegram's General forum topic has the stable topic id 1.
    return 1


class CloneEngine:
    def __init__(self, storage, license_mgr, session_mgr, download_dir: str, log_fn, progress_fn, notify_ui_fn):
        self.storage = storage
        self.license_mgr = license_mgr
        self.session_mgr = session_mgr
        self.download_dir = download_dir
        self.log_fn = log_fn
        self.progress_fn = progress_fn
        self.notify_ui_fn = notify_ui_fn

        self.current_task = None
        self.active_task_id = ""
        self.pause_event = asyncio.Event()
        self.pause_event.set()
        self.pending_preview = None
        self.last_finish_time = 0.0

    def is_safe_mode(self) -> bool:
        return bool(self.storage.get_setting("safe_mode", True))

    def should_skip_message(self, msg, chat_id: str = "", check_duplicate: bool = True):
        flt = self.storage.get_setting("filters", {}) or {}
        only_vids = bool(flt.get("only_videos", False))
        min_mb = float(flt.get("min_size_mb") or 0)
        skip_dups = bool(flt.get("skip_duplicates", True))

        is_media = bool(msg.media and not isinstance(msg.media, MessageMediaWebPage))
        if only_vids:
            if not is_media or not is_video_msg(msg):
                return True, "Filtered (Only Videos ON)"

        if is_media and min_mb > 0:
            sz = int(getattr(getattr(msg, "file", None), "size", 0) or 0)
            if 0 < sz < int(min_mb * 1024 * 1024):
                return True, f"Filtered (< {min_mb:.0f} MB)"

        if check_duplicate and is_media and skip_dups:
            uid = get_media_uid(msg)
            if uid and self.storage.is_media_seen(uid):
                return True, "Duplicate Skipped"

        return False, ""

    async def parse_msg_link(self, link: str):
        s = (link or "").strip()
        m = LINK_PATTERN.search(s)
        if m:
            chat_id = int(f"-100{m.group(1)}")
            topic_id = int(m.group(2)) if m.group(2) else None
            msg_id = int(m.group(3))
            return chat_id, topic_id, msg_id
        pm = PUBLIC_LINK_PATTERN.search(s)
        if pm and pm.group(1).lower() != "c":
            ent = await self.session_mgr.user_client.get_entity(pm.group(1))
            chat_id = int(f"-100{ent.id}") if (hasattr(ent, "broadcast") or hasattr(ent, "megagroup")) else ent.id
            topic_id = int(pm.group(2)) if pm.group(2) else None
            msg_id = int(pm.group(3))
            return chat_id, topic_id, msg_id
        return None, None, None

    def _make_progress_cb(self, prefix: str, group_updater=None):
        last_t = [0.0]
        last_g = [0.0]
        start_t = [time.time()]

        async def cb(curr, tot):
            if not self.license_mgr.is_licensed():
                raise asyncio.CancelledError("License expired")
            if not self.pause_event.is_set():
                self.progress_fn(0, f"Paused • {prefix}")
                await self.pause_event.wait()
            now = time.time()
            pct = int((curr / tot * 100)) if tot else 0
            c_mb = curr / (1024 * 1024)
            t_mb = tot / (1024 * 1024)
            speed = c_mb / max(0.1, now - start_t[0])
            self.progress_fn(pct, f"{prefix} • {pct}% ({c_mb:.1f}/{t_mb:.1f} MB) • {speed:.2f} MB/s")
            if now - last_t[0] >= 2.5 or curr == tot:
                last_t[0] = now
                self.log_fn(f"{prefix}: {pct}% ({c_mb:.1f}/{t_mb:.1f} MB) at {speed:.2f} MB/s", "INFO")
            if group_updater and (now - last_g[0] >= 5 or curr == tot):
                last_g[0] = now
                filled = int(pct // 10)
                bar = "█" * filled + "░" * (10 - filled)
                await group_updater(f"{prefix}\n[{bar}] {pct}%\n{c_mb:.1f} / {t_mb:.1f} MB | {speed:.2f} MB/s")

        return cb

    async def transfer_single_message(
        self,
        source_id: int,
        msg_id: int,
        dest_id: int,
        reply_to_id,
        use_bot: bool,
        label: str,
        check_duplicate: bool = True,
        custom_name: str = "",
        source_title: str = "",
        src_client=None,
    ):
        reader_cli = src_client or self.session_mgr.user_client
        fresh = await reader_cli.get_messages(source_id, ids=msg_id)
        if not fresh or fresh.action:
            return "empty", 0

        # P0 1.8: Respect Telegram "Protect Content" (noforwards) flag
        if getattr(fresh, "noforwards", False):
            self.log_fn(f"Skipped Msg #{msg_id}: Protected content (noforwards enabled by channel owner)", "WARN")
            return "protected", 0

        skip, reason = self.should_skip_message(fresh, str(source_id), check_duplicate=check_duplicate)
        if skip:
            self.log_fn(f"{label}: {reason}", "INFO")
            return "skipped", 0

        uploader, is_bot_up = await self.session_mgr.pick_next_uploader(dest_id, prefer_bot=use_bot)
        is_cross_user = (uploader is not reader_cli) and not is_bot_up
        rules = self.storage.get_setting("caption_rules", {}) or {}
        tpl = self.storage.get_setting("filename_template", "") or ""
        is_media = bool(fresh.media and not isinstance(fresh.media, MessageMediaWebPage))
        clean_caption = apply_caption_rules(fresh.text or "", rules, is_media=is_media)

        if is_media and (fresh.document or fresh.photo):
            # 1. Fast zero-data cloud copy when same account and no custom rename
            if not is_bot_up and not is_cross_user and not (custom_name or "").strip() and not tpl:
                try:
                    await reader_cli.send_file(dest_id, fresh.media, caption=clean_caption, reply_to=reply_to_id)
                    sz = int(getattr(getattr(fresh, "file", None), "size", 0) or 0)
                    self.storage.mark_media_seen(get_media_uid(fresh), str(source_id))
                    self.storage.record_transfer_stat(sz)
                    self.progress_fn(100, f"Cloud Copied {label}")
                    return "cloud", sz
                except Exception:
                    pass

            # 2. Zero-Storage Live RAM Pipe (0 bytes written to disk)
            status_msg = None
            try:
                try:
                    status_msg = await uploader.send_message(dest_id, f"RAM Streaming {label}...", reply_to=reply_to_id)
                except Exception:
                    status_msg = None

                async def upd_grp(txt):
                    if status_msg:
                        try:
                            await uploader.edit_message(dest_id, status_msg.id, txt)
                        except Exception:
                            pass

                orig_ext = (getattr(fresh.file, "ext", None) or (".jpg" if fresh.photo else ".mp4")).lower()
                orig_name = getattr(fresh.file, "name", None) or f"media_{fresh.id}{orig_ext}"
                is_vid = is_video_msg(fresh)
                default_ext = ".mp4" if is_vid else orig_ext

                if (custom_name or "").strip():
                    upload_name = apply_filename_template("", orig_name, source_title, fresh.id, default_ext)
                    from utils import sanitize_filename
                    upload_name = sanitize_filename(custom_name, upload_name, default_ext)
                else:
                    upload_name = apply_filename_template(tpl, orig_name, source_title, fresh.id, default_ext)

                send_kwargs = {"caption": clean_caption, "reply_to": reply_to_id}
                sz = int(getattr(getattr(fresh, "file", None), "size", 0) or 0)

                if fresh.document:
                    attrs = []
                    has_vid_attr = False
                    for a in (getattr(fresh.document, "attributes", None) or []):
                        if isinstance(a, DocumentAttributeVideo):
                            has_vid_attr = True
                            attrs.append(
                                DocumentAttributeVideo(
                                    duration=a.duration,
                                    w=a.w,
                                    h=a.h,
                                    round_message=getattr(a, "round_message", False),
                                    supports_streaming=True,
                                )
                            )
                        elif not isinstance(a, DocumentAttributeFilename):
                            attrs.append(a)
                    if is_vid and not has_vid_attr:
                        attrs.append(DocumentAttributeVideo(duration=0, w=0, h=0, supports_streaming=True))
                    attrs.append(DocumentAttributeFilename(file_name=upload_name))
                    send_kwargs["attributes"] = attrs
                    send_kwargs["supports_streaming"] = is_vid

                    if getattr(fresh.document, "thumbs", None):
                        try:
                            tbuf = io.BytesIO()
                            await reader_cli.download_media(fresh, thumb=-1, file=tbuf)
                            if tbuf.tell() > 0:
                                tbuf.seek(0)
                                tbuf.name = "thumb.jpg"
                                send_kwargs["thumb"] = tbuf
                        except Exception:
                            pass

                    cb = self._make_progress_cb(f"{label} RAM Pipe", upd_grp)
                    up = await stream_transfer_file(
                        reader_cli,
                        uploader,
                        fresh.document,
                        file_name=upload_name,
                        progress_callback=cb,
                        safe_mode=self.is_safe_mode(),
                    )
                    await uploader.send_file(dest_id, up, **send_kwargs)
                else:
                    pbuf = io.BytesIO()
                    await reader_cli.download_media(fresh, file=pbuf)
                    pbuf.seek(0)
                    pbuf.name = upload_name
                    await uploader.send_file(dest_id, pbuf, **send_kwargs)

                self.storage.mark_media_seen(get_media_uid(fresh), str(source_id))
                self.storage.record_transfer_stat(sz)
                self.progress_fn(100, f"Completed {label}")
                return "media", sz
            finally:
                if status_msg:
                    try:
                        await uploader.delete_messages(dest_id, [status_msg.id])
                    except Exception:
                        pass

        elif fresh.text and clean_caption:
            await uploader.send_message(dest_id, clean_caption, reply_to=reply_to_id)
            return "text", 0

        return "empty", 0

    async def scan_clone_preview(self, mode: str, range_mode: str, link: str):
        if not await self.session_mgr.ensure_user_connected():
            raise RuntimeError("Telegram not connected or license expired")

        src_id, topic_id, anchor_id = await self.parse_msg_link(link)
        if not src_id or not anchor_id:
            raise ValueError("Invalid Telegram message link")
        if mode == "only_topic" and not topic_id:
            raise ValueError("For 'Only Topic', paste a message link from inside that topic")

        rmode = (range_mode or "all").strip().lower()
        if rmode == "below":
            start_min_id = max(0, anchor_id - 1)
            max_msg_id = None
            range_label = f"Msg #{anchor_id} -> End"
        elif rmode == "above":
            start_min_id = 0
            max_msg_id = anchor_id
            range_label = f"Start -> Msg #{anchor_id}"
        else:
            start_min_id = 0
            max_msg_id = None
            range_label = "All Messages"

        ent = await self.session_mgr.user_client.get_entity(src_id)
        title = getattr(ent, "title", "Backup")
        kwargs = {"min_id": start_min_id, "reverse": True}
        if mode == "only_topic" and topic_id:
            kwargs["reply_to"] = topic_id

        v = d = p = t = tot = skipped = protected_cnt = 0
        total_bytes = 0
        async for m in self.session_mgr.user_client.iter_messages(src_id, **kwargs):
            if mode == "only_topic" and topic_id and int(get_msg_topic_id(m)) != int(topic_id):
                continue
            if max_msg_id and m.id > max_msg_id:
                break
            if m.action:
                continue
            if getattr(m, "noforwards", False):
                protected_cnt += 1
                continue
            sk, _ = self.should_skip_message(m, str(src_id), check_duplicate=True)
            if sk:
                skipped += 1
                continue
            is_m = bool(m.media and not isinstance(m.media, MessageMediaWebPage))
            sz = int(getattr(getattr(m, "file", None), "size", 0) or 0)
            if is_m:
                total_bytes += sz
                if m.video or is_video_msg(m):
                    v += 1
                    tot += 1
                elif m.document:
                    d += 1
                    tot += 1
                elif m.photo:
                    p += 1
                    tot += 1
            elif m.text:
                t += 1
                tot += 1

        total_mb = round(total_bytes / (1024 * 1024), 1)
        # Estimate ~2.5 MB/s transfer + safe mode gap
        est_sec = (total_mb / 2.5) + (v + d) * (14 if self.is_safe_mode() else 3)
        eta_str = format_eta(est_sec)

        self.pending_preview = {
            "source_id": src_id,
            "orig_title": title,
            "mode": mode,
            "topic_id": topic_id,
            "start_min_id": start_min_id,
            "max_msg_id": max_msg_id,
            "range_label": range_label,
            "total": tot,
            "total_mb": total_mb,
            "eta": eta_str,
        }
        dest_cfg = self.storage.get_setting("dest_chat")
        dest_info = dest_cfg["title"] if dest_cfg else "Auto-Create New Channel"
        return {
            "source_title": title,
            "target_title": dest_info,
            "range_label": range_label,
            "total": tot,
            "videos": v,
            "files": d,
            "photos": p,
            "texts": t,
            "skipped": skipped,
            "protected_skipped": protected_cnt,
            "total_mb": total_mb,
            "eta": eta_str,
            "storage_used_mb": 0,
        }

    async def sync_topics(self, source_id: int, dest_id: int, dest_client=None) -> dict:
        dcli = dest_client or self.session_mgr.user_client
        tmap = {"1": 1}
        try:
            existing = {}
            try:
                dres = await dcli(GetForumTopicsRequest(channel=dest_id, offset_date=0, offset_id=0, offset_topic=0, limit=100))
                for dt in dres.topics:
                    existing[dt.title.strip().lower()] = dt.id
            except Exception:
                pass
            sres = await self.session_mgr.user_client(GetForumTopicsRequest(channel=source_id, offset_date=0, offset_id=0, offset_topic=0, limit=100))
            for t in reversed(sres.topics):
                if t.id == 1:
                    continue
                kt = t.title.strip().lower()
                if kt in existing:
                    tmap[str(t.id)] = existing[kt]
                    continue
                upd = await dcli(CreateForumTopicRequest(channel=dest_id, title=t.title))
                new_tid = 1
                for u in upd.updates:
                    if hasattr(u, "message") and hasattr(u.message, "id"):
                        new_tid = u.message.id
                        break
                    elif hasattr(u, "id"):
                        new_tid = u.id
                        break
                tmap[str(t.id)] = new_tid
                await asyncio.sleep(1.2)
        except Exception:
            pass
        return tmap

    async def start_confirmed_clone(self):
        if not self.pending_preview:
            raise RuntimeError("Run Scan & Preview first")
        if self.current_task and not self.current_task.done():
            raise RuntimeError("Another transfer task is already running")

        pv = self.pending_preview
        self.pending_preview = None
        mode = pv["mode"]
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
            tmap = await self.sync_topics(pv["source_id"], dest_id, dcli) if (mode == "all_topics" and dest_is_forum) else {}
            if not linked_ul and self.storage.list_bots():
                use_bot = True
        else:
            if mode == "all_topics":
                new_title = f"{pv['orig_title']} (Backup Topics)"
                created = await dcli(CreateChannelRequest(title=new_title, about="oT gram Backup", megagroup=True))
                dest_id = int(f"-100{created.chats[0].id}")
                await dcli(ToggleForumRequest(channel=created.chats[0], enabled=True))
                await asyncio.sleep(1.5)
                tmap = await self.sync_topics(pv["source_id"], dest_id, dcli)
                dest_is_forum = True
            else:
                suf = f"Topic {pv['topic_id']} (Backup)" if mode == "only_topic" else "(Backup)"
                new_title = f"{pv['orig_title']} {suf}"
                cr = await dcli(CreateChannelRequest(title=new_title, about="oT gram Backup", megagroup=False))
                dest_id = int(f"-100{cr.chats[0].id}")
                tmap = {}
            if not linked_ul and self.storage.list_bots():
                use_bot = await self.session_mgr.try_promote_bots(dest_id)

        task_id = f"task_{uuid.uuid4().hex[:8]}"
        task_rec = {
            "id": task_id,
            "title": f"{pv['orig_title']} -> {new_title}",
            "source_id": pv["source_id"],
            "dest_id": dest_id,
            "dest_title": new_title,
            "status": "running",
            "total_count": pv["total"],
            "copied_count": 0,
            "failed_ids": [],
            "last_msg_id": pv.get("start_min_id", 0),
            "payload": {
                "source_title": pv["orig_title"],
                "dest_topic_id": dest_topic,
                "dest_is_forum": dest_is_forum,
                "use_bot": use_bot,
                "mode": mode,
                "topic_id": pv["topic_id"],
                "topic_map": tmap,
                "max_msg_id": pv.get("max_msg_id"),
                "only_ids": [],
            },
        }
        self.storage.upsert_task(task_rec)
        self.active_task_id = task_id
        self.current_task = asyncio.create_task(self._execute_task(task_id))
        return task_rec

    async def retry_failed_task(self, task_id: str):
        old_t = self.storage.get_task(task_id)
        if not old_t:
            raise ValueError("Task not found")
        failed = old_t.get("failed_ids") or []
        if not failed:
            raise ValueError("No failed messages in this task")
        if self.current_task and not self.current_task.done():
            raise RuntimeError("Another task is currently running")

        new_id = f"retry_{uuid.uuid4().hex[:8]}"
        payload = dict(old_t.get("payload") or {})
        payload["only_ids"] = list(failed)
        task_rec = {
            "id": new_id,
            "title": f"Retry Failed: {old_t['title']}",
            "source_id": old_t["source_id"],
            "dest_id": old_t["dest_id"],
            "dest_title": old_t["dest_title"],
            "status": "running",
            "total_count": len(failed),
            "copied_count": 0,
            "failed_ids": [],
            "last_msg_id": 0,
            "payload": payload,
        }
        self.storage.upsert_task(task_rec)
        self.active_task_id = new_id
        self.current_task = asyncio.create_task(self._execute_task(new_id))
        return task_rec

    async def resume_checkpoint_if_any(self):
        if self.current_task and not self.current_task.done():
            return
        for t in self.storage.list_tasks(50):
            if t.get("status") in ("running", "paused"):
                # This method is now called only by the explicit Resume control.
                t["status"] = "running"
                self.storage.upsert_task(t)
                self.active_task_id = t["id"]
                self.current_task = asyncio.create_task(self._execute_task(t["id"]))
                self.log_fn(f"Manually resumed checkpoint task: {t['title']}", "INFO")
                self.notify_ui_fn("task_updated")
                break

    async def _execute_task(self, task_id: str):
        self.pause_event.set()
        task = self.storage.get_task(task_id)
        if not task or task.get("status") == "cancelled":
            return
        if not await self.session_mgr.ensure_user_connected():
            task["status"] = "paused"
            self.storage.upsert_task(task)
            return

        payload = task.get("payload") or {}
        src_id = int(task["source_id"])
        dest_id = int(task["dest_id"])
        dest_title = task["dest_title"]
        mode = payload.get("mode", "no_topics")
        topic_id = payload.get("topic_id")
        dest_topic = payload.get("dest_topic_id")
        dest_is_forum = bool(payload.get("dest_is_forum", False))
        use_bot = bool(payload.get("use_bot", False))
        tmap = payload.get("topic_map") or {"1": 1}
        only_ids = payload.get("only_ids") or []
        max_msg_id = payload.get("max_msg_id")
        copied = int(task.get("copied_count", 0))
        total = int(task.get("total_count", 0))
        failed_ids = list(task.get("failed_ids") or [])
        media_since_rest = 0

        async def _msg_iter():
            if only_ids:
                for mid in only_ids:
                    m = await self.session_mgr.user_client.get_messages(src_id, ids=int(mid))
                    if m and (mode != "only_topic" or not topic_id or int(get_msg_topic_id(m)) == int(topic_id)):
                        yield m
            else:
                kw = {"min_id": int(task.get("last_msg_id", 0)), "reverse": True}
                if mode == "only_topic" and topic_id:
                    kw["reply_to"] = topic_id
                async for m in self.session_mgr.user_client.iter_messages(src_id, **kw):
                    if mode == "only_topic" and topic_id and int(get_msg_topic_id(m)) != int(topic_id):
                        continue
                    yield m

        try:
            async for msg in _msg_iter():
                latest = self.storage.get_task(task_id)
                if not latest or latest.get("status") == "cancelled":
                    task["status"] = "cancelled"
                    break
                if not self.license_mgr.is_licensed():
                    task["status"] = "paused"
                    self.storage.upsert_task(task)
                    break
                if max_msg_id and msg.id > int(max_msg_id):
                    break
                if not self.pause_event.is_set():
                    task["status"] = "paused"
                    self.storage.upsert_task(task)
                    self.notify_ui_fn("task_updated")
                    await self.pause_event.wait()
                    task["status"] = "running"
                    self.storage.upsert_task(task)

                if msg.action:
                    task["last_msg_id"] = msg.id
                    continue

                retries = 0
                gap = 0
                while True:
                    try:
                        reply_to = dest_topic
                        if mode == "all_topics" and dest_is_forum:
                            stid = str(get_msg_topic_id(msg))
                            reply_to = tmap.get(stid, 1)

                        kind, _ = await self.transfer_single_message(
                            src_id,
                            msg.id,
                            dest_id,
                            reply_to,
                            use_bot,
                            f"[{copied + 1}/{total}]",
                            check_duplicate=not bool(only_ids),
                            source_title=payload.get("source_title", ""),
                        )
                        if kind == "media":
                            copied += 1
                            media_since_rest += 1
                            gap = random.randint(12, 20) if self.is_safe_mode() else 2
                        elif kind in ("cloud", "text"):
                            copied += 1
                            gap = random.randint(2, 4)
                        else:
                            gap = 0

                        task["last_msg_id"] = msg.id
                        task["copied_count"] = copied
                        self.storage.upsert_task(task)
                        self.notify_ui_fn("task_progress")
                        break
                    except FloodWaitError as fw:
                        mins = max(1, fw.seconds // 60)
                        self.log_fn(f"Telegram rate limit: waiting ~{mins} min ({fw.seconds}s), will resume automatically", "WARN")
                        await asyncio.sleep(fw.seconds + 5)
                    except asyncio.CancelledError:
                        raise
                    except Exception as e:
                        ws = get_flood_wait_seconds(e)
                        if ws is not None:
                            await asyncio.sleep(ws + 2)
                            continue
                        retries += 1
                        if retries < 3:
                            await asyncio.sleep(4)
                        else:
                            if msg.id not in failed_ids:
                                failed_ids.append(msg.id)
                            task["failed_ids"] = failed_ids
                            task["last_msg_id"] = msg.id
                            self.storage.upsert_task(task)
                            self.log_fn(f"Failed Msg #{msg.id}: {e}", "ERROR")
                            gap = 2
                            break

                if self.is_safe_mode() and media_since_rest >= 25:
                    media_since_rest = 0
                    self.log_fn("Safe Mode: 25 videos completed — resting 5 minutes", "INFO")
                    await asyncio.sleep(300)
                elif gap > 0:
                    await asyncio.sleep(gap)

            latest = self.storage.get_task(task_id) or task
            if latest.get("status") == "cancelled":
                task["status"] = "cancelled"
                self.storage.upsert_task(task)
            elif self.license_mgr.is_licensed() and task.get("status") == "running":
                task["status"] = "completed"
                self.storage.upsert_task(task)
                self.progress_fn(100, f"Completed ({copied}/{total}) -> {dest_title}")
                self.log_fn(f"Clone completed ({copied}/{total}) -> {dest_title}", "INFO")
                self.notify_ui_fn("task_completed")
        except asyncio.CancelledError:
            latest = self.storage.get_task(task_id) or task
            task["status"] = "cancelled" if latest.get("status") == "cancelled" else "stopped"
            self.storage.upsert_task(task)
            self.log_fn("Task " + task["status"] + " at " + str(copied) + "/" + str(total) + " (checkpoint saved)", "WARN")
            self.notify_ui_fn("task_updated")
        except Exception as e:
            task["status"] = "failed"
            self.storage.upsert_task(task)
            self.log_fn(f"Task error: {e}", "ERROR")
            self.notify_ui_fn("task_updated")
        finally:
            self.current_task = None

    async def save_single_to_phone(self, chat_id: int, msg_id: int, custom_name: str = "", src_client=None):
        reader_cli = src_client or self.session_mgr.user_client
        msg = await reader_cli.get_messages(chat_id, ids=msg_id)
        if not msg or not msg.media or isinstance(msg.media, MessageMediaWebPage):
            raise ValueError("Media message not found")
        if getattr(msg, "noforwards", False):
            raise PermissionError("Protected content cannot be downloaded")

        os.makedirs(self.download_dir, exist_ok=True)
        ext = (getattr(msg.file, "ext", None) or (".jpg" if msg.photo else ".mp4")).lower()
        if msg.video or ext in (".mkv", ".mov", ".webm", ".avi"):
            ext = ".mp4"
        default_fn = getattr(msg.file, "name", None) or f"oTgram_{msg_id}_{int(time.time())}{ext}"
        tpl = self.storage.get_setting("filename_template", "") or ""
        if (custom_name or "").strip():
            from utils import sanitize_filename
            final_fn = sanitize_filename(custom_name, default_fn, ext)
        else:
            final_fn = apply_filename_template(tpl, default_fn, "", msg_id, ext)

        out_path = os.path.join(self.download_dir, final_fn)
        cb = self._make_progress_cb(f"Saving {final_fn}")
        if msg.document:
            with open(out_path, "wb") as out_f:
                await download_file(reader_cli, msg.document, out_f, progress_callback=cb, safe_mode=self.is_safe_mode())
        else:
            out_path = await reader_cli.download_media(msg, file=out_path, progress_callback=cb)
        self.progress_fn(100, f"Saved: {os.path.basename(out_path)}")
        self.log_fn(f"Saved to Downloads/oTgram: {os.path.basename(out_path)}", "INFO")
        return out_path
