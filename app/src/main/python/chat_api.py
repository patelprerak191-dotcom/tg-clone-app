import os
import re
from telethon.tl.functions.channels import GetForumTopicsRequest, JoinChannelRequest, LeaveChannelRequest
from telethon.tl.functions.messages import UpdatePinnedMessageRequest, GetDialogFiltersRequest
from telethon.tl.functions.account import UpdateNotifySettingsRequest
from telethon.tl.types import (
    MessageMediaWebPage,
    InputPeerNotifySettings,
    InputMessagesFilterVideo,
    InputMessagesFilterDocument,
    InputMessagesFilterPhotos,
    InputMessagesFilterPinned,
)
from utils import LINK_PATTERN, format_duration


def is_video_msg(msg) -> bool:
    if getattr(msg, "video", None):
        return True
    ext = (getattr(getattr(msg, "file", None), "ext", None) or "").lower()
    return ext in (".mp4", ".mkv", ".mov", ".webm", ".avi", ".m4v")


def classify_entity(ent, is_chan=False, is_grp=False):
    is_forum = bool(getattr(ent, "forum", False))
    if getattr(ent, "broadcast", False) or (is_chan and not is_grp and not getattr(ent, "megagroup", False)):
        return "channel", is_forum
    if getattr(ent, "megagroup", False) or is_grp or hasattr(ent, "participants_count"):
        return "group", is_forum
    return "private", False


