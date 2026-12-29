package com.telegram.uploader.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.telegram.uploader.ui.theme.TelegramBorder
import com.telegram.uploader.ui.theme.TelegramCardBg
import com.telegram.uploader.ui.theme.TelegramLightBlue
import com.telegram.uploader.ui.theme.TextPrimary
import com.telegram.uploader.ui.theme.TextSecondary

object HelpCatalog {
    fun topic(key: String): Pair<String, String> = when (key) {
        "select_media" -> "Select Media to Upload" to
            "What: Pick photos/videos from your gallery, browse any document/archive, or share straight from other apps.\n\n" +
            "Why: Queues files safely with size, date, and duplicate checking before upload.\n\n" +
            "How: Tap Pick Photos/Videos or Browse Files. Original files stay untouched in your phone storage.\n\n" +
            "Permissions & Limits: Uses Android's media/file picker grants. Large files (> 48 MB) split automatically if Auto-Split is ON."
        "sort_order" -> "Upload Sequence (Sort Order)" to
            "What: Controls the exact order (#1, #2, #3...) in which selected files enter the upload queue.\n\n" +
            "Why: Keeps trip videos, dashcam clips, or numbered chapters in chronological or natural order inside Telegram.\n\n" +
            "How: Tap a chip (As Added, Date ↑/↓, A → Z, Z → A, Size ↑/↓) before tapping Start / Queue Upload.\n\n" +
            "Undo & Notes: Preview badges update immediately; change the chip anytime before queueing."
        "destination_chat" -> "Destination Chat / Group" to
            "What: Picks which Telegram group or channel receives your uploads, remembers your last choice, and lets you Refresh, Add, Remove, or Restore groups.\n\n" +
            "Why: Telegram's Bot API forgets quiet groups after 24 hours; this app caches them locally so they stay in your dropdown.\n\n" +
            "How: Pick from the dropdown, or type a Chat ID (-100...) / @channel and tap + Add. Tap Remove to hide a group from the list without deleting Telegram history (Restore brings it back)."
        "upload_options" -> "Caption, Original File, Duplicates & Auto-Split" to
            "What: Controls how files are sent and split.\n\n" +
            "• Original File / Document: Sends uncompressed bytes (high-res/HEIC/RAW/10MB+ images switch automatically to avoid Telegram compression).\n" +
            "• Auto-skip duplicates: Compares name + size, faststart video tolerance, completed .partNNN total byte size, and parent SHA-256 for > 48 MB split sets (catches renamed or playable MP4 splits & skips before splitting).\n" +
            "• Auto-split (48 MB): Splits oversized files into playable MP4 segments or .partNNN chunks to stay under Telegram Bot API's 50 MB upload cap.\n" +
            "• 1.9 GB Export: Saves split parts directly to Downloads/TelegramUploader for uploading via Free Telegram on Mac/Desktop.\n\n" +
            "Risk & Safety: Original phone files are never deleted or overwritten."
        "queue_controls" -> "Queue Controls, Cancel Queued & Reports" to
            "What: Live upload stats plus Pause All, Resume All, Retry/Clear Failed, Cancel Queued, and Session Reports.\n\n" +
            "How: Pause All halts uploads immediately and saves your queue for later. Cancel Queued cancels waiting/retrying items only (never deletes delivered Telegram messages or gallery originals). Session Reports generates shareable .txt/.csv/.json logs."
        "qos" -> "Live QoS Speed Limit" to
            "What: Caps upload bandwidth mid-upload (∞ Max, 1, 2, 5, 10 MB/s, or any Custom MB/s value such as 0.5, 3, or 15).\n\n" +
            "Why: Prevents uploads from slowing down video calls, streaming, or browsing.\n\n" +
            "How: Tap a preset chip or Custom → type MB/s → Apply. Changes apply live without restarting."
        "queue_filters" -> "Search, Group, Compact View & Date Filters" to
            "What: Quickly locate older uploads by filename, group dropdown, caption, #message ID, Date (Today, Yesterday, 7 Days, Calendar), Status, and switch between Cards and Compact View.\n\n" +
            "Always Active chip: Keeps currently uploading/queued/retrying items visible even when browsing older dates."
        "bot_auth" -> "Telegram Bot Authentication" to
            "What: Connects the app to your own private Telegram Bot created with @BotFather.\n\n" +
            "Why: Lets you upload directly to any group or channel where your bot is added as a member/admin.\n\n" +
            "Security: Your Bot Token is encrypted with Android Keystore (AES-256-GCM) and excluded from Android cloud backups (allowBackup=false). Never share your token publicly. Disconnect removes the saved token immediately."
        "cloud_sync" -> "Private Telegram Cloud Sync" to
            "What: Syncs group lists, hidden/migrated IDs, and completed upload history between Android and Mac without Wi-Fi.\n\n" +
            "How: Create 1 private channel/group, add your bot as Admin (Post, Edit & Pin permissions), paste its -100... ID, and tap Save & Sync.\n\n" +
            "Privacy: Stores only a compressed gzip index (telegram_uploader_sync.json.gz). Your Bot Token is NEVER uploaded."
        "mac_sync" -> "Local Wi-Fi / Mac App Sync" to
            "What: Syncs groups and completed history directly from your Mac Telegram Uploader app over trusted home Wi-Fi.\n\n" +
            "How: Leave the URL blank on the same Wi-Fi to auto-discover via Bonjour/mDNS, or enter http://<mac-ip>:8080. Tap ✕ Clear (or blank the field and tap Sync) anytime to drop a stale saved Mac IP.\n\n" +
            "Security Note: Uses plain HTTP for local LAN discovery/sync — use only on trusted private Wi-Fi or a private VPN (never expose port 8080 to public Wi-Fi/internet)."
        "themes" -> "Appearance Themes & Custom Accent Palette" to
            "What: Switch between Dark, AMOLED True Black (#000000), Light, and Follow System — plus 6 Accent Color presets or any Custom #HEX color.\n\n" +
            "Why: AMOLED #000000 saves OLED battery and reduces glare at night; Light improves outdoor readability; custom accents personalize buttons and highlights."
        "active_dock" -> "Keep Active Upload in Sight" to
            "What: Pins a compact live progress bar for the currently uploading file beneath the top stats bar across all 3 tabs and while scrolling.\n\n" +
            "How: Toggle ON/OFF anytime in Settings."
        "reminders" -> "Daily Summary Reminder" to
            "What: Schedules one local Android notification per day at your chosen time summarizing Done, Active, Paused, and Failed uploads.\n\n" +
            "Permissions: Requires Notifications permission (Android 13+). Does not wake the network or upload anything."
        "filename_caption" -> "Filename in Telegram Caption" to
            "What: When ON, blank captions use the file name, and custom captions append the file name on a new line.\n\n" +
            "Why: Inline videos and photos otherwise hide their filenames in Telegram chats."
        "strict_order" -> "Strict Telegram Delivery Order" to
            "What: When ON, if an item fails and enters Retrying, later queued files wait instead of jumping ahead.\n\n" +
            "How to override: Tap Skip on any retrying item to let later files proceed right away."
        "cache" -> "Disk Space Breakdown & Auto-Clear" to
            "What: Shows exact bytes used by temp splits, protected active uploads, 1.9 GB export temps, HTTP cache, external cache, session reports, SQLite DB, and encrypted prefs.\n\n" +
            "Why: Helps reclaim space right after big split uploads and see where every byte goes.\n\n" +
            "Safety: Individual Clear / Vacuum DB buttons and session-end auto-sweep NEVER delete active/paused uploads, Keystore tokens, gallery originals, or delivered Telegram messages."
        "transport_modes" -> "Upload Transport Modes (Full vs Lite)" to
            "What: Choose one active delivery path at a time:\n" +
            "• Native MTProto (Full arm64-v8a APK only, default): Direct phone-to-Telegram uploads up to 2 GB (1.9 GB safe cap) using TDLib with Bot or Phone OTP + 2FA login (Keystore-encrypted api_id, api_hash & DB key).\n" +
            "• Public Bot API (≤ 48 MB): Works anywhere; tuned 512 KB/1 MB buffer + 1–3x parallel parts when Strict Order is OFF. Telegram hard-caps public Bot API at 50 MB.\n" +
            "• Mac Relay (≤ 1.9 GB): Streams straight to your Mac Uploader over Wi-Fi/Tailscale, then polls Mac for final Telegram #msg ID.\n" +
            "• Local Bot API Server (≤ 2 GB): Connects to your self-hosted telegram-bot-api server (trusted LAN/VPN only)."
        "notifications" -> "Notifications History & Telegram Bot Push" to
            "What: Stores the latest 500 redacted events (File Done, Session Done, Cache Cleared, Errors) locally and can push alerts to your Telegram Bot chat.\n\n" +
            "How: Press /start once inside your bot chat on Telegram, paste your user ID (or -100... channel ID), pick toggles, tap Save, and test with Test Push.\n\n" +
            "Privacy: Bot Tokens are always redacted."
        "about" -> "About, Guide, Changes & Tips" to
            "What: Shows live Version + Build, creator attribution, the full in-app End-User Guide, Recent Changes, Version History, and practical Tips & Tricks."
        else -> "Help" to "Plain-English guidance for this section."
    }
}

