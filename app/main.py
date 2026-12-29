import os
import sys
import shutil
import asyncio
import logging
import subprocess
from pathlib import Path
from contextlib import asynccontextmanager
from typing import Optional, List, Dict, Any, Tuple

from fastapi import (
    FastAPI, UploadFile, File, Form, HTTPException,
    WebSocket, WebSocketDisconnect, Query, BackgroundTasks, Request
)
from fastapi.staticfiles import StaticFiles
from fastapi.responses import FileResponse, JSONResponse
from pydantic import BaseModel
from telethon import helpers

from .config import UPLOADS_DIR, THUMBS_DIR, DATA_DIR, DB_DIR, SESSIONS_DIR, CONFIG_FILE, load_config, save_config, BASE_DIR
from . import db, reports, notifications
from .rate_limiter import rate_limiter
from .telegram_client import telegram_manager
from .queue_manager import queue_manager

logging.basicConfig(level=logging.INFO)
logger = logging.getLogger("api")

def _start_mdns_advertisement(port: int) -> Optional[subprocess.Popen]:
    """Advertises this desktop server via macOS Bonjour (_telegramuploader._tcp) for zero-config mobile sync."""
    if sys.platform != "darwin" or os.getenv("TELEGRAM_UPLOADER_DISABLE_MDNS") == "1" or "unittest" in sys.modules:
        return None
    dns_sd = shutil.which("dns-sd") or ("/usr/bin/dns-sd" if os.path.exists("/usr/bin/dns-sd") else None)
    if not dns_sd:
        return None
    try:
        return subprocess.Popen(
            [dns_sd, "-R", "Telegram Uploader", "_telegramuploader._tcp", "local", str(port)],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )
    except Exception as e:
        logger.debug(f"Could not start mDNS advertisement: {e}")
        return None

@asynccontextmanager
async def lifespan(app: FastAPI):
    # Startup
    await db.init_db()
    try:
        await telegram_manager.initialize()
    except Exception as e:
        logger.warning(f"Initial Telegram connection failed: {e}")
    await queue_manager.start()
    cfg = load_config()
    mdns_proc = _start_mdns_advertisement(int(cfg.get("port", 8080)))
    yield
    # Shutdown
    if mdns_proc:
        try:
            mdns_proc.terminate()
            mdns_proc.wait(timeout=2)
        except Exception:
            try:
                mdns_proc.kill()
            except Exception:
                pass
    await queue_manager.stop()
    await db.checkpoint_db()
    if telegram_manager.client:
        try:
            await telegram_manager.client.disconnect()
        except Exception:
            pass

app = FastAPI(title="Telegram Resumable Media Uploader", lifespan=lifespan)

@app.middleware("http")
async def _no_cache_static_assets(request, call_next):
    response = await call_next(request)
    if request.url.path.startswith("/static/"):
        response.headers["Cache-Control"] = "no-cache, no-store, must-revalidate"
        response.headers["Pragma"] = "no-cache"
    return response

# Static files directory
STATIC_DIR = Path(__file__).parent / "static"
app.mount("/static", StaticFiles(directory=str(STATIC_DIR)), name="static")

@app.get("/")
async def root():
    return FileResponse(
        STATIC_DIR / "index.html",
        headers={"Cache-Control": "no-cache, no-store, must-revalidate", "Pragma": "no-cache"}
    )

@app.api_route("/download/app.apk", methods=["GET", "HEAD"])
async def download_apk():
    apk_path = BASE_DIR / "telegram-uploader.apk"
    if not apk_path.exists():
        raise HTTPException(status_code=404, detail="APK not found")
    return FileResponse(
        path=str(apk_path),
        filename="TelegramUploader.apk",
        media_type="application/vnd.android.package-archive"
    )

# Schemas
class BotLoginRequest(BaseModel):
    bot_token: str
    api_id: Optional[int] = None
    api_hash: Optional[str] = None

class PhoneSendCodeRequest(BaseModel):
    api_id: int
    api_hash: str
    phone: str

class PhoneVerifyCodeRequest(BaseModel):
    code: str
    password: Optional[str] = None

import re

class LocalFileUploadRequest(BaseModel):
    file_path: str
    target_chat: str
    chat_title: Optional[str] = None
    caption: Optional[str] = None
    media_type: str = "auto"
    force_document: bool = False
    recursive: bool = False
    skip_duplicates: bool = False
    auto_split: Optional[bool] = None
    split_size_mb: Optional[int] = None
    split_mode: str = "auto"
    sort_order: str = "selected"

class ScanFolderRequest(BaseModel):
    folder_path: str
    recursive: bool = False
    sort_order: str = "selected"

class SettingsUpdateRequest(BaseModel):
    chunk_size_kb: Optional[int] = None
    max_concurrent_chunks: Optional[int] = None
    parallel_mtproto_sockets: Optional[int] = None
    max_simultaneous_files: Optional[int] = None
    max_global_rpcs: Optional[int] = None
    speed_limit_mbps: Optional[float] = None
    strict_delivery_order: Optional[bool] = None
    include_filename_in_caption: Optional[bool] = None
    default_target_chat: Optional[str] = None
    default_chat_title: Optional[str] = None
    max_retries: Optional[int] = None
    retry_base_delay: Optional[float] = None
    retry_max_delay: Optional[float] = None
    auto_delete_local_on_finish: Optional[bool] = None
    auto_clear_task_cache: Optional[bool] = None
    auto_split_large_files: Optional[bool] = None
    split_size_mb: Optional[int] = None
    sync_channel_id: Optional[str] = None
    notify_chat_id: Optional[str] = None
    notify_on_file_done: Optional[bool] = None
    notify_on_session_done: Optional[bool] = None
    notify_on_cache_cleared: Optional[bool] = None
    notify_on_error: Optional[bool] = None

class StorageClearRequest(BaseModel):
    category: str

class TelegramNotifyTestRequest(BaseModel):
    chat_id: Optional[str] = None

class CloudSyncRequest(BaseModel):
    sync_channel_id: Optional[str] = None

class QosUpdateRequest(BaseModel):
    speed_limit_mbps: float = 0.0

class DestinationPrefRequest(BaseModel):
    target_chat: str = ""
    chat_title: str = ""

class ReportExportRequest(BaseModel):
    session_id: Optional[str] = None

class JoinLocalRequest(BaseModel):
    parts_dir: str = ""
    part_paths: Optional[List[str]] = None
    output_path: Optional[str] = None
    restore_info_path: Optional[str] = None

class TelegramDownloadJoinRequest(BaseModel):
    target_chat: str
    base_name: str
    output_dir: str = ""
    limit: int = 500

class CheckDuplicatesRequest(BaseModel):
    target_chat: str
    files: Optional[List[Dict[str, Any]]] = None

class DeleteGroupMessageRequest(BaseModel):
    target_chat: str
    message_ids: List[int]

class UpgradeStreamableRequest(BaseModel):
    target_chat: str = ""
    limit: Optional[int] = 0
    task_id: Optional[int] = None
    delete_old: bool = True

class ClearCacheRequest(BaseModel):
    include_thumbs: bool = True

class AddDialogRequest(BaseModel):
    target_chat: str
    title: Optional[str] = None

class DialogSyncItem(BaseModel):
    id: str
    title: Optional[str] = None
    username: Optional[str] = None
    type: Optional[str] = "group"

class SplitSetSyncItem(BaseModel):
    target_chat: str
    parent_sha256: str
    source_name: str
    source_size: int = 0
    total_parts: int = 0
    first_message_id: Optional[int] = None
    completed_at: Optional[int] = 0

class SyncDialogsRequest(BaseModel):
    dialogs: List[DialogSyncItem] = []
    split_sets: List[SplitSetSyncItem] = []

_FASTSTART_VIDEO_EXTS = (".mp4", ".mov", ".m4v")

def _is_faststart_size_equivalent(file_name: str, size_a: int, size_b: int) -> bool:
    """Checks if two same-named video files differ only by faststart header/moov remuxing (<=2% or <=512KB)."""
    if size_a <= 0 or size_b <= 0:
        return False
    if size_a == size_b:
        return True
    if not file_name.strip().lower().endswith(_FASTSTART_VIDEO_EXTS):
        return False
    tolerance = max(512 * 1024, int(max(size_a, size_b) * 0.02))
    return abs(size_a - size_b) <= tolerance

def _classify_file_against_known(fname: str, fsize: int, known_files: List[Dict[str, Any]]) -> Dict[str, Any]:
    """Shared duplicate classifier matching exact size, original pre-faststart size, and faststart variance."""
    norm_name = fname.strip().lower()

    # 1. Exact byte match against stored file_size or pre-faststart original_file_size
    exact_match = next(
        (
            k for k in known_files
            if k["file_name"].strip().lower() == norm_name
            and (
                int(k.get("file_size") or 0) == fsize
                or (int(k.get("original_file_size") or 0) > 0 and int(k.get("original_file_size") or 0) == fsize)
            )
        ),
        None,
    )
    if exact_match:
        return {
            "status": "exact_duplicate",
            "matched_with": exact_match,
            "reason": f"Already in group (Message #{exact_match.get('message_id') or 'DB'})",
        }

    # 2. Faststart container-remux match (e.g. .MOV/.MP4 uploaded earlier via browser faststart)
    faststart_match = next(
        (
            k for k in known_files
            if k["file_name"].strip().lower() == norm_name
            and _is_faststart_size_equivalent(norm_name, fsize, int(k.get("file_size") or 0))
        ),
        None,
    )
    if faststart_match:
        return {
            "status": "exact_duplicate",
            "matched_with": faststart_match,
            "reason": f"Already in group (Message #{faststart_match.get('message_id') or 'DB'}, faststart-matched)",
        }

    # 3. Same filename with substantially different size
    name_match = next(
        (k for k in known_files if k["file_name"].strip().lower() == norm_name),
        None,
    )
    if name_match:
        return {
            "status": "same_name_diff_size",
            "matched_with": name_match,
            "reason": f"Same filename exists in Message #{name_match.get('message_id') or 'DB'}, but size differs",
        }

    # 4. Same exact byte size (>100KB) under a different filename
    size_match = next(
        (
            k for k in known_files
            if fsize > 1024 * 100
            and (
                int(k.get("file_size") or 0) == fsize
                or (int(k.get("original_file_size") or 0) > 0 and int(k.get("original_file_size") or 0) == fsize)
            )
            and k["file_name"].strip().lower() != norm_name
        ),
        None,
    )
    if size_match:
        return {
            "status": "same_size_diff_name",
            "matched_with": size_match,
            "reason": f"Same file size as '{size_match['file_name']}' in Message #{size_match.get('message_id') or 'DB'}",
        }

    return {
        "status": "unique",
        "matched_with": None,
        "reason": "New file, not found in group",
    }

