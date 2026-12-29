# Telegram Media Uploader for Android — End-User Guide

**App Version:** `v1.14.0` (`Build 32`) — Dual Flavors: **Full** (`arm64-v8a` + TDLib) & **Lite** (zero native `.so` libs)  
**Requirements:** Android 8.0+ (`minSdk 26`, target Android 15 / `targetSdk 35`; `Full` flavor requires `arm64-v8a`)  
**Privacy:** 100% private & self-hosted — zero telemetry, zero ads, zero third-party cloud tracking.

> **Important:** You connect the app to **your own** private Telegram Bot (`@BotFather`) and/or personal `api_id` + `api_hash` (`my.telegram.org`). Sensitive credentials (`bot_token`, `mtproto_api_hash`, `tdlib_db_key`) stay on your phone encrypted with **Android Keystore (AES-256-GCM)** and are never uploaded anywhere else.

---

## 1. Install, Upgrade & Uninstall

### Installing the APK (First Time)
1. Choose **one** APK flavor (both share the same ID `com.telegram.uploader` for in-place upgrades):
   - **`TelegramUploader_v1.14.0_Build32_Full_arm64-v8a_Personal.apk`:** All 4 upload modes with **Native MTProto (TDLib)** default (**fixed `1.9 GB` safe cap** — no Mac needed).
   - **`TelegramUploader_v1.14.0_Build32_Lite_Personal.apk`:** Pure Kotlin/Java (0 `.so` libs), 3 modes (`Public Bot API ≤ 48 MB`, `Mac Relay ≤ 1.9 GB`, `Local Bot API Server ≤ 2 GB`).
2. Tap the downloaded `.apk` file on your Android phone.
3. If Android asks, enable **Install unknown apps** for your browser or file manager, then tap **Install**.
4. **Play Protect notice:** Community/sideloaded builds are signed with a developer key rather than distributed on Google Play, so Android Play Protect may show an *"Unknown developer"* or *"More details → Install anyway"* prompt. Only install APKs from sources you trust.
5. Open **Telegram Uploader** and tap **Allow** when asked for **Notifications** permission (used for live upload progress bars and optional daily summary reminders).

### Upgrading to a Newer Version
- Download the newer `TelegramUploader_vX.Y.Z_BuildN.apk` and tap it to install directly **over** the existing app.
- When both APKs use the same signing key, your saved Bot Token, groups, settings, and queue history are kept automatically.
- **Upgrade note (Debug vs. Release key):** Earlier community test builds use Android's debug signing key (`assembleDebug`). If a future release switches to a separate release keystore, Android will ask you to **uninstall the old app first** before installing the new one (and reconnect your Bot Token once).

### Uninstalling
- Long-press the **Telegram Uploader** icon → **App info** → **Uninstall**.
- Uninstalling deletes the local app, encrypted Bot Token, local upload queue, session reports, and temporary cache.
- **Never affected:** Photos/videos in your phone gallery and files already delivered to Telegram remain completely untouched.

---

## 2. First-Time Configuration (2 Minutes)

### Step A: Create Your Own Telegram Bot
1. Open **Telegram** and search for **`@BotFather`** (verified blue checkmark).
2. Send `/newbot` and follow the prompts (pick a display name and a username ending in `bot`).
3. Copy the private **Bot Token** that `@BotFather` sends you (example format: `1234567890:ABCdef...`). **Keep this token secret** — anyone with it can control your bot.

### Step B: Connect Your Bot in the App
1. Open **Telegram Uploader** → tap the **Settings** tab (bottom-right gear icon).
2. Under **Telegram Bot Authentication**, paste your **Bot Token**.
3. Tap **Connect & Test Bot**.
4. When successful, you will see `✅ Connected as: <your bot name> (@<bot_username>)`.

### Step C: Add Your Bot to a Telegram Group or Channel
1. In **Telegram**, create a private **Group** or **Channel** (or open an existing one).
2. Add your bot username as a **Member** (for groups) or **Admin** (required for channels and Private Cloud Sync).
3. Send `/start` or any short message inside that group once so Telegram's Bot API exposes the chat ID to your bot.
4. Back in **Telegram Uploader** → **Upload** tab → tap **🔄 Refresh Groups**.
5. **Tip if an older group does not appear:** Telegram's Bot API hides quiet groups after 24 hours. Type the group's numerical ID (usually starting with `-100...`) or `@channel_username` into **Target Chat ID or @channel** and tap **➕ Add**. Once added, the app remembers it permanently in local storage.

---

## 3. Complete Feature Walkthrough

