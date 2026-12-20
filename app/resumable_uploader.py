import os
import time
import hashlib
import asyncio
import logging
from typing import Optional, Callable, Dict, Any, List

from telethon import TelegramClient, functions, types, errors, helpers, utils
from telethon.network import MTProtoSender
from telethon.tl.alltlobjects import LAYER
from . import db
from .rate_limiter import rate_limiter

logger = logging.getLogger("resumable_uploader")
logger.setLevel(logging.INFO)

class FloodWaitException(Exception):
    def __init__(self, seconds: int):
        self.seconds = seconds
        super().__init__(f"Telegram FloodWait: must wait {seconds} seconds")

class PartsExpiredException(Exception):
    """Raised when Telegram reports file parts are invalid or expired."""
    pass

class UploadCancelledException(Exception):
    pass

class UploadPausedException(Exception):
    pass

class ResumableUploader:
    PART_UPLOAD_TIMEOUT = 90.0
    ENTITY_RESOLVE_TIMEOUT = 30.0
    SEND_FILE_TIMEOUT = 180.0

    def __init__(
        self,
        client: TelegramClient,
        task_id: int,
        progress_callback: Optional[Callable[[Dict[str, Any]], Any]] = None,
        cancel_event: Optional[asyncio.Event] = None,
        pause_event: Optional[asyncio.Event] = None,
        shutdown_event: Optional[asyncio.Event] = None,
        max_concurrent: int = 4,
        parallel_sockets: int = 3,
        include_filename_in_caption: bool = True,
        before_send_gate: Optional[Callable[[], Any]] = None,
    ):
        self.client = client
        self.task_id = task_id
        self.progress_callback = progress_callback
        self.cancel_event = cancel_event or asyncio.Event()
        self.pause_event = pause_event
        self.shutdown_event = shutdown_event
        self.max_concurrent = max(1, int(max_concurrent))
        self.parallel_sockets = max(1, min(4, int(parallel_sockets)))
        self.include_filename_in_caption = bool(include_filename_in_caption)
        self.before_send_gate = before_send_gate
        self.active_socket_count = 1

        # Speed calculation variables
        self._start_time = time.time()
        self._last_time = time.time()
        self._last_bytes = 0
        self._current_speed = 0.0  # bytes/sec

    def _raise_for_control_state(self, context: str):
        """Maps cancellation/control flags cleanly without letting Telethon disconnects abort the worker."""
        if self.shutdown_event and self.shutdown_event.is_set():
            raise asyncio.CancelledError()
        if self.cancel_event.is_set():
            raise UploadCancelledException("Upload cancelled by user.")
        if self.pause_event and self.pause_event.is_set():
            raise UploadPausedException("Upload paused by user.")
        raise ConnectionError(f"Telegram connection interrupted during {context}")

    async def _await_network(self, coro, timeout: float, context: str):
        """Awaits a Telethon network operation with a bounded timeout and disconnect guard."""
        try:
            return await asyncio.wait_for(coro, timeout=timeout)
        except asyncio.TimeoutError:
            raise ConnectionError(f"Timed out during {context} after {int(timeout)}s")
        except asyncio.CancelledError:
            self._raise_for_control_state(context)

    async def upload(self) -> int:
        """
        Executes or resumes chunked upload for the given task.
        Returns the Telegram message ID upon completion.
        """
        task = await db.get_task(self.task_id)
        if not task:
            raise ValueError(f"Task {self.task_id} not found in database.")

        from .config import resolve_uploads_path
        file_path = resolve_uploads_path(task["file_path"])
        if not os.path.exists(file_path):
            raise FileNotFoundError(f"File {file_path} does not exist on disk.")

        # Ensure MP4 faststart for instant streaming if needed
        force_document = bool(task["force_document"])
        media_type = task["media_type"]
        if not force_document and media_type in ("auto", "video"):
            from . import media_utils
            file_path = media_utils.ensure_mp4_faststart(file_path)

        file_size = os.path.getsize(file_path)
        if file_size != task["file_size"]:
            logger.warning(
                f"File size on disk ({file_size}) differs from task ({task['file_size']})."
            )

        chunk_size = task["chunk_size"]
        total_parts = task["total_parts"]
        file_id = task["file_id"]
        file_name = task["file_name"]
        is_big = file_size > 10 * 1024 * 1024  # > 10 MB

        # If not big, calculate MD5 of the whole file
        md5_checksum = ""
        if not is_big:
            hasher = hashlib.md5()
            with open(file_path, "rb") as f:
                while chunk := f.read(1024 * 1024):
                    hasher.update(chunk)
            md5_checksum = hasher.hexdigest()

        # Check which parts have already been uploaded
        completed_parts = await db.get_completed_parts(self.task_id)
        logger.info(
            f"Task {self.task_id}: {len(completed_parts)}/{total_parts} parts already uploaded."
        )

        remaining_parts = [p for p in range(total_parts) if p not in completed_parts]

        # Calculate initial bytes uploaded
        uploaded_bytes = len(completed_parts) * chunk_size
        if (total_parts - 1) in completed_parts:
            # Last part might be smaller than chunk_size
            last_part_size = file_size - ((total_parts - 1) * chunk_size)
            uploaded_bytes = (len(completed_parts) - 1) * chunk_size + last_part_size
        self._last_bytes = uploaded_bytes

        # If there are chunks remaining to upload
        if remaining_parts:
            await self._upload_parts(
                part_indices=remaining_parts,
                file_path=file_path,
                file_size=file_size,
                chunk_size=chunk_size,
                total_parts=total_parts,
                file_id=file_id,
                is_big=is_big,
                completed_count=len(completed_parts),
                uploaded_bytes=uploaded_bytes,
            )

        # All parts are uploaded! Construct InputFile handle
        if is_big:
            input_file = types.InputFileBig(
                id=file_id,
                parts=total_parts,
                name=file_name
            )
        else:
            input_file = types.InputFile(
                id=file_id,
                parts=total_parts,
                name=file_name,
                md5_checksum=md5_checksum
            )

        # Resolve recipient entity
        target_chat = task["target_chat"]
        target_entity = await self._await_network(
            self.resolve_entity(target_chat),
            timeout=self.ENTITY_RESOLVE_TIMEOUT,
            context=f"resolving target '{target_chat}'"
        )

        # Prepare send_file options
        force_document = bool(task["force_document"])
        raw_caption = (task["caption"] or "").strip()
        if self.include_filename_in_caption and file_name:
            if not raw_caption:
                caption = file_name
            elif file_name not in raw_caption:
                caption = f"{raw_caption}\n📎 {file_name}"
            else:
                caption = raw_caption
        else:
            caption = raw_caption
        media_type = task["media_type"]

        # Optional strict-order delivery gate (parallel chunks finish early, send_file preserves exact order)
        if self.before_send_gate is not None:
            gate_res = self.before_send_gate()
            if asyncio.iscoroutine(gate_res):
                await gate_res

        if media_type == "document":
            force_document = True

        from . import media_utils
        attributes, thumb_path, supports_streaming, mime_type = (
            media_utils.prepare_telegram_media_attributes(
                file_path=file_path,
                file_name=file_name,
                media_type=media_type,
                force_document=force_document
            )
        )
        self.last_thumb_path = thumb_path

        # If sending an image in exact file size mode, send as document with DocumentAttributeImageSize
        # so Telegram servers never compress or re-encode the original image bytes!
        if any(isinstance(a, types.DocumentAttributeImageSize) for a in attributes):
            force_document = True

        logger.info(
            f"Sending file to target: {target_chat} | streaming={supports_streaming} "
            f"| force_document={force_document} | mime={mime_type} | thumb={bool(thumb_path)}"
        )

        send_kwargs = {
            "entity": target_entity,
            "file": input_file,
            "caption": caption,
            "force_document": force_document,
            "attributes": attributes,
            "supports_streaming": supports_streaming,
            "mime_type": mime_type
        }
        if thumb_path and os.path.exists(thumb_path):
            send_kwargs["thumb"] = thumb_path

        # Deliver message; repair single missing DC parts inline, follow migrated peers, or reset file_id if expired
        def _should_abort_send() -> bool:
            return (
                bool(self.shutdown_event and self.shutdown_event.is_set())
                or self.cancel_event.is_set()
                or bool(self.pause_event and self.pause_event.is_set())
            )

        repaired_parts = set()
        retried_migration = False
        send_flood_attempts = 0
        while True:
            try:
                try:
                    await rate_limiter.wait_for_flood_wait(should_abort=_should_abort_send)
                except asyncio.CancelledError:
                    self._raise_for_control_state(f"finalizing message delivery for {file_name}")
                sent_message = await self._await_network(
                    self.client.send_file(**send_kwargs),
                    timeout=self.SEND_FILE_TIMEOUT,
                    context=f"finalizing message delivery for {file_name}"
                )
                break
            except errors.FloodWaitError as e:
                if e.seconds <= 60 and send_flood_attempts < 4:
                    send_flood_attempts += 1
                    wait_s = max(1.0, float(e.seconds) + 1.0)
                    rate_limiter.trigger_flood_wait(wait_s)
                    logger.info(
                        f"Task {self.task_id}: Pacing {wait_s:.0f}s for Telegram FloodWait during final send "
                        f"(attempt {send_flood_attempts}/4)."
                    )
                    try:
                        await rate_limiter.wait_for_flood_wait(should_abort=_should_abort_send)
                    except asyncio.CancelledError:
                        self._raise_for_control_state(f"finalizing message delivery for {file_name}")
                    continue
                raise FloodWaitException(e.seconds) from e
            except errors.PeerIdInvalidError as e:
                if not retried_migration:
                    retried_migration = True
                    from .telegram_client import telegram_manager
                    migrated = await telegram_manager.resolve_migrated_peer(
                        self.client,
                        send_kwargs["entity"],
                        raw_target=target_chat,
                    )
                    if migrated != send_kwargs["entity"]:
                        logger.info(f"Task {self.task_id}: Retrying SendMediaRequest on migrated supergroup peer.")
                        send_kwargs["entity"] = migrated
                        continue
                raise ValueError(
                    f"Telegram rejected destination '{target_chat}' (PeerIdInvalidError). "
                    "If this group was upgraded to a supergroup, select its -100... supergroup ID or send /start in the group."
                ) from e
            except errors.FilePartMissingError as e:
                missing_idx = getattr(e, "which", None)
                if (
                    isinstance(missing_idx, int)
                    and 0 <= missing_idx < total_parts
                    and missing_idx not in repaired_parts
                    and len(repaired_parts) < 3
                ):
                    repaired_parts.add(missing_idx)
                    logger.warning(
                        f"Task {self.task_id}: Part {missing_idx} missing from Telegram storage "
                        f"during SendMediaRequest. Re-uploading part {missing_idx} ({len(repaired_parts)}/3)..."
                    )
                    await db.delete_task_part(self.task_id, missing_idx)
                    cur_completed = await db.get_completed_parts(self.task_id)
                    part_len = min(chunk_size, file_size - (missing_idx * chunk_size))
                    await self._upload_parts(
                        part_indices=[missing_idx],
                        file_path=file_path,
                        file_size=file_size,
                        chunk_size=chunk_size,
                        total_parts=total_parts,
                        file_id=file_id,
                        is_big=is_big,
                        completed_count=len(cur_completed),
                        uploaded_bytes=max(0, file_size - part_len),
                    )
                    continue

                logger.error(
                    f"Task {self.task_id}: Multiple/expired parts missing on Telegram DC ({e}). "
                    "Resetting upload with a fresh file ID..."
                )
                raise PartsExpiredException(
                    f"Part {missing_idx} missing on Telegram storage; restarting upload."
                ) from e
            except errors.FilePartsInvalidError as e:
                logger.error(f"Task {self.task_id}: Uploaded parts rejected by Telegram DC ({e}).")
                raise PartsExpiredException("Uploaded parts invalid on Telegram DC.") from e

        message_id = sent_message.id if hasattr(sent_message, "id") else None
        logger.info(f"Task {self.task_id} successfully sent! Telegram message ID: {message_id}")

        await db.update_task_status(
            self.task_id,
            status="completed",
            message_id=message_id,
            clear_error=True
        )

        return message_id

    async def _open_extra_senders(self, needed_count: int) -> List[Any]:
        """
        Opens up to (parallel_sockets - 1) additional MTProto TCP connections to the
        home DC sharing the authorized auth_key (each with a unique random session_id).
        Returns only successfully connected senders; failures fall back to primary client.
        """
        extra_target = min(max(0, self.parallel_sockets - 1), max(0, needed_count - 1))
        if extra_target <= 0:
            return []

        session = getattr(self.client, "session", None)
        auth_key = getattr(session, "auth_key", None)
        dc_id = getattr(session, "dc_id", None)
        conn_cls = getattr(self.client, "_connection", None)
        get_dc = getattr(self.client, "_get_dc", None)
        loggers = getattr(self.client, "_log", None)
        if (
            not auth_key
            or not getattr(auth_key, "key", None)
            or not dc_id
            or not callable(conn_cls)
            or not callable(get_dc)
            or not isinstance(loggers, dict)
        ):
            return []

        try:
            dc = await asyncio.wait_for(get_dc(dc_id), timeout=15.0)
        except Exception as e:
            logger.warning(f"Task {self.task_id}: Could not resolve DC {dc_id} for parallel sockets: {e}")
            return []

        base_init = getattr(self.client, "_init_request", None)
        proxy = getattr(self.client, "_proxy", None)
        local_addr = getattr(self.client, "_local_addr", None)

        async def _connect_one(idx: int):
            sender = MTProtoSender(
                auth_key,
                loggers=loggers,
                retries=2,
                delay=1,
                auto_reconnect=False,
                connect_timeout=15,
            )
            try:
                await asyncio.wait_for(
                    sender.connect(
                        conn_cls(
                            dc.ip_address,
                            dc.port,
                            dc.id,
                            loggers=loggers,
                            proxy=proxy,
                            local_addr=local_addr,
                        )
                    ),
                    timeout=20.0,
                )
                if base_init is not None:
                    init_copy = functions.InitConnectionRequest(
                        api_id=base_init.api_id,
                        device_model=base_init.device_model,
                        system_version=base_init.system_version,
                        app_version=base_init.app_version,
                        system_lang_code=base_init.system_lang_code,
                        lang_pack=base_init.lang_pack,
                        lang_code=base_init.lang_code,
                        query=functions.help.GetConfigRequest(),
                        proxy=getattr(base_init, "proxy", None),
                        params=getattr(base_init, "params", None),
                    )
                    init_req = functions.InvokeWithLayerRequest(LAYER, init_copy)
                    await asyncio.wait_for(sender.send(init_req), timeout=20.0)
                return sender
            except Exception as e:
                logger.warning(
                    f"Task {self.task_id}: Parallel MTProto socket #{idx + 1} failed ({e}); using fewer sockets."
                )
                try:
                    await asyncio.wait_for(sender.disconnect(), timeout=4.0)
                except Exception:
                    pass
                return None

        results = await asyncio.gather(*[_connect_one(i) for i in range(extra_target)], return_exceptions=True)
        return [r for r in results if r is not None and not isinstance(r, BaseException)]

    async def _close_extra_senders(self, extra_senders: List[Any]):
        """Safely disconnects any extra MTProto senders opened for this upload."""
        if not extra_senders:
            return
        async def _close_one(s):
            try:
                await asyncio.wait_for(s.disconnect(), timeout=4.0)
            except Exception:
                pass
        await asyncio.gather(*[_close_one(s) for s in extra_senders], return_exceptions=True)

    async def _upload_parts(
        self,
        part_indices: list,
        file_path: str,
        file_size: int,
        chunk_size: int,
        total_parts: int,
        file_id: int,
        is_big: bool,
        completed_count: int,
        uploaded_bytes: int,
    ):
        """Concurrently uploads chunks using 1-4 parallel MTProto sockets, single FD, and batched DB checkpoints."""
        if not part_indices:
            return

        extra_senders = await self._open_extra_senders(len(part_indices))
        senders: List[Any] = [None] + extra_senders  # None = primary self.client
        dead_senders = set()
        self.active_socket_count = len(senders)

        # Keep every open parallel socket busy even if max_concurrent_chunks < active_socket_count
        worker_count = max(1, min(max(self.max_concurrent, len(senders)), len(part_indices), 12))
        logger.info(
            f"Task {self.task_id}: Uploading {len(part_indices)} part(s) across "
            f"{len(senders)} MTProto socket(s) ({worker_count} worker(s))."
        )
        part_iter = iter(part_indices)
        lock = asyncio.Lock()
        db_lock = asyncio.Lock()
        failed_event = asyncio.Event()
        completed_parts_count = completed_count
        current_bytes = uploaded_bytes
        pending_db_parts = []
        last_db_flush = time.time()

        # Open source file once cleanly instead of 3,700+ open/close syscalls & 1.8GB coroutine buffering
        use_pread = hasattr(os, "pread")
        fd = os.open(file_path, os.O_RDONLY) if use_pread else None
        fallback_file = None if use_pread else open(file_path, "rb")
        read_lock = None if use_pread else asyncio.Lock()

        def _read_chunk(offset: int, length: int) -> bytes:
            if fd is not None:
                chunks = []
                remaining = length
                cur_off = offset
                while remaining > 0:
                    block = os.pread(fd, remaining, cur_off)
                    if not block:
                        break
                    chunks.append(block)
                    cur_off += len(block)
                    remaining -= len(block)
                return b"".join(chunks) if len(chunks) > 1 else (chunks[0] if chunks else b"")
            assert fallback_file is not None
            fallback_file.seek(offset)
            return fallback_file.read(length)

        async def _flush_db_parts(force: bool = False):
            nonlocal last_db_flush
            async with db_lock:
                async with lock:
                    if not pending_db_parts:
                        return
                    now = time.time()
                    if not force and len(pending_db_parts) < 8 and (now - last_db_flush) < 2.0:
                        return
                    batch = list(pending_db_parts)
                    pending_db_parts.clear()
                    snap_parts = completed_parts_count
                    snap_bytes = current_bytes
                    last_db_flush = now
                await db.record_parts_batch(self.task_id, batch, snap_parts, snap_bytes)

        async def _send_part_req(req, assigned_slot: int):
            if failed_event.is_set():
                raise asyncio.CancelledError()
            sender = senders[assigned_slot] if assigned_slot not in dead_senders else None
            if sender is None:
                return await self._await_network(
                    self.client(req),
                    timeout=self.PART_UPLOAD_TIMEOUT,
                    context=f"uploading part {req.file_part}"
                )
            try:
                return await self._await_network(
                    sender.send(req),
                    timeout=self.PART_UPLOAD_TIMEOUT,
                    context=f"uploading part {req.file_part} (socket #{assigned_slot + 1})"
                )
            except (ConnectionError, OSError, asyncio.TimeoutError, TimeoutError, errors.AuthKeyError) as sock_err:
                # Never treat sibling-worker cancellation (FloodWait / pause / cancel) as a dropped socket!
                if failed_event.is_set() or (self.shutdown_event and self.shutdown_event.is_set()):
                    raise asyncio.CancelledError()
                if self.cancel_event.is_set():
                    raise UploadCancelledException("Upload cancelled by user.")
                if self.pause_event and self.pause_event.is_set():
                    raise UploadPausedException("Upload paused by user.")
                dead_senders.add(assigned_slot)
                logger.warning(
                    f"Task {self.task_id}: Parallel socket #{assigned_slot + 1} dropped on part "
                    f"{req.file_part} ({sock_err}); falling back to primary MTProto socket."
                )
                try:
                    await asyncio.wait_for(sender.disconnect(), timeout=2.0)
                except Exception:
                    pass
                return await self._await_network(
                    self.client(req),
                    timeout=self.PART_UPLOAD_TIMEOUT,
                    context=f"uploading part {req.file_part} (primary fallback)"
                )

        def _should_abort_wait() -> bool:
            return (
                failed_event.is_set()
                or bool(self.shutdown_event and self.shutdown_event.is_set())
                or self.cancel_event.is_set()
                or bool(self.pause_event and self.pause_event.is_set())
            )

        async def upload_one(part_index: int, assigned_slot: int):
            if failed_event.is_set():
                return
            if self.shutdown_event and self.shutdown_event.is_set():
                raise asyncio.CancelledError()
            if self.cancel_event.is_set():
                raise UploadCancelledException("Upload cancelled by user.")
            if self.pause_event and self.pause_event.is_set():
                raise UploadPausedException("Upload paused by user.")

            part_offset = part_index * chunk_size
            part_len = min(chunk_size, file_size - part_offset)

            if read_lock is not None:
                async with read_lock:
                    part_bytes = _read_chunk(part_offset, part_len)
            else:
                part_bytes = _read_chunk(part_offset, part_len)

            if len(part_bytes) != part_len:
                failed_event.set()
                raise IOError(
                    f"Expected {part_len} bytes for part {part_index}, read {len(part_bytes)}"
                )

            if is_big:
                req = functions.upload.SaveBigFilePartRequest(
                    file_id=file_id,
                    file_part=part_index,
                    file_total_parts=total_parts,
                    bytes=part_bytes
                )
            else:
                req = functions.upload.SaveFilePartRequest(
                    file_id=file_id,
                    file_part=part_index,
                    bytes=part_bytes
                )

            inline_flood_attempts = 0
            while True:
                if failed_event.is_set():
                    return
                if self.shutdown_event and self.shutdown_event.is_set():
                    raise asyncio.CancelledError()
                if self.cancel_event.is_set():
                    raise UploadCancelledException("Upload cancelled by user.")
                if self.pause_event and self.pause_event.is_set():
                    raise UploadPausedException("Upload paused by user.")

                slot_held = False
                try:
                    await rate_limiter.wait_for_flood_wait(should_abort=_should_abort_wait)
                    await rate_limiter.acquire(part_len)
                    await rate_limiter.acquire_rpc_slot(should_abort=_should_abort_wait)
                    slot_held = True
                    res = await _send_part_req(req, assigned_slot)
                    if not res:
                        raise RuntimeError(f"SavePartRequest returned False for part {part_index}")
                    rate_limiter.record_chunk_success()
                    break

                except errors.FloodWaitError as e:
                    # Short FloodWaits (<=60s): pause all workers globally & retry part inline
                    # without tearing down sockets, burning retry_count, or flashing "Upload interrupted"!
                    if e.seconds <= 60 and inline_flood_attempts < 8:
                        inline_flood_attempts += 1
                        wait_s = max(1.0, float(e.seconds) + 1.0)
                        rate_limiter.trigger_flood_wait(wait_s)
                        logger.info(
                            f"Task {self.task_id}: Pacing {wait_s:.0f}s for Telegram FloodWait "
                            f"(target RPCs now {rate_limiter.get_target_rpcs()}, inline retry {inline_flood_attempts}/8)."
                        )
                        if slot_held:
                            await rate_limiter.release_rpc_slot()
                            slot_held = False
                        await rate_limiter.wait_for_flood_wait(should_abort=_should_abort_wait)
                        continue
                    failed_event.set()
                    logger.warning(f"FloodWait encountered: {e.seconds}s on task {self.task_id}")
                    raise FloodWaitException(e.seconds)
                except (errors.FilePartMissingError, errors.FilePartsInvalidError) as e:
                    failed_event.set()
                    logger.error(f"Parts invalid on Telegram: {e}")
                    raise PartsExpiredException("Parts expired or invalid on Telegram DC.")
                except asyncio.CancelledError:
                    if failed_event.is_set():
                        return
                    self._raise_for_control_state(f"uploading part {part_index}")
                except Exception as e:
                    if failed_event.is_set():
                        return
                    failed_event.set()
                    raise e
                finally:
                    if slot_held:
                        await rate_limiter.release_rpc_slot()

            now = time.time()
            should_flush = False
            async with lock:
                nonlocal current_bytes, completed_parts_count
                pending_db_parts.append((part_index, part_len, now))
                current_bytes = min(file_size, current_bytes + part_len)
                completed_parts_count = min(total_parts, completed_parts_count + 1)
                if len(pending_db_parts) >= 8 or (now - last_db_flush) >= 2.0:
                    should_flush = True

                dt = now - self._last_time
                if dt >= 0.5:
                    db_bytes = current_bytes - self._last_bytes
                    self._current_speed = db_bytes / dt if dt > 0 else 0.0
                    self._last_time = now
                    self._last_bytes = current_bytes

                eta = 0.0
                if self._current_speed > 0:
                    eta = max(0.0, (file_size - current_bytes) / self._current_speed)

                if self.progress_callback:
                    try:
                        res = self.progress_callback({
                            "task_id": self.task_id,
                            "uploaded_bytes": current_bytes,
                            "total_bytes": file_size,
                            "completed_parts": completed_parts_count,
                            "total_parts": total_parts,
                            "speed": self._current_speed,
                            "eta": eta,
                            "percent": round((current_bytes / file_size) * 100, 2)
                        })
                        if asyncio.iscoroutine(res):
                            await res
                    except Exception as e:
                        logger.debug(f"Progress callback error: {e}")

            if should_flush:
                await _flush_db_parts(force=False)

        async def worker(worker_idx: int):
            assigned_slot = worker_idx % len(senders)
            while not failed_event.is_set():
                part_index = next(part_iter, None)
                if part_index is None:
                    break
                await upload_one(part_index, assigned_slot)

        workers = [asyncio.create_task(worker(i)) for i in range(worker_count)]
        try:
            await asyncio.gather(*workers)
        except BaseException as e:
            failed_event.set()
            for w in workers:
                if not w.done():
                    w.cancel()
            await asyncio.gather(*workers, return_exceptions=True)
            try:
                await asyncio.shield(_flush_db_parts(force=True))
            except Exception:
                pass
            if isinstance(e, asyncio.CancelledError):
                self._raise_for_control_state("chunked upload")
            raise
        else:
            try:
                await asyncio.shield(_flush_db_parts(force=True))
            except Exception:
                pass
        finally:
            try:
                await asyncio.shield(self._close_extra_senders(extra_senders))
            except Exception:
                pass
            if fd is not None:
                try:
                    os.close(fd)
                except OSError:
                    pass
            if fallback_file is not None:
                try:
                    fallback_file.close()
                except OSError:
                    pass

    async def resolve_entity(self, target: Any) -> Any:
        from .telegram_client import telegram_manager
        return await telegram_manager.resolve_entity_for_client(self.client, target)
