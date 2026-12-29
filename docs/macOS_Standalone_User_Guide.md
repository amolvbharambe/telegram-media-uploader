# Telegram Media Uploader — Standalone macOS User & Persistence Guide

**App Version:** `v1.10.0 (Build 17)` (Apple Silicon `arm64` default; Intel `x86_64` optional)  
**Target Platforms:** macOS 13.0 (Ventura) or newer — Apple Silicon (`M1 / M2 / M3 / M4`) & Intel (`x86_64`)

---

## 1. What "Standalone Mode" Means (In Plain English)

You do **not** need a terminal window, developer workspace, or background script running before opening **Telegram Uploader**.

When you double-click **Telegram Uploader.app** in your Mac's **Applications** folder:
1. The app starts its own upload engine automatically in the background on network door (`port`) **`8080`**.
2. All of your uploads, queues, paused tasks, saved Telegram groups, bot token/session, and staged split files are stored safely inside your Mac's standard app data folder:
   `~/Library/Application Support/TelegramUploader/data/`
3. When you quit the app (`Cmd + Q`) or restart your Mac, nothing is lost — reopening **Telegram Uploader.app** restores your entire queue, picks up interrupted uploads from the last completed chunk, and keeps your saved groups ready.

---

## 2. Which macOS Download Should You Use?

Check which processor your Mac has before choosing a download:
- **Where:** Click the **Apple logo (``)** at the top-left corner of your screen -> **About This Mac**.
- **What to look for:**
  - If it says **`Chip: Apple M1`**, **`M2`**, **`M3`**, **`M4`**, etc. -> download **`Telegram-Uploader-macOS-AppleSilicon.zip`**.
  - If it says **`Processor: ... Intel ...`** -> download **`Telegram-Uploader-macOS-Intel.zip`**.

| Edition | File Name | For Macs With |
| :--- | :--- | :--- |
| **Apple Silicon (`arm64`, default)** | `TelegramUploader_v1.10.0_Build17_macOS_AppleSilicon.{dmg,pkg,zip}` | M1, M2, M3, M4 Macs (2020 and newer) |
| **Intel (`x86_64`, optional)** | `TelegramUploader_v1.10.0_Build17_macOS_Intel.{dmg,pkg,zip}` | Older Intel-based Macs (built via `./build_all.sh --mac-only --arch x86_64`) |

---

## 3. First-Time Installation on Any Mac

### Step A: Install Python 3 and FFmpeg (One-Time Setup)
The macOS app keeps the download small (~1 MB) by using Python 3 and FFmpeg on your Mac for MTProto uploads and lossless video fast-start optimization.

- **Where:** Open the **Terminal** app (`Applications` -> `Utilities` -> `Terminal`).
- **What it does:** Installs Python 3 (`3.10+`) and FFmpeg so the standalone engine can create its own isolated environment on first launch.
- **How:** If you use Homebrew, paste this single command and press **Return**:

```bash
brew install python ffmpeg
```

*(If Homebrew is not installed yet, install it first from `https://brew.sh`, or install Python 3.10+ from `https://www.python.org/downloads/macos/`.)*

### Step B: Install Telegram Uploader into Applications
1. Double-click the downloaded `.zip` file (`AppleSilicon` or `Intel`) in **Downloads** to extract **`Telegram Uploader.app`**.
2. Drag **`Telegram Uploader.app`** into your Mac's **`Applications`** folder.

### Step C: Allow Open-Source App on First Launch (macOS Gatekeeper)
Because this open-source app uses a free local signature instead of a paid Apple Developer certificate, macOS asks once to confirm you trust it:
1. Open **Finder** -> **`Applications`**.
2. **Right-click** (or **Control-click**) **`Telegram Uploader.app`** -> click **Open**.
3. If macOS says *"Apple could not verify..."*: open **System Settings** -> **Privacy & Security**, scroll down, click **Open Anyway**, and confirm **Open**.
4. When macOS asks *"Allow Telegram Uploader to find devices on local networks?"*, click **Allow** so your Android phone on home Wi-Fi can discover the Mac app automatically.

> **First Launch Wait:** On your very first launch only (requires internet), you will see *"First launch setup: creating standalone Python environment..."* for ~20–40 seconds while Telethon and speed libraries (`cryptg`) install inside `~/Library/Application Support/TelegramUploader/venv`. Every launch after that opens immediately in seconds.

---

## 4. Keeping Your Upload Queue Across Restarts

### Closing the Window vs. Quitting the App
- **Red Close Button (`X`) — Uploads Keep Running:** Clicking the red `X` hides the main window while uploads keep running silently in the background. Look for **`⚡ TG (N)`** in the top-right Mac Menu Bar and the badge on the Dock icon. Click the Dock icon or Menu Bar -> **Show Window** anytime to bring the window back.
- **Quitting (`Cmd + Q` or Menu Bar -> `Quit Telegram Uploader`):** Safely pauses active chunk transfers, flushes every completed chunk and database change into `uploader.db`, and shuts down the engine cleanly.

### What Is Preserved Every Time You Restart or Reboot?
Reopening **Telegram Uploader.app** restores:
1. **All Queued & Interrupted Uploads (`uploader.db`):** Files that were `queued` or mid-upload (`uploading`) automatically resume from the exact `256 KB` / `512 KB` chunk where they stopped (`task_parts` table).
2. **Paused Uploads & Master Pause (`config.json`):** If you clicked **Master Pause** (`queue_paused: true`) or paused individual files, they stay paused after restarting until you click **Resume All** (or **▶ Resume**).
3. **Bot Login & Saved Groups (`sessions/` + `known_dialogs`):** Your Telegram bot/user session (`telegram_uploader.session`) and all discovered groups/channels stay logged in and ready.
4. **Split Settings & Staged Files (`uploads/`):** Free-Telegram `1900 MB` splitting preferences and queued staged files remain protected from accidental deletion until finished or cancelled.
5. **Sleep & App Nap Protection:** While uploads are actively running, the Mac app automatically keeps macOS from putting the upload engine into App Nap or idle system sleep, and lets your Mac sleep normally once the queue finishes.