### Upload Tab
- **Pick Photos/Videos** — opens Android's visual media picker (supports multi-select).
- **Browse Files** — opens Android's document picker for any file type (`.mp4`, `.mkv`, `.zip`, `.pdf`, raw photos, audio, archives).
- **Android Share Sheet** — share one or many files straight from your Gallery, Camera, or File Manager directly to **Telegram Uploader**.
- **Upload Sequence (Sort Order):** Tap a chip right under media selection before queueing:
  - `As Added`, `Date ↑` (oldest first), `Date ↓` (newest first), `A → Z` (natural order so `part2` comes before `part10`), `Z → A`, `Size ↑`, `Size ↓`.
  - Every item shows its sequence number (`#1`, `#2`, `#3...`) matching the exact order sent to Telegram.
- **Destination Chat / Group:**
  - Automatically remembers your last selected destination across restarts.
  - **🔄 Refresh Groups** fetches live groups + syncs from Cloud/Mac (if configured).
  - **🗑 Remove** hides unwanted entries from the dropdown without deleting Telegram history; **👁 Restore Hidden Group(s)** brings them back anytime.
- **Duplicate Scanner & Auto-Skip:**
  - Compares file names and byte sizes (plus faststart-remux video tolerance) against uploads from this phone and any synced Mac history.
  - Tap **⚡ Skip Duplicates** on the warning banner or leave **Auto-skip duplicate files** checked.
  - Tap **🔍 Check Duplicates** to see how many files are indexed for the selected destination — and delete extra copies (**🗑 Delete Extra Copy**) for indexed duplicate `#message IDs` when your bot has Admin Delete permission *(Bot API cannot read older unseen chat history)*.
- **Send as Original File / Document:**
  - Sends uncompressed bytes (`sendDocument`) preserving exact original resolution and file size.
  - **Automatic protection:** Images larger than `10 MB`, non-web formats (such as `HEIC`/`HEIF`/`DNG`/`RAW`), or ultra-high-resolution images where `width + height > 10,000 px` are routed as documents automatically so Telegram never rejects or compresses them.
- **Lossless Music & Audio Support:** Uploads `.mp3`, `.m4a`, `.flac`, `.wav`, `.ogg`, `.opus`, `.aac`, `.wma`, `.aiff`, `.alac`, `.ape`, and `.wv` with exact audio MIME types via `sendAudio` (bit-for-bit original quality, zero re-encoding).
- **Auto-Split Oversized Files & Rejoining (`RESTORE_INFO.txt` + `Join Split Parts`):**
  - **`📱 48 MB (Phone Bot)` (default for phone upload):** Splits files over 48 MB to stay safely under Telegram's 50 MB public Bot API limit. Videos use keyframe-aligned playable MP4 segments; audio/documents/other formats use lossless `.part001`, `.part002` binary parts **plus an auto-uploaded `<filename>.RESTORE_INFO.txt`** with SHA-256 checksums and 1-line Mac/Windows join commands. Starting in `v1.12.4`, splitting and SHA-256 hashing run in a background-safe runner (`UploadPrepManager`) with live part progress and a persistent inline status/error banner — switching tabs never cancels preparation.
  - **`🧩 Join Downloaded Split Parts` button (Upload tab):** Select all downloaded `.part001`, `.part002`… files (and optional `.RESTORE_INFO.txt`) → rebuilds the exact original file into `Downloads/TelegramUploader/Joined/` in the background and verifies SHA-256!
  - **`💾 1.9 GB (Free TG Export)`:** Splits huge files into `<= 1.9 GB` parts saved to `Downloads/TelegramUploader/` so you can upload them via **Free Telegram** on the companion Mac/Windows/Desktop app (which uses MTProto up to 2 GB).
- **Instant Video Streaming:** Videos uploaded in media mode send with `supports_streaming=true` so they play inline inside Telegram immediately. *(Note: On Android, standard `< 10 MB` `.jpg/.png` photos sent with "Send as Original File / Document" OFF may be compressed by Telegram; turn that toggle ON if you want exact uncompressed original photos. Audio and video are never re-encoded.)*