def _scan_cache_directory(directory: Path, protected_paths: set) -> Dict[str, Any]:
    """Scans a staging/cache directory separating safe-to-delete vs protected active files."""
    reclaimable = []
    protected = []
    reclaimable_bytes = 0
    protected_bytes = 0

    if not directory.exists():
        return {
            "reclaimable": reclaimable,
            "protected": protected,
            "reclaimable_bytes": 0,
            "protected_bytes": 0,
        }

    base_resolved = directory.resolve()
    for item in directory.rglob("*"):
        if not item.is_file():
            continue
        try:
            resolved = str(item.resolve())
            size = item.stat().st_size
        except OSError:
            continue
        if not resolved.startswith(str(base_resolved)):
            continue
        if resolved in protected_paths:
            protected.append(resolved)
            protected_bytes += size
        else:
            reclaimable.append(item)
            reclaimable_bytes += size

    return {
        "reclaimable": reclaimable,
        "protected": protected,
        "reclaimable_bytes": reclaimable_bytes,
        "protected_bytes": protected_bytes,
    }

def _load_creator_profile() -> Dict[str, str]:
    """Loads developer attribution from ~/.gemini/config/releaseguard_profile.json safely."""
    import json
    profile_path = Path.home() / ".gemini" / "config" / "releaseguard_profile.json"
    fallback = {"display_name": "Amol Vasant Bharambe", "handle": "amolvbharambe"}
    try:
        if profile_path.exists():
            data = json.loads(profile_path.read_text(encoding="utf-8"))
            name = str(data.get("displayName") or fallback["display_name"]).strip()
            handle = str(data.get("handle") or fallback["handle"]).strip()
            return {"display_name": name, "handle": handle}
    except Exception:
        pass
    return fallback

# Routes
@app.get("/api/status")
async def get_status():
    auth_status = await telegram_manager.get_status()
    stats = await db.get_dashboard_stats()
    unread_notifs = await db.count_unread_notifications()
    cfg = load_config()
    return {
        "auth": auth_status,
        "stats": stats,
        "queue_paused": queue_manager.is_queue_paused,
        "unread_notifications": unread_notifs,
        "app_version": "1.10.0",
        "app_build": 17,
        "held_task_ids": sorted(queue_manager.get_held_task_ids()),
        "creator": _load_creator_profile(),
        "config": {
            "api_id": bool(cfg.get("api_id")),
            "auth_mode": cfg.get("auth_mode", "bot"),
            "chunk_size_kb": cfg.get("chunk_size_kb", 512),
            "max_concurrent_chunks": max(1, min(24, int(cfg.get("max_concurrent_chunks", 6)))),
            "parallel_mtproto_sockets": max(1, min(8, int(cfg.get("parallel_mtproto_sockets", 3)))),
            "max_simultaneous_files": max(1, min(4, int(cfg.get("max_simultaneous_files", 1)))),
            "max_global_rpcs": rate_limiter.get_max_global_rpcs(),
            "speed_limit_mbps": rate_limiter.get_limit_mbps() if rate_limiter.get_limit_mbps() > 0 else float(cfg.get("speed_limit_mbps", 0.0)),
            "strict_delivery_order": bool(cfg.get("strict_delivery_order", True)),
            "include_filename_in_caption": bool(cfg.get("include_filename_in_caption", True)),
            "default_target_chat": cfg.get("default_target_chat", ""),
            "default_chat_title": cfg.get("default_chat_title", ""),
            "max_retries": cfg.get("max_retries", 10),
            "queue_paused": queue_manager.is_queue_paused,
            "auto_delete_local_on_finish": cfg.get("auto_delete_local_on_finish", False),
            "auto_clear_task_cache": bool(cfg.get("auto_clear_task_cache", True)),
            "auto_split_large_files": cfg.get("auto_split_large_files", True),
            "split_size_mb": int(cfg.get("split_size_mb", 1900)),
            "sync_channel_id": cfg.get("sync_channel_id", ""),
            "notify_chat_id": cfg.get("notify_chat_id", ""),
            "notify_on_file_done": bool(cfg.get("notify_on_file_done", False)),
            "notify_on_session_done": bool(cfg.get("notify_on_session_done", True)),
            "notify_on_cache_cleared": bool(cfg.get("notify_on_cache_cleared", True)),
            "notify_on_error": bool(cfg.get("notify_on_error", True)),
        }
    }

async def _maybe_auto_cloud_sync(background: bool = False) -> Optional[Dict[str, Any]]:
    cfg = load_config()
    if not (cfg.get("sync_channel_id") or "").strip() or not (cfg.get("bot_token") or "").strip():
        return None
    async def _run():
        try:
            return await telegram_manager.sync_with_cloud()
        except Exception as e:
            logger.debug(f"Auto cloud sync skipped: {e}")
            return None
    if background:
        asyncio.create_task(_run())
        return None
    return await _run()

@app.get("/api/dialogs")
async def get_dialogs(limit: int = 100, target_chat: str = ""):
    dialogs = await telegram_manager.get_dialogs(limit=limit, target_chat=target_chat or None)
    cloud_res = await _maybe_auto_cloud_sync(background=False)
    if cloud_res and cloud_res.get("success"):
        hidden_ids = await db.get_hidden_dialog_ids()
        by_id = {str(d["id"]): d for d in dialogs if str(d["id"]) not in hidden_ids}
        for cd in cloud_res.get("dialogs") or []:
            cid = str(cd.get("id") or "")
            if cid and cid not in hidden_ids and cid not in by_id:
                by_id[cid] = {
                    "id": cid,
                    "title": cd.get("title") or cid,
                    "username": cd.get("username"),
                    "type": cd.get("type") or "group",
                    "unread_count": 0,
                }
        dialogs = list(by_id.values())
    return {"dialogs": dialogs}

@app.post("/api/dialogs/add")
async def add_dialog(req: AddDialogRequest):
    try:
        dialog = await telegram_manager.add_dialog(req.target_chat, custom_title=req.title)
        await _maybe_auto_cloud_sync(background=True)
        dialogs = await telegram_manager.get_dialogs()
        return {"success": True, "dialog": dialog, "dialogs": dialogs}
    except ValueError as e:
        raise HTTPException(status_code=400, detail=str(e))
    except Exception as e:
        logger.error(f"Failed to add dialog '{req.target_chat}': {e}")
        raise HTTPException(status_code=500, detail=str(e))

@app.delete("/api/dialogs/{dialog_id}")
async def remove_dialog(dialog_id: str):
    await db.hide_known_dialog(dialog_id)
    await _maybe_auto_cloud_sync(background=True)
    dialogs = await telegram_manager.get_dialogs()
    return {"success": True, "removed_id": dialog_id, "dialogs": dialogs}

@app.post("/api/cloud-sync")
async def cloud_sync(req: Optional[CloudSyncRequest] = None):
    """Bidirectionally syncs dialogs, hidden chats, migrations, and completed uploads via a private Telegram channel."""
    try:
        channel_arg = None
        if req and req.sync_channel_id is not None:
            clean_id = req.sync_channel_id.strip()
            save_config({"sync_channel_id": clean_id})
            channel_arg = clean_id
        result = await telegram_manager.sync_with_cloud(channel_arg)
        return result
    except ValueError as e:
        raise HTTPException(status_code=400, detail=str(e))
    except Exception as e:
        logger.error(f"Cloud sync failed: {e}")
        raise HTTPException(status_code=500, detail=str(e))

@app.get("/api/mobile/sync")
async def mobile_sync():
    """Exports active dialogs, migration mappings, completed file signatures, and split_sets so mobile stays in sync."""
    dialogs = await telegram_manager.get_dialogs()
    signatures = await db.get_completed_signatures_for_sync()
    migrations = await db.get_dialog_migrations()
    split_sets = await db.get_completed_split_sets_for_sync()
    return {
        "dialogs": dialogs,
        "completed_files": signatures,
        "migrations": migrations,
        "split_sets": split_sets,
    }

@app.post("/api/dialogs/sync")
async def sync_dialogs(req: SyncDialogsRequest):
    """Merges dialogs and parent_sha256 split sets discovered on mobile with Mac's DB and returns full sync payload."""
    hidden_ids = await db.get_hidden_dialog_ids()
    existing = {str(d["id"]) for d in await db.get_known_dialogs()}
    migrations = await db.get_dialog_migrations()
    migrated_old = {str(m["old_id"]) for m in migrations}
    for item in req.dialogs:
        cid = str(item.id or "").strip()
        if not cid or cid in hidden_ids or cid in migrated_old:
            continue
        title = (item.title or cid).strip() or cid
        if cid not in existing or title != cid:
            await db.save_known_dialog(
                cid,
                title,
                item.username,
                item.type or "group",
                unhide=False,
            )
    if req.split_sets:
        await db.upsert_completed_split_sets([s.model_dump() for s in req.split_sets])
    dialogs = await telegram_manager.get_dialogs()
    signatures = await db.get_completed_signatures_for_sync()
    split_sets = await db.get_completed_split_sets_for_sync()
    return {
        "success": True,
        "dialogs": dialogs,
        "completed_files": signatures,
        "migrations": migrations,
        "split_sets": split_sets,
    }

