# Option C — Android MTProto / TDLib Investigation Plan (Removing the 50 MB Bot API Limit)

**Goal:** Enable direct single-file uploads up to **~1.9 GB (Free Telegram)** / **~4 GB (Telegram Premium)**, mid-file chunk resume, Personal Account login (`Saved Messages`), and full remote group duplicate scanning directly on Android—without needing the companion Mac/Windows app or a 24/7 local Bot API server.

> **Status:** Design & investigation plan only (NOT implemented yet; keep Bot API Android `v1.12.x` clean and lightweight for everyday family sharing).

---

## 1. Why the Current 48 MB Limit Exists
- Current Android builds (`v1.12.x`) use Telegram's public HTTP Bot API (`https://api.telegram.org/bot...`), which Telegram hard-caps at **50 MB per file** (`48 MB` gives a safe 2 MB multipart overhead margin).
- Desktop (`macOS` / `Windows`) uses **MTProto** via Telethon, which bypasses Bot API caps and supports persistent `SaveBigFilePartRequest` / `SaveFilePartRequest` chunk resume.

---

## 2. Three Technical Paths Compared

| Option | Upload Cap | APK Size Impact | Pros | Cons / Risks |
| :--- | :--- | :--- | :--- | :--- |
| **A. Prebuilt TDLib (Official C++ Engine)** | ~2 GB Free / ~4 GB Premium | **+25–40 MB per ABI** (ship split `arm64-v8a` & `armeabi-v7a` APKs) | Official Telegram engine, battle-tested encryption, built-in local cache & resume, supports Bot Token + Phone/OTP/2FA login | Needs JNI wrapper (`libtdjni.so`), separate native ABI splits (`arm64-v8a` + `armeabi-v7a`), requires user's `api_id` + `api_hash`, harder debugging |
| **B. Pure JVM/Kotlin MTProto Client** *(e.g. Kotogram / custom fork)* | ~2 GB Free / ~4 GB Premium | **+2–6 MB** | Tiny APK, no native `.so` ABI splits needed | Smaller community, more protocol edge cases (DC migrations, layer updates, FloodWait, parallel senders) |
| **C. Self-Hosted Local Bot API Server (`telegram-bot-api`)** | ~2 GB Free | **0 MB** on Android | Minimal Android change (add custom server base URL setting) | Requires a PC / Raspberry Pi / VPS running 24/7 + HTTPS/VPN tunneling |

**Recommended Long-Term Path:** **Option A (TDLib)** with **separate `arm64-v8a` and `armeabi-v7a` APKs** (per global ABI rules — never bundle `x86_64` in release APKs). Keep the current Bot API build as a separate **"Lite"** flavor for friends/family who only want a 1-field Bot Token setup.

---

## 3. Architecture & UX Changes Needed for a TDLib Flavor
1. **Android Product Flavors (`botApi` vs `mtproto`):**
   - `botApi`: Current 11–17 MB zero-config Bot Token app (ideal for family sharing).
   - `mtproto`: Adds `libtdjni.so` (`arm64-v8a` + `armeabi-v7a` ABI splits), supporting **both** Bot Token login and Personal Phone + OTP + 2FA login (`Saved Messages`).
2. **Credential Storage:** Store `api_id`, `api_hash`, `bot_token`, and TDLib `database_encryption_key` via existing `SecretStorage.kt` (**Android Keystore AES-256-GCM**) with `allowBackup="false"`.
3. **Chunked Resume & Background Safety:**
   - Replace single-request OkHttp `uploadMedia()` with TDLib asynchronous file-upload callbacks (`updateFile`) inside `UploadWorker` Foreground Service (`dataSync`).
   - Note Android 14–15+ foreground service limits (`timeout` / battery optimization exemptions required for multi-GB transfers).
4. **Full Duplicate Scan & Download-and-Join:**
   - Reuse MTProto `searchChatMessages` to match Mac/Windows full remote duplicate scanning and direct `.partNNN` download + `JoinPartsHelper` reconstruction.
5. **Compliance & Public Distribution:**
   - Document `api_id` / `api_hash` setup from `my.telegram.org` clearly (never embed private personal credentials in public source).
   - Provide **BSL-1.0** TDLib license notice inside `THIRD_PARTY_LICENSES.md`.

---

## 4. Phased Implementation Estimate
1. **Phase 1 — Flavor Split + TDLib AAR Integration:** Separate `botApi` & `mtproto` flavors, add `arm64-v8a` / `armeabi-v7a` splits, verify APK sizes & clean startup. *(~12–18k tokens)*
2. **Phase 2 — Auth & Encrypted Key Storage:** Phone OTP/2FA + Bot Token login via TDLib using `SecretStorage.kt`. *(~10–14k tokens)*
3. **Phase 3 — Background Upload Engine & Resume:** `UploadWorker` integration with `updateFile`, live progress, Pause/Resume, FloodWait backoff, and battery guide. *(~15–22k tokens)*
4. **Phase 4 — Full Group Duplicate Scan & Download-Join:** Port Mac/Windows remote scan and `Download & Join` flow. *(~8–12k tokens)*
5. **Phase 5 — Release Keystore + Testing:** Physical device test on 1–2 GB file over Wi-Fi/5G drop recovery, `releaseguard audit`, and `THIRD_PARTY_LICENSES.md` update.

**Decision Needed Before Starting Phase 1:** Confirm whether you want to ship a **dual-flavor TDLib build** (two APKs: `arm64-v8a` & `armeabi-v7a`, ~30–45 MB each) or test **Option C (self-hosted local Bot API URL setting)** first (tiny ~2k token change).