### Queue Tab
- **Top Pinned Bar & Active Mini-Bar:** Optional pinned stats strip (`Active`, `Done`, `Sent`) and slim live progress bar stay visible across all three tabs (`Upload`, `Queue`, `Settings`) while scrolling.
- **Background Uploads & Recovery:** Runs via Android `WorkManager` Foreground Service. Transient network drops (DNS hiccups, Wi-Fi loss, timeouts) pause in `retrying` mode without burning retry counts, and built-in **DNS-over-HTTPS (DoH)** fallback keeps `api.telegram.org` reachable if Private DNS breaks.
- **Queue Controls:**
  - Per-item **Pause**, **Resume**, **Retry**, **Cancel**, **⏭ Skip** (on retrying items), and confirmation-guarded **↻ Forget…** on completed cards (clears local history only so a deleted-in-Telegram file can be re-uploaded; never deletes Telegram messages or phone files).
  - Live **`MB/s • ETA`** speed readouts on Queue **Cards**, **Compact** rows, the pinned top active mini-bar, and the Android foreground notification (with bounded `WakeLock` + low-latency `WifiLock` for screen-off Wi-Fi speed).
  - Global **⏸ Pause All** / **▶ Resume All**.
  - **Retry Failed** / **Clear Failed** and **Clear Finished**.
  - **✕ Cancel Queued** safely cancels waiting/retrying items only (never deletes delivered Telegram messages or gallery originals).
- **Live QoS Speed Limit:** Tap `∞ Max`, `1 MB/s`, `2 MB/s`, `5 MB/s`, `10 MB/s`, or **Custom** (type any MB/s like `0.5`, `3`, or `15` and tap **Apply**) mid-upload to free bandwidth immediately without restarting.
- **Strict Telegram Delivery Order:** Keeps later queued files waiting if an earlier file fails and retries so message order in Telegram stays intact. Tap **⏭ Skip** on any retrying item to let later items go ahead immediately.
- **Search, Group, Compact View, Date & Status Filters:**
  - Search by filename, group name, caption, task ID, or Telegram `#message ID`.
  - Filter by **Group / Chat dropdown** and toggle **🗂 Compact ↔ 🃏 Cards** view.
  - Filter by Date (`All Dates`, `Today`, `Yesterday`, `7 Days`, or pick any date from the calendar), toggle **📌 Always Active** so live items stay visible while browsing past history, and filter by Status (`All`, `Active`, `Paused`, `Failed`, `Done`, `Cancelled`).
- **Session Reports:** Tap **📄 Session Reports** to generate and share plain-text `.txt` summaries (`.csv` and `.json` copies are also saved inside private app storage) showing completed, failed, cancelled, paused, and retried counts.

### Settings Tab
- **Telegram Bot Authentication:** Connect, test, or disconnect your Bot Token (encrypted with Android Keystore AES-256-GCM).
- **Private Telegram Cloud Sync (No Wi-Fi Needed):**
  - Syncs your group list, hidden/migrated group IDs, and completed upload history between Android and Mac/Desktop from anywhere using **1 private Telegram channel/group** where your bot is **Admin** with **Post, Edit & Pin Messages** permissions.
  - Stores only a compressed gzip index (`telegram_uploader_sync.json.gz`). **Your Bot Token is never uploaded.**
- **Local Wi-Fi / Mac App Sync:**
  - Leave the URL blank on the same trusted home Wi-Fi to auto-discover the Mac app via mDNS/Bonjour (`_telegramuploader._tcp`), or enter `http://<mac-ip>:8080`.
  - **Security note:** Local sync uses plain HTTP for LAN convenience — use only on trusted private Wi-Fi or a private VPN, never expose port `8080` directly to untrusted public networks.
- **Upload Transport Mode (One Active at a Time):**
  - **Native MTProto (TDLib `≤ 2 GB` / `1.9 GB` safe cap — Full APK only, default):** Enter your own `api_id` & `api_hash` from `my.telegram.org` (Keystore-encrypted), sign in with **Bot Token** or **Phone OTP + 2FA**, and upload up to `1.9 GB` directly with no Mac needed. *(If a Bot login reports `Chat not found`, send 1 message like `hi` in that group while this app is open so TDLib caches it. Automatic `getMessage` `404` checks unlock deleted files for re-upload.)*
  - **Public Bot API (`≤ 48 MB`):** Tuned `256/512/1024 KB` buffer + optional `1–3x` parallel parts when Strict Delivery Order is OFF.
  - **Mac Relay (`≤ 1.9 GB`):** Streams to your Mac app over trusted Wi-Fi/Tailscale, then polls `/api/tasks/{id}` for final Telegram delivery & `#msg ID`.
  - **Local Bot API Server (`≤ 2 GB`):** Points requests to your self-hosted `telegram-bot-api` server (trusted LAN/Tailscale only; non-LAN URLs automatically upgrade to `https://`).