@app.post("/api/check-duplicates")
async def check_duplicates(req: CheckDuplicatesRequest):
    """
    Checks for duplicate files in the target Telegram group:
    1. Scans remote group messages & local DB history.
    2. Identifies duplicate pairs already in the group.
    3. Matches incoming files against known files to prevent re-uploading duplicates.
    """
    target_chat = req.target_chat.strip()
    if not target_chat:
        raise HTTPException(status_code=400, detail="target_chat is required")

    # 1. Fetch remote messages from Telegram group/channel
    remote_items = []
    error_notice = None
    try:
        remote_scan = await telegram_manager.scan_group_media(target_chat, limit=1000)
        remote_items = remote_scan.get("media_items", [])
        error_notice = remote_scan.get("error_notice")
    except Exception as e:
        logger.warning(f"Remote group scan skipped: {e}")
        error_notice = str(e)

    # 2. Fetch local database history of completed uploads for this chat
    db_items = await db.get_completed_tasks_by_chat(target_chat)

    # 3. Merge known files into a consolidated index
    known_files = []
    seen_keys = set()

    for item in remote_items:
        fname = item.get("file_name") or ""
        fsize = int(item.get("file_size") or 0)
        norm_name = fname.strip().lower()
        key = (norm_name, fsize) if norm_name and fsize > 0 else (norm_name or f"id_{item['message_id']}", fsize)
        if key not in seen_keys:
            seen_keys.add(key)
            known_files.append({
                "source": "telegram_group",
                "message_id": item["message_id"],
                "file_name": fname,
                "file_size": fsize,
                "media_type": item.get("media_type", "unknown"),
                "date": item.get("date"),
                "sender_id": item.get("sender_id")
            })

    for dbi in db_items:
        fname = dbi.get("file_name") or ""
        fsize = int(dbi.get("file_size") or 0)
        orig_size = int(dbi.get("original_file_size") or 0)
        norm_name = fname.strip().lower()
        key = (norm_name, fsize)
        orig_key = (norm_name, orig_size) if orig_size > 0 else key
        if key not in seen_keys and orig_key not in seen_keys:
            seen_keys.add(key)
            if orig_size > 0:
                seen_keys.add(orig_key)
            known_files.append({
                "source": "local_database",
                "message_id": dbi.get("message_id"),
                "file_name": fname,
                "file_size": fsize,
                "original_file_size": orig_size,
                "media_type": "document",
                "date": dbi.get("completed_at")
            })

    # 4. Check for internal duplicates already inside the group (matching exact or faststart-equivalent sizes)
    internal_duplicates = []
    grouped_items: Dict[str, List[List[Dict[str, Any]]]] = {}
    for item in known_files:
        fname = (item.get("file_name") or "").strip().lower()
        fsize = int(item.get("file_size") or 0)
        orig_size = int(item.get("original_file_size") or 0)
        if not fname:
            continue
        clusters = grouped_items.setdefault(fname, [])
        placed = False
        for cluster in clusters:
            rep = cluster[0]
            rep_size = int(rep.get("file_size") or 0)
            rep_orig = int(rep.get("original_file_size") or 0)
            if (
                fsize == rep_size
                or (orig_size > 0 and (orig_size == rep_size or orig_size == rep_orig))
                or (rep_orig > 0 and fsize == rep_orig)
                or _is_faststart_size_equivalent(fname, fsize, rep_size)
            ):
                cluster.append(item)
                placed = True
                break
        if not placed:
            clusters.append([item])

    for clusters in grouped_items.values():
        for grp in clusters:
            if len(grp) > 1:
                internal_duplicates.append({
                    "file_name": grp[0]["file_name"],
                    "file_size": int(grp[0].get("file_size") or 0),
                    "occurrences": len(grp),
                    "messages": grp
                })

    # 5. Check incoming files against known files
    file_matches = []
    duplicates_to_skip = []
    unique_files = []

    if req.files:
        for f in req.files:
            fname = f.get("name", "").strip()
            fsize = int(f.get("size", 0))
            match_res = _classify_file_against_known(fname, fsize, known_files)
            entry = {
                "file": f,
                "status": match_res["status"],
                "matched_with": match_res["matched_with"],
                "reason": match_res["reason"],
            }
            file_matches.append(entry)
            if match_res["status"] == "exact_duplicate":
                duplicates_to_skip.append(f)
            else:
                unique_files.append(f)

    return {
        "target_chat": target_chat,
        "total_known_files_in_group": len(known_files),
        "remote_scanned_count": len(remote_items),
        "db_history_count": len(db_items),
        "error_notice": error_notice,
        "internal_duplicates": internal_duplicates,
        "checked_files_count": len(req.files) if req.files else 0,
        "duplicate_count": len(duplicates_to_skip),
        "unique_count": len(unique_files),
        "file_matches": file_matches
    }

@app.post("/api/group/delete-messages")
async def delete_group_messages(req: DeleteGroupMessageRequest):
    client = await telegram_manager.get_client()
    if not client or not await client.is_user_authorized():
        raise HTTPException(status_code=400, detail="Telegram client not connected")
    entity = await telegram_manager.resolve_target(req.target_chat)
    await client.delete_messages(entity, req.message_ids)
    return {"success": True, "deleted_ids": req.message_ids}

@app.get("/api/upgrade-streamable/candidates")
async def get_upgrade_candidates(target_chat: str = "", limit: int = 0):
    import sqlite3
    from .config import DATA_DIR
    conn = sqlite3.connect(DATA_DIR / "db" / "uploader.db")
    conn.row_factory = sqlite3.Row
    c = conn.cursor()
    c.execute("""
        SELECT id, file_name, file_size, message_id, file_path, target_chat, created_at
        FROM tasks 
        WHERE status = 'completed' AND target_chat = ?
        ORDER BY id ASC
    """, (target_chat,))
    rows = [dict(r) for r in c.fetchall()]
    conn.close()

    video_exts = ('.mp4', '.mov', '.mkv', '.avi', '.m4v', '.webm')
    candidates = [
        r for r in rows
        if r["file_name"].lower().endswith(video_exts) and os.path.exists(r["file_path"])
    ]
    if limit > 0:
        candidates = candidates[:limit]

    total_bytes = sum(r["file_size"] for r in candidates)
    return {
        "target_chat": target_chat,
        "total_candidates": len(candidates),
        "total_bytes": total_bytes,
        "candidates": candidates
    }

@app.post("/api/upgrade-streamable/start")
async def start_streamable_upgrade(req: UpgradeStreamableRequest, background_tasks: BackgroundTasks):
    client = await telegram_manager.get_client()
    if not client or not await client.is_user_authorized():
        raise HTTPException(status_code=400, detail="Telegram client not connected")

    import sqlite3
    from .config import DATA_DIR
    conn = sqlite3.connect(DATA_DIR / "db" / "uploader.db")
    conn.row_factory = sqlite3.Row
    c = conn.cursor()
    if req.task_id:
        c.execute("SELECT * FROM tasks WHERE id = ? AND target_chat = ?", (req.task_id, req.target_chat))
    else:
        c.execute("""
            SELECT * FROM tasks 
            WHERE status = 'completed' AND target_chat = ?
            ORDER BY id ASC
        """, (req.target_chat,))
    rows = [dict(r) for r in c.fetchall()]
    conn.close()

    video_exts = ('.mp4', '.mov', '.mkv', '.avi', '.m4v', '.webm')
    candidates = [
        r for r in rows
        if r["file_name"].lower().endswith(video_exts) and os.path.exists(r["file_path"])
    ]
    if req.limit and req.limit > 0:
        candidates = candidates[:req.limit]

    if not candidates:
        return {"success": False, "message": "No candidate videos found on disk."}

    from upgrade_to_streamable import upgrade_task

    async def run_upgrades():
        for item in candidates:
            try:
                await upgrade_task(client, item, delete_old=req.delete_old)
            except Exception as e:
                logger.error(f"Background upgrade error for task #{item['id']}: {e}")

    background_tasks.add_task(run_upgrades)
    return {
        "success": True,
        "queued_for_upgrade": len(candidates),
        "message": f"Started streamable upgrade for {len(candidates)} videos in the background."
    }

@app.post("/api/auth/bot")
async def login_bot(req: BotLoginRequest):
    try:
        res = await telegram_manager.login_bot(
            bot_token=req.bot_token,
            api_id=req.api_id,
            api_hash=req.api_hash
        )
        queue_manager.trigger()
        return res
    except Exception as e:
        logger.error(f"Bot login error: {e}", exc_info=True)
        raise HTTPException(status_code=400, detail=str(e))

@app.post("/api/auth/phone/send-code")
async def send_phone_code(req: PhoneSendCodeRequest):
    try:
        res = await telegram_manager.send_phone_code(
            api_id=req.api_id,
            api_hash=req.api_hash,
            phone=req.phone
        )
        return res
    except Exception as e:
        logger.error(f"Send phone code error: {e}", exc_info=True)
        raise HTTPException(status_code=400, detail=str(e))

@app.post("/api/auth/phone/verify-code")
async def verify_phone_code(req: PhoneVerifyCodeRequest):
    try:
        res = await telegram_manager.sign_in_with_code(
            code=req.code,
            password=req.password
        )
        queue_manager.trigger()
        return res
    except Exception as e:
        logger.error(f"Verify phone code error: {e}", exc_info=True)
        raise HTTPException(status_code=400, detail=str(e))

@app.post("/api/auth/logout")
async def logout():
    success = await telegram_manager.logout()
    return {"success": success}

def _natural_sort_key(name: str):
    return [int(part) if part.isdigit() else part.lower() for part in re.split(r"(\d+)", str(name or ""))]

def _sort_path_items(items: List[Path], sort_order: str) -> List[Path]:
    mode = (sort_order or "selected").strip().lower()
    if mode in ("", "selected", "none"):
        return items
    if mode == "name_asc":
        return sorted(items, key=lambda p: _natural_sort_key(p.name))
    if mode == "name_desc":
        return sorted(items, key=lambda p: _natural_sort_key(p.name), reverse=True)
    if mode == "date_asc":
        return sorted(items, key=lambda p: (p.stat().st_mtime, _natural_sort_key(p.name)))
    if mode == "date_desc":
        return sorted(items, key=lambda p: (-p.stat().st_mtime, _natural_sort_key(p.name)))
    if mode == "size_asc":
        return sorted(items, key=lambda p: (p.stat().st_size, _natural_sort_key(p.name)))
    if mode == "size_desc":
        return sorted(items, key=lambda p: (-p.stat().st_size, _natural_sort_key(p.name)))
    return items

def _sort_file_dicts(files: List[Dict[str, Any]], sort_order: str) -> List[Dict[str, Any]]:
    mode = (sort_order or "selected").strip().lower()
    if mode in ("", "selected", "none", "name_asc"):
        return sorted(files, key=lambda x: _natural_sort_key(x.get("name", "")))
    if mode == "name_desc":
        return sorted(files, key=lambda x: _natural_sort_key(x.get("name", "")), reverse=True)
    if mode == "date_asc":
        return sorted(files, key=lambda x: (float(x.get("mtime", 0)), _natural_sort_key(x.get("name", ""))))
    if mode == "date_desc":
        return sorted(files, key=lambda x: (-float(x.get("mtime", 0)), _natural_sort_key(x.get("name", ""))))
    if mode == "size_asc":
        return sorted(files, key=lambda x: (int(x.get("size", 0)), _natural_sort_key(x.get("name", ""))))
    if mode == "size_desc":
        return sorted(files, key=lambda x: (-int(x.get("size", 0)), _natural_sort_key(x.get("name", ""))))
    return sorted(files, key=lambda x: _natural_sort_key(x.get("name", "")))

