import os
import gzip
import json
import time
import socket
import sqlite3
import asyncio
import logging
from pathlib import Path
from typing import Optional, Dict, Any, List, Tuple

try:
    import urllib3.util.connection as _urllib3_conn
    _urllib3_conn.allowed_gai_family = lambda: socket.AF_INET
except Exception:
    pass

from telethon import TelegramClient, events, errors, utils, functions
from telethon.tl.types import (
    Channel, Chat, User, InputPeerSelf,
    InputPeerChannel, InputPeerChat, InputPeerUser
)
from .config import SESSIONS_DIR, load_config, save_config, DEFAULT_API_ID, DEFAULT_API_HASH

logger = logging.getLogger("telegram_client")
logger.setLevel(logging.INFO)

SESSION_NAME = str(SESSIONS_DIR / "telegram_uploader")

class TelegramManager:
    def __init__(self):
        self.client: Optional[TelegramClient] = None
        self.phone_code_hash: Optional[str] = None
        self.pending_phone: Optional[str] = None
        self._lock = asyncio.Lock()
        self._cloud_sync_lock = asyncio.Lock()
        self._auth_cache: Dict[str, Any] = {
            "is_connected": False,
            "is_authorized": False,
            "user": None,
            "error": None
        }

    def _build_client(self, api_id: int, api_hash: str) -> TelegramClient:
        """Creates a configured Telethon client with resilient timeouts and retry settings."""
        client = TelegramClient(
            SESSION_NAME,
            api_id=int(api_id),
            api_hash=str(api_hash),
            use_ipv6=False,
            timeout=30,
            request_retries=5,
            connection_retries=10,
            retry_delay=2,
            auto_reconnect=True
        )
        self._attach_discovery_handlers(client)
        return client

    def _attach_discovery_handlers(self, client: TelegramClient):
        """Auto-persists groups/channels discovered via live MTProto events when bot is added or messaged."""
        async def _save_event_chat(event):
            try:
                if not (getattr(event, "is_group", False) or getattr(event, "is_channel", False)):
                    return
                chat_id = getattr(event, "chat_id", None)
                if chat_id is None:
                    return
                from . import db
                cid = str(chat_id)
                hidden_ids = await db.get_hidden_dialog_ids()
                if cid in hidden_ids:
                    return
                chat = await event.get_chat()
                if not chat:
                    return
                title = (
                    getattr(chat, "title", None)
                    or getattr(chat, "username", None)
                    or getattr(chat, "first_name", None)
                    or cid
                )
                username = getattr(chat, "username", None)
                d_type = (
                    "channel"
                    if isinstance(chat, Channel) and getattr(chat, "broadcast", False)
                    else ("group" if isinstance(chat, (Channel, Chat)) else "user")
                )
                await db.save_known_dialog(cid, title, username, d_type)
            except Exception as e:
                logger.debug(f"Live dialog discovery handler skipped: {e}")

        @client.on(events.ChatAction)
        async def _on_chat_action(event):
            me_id = (self._auth_cache.get("user") or {}).get("id")
            if me_id and (getattr(event, "user_kicked", False) or getattr(event, "user_left", False)):
                if getattr(event, "user_id", None) == me_id:
                    return
            await _save_event_chat(event)

        @client.on(events.NewMessage)
        async def _on_new_message(event):
            await _save_event_chat(event)

    async def get_client(self) -> Optional[TelegramClient]:
        if self.client and self.client.is_connected():
            return self.client
        return await self.initialize()

    async def reconnect(self) -> Optional[TelegramClient]:
        """Forces a clean disconnect and fresh MTProto socket reconnect after network outages."""
        async with self._lock:
            if self.client:
                try:
                    await asyncio.wait_for(self.client.disconnect(), timeout=5.0)
                except Exception as e:
                    logger.debug(f"Ignoring disconnect error during reconnect: {e}")
                self.client = None
        return await self.initialize()

    async def initialize(self) -> Optional[TelegramClient]:
        async with self._lock:
            cfg = load_config()
            api_id = cfg.get("api_id") or DEFAULT_API_ID
            api_hash = str(cfg.get("api_hash") or DEFAULT_API_HASH or "").strip()
            if not api_id or not api_hash:
                self._auth_cache = {
                    "is_connected": False,
                    "is_authorized": False,
                    "user": None,
                    "error": "Enter your personal api_id and api_hash from my.telegram.org in Settings."
                }
                return None

            try:
                if self.client is None:
                    self.client = self._build_client(int(api_id), str(api_hash))

                if not self.client.is_connected():
                    await asyncio.wait_for(self.client.connect(), timeout=30.0)

                is_auth = await asyncio.wait_for(self.client.is_user_authorized(), timeout=20.0)
                if is_auth:
                    me = await asyncio.wait_for(self.client.get_me(), timeout=20.0)
                    self._auth_cache = {
                        "is_connected": True,
                        "is_authorized": True,
                        "user": {
                            "id": me.id,
                            "first_name": me.first_name,
                            "last_name": me.last_name,
                            "username": me.username,
                            "phone": getattr(me, "phone", None),
                            "is_bot": getattr(me, "bot", False)
                        },
                        "error": None
                    }
                else:
                    # If bot token is configured, try auto-login
                    bot_token = cfg.get("bot_token")
                    if bot_token:
                        try:
                            await asyncio.wait_for(self.client.start(bot_token=bot_token), timeout=20.0)
                            me = await asyncio.wait_for(self.client.get_me(), timeout=15.0)
                            self._auth_cache = {
                                "is_connected": True,
                                "is_authorized": True,
                                "user": {
                                    "id": me.id,
                                    "first_name": me.first_name,
                                    "last_name": me.last_name,
                                    "username": me.username,
                                    "phone": None,
                                    "is_bot": True
                                },
                                "error": None
                            }
                        except Exception as e:
                            self._auth_cache = {
                                "is_connected": True,
                                "is_authorized": False,
                                "user": None,
                                "error": f"Bot login failed: {str(e)}"
                            }
                    else:
                        self._auth_cache = {
                            "is_connected": True,
                            "is_authorized": False,
                            "user": None,
                            "error": "Not logged in. Please sign in via Bot Token or Phone."
                        }
                return self.client
            except Exception as e:
                err_text = f"{type(e).__name__}: {e}" if str(e) else type(e).__name__
                logger.error(f"Failed to initialize TelegramClient: {err_text}")
                self._auth_cache = {
                    "is_connected": False,
                    "is_authorized": False,
                    "user": None,
                    "error": err_text
                }
                return None

    async def get_status(self) -> Dict[str, Any]:
        """Returns cached authentication & connection status and keeps worker alive."""
        # Self-heal background upload worker if it ever stopped unexpectedly
        try:
            from .queue_manager import queue_manager
            queue_manager.ensure_worker_alive()
        except Exception:
            pass

        if self.client and self.client.is_connected():
            try:
                is_auth = await asyncio.wait_for(self.client.is_user_authorized(), timeout=5.0)
                if is_auth and not self._auth_cache.get("is_authorized"):
                    me = await asyncio.wait_for(self.client.get_me(), timeout=5.0)
                    self._auth_cache["is_authorized"] = True
                    self._auth_cache["user"] = {
                        "id": me.id,
                        "first_name": me.first_name,
                        "last_name": me.last_name,
                        "username": me.username,
                        "phone": getattr(me, "phone", None),
                        "is_bot": getattr(me, "bot", False)
                    }
                self._auth_cache["is_connected"] = True
                self._auth_cache["error"] = None
            except Exception as e:
                self._auth_cache["is_connected"] = False
                self._auth_cache["error"] = str(e)
        else:
            self._auth_cache["is_connected"] = False
        return self._auth_cache

    async def login_bot(
        self,
        bot_token: str,
        api_id: Optional[int] = None,
        api_hash: Optional[str] = None
    ) -> Dict[str, Any]:
        """Authenticates with a Telegram Bot Token."""
        async with self._lock:
            # 1. Pre-validate token against Telegram Bot API for friendly feedback
            try:
                import requests
                chk = await asyncio.to_thread(requests.get, f"https://api.telegram.org/bot{bot_token}/getMe", timeout=5)
                if chk.status_code == 429:
                    c_data = chk.json()
                    retry_sec = c_data.get("parameters", {}).get("retry_after", 30)
                    raise ValueError(
                        f"This Bot Token is temporarily locked by Telegram (429 Rate Limit: retry after {retry_sec}s). "
                        "Fix: Go to @BotFather in Telegram, send /revoke, select this bot, and paste the new token!"
                    )
                elif chk.status_code == 401:
                    raise ValueError("Invalid Bot Token. Please make sure you copied the full token from @BotFather.")
            except (ValueError, RuntimeError):
                raise
            except Exception as net_err:
                logger.warning(f"Bot token HTTP pre-check warning: {net_err}")

            cfg = load_config()
            effective_api_id = api_id or cfg.get("api_id") or DEFAULT_API_ID
            effective_api_hash = str(api_hash or cfg.get("api_hash") or DEFAULT_API_HASH or "").strip()
            if not effective_api_id or not effective_api_hash:
                raise ValueError("Enter your personal api_id and api_hash from my.telegram.org before signing in.")
            effective_api_id = int(effective_api_id)

            if self.client:
                try:
                    await self.client.disconnect()
                except Exception:
                    pass

            # Clear any stale session files
            for p in SESSIONS_DIR.glob("telegram_uploader*"):
                try:
                    p.unlink()
                except Exception:
                    pass

            # Save credentials
            save_config({
                "api_id": effective_api_id,
                "api_hash": effective_api_hash,
                "bot_token": bot_token,
                "auth_mode": "bot"
            })

            try:
                self.client = self._build_client(effective_api_id, effective_api_hash)
                await self.client.connect()
                await self.client.sign_in(bot_token=bot_token)
                me = await self.client.get_me()
            except errors.RpcCallFailError:
                raise ValueError(
                    "Telegram servers reported an internal issue authorizing this bot. "
                    "This happens when Telegram flood-protects a new bot. Fix: Send /revoke to @BotFather to generate a clean token."
                )
            except Exception as e:
                err_str = str(e)
                if "unsuccessful" in err_str.lower():
                    raise ValueError(
                        "Telegram rejected the bot login (Request was unsuccessful). "
                        "Telegram locks tokens that were queried too frequently. Fix: Send /revoke to @BotFather to get a fresh token."
                    )
                raise

            self._auth_cache = {
                "is_connected": True,
                "is_authorized": True,
                "user": {
                    "id": me.id,
                    "first_name": me.first_name,
                    "last_name": me.last_name,
                    "username": me.username,
                    "phone": None,
                    "is_bot": True
                },
                "error": None
            }
            return self._auth_cache

    async def send_phone_code(self, api_id: int, api_hash: str, phone: str) -> Dict[str, Any]:
        """Initiates User Phone Login."""
        async with self._lock:
            if self.client:
                try:
                    await self.client.disconnect()
                except Exception:
                    pass

            save_config({
                "api_id": api_id,
                "api_hash": api_hash,
                "phone": phone,
                "auth_mode": "user"
            })

            self.client = self._build_client(api_id, api_hash)
            await self.client.connect()
            res = await self.client.send_code_request(phone)
            self.phone_code_hash = res.phone_code_hash
            self.pending_phone = phone
            return {
                "success": True,
                "phone": phone,
                "phone_code_hash": self.phone_code_hash,
                "message": f"Verification code sent to {phone}."
            }

    async def sign_in_with_code(self, code: str, password: Optional[str] = None) -> Dict[str, Any]:
        """Completes phone login using code and optional 2FA password."""
        async with self._lock:
            if not self.client or not self.client.is_connected():
                raise RuntimeError("Telegram client is not connected.")
            if not self.pending_phone or not self.phone_code_hash:
                raise RuntimeError("No phone verification in progress. Please request a code first.")

            try:
                await self.client.sign_in(
                    phone=self.pending_phone,
                    code=code,
                    phone_code_hash=self.phone_code_hash
                )
            except errors.SessionPasswordNeededError:
                if not password:
                    return {
                        "requires_2fa": True,
                        "message": "Two-step verification (2FA) password required."
                    }
                await self.client.sign_in(password=password)

            me = await self.client.get_me()
            self._auth_cache = {
                "is_connected": True,
                "is_authorized": True,
                "user": {
                    "id": me.id,
                    "first_name": me.first_name,
                    "last_name": me.last_name,
                    "username": me.username,
                    "phone": getattr(me, "phone", None),
                    "is_bot": False
                },
                "error": None
            }
            self.pending_phone = None
            self.phone_code_hash = None
            return self._auth_cache

    async def logout(self) -> bool:
        """Logs out from Telegram and clears the session."""
        async with self._lock:
            if self.client:
                try:
                    if await self.client.is_user_authorized():
                        await self.client.log_out()
                    else:
                        await self.client.disconnect()
                except Exception as e:
                    logger.warning(f"Error during logout: {e}")
                self.client = None

            # Remove session files
            for p in SESSIONS_DIR.glob("telegram_uploader*"):
                try:
                    p.unlink()
                except Exception:
                    pass

            self._auth_cache = {
                "is_connected": False,
                "is_authorized": False,
                "user": None,
                "error": None
            }
            return True

    async def _fetch_bot_chat(self, token: str, chat_ref: Any) -> Optional[Dict[str, Any]]:
        """Resolves a single Telegram chat via Bot API getChat, following supergroup migrations."""
        import requests

        def _get(cid: Any) -> Optional[Dict[str, Any]]:
            res = requests.get(
                f"https://api.telegram.org/bot{token}/getChat",
                params={"chat_id": str(cid)},
                timeout=4,
            )
            return res.json()

        try:
            payload = await asyncio.to_thread(_get, chat_ref)
            if not payload:
                return None
            if not payload.get("ok"):
                migrated_id = payload.get("parameters", {}).get("migrate_to_chat_id")
                if migrated_id:
                    payload = await asyncio.to_thread(_get, migrated_id)
            if not payload or not payload.get("ok"):
                return None

            cdata = payload.get("result", {})
            cid = str(cdata.get("id") or chat_ref)
            rtitle = cdata.get("title") or cdata.get("first_name") or cdata.get("username") or cid
            rtype = cdata.get("type", "group")
            d_type = "channel" if rtype == "channel" else ("group" if "group" in rtype else "user")
            return {
                "id": cid,
                "title": rtitle,
                "username": cdata.get("username"),
                "type": d_type,
                "unread_count": 0,
            }
        except Exception:
            return None

    async def get_bot_dialogs(self, target_chat: Optional[str] = None) -> List[Dict[str, Any]]:
        """
        Discovers chats, groups, and channels for a bot:
        1. Loads all persistent known chats from database.
        2. Queries getUpdates to catch any newly joined groups / chats.
        3. Resolves any explicitly provided target_chat and refreshes titles concurrently via getChat.
        4. Permanently caches discovered dialogs in SQLite so they never disappear.
        """
        from . import db
        cfg = load_config()
        token = cfg.get("bot_token")

        dialogs_by_id: Dict[str, Dict[str, Any]] = {}
        hidden_ids: set = set()
        clean_extra = target_chat.strip() if target_chat else ""

        # 1. Start with persistent known dialogs from SQLite
        try:
            hidden_ids = await db.get_hidden_dialog_ids()
            known = await db.get_known_dialogs()
            for k in known:
                cid = str(k["id"])
                if cid not in dialogs_by_id:
                    dialogs_by_id[cid] = {
                        "id": cid,
                        "title": k["title"],
                        "username": k.get("username"),
                        "type": k.get("type", "group"),
                        "unread_count": 0
                    }
        except Exception as e:
            logger.warning(f"Error loading known dialogs from DB: {e}")

        # 1b. Recover any cached group/channel entities in Telethon's local .session file
        try:
            session_file = SESSIONS_DIR / "telegram_uploader.session"
            if session_file.exists():
                def _read_session_entities():
                    con = sqlite3.connect(f"file:{session_file}?mode=ro", uri=True)
                    try:
                        return con.execute(
                            "SELECT id, username, name FROM entities WHERE id < 0"
                        ).fetchall()
                    finally:
                        con.close()

                sess_rows = await asyncio.to_thread(_read_session_entities)
                for row in sess_rows:
                    cid = str(row[0])
                    if cid in hidden_ids and cid != clean_extra:
                        continue
                    if cid not in dialogs_by_id:
                        uname = row[1]
                        title = row[2] or (f"@{uname}" if uname else cid)
                        dialogs_by_id[cid] = {
                            "id": cid,
                            "title": title,
                            "username": uname,
                            "type": "group",
                            "unread_count": 0,
                        }
        except Exception as e:
            logger.debug(f"Session entity scan skipped: {e}")

        # 2. Check getUpdates for any newly joined chats across all update types (with pagination if >= 100)
        if token:
            try:
                import requests
                allowed_updates = json.dumps([
                    "message",
                    "edited_message",
                    "channel_post",
                    "edited_channel_post",
                    "my_chat_member",
                    "chat_member",
                    "chat_join_request",
                ])
                next_offset = None
                migrated_old_ids: set = set()
                for _page in range(5):
                    params = {"limit": 100, "allowed_updates": allowed_updates}
                    if next_offset is not None:
                        params["offset"] = next_offset
                    res = await asyncio.to_thread(
                        requests.get,
                        f"https://api.telegram.org/bot{token}/getUpdates",
                        params=params,
                        timeout=6,
                    )
                    if not res.ok:
                        break
                    data = res.json().get("result", [])
                    if not data:
                        break
                    max_uid = None
                    for item in data:
                        uid = item.get("update_id")
                        if isinstance(uid, int):
                            max_uid = uid if max_uid is None else max(max_uid, uid)
                        my_member = item.get("my_chat_member")
                        if isinstance(my_member, dict):
                            new_status = (my_member.get("new_chat_member") or {}).get("status", "")
                            if new_status in ("left", "kicked"):
                                continue
                        msg = (
                            my_member
                            or item.get("message")
                            or item.get("edited_message")
                            or item.get("channel_post")
                            or item.get("edited_channel_post")
                            or item.get("chat_member")
                            or item.get("chat_join_request")
                        )
                        if not msg:
                            continue
                        chat = msg.get("chat")
                        if not chat:
                            continue
                        cid = str(chat["id"])
                        mig_to = msg.get("migrate_to_chat_id")
                        mig_from = msg.get("migrate_from_chat_id")
                        title = chat.get("title") or chat.get("username") or chat.get("first_name") or cid
                        if mig_to:
                            new_cid = str(mig_to)
                            migrated_old_ids.add(cid)
                            dialogs_by_id.pop(cid, None)
                            await db.mark_dialog_migrated(cid, new_cid, title=title, d_type="group")
                            cid = new_cid
                        elif mig_from:
                            old_cid = str(mig_from)
                            migrated_old_ids.add(old_cid)
                            dialogs_by_id.pop(old_cid, None)
                            await db.mark_dialog_migrated(old_cid, cid, title=title, d_type="group")
                        if cid in migrated_old_ids or (cid in hidden_ids and cid != clean_extra):
                            continue
                        c_type = chat.get("type", "group")
                        if c_type == "private":
                            continue
                        d_type = "channel" if c_type == "channel" else ("group" if "group" in c_type else "user")
                        dialogs_by_id[cid] = {
                            "id": cid,
                            "title": title,
                            "username": chat.get("username"),
                            "type": d_type,
                            "unread_count": 0
                        }
                        await db.save_known_dialog(cid, title, chat.get("username"), d_type)
                    # Only advance offset if queue hit 100-item cap so Phone app keeps recent updates
                    if len(data) < 100 or max_uid is None:
                        break
                    next_offset = max_uid + 1
            except Exception as e:
                logger.warning(f"Error fetching bot updates: {e}")

        # 3. Resolve explicit target_chat (if given) and refresh live titles concurrently
        if token:
            refs_to_refresh = list(dialogs_by_id.keys())
            if clean_extra and clean_extra not in dialogs_by_id:
                refs_to_refresh.insert(0, clean_extra)

            if refs_to_refresh:
                refreshed = await asyncio.gather(
                    *(self._fetch_bot_chat(token, ref) for ref in refs_to_refresh),
                    return_exceptions=True,
                )
                for item in refreshed:
                    if isinstance(item, dict) and item.get("id"):
                        cid = str(item["id"])
                        if cid in hidden_ids and clean_extra not in (cid, item.get("username"), f"@{item.get('username')}"):
                            continue
                        dialogs_by_id[cid] = item
                        await db.save_known_dialog(
                            cid,
                            item["title"],
                            item.get("username"),
                            item["type"],
                            unhide=(clean_extra in (cid, item.get("username"), f"@{item.get('username')}")),
                        )

            # Follow group -> supergroup migrations so deactivated legacy IDs never break sends or duplicate dropdown
            if self.client and self.client.is_connected():
                basic_ids = []
                for cid in list(dialogs_by_id.keys()):
                    try:
                        n = int(cid)
                        if -1_000_000_000_000 < n < 0:
                            basic_ids.append((cid, abs(n)))
                    except (ValueError, TypeError):
                        pass
                if basic_ids:
                    try:
                        chats_res = await self.client(functions.messages.GetChatsRequest(id=[b[1] for b in basic_ids]))
                        for chat_obj in getattr(chats_res, "chats", []):
                            migrated_to = getattr(chat_obj, "migrated_to", None)
                            if migrated_to and getattr(migrated_to, "channel_id", None):
                                old_cid = f"-{chat_obj.id}"
                                new_cid = f"-100{migrated_to.channel_id}"
                                old_entry = dialogs_by_id.pop(old_cid, None) or {}
                                title = getattr(chat_obj, "title", None) or old_entry.get("title") or new_cid
                                await db.mark_dialog_migrated(old_cid, new_cid, title=title, d_type="group")
                                if new_cid not in hidden_ids and new_cid not in dialogs_by_id:
                                    dialogs_by_id[new_cid] = {
                                        "id": new_cid,
                                        "title": title,
                                        "username": old_entry.get("username"),
                                        "type": "group",
                                        "unread_count": 0,
                                    }
                    except Exception as e:
                        logger.debug(f"Could not check legacy basic group migrations: {e}")

        return list(dialogs_by_id.values())

    async def add_dialog(self, target_chat: str, custom_title: Optional[str] = None) -> Dict[str, Any]:
        """Resolves and saves an explicit chat ID or @username so it stays in the dropdown."""
        from . import db
        clean = target_chat.strip()
        if not clean:
            raise ValueError("Please enter a Chat ID (e.g. -100...) or @username.")

        cfg = load_config()
        token = cfg.get("bot_token")
        resolved: Optional[Dict[str, Any]] = None

        if token:
            resolved = await self._fetch_bot_chat(token, clean)

        if not resolved and self.client and self.client.is_connected():
            try:
                peer = await self.resolve_entity_for_client(self.client, clean)
                ent = await self.client.get_entity(peer)
                cid = str(utils.get_peer_id(ent))
                title = getattr(ent, "title", None) or getattr(ent, "first_name", None) or getattr(ent, "username", None) or cid
                username = getattr(ent, "username", None)
                d_type = "channel" if isinstance(ent, Channel) and getattr(ent, "broadcast", False) else ("group" if isinstance(ent, (Channel, Chat)) else "user")
                resolved = {
                    "id": cid,
                    "title": title,
                    "username": username,
                    "type": d_type,
                    "unread_count": 0,
                }
            except Exception:
                resolved = None

        if not resolved:
            if custom_title and custom_title.strip():
                resolved = {
                    "id": clean,
                    "title": custom_title.strip(),
                    "username": clean.lstrip("@") if clean.startswith("@") else None,
                    "type": "channel" if clean.startswith("@") else "group",
                    "unread_count": 0,
                }
            else:
                raise ValueError(
                    f"Could not resolve '{clean}' on Telegram. Verify the -100... Chat ID or @username, "
                    "add your bot to the group, and send /start in it."
                )

        # If legacy basic group resolved via MTProto migration check, follow migrated_to
        if self.client and self.client.is_connected():
            try:
                peer = await self.resolve_entity_for_client(self.client, resolved["id"])
                ent = await self.client.get_entity(peer)
                cid = str(utils.get_peer_id(ent))
                if cid != str(resolved["id"]):
                    await db.mark_dialog_migrated(str(resolved["id"]), cid, title=resolved["title"], d_type=resolved["type"])
                    resolved["id"] = cid
            except Exception:
                pass

        await db.save_known_dialog(
            str(resolved["id"]),
            custom_title.strip() if custom_title and custom_title.strip() else resolved["title"],
            resolved.get("username"),
            resolved.get("type", "group"),
            unhide=True,
        )
        return resolved

    async def get_dialogs(self, limit: int = 100, target_chat: Optional[str] = None) -> List[Dict[str, Any]]:
        """Retrieves list of chats, channels, groups, and Saved Messages."""
        cfg = load_config()
        if cfg.get("auth_mode") == "bot" and cfg.get("bot_token"):
            return await self.get_bot_dialogs(target_chat=target_chat)

        client = await self.get_client()
        if not client or not await client.is_user_authorized():
            from . import db
            return await db.get_known_dialogs()

        try:
            me = await client.get_me()
            # Telegram restricts messages.getDialogs for bot accounts. Use get_bot_dialogs for bots.
            if getattr(me, "bot", False):
                return await self.get_bot_dialogs(target_chat=target_chat)

            dialog_list = [
                {
                    "id": "me",
                    "title": "Saved Messages (Me)",
                    "username": me.username or "me",
                    "type": "saved",
                    "unread_count": 0
                }
            ]

            from . import db
            hidden_ids = await db.get_hidden_dialog_ids()
            async for dialog in client.iter_dialogs(limit=limit):
                entity = dialog.entity
                d_type = "user"
                if isinstance(entity, Channel):
                    d_type = "channel" if getattr(entity, "broadcast", False) else "group"
                elif isinstance(entity, Chat):
                    d_type = "group"
                elif isinstance(entity, User):
                    d_type = "user"

                if entity.id == me.id:
                    continue
                peer_cid = str(utils.get_peer_id(entity))
                if str(entity.id) in hidden_ids or peer_cid in hidden_ids:
                    continue

                username = getattr(entity, "username", None)
                dialog_list.append({
                    "id": str(entity.id),
                    "title": dialog.name or (f"@{username}" if username else str(entity.id)),
                    "username": username,
                    "type": d_type,
                    "unread_count": dialog.unread_count
                })
            return dialog_list
        except Exception as e:
            logger.error(f"Failed to fetch dialogs: {e}")
            from . import db
            return await db.get_known_dialogs()

    async def resolve_migrated_peer(self, client: TelegramClient, entity: Any, raw_target: Any = None) -> Any:
        """If entity refers to a legacy basic group upgraded to a supergroup, returns its InputPeerChannel."""
        is_legacy_group = isinstance(entity, InputPeerChat)
        if not is_legacy_group and raw_target is not None:
            try:
                int_id = int(str(raw_target).strip())
                is_legacy_group = -1_000_000_000_000 < int_id < 0
            except (ValueError, TypeError):
                pass
        if not is_legacy_group or not hasattr(client, "get_entity"):
            return entity

        try:
            full_ent = await client.get_entity(entity)
            migrated_to = getattr(full_ent, "migrated_to", None)
            if migrated_to and getattr(migrated_to, "channel_id", None):
                old_id = f"-{abs(getattr(full_ent, 'id', 0) or abs(int(str(raw_target))))}"
                new_id = f"-100{migrated_to.channel_id}"
                title = getattr(full_ent, "title", None)
                logger.info(f"Group {old_id} migrated to supergroup {new_id}; resolving to InputPeerChannel.")
                try:
                    from . import db
                    await db.mark_dialog_migrated(old_id, new_id, title=title, d_type="group")
                except Exception:
                    pass
                return InputPeerChannel(
                    channel_id=migrated_to.channel_id,
                    access_hash=migrated_to.access_hash,
                )
        except Exception as e:
            logger.debug(f"Migration check skipped for {raw_target or entity}: {e}")
        return entity

    async def resolve_entity_for_client(self, client: TelegramClient, target: Any) -> Any:
        """Resolves target chat ID, @username, or group title cleanly and follows supergroup migrations."""
        if not target:
            raise ValueError("Target destination chat is required.")

        target_str = str(target).strip()

        if target_str in ("me", "self", "Saved Messages"):
            return await client.get_input_entity("me")

        # 1. Direct integer ID (-100... supergroups/channels or negative basic groups or positive user IDs)
        try:
            int_id = int(target_str)
            try:
                ent = await client.get_input_entity(int_id)
            except ValueError:
                if hasattr(client, "get_entity"):
                    ent = await client.get_input_entity(await client.get_entity(int_id))
                else:
                    raise
            return await self.resolve_migrated_peer(client, ent, raw_target=int_id)
        except (ValueError, TypeError):
            pass

        # 2. Direct @username or link
        if target_str.startswith("@") or (" " not in target_str and target_str.isalnum()):
            try:
                ent = await client.get_input_entity(target_str)
                return await self.resolve_migrated_peer(client, ent, raw_target=target_str)
            except Exception:
                pass

        # 3. Match against known dialogs / groups by title or @username
        try:
            dialogs = await self.get_dialogs()
            norm_target = "".join(c for c in target_str.lower() if c.isalnum())
            for d in dialogs:
                d_title = d.get("title", "")
                d_user = d.get("username") or ""
                norm_title = "".join(c for c in d_title.lower() if c.isalnum())
                exact_user = d_user and d_user.lower() == target_str.lstrip("@").lower()
                if exact_user or (norm_target and norm_title and (norm_target in norm_title or norm_title in norm_target)):
                    resolved_id = int(d["id"])
                    ent = await client.get_input_entity(resolved_id)
                    return await self.resolve_migrated_peer(client, ent, raw_target=resolved_id)
        except Exception as e:
            logger.warning(f"Dialog title matching failed for '{target_str}': {e}")

        # 4. Final fallback
        try:
            ent = await client.get_input_entity(target_str)
            return await self.resolve_migrated_peer(client, ent, raw_target=target_str)
        except Exception as e:
            me = await client.get_me() if hasattr(client, "get_me") else None
            bot_hint = f" or add @{me.username} to the group and send /start so it can discover it" if me and getattr(me, "bot", False) else ""
            raise ValueError(
                f"Could not find Telegram chat '{target}'. If this is a private group or channel, "
                f"please use its numerical Chat ID (e.g. -100...){bot_hint}."
            ) from e

    async def resolve_target(self, target: Any) -> Any:
        """Resolves target chat string, int, or username to a valid input entity."""
        client = await self.get_client()
        if not client:
            raise RuntimeError("Telegram client not available.")
        return await self.resolve_entity_for_client(client, target)

    async def scan_group_media(self, target: Any, limit: int = 500) -> Dict[str, Any]:
        """
        Scans a Telegram group or channel for media files (documents, videos, audio, photos)
        to identify existing files and detect internal duplicates.
        """
        client = await self.get_client()
        if not client or not await client.is_user_authorized():
            raise RuntimeError("Telegram client not connected.")

        entity = await self.resolve_target(target)
        me = await client.get_me()

        media_items = []
        error_notice = None

        try:
            async for msg in client.iter_messages(entity, limit=limit):
                if not msg.media:
                    continue

                file_name = None
                file_size = 0
                mime_type = None
                media_type = "unknown"

                if msg.file:
                    file_name = msg.file.name
                    file_size = msg.file.size or 0
                    mime_type = msg.file.mime_type
                    if msg.video:
                        media_type = "video"
                    elif msg.audio or msg.voice:
                        media_type = "audio"
                    elif msg.photo:
                        media_type = "photo"
                    elif msg.document:
                        media_type = "document"

                if not file_name and msg.photo:
                    media_type = "photo"
                    file_name = f"photo_{msg.id}.jpg"
                    if hasattr(msg.photo, "sizes") and msg.photo.sizes:
                        file_size = getattr(msg.photo.sizes[-1], "size", 0)

                if file_name or file_size > 0:
                    media_items.append({
                        "message_id": msg.id,
                        "date": msg.date.isoformat() if msg.date else None,
                        "file_name": file_name,
                        "file_size": file_size,
                        "media_type": media_type,
                        "mime_type": mime_type,
                        "caption": msg.text or "",
                        "sender_id": msg.sender_id,
                        "is_by_me": msg.sender_id == me.id
                    })
        except Exception as e:
            logger.warning(f"Could not fetch full group messages directly via MTProto: {e}")
            error_notice = str(e)

        return {
            "media_items": media_items,
            "error_notice": error_notice
        }

    async def sync_with_cloud(self, channel_id: Optional[str] = None) -> Dict[str, Any]:
        """Syncs dialogs, hidden IDs, migrations, and completed files via a private Telegram channel's pinned gzip JSON."""
        import requests
        from . import db

        async with self._cloud_sync_lock:
            cfg = load_config()
            token = (cfg.get("bot_token") or "").strip()
            target = (channel_id if channel_id is not None else (cfg.get("sync_channel_id") or "")).strip()
            if not token:
                raise ValueError("Bot Token is required for Private Telegram Cloud Sync.")
            if not target:
                raise ValueError("Sync Channel/Group ID is not configured.")

            def _get_chat(cid: str) -> Dict[str, Any]:
                res = requests.get(
                    f"https://api.telegram.org/bot{token}/getChat",
                    params={"chat_id": cid},
                    timeout=8,
                )
                return res.json()

            chat_payload = await asyncio.to_thread(_get_chat, target)
            if not chat_payload.get("ok"):
                mig_id = (chat_payload.get("parameters") or {}).get("migrate_to_chat_id")
                if mig_id:
                    chat_payload = await asyncio.to_thread(_get_chat, str(mig_id))
            if not chat_payload.get("ok"):
                desc = chat_payload.get("description") or f"Could not access Sync Channel '{target}'"
                raise ValueError(f"Telegram Cloud Sync error: {desc}")

            chat_obj = chat_payload.get("result") or {}
            resolved_chat_id = str(chat_obj.get("id") or target)
            channel_title = chat_obj.get("title") or chat_obj.get("username") or resolved_chat_id

            remote_payload: Optional[Dict[str, Any]] = None
            pinned = chat_obj.get("pinned_message") or {}
            doc = pinned.get("document") or {}
            doc_name = str(doc.get("file_name") or "")
            doc_file_id = str(doc.get("file_id") or "")
            if doc_file_id and (doc_name.startswith("telegram_uploader_sync") or doc_name.endswith(".json.gz")):
                def _download_sync_file(file_id: str) -> Dict[str, Any]:
                    gf = requests.get(
                        f"https://api.telegram.org/bot{token}/getFile",
                        params={"file_id": file_id},
                        timeout=8,
                    )
                    gf_json = gf.json()
                    if not gf_json.get("ok") or not (gf_json.get("result") or {}).get("file_path"):
                        raise ValueError(gf_json.get("description") or "Failed to locate pinned sync file on Telegram")
                    fpath = gf_json["result"]["file_path"]
                    dl = requests.get(
                        f"https://api.telegram.org/file/bot{token}/{fpath}",
                        timeout=15,
                    )
                    if not dl.ok:
                        raise ValueError(f"Failed to download pinned sync file: HTTP {dl.status_code}")
                    raw_json = gzip.decompress(dl.content).decode("utf-8")
                    parsed = json.loads(raw_json)
                    if not isinstance(parsed, dict):
                        raise ValueError("Pinned sync file JSON root must be an object")
                    return parsed

                remote_payload = await asyncio.to_thread(_download_sync_file, doc_file_id)

            local_payload = await db.get_cloud_sync_snapshot()
            merged, needs_upload = merge_cloud_sync_payloads(local_payload, remote_payload)
            await db.apply_cloud_sync_snapshot(merged)

            uploaded = False
            if needs_upload:
                gz_bytes = gzip.compress(
                    json.dumps(merged, separators=(",", ":"), ensure_ascii=False).encode("utf-8")
                )

                def _upload_and_pin() -> int:
                    send_res = requests.post(
                        f"https://api.telegram.org/bot{token}/sendDocument",
                        data={
                            "chat_id": resolved_chat_id,
                            "disable_notification": "true",
                            "caption": "Telegram Uploader Cloud Sync Index (auto-managed)",
                        },
                        files={
                            "document": (CLOUD_SYNC_FILENAME, gz_bytes, "application/gzip")
                        },
                        timeout=20,
                    )
                    send_json = send_res.json()
                    if not send_json.get("ok"):
                        desc = send_json.get("description") or f"HTTP {send_res.status_code}"
                        raise ValueError(f"Could not post sync index to channel: {desc}")
                    msg_id = int((send_json.get("result") or {}).get("message_id"))
                    pin_res = requests.post(
                        f"https://api.telegram.org/bot{token}/pinChatMessage",
                        json={
                            "chat_id": resolved_chat_id,
                            "message_id": msg_id,
                            "disable_notification": True,
                        },
                        timeout=10,
                    )
                    pin_json = pin_res.json()
                    if not pin_json.get("ok"):
                        desc = pin_json.get("description") or f"HTTP {pin_res.status_code}"
                        raise ValueError(
                            f"Posted sync index, but failed to pin message (ensure bot has Pin Messages admin permission): {desc}"
                        )
                    return msg_id

                await asyncio.to_thread(_upload_and_pin)
                uploaded = True

            dialogs_out = merged["dialogs"]
            files_out = merged["completed_files"]
            split_sets_out = merged.get("split_sets") or []
            migrations_out = merged["migrations"]
            hidden_out = merged["hidden_dialogs"]
            action_word = "Updated & pinned cloud sync" if uploaded else "Cloud sync already up to date"
            return {
                "success": True,
                "channel_id": resolved_chat_id,
                "channel_title": channel_title,
                "uploaded": uploaded,
                "dialogs": dialogs_out,
                "dialogs_count": len(dialogs_out),
                "hidden_count": len(hidden_out),
                "migrations_count": len(migrations_out),
                "completed_files_count": len(files_out),
                "split_sets_count": len(split_sets_out),
                "message": f"{action_word} ({len(dialogs_out)} group(s), {len(files_out)} file record(s), {len(split_sets_out)} split set(s))",
            }


