import time
import asyncio
from typing import Optional


class GlobalRateLimiter:
    """
    Shared async QoS speed limiter + global FloodWait coordinator + adaptive RPC pacer
    applied live across all upload files, workers, and MTProto sockets.
    """

    def __init__(self, limit_mbps: float = 0.0, max_global_rpcs: int = 8):
        self._limit_bps: float = max(0.0, float(limit_mbps)) * 1024.0 * 1024.0
        self._tokens: float = 0.0
        self._last_refill: float = time.monotonic()
        self._lock = asyncio.Lock()

        # Shared FloodWait cooldown so every worker/file pauses cleanly instead of hammering Telegram
        self._flood_wait_until: float = 0.0
        self._flood_events_recent: int = 0
        self._last_flood_at: float = 0.0
        self._last_backoff_at: float = 0.0

        # Adaptive global concurrent Save*FilePart RPC cap (configurable 4-24, backs off on FloodWait)
        self._max_global_rpcs: int = max(4, min(24, int(max_global_rpcs)))
        self._target_rpcs: int = min(self._max_global_rpcs, max(6, self._max_global_rpcs - 2))
        self._active_rpcs: int = 0
        self._clean_uploads_since_flood: int = 0
        self._rpc_cond: Optional[asyncio.Condition] = None
        self._rpc_loop = None

    def set_max_global_rpcs(self, max_rpcs: int) -> int:
        clean = max(4, min(24, int(max_rpcs or 12)))
        self._max_global_rpcs = clean
        # Jump smoothly upward when user increases cap; clamp down immediately when lowered
        if self._target_rpcs > clean:
            self._target_rpcs = clean
        elif self._flood_wait_until <= time.monotonic():
            self._target_rpcs = min(clean, max(self._target_rpcs, max(6, clean - 2)))
        return clean

    def get_max_global_rpcs(self) -> int:
        return self._max_global_rpcs

    def _get_cond(self) -> asyncio.Condition:
        loop = asyncio.get_running_loop()
        if self._rpc_cond is None or self._rpc_loop is not loop:
            self._rpc_cond = asyncio.Condition()
            self._rpc_loop = loop
        return self._rpc_cond

    def set_limit_mbps(self, mbps: float):
        """Updates speed limit immediately mid-upload. 0 or negative disables throttling."""
        clean = max(0.0, float(mbps or 0.0))
        self._limit_bps = clean * 1024.0 * 1024.0
        self._tokens = min(self._tokens, max(512 * 1024.0, self._limit_bps))
        self._last_refill = time.monotonic()

    def get_limit_mbps(self) -> float:
        return round(self._limit_bps / (1024.0 * 1024.0), 3) if self._limit_bps > 0 else 0.0

    def get_target_rpcs(self) -> int:
        return self._target_rpcs

    def flood_wait_remaining(self) -> float:
        return max(0.0, self._flood_wait_until - time.monotonic())

    def trigger_flood_wait(self, seconds: float):
        """Records a global FloodWait cooldown and automatically steps down RPC concurrency."""
        now = time.monotonic()
        wait_s = max(1.0, float(seconds))
        self._flood_wait_until = max(self._flood_wait_until, now + wait_s)
        if now - self._last_flood_at > 30.0:
            self._flood_events_recent = 0
        self._flood_events_recent += 1
        self._last_flood_at = now
        self._clean_uploads_since_flood = 0
        # Back off global concurrent chunk RPCs once per FloodWait burst (2s debounce)
        # so 4 workers hitting the same burst don't collapse straight to 2 in 50 ms.
        if now - self._last_backoff_at >= 2.0:
            self._last_backoff_at = now
            self._target_rpcs = max(2, self._target_rpcs - 1)

    def record_chunk_success(self):
        """Gently restores concurrency after sustained FloodWait-free chunk uploads."""
        self._clean_uploads_since_flood += 1
        if self._clean_uploads_since_flood >= 15 and self._target_rpcs < self._max_global_rpcs:
            self._clean_uploads_since_flood = 0
            self._target_rpcs = min(self._max_global_rpcs, self._target_rpcs + 1)

    async def wait_for_flood_wait(self, should_abort=None):
        """Sleeps in small slices until any global FloodWait cooldown finishes."""
        while True:
            rem = self.flood_wait_remaining()
            if rem <= 0:
                return
            if should_abort and should_abort():
                raise asyncio.CancelledError()
            await asyncio.sleep(min(0.5, rem))

    async def acquire_rpc_slot(self, should_abort=None):
        """Bounds total in-flight chunk RPCs across all concurrent files dynamically."""
        cond = self._get_cond()
        while True:
            await self.wait_for_flood_wait(should_abort=should_abort)
            async with cond:
                if self._active_rpcs < self._target_rpcs:
                    self._active_rpcs += 1
                    return
                try:
                    await asyncio.wait_for(cond.wait(), timeout=0.35)
                except asyncio.TimeoutError:
                    pass
            if should_abort and should_abort():
                raise asyncio.CancelledError()

    async def release_rpc_slot(self):
        cond = self._get_cond()
        async with cond:
            self._active_rpcs = max(0, self._active_rpcs - 1)
            cond.notify_all()

    async def acquire(self, num_bytes: int):
        """Sleeps only as long as needed so aggregate throughput stays near the configured limit."""
        if num_bytes <= 0 or self._limit_bps <= 0:
            return
        while True:
            async with self._lock:
                limit = self._limit_bps
                if limit <= 0:
                    return
                now = time.monotonic()
                elapsed = max(0.0, now - self._last_refill)
                self._last_refill = now
                burst = max(512 * 1024.0, limit * 0.5)
                self._tokens = min(burst, self._tokens + elapsed * limit)
                if self._tokens >= num_bytes:
                    self._tokens -= num_bytes
                    return
                deficit = num_bytes - self._tokens
                wait_seconds = min(2.0, max(0.02, deficit / limit))
            await asyncio.sleep(wait_seconds)


rate_limiter = GlobalRateLimiter(0.0, max_global_rpcs=12)
