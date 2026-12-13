import json
import os
import re
import time
from datetime import datetime, timezone

LINK_PATTERN = re.compile(r"https?://t\.me/c/(\d+)/(?:(\d+)/)?(\d+)")
PUBLIC_LINK_PATTERN = re.compile(r"https?://t\.me/([A-Za-z0-9_]+)/(?:(\d+)/)?(\d+)")
MENTION_RE = re.compile(r"@[A-Za-z0-9_]{3,}")
URL_RE = re.compile(r"(?:https?://|t\.me/)\S+", re.IGNORECASE)
PHONE_MASK_RE = re.compile(r"(\+\d{2})\d{4,8}(\d{3})")
TOKEN_MASK_RE = re.compile(r"\b(OTG|TG)-[A-Z0-9]{4,}\b")


def make_response(ok: bool, code: str, message: str, data=None) -> str:
    return json.dumps(
        {
            "ok": bool(ok),
            "code": str(code or ("OK" if ok else "ERROR")),
            "message": str(message or ""),
            "data": data if data is not None else {},
        },
        ensure_ascii=False,
    )


def mask_sensitive(text: str) -> str:
    if not text:
        return ""
    s = str(text)
    s = PHONE_MASK_RE.sub(r"\1****\2", s)
    s = TOKEN_MASK_RE.sub(r"\1-****", s)
    # Mask long base64 Telethon StringSessions if accidentally logged
    s = re.sub(r"\b1[A-Za-z0-9+/=_-]{60,}\b", "[SESSION_MASKED]", s)
    return s


def format_duration(sec_val) -> str:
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


def format_eta(seconds: float) -> str:
    sec = max(0, int(seconds))
    if sec < 60:
        return f"~{sec}s"
    mins, s = divmod(sec, 60)
    if mins < 60:
        return f"~{mins}m {s}s"
    hrs, m = divmod(mins, 60)
    return f"~{hrs}h {m}m"


def apply_caption_rules(raw_text: str, rules: dict, is_media: bool = True) -> str:
    rules = rules or {}
    txt = raw_text or ""

    if rules.get("strip_mentions"):
        txt = MENTION_RE.sub("", txt)
    if rules.get("strip_links"):
        txt = URL_RE.sub("", txt)

    find_t = (rules.get("find_text") or "").strip()
    repl_t = rules.get("replace_text") or ""
    if find_t:
        txt = txt.replace(find_t, repl_t)

    lines = [re.sub(r"[ \t]{2,}", " ", ln).strip() for ln in txt.splitlines()]
    txt = "\n".join([ln for ln in lines if ln != "" or len(lines) <= 1]).strip()

    footer = (rules.get("footer") or "").strip()
    if footer:
        txt = f"{txt}\n\n{footer}".strip() if txt else footer

    max_len = 1020 if is_media else 4090
    if len(txt) > max_len:
        txt = txt[: max_len - 3] + "..."
    return txt


def apply_filename_template(
    template_str: str,
    orig_name: str,
    chat_title: str = "",
    msg_id: int = 0,
    default_ext: str = ".mp4",
) -> str:
    tpl = (template_str or "").strip()
    base_orig, ext_orig = os.path.splitext(orig_name or f"file_{msg_id}{default_ext}")
    ext = ext_orig if ext_orig else default_ext

    if not tpl:
        raw_name = f"{base_orig}{ext}"
    else:
        date_str = datetime.now(timezone.utc).strftime("%Y-%m-%d")
        safe_chat = re.sub(r'[\\/:*?"<>|\r\n]+', "_", (chat_title or "Chat")).strip(" .")[:32]
        rendered = (
            tpl.replace("{chat}", safe_chat)
            .replace("{date}", date_str)
            .replace("{id}", str(msg_id))
            .replace("{name}", base_orig)
        )
        raw_name = rendered

    return sanitize_filename(raw_name, f"{base_orig}{ext}", ext)


def sanitize_filename(custom_name: str, fallback_name: str, default_ext: str = ".mp4") -> str:
    raw = (custom_name or "").strip()
    if not raw:
        return fallback_name
    cleaned = re.sub(r'[\\/:*?"<>|\r\n]+', "_", raw).strip(" .")
    if not cleaned:
        return fallback_name
    _, ext = os.path.splitext(cleaned)
    valid_exts = (
        ".mp4", ".mkv", ".mov", ".webm", ".avi", ".m4v",
        ".pdf", ".zip", ".jpg", ".jpeg", ".png", ".mp3", ".m4a", ".epub", ".txt",
    )
    if ext.lower() in valid_exts:
        return cleaned
    return f"{cleaned}{default_ext}"


def get_flood_wait_seconds(err: Exception):
    msg = str(err or "")
    m = re.search(r"FLOOD_(?:PREMIUM_)?WAIT_(\d+)", msg)
    if m:
        return int(m.group(1))
    m2 = re.search(r"A wait of (\d+) seconds is required", msg)
    if m2:
        return int(m2.group(1))
    sec = getattr(err, "seconds", None)
    if isinstance(sec, int) and sec > 0:
        return sec
    return None
