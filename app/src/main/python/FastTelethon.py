# TG Clone Pro - FastTelethon RAM Pipe v2
import asyncio
import hashlib
import inspect
import logging
import math
import os
import re
from collections import defaultdict
from typing import AsyncGenerator, Awaitable, BinaryIO, Callable, DefaultDict, List, Optional, Tuple, Union

from telethon import TelegramClient, helpers, utils
from telethon.crypto import AuthKey
from telethon.errors import FloodWaitError
from telethon.network import MTProtoSender
from telethon.tl.alltlobjects import LAYER
from telethon.tl.functions import InvokeWithLayerRequest
from telethon.tl.functions.auth import ExportAuthorizationRequest, ImportAuthorizationRequest
from telethon.tl.functions.upload import (
    GetFileRequest,
    SaveBigFilePartRequest,
    SaveFilePartRequest,
)
from telethon.tl.types import (
    Document,
    InputDocumentFileLocation,
    InputFile,
    InputFileBig,
    InputFileLocation,
    InputPeerPhotoFileLocation,
    InputPhotoFileLocation,
    TypeInputFile,
    TypeInputFileLocation,
)

log = logging.getLogger("FastTelethon")

TypeLocation = Union[
    Document,
    InputDocumentFileLocation,
    InputPeerPhotoFileLocation,
    InputFileLocation,
    InputPhotoFileLocation,
]


def get_flood_wait_seconds(err: Exception) -> Optional[int]:
    if isinstance(err, FloodWaitError):
        return int(getattr(err, "seconds", 5))
    msg = str(err or "")
    m = re.search(r"FLOOD_(?:PREMIUM_)?WAIT_(\d+)", msg)
    if m:
        return int(m.group(1))
    m2 = re.search(r"A wait of (\d+) seconds is required", msg)
    if m2:
        return int(m2.group(1))
    return None


class DownloadSender:
    client: TelegramClient
    sender: MTProtoSender
    request: GetFileRequest
    remaining: int
    stride: int
    loop: asyncio.AbstractEventLoop

    def __init__(
        self,
        client: TelegramClient,
        sender: MTProtoSender,
        file: TypeLocation,
        offset: int,
        limit: int,
        stride: int,
        count: int,
    ) -> None:
        self.sender = sender
        self.client = client
        self.request = GetFileRequest(file, offset=offset, limit=limit)
        self.stride = stride
        self.remaining = count

    async def next(self) -> Optional[bytes]:
        if not self.remaining:
            return None
        while True:
            try:
                result = await self.client._call(self.sender, self.request)
                self.remaining -= 1
                self.request.offset += self.stride
                return result.bytes
            except Exception as e:
                wait_s = get_flood_wait_seconds(e)
                if wait_s is not None:
                    await asyncio.sleep(wait_s + 2)
                    continue
                raise

    def disconnect(self) -> Awaitable[None]:
        return self.sender.disconnect()


class UploadSender:
    client: TelegramClient
    sender: MTProtoSender
    request: Union[SaveFilePartRequest, SaveBigFilePartRequest]
    part_count: int
    stride: int
    previous: Optional[asyncio.Task]
    loop: asyncio.AbstractEventLoop

    def __init__(
        self,
        client: TelegramClient,
        sender: MTProtoSender,
        file_id: int,
        part_count: int,
        big: bool,
        index: int,
        stride: int,
        loop: asyncio.AbstractEventLoop,
    ) -> None:
        self.client = client
        self.sender = sender
        self.part_count = part_count
        if big:
            self.request = SaveBigFilePartRequest(file_id, index, part_count, b"")
        else:
            self.request = SaveFilePartRequest(file_id, index, b"")
        self.stride = stride
        self.previous = None
        self.loop = loop

    async def next(self, data: bytes) -> None:
        if self.previous:
            await self.previous
        self.previous = self.loop.create_task(self._next(data))

    async def _next(self, data: bytes) -> None:
        self.request.bytes = data
        while True:
            try:
                await self.client._call(self.sender, self.request)
                break
            except Exception as e:
                wait_s = get_flood_wait_seconds(e)
                if wait_s is not None:
                    await asyncio.sleep(wait_s + 2)
                    continue
                raise
        self.request.file_part += self.stride

    async def disconnect(self) -> None:
        if self.previous:
            await self.previous
        return await self.sender.disconnect()


