"""
Native Windows Desktop Launcher for Telegram Media Uploader.
Wraps the shared FastAPI + Telethon + FFmpeg engine inside an Edge WebView2 window
(with automatic default-browser fallback) and stores all user data strictly under
%APPDATA%\\TelegramUploader\\data so updates never touch queues or sessions.
"""
import argparse
import ctypes
import json
import logging
import os
import socket
import sys
import threading
import time
import urllib.error
import urllib.request
import webbrowser
from pathlib import Path
from typing import Optional, Tuple


def _read_version_meta() -> Tuple[str, int]:
    candidates = []
    if getattr(sys, "_MEIPASS", None):
        candidates.append(Path(sys._MEIPASS) / "windows" / "version.json")
        candidates.append(Path(sys._MEIPASS) / "version.json")
    exe_dir = Path(sys.executable).resolve().parent
    candidates.extend([
        exe_dir / "version.json",
        Path(__file__).resolve().parent / "version.json",
    ])
    for c in candidates:
        try:
            if c.exists():
                data = json.loads(c.read_text(encoding="utf-8"))
                return str(data.get("version") or "1.7.0"), int(data.get("build") or 7)
        except Exception:
            continue
    return "1.7.0", 7


APP_VERSION, APP_BUILD = _read_version_meta()
APP_TITLE = f"Telegram Media Uploader — v{APP_VERSION} (Build {APP_BUILD})"


def get_data_dir() -> Path:
    env_dir = os.getenv("TELEGRAM_UPLOADER_DATA_DIR")
    if env_dir:
        d = Path(env_dir).expanduser().resolve()
    elif os.name == "nt" and os.getenv("APPDATA"):
        d = Path(os.environ["APPDATA"]) / "TelegramUploader" / "data"
    else:
        d = Path.home() / ".telegram_uploader_win" / "data"
    for sub in ("", "db", "uploads", "thumbs", "sessions", "reports"):
        (d / sub).mkdir(parents=True, exist_ok=True)
    return d


def configure_runtime_env(data_dir: Path):
    os.environ["TELEGRAM_UPLOADER_DATA_DIR"] = str(data_dir)

    # Ensure sys.stdout / sys.stderr exist in PyInstaller --windowed mode
    log_path = data_dir / "windows_launcher.log"
    if sys.stdout is None or sys.stderr is None:
        log_fp = open(log_path, "a", encoding="utf-8", buffering=1)
        if sys.stdout is None:
            sys.stdout = log_fp
        if sys.stderr is None:
            sys.stderr = log_fp

    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
        handlers=[logging.FileHandler(log_path, encoding="utf-8")],
        force=True,
    )

    # Ensure bundled root/bin directories are discoverable (imports + ffmpeg.exe)
    extra_paths = []
    if getattr(sys, "_MEIPASS", None):
        meipass = Path(sys._MEIPASS)
        extra_paths.extend([str(meipass), str(meipass / "bin")])
        if str(meipass) not in sys.path:
            sys.path.insert(0, str(meipass))
    exe_dir = Path(sys.executable).resolve().parent
    extra_paths.extend([str(exe_dir), str(exe_dir / "bin")])

    repo_root = Path(__file__).resolve().parent.parent
    if (repo_root / "app" / "main.py").exists() and str(repo_root) not in sys.path:
        sys.path.insert(0, str(repo_root))

    current_path = os.environ.get("PATH", "")
    os.environ["PATH"] = os.pathsep.join(extra_paths + [current_path])


def fetch_status(port: int, timeout: float = 1.5) -> Optional[dict]:
    url = f"http://127.0.0.1:{port}/api/status"
    try:
        with urllib.request.urlopen(url, timeout=timeout) as resp:
            if resp.status == 200:
                payload = json.loads(resp.read().decode("utf-8"))
                if isinstance(payload, dict) and "auth" in payload and "config" in payload:
                    return payload
    except (urllib.error.URLError, TimeoutError, OSError, ValueError):
        return None
    return None


def is_port_free(port: int) -> bool:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            s.bind(("0.0.0.0", port))
            return True
        except OSError:
            return False


def choose_port(preferred: int = 8080) -> int:
    if is_port_free(preferred):
        return preferred
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("0.0.0.0", 0))
        return int(s.getsockname()[1])


def open_folder(path: Path):
    path.mkdir(parents=True, exist_ok=True)
    if os.name == "nt":
        os.startfile(str(path))  # type: ignore[attr-defined]
    else:
        webbrowser.open(path.as_uri())


def ask_yes_no(title: str, message: str) -> bool:
    if os.name == "nt":
        MB_YESNO = 0x04
        MB_ICONWARNING = 0x30
        IDYES = 6
        return ctypes.windll.user32.MessageBoxW(0, message, title, MB_YESNO | MB_ICONWARNING) == IDYES
    return True


def show_info(title: str, message: str):
    if os.name == "nt":
        MB_OK = 0x00
        MB_ICONINFORMATION = 0x40
        ctypes.windll.user32.MessageBoxW(0, message, title, MB_OK | MB_ICONINFORMATION)
    else:
        print(f"{title}: {message}")


