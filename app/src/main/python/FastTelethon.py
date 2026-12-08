import os
import math
import asyncio
from telethon.tl.functions.upload import SaveFilePartRequest, SaveBigFilePartRequest
from telethon.tl.types import InputFile, InputFileBig


async def download_file(client, location, out, progress_callback=None):
    size = getattr(location, "size", 0) or 0
    downloaded = 0
    async for chunk in client.iter_download(location, request_size=512 * 1024):
        out.write(chunk)
        downloaded += len(chunk)
        if progress_callback:
            res = progress_callback(downloaded, size)
            if asyncio.iscoroutine(res):
                await res
    return out


async def upload_file(client, file, name=None, progress_callback=None):
    file.seek(0, os.SEEK_END)
    file_size = file.tell()
    file.seek(0)

    file_name = name or os.path.basename(getattr(file, "name", "file.mp4"))
    part_size = 512 * 1024
    part_count = max(1, math.ceil(file_size / part_size))
    is_big = file_size > 10 * 1024 * 1024
    file_id = int.from_bytes(os.urandom(8), "big", signed=True)

    uploaded = 0
    sem = asyncio.Semaphore(4)

    async def upload_part(part_idx, data):
        nonlocal uploaded
        async with sem:
            if is_big:
                await client(SaveBigFilePartRequest(file_id, part_idx, part_count, data))
            else:
                await client(SaveFilePartRequest(file_id, part_idx, data))
            uploaded += len(data)
            if progress_callback:
                res = progress_callback(min(uploaded, file_size), file_size)
                if asyncio.iscoroutine(res):
                    await res

    tasks = []
    for idx in range(part_count):
        chunk = file.read(part_size)
        if not chunk:
            break
        tasks.append(asyncio.create_task(upload_part(idx, chunk)))

    await asyncio.gather(*tasks)

    if is_big:
        return InputFileBig(file_id, part_count, file_name)
    return InputFile(file_id, part_count, file_name, "")
