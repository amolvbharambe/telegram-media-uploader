import time
import asyncio


class GlobalRateLimiter:
    """Shared async token-bucket speed limiter (QoS) applied live across all upload workers."""

    def __init__(self, limit_mbps: float = 0.0):
        self._limit_bps: float = max(0.0, float(limit_mbps)) * 1024.0 * 1024.0
        self._tokens: float = 0.0
        self._last_refill: float = time.monotonic()
        self._lock = asyncio.Lock()

    def set_limit_mbps(self, mbps: float):
        """Updates speed limit immediately mid-upload. 0 or negative disables throttling."""
        clean = max(0.0, float(mbps or 0.0))
        self._limit_bps = clean * 1024.0 * 1024.0
        self._tokens = min(self._tokens, max(512 * 1024.0, self._limit_bps))
        self._last_refill = time.monotonic()

    def get_limit_mbps(self) -> float:
        return round(self._limit_bps / (1024.0 * 1024.0), 3) if self._limit_bps > 0 else 0.0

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


rate_limiter = GlobalRateLimiter(0.0)