class ParallelTransferrer:
    client: TelegramClient
    loop: asyncio.AbstractEventLoop
    dc_id: int
    senders: Optional[List[Union[DownloadSender, UploadSender]]]
    auth_key: AuthKey
    upload_ticker: int

    def __init__(self, client: TelegramClient, dc_id: Optional[int] = None) -> None:
        self.client = client
        self.loop = self.client.loop
        self.dc_id = dc_id or self.client.session.dc_id
        self.auth_key = (
            None
            if dc_id and self.client.session.dc_id != dc_id
            else self.client.session.auth_key
        )
        self.senders = None
        self.upload_ticker = 0

    async def _cleanup(self) -> None:
        if self.senders:
            await asyncio.gather(*(sender.disconnect() for sender in self.senders), return_exceptions=True)
            self.senders = None

    @staticmethod
    def _get_connection_count(
        file_size: int, max_count: int = 8, full_size: int = 100 * 1024 * 1024
    ) -> int:
        if file_size > full_size:
            return max_count
        return max(1, math.ceil((file_size / full_size) * max_count))

    async def _init_download(
        self, connections: int, file: TypeLocation, part_count: int, part_size: int
    ) -> None:
        minimum, remainder = divmod(part_count, connections)

        def get_part_count() -> int:
            nonlocal remainder
            if remainder > 0:
                remainder -= 1
                return minimum + 1
            return minimum

        self.senders = [
            await self._create_download_sender(
                file, 0, part_size, connections * part_size, get_part_count()
            ),
            *await asyncio.gather(
                *(
                    self._create_download_sender(
                        file, i, part_size, connections * part_size, get_part_count()
                    )
                    for i in range(1, connections)
                )
            ),
        ]

    async def _create_download_sender(
        self,
        file: TypeLocation,
        index: int,
        part_size: int,
        stride: int,
        part_count: int,
    ) -> DownloadSender:
        return DownloadSender(
            self.client,
            await self._create_sender(),
            file,
            index * part_size,
            part_size,
            stride,
            part_count,
        )

    async def _init_upload(
        self, connections: int, file_id: int, part_count: int, big: bool
    ) -> None:
        self.senders = [
            await self._create_upload_sender(file_id, part_count, big, 0, connections),
            *await asyncio.gather(
                *(
                    self._create_upload_sender(file_id, part_count, big, i, connections)
                    for i in range(1, connections)
                )
            ),
        ]

    async def _create_upload_sender(
        self, file_id: int, part_count: int, big: bool, index: int, stride: int
    ) -> UploadSender:
        return UploadSender(
            self.client,
            await self._create_sender(),
            file_id,
            part_count,
            big,
            index,
            stride,
            loop=self.loop,
        )

    async def _create_sender(self) -> MTProtoSender:
        dc = await self.client._get_dc(self.dc_id)
        sender = MTProtoSender(self.auth_key, loggers=self.client._log)
        await sender.connect(
            self.client._connection(
                dc.ip_address,
                dc.port,
                dc.id,
                loggers=self.client._log,
                proxy=self.client._proxy,
            )
        )
        if not self.auth_key:
            auth = await self.client(ExportAuthorizationRequest(self.dc_id))
            self.client._init_request.query = ImportAuthorizationRequest(
                id=auth.id, bytes=auth.bytes
            )
            req = InvokeWithLayerRequest(LAYER, self.client._init_request)
            await sender.send(req)
            self.auth_key = sender.auth_key
        return sender

    async def init_upload(
        self,
        file_id: int,
        file_size: int,
        part_size_kb: Optional[float] = None,
        connection_count: Optional[int] = None,
    ) -> Tuple[int, int, bool]:
        connection_count = connection_count or self._get_connection_count(file_size)
        part_size = (part_size_kb or utils.get_appropriated_part_size(file_size)) * 1024
        part_count = (file_size + part_size - 1) // part_size
        is_big = file_size > 10 * 1024 * 1024
        await self._init_upload(connection_count, file_id, part_count, is_big)
        return part_size, part_count, is_big

    async def upload(self, part: bytes) -> None:
        await self.senders[self.upload_ticker].next(part)
        self.upload_ticker = (self.upload_ticker + 1) % len(self.senders)

    async def finish_upload(self) -> None:
        await self._cleanup()

    async def download(
        self,
        file: TypeLocation,
        file_size: int,
        part_size_kb: Optional[float] = None,
        connection_count: Optional[int] = None,
    ) -> AsyncGenerator[bytes, None]:
        connection_count = connection_count or self._get_connection_count(file_size)
        part_size = (part_size_kb or utils.get_appropriated_part_size(file_size)) * 1024
        part_count = math.ceil(file_size / part_size)
        await self._init_download(connection_count, file, part_count, part_size)

        part = 0
        while part < part_count:
            tasks = []
            for sender in self.senders:
                tasks.append(self.loop.create_task(sender.next()))
            for task in tasks:
                data = await task
                if not data:
                    break
                yield data
                part += 1
        await self._cleanup()