@Composable
fun HelpQuestionButton(topicKey: String) {
    var open by remember { mutableStateOf(false) }
    TextButton(
        onClick = { open = true },
        modifier = Modifier.size(width = 30.dp, height = 26.dp),
        contentPadding = PaddingValues(0.dp)
    ) {
        Text("?", color = TelegramLightBlue, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    }
    if (open) {
        val (title, body) = HelpCatalog.topic(topicKey)
        AlertDialog(
            onDismissRequest = { open = false },
            containerColor = TelegramCardBg,
            title = { Text("❓ $title", color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Text(body, color = TextSecondary, fontSize = 13.sp, lineHeight = 19.sp)
                }
            },
            confirmButton = {
                TextButton(onClick = { open = false }) { Text("Got it", color = TelegramLightBlue) }
            }
        )
    }
}

@Composable
fun UserGuideDialog(
    versionLabel: String,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = TelegramCardBg,
        title = {
            Text(
                text = "📖 End-User Guide ($versionLabel)",
                color = TextPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                GuideSection(
                    heading = "1. Install, Upgrade & Uninstall",
                    body = "• Install: Copy the .apk to your phone, tap it, allow \"Install unknown apps\" for your file manager/browser, and finish install (Play Protect may warn for sideloaded APKs).\n" +
                        "• Upgrade: Install the newer .apk right over the old one (same signing key keeps your bot token, groups, and queue history). Note: switching between debug-signed and release-signed APKs requires uninstalling first.\n" +
                        "• Uninstall: Long-press the app icon → App info → Uninstall. Uninstall removes the app, encrypted token, cache, and local queue — never deletes media already in Telegram or your gallery."
                )
                HorizontalDivider(color = TelegramBorder, thickness = 1.dp)
                GuideSection(
                    heading = "2. First-Time Setup (@BotFather)",
                    body = "1) Open Telegram, message @BotFather, send /newbot, and copy your private Bot Token.\n" +
                        "2) Create a private group or channel and add your bot as a member (or Admin for channels / Cloud Sync).\n" +
                        "3) In this app → Settings → Telegram Bot Authentication, paste your token and tap Connect & Test Bot.\n" +
                        "4) Send /start or any message inside your group once, then tap 🔄 Refresh Groups on the Upload tab.\n" +
                        "Tip: Never share your Bot Token publicly."
                )
                HorizontalDivider(color = TelegramBorder, thickness = 1.dp)
                GuideSection(
                    heading = "3. Upload Tab Features",
                    body = "• Pick Photos/Videos, Browse Files, or share directly from your Gallery/File Manager via Android Share Sheet.\n" +
                        "• Sort Order chips (#1, #2, #3...) sort files before queueing: As Added, Date ↑/↓, A → Z, Z → A, Size ↑/↓.\n" +
                        "• Destination dropdown remembers your last chat. Add manual IDs (-100... or @channel), Remove hidden items, or Restore Hidden Groups anytime.\n" +
                        "• Duplicate Scanner & Auto-Skip prevent re-uploading files already delivered (including synced Mac history, parent SHA-256 split-set matches even if renamed, and legacy .part001..N total-size matches). Tracked split sets persist even after Clear Finished. Deleted a file inside Telegram? Tap ↻ Forget / Allow Re-upload (Upload/Queue/Duplicate Scanner) or let Full APK TDLib verify live via getMessage (404s unlock automatically).\n" +
                        "• Original File/Document keeps uncompressed bytes (photos > 10 MB, HEIC/RAW, or > 10,000 px route automatically).\n" +
                        "• Auto-Split: 48 MB mode splits large files for Phone Bot API's 50 MB cap (playable MP4 segments or .partNNN chunks + RESTORE_INFO.txt SHA-256). Splitting, SHA-256 hashing & joining now run in the background, so switching tabs never cancels prep — live progress shows in the inline banner and pinned top bar. 1.9 GB Export saves parts to Downloads/TelegramUploader for Mac/Desktop.\n" +
                        "• Lossless audio support (.mp3/.m4a/.flac/.wav/.ogg/.opus/.aac/.wma/.aiff/.alac) — zero compression or re-encoding.\n" +
                        "• 🧩 Join Downloaded Split Parts rebuilds .part001/.part002 + RESTORE_INFO.txt into Downloads/TelegramUploader/Joined with SHA-256 check.\n" +
                        "• Videos stream inline automatically."
                )
                HorizontalDivider(color = TelegramBorder, thickness = 1.dp)
                GuideSection(
                    heading = "4. Queue, QoS, Filters & Reports",
                    body = "• Top pinned bar & optional active mini-bar keep live progress, upload speed (MB/s), and ETA visible across all tabs (plus in Compact/Card Queue rows and the notification bar).\n" +
                        "• Pause / Resume individual items or Pause All / Resume All anytime.\n" +
                        "• Cancel Queued removes waiting/retrying items safely without deleting delivered Telegram files.\n" +
                        "• QoS chips (∞ Max, 1, 2, 5, 10 MB/s, or Custom MB/s) throttle upload speed live.\n" +
                        "• Strict Delivery Order holds later files when an earlier file retries; tap ⏭ Skip to release.\n" +
                        "• Filter by Group dropdown, Search by name/caption/#msg ID, Date (Today, Yesterday, 7 Days, Calendar, 📌 Always Active), Status, switch Cards ↔ Compact view, and export/share Session Reports (.txt, .csv, .json).\n" +
                        "• Duplicate Scanner can delete extra copies for indexed #msg IDs when your bot has Admin Delete permission."
                )
                HorizontalDivider(color = TelegramBorder, thickness = 1.dp)
                GuideSection(
                    heading = "5. Sync Between Android & Mac",
                    body = "• Private Telegram Cloud Sync (No Wi-Fi needed): Add your bot as Admin (Post, Edit & Pin) to 1 private channel/group, enter its -100... ID in Settings, and tap Save & Sync. Your Bot Token is NEVER uploaded.\n" +
                        "• Local Wi-Fi Mac Sync: Keep URL blank on trusted home Wi-Fi to auto-discover your Mac app, or enter http://<mac-ip>:8080. Tap ✕ Clear if your Mac IP changed or stays stale. Do not use plain HTTP sync on untrusted public Wi-Fi."
                )
                HorizontalDivider(color = TelegramBorder, thickness = 1.dp)
                GuideSection(
                    heading = "6. Transport Modes (Full vs Lite), Storage, Alerts & Privacy",
                    body = "• Two APK flavors (same ID com.telegram.uploader): Full (arm64-v8a + TDLib Native MTProto default, all 4 modes) and Lite (pure Kotlin/Java, 3 modes, zero native .so libs).\n" +
                        "• Native MTProto (Full APK): Enter api_id & api_hash from my.telegram.org (encrypted in Keystore), sign in with Bot Token OR Phone OTP + 2FA, and upload up to 2 GB (1.9 GB safe cap) directly. Tracks live TDLib file.id progress and clears shared files once queued.\n" +
                        "• Account Safety: Official TDLib / Bot API / Telethon only. Auth/setup errors fail cleanly on Attempt 1 (no retry loops), and FloodWait/429 responses back off politely. Never share api_id, api_hash, bot token, or sessions.\n" +
                        "• Mac Relay (≤ 1.9 GB): Streams over trusted Wi-Fi/Tailscale to Mac MTProto and polls /api/tasks/{id} for final delivery & #msg ID.\n" +
                        "• Cross-Platform Sync: Groups, completed files, and parent_sha256 split sets sync across Mac ↔ Android via Wi-Fi and Private Telegram Cloud Sync.\n" +
                        "• Disk Space Breakdown & Alerts: Exact bytes per folder (+ Vacuum DB), latest 500 redacted alerts, optional Telegram Bot push (/start in bot chat once first), Dark/AMOLED #000000/Light/System themes & daily reminders."
                )
                HorizontalDivider(color = TelegramBorder, thickness = 1.dp)
                GuideSection(
                    heading = "7. Quick FAQ & Troubleshooting",
                    body = "• TDLib \"Chat not found\" (400)? The app now runs GetChat / CreateSupergroupChat / CreateBasicGroupChat automatically. If you signed into TDLib as a Bot and Telegram still returns Chat not found, send 1 message (like \"hi\") inside that group while this app is open so TDLib caches it, confirm the bot is Admin, or switch to Mac Relay / Public Bot API.\n" +
                        "• Group not listed? Add the bot to the group, send /start, and tap 🔄 Refresh Groups (or enter its -100... ID + tap + Add).\n" +
                        "• \"File too big\" error? On Public Bot API, keep Auto-Split ON (48 MB); on Full APK Native MTProto, files upload whole up to 1.9 GB.\n" +
                        "• Large file didn't queue? Check the inline status banner on Upload and \"Last Prep / Upload Event (Redacted)\" in Settings → About.\n" +
                        "• High temp cache? Unreferenced split/export temp files (>10 min old) auto-clean on app launch, or tap 🧹 Clear Upload Cache in Settings.\n" +
                        "• Uploads pause on locked screen? Set App Battery to Unrestricted in Android Settings and allow Notifications."
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close Guide", color = TelegramLightBlue)
            }
        }
    )
}

@Composable
private fun GuideSection(heading: String, body: String) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(text = heading, color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        Text(text = body, color = TextSecondary, fontSize = 12.sp, lineHeight = 17.sp)
    }
}
