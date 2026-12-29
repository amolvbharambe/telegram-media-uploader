import os
import sys
import json
import base64
import subprocess
from pathlib import Path
from typing import Dict, Any, Optional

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

# Provide your own api_id & api_hash from https://my.telegram.org in Settings (or TELEGRAM_API_ID / TELEGRAM_API_HASH env vars).
DEFAULT_API_ID: Optional[int] = None
DEFAULT_API_HASH: str = ""

KEYCHAIN_SERVICE = "com.telegram.uploader.mac"
KEYCHAIN_MARKER = "__keychain__"
_KEYCHAIN_B64_PREFIX = "b64:"
_SENSITIVE_CONFIG_KEYS = ("bot_token", "api_hash")


def _keychain_enabled() -> bool:
    if sys.platform != "darwin":
        return False
    if os.getenv("TELEGRAM_UPLOADER_DISABLE_KEYCHAIN") == "1":
        return False
    if "unittest" in sys.modules:
        return False
    return os.path.exists("/usr/bin/security")


def _keychain_get(account: str) -> Optional[str]:
    if not _keychain_enabled():
        return None
    try:
        res = subprocess.run(
            ["/usr/bin/security", "find-generic-password", "-s", KEYCHAIN_SERVICE, "-a", account, "-w"],
            capture_output=True,
            text=True,
            timeout=5,
        )
        if res.returncode != 0:
            return None
        raw = res.stdout.strip()
        if raw.startswith(_KEYCHAIN_B64_PREFIX):
            return base64.b64decode(raw[len(_KEYCHAIN_B64_PREFIX):]).decode("utf-8")
        return raw
    except Exception:
        return None


def _keychain_set(account: str, secret_value: str) -> bool:
    if not _keychain_enabled() or not secret_value:
        return False
    try:
        encoded = _KEYCHAIN_B64_PREFIX + base64.b64encode(secret_value.encode("utf-8")).decode("ascii")
        # Pass via stdin (`security -i`) so secrets NEVER appear on process argv / shell history
        cmd = f'add-generic-password -U -s "{KEYCHAIN_SERVICE}" -a "{account}" -w "{encoded}"\n'
        res = subprocess.run(
            ["/usr/bin/security", "-i"],
            input=cmd,
            capture_output=True,
            text=True,
            timeout=5,
        )
        return res.returncode == 0
    except Exception:
        return False


def _keychain_delete(account: str) -> None:
    if not _keychain_enabled():
        return
    try:
        subprocess.run(
            ["/usr/bin/security", "delete-generic-password", "-s", KEYCHAIN_SERVICE, "-a", account],
            capture_output=True,
            text=True,
            timeout=5,
        )
    except Exception:
        pass


def _write_config_secure(data: Dict[str, Any]) -> None:
    with open(CONFIG_FILE, "w", encoding="utf-8") as f:
        json.dump(data, f, indent=2)
    try:
        os.chmod(CONFIG_FILE, 0o600)
    except OSError:
        pass

DEFAULT_CONFIG: Dict[str, Any] = {
    "api_id": DEFAULT_API_ID,
    "api_hash": DEFAULT_API_HASH,
    "bot_token": None,
    "phone": None,
    "auth_mode": "bot",  # "bot" or "user"
    "chunk_size_kb": 512,  # 128, 256, 512
    "max_concurrent_chunks": 6,
    "parallel_mtproto_sockets": 3,  # 1-8 parallel MTProto TCP senders per file
    "max_simultaneous_files": 1,  # 1-4 concurrent files uploading at once
    "max_global_rpcs": 12,  # 4-24 global in-flight Save*FilePart RPCs across all files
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
    "notify_chat_id": "",
    "notify_on_file_done": False,
    "notify_on_session_done": True,
    "notify_on_cache_cleared": True,
    "notify_on_error": True,
    "host": "0.0.0.0",
    "port": 8080
}

def load_config() -> Dict[str, Any]:
    cfg = DEFAULT_CONFIG.copy()
    raw_disk: Dict[str, Any] = {}
    if CONFIG_FILE.exists():
        try:
            with open(CONFIG_FILE, "r", encoding="utf-8") as f:
                saved = json.load(f)
                if isinstance(saved, dict):
                    raw_disk = dict(saved)
                    cfg.update(saved)
        except Exception as e:
            print(f"Warning: Failed to load config from {CONFIG_FILE}: {e}")

    # Load or transparently migrate sensitive keys via macOS Keychain (never logs secrets)
    if _keychain_enabled():
        migrated_disk = False
        for key in _SENSITIVE_CONFIG_KEYS:
            val = raw_disk.get(key)
            if val == KEYCHAIN_MARKER:
                secret = _keychain_get(key)
                if secret is not None:
                    cfg[key] = secret
                else:
                    cfg[key] = "" if key == "api_hash" else None
            elif isinstance(val, str) and val.strip():
                if _keychain_set(key, val):
                    raw_disk[key] = KEYCHAIN_MARKER
                    migrated_disk = True
        if migrated_disk:
            try:
                _write_config_secure(raw_disk)
            except Exception:
                pass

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
    disk_cfg = dict(cfg)
    if _keychain_enabled():
        for key in _SENSITIVE_CONFIG_KEYS:
            val = disk_cfg.get(key)
            if not val:
                if key in new_config:
                    _keychain_delete(key)
                continue
            if isinstance(val, str) and val != KEYCHAIN_MARKER and _keychain_set(key, val):
                disk_cfg[key] = KEYCHAIN_MARKER
    _write_config_secure(disk_cfg)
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