parallel_transfer_locks: DefaultDict[int, asyncio.Lock] = defaultdict(lambda: asyncio.Lock())


async def _internal_transfer_to_telegram(
    client: TelegramClient,
    response: BinaryIO,
    progress_callback: Callable,
    file_name: Optional[str] = None,
    safe_mode: bool = True,
) -> Tuple[TypeInputFile, int]:
    file_id = helpers.generate_random_long()
    file_size = os.path.getsize(response.name) if getattr(response, "name", None) and os.path.exists(response.name) else 0
    if not file_size:
        pos = response.tell()
        response.seek(0, os.SEEK_END)
        file_size = response.tell()
        response.seek(pos)

    hash_md5 = hashlib.md5()
    max_conn = 3 if safe_mode else 6
    uploader = ParallelTransferrer(client)
    part_size, part_count, is_big = await uploader.init_upload(
        file_id, file_size, connection_count=min(max_conn, ParallelTransferrer._get_connection_count(file_size, max_conn))
    )
    buffer = bytearray()
    uploaded = 0
    for data in iter(lambda: response.read(part_size), b""):
        if not is_big:
            hash_md5.update(data)
        if len(buffer) == 0 and len(data) == part_size:
            await uploader.upload(data)
            uploaded += len(data)
            if progress_callback:
                r = progress_callback(uploaded, file_size)
                if inspect.isawaitable(r):
                    await r
            continue
        new_len = len(buffer) + len(data)
        if new_len >= part_size:
            cutoff = part_size - len(buffer)
            buffer.extend(data[:cutoff])
            await uploader.upload(bytes(buffer))
            uploaded += len(buffer)
            if progress_callback:
                r = progress_callback(uploaded, file_size)
                if inspect.isawaitable(r):
                    await r
            buffer.clear()
            buffer.extend(data[cutoff:])
        else:
            buffer.extend(data)
    if len(buffer) > 0:
        await uploader.upload(bytes(buffer))
        uploaded += len(buffer)
        if progress_callback:
            r = progress_callback(uploaded, file_size)
            if inspect.isawaitable(r):
                await r
    await uploader.finish_upload()
    resolved_name = file_name or os.path.basename(getattr(response, "name", "video.mp4"))
    if is_big:
        return InputFileBig(file_id, part_count, resolved_name), file_size
    else:
        return InputFile(file_id, part_count, resolved_name, hash_md5.hexdigest()), file_size


async def download_file(
    client: TelegramClient,
    location: TypeLocation,
    out: BinaryIO,
    progress_callback: Callable = None,
    wait_callback: Callable = None,
    safe_mode: bool = True,
) -> BinaryIO:
    size = getattr(location, "size", 0)
    dc_id, location = utils.get_input_location(location)
    max_conn = 3 if safe_mode else 6
    conn = min(max_conn, ParallelTransferrer._get_connection_count(size, max_conn))
    downloader = ParallelTransferrer(client, dc_id)
    downloaded = downloader.download(location, size, connection_count=conn)
    async for x in downloaded:
        out.write(x)
        if progress_callback:
            r = progress_callback(out.tell(), size)
            if inspect.isawaitable(r):
                await r
    return out


