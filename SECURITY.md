# Security Policy — Telegram Media Uploader

## Supported Usage
Telegram Media Uploader is a self-hosted personal tool designed to upload media directly to your own Telegram chats, groups, and channels using credentials you own and control.
- **Android Local Wi-Fi Sync:** Optional direct HTTP sync between Android and the desktop app is intended strictly for **trusted private home Wi-Fi or a private VPN** — do not expose port `8080` directly onto untrusted public networks.
- **Private Telegram Cloud Sync:** Stores only a compressed group/history index (`telegram_uploader_sync.json.gz`). Bot tokens and MTProto session keys are **never** uploaded to the sync channel.

## Credential Protection
- **Android (`v1.12.1+`):** Bot tokens are encrypted locally via **Android Keystore (AES-256-GCM)** with `android:allowBackup="false"` so cloud/ADB backups cannot copy credentials.
- **macOS (`v1.7.3+`):** Bot tokens and custom API Hashes migrate automatically into **macOS Keychain** via `security -i` stdin pipe (never passed on shell command lines), with `chmod 600` enforced on `config.json`.
- **Desktop / Self-Hosted:** Never commit `data/`, `*.session`, `config.json`, or raw bot tokens. If a token is ever exposed, revoke it immediately via `@BotFather` (`/mybots` → API Token → Revoke).

## Reporting a Vulnerability
Please report suspected security bugs or accidental data-exposure issues privately rather than opening a public exploit issue:
- Maintainer: **@amolvbharambe** (`amolvbharambe@users.noreply.github.com`)
- Include app platform/version (macOS / Windows / Android), steps to reproduce, and affected file or route.

*(Prepared with CERT-In / responsible disclosure hygiene in mind.)*
