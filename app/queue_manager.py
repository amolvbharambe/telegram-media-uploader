import os
import time
import random
import asyncio
import logging
from pathlib import Path
from typing import Dict, Any, Optional, Set, Callable

from telethon import helpers
from . import db, reports, notifications
from .config import load_config, save_config
from .rate_limiter import rate_limiter
from .telegram_client import telegram_manager
from .resumable_uploader import (
    ResumableUploader,
    FloodWaitException,
    PartsExpiredException,
    UploadCancelledException,
    UploadPausedException
)

logger = logging.getLogger("queue_manager")
logger.setLevel(logging.INFO)

def _is_network_error(exc: BaseException) -> bool:
    """Returns True if an exception represents a transient network/socket/connection failure."""
    if isinstance(exc, (ConnectionError, OSError, TimeoutError, asyncio.TimeoutError)):
        return True
    err_name = type(exc).__name__.lower()
    err_msg = str(exc).lower()
    return any(
        tok in err_name or tok in err_msg
        for tok in (
            "connection",
            "network",
            "timeout",
            "timedout",
            "timed out",
            "unreachable",
            "reset by peer",
            "broken pipe",
            "disconnected",
        )
    )

class QueueManager:
    def __init__(self):
        self._worker_task: Optional[asyncio.Task] = None
        self._stop_event = asyncio.Event()
        self._wakeup_event = asyncio.Event()
        self._subscribers: Set[asyncio.Queue] = set()

        # In-flight task control handles: task_id -> {cancel_event, pause_event, upload_task}
        self._active_tasks: Dict[int, Dict[str, Any]] = {}
        # Tasks that finished 100% chunk upload and are parked waiting on strict delivery order
        # (they use zero bandwidth/sockets, so they MUST NOT starve earlier retrying files!)
        self._waiting_on_gate: Set[int] = set()
        self._is_running = False
        self._queue_paused = bool(load_config().get("queue_paused", False))
        self._cloud_sync_task: Optional[asyncio.Task] = None
        self._cloud_sync_pending = False
        self._session_completed = 0
        self._session_failed = 0
        self._session_bytes = 0
        self._session_had_activity = False

    def _schedule_cloud_sync(self):
        cfg = load_config()
        if not (cfg.get("sync_channel_id") or "").strip() or not (cfg.get("bot_token") or "").strip():
            return
        self._cloud_sync_pending = True
        if self._cloud_sync_task and not self._cloud_sync_task.done():
            return

        async def _run():
            while self._cloud_sync_pending:
                self._cloud_sync_pending = False
                try:
                    await telegram_manager.sync_with_cloud()
                except Exception as e:
                    logger.debug(f"Background cloud sync skipped: {e}")

        self._cloud_sync_task = asyncio.create_task(_run())

    def get_held_task_ids(self) -> Set[int]:
        """Returns task IDs currently parked at the strict delivery order gate (100% uploaded)."""
        return set(self._waiting_on_gate)

    @property
    def is_queue_paused(self) -> bool:
        return self._queue_paused

    def ensure_worker_alive(self):
        """Restarts the background queue worker if it stopped unexpectedly while not shutting down."""
        if not self._is_running or self._stop_event.is_set():
            return
        if self._worker_task is None or self._worker_task.done():
            logger.warning("Background upload worker stopped unexpectedly; restarting automatically...")
            self._worker_task = asyncio.create_task(self._worker_loop())

    async def start(self):
        """Starts the background queue processor worker."""
        cfg = load_config()
        self._queue_paused = bool(cfg.get("queue_paused", False))
        rate_limiter.set_limit_mbps(float(cfg.get("speed_limit_mbps", 0.0)))
        rate_limiter.set_max_global_rpcs(int(cfg.get("max_global_rpcs", 12)))
        if self._is_running and self._worker_task and not self._worker_task.done():
            return
        self._is_running = True
        self._stop_event.clear()
        self._worker_task = asyncio.create_task(self._worker_loop())
        logger.info("Background upload queue manager started.")

    async def stop(self):
        """Stops the background worker gracefully without cancelling resumable user tasks."""
        self._is_running = False
        self._stop_event.set()
        self._wakeup_event.set()
        for q in list(self._subscribers):
            try:
                q.put_nowait(None)
            except Exception:
                pass
        # Cancel active upload coroutines cleanly (leave DB status as uploading/queued to auto-resume)
        for task_id, data in list(self._active_tasks.items()):
            upload_task = data.get("upload_task")
            if upload_task and not upload_task.done():
                upload_task.cancel()

        if self._worker_task:
            self._worker_task.cancel()
            try:
                await self._worker_task
            except asyncio.CancelledError:
                pass
        logger.info("Background upload queue manager stopped.")

    def trigger(self):
        """Wakes up the queue worker immediately (and self-heals if worker exited)."""
        self.ensure_worker_alive()
        self._wakeup_event.set()

    def subscribe(self) -> asyncio.Queue:
        """Subscribes to live queue and upload progress events."""
        q = asyncio.Queue()
        self._subscribers.add(q)
        return q

    def unsubscribe(self, q: asyncio.Queue):
        """Removes a subscriber queue."""
        self._subscribers.discard(q)

    async def broadcast(self, event_type: str, data: Dict[str, Any]):
        """Broadcasts an event message to all connected WebSocket subscribers."""
        payload = {
            "type": event_type,
            "timestamp": time.time(),
            "data": data
        }
        for q in list(self._subscribers):
            try:
                q.put_nowait(payload)
            except Exception:
                self._subscribers.discard(q)

    async def _get_authorized_client(self):
        """Returns (client, is_authorized), forcing reconnect if the socket check fails."""
        try:
            client = await telegram_manager.get_client()
            if not client:
                return None, False
            is_auth = await asyncio.wait_for(client.is_user_authorized(), timeout=10.0)
            return client, bool(is_auth)
        except asyncio.CancelledError:
            if self._stop_event.is_set():
                raise
            logger.warning("Auth readiness check cancelled by connection reset; reconnecting...")
            await telegram_manager.reconnect()
            return None, False
        except Exception as e:
            logger.warning(f"Telegram connection/auth check error: {e}")
            await telegram_manager.reconnect()
            return None, False

    async def _wait_or_wakeup(self, timeout: float):
        self._wakeup_event.clear()
        try:
            await asyncio.wait_for(self._wakeup_event.wait(), timeout=timeout)
        except asyncio.TimeoutError:
            pass

    async def _handle_task_failure(self, task_id: int, e: BaseException, base_delay: float, max_delay: float):
        """Handles upload errors with clean network reconnection and persistent retry backoff."""
        logger.error(f"Error on task #{task_id}: {e}", exc_info=True)
        current_task = await db.get_task(task_id)
        if not current_task or current_task.get("status") in ("paused", "cancelled"):
            return

        is_net_err = _is_network_error(e)
        retry_count = current_task.get("retry_count", 0) + 1
        max_retries = current_task.get("max_retries", 10)

        # Transient network/connection outages should keep auto-retrying cleanly instead of
        # failing permanently during prolonged offline periods.
        if is_net_err or retry_count <= max_retries:
            cap_delay = min(max_delay, 30.0) if is_net_err else max_delay
            delay = min(cap_delay, base_delay * (2 ** min(retry_count - 1, 6)))
            jitter = random.uniform(0.5, 2.0)
            total_delay = round(delay + jitter, 1)
            next_retry = time.time() + total_delay

            err_msg = f"{type(e).__name__}: {str(e)}"
            await db.increment_task_retry(task_id, err_msg, next_retry)
            logger.info(
                f"Task #{task_id} will auto-resume in {total_delay}s "
                f"(Attempt {retry_count}{'' if is_net_err else f'/{max_retries}'})"
            )
            await self.broadcast("task_retrying", {
                "task_id": task_id,
                "error": err_msg,
                "retry_count": retry_count,
                "max_retries": max_retries,
                "retry_in": total_delay
            })

            if is_net_err:
                # Proactively rebuild the MTProto connection and wait briefly before picking another task
                reconnected = await telegram_manager.reconnect()
                if not reconnected or not reconnected.is_connected():
                    await self.broadcast("status_update", {
                        "message": "Network disconnected. Waiting to reconnect...",
                        "waiting_for_connection": True
                    })
                    await self._wait_or_wakeup(5.0)
        else:
            logger.error(f"Task #{task_id} exceeded maximum retries ({max_retries}). Marked failed.")
            await db.update_task_status(task_id, status="failed", error_message=str(e))
            self._session_failed += 1
            self._session_had_activity = True
            await self.broadcast("task_failed", {
                "task_id": task_id,
                "error": f"Exceeded max retries: {str(e)}"
            })
            await notifications.emit_notification(
                event_type="error",
                title=f"❌ Upload Failed: {current_task.get('file_name', f'Task #{task_id}')}",
                body=f"Exceeded {max_retries} retries: {e}",
                level="error",
                broadcast_fn=self.broadcast,
            )

    def set_speed_limit_mbps(self, mbps: float) -> float:
        """Applies a live QoS upload speed cap (MB/s, 0 = unlimited) across active uploads."""
        clean = max(0.0, float(mbps or 0.0))
        rate_limiter.set_limit_mbps(clean)
        save_config({"speed_limit_mbps": clean})
        return clean

    async def _write_session_report_safe(self, session_id: Optional[str]):
        if not session_id:
            return
        try:
            tasks = await db.get_tasks_by_session(session_id)
            if tasks:
                await asyncio.to_thread(reports.write_session_report, session_id, tasks)
        except Exception as e:
            logger.debug(f"Session report update skipped for {session_id}: {e}")

    async def _process_single_task(
        self,
        runnable_task: Dict[str, Any],
        client,
        cancel_event: asyncio.Event,
        pause_event: asyncio.Event,
    ):
        task_id = runnable_task["id"]
        session_id = runnable_task.get("session_id")
        cfg = load_config()
        base_delay = float(cfg.get("retry_base_delay", 2.0))
        max_delay = float(cfg.get("retry_max_delay", 60.0))

        async def _before_send_gate():
            announced = False
            while True:
                if self._stop_event.is_set():
                    raise asyncio.CancelledError()
                if cancel_event.is_set():
                    raise UploadCancelledException("Upload cancelled by user.")
                if pause_event.is_set():
                    raise UploadPausedException("Upload paused by user.")
                live_cfg = load_config()
                if not bool(live_cfg.get("strict_delivery_order", True)):
                    return
                fresh = await db.get_task(task_id)
                if not fresh or fresh.get("status") in ("paused", "cancelled"):
                    raise UploadCancelledException("Upload stopped before delivery.")
                if int(fresh.get("skip_order_hold") or 0) == 1:
                    return
                blocked = await db.has_earlier_blocking_task(fresh)
                if not blocked:
                    if task_id in self._waiting_on_gate:
                        self._waiting_on_gate.discard(task_id)
                        await self.broadcast("task_gate_wait", {"task_id": task_id, "waiting": False})
                    return
                if task_id not in self._waiting_on_gate:
                    self._waiting_on_gate.add(task_id)
                    # Wake the worker loop immediately so earlier retrying task(s) can use freed slot(s)
                    self._wakeup_event.set()
                    await self.broadcast("task_gate_wait", {"task_id": task_id, "waiting": True})
                if not announced:
                    announced = True
                    await self.broadcast("status_update", {
                        "message": f"⏳ Holding delivery of '{fresh['file_name']}' to preserve exact Telegram order..."
                    })
                await asyncio.sleep(0.4)

        try:
            logger.info(f"Processing task #{task_id}: {runnable_task['file_name']} (Status: {runnable_task['status']})")
            await db.update_task_status(task_id, status="uploading", clear_error=True)
            await self.broadcast("task_started", {"task_id": task_id, "task": runnable_task})

            async def progress_cb(info: Dict[str, Any]):
                await self.broadcast("progress", info)

            max_files = max(1, min(4, int(cfg.get("max_simultaneous_files", 1))))
            req_sockets = max(1, min(8, int(cfg.get("parallel_mtproto_sockets", 3))))
            per_file_sockets = req_sockets if max_files == 1 else max(1, min(req_sockets, 4))
            req_chunks = max(1, min(24, int(cfg.get("max_concurrent_chunks", 6))))
            per_file_chunks = req_chunks if max_files == 1 else max(1, min(req_chunks, 8))

            uploader = ResumableUploader(
                client=client,
                task_id=task_id,
                progress_callback=progress_cb,
                cancel_event=cancel_event,
                pause_event=pause_event,
                shutdown_event=self._stop_event,
                max_concurrent=per_file_chunks,
                parallel_sockets=per_file_sockets,
                include_filename_in_caption=bool(cfg.get("include_filename_in_caption", True)),
                before_send_gate=_before_send_gate,
            )

            upload_task = asyncio.create_task(uploader.upload())
            if task_id in self._active_tasks:
                self._active_tasks[task_id]["upload_task"] = upload_task
            try:
                message_id = await upload_task
            except asyncio.CancelledError:
                if self._stop_event.is_set():
                    raise
                if cancel_event.is_set():
                    raise UploadCancelledException("Upload cancelled by user.")
                if pause_event.is_set():
                    raise UploadPausedException("Upload paused by user.")
                raise ConnectionError("Upload interrupted by connection reset")

            completed_task = await db.get_task(task_id)
            if completed_task and completed_task.get("parent_sha256"):
                try:
                    await db.record_split_set_if_complete(completed_task)
                except Exception as split_err:
                    logger.debug(f"Split-set completion record skipped for task #{task_id}: {split_err}")
            self._session_completed += 1
            self._session_bytes += int(runnable_task.get("file_size") or 0)
            self._session_had_activity = True
            await self.broadcast("task_completed", {
                "task_id": task_id,
                "message_id": message_id,
                "task": completed_task
            })
            logger.info(f"Task #{task_id} completed successfully (Msg ID: {message_id})")
            self._schedule_cloud_sync()
            await self._write_session_report_safe(session_id)

            # Auto-clear per-task temporary upload/split/thumbnail cache (never deletes external source files)
            deleted_cnt, freed_bytes = await self._cleanup_finished_task_cache(
                file_path=runnable_task.get("file_path", ""),
                thumb_path=getattr(uploader, "last_thumb_path", None),
                auto_clear_cache=bool(cfg.get("auto_clear_task_cache", True)),
                auto_delete_local=bool(cfg.get("auto_delete_local_on_finish", False)),
            )
            cache_note = (
                f" • Cache cleared: {notifications.format_bytes_short(freed_bytes)} ({deleted_cnt} file(s))"
                if freed_bytes > 0 else ""
            )
            msg_note = f" • Msg #{message_id}" if message_id else ""
            await notifications.emit_notification(
                event_type="file_done",
                title=f"✅ Uploaded: {runnable_task.get('file_name', f'Task #{task_id}')}",
                body=f"{notifications.format_bytes_short(int(runnable_task.get('file_size') or 0))}{msg_note}{cache_note}",
                level="success",
                broadcast_fn=self.broadcast,
            )
            if freed_bytes > 0:
                await self.broadcast("cache_updated", {"freed_bytes": freed_bytes, "deleted_count": deleted_cnt})

        except FloodWaitException as e:
            wait_sec = e.seconds + 2
            rate_limiter.trigger_flood_wait(wait_sec)
            logger.warning(f"Task #{task_id} FloodWait: waiting {wait_sec}s before auto-resume (no retry consumed)")
            next_retry = time.time() + wait_sec
            await db.update_task_status(
                task_id,
                status="retrying",
                error_message=f"Telegram FloodWait: resuming in {wait_sec}s",
                next_retry_at=next_retry,
            )
            await self.broadcast("task_retrying", {
                "task_id": task_id,
                "error": f"Telegram rate limit: resuming in {wait_sec}s",
                "retry_in": wait_sec
            })
            await self._write_session_report_safe(session_id)

        except PartsExpiredException:
            logger.warning(f"Task #{task_id} remote parts expired. Regenerating file ID and resuming...")
            new_file_id = helpers.generate_random_long()
            await db.reset_task_parts(task_id, new_file_id)
            next_retry = time.time() + 1.0
            await db.increment_task_retry(task_id, "Parts expired on DC. Automatically restarting...", next_retry)
            await self.broadcast("task_retrying", {
                "task_id": task_id,
                "error": "Telegram parts expired. Automatically re-uploading...",
                "retry_in": 1.0
            })
            await self._write_session_report_safe(session_id)

        except UploadCancelledException:
            logger.info(f"Task #{task_id} was cancelled by user.")
            await db.update_task_status(task_id, status="cancelled", error_message="Cancelled by user")
            await self.broadcast("task_cancelled", {"task_id": task_id})
            await self._write_session_report_safe(session_id)

        except UploadPausedException:
            logger.info(f"Task #{task_id} was paused by user.")
            await db.update_task_status(task_id, status="paused")
            await self.broadcast("task_paused", {"task_id": task_id})
            await self._write_session_report_safe(session_id)

        except Exception as e:
            await self._handle_task_failure(task_id, e, base_delay, max_delay)
            await self._write_session_report_safe(session_id)

        finally:
            self._waiting_on_gate.discard(task_id)
            self._active_tasks.pop(task_id, None)
            self._wakeup_event.set()

    async def _worker_loop(self):
        """Continuous background worker loop supporting 1-4 simultaneous files & strict delivery order."""
        logger.info("Queue worker loop initialized. Checking for resumable tasks...")

        while not self._stop_event.is_set():
            try:
                if self._queue_paused:
                    await self._wait_or_wakeup(3.0)
                    continue

                cfg = load_config()
                max_files = max(1, min(4, int(cfg.get("max_simultaneous_files", 1))))
                strict_order = bool(cfg.get("strict_delivery_order", True))

                # Tasks parked at the strict-order delivery gate hold zero sockets/bandwidth;
                # exclude them from slot count so earlier retrying tasks can never deadlock behind them.
                gate_waiting_ids = set(self._waiting_on_gate)
                active_bw_count = sum(1 for tid in self._active_tasks if tid not in gate_waiting_ids)
                slots_free = max_files - active_bw_count

                if slots_free <= 0:
                    await self._wait_or_wakeup(1.0)
                    continue

                if rate_limiter.flood_wait_remaining() > 0:
                    await self._wait_or_wakeup(min(1.5, rate_limiter.flood_wait_remaining()))
                    continue

                # 1. Fetch pending, interrupted, or ready-to-retry tasks in strict order
                tasks = await db.get_pending_or_resumable_tasks()
                now = time.time()
                runnable_tasks = []

                for t in tasks:
                    tid = t["id"]
                    if tid in gate_waiting_ids and strict_order and len(gate_waiting_ids) >= max_files:
                        # Gate already holds max_files later files — only dispatch earlier blocking tasks
                        break
                    if tid in self._active_tasks:
                        continue
                    status = t["status"]
                    if status == "retrying":
                        next_retry = t.get("next_retry_at") or 0
                        if now < next_retry:
                            # In single-file strict order mode, wait on this failed file unless user clicks Skip Hold
                            if strict_order and max_files == 1 and int(t.get("skip_order_hold") or 0) == 0:
                                break
                            continue
                        runnable_tasks.append(t)
                    elif status in ("queued", "uploading"):
                        runnable_tasks.append(t)
                    if len(runnable_tasks) >= slots_free:
                        break

                if not runnable_tasks:
                    if not self._active_tasks and not tasks and self._session_had_activity:
                        await self._finalize_idle_session(cfg)
                    await self._wait_or_wakeup(1.5 if self._active_tasks else 3.0)
                    continue

                # 2. Check if Telegram client is connected and ready
                client, is_auth = await self._get_authorized_client()
                if not client or not is_auth:
                    await self.broadcast("status_update", {
                        "message": "Waiting for Telegram connection & authorization...",
                        "waiting_for_auth": True
                    })
                    await self._wait_or_wakeup(3.0)
                    continue

                # 3. Launch task(s) up to max_simultaneous_files
                for runnable_task in runnable_tasks:
                    task_id = runnable_task["id"]
                    cancel_event = asyncio.Event()
                    pause_event = asyncio.Event()
                    runner = asyncio.create_task(
                        self._process_single_task(runnable_task, client, cancel_event, pause_event)
                    )
                    self._active_tasks[task_id] = {
                        "cancel_event": cancel_event,
                        "pause_event": pause_event,
                        "upload_task": None,
                        "runner": runner,
                    }

                await self._wait_or_wakeup(1.0)

            except asyncio.CancelledError:
                if self._stop_event.is_set():
                    break
                logger.warning("Queue worker loop caught unexpected CancelledError; staying alive...")
                await asyncio.sleep(1.0)
            except Exception as loop_err:
                err_str = str(loop_err)
                logger.error(f"Unexpected error in queue worker loop: {loop_err}", exc_info=True)
                is_disk_error = "disk I/O" in err_str or "No space left" in err_str or "disk full" in err_str.lower()
                backoff = 10.0 if is_disk_error else 2.0
                if is_disk_error:
                    try:
                        await self.broadcast("status_update", {
                            "message": f"⚠️ Disk I/O error — disk may be full. Free up space and the queue will retry automatically in {int(backoff)}s.",
                            "error": err_str,
                        })
                    except Exception:
                        pass
                await asyncio.sleep(backoff)

    def _signal_inflight(self, task_id: int, event_key: str):
        """Sets pause or cancel flag on an active task and cancels any hung network await immediately."""
        active = self._active_tasks.get(task_id)
        if not active:
            return
        active[event_key].set()
        upload_task = active.get("upload_task")
        if upload_task and not upload_task.done():
            upload_task.cancel()

    async def _cleanup_finished_task_cache(
        self,
        file_path: str,
        thumb_path: Optional[str],
        auto_clear_cache: bool,
        auto_delete_local: bool,
    ):
        """Deletes temporary staged uploads, empty split dirs, and task thumbnails on finish. Returns (count, bytes)."""
        if not auto_clear_cache and not auto_delete_local:
            return 0, 0
        from .config import UPLOADS_DIR, THUMBS_DIR

        deleted_count = 0
        freed_bytes = 0
        protected_paths = await db.get_protected_upload_paths()

        if file_path:
            try:
                fp = Path(file_path).resolve()
                uploads_root = UPLOADS_DIR.resolve()
                if fp.is_relative_to(uploads_root) and str(fp) not in protected_paths:
                    if fp.exists():
                        freed_bytes += fp.stat().st_size
                        fp.unlink()
                        deleted_count += 1
                    # Also remove any lingering .faststart.* temp copy inside UPLOADS_DIR
                    fs_temp = Path(f"{fp}.faststart{fp.suffix.lower()}")
                    if fs_temp.is_relative_to(uploads_root) and fs_temp.exists():
                        freed_bytes += fs_temp.stat().st_size
                        fs_temp.unlink(missing_ok=True)
                        deleted_count += 1
                    parent = fp.parent
                    if parent != uploads_root and parent.is_relative_to(uploads_root):
                        try:
                            parent.rmdir()
                        except OSError:
                            pass
            except Exception as e:
                logger.warning(f"Failed to auto-clear staged file {file_path}: {e}")

        if auto_clear_cache and thumb_path:
            try:
                tp = Path(thumb_path).resolve()
                thumbs_root = THUMBS_DIR.resolve()
                if tp.is_relative_to(thumbs_root) and tp.exists():
                    active_stems = {Path(p).stem for p in protected_paths}
                    src_stem = Path(file_path).stem if file_path else ""
                    if not src_stem or src_stem not in active_stems:
                        freed_bytes += tp.stat().st_size
                        tp.unlink()
                        deleted_count += 1
            except Exception as e:
                logger.warning(f"Failed to auto-clear thumbnail {thumb_path}: {e}")

        return deleted_count, freed_bytes

    async def sweep_reclaimable_caches(self) -> tuple:
        """Removes all unreferenced files in UPLOADS_DIR & THUMBS_DIR (protects active/queued/paused)."""
        from .config import UPLOADS_DIR, THUMBS_DIR

        protected_paths = await db.get_protected_upload_paths()
        deleted_count = 0
        freed_bytes = 0

        for directory in (UPLOADS_DIR, THUMBS_DIR):
            if not directory.exists():
                continue
            root = directory.resolve()
            for item in list(directory.rglob("*")):
                if not item.is_file():
                    continue
                try:
                    resolved = str(item.resolve())
                    if not resolved.startswith(str(root)):
                        continue
                    if directory == UPLOADS_DIR and resolved in protected_paths:
                        continue
                    sz = item.stat().st_size
                    item.unlink()
                    deleted_count += 1
                    freed_bytes += sz
                except OSError:
                    pass
            if directory == UPLOADS_DIR:
                for sub in sorted(directory.rglob("*"), reverse=True):
                    if sub.is_dir():
                        try:
                            sub.rmdir()
                        except OSError:
                            pass
        return deleted_count, freed_bytes

    async def _finalize_idle_session(self, cfg: Dict[str, Any]):
        """Runs session-end cache sweep and emits session-complete + cache-cleared notifications."""
        done = self._session_completed
        failed = self._session_failed
        total_bytes = self._session_bytes
        self._session_completed = 0
        self._session_failed = 0
        self._session_bytes = 0
        self._session_had_activity = False

        freed_bytes = 0
        deleted_count = 0
        if bool(cfg.get("auto_clear_task_cache", True)):
            deleted_count, freed_bytes = await self.sweep_reclaimable_caches()
            if freed_bytes > 0 or deleted_count > 0:
                await self.broadcast("cache_updated", {"freed_bytes": freed_bytes, "deleted_count": deleted_count})
                await notifications.emit_notification(
                    event_type="cache_cleared",
                    title="🧹 Session Upload Cache Cleared",
                    body=f"Automatically freed {notifications.format_bytes_short(freed_bytes)} across {deleted_count} temporary file(s).",
                    level="info",
                    broadcast_fn=self.broadcast,
                )

        if done > 0 or failed > 0:
            cache_line = (
                f" • Cache freed: {notifications.format_bytes_short(freed_bytes)}"
                if freed_bytes > 0 else " • Cache clean (0 B leftover)"
            )
            await notifications.emit_notification(
                event_type="session_done",
                title="🎉 Upload Session Completed",
                body=f"{done} delivered ({notifications.format_bytes_short(total_bytes)}) • {failed} failed{cache_line}",
                level="warning" if failed > 0 else "success",
                broadcast_fn=self.broadcast,
            )

    async def pause_task(self, task_id: int):
        self._signal_inflight(task_id, "pause_event")
        await db.update_task_status(task_id, status="paused", clear_error=True)
        self.ensure_worker_alive()
        await self.broadcast("task_paused", {"task_id": task_id})

    async def resume_task(self, task_id: int):
        if self._queue_paused:
            self._queue_paused = False
            save_config({"queue_paused": False})
        await db.update_task_status(
            task_id, status="queued", next_retry_at=0, clear_error=True, reset_retry=True
        )
        self.trigger()
        await self.broadcast("task_resumed", {"task_id": task_id})

    async def pause_all(self) -> int:
        """Pauses the queue and all uploading/queued/retrying tasks persistently."""
        self._queue_paused = True
        save_config({"queue_paused": True})
        for tid in list(self._active_tasks.keys()):
            self._signal_inflight(tid, "pause_event")
        paused_count = await db.pause_all_active_tasks()
        self.ensure_worker_alive()
        self._wakeup_event.set()
        await self.broadcast("queue_paused", {"queue_paused": True, "paused_count": paused_count})
        logger.info(f"Global queue paused ({paused_count} task(s) paused).")
        return paused_count

    async def resume_all(self) -> int:
        """Unpauses the queue and resumes all paused tasks from their last saved chunks."""
        self._queue_paused = False
        save_config({"queue_paused": False})
        resumed_count = await db.resume_all_paused_tasks()
        self.trigger()
        await self.broadcast("queue_resumed", {"queue_paused": False, "resumed_count": resumed_count})
        logger.info(f"Global queue resumed ({resumed_count} task(s) re-queued).")
        return resumed_count

    async def retry_task_now(self, task_id: int):
        if self._queue_paused:
            self._queue_paused = False
            save_config({"queue_paused": False})
        await db.update_task_status(
            task_id, status="queued", next_retry_at=0, clear_error=True, reset_retry=True
        )
        self.trigger()
        await self.broadcast("task_retrying", {"task_id": task_id, "retry_in": 0})

    async def cancel_task(self, task_id: int):
        self._signal_inflight(task_id, "cancel_event")
        task = await db.get_task(task_id)
        await db.update_task_status(task_id, status="cancelled", error_message="Cancelled by user")
        if task:
            await self._write_session_report_safe(task.get("session_id"))
        self.ensure_worker_alive()
        await self.broadcast("task_cancelled", {"task_id": task_id})

    async def cancel_queued(self) -> int:
        """Cancels all queued and waiting-to-retry tasks without touching active uploading task or originals."""
        cancelled_rows = await db.cancel_queued_tasks()
        from .config import UPLOADS_DIR
        uploads_root = UPLOADS_DIR.resolve()
        sessions_seen = set()
        for row in cancelled_rows:
            if row.get("session_id"):
                sessions_seen.add(row["session_id"])
            fp_raw = row.get("file_path") or ""
            if fp_raw:
                try:
                    fp = Path(fp_raw).resolve()
                    if fp.exists() and fp.is_relative_to(uploads_root):
                        fp.unlink()
                except Exception:
                    pass
        for sid in sessions_seen:
            await self._write_session_report_safe(sid)
        self._wakeup_event.set()
        await self.broadcast("queue_cancelled_queued", {"cancelled_count": len(cancelled_rows)})
        return len(cancelled_rows)

    async def skip_order_hold(self, task_id: int) -> bool:
        ok = await db.set_skip_order_hold(task_id, True)
        self._wakeup_event.set()
        await self.broadcast("task_order_skipped", {"task_id": task_id})
        return ok

queue_manager = QueueManager()