CLOUD_SYNC_FILENAME = "telegram_uploader_sync.json.gz"


def _sync_ts_ms(value: Any, fallback_ms: int = 0) -> int:
    if value is None or value == "":
        return fallback_ms
    try:
        num = float(value)
    except (TypeError, ValueError):
        return fallback_ms
    if num <= 0:
        return fallback_ms
    return int(round(num * 1000)) if num < 1_000_000_000_000 else int(round(num))


def _resolve_migration_target(cid: str, mig_map: Dict[str, str]) -> str:
    cur = cid
    seen = set()
    while cur in mig_map and cur not in seen:
        seen.add(cur)
        cur = mig_map[cur]
    return cur


def _canonical_sync_signature(payload: Optional[Dict[str, Any]]) -> Tuple:
    if not isinstance(payload, dict):
        return ()
    dialogs = tuple(sorted(
        (
            str(d.get("id") or "").strip(),
            str(d.get("title") or "").strip(),
            str(d.get("username") or "").strip(),
            str(d.get("type") or "group").strip(),
        )
        for d in (payload.get("dialogs") or [])
        if str(d.get("id") or "").strip()
    ))
    hidden = tuple(sorted(
        str(h.get("id") or "").strip()
        for h in (payload.get("hidden_dialogs") or [])
        if str(h.get("id") or "").strip()
    ))
    migrations = tuple(sorted(
        (
            str(m.get("old_id") or "").strip(),
            str(m.get("new_id") or "").strip(),
        )
        for m in (payload.get("migrations") or [])
        if str(m.get("old_id") or "").strip() and str(m.get("new_id") or "").strip()
    ))
    files = tuple(sorted(
        (
            str(f.get("target_chat") or "").strip(),
            str(f.get("file_name") or "").strip().lower(),
            int(f.get("file_size") or 0),
            int(f["original_file_size"]) if f.get("original_file_size") is not None else -1,
            int(f["message_id"]) if f.get("message_id") is not None else -1,
        )
        for f in (payload.get("completed_files") or [])
        if str(f.get("target_chat") or "").strip() and str(f.get("file_name") or "").strip()
    ))
    split_sets = tuple(sorted(
        (
            str(s.get("target_chat") or "").strip(),
            str(s.get("parent_sha256") or "").strip().lower(),
            str(s.get("source_name") or "").strip().lower(),
            int(s.get("source_size") or 0),
            int(s.get("total_parts") or 0),
            int(s["first_message_id"]) if s.get("first_message_id") is not None else -1,
        )
        for s in (payload.get("split_sets") or [])
        if str(s.get("target_chat") or "").strip() and str(s.get("parent_sha256") or "").strip()
    ))
    return (dialogs, hidden, migrations, files, split_sets)