@app.post("/api/scan-folder")
async def scan_folder(req: ScanFolderRequest):
    """Scans a local directory or file path and returns matching files and total size."""
    raw_path = os.path.expanduser(req.folder_path.strip())
    p = Path(raw_path).resolve()
    if not p.exists():
        raise HTTPException(status_code=404, detail=f"Path not found: {raw_path}")

    # Check macOS permission
    if p.is_dir():
        try:
            os.listdir(str(p))
        except PermissionError:
            raise HTTPException(
                status_code=403,
                detail=f"macOS Privacy Permission: Terminal/Python is not allowed to access '{p.name}' in this protected folder. "
                       "Easy fix: Just drag and drop the folder directly into the 'Select Media or Folder' box above (your browser has full file access)!"
            )

    if p.is_file():
        st = p.stat()
        return {
            "is_dir": False,
            "count": 1,
            "total_size": st.st_size,
            "files": [{"name": p.name, "path": str(p), "size": st.st_size, "mtime": st.st_mtime}]
        }

    # Scan directory
    files = []
    total_size = 0
    pattern = "**/*" if req.recursive else "*"
    for item in p.glob(pattern):
        try:
            if item.is_file() and not item.name.startswith(".") and item.stat().st_size > 0:
                st = item.stat()
                files.append({
                    "name": item.name,
                    "path": str(item),
                    "size": st.st_size,
                    "mtime": st.st_mtime,
                })
                total_size += st.st_size
        except (OSError, PermissionError):
            continue

    files = _sort_file_dicts(files, req.sort_order)
    return {
        "is_dir": True,
        "count": len(files),
        "total_size": total_size,
        "files": files[:200]
    }