- **Notifications Center & Telegram Bot Push:** Local history of the latest 500 redacted alerts (`File Done`, `Session Done`, `Cache Cleared`, `Errors`) with optional push to your Bot DM / channel (send `/start` once in the bot chat first).
- **Disk Space Breakdown & Safe Clear:** Exact byte-by-byte sizes across temp splits, protected active uploads, 1.9 GB export buffers, HTTP/external cache, session reports, SQLite DB (`Vacuum DB`), **TDLib Encrypted DB & Session (Protected)**, and encrypted prefs.
- **Upload & Cache Toggles:**
  - **Include filename in Telegram caption:** Blank captions become the filename; custom captions append `📎 <filename>` on a new line so inline videos/photos show filenames in Telegram.
  - **Strict Telegram delivery order:** Toggle ON/OFF globally.
  - **Auto-clear temp video cache on finish** + session-end cache sweep + automatic startup cleanup of unreferenced temp split/export files older than 10 minutes + manual **🧹 Clear Upload Cache** button (safely preserves files needed by active/paused uploads — gallery originals and delivered Telegram messages are untouched).
- **Appearance Themes & Custom Accent Palette:** `🌙 Dark`, `⬛ AMOLED (#000000)`, `☀️ Light`, and `🖥 System`, plus **6 Accent Color presets** (`Blue`, `Emerald`, `Purple`, `Amber`, `Rose`, `Cyan`) and a **`Custom #HEX`** picker.
- **Keep active upload always in sight:** Toggle the pinned live progress mini-bar.
- **Daily summary reminder:** Pick a local time for a once-a-day notification summarizing `Done`, `Active`, `Paused`, and `Failed` counts.
- **About, Last Event Diagnostics, End-User Guide & `?` Help:** View live Version + Build, redacted **Last Prep / Upload Event** status line, open the in-app **End-User Guide**, check **Recent Changes**, **Tips & Tricks**, **Version History**, and tap **`?`** on any section for plain-English help.

---

## 4. Permissions & Privacy Summary

| Permission | Why It Is Used |
| --- | --- |
| `INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE` | Upload files to `api.telegram.org` and detect connection status. |
| `CHANGE_WIFI_MULTICAST_STATE` | Auto-discover your companion Mac app on trusted local Wi-Fi (mDNS). |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_DATA_SYNC` | Keep large uploads running reliably when you switch apps or lock the screen. |
| `WAKE_LOCK` | Holds a bounded partial CPU wake lock + low-latency Wi-Fi lock only while uploads run so OxygenOS / Android does not throttle screen-off transfers (always released on finish/exit). |
| `POST_NOTIFICATIONS` | Show live upload progress notifications and optional daily summary reminders (Android 13+). |
| `READ_MEDIA_*` / `READ_EXTERNAL_STORAGE` (Android 12 and older) | Read files you explicitly choose to upload. |

**Data protection:**
- **No analytics, ads, trackers, or third-party servers.**
- **Android Keystore (AES-256-GCM):** Encrypts `bot_token`, `mtproto_api_hash`, and `tdlib_db_key` inside app storage (and redacts all three from alerts history).
- **Strict HTTPS + LAN-only HTTP Guard:** `network_security_config.xml` forces HTTPS on Telegram & DoH hosts, and `enforceLanCleartextPolicy()` upgrades any non-LAN/non-Tailscale/non-`localhost`/non-`.local` URL to `https://` across Mac Sync, Mac Relay, polling, and Local Bot API.
- **`android:allowBackup="false"`:** Prevents Android cloud/ADB backups from copying your local settings database or credentials.

---

## 5. Frequently Asked Questions (FAQ)

- **Why is there a 48 MB split limit on Android?**  
  Telegram's public HTTP Bot API caps single bot uploads at **50 MB**. The `48 MB` preset keeps every part safely under that limit. For single files up to ~1.9 GB (Free Telegram limit), use **`1.9 GB Export`** on Android or upload directly using the companion **Mac / Windows** MTProto app.
- **My group isn't showing in the dropdown.**  
  Add your bot to the group, send `/start` in the group once, and tap **🔄 Refresh Groups**. For channels or older quiet groups, paste the `-100...` ID or `@username` and tap **➕ Add**.
- **Uploads stop when my screen locks.**  
  Open Android **Settings → Apps → Telegram Uploader → Battery** and choose **Unrestricted** (disable battery optimization), and ensure **Notifications** are enabled.
- **Can I disconnect or rotate my Bot Token?**  
  Tap **Disconnect** in **Settings** to wipe the saved token immediately. To invalidate a leaked token permanently, message `@BotFather` → `/mybots` → **API Token** → **Revoke current token**.
- **Where are Session Reports stored?**  
  Inside the app's private `files/reports/` folder (`.txt`, `.csv`, and `.json`). Tap **📄 Session Reports → Share** in the **Queue** tab to send or save the summary anywhere.
- **Does Clear Cache or Cancel Queued delete my photos/videos?**  
  **No.** Both only remove temporary staged/split cache files inside the app's private cache folder. Your phone gallery and delivered Telegram messages are never modified or deleted.