async def upload_file(
    client: TelegramClient,
    file: BinaryIO,
    name: Optional[str] = None,
    progress_callback: Callable = None,
    wait_callback: Callable = None,
    safe_mode: bool = True,
) -> TypeInputFile:
    res = (
        await _internal_transfer_to_telegram(
            client, file, progress_callback, file_name=name, safe_mode=safe_mode
        )
    )[0]
    return res


async def stream_from_async_chunks(
    ul_client: TelegramClient,
    chunk_iter,
    file_size: int,
    file_name: str,
    progress_callback: Callable = None,
    safe_mode: bool = True,
) -> TypeInputFile:
    max_conn = 3 if safe_mode else 6
    conn = min(max_conn, ParallelTransferrer._get_connection_count(file_size, max_conn))
    part_size_kb = int(utils.get_appropriated_part_size(file_size))
    part_size = part_size_kb * 1024

    file_id = helpers.generate_random_long()
    uploader = ParallelTransferrer(ul_client)
    _, part_count, is_big = await uploader.init_upload(
        file_id, file_size, part_size_kb=part_size_kb, connection_count=conn
    )

    uploaded_bytes = 0
    buffer = bytearray()
    hash_md5 = hashlib.md5()

    try:
        async for chunk in chunk_iter:
            if not chunk:
                continue
            if not is_big:
                hash_md5.update(chunk)
            if len(buffer) == 0 and len(chunk) == part_size:
                await uploader.upload(chunk)
                uploaded_bytes += len(chunk)
                if progress_callback:
                    r = progress_callback(uploaded_bytes, file_size)
                    if inspect.isawaitable(r):
                        await r
            else:
                buffer.extend(chunk)
                while len(buffer) >= part_size:
                    piece = bytes(buffer[:part_size])
                    del buffer[:part_size]
                    await uploader.upload(piece)
                    uploaded_bytes += len(piece)
                    if progress_callback:
                        r = progress_callback(uploaded_bytes, file_size)
                        if inspect.isawaitable(r):
                            await r

        if len(buffer) > 0:
            rem = bytes(buffer)
            buffer.clear()
            await uploader.upload(rem)
            uploaded_bytes += len(rem)
            if progress_callback:
                r = progress_callback(uploaded_bytes, file_size)
                if inspect.isawaitable(r):
                    await r

        await uploader.finish_upload()
    except BaseException:
        try:
            await uploader._cleanup()
        except Exception:
            pass
        raise

    if is_big:
        return InputFileBig(file_id, part_count, file_name)
    return InputFile(file_id, part_count, file_name, hash_md5.hexdigest())


async def stream_transfer_file(
    dl_client: TelegramClient,
    ul_client: TelegramClient,
    document: Document,
    file_name: str,
    progress_callback: Callable = None,
    safe_mode: bool = True,
) -> TypeInputFile:
    file_size = int(getattr(document, "size", 0) or 0)
    if file_size <= 0:
        raise ValueError("Document has 0 bytes size")

    dc_id, location = utils.get_input_location(document)
    max_conn = 3 if safe_mode else 6
    conn = min(max_conn, ParallelTransferrer._get_connection_count(file_size, max_conn))
    part_size_kb = int(utils.get_appropriated_part_size(file_size))

    ram_queue: asyncio.Queue = asyncio.Queue(maxsize=12)
    dl_error: List[BaseException] = []

    async def _producer():
        downloader = ParallelTransferrer(dl_client, dc_id)
        try:
            async for chunk in downloader.download(
                location, file_size, part_size_kb=part_size_kb, connection_count=conn
            ):
                await ram_queue.put(chunk)
        except BaseException as exc:
            dl_error.append(exc)
        finally:
            try:
                await downloader._cleanup()
            except Exception:
                pass
            await ram_queue.put(None)

    prod_task = asyncio.create_task(_producer())

    async def _queue_iter():
        while True:
            item = await ram_queue.get()
            if item is None:
                break
            yield item
        if dl_error:
            raise dl_error[0]

    try:
        return await stream_from_async_chunks(
            ul_client,
            _queue_iter(),
            file_size,
            file_name,
            progress_callback=progress_callback,
            safe_mode=safe_mode,
        )
    finally:
        if not prod_task.done():
            prod_task.cancel()
            try:
                await prod_task
            except BaseException:
                pass