async def _enqueue_source_file_with_optional_split(
    source_path: Path,
    original_name: str,
    target_chat: str,
    chat_title: Optional[str],
    caption: Optional[str],
    media_type: str,
    force_document: bool,
    skip_duplicates: bool,
    existing_items: List[Dict[str, Any]],
    chunk_size: int,
    max_retries: int,
    auto_split: bool,
    split_bytes: int,
    split_mode: str,
    delete_source_after_split: bool,
    session_id: Optional[str] = None,
    sequence_order: int = 0,
) -> Tuple[List[Dict[str, Any]], int, int]:
    """
    Queues a single file or splits it into <= split_bytes (~1.9 GB Free Telegram) parts before queueing.
    Returns (created_tasks, skipped_duplicates_count, split_parts_total).
    """
    from . import media_utils

    created: List[Dict[str, Any]] = []
    skipped = 0
    split_count = 0

    orig_file_size = os.path.getsize(source_path)
    needs_split = auto_split and split_bytes > 0 and orig_file_size > split_bytes

    if not needs_split:
        if skip_duplicates and _classify_file_against_known(original_name, orig_file_size, existing_items)["status"] == "exact_duplicate":
            logger.info(f"Skipping duplicate file: {original_name} ({orig_file_size} bytes)")
            if delete_source_after_split and source_path.exists():
                source_path.unlink()
            return created, 1, 0

        queued_path = source_path
        if delete_source_after_split and not force_document and media_type in ("auto", "video"):
            queued_path = Path(media_utils.ensure_mp4_faststart(str(source_path)))

        file_size = os.path.getsize(queued_path)
        if skip_duplicates and _classify_file_against_known(original_name, file_size, existing_items)["status"] == "exact_duplicate":
            logger.info(f"Skipping duplicate file after faststart check: {original_name} ({file_size} bytes)")
            if delete_source_after_split and queued_path.exists():
                queued_path.unlink()
            return created, 1, 0

        total_parts = max(1, (file_size + chunk_size - 1) // chunk_size)
        task_id = await db.create_task(
            file_path=str(queued_path),
            file_name=original_name,
            file_size=file_size,
            original_file_size=orig_file_size,
            file_id=helpers.generate_random_long(),
            target_chat=target_chat,
            chat_title=chat_title,
            caption=caption,
            media_type=media_type,
            force_document=force_document,
            chunk_size=chunk_size,
            total_parts=total_parts,
            max_retries=max_retries,
            session_id=session_id,
            sequence_order=sequence_order,
        )
        task = await db.get_task(task_id)
        created.append(task)
        await queue_manager.broadcast("task_queued", {"task": task})
        return created, 0, 0

    required_bytes = orig_file_size + 256 * 1024 * 1024
    has_space, free_bytes = media_utils.check_disk_space(UPLOADS_DIR, required_bytes)
    if not has_space:
        if delete_source_after_split and source_path.exists():
            source_path.unlink(missing_ok=True)
        raise HTTPException(
            status_code=507,
            detail=(
                f"Not enough disk space to split '{original_name}'. "
                f"Need ~{required_bytes / (1024 ** 3):.1f} GB, only {free_bytes / (1024 ** 3):.1f} GB free."
            ),
        )

    await queue_manager.broadcast("status_update", {
        "message": f"✂️ Splitting {original_name} ({orig_file_size / (1024 * 1024):.0f} MB) into <= {split_bytes // (1024 * 1024)} MB Free-Telegram parts..."
    })
    split_work_dir = UPLOADS_DIR / f"split_{helpers.generate_random_long()}"
    try:
        parts = await asyncio.to_thread(
            media_utils.prepare_upload_parts,
            file_path=str(source_path),
            original_name=original_name,
            max_part_bytes=split_bytes,
            media_type=media_type,
            force_document=force_document,
            split_work_dir=split_work_dir,
            split_mode=split_mode,
        )

        if delete_source_after_split and len(parts) > 1 and source_path.exists():
            try:
                source_path.unlink()
            except OSError:
                pass

        return await _enqueue_prepared_parts(
            parts=parts,
            target_chat=target_chat,
            chat_title=chat_title,
            caption=caption,
            media_type=media_type,
            force_document=force_document,
            skip_duplicates=skip_duplicates,
            existing_items=existing_items,
            chunk_size=chunk_size,
            max_retries=max_retries,
            session_id=session_id,
            sequence_order=sequence_order,
        )
    except Exception:
        shutil.rmtree(split_work_dir, ignore_errors=True)
        if delete_source_after_split and source_path.exists():
            source_path.unlink(missing_ok=True)
        raise


async def _enqueue_prepared_parts(
    parts: List[Dict[str, Any]],
    target_chat: str,
    chat_title: Optional[str],
    caption: Optional[str],
    media_type: str,
    force_document: bool,
    skip_duplicates: bool,
    existing_items: List[Dict[str, Any]],
    chunk_size: int,
    max_retries: int,
    session_id: Optional[str] = None,
    sequence_order: int = 0,
) -> Tuple[List[Dict[str, Any]], int, int]:
    """Creates queue tasks for prepared split (or single) parts, enforcing duplicate checks cleanly."""
    created: List[Dict[str, Any]] = []
    skipped = 0
    split_count = len(parts) if len(parts) > 1 else 0
    base_caption = (caption or "").strip()

    for part_i, part in enumerate(parts, start=1):
        p_path = Path(part["path"])
        p_name = part["file_name"]
        p_size = int(part["file_size"])
        if skip_duplicates and _classify_file_against_known(p_name, p_size, existing_items)["status"] == "exact_duplicate":
            logger.info(f"Skipping already uploaded split part: {p_name} ({p_size} bytes)")
            if p_path.exists():
                try:
                    p_path.unlink()
                except OSError:
                    pass
            skipped += 1
            continue

        if part.get("is_split"):
            prefix = f"[Part {part['part_index']}/{part['total_parts']}]"
            if part.get("is_split_binary"):
                rejoin_hint = f"(Rejoin: cat {part['source_name']}.part* > {part['source_name']})"
                p_caption = f"{prefix} {base_caption} {rejoin_hint}".strip() if base_caption else f"{prefix} {rejoin_hint}"
            else:
                p_caption = f"{prefix} {base_caption}".strip() if base_caption else f"{prefix} {part['source_name']}"
        else:
            p_caption = caption

        total_parts = max(1, (p_size + chunk_size - 1) // chunk_size)
        seq_val = (int(sequence_order) * 100 + part_i) if (sequence_order and len(parts) > 1) else int(sequence_order or 0)
        task_id = await db.create_task(
            file_path=str(p_path),
            file_name=p_name,
            file_size=p_size,
            original_file_size=int(part.get("original_file_size") or p_size),
            file_id=helpers.generate_random_long(),
            target_chat=target_chat,
            chat_title=chat_title,
            caption=p_caption,
            media_type=part.get("media_type", media_type),
            force_document=bool(part.get("force_document", force_document)),
            chunk_size=chunk_size,
            total_parts=total_parts,
            max_retries=max_retries,
            session_id=session_id,
            sequence_order=seq_val,
        )
        task = await db.get_task(task_id)
        created.append(task)
        await queue_manager.broadcast("task_queued", {"task": task})

    binary_parts = [p for p in parts if p.get("is_split_binary") and Path(p["path"]).exists()]
    if len(binary_parts) > 1:
        from . import media_utils as _mu
        try:
            src_name = binary_parts[0]["source_name"]
            info_meta = await asyncio.to_thread(
                _mu.write_restore_info_file,
                src_name,
                binary_parts,
                Path(binary_parts[0]["path"]).parent,
            )
            parent_sha = str(info_meta.get("joined_sha256") or "").strip().lower()
            if parent_sha:
                binary_names = {p["file_name"] for p in binary_parts}
                binary_task_ids = [t["id"] for t in created if t and t.get("file_name") in binary_names]
                total_src_bytes = sum(int(p.get("file_size") or 0) for p in binary_parts)
                await db.attach_split_set_metadata(
                    task_ids=binary_task_ids,
                    parent_sha256=parent_sha,
                    split_total_parts=len(binary_parts),
                    source_name=src_name,
                    source_size=total_src_bytes,
                )
            info_size = int(info_meta["file_size"])
            seq_val = (int(sequence_order) * 100 + len(parts) + 1) if sequence_order else 0
            info_task_id = await db.create_task(
                file_path=str(info_meta["path"]),
                file_name=info_meta["file_name"],
                file_size=info_size,
                original_file_size=info_size,
                file_id=helpers.generate_random_long(),
                target_chat=target_chat,
                chat_title=chat_title,
                caption=f"[Restore Info] {src_name} — SHA-256 & 1-line join commands (use Join Split Parts tool)",
                media_type="document",
                force_document=True,
                chunk_size=chunk_size,
                total_parts=max(1, (info_size + chunk_size - 1) // chunk_size),
                max_retries=max_retries,
                session_id=session_id,
                sequence_order=seq_val,
            )
            info_task = await db.get_task(info_task_id)
            created.append(info_task)
            await queue_manager.broadcast("task_queued", {"task": info_task})
        except Exception as e:
            logger.warning(f"Could not generate RESTORE_INFO.txt: {e}")

    return created, skipped, split_count


def _resolve_split_settings(
    cfg: Dict[str, Any],
    auto_split: Optional[bool],
    split_size_mb: Optional[int],
) -> Tuple[int, int, bool, int, int]:
    """Returns (chunk_size, max_retries, effective_auto_split, effective_split_mb, split_bytes)."""
    chunk_size_kb = int(cfg.get("chunk_size_kb", 512))
    chunk_size = chunk_size_kb * 1024
    max_retries = int(cfg.get("max_retries", 10))
    effective_auto_split = bool(cfg.get("auto_split_large_files", True) if auto_split is None else auto_split)
    effective_split_mb = max(1, int(split_size_mb if split_size_mb is not None else cfg.get("split_size_mb", 1900)))
    split_bytes = effective_split_mb * 1024 * 1024
    return chunk_size, max_retries, effective_auto_split, effective_split_mb, split_bytes


@app.post("/api/upload-stream")
async def upload_file_stream(
    request: Request,
    file_name: str = Query(...),
    file_size: int = Query(0),
    target_chat: str = Query(...),
    chat_title: Optional[str] = Query(None),
    caption: Optional[str] = Query(None),
    media_type: str = Query("auto"),
    force_document: bool = Query(False),
    skip_duplicates: bool = Query(False),
    auto_split: Optional[bool] = Query(None),
    split_size_mb: Optional[int] = Query(None),
    split_mode: str = Query("auto"),
    session_id: Optional[str] = Query(None),
    sequence_order: int = Query(0),
):
    """
    Raw streaming upload endpoint that avoids Starlette's SpooledTemporaryFile multipart copy.
    When splitting into binary parts, writes chunks directly to <= split_bytes .partNNN files (1x disk usage).
    """
    from . import media_utils as _mu

    safe_filename = Path(file_name).name
    if not safe_filename:
        raise HTTPException(status_code=400, detail="Invalid filename.")

    cfg = load_config()
    chunk_size, max_retries, effective_auto_split, effective_split_mb, split_bytes = _resolve_split_settings(
        cfg, auto_split, split_size_mb
    )
    expected_size = file_size if file_size > 0 else int(request.headers.get("content-length") or 0)

    will_split_binary = (
        effective_auto_split
        and split_bytes > 0
        and expected_size > split_bytes
        and (
            split_mode == "binary"
            or force_document
            or _mu.detect_media_type(safe_filename, media_type) != "video"
        )
    )

    is_oversized_video = (
        effective_auto_split
        and split_bytes > 0
        and expected_size > split_bytes
        and not will_split_binary
    )

    headroom = 256 * 1024 * 1024
    if expected_size > 0:
        multiplier = 2.05 if is_oversized_video else 1.02
        required_bytes = int(expected_size * multiplier) + headroom
        has_space, free_bytes = _mu.check_disk_space(UPLOADS_DIR, required_bytes)
        if not has_space:
            free_gb = free_bytes / (1024 ** 3)
            needed_gb = required_bytes / (1024 ** 3)
            tip = (
                "Switch Split Mode to 'Exact Binary Parts' or use 'Local Server Path' to avoid needing 2x disk space."
                if is_oversized_video
                else "Free up space or use 'Local Server Path' instead."
            )
            raise HTTPException(
                status_code=507,
                detail=f"Not enough disk space for '{safe_filename}'. Need ~{needed_gb:.1f} GB, only {free_gb:.1f} GB free. {tip}",
            )

    split_work_dir: Optional[Path] = None
    dest_path: Optional[Path] = None
    splitter = None
    existing_items = await db.get_completed_tasks_by_chat(target_chat) if skip_duplicates else []

    try:
        if will_split_binary:
            split_work_dir = UPLOADS_DIR / f"split_{helpers.generate_random_long()}"
            splitter = _mu.StreamingBinarySplitter(safe_filename, expected_size, split_bytes, split_work_dir)
            await queue_manager.broadcast("status_update", {
                "message": f"✂️ Streaming & splitting '{safe_filename}' ({expected_size / (1024 ** 3):.2f} GB) → ≤{effective_split_mb} MB parts..."
            })

            pending = bytearray()
            flush_threshold = 4 * 1024 * 1024
            async for chunk in request.stream():
                if not chunk:
                    continue
                pending.extend(chunk)
                if len(pending) >= flush_threshold:
                    data = bytes(pending)
                    pending.clear()
                    await asyncio.to_thread(splitter.write_chunk, data)

            if pending:
                data = bytes(pending)
                pending.clear()
                await asyncio.to_thread(splitter.write_chunk, data)

            parts = await asyncio.to_thread(splitter.finalize)
            if not parts:
                raise HTTPException(status_code=400, detail="Uploaded file stream was empty.")

            created_tasks, skipped_count, split_parts_created = await _enqueue_prepared_parts(
                parts=parts,
                target_chat=target_chat,
                chat_title=chat_title,
                caption=caption,
                media_type="document",
                force_document=True,
                skip_duplicates=skip_duplicates,
                existing_items=existing_items,
                chunk_size=chunk_size,
                max_retries=max_retries,
                session_id=session_id or reports.make_session_id(),
                sequence_order=sequence_order,
            )
        else:
            dest_path = UPLOADS_DIR / f"{helpers.generate_random_long()}_{safe_filename}"
            buf = bytearray()
            flush_threshold = 4 * 1024 * 1024
            with open(dest_path, "wb") as out_fp:
                async for chunk in request.stream():
                    if not chunk:
                        continue
                    buf.extend(chunk)
                    if len(buf) >= flush_threshold:
                        data = bytes(buf)
                        buf.clear()
                        await asyncio.to_thread(out_fp.write, data)
                if buf:
                    data = bytes(buf)
                    buf.clear()
                    await asyncio.to_thread(out_fp.write, data)

            created_tasks, skipped_count, split_parts_created = await _enqueue_source_file_with_optional_split(
                source_path=dest_path,
                original_name=safe_filename,
                target_chat=target_chat,
                chat_title=chat_title,
                caption=caption,
                media_type=media_type,
                force_document=force_document,
                skip_duplicates=skip_duplicates,
                existing_items=existing_items,
                chunk_size=chunk_size,
                max_retries=max_retries,
                auto_split=effective_auto_split,
                split_bytes=split_bytes,
                split_mode=split_mode,
                delete_source_after_split=True,
                session_id=session_id or reports.make_session_id(),
                sequence_order=sequence_order,
            )

        queue_manager.trigger()
        return {
            "success": True,
            "queued_count": len(created_tasks),
            "skipped_duplicates_count": skipped_count,
            "split_parts_count": split_parts_created,
            "queue_paused": queue_manager.is_queue_paused,
            "task_id": created_tasks[0]["id"] if created_tasks else None,
            "task": created_tasks[0] if created_tasks else None,
            "tasks": created_tasks,
        }
    except HTTPException:
        if splitter is not None:
            splitter.abort()
        elif split_work_dir and split_work_dir.exists():
            shutil.rmtree(split_work_dir, ignore_errors=True)
        if dest_path and dest_path.exists():
            dest_path.unlink(missing_ok=True)
        raise
    except Exception as e:
        if splitter is not None:
            splitter.abort()
        elif split_work_dir and split_work_dir.exists():
            shutil.rmtree(split_work_dir, ignore_errors=True)
        if dest_path and dest_path.exists():
            dest_path.unlink(missing_ok=True)
        logger.error(f"Streaming upload error: {e}", exc_info=True)
        raise HTTPException(status_code=500, detail=str(e))


@app.post("/api/upload")
async def upload_files(
    files: List[UploadFile] = File(...),
    target_chat: str = Form(...),
    chat_title: Optional[str] = Form(None),
    caption: Optional[str] = Form(None),
    media_type: str = Form("auto"),
    force_document: bool = Form(False),
    skip_duplicates: bool = Form(False),
    auto_split: Optional[bool] = Form(None),
    split_size_mb: Optional[int] = Form(None),
    split_mode: str = Form("auto"),
):
    """Handles multipart browser uploads, auto-splits >1.9GB if enabled, and cleans up temp staging on failure."""
    if not files:
        raise HTTPException(status_code=400, detail="No files provided.")

    cfg = load_config()
    chunk_size, max_retries, effective_auto_split, effective_split_mb, split_bytes = _resolve_split_settings(
        cfg, auto_split, split_size_mb
    )

    created_tasks = []
    skipped_count = 0
    split_parts_created = 0

    try:
        from . import media_utils as _mu
        existing_items = await db.get_completed_tasks_by_chat(target_chat) if skip_duplicates else []

        for f in files:
            safe_filename = Path(f.filename).name
            file_content_length = f.size or 0

            required_bytes = max(int(file_content_length * 1.1), 200 * 1024 * 1024)
            has_space, free_bytes = _mu.check_disk_space(UPLOADS_DIR, required_bytes)
            if not has_space:
                free_gb = free_bytes / (1024 ** 3)
                needed_gb = required_bytes / (1024 ** 3)
                raise HTTPException(
                    status_code=507,
                    detail=f"Not enough disk space to stage '{safe_filename}'. "
                           f"Need ~{needed_gb:.1f} GB, only {free_gb:.1f} GB free. "
                           f"Free up space and try again, or use the Local Server Path option instead."
                )

            will_split_binary = (
                effective_auto_split
                and file_content_length > 0
                and file_content_length > split_bytes
                and (split_mode == "binary" or force_document
                     or _mu.detect_media_type(safe_filename, media_type) != "video")
            )

            if will_split_binary:
                split_work_dir = UPLOADS_DIR / f"split_{helpers.generate_random_long()}"
                await queue_manager.broadcast("status_update", {
                    "message": f"✂️ Streaming-split '{safe_filename}' ({file_content_length / (1024 ** 3):.2f} GB) → ≤{effective_split_mb} MB parts..."
                })
                parts = await asyncio.to_thread(
                    _mu.split_upload_stream_binary,
                    f.file,
                    safe_filename,
                    file_content_length,
                    split_bytes,
                    split_work_dir,
                )
                try:
                    new_tasks, skipped, split_parts = await _enqueue_prepared_parts(
                        parts=parts,
                        target_chat=target_chat,
                        chat_title=chat_title,
                        caption=caption,
                        media_type="document",
                        force_document=True,
                        skip_duplicates=skip_duplicates,
                        existing_items=existing_items,
                        chunk_size=chunk_size,
                        max_retries=max_retries,
                    )
                except Exception:
                    shutil.rmtree(split_work_dir, ignore_errors=True)
                    raise
                created_tasks.extend(new_tasks)
                skipped_count += skipped
                split_parts_created += split_parts
                continue

            dest_path = UPLOADS_DIR / f"{helpers.generate_random_long()}_{safe_filename}"
            try:
                with open(dest_path, "wb") as buffer:
                    shutil.copyfileobj(f.file, buffer)
            except Exception:
                dest_path.unlink(missing_ok=True)
                raise

            new_tasks, skipped, split_parts = await _enqueue_source_file_with_optional_split(
                source_path=dest_path,
                original_name=safe_filename,
                target_chat=target_chat,
                chat_title=chat_title,
                caption=caption,
                media_type=media_type,
                force_document=force_document,
                skip_duplicates=skip_duplicates,
                existing_items=existing_items,
                chunk_size=chunk_size,
                max_retries=max_retries,
                auto_split=effective_auto_split,
                split_bytes=split_bytes,
                split_mode=split_mode,
                delete_source_after_split=True,
            )
            created_tasks.extend(new_tasks)
            skipped_count += skipped
            split_parts_created += split_parts

        queue_manager.trigger()
        return {
            "success": True,
            "queued_count": len(created_tasks),
            "skipped_duplicates_count": skipped_count,
            "split_parts_count": split_parts_created,
            "queue_paused": queue_manager.is_queue_paused,
            "task_id": created_tasks[0]["id"] if created_tasks else None,
            "task": created_tasks[0] if created_tasks else None,
            "tasks": created_tasks
        }
    except HTTPException:
        raise
    except Exception as e:
        logger.error(f"Upload error: {e}", exc_info=True)
        raise HTTPException(status_code=500, detail=str(e))

@app.post("/api/upload-local")
async def upload_local_path(req: LocalFileUploadRequest):
    """Queues a single file or directory from local disk, auto-splitting >1.9GB files for Free Telegram."""
    raw_path = os.path.expanduser(req.file_path.strip())
    p = Path(raw_path).resolve()
    if not p.exists():
        raise HTTPException(status_code=400, detail=f"Path not found: {raw_path}")

    # Check macOS permission
    if p.is_dir():
        try:
            os.listdir(str(p))
        except PermissionError:
            raise HTTPException(
                status_code=403,
                detail=f"macOS Privacy Permission: Terminal/Python is not allowed to access '{p.name}' in this protected folder. "
                       "Easy fix: Just drag and drop the folder directly into the 'Select Media or Folder' box above (your browser has full file access)!"
            )

    # Collect files to queue
    files_to_queue = []
    if p.is_file():
        files_to_queue.append(p)
    elif p.is_dir():
        pattern = "**/*" if req.recursive else "*"
        for item in p.glob(pattern):
            try:
                if item.is_file() and not item.name.startswith(".") and item.stat().st_size > 0:
                    files_to_queue.append(item)
            except (OSError, PermissionError):
                continue
        if not files_to_queue:
            hint = " (If it contains subfolders, make sure 'Include subfolders recursively' is checked, or drag and drop the folder into the box above)."
            raise HTTPException(status_code=400, detail=f"No valid files found in directory: {raw_path}{hint}")
        files_to_queue = _sort_path_items(files_to_queue, req.sort_order)

    cfg = load_config()
    chunk_size, max_retries, effective_auto_split, effective_split_mb, split_bytes = _resolve_split_settings(
        cfg, req.auto_split, req.split_size_mb
    )

    created_tasks = []
    skipped_count = 0
    split_parts_created = 0
    try:
        existing_items = await db.get_completed_tasks_by_chat(req.target_chat) if req.skip_duplicates else []
        batch_session_id = reports.make_session_id()
        save_config({
            "default_target_chat": req.target_chat.strip(),
            "default_chat_title": (req.chat_title or "").strip(),
        })

        for seq_idx, file_item in enumerate(files_to_queue, start=1):
            new_tasks, skipped, split_parts = await _enqueue_source_file_with_optional_split(
                source_path=file_item,
                original_name=file_item.name,
                target_chat=req.target_chat,
                chat_title=req.chat_title,
                caption=req.caption,
                media_type=req.media_type,
                force_document=req.force_document,
                skip_duplicates=req.skip_duplicates,
                existing_items=existing_items,
                chunk_size=chunk_size,
                max_retries=max_retries,
                auto_split=effective_auto_split,
                split_bytes=split_bytes,
                split_mode=req.split_mode,
                delete_source_after_split=False,
                session_id=batch_session_id,
                sequence_order=seq_idx,
            )
            created_tasks.extend(new_tasks)
            skipped_count += skipped
            split_parts_created += split_parts

        if created_tasks:
            await asyncio.to_thread(reports.write_session_report, batch_session_id, created_tasks)

        queue_manager.trigger()
        return {
            "success": True,
            "queued_count": len(created_tasks),
            "skipped_duplicates_count": skipped_count,
            "split_parts_count": split_parts_created,
            "queue_paused": queue_manager.is_queue_paused,
            "task_id": created_tasks[0]["id"] if created_tasks else None,
            "task": created_tasks[0] if created_tasks else None,
            "tasks": created_tasks
        }
    except HTTPException:
        raise
    except Exception as e:
        logger.error(f"Local file/dir queue error: {e}", exc_info=True)
        raise HTTPException(status_code=500, detail=str(e))

@app.get("/api/tasks")
async def list_tasks(status: Optional[str] = None, limit: Optional[int] = None, offset: int = 0):
    tasks = await db.list_tasks(status=status, limit=limit, offset=offset)
    held_ids = queue_manager.get_held_task_ids()
    for t in tasks:
        t["held_for_order"] = (t.get("id") in held_ids)
    return {
        "tasks": tasks,
        "total_count": len(tasks),
        "held_task_ids": sorted(held_ids),
        "queue_paused": queue_manager.is_queue_paused,
    }

@app.post("/api/queue/pause-all")
async def pause_all_queue():
    paused_count = await queue_manager.pause_all()
    return {"success": True, "queue_paused": True, "paused_count": paused_count}

@app.post("/api/queue/resume-all")
async def resume_all_queue():
    resumed_count = await queue_manager.resume_all()
    return {"success": True, "queue_paused": False, "resumed_count": resumed_count}

@app.post("/api/queue/cancel-queued")
async def cancel_queued():
    cancelled_count = await queue_manager.cancel_queued()
    return {"success": True, "cancelled_count": cancelled_count}

@app.post("/api/tasks/{task_id}/skip-hold")
async def skip_task_hold(task_id: int):
    ok = await queue_manager.skip_order_hold(task_id)
    if not ok:
        raise HTTPException(status_code=404, detail="Task not found")
    return {"success": True, "task_id": task_id}

@app.post("/api/tasks/{task_id}/forget")
async def forget_completed_task(task_id: int):
    """Clears local completion records for a finished task so a deleted-in-Telegram file can be re-uploaded."""
    task = await db.get_task(task_id)
    if not task:
        raise HTTPException(status_code=404, detail="Task not found")
    if task.get("status") != "completed":
        raise HTTPException(status_code=400, detail="Only completed tasks can be forgotten.")
    removed = await db.forget_completed_record(
        target_chat=str(task.get("target_chat") or ""),
        file_name=str(task.get("file_name") or ""),
        file_size=int(task.get("file_size") or 0),
        message_id=task.get("message_id"),
        parent_sha256=str(task.get("parent_sha256") or ""),
    )
    return {"success": True, "task_id": task_id, "removed_count": removed}

@app.post("/api/qos")
async def set_qos_limit(req: QosUpdateRequest):
    mbps = queue_manager.set_speed_limit_mbps(req.speed_limit_mbps)
    return {"success": True, "speed_limit_mbps": mbps}

@app.post("/api/preferences/destination")
async def save_destination_pref(req: DestinationPrefRequest):
    save_config({
        "default_target_chat": req.target_chat.strip(),
        "default_chat_title": req.chat_title.strip(),
    })
    return {"success": True, "default_target_chat": req.target_chat.strip(), "default_chat_title": req.chat_title.strip()}

@app.get("/api/reports")
async def get_reports():
    return {"reports": reports.list_reports(), "reports_dir": str(reports.get_reports_dir())}

@app.get("/api/reports/{filename}")
async def download_report_file(filename: str):
    fp = reports.resolve_report_file(filename)
    if not fp:
        raise HTTPException(status_code=404, detail="Report file not found")
    return FileResponse(path=str(fp), filename=fp.name)

@app.post("/api/reports/export")
async def export_session_report(req: Optional[ReportExportRequest] = None):
    sid = (req.session_id.strip() if req and req.session_id else "") or await db.get_latest_session_id()
    if sid:
        tasks = await db.get_tasks_by_session(sid)
    else:
        sid = reports.make_session_id()
        tasks = await db.list_tasks(limit=None)
    if not tasks:
        raise HTTPException(status_code=404, detail="No upload tasks available to export.")
    meta = await asyncio.to_thread(reports.write_session_report, sid, tasks)
    return {"success": True, "report": meta}

@app.post("/api/join-local")
async def join_local_parts(req: JoinLocalRequest):
    """Joins downloaded .part001, .part002, ... files on disk and verifies SHA-256 if RESTORE_INFO.txt is present."""
    from . import media_utils as _mu
    candidates: List[Path] = []
    if req.part_paths:
        candidates = [Path(os.path.expanduser(p.strip())) for p in req.part_paths if p.strip()]
    elif req.parts_dir.strip():
        d = Path(os.path.expanduser(req.parts_dir.strip()))
        if not d.exists() or not d.is_dir():
            raise HTTPException(status_code=404, detail=f"Folder not found: {d}")
        candidates = sorted(p for p in d.iterdir() if p.is_file())
    else:
        raise HTTPException(status_code=400, detail="Provide either parts_dir or part_paths.")

    out_path = Path(os.path.expanduser(req.output_path.strip())) if (req.output_path and req.output_path.strip()) else None
    info_path = Path(os.path.expanduser(req.restore_info_path.strip())) if (req.restore_info_path and req.restore_info_path.strip()) else None
    try:
        res = await asyncio.to_thread(_mu.join_split_parts, candidates, out_path, info_path)
        return {"success": True, **res}
    except ValueError as e:
        raise HTTPException(status_code=400, detail=str(e))
    except Exception as e:
        logger.error(f"Join failed: {e}", exc_info=True)
        raise HTTPException(status_code=500, detail=str(e))

@app.get("/api/telegram/split-groups")
async def list_telegram_split_groups(target_chat: str = Query(...), limit: int = Query(300)):
    """Finds binary split part sets (.part001, .part002, ...) inside a Telegram chat via MTProto."""
    from . import media_utils as _mu
    try:
        scan = await telegram_manager.scan_group_media(target_chat.strip(), limit=max(50, min(1000, int(limit))))
    except Exception as e:
        raise HTTPException(status_code=400, detail=str(e))

    grouped: Dict[str, Dict[str, Any]] = {}
    info_msgs: Dict[str, int] = {}
    for item in scan.get("media_items", []):
        fname = (item.get("file_name") or "").strip()
        if fname.endswith(".RESTORE_INFO.txt"):
            info_msgs[fname[:-len(".RESTORE_INFO.txt")]] = int(item["message_id"])
            continue
        m = _mu._PART_NAME_RE.match(fname)
        if not m:
            continue
        base = m.group("base")
        part_num = int(m.group("num"))
        entry = grouped.setdefault(base, {"base_name": base, "parts": {}, "total_bytes": 0, "has_restore_info": False})
        if part_num not in entry["parts"]:
            sz = int(item.get("file_size") or 0)
            entry["parts"][part_num] = {"part_num": part_num, "file_name": fname, "file_size": sz, "message_id": int(item["message_id"])}
            entry["total_bytes"] += sz

    sets = []
    for base, entry in grouped.items():
        ordered_parts = [entry["parts"][k] for k in sorted(entry["parts"].keys())]
        sets.append({
            "base_name": base,
            "parts_count": len(ordered_parts),
            "total_bytes": entry["total_bytes"],
            "has_restore_info": base in info_msgs,
            "restore_info_message_id": info_msgs.get(base),
            "parts": ordered_parts,
        })
    return {"success": True, "split_sets": sorted(sets, key=lambda s: s["base_name"].lower()), "error_notice": scan.get("error_notice")}

@app.post("/api/telegram/download-and-join")
async def download_and_join_from_telegram(req: TelegramDownloadJoinRequest):
    """Downloads .part001..N (+ RESTORE_INFO.txt if present) in exact sequence via MTProto and joins them losslessly."""
    from . import media_utils as _mu
    client = await telegram_manager.get_client()
    if not client or not await client.is_user_authorized():
        raise HTTPException(status_code=400, detail="Telegram client is not connected.")

    target_chat = req.target_chat.strip()
    base_name = Path(req.base_name.strip()).name
    if not target_chat or not base_name:
        raise HTTPException(status_code=400, detail="target_chat and base_name are required.")

    out_dir = Path(os.path.expanduser(req.output_dir.strip())) if req.output_dir.strip() else (Path.home() / "Downloads" / "TelegramUploader_Joined")
    out_dir.mkdir(parents=True, exist_ok=True)
    work_dir = out_dir / f".tg_join_{helpers.generate_random_long()}"
    work_dir.mkdir(parents=True, exist_ok=True)

    try:
        entity = await telegram_manager.resolve_target(target_chat)
        parts_by_num: Dict[int, Any] = {}
        restore_msg = None
        async for msg in client.iter_messages(entity, limit=max(100, min(2000, int(req.limit)))):
            if not msg.file or not msg.file.name:
                continue
            fname = msg.file.name.strip()
            if fname == f"{base_name}.RESTORE_INFO.txt" and restore_msg is None:
                restore_msg = msg
                continue
            m = _mu._PART_NAME_RE.match(fname)
            if m and m.group("base") == base_name:
                num = int(m.group("num"))
                if num not in parts_by_num:
                    parts_by_num[num] = (fname, msg)

        if not parts_by_num:
            raise HTTPException(status_code=404, detail=f"No .partNNN files found for '{base_name}' in {target_chat}.")

        downloaded_paths: List[Path] = []
        restore_path: Optional[Path] = None
        if restore_msg is not None:
            restore_path = work_dir / f"{base_name}.RESTORE_INFO.txt"
            await client.download_media(restore_msg, file=str(restore_path))

        for num in sorted(parts_by_num.keys()):
            fname, msg = parts_by_num[num]
            dest_part = work_dir / fname
            await queue_manager.broadcast("status_update", {"message": f"⬇️ Downloading {fname} ({num}/{len(parts_by_num)})..."})
            await client.download_media(msg, file=str(dest_part))
            downloaded_paths.append(dest_part)

        res = await asyncio.to_thread(_mu.join_split_parts, downloaded_paths, out_dir / base_name, restore_path)
        shutil.rmtree(work_dir, ignore_errors=True)
        return {"success": True, **res}
    except HTTPException:
        shutil.rmtree(work_dir, ignore_errors=True)
        raise
    except Exception as e:
        shutil.rmtree(work_dir, ignore_errors=True)
        logger.error(f"Download & join failed for {base_name}: {e}", exc_info=True)
        raise HTTPException(status_code=500, detail=str(e))

@app.get("/api/tasks/{task_id}")
async def get_task(task_id: int):
    task = await db.get_task(task_id)
    if not task:
        raise HTTPException(status_code=404, detail="Task not found")
    completed_parts = await db.get_completed_parts(task_id)
    return {
        "task": task,
        "completed_parts_count": len(completed_parts),
        "completed_parts": sorted(list(completed_parts))
    }

@app.post("/api/tasks/{task_id}/pause")
async def pause_task(task_id: int):
    await queue_manager.pause_task(task_id)
    return {"success": True}

@app.post("/api/tasks/{task_id}/resume")
async def resume_task(task_id: int):
    await queue_manager.resume_task(task_id)
    return {"success": True}

@app.post("/api/tasks/{task_id}/retry")
async def retry_task(task_id: int):
    await queue_manager.retry_task_now(task_id)
    return {"success": True}

@app.delete("/api/tasks/{task_id}")
async def delete_task(task_id: int):
    task = await db.get_task(task_id)
    await queue_manager.cancel_task(task_id)
    success = await db.delete_task(task_id)
    if success and task and task.get("file_path"):
        try:
            fp = Path(task["file_path"]).resolve()
            uploads_root = UPLOADS_DIR.resolve()
            if fp.exists() and fp.is_relative_to(uploads_root):
                fp.unlink()
                parent = fp.parent
                if parent != uploads_root and parent.is_relative_to(uploads_root) and parent.name.startswith("split_"):
                    try:
                        parent.rmdir()
                    except OSError:
                        pass
        except Exception:
            pass
    return {"success": success}

@app.post("/api/tasks/clear-completed")
async def clear_completed():
    count = await db.clear_completed_tasks()
    return {"cleared_count": count}

@app.get("/api/cache/stats")
async def get_cache_stats():
    """Returns sizes and file counts of reclaimable upload staging and thumbnail caches."""
    protected_paths = await db.get_protected_upload_paths()
    uploads_scan = _scan_cache_directory(UPLOADS_DIR, protected_paths)
    thumbs_scan = _scan_cache_directory(THUMBS_DIR, set())

    uploads_bytes = uploads_scan["reclaimable_bytes"]
    thumbs_bytes = thumbs_scan["reclaimable_bytes"]
    return {
        "uploads_dir": str(UPLOADS_DIR),
        "thumbs_dir": str(THUMBS_DIR),
        "uploads_bytes": uploads_bytes,
        "uploads_count": len(uploads_scan["reclaimable"]),
        "thumbs_bytes": thumbs_bytes,
        "thumbs_count": len(thumbs_scan["reclaimable"]),
        "protected_bytes": uploads_scan["protected_bytes"],
        "protected_count": len(uploads_scan["protected"]),
        "reclaimable_bytes": uploads_bytes + thumbs_bytes,
        "reclaimable_count": len(uploads_scan["reclaimable"]) + len(thumbs_scan["reclaimable"]),
    }

@app.post("/api/cache/clear")
async def clear_upload_cache(req: Optional[ClearCacheRequest] = None):
    """Deletes staged upload and thumbnail cache files while strictly preserving active queue files."""
    include_thumbs = True if req is None else req.include_thumbs
    protected_paths = await db.get_protected_upload_paths()
    uploads_scan = _scan_cache_directory(UPLOADS_DIR, protected_paths)

    deleted_files = 0
    freed_bytes = 0

    for item in uploads_scan["reclaimable"]:
        try:
            size = item.stat().st_size
            item.unlink()
            deleted_files += 1
            freed_bytes += size
        except OSError as e:
            logger.warning(f"Failed to remove cached upload {item}: {e}")

    # Clean up empty subdirectories inside UPLOADS_DIR
    for sub in sorted(UPLOADS_DIR.rglob("*"), reverse=True):
        if sub.is_dir():
            try:
                sub.rmdir()
            except OSError:
                pass

    if include_thumbs:
        has_active_tasks = len(protected_paths) > 0
        import time as _time
        now_ts = _time.time()
        thumbs_scan = _scan_cache_directory(THUMBS_DIR, set())
        for item in thumbs_scan["reclaimable"]:
            try:
                # If uploads are actively running, keep very recent thumbnails (<120s) to avoid send_file races
                if has_active_tasks and (now_ts - item.stat().st_mtime) < 120:
                    continue
                size = item.stat().st_size
                item.unlink()
                deleted_files += 1
                freed_bytes += size
            except OSError as e:
                logger.warning(f"Failed to remove cached thumbnail {item}: {e}")

    updated_stats = await get_cache_stats()
    logger.info(f"Cleared upload cache: deleted {deleted_files} files ({freed_bytes} bytes freed)")
    if freed_bytes > 0 or deleted_files > 0:
        await notifications.emit_notification(
            event_type="cache_cleared",
            title="🧹 Upload Cache Cleared",
            body=f"Freed {notifications.format_bytes_short(freed_bytes)} across {deleted_files} temporary file(s).",
            level="info",
            broadcast_fn=queue_manager.broadcast,
        )
    return {
        "success": True,
        "deleted_files_count": deleted_files,
        "freed_bytes": freed_bytes,
        "skipped_protected_count": len(uploads_scan["protected"]),
        "stats": updated_stats,
    }

def _dir_size_and_count(path: Path) -> Tuple[int, int]:
    total_bytes = 0
    total_files = 0
    if not path.exists():
        return 0, 0
    if path.is_file():
        try:
            return path.stat().st_size, 1
        except OSError:
            return 0, 0
    for item in path.rglob("*"):
        if item.is_file():
            try:
                total_bytes += item.stat().st_size
                total_files += 1
            except OSError:
                continue
    return total_bytes, total_files

def _find_log_files() -> List[Path]:
    candidates = [
        DATA_DIR.parent / "backend.log",
        DATA_DIR / "windows_launcher.log",
        BASE_DIR / "backend.log",
    ]
    seen = set()
    out: List[Path] = []
    for c in candidates:
        try:
            rp = c.resolve()
            if rp in seen:
                continue
            if c.exists() and c.is_file():
                seen.add(rp)
                out.append(c)
        except OSError:
            continue
    return out

@app.get("/api/storage/breakdown")
async def get_storage_breakdown():
    """Returns exact byte breakdown across every folder/file owned by this app."""
    protected_paths = await db.get_protected_upload_paths()
    uploads_scan = await asyncio.to_thread(_scan_cache_directory, UPLOADS_DIR, protected_paths)
    thumbs_scan = await asyncio.to_thread(_scan_cache_directory, THUMBS_DIR, set())
    db_bytes, db_files = await asyncio.to_thread(_dir_size_and_count, DB_DIR)
    reports_dir = reports.get_reports_dir()
    reports_bytes, reports_files = await asyncio.to_thread(_dir_size_and_count, reports_dir)
    sessions_bytes, sessions_files = await asyncio.to_thread(_dir_size_and_count, SESSIONS_DIR)
    config_bytes = CONFIG_FILE.stat().st_size if CONFIG_FILE.exists() else 0

    log_files = _find_log_files()
    logs_bytes = 0
    for lf in log_files:
        try:
            logs_bytes += lf.stat().st_size
        except OSError:
            pass

    venv_dir = DATA_DIR.parent / "venv"
    venv_bytes, venv_files = (0, 0)
    if venv_dir.exists() and venv_dir.is_dir():
        venv_bytes, venv_files = await asyncio.to_thread(_dir_size_and_count, venv_dir)

    disk_free = 0
    disk_total = 0
    try:
        usage = shutil.disk_usage(str(DATA_DIR))
        disk_free = usage.free
        disk_total = usage.total
    except OSError:
        pass

    data_total = (
        uploads_scan["reclaimable_bytes"]
        + uploads_scan["protected_bytes"]
        + thumbs_scan["reclaimable_bytes"]
        + db_bytes
        + reports_bytes
        + sessions_bytes
        + config_bytes
        + logs_bytes
    )
    return {
        "data_dir": str(DATA_DIR),
        "disk_free_bytes": disk_free,
        "disk_total_bytes": disk_total,
        "data_total_bytes": data_total,
        "grand_total_bytes": data_total + venv_bytes,
        "reclaimable_bytes": uploads_scan["reclaimable_bytes"] + thumbs_scan["reclaimable_bytes"] + reports_bytes + logs_bytes,
        "categories": [
            {
                "key": "uploads",
                "label": "Staged Upload Cache (Reclaimable)",
                "path": str(UPLOADS_DIR),
                "bytes": uploads_scan["reclaimable_bytes"],
                "count": len(uploads_scan["reclaimable"]),
                "clearable": uploads_scan["reclaimable_bytes"] > 0,
            },
            {
                "key": "uploads_protected",
                "label": "Active / Paused Queue Files (Protected)",
                "path": str(UPLOADS_DIR),
                "bytes": uploads_scan["protected_bytes"],
                "count": len(uploads_scan["protected"]),
                "clearable": False,
            },
            {
                "key": "thumbs",
                "label": "Thumbnail Previews",
                "path": str(THUMBS_DIR),
                "bytes": thumbs_scan["reclaimable_bytes"],
                "count": len(thumbs_scan["reclaimable"]),
                "clearable": thumbs_scan["reclaimable_bytes"] > 0,
            },
            {
                "key": "reports",
                "label": "Session Reports (.txt/.csv/.json)",
                "path": str(reports_dir),
                "bytes": reports_bytes,
                "count": reports_files,
                "clearable": reports_files > 0,
            },
            {
                "key": "logs",
                "label": "Engine Logs",
                "path": str(log_files[0]) if log_files else str(DATA_DIR),
                "bytes": logs_bytes,
                "count": len(log_files),
                "clearable": logs_bytes > 0,
            },
            {
                "key": "db",
                "label": "SQLite Database & History (VACUUM safe)",
                "path": str(DB_DIR),
                "bytes": db_bytes,
                "count": db_files,
                "clearable": db_bytes > 0,
                "action_label": "Vacuum DB",
            },
            {
                "key": "sessions",
                "label": "Telegram Auth Session (Protected)",
                "path": str(SESSIONS_DIR),
                "bytes": sessions_bytes,
                "count": sessions_files,
                "clearable": False,
            },
            {
                "key": "config",
                "label": "App Settings (config.json, Protected)",
                "path": str(CONFIG_FILE),
                "bytes": config_bytes,
                "count": 1 if CONFIG_FILE.exists() else 0,
                "clearable": False,
            },
            *(
                [{
                    "key": "venv",
                    "label": "Standalone Python Runtime (venv, Required)",
                    "path": str(venv_dir),
                    "bytes": venv_bytes,
                    "count": venv_files,
                    "clearable": False,
                }]
                if venv_bytes > 0 else []
            ),
        ],
    }

@app.post("/api/storage/clear")
async def clear_storage_category(req: StorageClearRequest):
    """Safely clears one storage category without touching auth sessions, config, or active queue files."""
    cat = (req.category or "").strip().lower()
    freed_bytes = 0
    deleted_count = 0
    message = ""

    if cat in ("uploads", "thumbs", "cache"):
        if cat == "cache":
            res = await clear_upload_cache(ClearCacheRequest(include_thumbs=True))
            return {"success": True, "category": cat, "freed_bytes": res["freed_bytes"], "deleted_count": res["deleted_files_count"], "message": f"Cleared upload & thumbnail cache ({notifications.format_bytes_short(res['freed_bytes'])} freed)."}
        if cat == "uploads":
            protected_paths = await db.get_protected_upload_paths()
            scan = _scan_cache_directory(UPLOADS_DIR, protected_paths)
            for item in scan["reclaimable"]:
                try:
                    sz = item.stat().st_size
                    item.unlink()
                    freed_bytes += sz
                    deleted_count += 1
                except OSError:
                    pass
            for sub in sorted(UPLOADS_DIR.rglob("*"), reverse=True):
                if sub.is_dir():
                    try:
                        sub.rmdir()
                    except OSError:
                        pass
            message = f"Cleared {deleted_count} staged upload file(s) ({notifications.format_bytes_short(freed_bytes)} freed)."
        else:
            scan = _scan_cache_directory(THUMBS_DIR, set())
            for item in scan["reclaimable"]:
                try:
                    sz = item.stat().st_size
                    item.unlink()
                    freed_bytes += sz
                    deleted_count += 1
                except OSError:
                    pass
            message = f"Cleared {deleted_count} thumbnail preview(s) ({notifications.format_bytes_short(freed_bytes)} freed)."
    elif cat == "reports":
        rdir = reports.get_reports_dir()
        for fp in list(rdir.glob("session_*.*")):
            if fp.is_file() and fp.suffix in (".txt", ".csv", ".json"):
                try:
                    sz = fp.stat().st_size
                    fp.unlink()
                    freed_bytes += sz
                    deleted_count += 1
                except OSError:
                    pass
        message = f"Cleared {deleted_count} session report file(s) ({notifications.format_bytes_short(freed_bytes)} freed)."
    elif cat == "logs":
        for lf in _find_log_files():
            try:
                sz = lf.stat().st_size
                with open(lf, "w", encoding="utf-8"):
                    pass
                freed_bytes += sz
                deleted_count += 1
            except OSError:
                pass
        message = f"Truncated {deleted_count} engine log file(s) ({notifications.format_bytes_short(freed_bytes)} freed)."
    elif cat == "vacuum_db" or cat == "db":
        vac = await db.vacuum_db()
        freed_bytes = vac["freed_bytes"]
        message = f"Database compacted via VACUUM ({notifications.format_bytes_short(freed_bytes)} reclaimed; history preserved)."
    else:
        raise HTTPException(status_code=400, detail=f"Category '{cat}' cannot be cleared safely.")

    await notifications.emit_notification(
        event_type="cache_cleared",
        title="🧹 Storage Cleaned",
        body=message,
        level="info",
        broadcast_fn=queue_manager.broadcast,
    )
    return {"success": True, "category": cat, "freed_bytes": freed_bytes, "deleted_count": deleted_count, "message": message}

@app.get("/api/notifications")
async def get_notifications(limit: int = Query(100), unread_only: bool = Query(False)):
    items = await db.list_notifications(limit=limit, unread_only=unread_only)
    unread = await db.count_unread_notifications()
    return {"notifications": items, "unread_count": unread}

@app.post("/api/notifications/read-all")
async def read_all_notifications():
    updated = await db.mark_all_notifications_read()
    return {"success": True, "marked_read": updated, "unread_count": 0}

@app.delete("/api/notifications")
async def delete_all_notifications():
    deleted = await db.clear_notifications()
    return {"success": True, "deleted_count": deleted, "unread_count": 0}

@app.post("/api/notifications/test-telegram")
async def test_telegram_notification(req: Optional[TelegramNotifyTestRequest] = None):
    cfg = load_config()
    chat_id = ((req.chat_id if req and req.chat_id else "") or str(cfg.get("notify_chat_id") or "")).strip()
    bot_token = str(cfg.get("bot_token") or "").strip()
    if not bot_token:
        raise HTTPException(status_code=400, detail="Connect your Bot Token first in Telegram Authentication.")
    if not chat_id:
        raise HTTPException(status_code=400, detail="Enter a Notification Chat ID (your user ID after pressing /start in the bot chat, or a -100... channel ID).")
    ok, info = await asyncio.to_thread(
        notifications.send_telegram_bot_message,
        bot_token,
        chat_id,
        "🔔 Telegram Media Uploader (v1.10.0 Build 17): Test notification delivered!",
    )
    if not ok:
        raise HTTPException(status_code=400, detail=f"Telegram push failed: {info}")
    save_config({"notify_chat_id": chat_id})
    await db.add_notification(
        event_type="test",
        title="🔔 Test Telegram Push Sent",
        body=f"Delivered test alert to chat {chat_id}.",
        level="success",
        telegram_sent=True,
    )
    return {"success": True, "message": "Test notification sent to Telegram bot chat!"}

@app.get("/api/settings")
async def get_settings():
    cfg = load_config()
    return {"settings": cfg}

@app.post("/api/settings")
async def update_settings(req: SettingsUpdateRequest):
    updates = {k: v for k, v in req.model_dump().items() if v is not None}
    if "parallel_mtproto_sockets" in updates:
        updates["parallel_mtproto_sockets"] = max(1, min(8, int(updates["parallel_mtproto_sockets"])))
    if "max_concurrent_chunks" in updates:
        updates["max_concurrent_chunks"] = max(1, min(24, int(updates["max_concurrent_chunks"])))
    if "max_simultaneous_files" in updates:
        updates["max_simultaneous_files"] = max(1, min(4, int(updates["max_simultaneous_files"])))
    if "max_global_rpcs" in updates:
        updates["max_global_rpcs"] = rate_limiter.set_max_global_rpcs(int(updates["max_global_rpcs"]))
    if "speed_limit_mbps" in updates:
        updates["speed_limit_mbps"] = max(0.0, float(updates["speed_limit_mbps"]))
        rate_limiter.set_limit_mbps(updates["speed_limit_mbps"])
    if "notify_chat_id" in updates:
        updates["notify_chat_id"] = str(updates["notify_chat_id"]).strip()
    saved = save_config(updates)
    return {"success": True, "settings": saved}

@app.websocket("/ws/progress")
async def websocket_endpoint(websocket: WebSocket):
    await websocket.accept()
    subscriber_queue = queue_manager.subscribe()
    try:
        # Initial greeting with stats
        stats = await db.get_dashboard_stats()
        await websocket.send_json({
            "type": "init",
            "stats": stats
        })

        while True:
            # Receive message from queue manager or shutdown sentinel
            event = await subscriber_queue.get()
            if event is None:
                break
            await websocket.send_json(event)
    except (WebSocketDisconnect, asyncio.CancelledError):
        pass
    finally:
        queue_manager.unsubscribe(subscriber_queue)