class ChatBrowserApi:
    def __init__(self, storage, session_mgr, stream_srv, log_fn):
        self.storage = storage
        self.session_mgr = session_mgr
        self.stream_srv = stream_srv
        self.log_fn = log_fn
        self._preload_running = False

    async def get_dialog_folders(self, cli) -> list:
        """Read Telegram-native chat folders for the currently selected account."""
        try:
            response = await cli(GetDialogFiltersRequest())
            # Telegram returns messages.DialogFilters, whose entries live in .filters.
            filters = getattr(response, "filters", response)
        except Exception as exc:
            self.log_fn(f"Could not sync Telegram folders: {exc}", "WARN")
            return []
        out = [{"id": 0, "title": "All Chats", "is_default": True}]
        for item in filters or []:
            fid = getattr(item, "id", None)
            if fid is None:
                continue
            title_obj = getattr(item, "title", None)
            title = getattr(title_obj, "text", None) or str(title_obj or f"Folder {fid}")
            out.append({"id": int(fid), "title": title, "is_default": False})
        return out

    async def fetch_all_dialogs(self, cli, resolved_id: str) -> list:
        out = []
        by_id = {}
        native_folders = await self.get_dialog_folders(cli)
        # Fetch every dialog once for the All Chats view, then fetch each
        # Telegram folder to build exact folder membership. Folder 1 is Archive.
        folder_specs = [(None, False), (1, True)] + [
            (int(f["id"]), False) for f in native_folders if int(f["id"]) not in (0, 1)
        ]

        async def _collect(folder_id: int, is_arch: bool):
            try:
                async for d in cli.iter_dialogs(limit=None, folder=folder_id):
                    cid_s = str(d.id)
                    if cid_s in by_id:
                        existing = by_id[cid_s]
                        membership_id = 0 if folder_id is None else folder_id
                        if membership_id not in existing["folder_ids"]:
                            existing["folder_ids"].append(membership_id)
                        if is_arch:
                            existing["archived"] = True
                        continue
                    ctype, is_forum = classify_entity(d.entity, d.is_channel, d.is_group)
                    last_txt = ""
                    last_time = ""
                    if getattr(d, "message", None):
                        m = d.message
                        if getattr(m, "date", None):
                            try:
                                last_time = m.date.astimezone().strftime("%H:%M")
                            except Exception:
                                pass
                        if getattr(m, "video", None) or is_video_msg(m):
                            last_txt = "Video" + (f": {m.text.splitlines()[0][:35]}" if (m.text or "").strip() else "")
                        elif getattr(m, "photo", None):
                            last_txt = "Photo"
                        elif getattr(m, "document", None):
                            fn = getattr(getattr(m, "file", None), "name", None) or "File"
                            last_txt = f"File: {fn[:35]}"
                        elif (m.text or "").strip():
                            last_txt = m.text.strip().splitlines()[0][:45]

                    out.append(
                        {
                            "id": cid_s,
                            "folder_ids": [0 if folder_id is None else folder_id],
                            "title": (d.name or cid_s).strip(),
                            "username": getattr(d.entity, "username", None) or "",
                            "type": ctype,
                            "is_forum": is_forum,
                            "archived": is_arch or bool(getattr(d, "archived", False)),
                            "pinned": bool(getattr(d, "pinned", False)),
                            "unread": int(getattr(d, "unread_count", 0) or 0),
                            "last_msg": last_txt,
                            "last_time": last_time,
                            "restricted": bool(getattr(d.entity, "noforwards", False)),
                        }
                    )
                    by_id[cid_s] = out[-1]
            except Exception as exc:
                self.log_fn(f"Folder {folder_id} sync skipped: {exc}", "WARN")

        for folder_id, is_arch in folder_specs:
            await _collect(folder_id, is_arch)
        self.storage.save_cached_dialogs(resolved_id, out)
        return out

    async def preload_all_accounts_bg(self):
        if self._preload_running:
            return
        self._preload_running = True
        try:
            for acc in self.storage.list_accounts():
                aid = str(acc.get("id") or "")
                if not aid:
                    continue
                cli, rid = await self.session_mgr.get_client_for_account(aid)
                if cli and rid:
                    items = await self.fetch_all_dialogs(cli, rid)
                    self.log_fn(f"Preloaded {len(items)} chats for {acc.get('name', rid)}", "INFO")
        finally:
            self._preload_running = False

    async def get_dialogs(self, acc_id: str = "", filter_type: str = "all", search_q: str = "", cache_only: bool = False):
        ftype = (filter_type or "all").strip().lower()
        raw_q = (search_q or "").strip()
        q = raw_q.lower()

        def _filter(items):
            res = []
            for it in items:
                if ftype == "archived":
                    if not it.get("archived"):
                        continue
                elif ftype in ("channel", "group", "private"):
                    if it.get("type") != ftype:
                        continue
                if q:
                    if (
                        q not in it.get("title", "").lower()
                        and q not in it.get("username", "").lower()
                        and q not in it.get("id", "")
                    ):
                        continue
                res.append(it)
            return res

        if cache_only:
            act = self.storage.get_active_account()
            tid = str(acc_id or (act["id"] if act else "")).strip()
            cached = self.storage.get_cached_dialogs(tid)
            return {
                "acc_id": tid,
                "from_cache": True,
                "total_count": len(cached),
                "folders": [{ "id": 0, "title": "All Chats", "is_default": True }],
                "stream_port": self.stream_srv.port,
                "stream_token": self.stream_srv.auth_token,
                "chats": _filter(cached),
            }

        cli, rid = await self.session_mgr.get_client_for_account(acc_id)
        if not cli:
            raise RuntimeError("Connect a Telegram account first")

        all_items = await self.fetch_all_dialogs(cli, rid)
        folders = await self.get_dialog_folders(cli)
        filtered = _filter(all_items)
        seen = {x["id"] for x in filtered}

        if raw_q:
            try:
                ent = None
                m = LINK_PATTERN.search(raw_q)
                if m:
                    ent = await cli.get_entity(int(f"-100{m.group(1)}"))
                elif re.fullmatch(r"-?\d+", raw_q):
                    ent = await cli.get_entity(int(raw_q))
                elif "t.me/" in q or raw_q.startswith("@"):
                    clean = raw_q.replace("https://t.me/", "").replace("http://t.me/", "").strip("/@").split("/")[0]
                    if clean and clean.lower() != "c":
                        ent = await cli.get_entity(clean)
                if ent is not None:
                    fid = int(f"-100{ent.id}") if (hasattr(ent, "broadcast") or hasattr(ent, "megagroup")) else int(ent.id)
                    if str(fid) not in seen:
                        ctype, is_forum = classify_entity(ent)
                        title = (
                            getattr(ent, "title", None)
                            or f"{getattr(ent, 'first_name', '')} {getattr(ent, 'last_name', '')}"
                        ).strip() or str(fid)
                        filtered.insert(
                            0,
                            {
                                "id": str(fid),
                                "title": title,
                                "username": getattr(ent, "username", None) or "",
                                "type": ctype,
                                "is_forum": is_forum,
                                "archived": False,
                                "pinned": False,
                                "unread": 0,
                                "last_msg": "Direct Match",
                                "last_time": "",
                                "restricted": bool(getattr(ent, "noforwards", False)),
                            },
                        )
            except Exception:
                pass

        return {
            "acc_id": rid,
            "from_cache": False,
            "total_count": len(all_items),
            "folders": folders,
            "stream_port": self.stream_srv.port,
            "stream_token": self.stream_srv.auth_token,
            "chats": filtered,
        }

    async def get_messages(
        self,
        acc_id: str,
        chat_id: str,
        offset_id: int = 0,
        topic_id: int = 0,
        media_filter: str = "all",
        search_q: str = "",
        limit: int = 40,
    ):
        cli, rid = await self.session_mgr.get_client_for_account(acc_id)
        if not cli:
            raise RuntimeError("Account not connected")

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

        sub_parts = []
        if members_cnt:
            sub_parts.append(f"{members_cnt:,} members")
        if is_restricted:
            sub_parts.append("Protected")
        if uname:
            sub_parts.append(f"@{uname}")

        topics_out = []
        if is_forum:
            try:
                tres = await cli(GetForumTopicsRequest(channel=cid, offset_date=0, offset_id=0, offset_topic=0, limit=100))
                for t in tres.topics:
                    topics_out.append({"id": int(t.id), "title": getattr(t, "title", f"Topic #{t.id}")})
            except Exception:
                pass

        pinned_preview = ""
        try:
            pin_list = await cli.get_messages(cid, filter=InputMessagesFilterPinned(), limit=1)
            if pin_list:
                pmsg = pin_list[0]
                ptxt = (pmsg.text or "").strip().splitlines()[0][:55] if (pmsg.text or "").strip() else "Pinned Media"
                pinned_preview = f"Pinned #{int(pmsg.id)}: {ptxt}"
        except Exception:
            pass

        kwargs = {"limit": int(limit)}
        if int(offset_id or 0) > 0:
            kwargs["offset_id"] = int(offset_id)
        if int(topic_id or 0) > 0:
            kwargs["reply_to"] = int(topic_id)

        mf = (media_filter or "all").strip().lower()
        if mf == "video":
            kwargs["filter"] = InputMessagesFilterVideo()
        elif mf == "file":
            kwargs["filter"] = InputMessagesFilterDocument()
        elif mf == "photo":
            kwargs["filter"] = InputMessagesFilterPhotos()

        sq = (search_q or "").strip()
        if sq:
            kwargs["search"] = sq

        msgs_out = []
        async for m in cli.iter_messages(cid, **kwargs):
            if m.action:
                continue

            sender_name = "You" if m.out else ""
            if not sender_name and getattr(m, "sender", None):
                s = m.sender
                sender_name = getattr(s, "title", None) or (
                    f"{getattr(s, 'first_name', '')} {getattr(s, 'last_name', '')}".strip()
                )
            if not sender_name:
                sender_name = chat_title

            fwd_from = ""
            if getattr(m, "fwd_from", None):
                fwd_from = getattr(m.fwd_from, "from_name", None) or "Forwarded"

            reply_preview = ""
            if getattr(m, "reply_to", None) and getattr(m.reply_to, "reply_to_msg_id", None):
                rmid = int(m.reply_to.reply_to_msg_id)
                if rmid != int(topic_id or 0):
                    reply_preview = f"Reply to #{rmid}"

            t_str = ""
            date_iso = ""
            if getattr(m, "date", None):
                try:
                    t_str = m.date.astimezone().strftime("%H:%M")
                    date_iso = m.date.astimezone().strftime("%d %b %Y")
                except Exception:
                    pass

            mtype = ""
            fname = ""
            sz_mb = 0.0
            dur_str = ""
            has_thumb = False

            is_m = bool(m.media and not isinstance(m.media, MessageMediaWebPage))
            if is_m:
                if m.video or is_video_msg(m):
                    mtype = "video"
                    sz_mb = round((getattr(getattr(m, "file", None), "size", 0) or 0) / (1024 * 1024), 1)
                    fname = getattr(getattr(m, "file", None), "name", None) or f"Video_{m.id}.mp4"
                    dur_str = format_duration(getattr(getattr(m, "file", None), "duration", 0))
                    has_thumb = bool(getattr(getattr(m, "document", None), "thumbs", None))
                    if getattr(m, "document", None):
                        self.stream_srv.doc_cache[(rid, cid, int(m.id))] = m.document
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

            saved_pos = self.storage.get_playback_pos(f"{rid}:{cid}:{m.id}")

            msgs_out.append(
                {
                    "id": int(m.id),
                    "out": bool(m.out),
                    "sender": sender_name[:32],
                    "fwd_from": fwd_from[:36],
                    "reply_preview": reply_preview,
                    "time": t_str,
                    "date_label": date_iso,
                    "text": (m.text or "").strip(),
                    "media_type": mtype,
                    "file_name": fname,
                    "size_mb": sz_mb,
                    "duration": dur_str,
                    "has_thumb": has_thumb,
                    "msg_link": msg_link,
                    "views": int(getattr(m, "views", 0) or 0),
                    "resume_ms": int(saved_pos.get("position_ms", 0)),
                    "restricted": is_restricted or bool(getattr(m, "noforwards", False)),
                }
            )

        msgs_out.reverse()
        return {
            "acc_id": rid,
            "chat_id": str(cid),
            "chat_title": chat_title,
            "sub_info": " • ".join(sub_parts),
            "is_forum": is_forum,
            "is_left": is_left,
            "restricted": is_restricted,
            "topics": topics_out,
            "pinned_preview": pinned_preview,
            "stream_port": self.stream_srv.port,
            "stream_token": self.stream_srv.auth_token,
            "messages": msgs_out,
        }

    async def send_text(self, acc_id: str, chat_id: str, text: str, reply_to_id: int = 0):
        cli, _ = await self.session_mgr.get_client_for_account(acc_id)
        if not cli:
            raise RuntimeError("Account not connected")
        cid = int(str(chat_id).strip())
        r_id = int(reply_to_id or 0) or None
        await cli.send_message(cid, text.strip(), reply_to=r_id)

    async def send_file(self, acc_id: str, chat_id: str, file_path: str, caption: str = "", reply_to_id: int = 0, progress_cb=None):
        if not file_path or not os.path.exists(file_path):
            raise FileNotFoundError("Selected file not found")
        cli, _ = await self.session_mgr.get_client_for_account(acc_id)
        if not cli:
            raise RuntimeError("Account not connected")
        cid = int(str(chat_id).strip())
        r_id = int(reply_to_id or 0) or None
        fname = os.path.basename(file_path)
        await cli.send_file(
            cid,
            file_path,
            caption=(caption or "").strip(),
            reply_to=r_id,
            supports_streaming=fname.lower().endswith((".mp4", ".mkv", ".mov", ".webm")),
            progress_callback=progress_cb,
        )
        try:
            os.remove(file_path)
        except Exception:
            pass

    async def msg_action(self, acc_id: str, chat_id: str, msg_id: int, action: str, extra_arg: str = ""):
        cli, _ = await self.session_mgr.get_client_for_account(acc_id)
        if not cli:
            raise RuntimeError("Account not connected")
        cid = int(str(chat_id).strip())
        mid = int(msg_id or 0)
        act = (action or "").strip().lower()

        if act == "delete":
            await cli.delete_messages(cid, [mid])
            return "Message deleted"
        elif act == "edit":
            await cli.edit_message(cid, mid, extra_arg.strip())
            return "Message edited"
        elif act == "pin":
            await cli(UpdatePinnedMessageRequest(peer=cid, id=mid, silent=True))
            return "Message pinned"
        elif act == "forward":
            target_cid = int(str(extra_arg).strip())
            await cli.forward_messages(target_cid, [mid], cid)
            return "Message forwarded"
        elif act == "join":
            await cli(JoinChannelRequest(cid))
            return "Joined channel/group"
        elif act == "leave":
            await cli(LeaveChannelRequest(cid))
            return "Left channel/group"
        elif act == "mute":
            await cli(UpdateNotifySettingsRequest(peer=cid, settings=InputPeerNotifySettings(mute_until=2147483647)))
            return "Chat muted"
        elif act == "unmute":
            await cli(UpdateNotifySettingsRequest(peer=cid, settings=InputPeerNotifySettings(mute_until=0)))
            return "Chat unmuted"
        raise ValueError("Unsupported action")