def merge_cloud_sync_payloads(
    local_payload: Dict[str, Any],
    remote_payload: Optional[Dict[str, Any]],
) -> Tuple[Dict[str, Any], bool]:
    """Merges local and remote cloud sync snapshots without secrets or stale overwrites."""
    now_ms = int(time.time() * 1000)
    remote_missing = remote_payload is None
    sources = [p for p in (remote_payload, local_payload) if isinstance(p, dict)]

    # 1. Merge migrations
    mig_records: Dict[str, Dict[str, Any]] = {}
    for src in sources:
        for m in src.get("migrations") or []:
            old_id = str(m.get("old_id") or "").strip()
            new_id = str(m.get("new_id") or "").strip()
            if not old_id or not new_id or old_id == new_id:
                continue
            ts = _sync_ts_ms(m.get("updated_at"), 0)
            title = str(m.get("title") or new_id).strip() or new_id
            prev = mig_records.get(old_id)
            if not prev or ts > prev["updated_at"]:
                best_title = title if (title != new_id or not prev) else prev["title"]
                mig_records[old_id] = {
                    "old_id": old_id,
                    "new_id": new_id,
                    "title": best_title,
                    "updated_at": ts,
                }
            elif prev and prev["title"] == new_id and title != new_id:
                prev["title"] = title

    mig_map = {k: v["new_id"] for k, v in mig_records.items()}
    for old_id, rec in mig_records.items():
        rec["new_id"] = _resolve_migration_target(rec["new_id"], mig_map)
    mig_map = {k: v["new_id"] for k, v in mig_records.items()}

    # 2. Merge active dialogs and hidden dialogs by timestamp
    active_by_id: Dict[str, Dict[str, Any]] = {}
    hidden_by_id: Dict[str, Dict[str, Any]] = {}

    for src in sources:
        for d in src.get("dialogs") or []:
            raw_id = str(d.get("id") or "").strip()
            if not raw_id:
                continue
            cid = _resolve_migration_target(raw_id, mig_map)
            ts = _sync_ts_ms(d.get("updated_at"), 0)
            title = str(d.get("title") or cid).strip() or cid
            username = d.get("username") or None
            d_type = str(d.get("type") or "group").strip() or "group"
            prev = active_by_id.get(cid)
            if not prev:
                active_by_id[cid] = {
                    "id": cid,
                    "title": title,
                    "username": username,
                    "type": d_type,
                    "updated_at": ts,
                }
            else:
                if ts > prev["updated_at"]:
                    best_title = title if (title != cid or prev["title"] == cid) else prev["title"]
                    active_by_id[cid] = {
                        "id": cid,
                        "title": best_title,
                        "username": username or prev["username"],
                        "type": d_type or prev["type"],
                        "updated_at": ts,
                    }
                else:
                    if prev["title"] == cid and title != cid:
                        prev["title"] = title
                    if not prev["username"] and username:
                        prev["username"] = username

        for h in src.get("hidden_dialogs") or []:
            raw_id = str(h.get("id") or "").strip()
            if not raw_id:
                continue
            cid = _resolve_migration_target(raw_id, mig_map)
            ts = _sync_ts_ms(h.get("updated_at"), 0)
            prev = hidden_by_id.get(cid)
            if not prev or ts > prev["updated_at"]:
                hidden_by_id[cid] = {"id": cid, "updated_at": ts}

    merged_dialogs: List[Dict[str, Any]] = []
    merged_hidden: List[Dict[str, Any]] = []
    for cid in sorted(set(active_by_id.keys()) | set(hidden_by_id.keys())):
        h_rec = hidden_by_id.get(cid)
        a_rec = active_by_id.get(cid)
        if h_rec and (not a_rec or h_rec["updated_at"] >= a_rec["updated_at"]):
            merged_hidden.append(h_rec)
        elif a_rec:
            merged_dialogs.append(a_rec)

    # 3. Merge completed file signatures (explicit secret-free allowlist)
    files_by_key: Dict[Tuple[str, str, int], Dict[str, Any]] = {}
    for src in sources:
        for f in src.get("completed_files") or []:
            fname = str(f.get("file_name") or "").strip()
            raw_chat = str(f.get("target_chat") or "").strip()
            if not fname or not raw_chat:
                continue
            tchat = _resolve_migration_target(raw_chat, mig_map)
            fsize = int(f.get("file_size") or 0)
            orig = f.get("original_file_size")
            orig_val = int(orig) if orig is not None else None
            msg_id = f.get("message_id")
            msg_val = int(msg_id) if msg_id is not None else None
            comp_at = f.get("completed_at")
            comp_str = str(comp_at) if comp_at is not None else None

            key = (tchat, fname.lower(), fsize)
            prev = files_by_key.get(key)
            if not prev:
                files_by_key[key] = {
                    "file_name": fname,
                    "file_size": fsize,
                    "original_file_size": orig_val,
                    "target_chat": tchat,
                    "message_id": msg_val,
                    "completed_at": comp_str,
                }
            else:
                if prev["original_file_size"] is None and orig_val is not None:
                    prev["original_file_size"] = orig_val
                if prev["message_id"] is None and msg_val is not None:
                    prev["message_id"] = msg_val
                if comp_str and (not prev["completed_at"] or comp_str > prev["completed_at"]):
                    prev["completed_at"] = comp_str

    # 4. Merge parent_sha256 completed split sets (backward-compatible optional list)
    split_sets_by_key: Dict[Tuple[str, str], Dict[str, Any]] = {}
    for src in sources:
        for s in src.get("split_sets") or []:
            raw_chat = str(s.get("target_chat") or "").strip()
            phash = str(s.get("parent_sha256") or "").strip().lower()
            sname = str(s.get("source_name") or "").strip()
            if not raw_chat or not phash or not sname:
                continue
            tchat = _resolve_migration_target(raw_chat, mig_map)
            ssize = int(s.get("source_size") or 0)
            tparts = int(s.get("total_parts") or 0)
            fmsg = s.get("first_message_id")
            fmsg_val = int(fmsg) if fmsg is not None else None
            comp_ms = _sync_ts_ms(s.get("completed_at"), 0)
            key = (tchat, phash)
            prev = split_sets_by_key.get(key)
            if not prev:
                split_sets_by_key[key] = {
                    "target_chat": tchat,
                    "parent_sha256": phash,
                    "source_name": sname,
                    "source_size": ssize,
                    "total_parts": tparts,
                    "first_message_id": fmsg_val,
                    "completed_at": comp_ms,
                }
            else:
                prev["source_size"] = max(prev["source_size"], ssize)
                prev["total_parts"] = max(prev["total_parts"], tparts)
                if prev["first_message_id"] is None and fmsg_val is not None:
                    prev["first_message_id"] = fmsg_val
                prev["completed_at"] = max(prev["completed_at"], comp_ms)

    merged_dialogs.sort(key=lambda d: (-int(d.get("updated_at") or 0), d["id"]))
    merged_hidden.sort(key=lambda h: h["id"])
    merged_migrations = sorted(mig_records.values(), key=lambda m: m["old_id"])
    merged_files = sorted(
        files_by_key.values(),
        key=lambda f: (str(f.get("completed_at") or ""), f["target_chat"], f["file_name"].lower(), f["file_size"]),
        reverse=True,
    )
    merged_split_sets = sorted(
        split_sets_by_key.values(),
        key=lambda s: (int(s.get("completed_at") or 0), s["target_chat"], s["parent_sha256"]),
        reverse=True,
    )

    merged = {
        "version": 1,
        "updated_at": now_ms,
        "dialogs": merged_dialogs,
        "hidden_dialogs": merged_hidden,
        "migrations": merged_migrations,
        "completed_files": merged_files,
        "split_sets": merged_split_sets,
    }
    needs_upload = remote_missing or (_canonical_sync_signature(merged) != _canonical_sync_signature(remote_payload))
    return merged, needs_upload


telegram_manager = TelegramManager()
