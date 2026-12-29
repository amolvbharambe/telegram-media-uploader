# Third-Party Licenses & Attribution — Telegram Media Uploader

Telegram Media Uploader is an **independent hobby / open-source project** licensed under the [MIT License](LICENSE). It is **not** affiliated with, endorsed by, or sponsored by Telegram Messenger Inc. or Telegram FZ-LLC. "Telegram" is a trademark of its respective owner.

This project uses the following third-party open-source libraries and external tools:

---

## 1. Android App (`android/`)

### Bundled via Gradle Dependencies
| Library | License | Notes |
| --- | --- | --- |
| **AndroidX / Jetpack Compose / Material 3 / Lifecycle / WorkManager / DocumentFile** | Apache-2.0 | UI, background uploads, and Storage Access Framework helpers. |
| **Kotlin Standard Library & Coroutines** | Apache-2.0 | Language runtime and async concurrency. |
| **OkHttp (`com.squareup.okhttp3:okhttp`)** | Apache-2.0 | Streaming HTTP/HTTPS client with DoH fallback. |

### Optional Self-Built Native Libraries (`full` Flavor Only — Git-Ignored)
The repository does **not** commit prebuilt `.so` binaries or generated TDLib Java wrappers. Users who run `android/setup_tdlib_arm64.sh` compile these locally from official upstream sources into git-ignored `android/app/src/full/`:

| Library | License | Source / Notes |
| --- | --- | --- |
| **TDLib (`libtdjni.so`)** | Boost Software License 1.0 (`BSL-1.0`) | Built from official [tdlib/td](https://github.com/tdlib/td) for `arm64-v8a` (16 KB page-aligned via NDK r28+). |
| **OpenSSL (`3.3.0`, statically linked into `libtdjni.so`)** | Apache-2.0 | Built from official [openssl/openssl](https://github.com/openssl/openssl) (`no-shared`, `arm64-v8a`). |

> **Redistribution note:** If you distribute a prebuilt **Full** APK containing `libtdjni.so` (e.g., on a GitHub Release), retain this file and include the `BSL-1.0` (TDLib) and `Apache-2.0` (OpenSSL) notices alongside your release notes.

---

## 2. Desktop / Backend (`app/`, `cli.py`, `macos/`, `windows/`)

| Library (`requirements.txt`) | License | Notes |
| --- | --- | --- |
| **Telethon** | MIT | MTProto client library. |
| **cryptg** | CC0-1.0 | Fast C/Rust cryptographic helper for Telethon. |
| **FastAPI** | MIT | Local REST API & WebSocket server. |
| **Uvicorn** | BSD-3-Clause | ASGI server. |
| **websockets** | BSD-3-Clause | WebSocket transport. |
| **python-multipart** | Apache-2.0 | Multipart file uploads. |
| **aiofiles** | Apache-2.0 | Async file I/O. |
| **aiosqlite** | MIT | Async SQLite persistence. |
| **Pillow** | HPND (MIT-CMU) | Image metadata / thumbnail handling. |
| **python-dotenv** | BSD-3-Clause | `.env` configuration loader. |
| **requests** | Apache-2.0 | Telegram Bot API push requests. |
| **httpx** | BSD-3-Clause | Async HTTP / test client. |
| **hachoir** | GPL-2.0-only | Media metadata parser (installed dynamically into local virtualenv; not statically linked into macOS Swift binary). |

### Windows Packaging (`windows/requirements-windows.txt`)
When building Windows packages via `windows/build_windows_app.ps1` / GitHub Actions, PyInstaller, `pywebview`, and Inno Setup are used as build/runtime tools under their respective upstream licenses (GPL-with-exception / BSD-3-Clause / Inno Setup License).

### External User-Installed System Tool
| Tool | License | Notes |
| --- | --- | --- |
| **FFmpeg / ffprobe** | LGPL-2.1+ / GPL (build-dependent) | **Not bundled** in the repository or macOS `.app`. Invoked optionally from the user's system `PATH` for lossless `-c copy -movflags +faststart` remuxing and media probing. |