---

## 5. Moving Your Data to a New Mac (Backup & Restore)

All of your app state lives in one self-contained folder:
`~/Library/Application Support/TelegramUploader/data/`

- **Quickest way to open it:** Click **TG** in the Mac Menu Bar (or **Telegram Uploader** menu bar at top) -> **Open Active Data Folder**.
- **Two-folder check (important!):** The installed `.app` uses **`~/Library/Application Support/TelegramUploader/data/`** (**Standalone**). Running `run.sh` from a source repo uses `<repo>/data/` (**External `:8080`**). Check the **Menu Bar** or **Settings → Storage & Upload Cache → Active Data Folder** to see which folder and reclaimable cache size are active right now.
- **Moving to another Mac:** Quit **Telegram Uploader.app** (`Cmd + Q`), copy that entire `data` folder to `~/Library/Application Support/TelegramUploader/data` on the new Mac, and open **Telegram Uploader.app**. Queued staged file paths inside `data/uploads/` automatically update to the new location on startup.

---

## 6. Syncing With the Android App (Wi-Fi or Private Telegram Cloud)

### Option A — Private Telegram Cloud Sync (Works Anywhere, No Wi-Fi / Tailscale Needed)
Sync your groups, hidden chats, group migrations, and completed upload history between your Mac and Android phone over any internet connection (home Wi-Fi or cellular data) using **1 private Telegram channel or group**:

1. **Create 1 Private Channel (or Group) in Telegram:**
   - Open Telegram -> create a **New Channel** -> set Channel Type to **Private**.
2. **Make Your Bot an Admin:**
   - Open the private channel -> **Administrators** -> **Add Admin** -> select your bot (`@YourBotUsername`).
   - Enable **Post Messages**, **Edit Messages of Others**, and **Pin Messages** (if using a private Group, enable **Pin Messages**).
3. **Find the Channel's `-100...` Chat ID:**
   - Send one test message (e.g. `sync`) in that channel, or forward a message from it to `@userinfobot` / `@RawDataBot` to copy its numeric ID starting with `-100` (for example `-1001234567890`).
4. **Enable on Mac & Android:**
   - **Where (Mac):** Open **Telegram Uploader** -> **Telegram & Settings** tab -> scroll to **Private Telegram Cloud Sync (No Wi-Fi Needed)** -> paste `-1001234567890` -> click **Save & Sync via Telegram Cloud**.
   - **Where (Android):** Open **Telegram Uploader** -> **Settings** tab -> **Private Telegram Cloud Sync (No Wi-Fi Needed)** -> paste the exact same `-1001234567890` -> tap **Save & Sync via Telegram Cloud**.
5. **What It Syncs Safely:**
   - Both apps read and update one compressed pinned file (`telegram_uploader_sync.json.gz`) automatically when refreshing groups or finishing uploads.
   - Newer edits and hidden-chat deletions are never overwritten by older devices, and **bot tokens, API keys, and login sessions are never stored inside the sync file**.

### Option B — Direct Local Wi-Fi / Tailscale Sync
The standalone Mac engine also listens on **`0.0.0.0:8080`** and advertises itself via **Apple Bonjour (`_telegramuploader._tcp`)** automatically.
- Make sure your Mac and Android phone are on the **same Wi-Fi network** (not Guest/AP-isolated Wi-Fi) or Tailscale.
- Open **Telegram Uploader** on Android -> **Settings** -> **Sync Groups & History from Mac App** -> leave blank to auto-discover on Wi-Fi (or enter `http://<mac-ip>:8080`).

---

## 7. Zero-Token Troubleshooting & Build Commands (Mac Terminal)

Use these copy-paste one-line commands in **Terminal** whenever you want to inspect the standalone app or rebuild installers locally without using AI tokens:

**Check whether the standalone upload engine is running and connected:**
```bash
curl -s http://127.0.0.1:8080/api/status
```

**View the last 50 lines of the standalone engine log:**
```bash
tail -n 50 "$HOME/Library/Application Support/TelegramUploader/backend.log"
```

**Verify your installed Mac app's chip architecture (`arm64` for Apple Silicon or `x86_64` for Intel):**
```bash
file "/Applications/Telegram Uploader.app/Contents/MacOS/TelegramUploader"
```

**Rebuild the default Apple Silicon (`arm64`) standalone installers from source (pass `all` or `x86_64` for Intel):**
```bash
./macos/build_macos_app.sh arm64
```

**Update `/Applications/Telegram Uploader.app` safely (uses timestamped Trash folder, preserves all live data & queues):**
```bash
osascript -e 'quit app "Telegram Uploader"' ; d="$HOME/.Trash/old_app_$(date +%Y%m%d_%H%M%S)" && mkdir -p "$d" && ([ -e "/Applications/Telegram Uploader.app" ] && mv "/Applications/Telegram Uploader.app" "$d/" || echo "No previous copy") && ditto "macos/dist/Telegram Uploader.app" "/Applications/Telegram Uploader.app" && open "/Applications/Telegram Uploader.app"
```

**Install the rebuilt Android APK (`v1.14.0`, `Build 32`) on your phone (via `adb`):**
```bash
adb install -r "TelegramUploader_v1.14.0_Build32_Full_arm64-v8a_Personal.apk"
```