def start_backend_thread(port: int):
    import uvicorn
    from app.main import app as fastapi_app

    config = uvicorn.Config(
        fastapi_app,
        host="0.0.0.0",
        port=port,
        log_config=None,
        access_log=False,
    )
    server = uvicorn.Server(config)
    thread = threading.Thread(target=server.run, name="telegram-uploader-server", daemon=True)
    thread.start()
    return server, thread


def wait_until_ready(port: int, timeout: float = 25.0) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if fetch_status(port, timeout=1.0) is not None:
            return True
        time.sleep(0.35)
    return False


def run_browser_fallback(url: str, server, port: int):
    webbrowser.open(url)
    show_info(
        APP_TITLE,
        f"Opened Telegram Media Uploader in your browser:\n{url}\n\n"
        "Tip: Install Microsoft Edge WebView2 Runtime to use the embedded desktop window.\n"
        "Close this dialog to stop the background server.",
    )
    if server is not None:
        server.should_exit = True


def main():
    parser = argparse.ArgumentParser(description=APP_TITLE)
    parser.add_argument("--port", type=int, default=8080, help="Preferred local HTTP port (default: 8080)")
    parser.add_argument("--headless", action="store_true", help="Run server only and open default browser")
    parser.add_argument("--open-data", action="store_true", help="Open the persistent data folder and exit")
    parser.add_argument("--version", action="store_true", help="Print version and exit")
    args = parser.parse_args()

    if args.version:
        print(f"Telegram Media Uploader v{APP_VERSION} (Build {APP_BUILD})")
        return

    data_dir = get_data_dir()
    if args.open_data:
        open_folder(data_dir)
        return

    configure_runtime_env(data_dir)
    logger = logging.getLogger("windows_launcher")
    logger.info("Starting %s | data_dir=%s", APP_TITLE, data_dir)

    attached_external = False
    server = None
    port = args.port

    # Reuse already running local Telegram Uploader instance cleanly
    if fetch_status(port, timeout=1.2) is not None:
        attached_external = True
        logger.info("Attached to existing server on port %d", port)
    else:
        port = choose_port(args.port)
        server, _thread = start_backend_thread(port)
        if not wait_until_ready(port, timeout=25.0):
            show_info(
                APP_TITLE,
                f"Backend server failed to start within 25s.\nCheck log file:\n{data_dir / 'windows_launcher.log'}",
            )
            if server is not None:
                server.should_exit = True
            sys.exit(1)

    url = f"http://127.0.0.1:{port}"
    if args.headless:
        run_browser_fallback(url, server, port)
        return

    try:
        import webview  # type: ignore
    except Exception as exc:
        logger.warning("pywebview unavailable (%s); falling back to browser.", exc)
        run_browser_fallback(url, server, port)
        return

    window = webview.create_window(
        title=APP_TITLE,
        url=url,
        width=1260,
        height=840,
        min_size=(920, 620),
        confirm_close=False,
    )

    def _on_closing():
        st = fetch_status(port, timeout=1.0)
        active = int(((st or {}).get("stats") or {}).get("active_tasks") or 0)
        if active > 0:
            return ask_yes_no(
                APP_TITLE,
                f"{active} upload(s) are currently running or queued.\n\n"
                "All uploaded chunks stay safely saved in your data folder and resume next time.\n"
                "Close Telegram Uploader now?",
            )
        return True

    window.events.closing += _on_closing

    menu_items = None
    try:
        from webview.menu import Menu, MenuAction  # type: ignore

        menu_items = [
            Menu(
                "File",
                [
                    MenuAction("Open Data Folder", lambda: open_folder(data_dir)),
                    MenuAction("Open Reports Folder", lambda: open_folder(data_dir / "reports")),
                    MenuAction("Open in Default Browser", lambda: webbrowser.open(url)),
                    MenuAction(
                        "About Telegram Uploader",
                        lambda: show_info(
                            APP_TITLE,
                            f"Telegram Media Uploader v{APP_VERSION} (Build {APP_BUILD})\n"
                            "Windows x64 Standalone Desktop App\n\n"
                            f"Data folder:\n{data_dir}\n\n"
                            "Developer: Amol Vasant Bharambe (@amolvbharambe)\n"
                            "Includes parallel MTProto sockets, live QoS, strict delivery order,\n"
                            "session reports, AMOLED/Light/Dark themes, and full Queue history.",
                        ),
                    ),
                    MenuAction("Quit", lambda: window.destroy()),
                ],
            )
        ]
    except Exception as menu_err:
        logger.debug("Optional menu unavailable: %s", menu_err)

    try:
        start_kwargs = {"gui": "edgechromium", "debug": False}
        if menu_items is not None:
            start_kwargs["menu"] = menu_items
        webview.start(**start_kwargs)
    except Exception as exc:
        logger.warning("Edge WebView2 launch failed (%s); falling back to browser.", exc)
        run_browser_fallback(url, server, port)
    finally:
        if server is not None and not attached_external:
            logger.info("Shutting down local backend server cleanly...")
            server.should_exit = True
            time.sleep(0.4)


if __name__ == "__main__":
    main()
