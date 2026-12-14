"""Account-scoped Telegram send pacing and FloodWait handling.

This is a conservative client-side guard, not a promise of ban prevention.
It never attempts to bypass Telegram limits; it waits for server-directed
FloodWait durations before retrying a rejected send.
"""
import asyncio
from telethon.errors import FloodWaitError

_locks = {}
_cooldowns = {}


def _key(client):
    # Each Telethon client represents one Telegram account/session.
    return id(client)


async def safe_send(client, method_name, *args, max_flood_retries=2, **kwargs):
    """Serialize sends per client and honor FloodWait before bounded retry."""
    key = _key(client)
    lock = _locks.setdefault(key, asyncio.Lock())
    async with lock:
        for attempt in range(max_flood_retries + 1):
            wait_until = _cooldowns.get(key, 0.0)
            delay = wait_until - asyncio.get_running_loop().time()
            if delay > 0:
                await asyncio.sleep(delay)
            try:
                method = getattr(client, method_name)
                return await method(*args, **kwargs)
            except FloodWaitError as exc:
                seconds = max(1, int(getattr(exc, "seconds", 1)))
                until = asyncio.get_running_loop().time() + seconds + 1
                _cooldowns[key] = max(_cooldowns.get(key, 0.0), until)
                if attempt >= max_flood_retries:
                    raise
                await asyncio.sleep(seconds + 1)
        raise RuntimeError("Telegram send retry limit reached")
