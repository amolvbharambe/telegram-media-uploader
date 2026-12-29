import re
import asyncio
import logging
from typing import Dict, Any, Optional, Tuple, Callable

import requests

from . import db
from .config import load_config

logger = logging.getLogger("notifications")

_TOKEN_RE = re.compile(r"\b\d{6,12}:[A-Za-z0-9_-]{20,}\b")


def redact_secrets(text: str, extra_secrets: Tuple[str, ...] = ()) -> str:
    """Strips accidental Bot Token substrings and configured API secrets before storing or sending alerts."""
    out = _TOKEN_RE.sub("[REDACTED_TOKEN]", str(text or ""))
    for sec in extra_secrets:
        clean = str(sec or "").strip()
        if len(clean) >= 8:
            out = out.replace(clean, "[REDACTED_SECRET]")
    return out


def format_bytes_short(num_bytes: int) -> str:
    b = max(0, int(num_bytes or 0))
    if b < 1024:
        return f"{b} B"
    val = float(b)
    for unit in ("KB", "MB", "GB", "TB"):
        val /= 1024.0
        if val < 1024.0 or unit == "TB":
            return f"{val:.1f} {unit}"
    return f"{b} B"


def send_telegram_bot_message(bot_token: str, chat_id: str, text: str) -> Tuple[bool, str]:
    """Sends a plain-text notification via Telegram Bot API sendMessage."""
    token = (bot_token or "").strip()
    target = str(chat_id or "").strip()
    if not token:
        return False, "Bot Token is not configured."
    if not target:
        return False, "Notification Chat ID is not configured."
    clean_text = redact_secrets(text).strip()
    if len(clean_text) > 3900:
        clean_text = clean_text[:3897] + "..."
    try:
        res = requests.post(
            f"https://api.telegram.org/bot{token}/sendMessage",
            json={
                "chat_id": target,
                "text": clean_text,
                "disable_web_page_preview": True,
                "disable_notification": False,
            },
            timeout=6,
        )
        payload = res.json() if res.content else {}
        if res.ok and payload.get("ok"):
            return True, "Sent to Telegram bot chat."
        desc = redact_secrets(payload.get("description") or f"HTTP {res.status_code}")
        return False, desc
    except Exception as e:
        return False, redact_secrets(str(e) or type(e).__name__)


async def emit_notification(
    event_type: str,
    title: str,
    body: str,
    level: str = "info",
    force_telegram: bool = False,
    broadcast_fn: Optional[Callable] = None,
) -> Dict[str, Any]:
    """Persists an in-app notification, optionally pushes to Telegram, and broadcasts over WS."""
    cfg = load_config()
    extras = (str(cfg.get("api_hash") or ""),)
    safe_title = redact_secrets(title, extras).strip()
    safe_body = redact_secrets(body, extras).strip()
    notify_chat = str(cfg.get("notify_chat_id") or "").strip()
    bot_token = str(cfg.get("bot_token") or "").strip()

    toggle_map = {
        "file_done": "notify_on_file_done",
        "session_done": "notify_on_session_done",
        "cache_cleared": "notify_on_cache_cleared",
        "error": "notify_on_error",
    }
    should_push_tg = force_telegram
    if not should_push_tg and notify_chat and bot_token:
        cfg_key = toggle_map.get(event_type)
        if cfg_key:
            should_push_tg = bool(cfg.get(cfg_key, False))

    tg_sent = False
    if should_push_tg and notify_chat and bot_token:
        tg_text = f"{safe_title}\n{safe_body}" if safe_body else safe_title
        ok, info = await asyncio.to_thread(send_telegram_bot_message, bot_token, notify_chat, tg_text)
        tg_sent = ok
        if not ok:
            logger.debug(f"Telegram notification push skipped ({event_type}): {info}")

    entry = await db.add_notification(
        event_type=event_type,
        title=safe_title,
        body=safe_body,
        level=level,
        telegram_sent=tg_sent,
    )
    unread = await db.count_unread_notifications()
    if broadcast_fn is not None:
        try:
            await broadcast_fn("notification", {"notification": entry, "unread_count": unread})
        except Exception:
            pass
    return entry
