import os
import json
from pathlib import Path
from typing import Dict, Any

BASE_DIR = Path(__file__).resolve().parent.parent
_env_data_dir = os.getenv("TELEGRAM_UPLOADER_DATA_DIR")
DATA_DIR = Path(_env_data_dir).expanduser().resolve() if _env_data_dir else (BASE_DIR / "data")
DB_DIR = DATA_DIR / "db"
UPLOADS_DIR = DATA_DIR / "uploads"
THUMBS_DIR = DATA_DIR / "thumbs"
SESSIONS_DIR = DATA_DIR / "sessions"
CONFIG_FILE = DATA_DIR / "config.json"

for directory in [DATA_DIR, DB_DIR, UPLOADS_DIR, THUMBS_DIR, SESSIONS_DIR]:
    directory.mkdir(parents=True, exist_ok=True)

DEFAULT_API_ID = 2040
DEFAULT_API_HASH = "b18441a1ff607e10a989891a5462e627"

DEFAULT_CONFIG: Dict[str, Any] = {
    "api_id": DEFAULT_API_ID,
    "api_hash": DEFAULT_API_HASH,
    "bot_token": None,
    "phone": None,
    "auth_mode": "bot",  # "bot" or "user"
    "chunk_size_kb": 512,  # 128, 256, 512
    "max_concurrent_chunks": 4,
    "parallel_mtproto_sockets": 3,  # 1-4 parallel MTProto TCP senders per file
    "max_simultaneous_files": 1,  # 1-4 concurrent files uploading at once
    "speed_limit_mbps": 0.0,  # 0 = unlimited, >0 = live QoS cap in MB/s
    "strict_delivery_order": True,  # Keep Telegram chat order even after retries
    "include_filename_in_caption": True,  # Always show filename in Telegram caption
    "default_target_chat": "",
    "default_chat_title": "",
    "max_retries": 10,
    "retry_base_delay": 2.0,
    "retry_max_delay": 60.0,
    "auto_resume_on_startup": True,
    "queue_paused": False,
    "auto_delete_local_on_finish": False,
    "auto_clear_task_cache": True,
    "auto_split_large_files": True,
    "split_size_mb": 1900,
    "sync_channel_id": "",
    "host": "0.0.0.0",
    "port": 8080
}

def load_config() -> Dict[str, Any]:
    cfg = DEFAULT_CONFIG.copy()
    if CONFIG_FILE.exists():
        try:
            with open(CONFIG_FILE, "r", encoding="utf-8") as f:
                saved = json.load(f)
                cfg.update(saved)
        except Exception as e:
            print(f"Warning: Failed to load config from {CONFIG_FILE}: {e}")
    
    # Environment variables override config file if present
    env_api_id = os.getenv("TELEGRAM_API_ID")
    if env_api_id:
        try:
            cfg["api_id"] = int(env_api_id)
        except ValueError:
            pass
    if os.getenv("TELEGRAM_API_HASH"):
        cfg["api_hash"] = os.getenv("TELEGRAM_API_HASH")
    if os.getenv("TELEGRAM_BOT_TOKEN"):
        cfg["bot_token"] = os.getenv("TELEGRAM_BOT_TOKEN")
    if os.getenv("TELEGRAM_PHONE"):
        cfg["phone"] = os.getenv("TELEGRAM_PHONE")

    return cfg

def save_config(new_config: Dict[str, Any]) -> Dict[str, Any]:
    cfg = load_config()
    cfg.update(new_config)
    with open(CONFIG_FILE, "w", encoding="utf-8") as f:
        json.dump(cfg, f, indent=2)
    return cfg

DB_PATH = DB_DIR / "uploader.db"


def resolve_uploads_path(stored_path: str) -> str:
    """Resolves moved/migrated data/uploads paths against the active UPLOADS_DIR."""
    if not stored_path:
        return stored_path
    if os.path.exists(stored_path):
        return stored_path
    normalized = stored_path.replace("\\", "/")
    marker = "/data/uploads/"
    alt_marker = "/uploads/"
    rel = None
    if marker in normalized:
        rel = normalized.split(marker, 1)[1].lstrip("/")
    elif normalized.startswith("uploads/"):
        rel = normalized[len("uploads/"):].lstrip("/")
    elif alt_marker in normalized:
        candidate_rel = normalized.split(alt_marker, 1)[1].lstrip("/")
        if candidate_rel and (UPLOADS_DIR / candidate_rel).exists():
            rel = candidate_rel
    if rel:
        candidate = UPLOADS_DIR / rel
        if candidate.exists():
            return str(candidate)
    return stored_path
