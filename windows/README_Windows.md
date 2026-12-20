# Telegram Media Uploader — Windows x64 Guide (`v1.7.0 Build 7`)

- **Version:** `v1.7.0` (`Build 7`) — Windows 10/11 (`x64`)
- **Features:** Identical to Mac/Web `v1.7.0 Build 7` (parallel MTProto sockets, simultaneous file uploads, live QoS speed limit, strict Telegram delivery order + Skip Hold, filename captions, `#1/#2/#3` sort order, bulk Cancel Queued, sticky destination chat, per-session `.txt/.csv/.json` reports, Date/Search/Group/Compact Table filters, Always-in-Sight Active Upload Dock, **AMOLED `#000000` / Light / Dark / System themes**, daily reminder, About, History, Tips & `?` Help).

---

## 1. Install on Windows 10/11 (`x64`)
- **Option A — Setup Installer (`_Setup.exe`, Recommended):**
  1. Download `TelegramUploader_v1.7.0_Build7_Windows_x64_Setup.exe`.
  2. If Windows SmartScreen pops up (*"Windows protected your PC"* — normal for personal unsigned builds), click **More info → Run anyway**.
  3. Installs per-user under `%LOCALAPPDATA%\Programs\Telegram Uploader` (no Admin password needed).
- **Option B — Portable ZIP (`.zip`, No Install):**
  1. Extract `TelegramUploader_v1.7.0_Build7_Windows_x64.zip`.
  2. Open `TelegramUploader\TelegramUploader.exe`.

## 2. Where Your Data & Reports Are Saved
- **Persistent Data Folder** *(never wiped by updates/uninstall)*:
  `%APPDATA%\TelegramUploader\data\`
  - Config & queue DB: `config.json`, `db\uploader.db`
  - Telegram session: `sessions\`
  - Session reports: `reports\session_*.{txt,csv,json}`
- Shortcut inside app menu: **File → Open Data Folder** / **Open Reports Folder**.

## 3. Optional Recommended Extras
- **Install FFmpeg (for instant streaming MP4 `+faststart` & playable video splitting):**
  Open **Windows Terminal / PowerShell** and run:
  ```powershell
  winget install Gyan.FFmpeg
  ```
  Restart Telegram Uploader once installed (it auto-detects WinGet FFmpeg).
- **WebView2 Runtime:** Built into Windows 11 and modern Windows 10. If missing, the app automatically opens in your default web browser.
- **Windows Firewall prompt:** Allow local/private network access once if you sync groups/history with the Android app over Wi-Fi (`:8080`).

## 4. Build Yourself at 0 AI Tokens
### A. On GitHub Actions (Free Cloud `.exe` Build)
1. Audit locally on Mac **before** pushing to your public repo:
   ```bash
   ~/.gemini/bin/releaseguard audit /Users/abharamb/.gemini/antigravity/scratch/telegramuploader
   ```
2. Push your reviewed changes, then open **GitHub → Actions → Build Windows App (x64) → Run workflow**.
3. Download **`TelegramUploader-v1.7.0-Build7-Windows-x64`** (contains both `.zip` and `_Setup.exe`).

### B. Locally on Any Windows 10/11 PC (`PowerShell`)
```powershell
powershell -ExecutionPolicy Bypass -File windows\build_windows_app.ps1
```
Output lands in `windows\dist_release\`.
