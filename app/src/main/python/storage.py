import json
import os
import sqlite3
import threading
import time
from datetime import datetime, timezone

from utils import mask_sensitive

SCHEMA_VERSION = 2


class AppStorage:
    def __init__(self, db_path: str):
        self.db_path = db_path
        self.lock = threading.RLock()
        os.makedirs(os.path.dirname(os.path.abspath(db_path)), exist_ok=True)
        self.conn = sqlite3.connect(db_path, check_same_thread=False)
        self.conn.row_factory = sqlite3.Row
        with self.lock:
            self.conn.execute("PRAGMA journal_mode=WAL;")
            self.conn.execute("PRAGMA synchronous=NORMAL;")
            self._migrate()

    def _migrate(self):
        cur = self.conn.cursor()
        cur.execute("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT)")
        row = cur.execute("SELECT value FROM meta WHERE key='db_version'").fetchone()
        ver = int(row["value"]) if row else 0

        if ver < 1:
            cur.executescript(
                """
                CREATE TABLE IF NOT EXISTS settings (
                    key TEXT PRIMARY KEY,
                    value TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS accounts (
                    id TEXT PRIMARY KEY,
                    name TEXT DEFAULT '',
                    phone TEXT DEFAULT '',
                    session TEXT NOT NULL,
                    is_active INTEGER DEFAULT 0,
                    is_uploader INTEGER DEFAULT 0,
                    updated_at INTEGER DEFAULT 0
                );
                CREATE TABLE IF NOT EXISTS bots (
                    username TEXT PRIMARY KEY,
                    token TEXT NOT NULL,
                    session TEXT DEFAULT '',
                    added_at INTEGER DEFAULT 0
                );
                CREATE TABLE IF NOT EXISTS monitors (
                    mkey TEXT PRIMARY KEY,
                    source_id INTEGER NOT NULL,
                    source_title TEXT DEFAULT '',
                    dest_id INTEGER NOT NULL,
                    dest_title TEXT DEFAULT '',
                    dest_topic_id INTEGER,
                    dest_is_forum INTEGER DEFAULT 0,
                    use_bot INTEGER DEFAULT 0,
                    mode TEXT DEFAULT 'no_topics',
                    topic_id INTEGER,
                    topic_map TEXT DEFAULT '{}',
                    paused INTEGER DEFAULT 0,
                    backfill_done INTEGER DEFAULT 0,
                    last_msg_id INTEGER DEFAULT 0,
                    anchor_id INTEGER DEFAULT 0,
                    range_mode TEXT DEFAULT 'all'
                );
                CREATE TABLE IF NOT EXISTS seen_media (
                    uid TEXT PRIMARY KEY,
                    chat_id TEXT DEFAULT '',
                    added_at INTEGER DEFAULT 0
                );
                CREATE INDEX IF NOT EXISTS idx_seen_chat ON seen_media(chat_id);

                CREATE TABLE IF NOT EXISTS tasks (
                    id TEXT PRIMARY KEY,
                    title TEXT DEFAULT '',
                    source_id INTEGER DEFAULT 0,
                    dest_id INTEGER DEFAULT 0,
                    dest_title TEXT DEFAULT '',
                    status TEXT DEFAULT 'queued',
                    total_count INTEGER DEFAULT 0,
                    copied_count INTEGER DEFAULT 0,
                    failed_ids TEXT DEFAULT '[]',
                    last_msg_id INTEGER DEFAULT 0,
                    payload_json TEXT DEFAULT '{}',
                    updated_at INTEGER DEFAULT 0
                );
                CREATE TABLE IF NOT EXISTS logs (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts TEXT NOT NULL,
                    level TEXT NOT NULL,
                    message TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS cached_dialogs (
                    acc_id TEXT PRIMARY KEY,
                    dialogs_json TEXT NOT NULL,
                    updated_at INTEGER DEFAULT 0
                );
                CREATE TABLE IF NOT EXISTS playback_positions (
                    media_key TEXT PRIMARY KEY,
                    position_ms INTEGER DEFAULT 0,
                    duration_ms INTEGER DEFAULT 0,
                    updated_at INTEGER DEFAULT 0
                );
                CREATE TABLE IF NOT EXISTS daily_stats (
                    day_key TEXT PRIMARY KEY,
                    files_count INTEGER DEFAULT 0,
                    bytes_total INTEGER DEFAULT 0
                );
                """
            )
            cur.execute("INSERT OR REPLACE INTO meta(key, value) VALUES('db_version', '1')")
            self.conn.commit()
            ver = 1

        if ver < 2:
            cols = {r["name"] for r in cur.execute("PRAGMA table_info(monitors)").fetchall()}
            if "anchor_id" not in cols:
                cur.execute("ALTER TABLE monitors ADD COLUMN anchor_id INTEGER DEFAULT 0")
            if "range_mode" not in cols:
                cur.execute("ALTER TABLE monitors ADD COLUMN range_mode TEXT DEFAULT 'all'")
            cur.execute("UPDATE meta SET value='2' WHERE key='db_version'")
            self.conn.commit()

    # ---- Settings KV ----
    def get_setting(self, key: str, default=None):
        with self.lock:
            row = self.conn.execute("SELECT value FROM settings WHERE key=?", (key,)).fetchone()
            if not row:
                return default
            try:
                return json.loads(row["value"])
            except Exception:
                return row["value"]

    def set_setting(self, key: str, value):
        with self.lock:
            raw = json.dumps(value, ensure_ascii=False)
            self.conn.execute("INSERT OR REPLACE INTO settings(key, value) VALUES(?, ?)", (key, raw))
            self.conn.commit()

    # ---- Accounts ----
    def list_accounts(self):
        with self.lock:
            rows = self.conn.execute("SELECT * FROM accounts ORDER BY updated_at DESC").fetchall()
            return [dict(r) for r in rows]

    def upsert_account(self, acc_id: str, name: str, phone: str, session: str, set_active: bool = True):
        with self.lock:
            now_ts = int(time.time())
            if set_active:
                self.conn.execute("UPDATE accounts SET is_active=0")
                self.conn.execute("UPDATE accounts SET is_uploader=0 WHERE id=?", (acc_id,))
            existing = self.conn.execute("SELECT * FROM accounts WHERE id=?", (acc_id,)).fetchone()
            if existing:
                act_val = 1 if set_active else existing["is_active"]
                up_val = 0 if set_active else existing["is_uploader"]
                self.conn.execute(
                    "UPDATE accounts SET name=?, phone=?, session=?, is_active=?, is_uploader=?, updated_at=? WHERE id=?",
                    (name, phone or existing["phone"], session, act_val, up_val, now_ts, acc_id),
                )
            else:
                self.conn.execute(
                    "INSERT INTO accounts(id, name, phone, session, is_active, is_uploader, updated_at) VALUES(?,?,?,?,?,?,?)",
                    (acc_id, name, phone, session, 1 if set_active else 0, 0, now_ts),
                )
            self.conn.commit()

    def get_active_account(self):
        with self.lock:
            row = self.conn.execute("SELECT * FROM accounts WHERE is_active=1 LIMIT 1").fetchone()
            return dict(row) if row else None

    def get_uploader_account(self):
        with self.lock:
            row = self.conn.execute("SELECT * FROM accounts WHERE is_uploader=1 AND is_active=0 LIMIT 1").fetchone()
            return dict(row) if row else None

    def set_active_account(self, acc_id: str):
        with self.lock:
            self.conn.execute("UPDATE accounts SET is_active=0")
            self.conn.execute("UPDATE accounts SET is_active=1, is_uploader=0 WHERE id=?", (acc_id,))
            self.conn.commit()

    def set_uploader_account(self, acc_id: str):
        with self.lock:
            self.conn.execute("UPDATE accounts SET is_uploader=0")
            if acc_id:
                self.conn.execute("UPDATE accounts SET is_uploader=1 WHERE id=? AND is_active=0", (acc_id,))
            self.conn.commit()

    def remove_account(self, acc_id: str):
        with self.lock:
            was_active = self.conn.execute("SELECT is_active FROM accounts WHERE id=?", (acc_id,)).fetchone()
            self.conn.execute("DELETE FROM accounts WHERE id=?", (acc_id,))
            if was_active and was_active["is_active"]:
                nxt = self.conn.execute("SELECT id FROM accounts LIMIT 1").fetchone()
                if nxt:
                    self.conn.execute("UPDATE accounts SET is_active=1 WHERE id=?", (nxt["id"],))
            self.conn.commit()

    # ---- Bots ----
    def list_bots(self):
        with self.lock:
            rows = self.conn.execute("SELECT * FROM bots ORDER BY added_at ASC").fetchall()
            return [dict(r) for r in rows]

    def upsert_bot(self, username: str, token: str, session: str = ""):
        with self.lock:
            self.conn.execute(
                "INSERT OR REPLACE INTO bots(username, token, session, added_at) VALUES(?,?,?,?)",
                (username, token, session, int(time.time())),
            )
            self.conn.commit()

    def remove_bot(self, username: str):
        with self.lock:
            self.conn.execute("DELETE FROM bots WHERE LOWER(username)=LOWER(?)", (username,))
            self.conn.commit()

    def clear_bots(self):
        with self.lock:
            self.conn.execute("DELETE FROM bots")
            self.conn.commit()

    # ---- Seen Media (O(1) Indexed Deduplication) ----
    def is_media_seen(self, uid: str) -> bool:
        if not uid:
            return False
        with self.lock:
            row = self.conn.execute("SELECT 1 FROM seen_media WHERE uid=?", (uid,)).fetchone()
            return row is not None

    def mark_media_seen(self, uid: str, chat_id: str = ""):
        if not uid:
            return
        with self.lock:
            self.conn.execute(
                "INSERT OR IGNORE INTO seen_media(uid, chat_id, added_at) VALUES(?,?,?)",
                (uid, str(chat_id or ""), int(time.time())),
            )
            self.conn.commit()

    def count_seen_media(self, chat_id: str = "") -> int:
        with self.lock:
            if chat_id:
                row = self.conn.execute("SELECT COUNT(*) AS c FROM seen_media WHERE chat_id=?", (str(chat_id),)).fetchone()
            else:
                row = self.conn.execute("SELECT COUNT(*) AS c FROM seen_media").fetchone()
            return int(row["c"]) if row else 0

    def clear_seen_media(self, chat_id: str = "") -> int:
        with self.lock:
            cnt = self.count_seen_media(chat_id)
            if chat_id:
                self.conn.execute("DELETE FROM seen_media WHERE chat_id=?", (str(chat_id),))
            else:
                self.conn.execute("DELETE FROM seen_media")
            self.conn.commit()
            return cnt

    # ---- Monitors ----
    def list_monitors(self):
        with self.lock:
            rows = self.conn.execute("SELECT * FROM monitors").fetchall()
            res = []
            for r in rows:
                d = dict(r)
                d["topic_map"] = json.loads(d.get("topic_map") or "{}")
                d["paused"] = bool(d.get("paused"))
                d["backfill_done"] = bool(d.get("backfill_done"))
                d["dest_is_forum"] = bool(d.get("dest_is_forum"))
                d["use_bot"] = bool(d.get("use_bot"))
                res.append(d)
            return res

    def get_monitor(self, mkey: str):
        with self.lock:
            r = self.conn.execute("SELECT * FROM monitors WHERE mkey=?", (mkey,)).fetchone()
            if not r:
                return None
            d = dict(r)
            d["topic_map"] = json.loads(d.get("topic_map") or "{}")
            d["paused"] = bool(d.get("paused"))
            d["backfill_done"] = bool(d.get("backfill_done"))
            d["dest_is_forum"] = bool(d.get("dest_is_forum"))
            d["use_bot"] = bool(d.get("use_bot"))
            return d

    def upsert_monitor(self, mon: dict):
        with self.lock:
            self.conn.execute(
                """
                INSERT OR REPLACE INTO monitors(
                    mkey, source_id, source_title, dest_id, dest_title,
                    dest_topic_id, dest_is_forum, use_bot, mode, topic_id,
                    topic_map, paused, backfill_done, last_msg_id, anchor_id, range_mode
                ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                (
                    mon["mkey"],
                    int(mon["source_id"]),
                    mon.get("source_title", ""),
                    int(mon["dest_id"]),
                    mon.get("dest_title", ""),
                    mon.get("dest_topic_id"),
                    1 if mon.get("dest_is_forum") else 0,
                    1 if mon.get("use_bot") else 0,
                    mon.get("mode", "no_topics"),
                    mon.get("topic_id"),
                    json.dumps(mon.get("topic_map") or {}),
                    1 if mon.get("paused") else 0,
                    1 if mon.get("backfill_done") else 0,
                    int(mon.get("last_msg_id", 0)),
                    int(mon.get("anchor_id", 0)),
                    mon.get("range_mode", "all"),
                ),
            )
            self.conn.commit()

    def delete_monitor(self, mkey: str):
        with self.lock:
            self.conn.execute("DELETE FROM monitors WHERE mkey=?", (mkey,))
            self.conn.commit()

    # ---- Tasks Queue & History ----
    def upsert_task(self, task: dict):
        with self.lock:
            self.conn.execute(
                """
                INSERT OR REPLACE INTO tasks(
                    id, title, source_id, dest_id, dest_title, status,
                    total_count, copied_count, failed_ids, last_msg_id, payload_json, updated_at
                ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                """,
                (
                    task["id"],
                    task.get("title", ""),
                    int(task.get("source_id", 0)),
                    int(task.get("dest_id", 0)),
                    task.get("dest_title", ""),
                    task.get("status", "queued"),
                    int(task.get("total_count", 0)),
                    int(task.get("copied_count", 0)),
                    json.dumps(task.get("failed_ids") or []),
                    int(task.get("last_msg_id", 0)),
                    json.dumps(task.get("payload") or {}),
                    int(time.time()),
                ),
            )
            self.conn.commit()

    def list_tasks(self, limit: int = 25):
        with self.lock:
            rows = self.conn.execute(
                "SELECT * FROM tasks ORDER BY updated_at DESC LIMIT ?", (int(limit),)
            ).fetchall()
            out = []
            for r in rows:
                d = dict(r)
                d["failed_ids"] = json.loads(d.get("failed_ids") or "[]")
                d["payload"] = json.loads(d.get("payload_json") or "{}")
                out.append(d)
            return out

    def get_task(self, task_id: str):
        with self.lock:
            r = self.conn.execute("SELECT * FROM tasks WHERE id=?", (task_id,)).fetchone()
            if not r:
                return None
            d = dict(r)
            d["failed_ids"] = json.loads(d.get("failed_ids") or "[]")
            d["payload"] = json.loads(d.get("payload_json") or "{}")
            return d

    # ---- Cached Dialogs ----
    def save_cached_dialogs(self, acc_id: str, dialogs: list):
        with self.lock:
            self.conn.execute(
                "INSERT OR REPLACE INTO cached_dialogs(acc_id, dialogs_json, updated_at) VALUES(?,?,?)",
                (str(acc_id), json.dumps(dialogs, ensure_ascii=False), int(time.time())),
            )
            self.conn.commit()

    def get_cached_dialogs(self, acc_id: str) -> list:
        with self.lock:
            r = self.conn.execute("SELECT dialogs_json FROM cached_dialogs WHERE acc_id=?", (str(acc_id),)).fetchone()
            if not r:
                return []
            try:
                return json.loads(r["dialogs_json"])
            except Exception:
                return []

    # ---- Playback Positions ----
    def save_playback_pos(self, media_key: str, pos_ms: int, dur_ms: int):
        with self.lock:
            self.conn.execute(
                "INSERT OR REPLACE INTO playback_positions(media_key, position_ms, duration_ms, updated_at) VALUES(?,?,?,?)",
                (media_key, int(pos_ms), int(dur_ms), int(time.time())),
            )
            self.conn.commit()

    def get_playback_pos(self, media_key: str):
        with self.lock:
            r = self.conn.execute("SELECT * FROM playback_positions WHERE media_key=?", (media_key,)).fetchone()
            return dict(r) if r else {"position_ms": 0, "duration_ms": 0}

    # ---- Daily Dashboard Stats ----
    def record_transfer_stat(self, bytes_count: int):
        day_k = datetime.now(timezone.utc).strftime("%Y-%m-%d")
        with self.lock:
            self.conn.execute(
                """
                INSERT INTO daily_stats(day_key, files_count, bytes_total)
                VALUES(?, 1, ?)
                ON CONFLICT(day_key) DO UPDATE SET
                    files_count = files_count + 1,
                    bytes_total = bytes_total + excluded.bytes_total
                """,
                (day_k, max(0, int(bytes_count))),
            )
            self.conn.commit()

    def get_today_stats(self):
        day_k = datetime.now(timezone.utc).strftime("%Y-%m-%d")
        with self.lock:
            r = self.conn.execute("SELECT * FROM daily_stats WHERE day_key=?", (day_k,)).fetchone()
            if not r:
                return {"files_count": 0, "bytes_total": 0}
            return {"files_count": int(r["files_count"]), "bytes_total": int(r["bytes_total"])}

    # ---- Persistent Masked Logs ----
    def add_log(self, message: str, level: str = "INFO"):
        safe_msg = mask_sensitive(message)
        ts = time.strftime("%H:%M:%S")
        with self.lock:
            self.conn.execute(
                "INSERT INTO logs(ts, level, message) VALUES(?,?,?)",
                (ts, level.upper(), safe_msg),
            )
            self.conn.execute(
                "DELETE FROM logs WHERE id NOT IN (SELECT id FROM logs ORDER BY id DESC LIMIT 300)"
            )
            self.conn.commit()
        return f"[{ts}] {safe_msg}"

    def get_logs(self, limit: int = 40, level_filter: str = "ALL"):
        with self.lock:
            if level_filter and level_filter.upper() != "ALL":
                rows = self.conn.execute(
                    "SELECT ts, level, message FROM logs WHERE level=? ORDER BY id DESC LIMIT ?",
                    (level_filter.upper(), int(limit)),
                ).fetchall()
            else:
                rows = self.conn.execute(
                    "SELECT ts, level, message FROM logs ORDER BY id DESC LIMIT ?",
                    (int(limit),),
                ).fetchall()
            items = [f"[{r['ts']}] [{r['level']}] {r['message']}" for r in reversed(rows)]
            return items
