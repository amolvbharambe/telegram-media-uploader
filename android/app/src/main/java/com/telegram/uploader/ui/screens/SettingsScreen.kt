package com.telegram.uploader.ui.screens

import android.app.TimePickerDialog
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.telegram.uploader.data.db.AppDatabaseHelper
import com.telegram.uploader.network.TelegramApiClient
import com.telegram.uploader.ui.components.HelpQuestionButton
import com.telegram.uploader.ui.components.UserGuideDialog
import com.telegram.uploader.ui.components.formatBytes
import com.telegram.uploader.ui.theme.*
import androidx.compose.foundation.verticalScroll
import com.telegram.uploader.data.db.NotificationRecord
import com.telegram.uploader.utils.NotificationHub
import com.telegram.uploader.utils.StorageAnalyzer
import com.telegram.uploader.utils.StorageBreakdownSnapshot
import com.telegram.uploader.utils.UploadPrepManager
import com.telegram.uploader.worker.DailyReminderReceiver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

@Composable
fun SettingsScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val dbHelper = remember { AppDatabaseHelper.getInstance(context) }
    val telegramClient = remember { TelegramApiClient.getInstance() }
    val appVersionLabel = remember {
        try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
            "v${info.versionName ?: "?"} (Build $code)"
        } catch (_: Exception) {
            "v?"
        }
    }

    var botToken by remember { mutableStateOf(dbHelper.getSetting("bot_token", "")) }
    var isTestingConnection by remember { mutableStateOf(false) }
    var botStatusText by remember { mutableStateOf(dbHelper.getSetting("bot_status_info", "")) }
    var isConnected by remember { mutableStateOf(dbHelper.getSetting("bot_is_connected", "false") == "true") }
    var macServerUrl by remember { mutableStateOf(dbHelper.getSetting("mac_server_url", "")) }
    var isSyncingMac by remember { mutableStateOf(false) }
    var macSyncStatus by remember { mutableStateOf(dbHelper.getSetting("mac_sync_status", "")) }
    var syncChannelId by remember { mutableStateOf(dbHelper.getSetting("sync_channel_id", "")) }
    var isSyncingCloud by remember { mutableStateOf(false) }
    var cloudSyncStatus by remember { mutableStateOf(dbHelper.getSetting("cloud_sync_status", "")) }
    var autoClearTaskCache by remember { mutableStateOf(dbHelper.getSetting("auto_clear_task_cache", "true") == "true") }
    var includeFilenameInCaption by remember { mutableStateOf(dbHelper.getSetting("include_filename_in_caption", "true") == "true") }
    var strictDeliveryOrder by remember { mutableStateOf(dbHelper.getSetting("strict_delivery_order", "true") == "true") }
    var themeMode by remember { mutableStateOf(dbHelper.getSetting("theme_mode", "dark")) }
    var accentPreset by remember { mutableStateOf(dbHelper.getSetting("accent_preset", "telegram")) }
    var customAccentHex by remember { mutableStateOf(dbHelper.getSetting("accent_hex", "#24A1DE")) }
    var keepActiveInSight by remember { mutableStateOf(dbHelper.getSetting("keep_active_in_sight", "true") == "true") }
    var reminderEnabled by remember { mutableStateOf(dbHelper.getSetting("reminder_enabled", "false") == "true") }
    var reminderHour by remember { mutableStateOf(dbHelper.getSetting("reminder_hour", "21").toIntOrNull() ?: 21) }
    var reminderMinute by remember { mutableStateOf(dbHelper.getSetting("reminder_minute", "0").toIntOrNull() ?: 0) }
    var showVersionHistory by remember { mutableStateOf(false) }
    var showUserGuide by remember { mutableStateOf(false) }
    var showNotificationsDialog by remember { mutableStateOf(false) }
    var transportMode by remember { mutableStateOf(dbHelper.getSetting("upload_transport_mode", com.telegram.uploader.BuildConfig.DEFAULT_TRANSPORT)) }
    var mtprotoApiId by remember { mutableStateOf(dbHelper.getSetting("mtproto_api_id", "")) }
    var mtprotoApiHash by remember { mutableStateOf(dbHelper.getSetting("mtproto_api_hash", "")) }
    var mtprotoPhone by remember { mutableStateOf("") }
    var mtprotoCode by remember { mutableStateOf("") }
    var mtprotoPassword by remember { mutableStateOf("") }
    var mtprotoStatusText by remember { mutableStateOf("") }
    var mtprotoState by remember { mutableStateOf("unknown") }
    var isMtprotoBusy by remember { mutableStateOf(false) }
    var localBotApiUrl by remember { mutableStateOf(dbHelper.getSetting("local_bot_api_url", "")) }
    var uploadBufferKb by remember { mutableStateOf(dbHelper.getSetting("upload_buffer_kb", "512")) }
    var botConcurrency by remember { mutableStateOf(dbHelper.getSetting("bot_concurrency", "2")) }
    var notifyChatId by remember { mutableStateOf(dbHelper.getSetting("notify_chat_id", "")) }
    var notifyOnFileDone by remember { mutableStateOf(dbHelper.getSetting("notify_on_file_done", "false") == "true") }
    var notifyOnSessionDone by remember { mutableStateOf(dbHelper.getSetting("notify_on_session_done", "true") == "true") }
    var notifyOnCacheCleared by remember { mutableStateOf(dbHelper.getSetting("notify_on_cache_cleared", "true") == "true") }
    var notifyOnError by remember { mutableStateOf(dbHelper.getSetting("notify_on_error", "true") == "true") }
    var isTestingPush by remember { mutableStateOf(false) }
    var unreadNotifs by remember { mutableStateOf(dbHelper.getUnreadNotificationsCount()) }
    var notificationsList by remember { mutableStateOf(emptyList<NotificationRecord>()) }
    var storageSnapshot by remember { mutableStateOf<StorageBreakdownSnapshot?>(null) }
    var pendingClearCategory by remember { mutableStateOf<Pair<String, String>?>(null) }
    val prepState by UploadPrepManager.state.collectAsState()
    var lastUploadEvent by remember { mutableStateOf(dbHelper.getSetting("last_upload_event", "")) }
    var cacheBytes by remember { mutableStateOf(calculateDirSize(context.cacheDir) + (context.externalCacheDir?.let { calculateDirSize(it) } ?: 0L)) }

    LaunchedEffect(prepState.isPreparing, prepState.lastBannerText) {
        lastUploadEvent = dbHelper.getSetting("last_upload_event", "")
        val (snap, unread) = withContext(Dispatchers.IO) {
            StorageAnalyzer.analyze(context, dbHelper) to dbHelper.getUnreadNotificationsCount()
        }
        storageSnapshot = snap
        unreadNotifs = unread
        cacheBytes = snap.reclaimableBytes
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(TelegramDarkBg)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Section: Telegram Bot Auth
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = TelegramCardBg),
                shape = RoundedCornerShape(12.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, TelegramBorder)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Telegram Bot Authentication",
                            color = TextPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        HelpQuestionButton("bot_auth")
                    }
                    Text(
                        text = "Connect with your Bot Token from @BotFather to enable direct uploads.",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 2.dp, bottom = 12.dp)
                    )

                    OutlinedTextField(
                        value = botToken,
                        onValueChange = { botToken = it },
                        label = { Text("Bot Token (from @BotFather) *") },
                        placeholder = { Text("1234567890:ABCdefGhIJKlmNoPQRsTUVwxyZ") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = TelegramBlue,
                            unfocusedBorderColor = TelegramBorder,
                            focusedTextColor = TextPrimary,
                            unfocusedTextColor = TextPrimary
                        )
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                val cleanToken = botToken.replace(Regex("\\s+"), "")
                                botToken = cleanToken
                                if (cleanToken.isEmpty()) {
                                    Toast.makeText(context, "Please enter your bot token", Toast.LENGTH_SHORT).show()
                                    return@Button
                                }
                                scope.launch {
                                    isTestingConnection = true
                                    val res = telegramClient.getMe(cleanToken)
                                    if (res.isSuccess) {
                                        val json = res.getOrThrow()
                                        val name = json.optString("first_name", "Bot")
                                        val username = json.optString("username", "")
                                        dbHelper.saveSetting("bot_token", cleanToken)
                                        dbHelper.saveSetting("bot_is_connected", "true")

                                        // Sync groups immediately so Upload dropdown is ready right away
                                        val dialogsRes = telegramClient.getRecentDialogs(
                                            cleanToken,
                                            dbHelper.getRecentTargetChats()
                                        )
                                        if (dialogsRes.isSuccess) {
                                            val live = dialogsRes.getOrDefault(emptyList())
                                            if (live.isNotEmpty()) {
                                                dbHelper.saveKnownDialogs(live)
                                            }
                                        }
                                        val totalGroups = dbHelper.getKnownDialogs().size
                                        botStatusText = "Connected as: $name (@$username) • $totalGroups group(s) synced"
                                        isConnected = true
                                        dbHelper.saveSetting("bot_status_info", botStatusText)
                                        Toast.makeText(context, "Connected successfully!", Toast.LENGTH_SHORT).show()
                                    } else {
                                        val ex = res.exceptionOrNull()
                                        val err = ex?.message?.takeIf { it.isNotBlank() }
                                            ?: ex?.javaClass?.simpleName
                                            ?: "Connection failed"
                                        botStatusText = "Connection error: $err"
                                        isConnected = false
                                        Toast.makeText(context, err, Toast.LENGTH_LONG).show()
                                    }
                                    isTestingConnection = false
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = TelegramBlue),
                            shape = RoundedCornerShape(8.dp),
                            enabled = !isTestingConnection,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (isTestingConnection) "Verifying..." else "Connect & Test Bot")
                        }

                        if (isConnected) {
                            OutlinedButton(
                                onClick = {
                                    botToken = ""
                                    botStatusText = ""
                                    isConnected = false
                                    dbHelper.saveSetting("bot_token", "")
                                    dbHelper.saveSetting("bot_status_info", "")
                                    dbHelper.saveSetting("bot_is_connected", "false")
                                },
                                shape = RoundedCornerShape(8.dp)
                            ) {
                                Text("Disconnect", color = AccentRed)
                            }
                        }
                    }

                    if (botStatusText.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = if (isConnected) "✅ $botStatusText" else "❌ $botStatusText",
                            color = if (isConnected) AccentGreen else AccentRed,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }
        }

        // Section: Upload Transport Mode Selector (One Active at a Time)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = TelegramCardBg),
                shape = RoundedCornerShape(12.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, TelegramBorder)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "🚀 Upload Transport Mode (Choose 1)",
                            color = TextPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        HelpQuestionButton("transport_modes")
                    }
                    Text(
                        text = if (com.telegram.uploader.BuildConfig.HAS_MTPROTO) {
                            "Pick how OP15 delivers uploads. This Full (arm64-v8a) APK defaults to Native MTProto (TDLib ≤ 2 GB) — no Mac needed."
                        } else {
                            "This Lite APK (no native .so) includes 3 modes. Public Bot API caps at 50 MB; use Mac Relay for 1.9 GB or install the Full APK for Native MTProto."
                        },
                        color = TextSecondary,
                        fontSize = 11.sp
                    )
                    val modes = buildList {
                        if (com.telegram.uploader.BuildConfig.HAS_MTPROTO) {
                            add(Triple("native_mtproto", "⚡ Native MTProto (TDLib ≤ 2 GB)", "Direct phone-to-Telegram uploads (1.9 GB safe cap) with zero Mac or server. Supports Bot Token or Phone OTP + 2FA login."))
                        }
                        add(Triple("bot_public", "📱 Public Bot API (Tuned ≤ 48 MB)", "Works anywhere without a Mac or server. Larger buffer + optional parallel parts; splits files > 48 MB."))
                        add(Triple("mac_relay", "🖥 Mac Relay (≤ 1.9 GB Wi-Fi/Tailscale)", "Streams large files straight to your Mac Uploader (/api/upload-stream), which sends via MTProto. Plain HTTP — trusted LAN/Tailscale only."))
                        add(Triple("bot_local_server", "🏠 Local Bot API Server (≤ 2 GB)", "Points Bot API requests to your self-hosted telegram-bot-api server. Plain HTTP — trusted LAN/VPN only."))
                    }
                    modes.forEach { (key, title, desc) ->
                        val selected = transportMode == key
                        OutlinedButton(
                            onClick = {
                                transportMode = key
                                dbHelper.saveSetting("upload_transport_mode", key)
                                Toast.makeText(context, "Active mode: $title", Toast.LENGTH_SHORT).show()
                            },
                            shape = RoundedCornerShape(8.dp),
                            border = androidx.compose.foundation.BorderStroke(
                                width = if (selected) 2.dp else 1.dp,
                                color = if (selected) TelegramBlue else TelegramBorder
                            ),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = if (selected) TelegramBlue.copy(alpha = 0.16f) else TelegramSecondaryBg
                            ),
                            modifier = Modifier.fillMaxWidth(),
                            contentPadding = PaddingValues(10.dp)
                        ) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = if (selected) "✓ $title" else title,
                                    color = if (selected) TelegramLightBlue else TextPrimary,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    text = desc,
                                    color = TextMuted,
                                    fontSize = 10.sp,
                                    lineHeight = 14.sp
                                )
                            }
                        }
                    }

                    if (transportMode == "native_mtproto" && com.telegram.uploader.BuildConfig.HAS_MTPROTO) {
                        HorizontalDivider(color = TelegramBorder, thickness = 1.dp)
                        Text("⚡ Native MTProto (TDLib) Credentials & Login", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        Text("Get api_id & api_hash from my.telegram.org. Stored encrypted in Android Keystore.", color = TextMuted, fontSize = 10.sp)
                        OutlinedTextField(
                            value = mtprotoApiId,
                            onValueChange = { mtprotoApiId = it.filter { ch -> ch.isDigit() } },
                            label = { Text("Telegram api_id") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = mtprotoApiHash,
                            onValueChange = { mtprotoApiHash = it.trim() },
                            label = { Text("Telegram api_hash (Keystore-encrypted)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Button(
                                onClick = {
                                    val idInt = mtprotoApiId.toIntOrNull() ?: 0
                                    val hash = mtprotoApiHash.trim()
                                    val token = dbHelper.getSetting("bot_token", "").trim()
                                    if (idInt <= 0 || hash.isEmpty() || token.isEmpty()) {
                                        Toast.makeText(context, "Enter api_id, api_hash, and Bot Token above first.", Toast.LENGTH_LONG).show()
                                        return@Button
                                    }
                                    isMtprotoBusy = true
                                    scope.launch {
                                        val res = com.telegram.uploader.network.MtprotoProvider.get().loginBot(context, idInt, hash, token)
                                        isMtprotoBusy = false
                                        res.onSuccess { st ->
                                            mtprotoState = st.authState
                                            mtprotoStatusText = if (st.authState == "ready") "✅ Signed in as ${st.displayName}" else "State: ${st.authState} ${st.error.orEmpty()}"
                                        }.onFailure { ex -> mtprotoStatusText = "❌ ${ex.message}" }
                                    }
                                },
                                enabled = !isMtprotoBusy,
                                colors = ButtonDefaults.buttonColors(containerColor = TelegramBlue),
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.weight(1f)
                            ) { Text("Bot Login", fontSize = 11.sp) }
                            OutlinedButton(
                                onClick = {
                                    isMtprotoBusy = true
                                    scope.launch {
                                        val st = com.telegram.uploader.network.MtprotoProvider.get().getStatus(context)
                                        isMtprotoBusy = false
                                        mtprotoState = st.authState
                                        mtprotoStatusText = if (st.authState == "ready") "✅ Connected: ${st.displayName}" else "State: ${st.authState} ${st.error.orEmpty()}"
                                    }
                                },
                                enabled = !isMtprotoBusy,
                                shape = RoundedCornerShape(8.dp),
                                modifier = Modifier.weight(1f)
                            ) { Text("Check Status", fontSize = 11.sp, color = TelegramLightBlue) }
                        }
                        OutlinedTextField(
                            value = mtprotoPhone,
                            onValueChange = { mtprotoPhone = it },
                            label = { Text("Or Personal Phone (+91...)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            OutlinedButton(
                                onClick = {
                                    val idInt = mtprotoApiId.toIntOrNull() ?: 0
                                    if (idInt <= 0 || mtprotoApiHash.isBlank() || mtprotoPhone.isBlank()) {
                                        Toast.makeText(context, "Enter api_id, api_hash, and phone number.", Toast.LENGTH_SHORT).show()
                                        return@OutlinedButton
                                    }
                                    isMtprotoBusy = true
                                    scope.launch {
                                        val res = com.telegram.uploader.network.MtprotoProvider.get().sendPhoneCode(context, idInt, mtprotoApiHash.trim(), mtprotoPhone.trim())
                                        isMtprotoBusy = false
                                        res.onSuccess { st -> mtprotoState = st.authState; mtprotoStatusText = "OTP sent (state: ${st.authState})" }
                                            .onFailure { ex -> mtprotoStatusText = "❌ ${ex.message}" }
                                    }
                                },
                                enabled = !isMtprotoBusy,
                                modifier = Modifier.weight(1f)
                            ) { Text("Send OTP", fontSize = 11.sp, color = TelegramLightBlue) }
                            OutlinedButton(
                                onClick = {
                                    isMtprotoBusy = true
                                    scope.launch {
                                        com.telegram.uploader.network.MtprotoProvider.get().logout(context)
                                        isMtprotoBusy = false
                                        mtprotoState = "wait_phone_or_bot"
                                        mtprotoStatusText = "Logged out from TDLib."
                                    }
                                },
                                enabled = !isMtprotoBusy,
                                modifier = Modifier.weight(1f)
                            ) { Text("Logout", fontSize = 11.sp, color = AccentRed) }
                        }
                        if (mtprotoState == "wait_code" || mtprotoCode.isNotEmpty()) {
                            OutlinedTextField(
                                value = mtprotoCode,
                                onValueChange = { mtprotoCode = it },
                                label = { Text("OTP Code") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Button(onClick = {
                                isMtprotoBusy = true
                                scope.launch {
                                    val res = com.telegram.uploader.network.MtprotoProvider.get().verifyPhoneCode(context, mtprotoCode)
                                    isMtprotoBusy = false
                                    res.onSuccess { st -> mtprotoState = st.authState; mtprotoStatusText = "State: ${st.authState} ${st.displayName}" }
                                        .onFailure { ex -> mtprotoStatusText = "❌ ${ex.message}" }
                                }
                            }, enabled = !isMtprotoBusy, modifier = Modifier.fillMaxWidth()) { Text("Verify OTP Code") }
                        }
                        if (mtprotoState == "wait_password" || mtprotoPassword.isNotEmpty()) {
                            OutlinedTextField(
                                value = mtprotoPassword,
                                onValueChange = { mtprotoPassword = it },
                                label = { Text("2FA Password") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Button(onClick = {
                                isMtprotoBusy = true
                                scope.launch {
                                    val res = com.telegram.uploader.network.MtprotoProvider.get().verifyPassword(context, mtprotoPassword)
                                    isMtprotoBusy = false
                                    res.onSuccess { st -> mtprotoState = st.authState; mtprotoStatusText = "✅ Ready: ${st.displayName}" }
                                        .onFailure { ex -> mtprotoStatusText = "❌ ${ex.message}" }
                                }
                            }, enabled = !isMtprotoBusy, modifier = Modifier.fillMaxWidth()) { Text("Verify 2FA Password") }
                        }
                        if (mtprotoStatusText.isNotBlank()) {
                            Text(mtprotoStatusText, fontSize = 11.sp, color = if (mtprotoStatusText.startsWith("✅")) AccentGreen else if (mtprotoStatusText.startsWith("❌")) AccentRed else TelegramLightBlue)
                        }
                    } else if (transportMode == "bot_public") {
                        HorizontalDivider(color = TelegramBorder, thickness = 1.dp)
                        Text("Streaming Buffer Size (Speed Tuning)", color = TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("256" to "256 KB", "512" to "512 KB (Default)", "1024" to "1 MB").forEach { (valStr, lbl) ->
                                FilterChip(
                                    selected = uploadBufferKb == valStr,
                                    onClick = {
                                        uploadBufferKb = valStr
                                        dbHelper.saveSetting("upload_buffer_kb", valStr)
                                    },
                                    label = { Text(lbl, fontSize = 10.sp) }
                                )
                            }
                        }
                        Text("Parallel Parts (when Strict Delivery Order is OFF)", color = TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("1" to "1x", "2" to "2x", "3" to "3x").forEach { (valStr, lbl) ->
                                FilterChip(
                                    selected = botConcurrency == valStr,
                                    onClick = {
                                        botConcurrency = valStr
                                        dbHelper.saveSetting("bot_concurrency", valStr)
                                    },
                                    label = { Text(lbl, fontSize = 10.sp) }
                                )
                            }
                        }
                    } else if (transportMode == "bot_local_server") {
                        HorizontalDivider(color = TelegramBorder, thickness = 1.dp)
                        OutlinedTextField(
                            value = localBotApiUrl,
                            onValueChange = { localBotApiUrl = it },
                            label = { Text("Local Bot API Server URL") },
                            placeholder = { Text("http://192.168.1.50:8081") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Button(
                            onClick = {
                                val clean = localBotApiUrl.trim().trimEnd('/')
                                localBotApiUrl = clean
                                dbHelper.saveSetting("local_bot_api_url", clean)
                                Toast.makeText(context, "Saved Local Bot API URL", Toast.LENGTH_SHORT).show()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = TelegramBlue),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Save Local Bot API URL")
                        }
                    }
                }
            }
        }

        // Section: Private Telegram Cloud Sync (No Wi-Fi Needed)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = TelegramCardBg),
                shape = RoundedCornerShape(12.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, TelegramBorder)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "☁️ Private Telegram Cloud Sync (No Wi-Fi Needed)",
                            color = TextPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        HelpQuestionButton("cloud_sync")
                    }
                    Text(
                        text = "Sync groups and completed files between Mac & Android from anywhere using 1 private Telegram channel/group where your bot is Admin (Post, Edit & Pin permissions).",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 4.dp, bottom = 12.dp)
                    )

                    OutlinedTextField(
                        value = syncChannelId,
                        onValueChange = { syncChannelId = it },
                        label = { Text("Private Sync Channel / Group ID") },
                        placeholder = { Text("-1001234567890 or @private_sync") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = TelegramBlue,
                            unfocusedBorderColor = TelegramBorder,
                            focusedTextColor = TextPrimary,
                            unfocusedTextColor = TextPrimary
                        )
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    Button(
                        onClick = {
                            val cleanChannel = syncChannelId.trim()
                            syncChannelId = cleanChannel
                            dbHelper.saveSetting("sync_channel_id", cleanChannel)
                            val token = dbHelper.getSetting("bot_token", "").trim()
                            if (cleanChannel.isEmpty()) {
                                cloudSyncStatus = "Cleared Sync Channel ID (cloud auto-sync disabled)"
                                dbHelper.saveSetting("cloud_sync_status", cloudSyncStatus)
                                Toast.makeText(context, "Cloud Sync ID cleared", Toast.LENGTH_SHORT).show()
                                return@Button
                            }
                            if (token.isEmpty()) {
                                Toast.makeText(context, "Connect your Bot Token above first.", Toast.LENGTH_SHORT).show()
                                return@Button
                            }
                            scope.launch {
                                isSyncingCloud = true
                                val res = telegramClient.syncWithTelegramCloud(token, cleanChannel, dbHelper)
                                res.onSuccess { syncRes ->
                                    syncChannelId = syncRes.channelId
                                    dbHelper.saveSetting("sync_channel_id", syncRes.channelId)
                                    cloudSyncStatus = "✅ ${syncRes.message}"
                                    dbHelper.saveSetting("cloud_sync_status", cloudSyncStatus)
                                    Toast.makeText(context, syncRes.message, Toast.LENGTH_LONG).show()
                                }.onFailure { ex ->
                                    val err = ex.message ?: "Telegram Cloud Sync failed"
                                    cloudSyncStatus = "❌ $err"
                                    dbHelper.saveSetting("cloud_sync_status", cloudSyncStatus)
                                    Toast.makeText(context, err, Toast.LENGTH_LONG).show()
                                }
                                isSyncingCloud = false
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = TelegramBlue),
                        shape = RoundedCornerShape(8.dp),
                        enabled = !isSyncingCloud,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (isSyncingCloud) "Syncing via Telegram Cloud..." else "☁️ Save & Sync via Telegram Cloud")
                    }

                    if (cloudSyncStatus.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = cloudSyncStatus,
                            color = if (cloudSyncStatus.startsWith("✅")) AccentGreen else if (cloudSyncStatus.startsWith("❌")) AccentRed else TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }
        }

        // Section: Sync Groups & History from Mac App
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = TelegramCardBg),
                shape = RoundedCornerShape(12.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, TelegramBorder)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "🖥 Sync Groups & History from Mac App",
                            color = TextPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        HelpQuestionButton("mac_sync")
                    }
                    Text(
                        text = "Telegram's Bot API drops older groups after 24 hours. Leave blank to auto-discover your Mac on the same Wi-Fi, or enter your Mac Uploader URL (Wi-Fi/Tailscale IP:8080).",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(top = 4.dp, bottom = 12.dp)
                    )

                    OutlinedTextField(
                        value = macServerUrl,
                        onValueChange = { macServerUrl = it },
                        label = { Text("Mac App Server URL (Optional if on same Wi-Fi)") },
                        placeholder = { Text("Auto-discover on Wi-Fi, or http://<mac-ip>:8080") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = TelegramBlue,
                            unfocusedBorderColor = TelegramBorder,
                            focusedTextColor = TextPrimary,
                            unfocusedTextColor = TextPrimary
                        )
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                scope.launch {
                                    isSyncingMac = true
                                    var targetUrl = macServerUrl.trim()
                                    if (targetUrl.isEmpty()) {
                                        // Persist blank immediately so a stale saved Mac IP never lingers
                                        dbHelper.saveSetting("mac_server_url", "")
                                        targetUrl = telegramClient.discoverDesktopServer(context).orEmpty()
                                    }
                                    val localSplits = dbHelper.getAllCompletedSplitSetsForSync()
                                    val localDialogs = dbHelper.getKnownDialogs()
                                    var res = if (targetUrl.isNotEmpty()) {
                                        telegramClient.syncWithDesktopServer(targetUrl, localDialogs, localSplits)
                                    } else {
                                        Result.failure(Exception("Could not auto-discover Mac on local Wi-Fi. Enter http://<mac-ip>:8080 manually."))
                                    }
                                    if (res.isFailure && macServerUrl.trim().isNotEmpty()) {
                                        val fallbackUrl = telegramClient.discoverDesktopServer(context)
                                        if (!fallbackUrl.isNullOrBlank() && fallbackUrl != targetUrl) {
                                            res = telegramClient.syncWithDesktopServer(fallbackUrl, localDialogs, localSplits)
                                        }
                                    }
                                    res.onSuccess { syncData ->
                                        macServerUrl = syncData.normalizedBaseUrl
                                        dbHelper.saveSetting("mac_server_url", syncData.normalizedBaseUrl)
                                        dbHelper.markDialogsMigrated(syncData.migrations)
                                        dbHelper.saveKnownDialogs(syncData.dialogs, unhide = true)
                                        dbHelper.saveSyncedFiles(syncData.completedFiles)
                                        if (syncData.splitSets.isNotEmpty()) {
                                            dbHelper.upsertCompletedSplitSets(syncData.splitSets)
                                        }
                                        val msg = "Synced ${syncData.dialogs.size} group(s), ${syncData.completedFiles.size} file(s) & ${syncData.splitSets.size} split set(s)"
                                        macSyncStatus = "✅ $msg"
                                        dbHelper.saveSetting("mac_sync_status", macSyncStatus)
                                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                                    }.onFailure { ex ->
                                        val err = ex.message ?: "Could not reach Mac app"
                                        macSyncStatus = "❌ $err"
                                        dbHelper.saveSetting("mac_sync_status", macSyncStatus)
                                        Toast.makeText(context, err, Toast.LENGTH_LONG).show()
                                    }
                                    isSyncingMac = false
                                }
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = TelegramBlue),
                            shape = RoundedCornerShape(8.dp),
                            enabled = !isSyncingMac,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (isSyncingMac) "Syncing..." else "🔄 Sync from Mac")
                        }

                        OutlinedButton(
                            onClick = {
                                macServerUrl = ""
                                macSyncStatus = ""
                                dbHelper.saveSetting("mac_server_url", "")
                                dbHelper.saveSetting("mac_sync_status", "")
                                Toast.makeText(context, "Saved Mac URL cleared — auto-discover enabled.", Toast.LENGTH_SHORT).show()
                            },
                            enabled = !isSyncingMac && (macServerUrl.isNotBlank() || macSyncStatus.isNotBlank()),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text("✕ Clear", color = AccentRed)
                        }
                    }

                    if (macSyncStatus.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = macSyncStatus,
                            color = if (macSyncStatus.startsWith("✅")) AccentGreen else AccentRed,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }
        }

        // Section: Storage & Upload Cache
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = TelegramCardBg),
                shape = RoundedCornerShape(12.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, TelegramBorder)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "💾 Disk Space Breakdown & Cache",
                            color = TextPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        HelpQuestionButton("cache")
                        TextButton(
                            onClick = {
                                scope.launch {
                                    val snap = withContext(Dispatchers.IO) { StorageAnalyzer.analyze(context, dbHelper) }
                                    storageSnapshot = snap
                                    cacheBytes = snap.reclaimableBytes
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
                        ) {
                            Text("🔄", fontSize = 13.sp)
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    val snap = storageSnapshot
                    if (snap != null) {
                        snap.categories.forEach { cat ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                                    Text(cat.label, color = TextPrimary, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                                    Text("${formatBytes(cat.bytes)} • ${cat.count} item(s)", color = TextMuted, fontSize = 10.sp)
                                }
                                if (cat.clearable) {
                                    OutlinedButton(
                                        onClick = { pendingClearCategory = cat.key to cat.label },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                        modifier = Modifier.height(26.dp),
                                        shape = RoundedCornerShape(6.dp)
                                    ) {
                                        Text(cat.actionLabel, fontSize = 10.sp, color = AccentAmber)
                                    }
                                } else {
                                    Text(
                                        text = if (cat.bytes > 0L) "Protected" else "Empty",
                                        color = if (cat.bytes > 0L) AccentGreen else TextMuted,
                                        fontSize = 10.sp
                                    )
                                }
                            }
                        }
                        HorizontalDivider(color = TelegramBorder, thickness = 1.dp, modifier = Modifier.padding(vertical = 6.dp))
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Total App Data: ${formatBytes(snap.totalAppDataBytes)}", color = TelegramLightBlue, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                            Text("Free Disk: ${formatBytes(snap.freeDiskBytes)}", color = TextSecondary, fontSize = 11.sp)
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                    } else {
                        Text(
                            text = "Temporary Cache Size: ${formatBytes(cacheBytes)}",
                            color = TelegramLightBlue,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Text(
                        text = "Clears temporary media picker and HTTP buffers without affecting your Telegram files, queued items, or phone gallery.",
                        color = TextMuted,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(top = 4.dp, bottom = 10.dp)
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "Include filename in Telegram caption",
                                    color = TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium
                                )
                                HelpQuestionButton("filename_caption")
                            }
                            Text(
                                text = "Shows file names on inline videos & photos inside Telegram.",
                                color = TextMuted,
                                fontSize = 11.sp
                            )
                        }
                        Switch(
                            checked = includeFilenameInCaption,
                            onCheckedChange = { checked ->
                                includeFilenameInCaption = checked
                                dbHelper.saveSetting("include_filename_in_caption", checked.toString())
                            },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = TextPrimary,
                                checkedTrackColor = TelegramBlue
                            )
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "Strict Telegram delivery order",
                                    color = TextPrimary,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium
                                )
                                HelpQuestionButton("strict_order")
                            }
                            Text(
                                text = "Holds later uploads if an earlier file retries, unless Skip is tapped.",
                                color = TextMuted,
                                fontSize = 11.sp
                            )
                        }
                        Switch(
                            checked = strictDeliveryOrder,
                            onCheckedChange = { checked ->
                                strictDeliveryOrder = checked
                                dbHelper.saveSetting("strict_delivery_order", checked.toString())
                            },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = TextPrimary,
                                checkedTrackColor = TelegramBlue
                            )
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                text = "Auto-clear temp video cache on finish",
                                color = TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "Deletes staged/split temp copies right after upload (gallery originals untouched).",
                                color = TextMuted,
                                fontSize = 11.sp
                            )
                        }
                        Switch(
                            checked = autoClearTaskCache,
                            onCheckedChange = { checked ->
                                autoClearTaskCache = checked
                                dbHelper.saveSetting("auto_clear_task_cache", checked.toString())
                            },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = TextPrimary,
                                checkedTrackColor = TelegramBlue
                            )
                        )
                    }
                    Button(
                        onClick = {
                            if (prepState.isPreparing) {
                                Toast.makeText(context, "Wait for current file splitting/joining to finish before clearing cache.", Toast.LENGTH_LONG).show()
                                return@Button
                            }
                            scope.launch {
                                val (freed, deletedCnt, newSnap) = withContext(Dispatchers.IO) {
                                    val protectedUris = dbHelper.getAllTasks()
                                        .filter { it.status in setOf("pending", "uploading", "retrying", "paused") }
                                        .map { it.uriString }
                                        .toSet()
                                    val (f, d) = StorageAnalyzer.sweepAllReclaimableCaches(context, protectedUris)
                                    Triple(f, d, StorageAnalyzer.analyze(context, dbHelper))
                                }
                                storageSnapshot = newSnap
                                cacheBytes = newSnap.reclaimableBytes
                                NotificationHub.emit(
                                    context,
                                    eventType = "cache_cleared",
                                    title = "🧹 Upload Cache Cleared",
                                    body = "Freed ${formatBytes(freed)} across $deletedCnt temporary file(s).",
                                    level = "info"
                                )
                                unreadNotifs = dbHelper.getUnreadNotificationsCount()
                                Toast.makeText(context, "Cleared ${formatBytes(freed)} ($deletedCnt file(s))", Toast.LENGTH_SHORT).show()
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = AccentRed.copy(alpha = 0.85f)),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("🧹 Clear Upload Cache (${formatBytes(cacheBytes)})", color = TextPrimary)
                    }
                }
            }
        }

        // Section: Appearance, Active Dock & Daily Reminder
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = TelegramCardBg),
                shape = RoundedCornerShape(12.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, TelegramBorder)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("🎨 Appearance & Notifications", color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        HelpQuestionButton("themes")
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        listOf("dark" to "🌙 Dark", "amoled" to "⬛ AMOLED", "light" to "☀️ Light", "system" to "🖥 System").forEach { (key, label) ->
                            FilterChip(
                                selected = themeMode == key,
                                onClick = {
                                    themeMode = key
                                    dbHelper.saveSetting("theme_mode", key)
                                },
                                label = { Text(label, fontSize = 11.sp) }
                            )
                        }
                    }
                    Text("Accent Color Palette", color = TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        AccentPresets.forEach { preset ->
                            FilterChip(
                                selected = accentPreset == preset.key,
                                onClick = {
                                    accentPreset = preset.key
                                    customAccentHex = preset.hex
                                    dbHelper.saveSetting("accent_preset", preset.key)
                                    dbHelper.saveSetting("accent_hex", preset.hex)
                                },
                                leadingIcon = {
                                    Box(
                                        modifier = Modifier
                                            .size(12.dp)
                                            .background(preset.primary, RoundedCornerShape(6.dp))
                                    )
                                },
                                label = { Text(preset.label, fontSize = 10.sp) }
                            )
                        }
                        FilterChip(
                            selected = accentPreset == "custom",
                            onClick = {
                                accentPreset = "custom"
                                dbHelper.saveSetting("accent_preset", "custom")
                            },
                            label = { Text("Custom #HEX", fontSize = 10.sp) }
                        )
                    }
                    if (accentPreset == "custom") {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val parsedSwatch = parseHexColor(customAccentHex) ?: TelegramBlue
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .background(parsedSwatch, RoundedCornerShape(8.dp))
                            )
                            OutlinedTextField(
                                value = customAccentHex,
                                onValueChange = { customAccentHex = it.trim().take(9) },
                                label = { Text("Hex (#RRGGBB)") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            Button(
                                onClick = {
                                    if (parseHexColor(customAccentHex) == null) {
                                        Toast.makeText(context, "Enter a valid hex like #24A1DE", Toast.LENGTH_SHORT).show()
                                    } else {
                                        val norm = if (customAccentHex.startsWith("#")) customAccentHex.uppercase() else "#${customAccentHex.uppercase()}"
                                        customAccentHex = norm
                                        dbHelper.saveSetting("accent_preset", "custom")
                                        dbHelper.saveSetting("accent_hex", norm)
                                        Toast.makeText(context, "Custom accent $norm applied!", Toast.LENGTH_SHORT).show()
                                    }
                                },
                                shape = RoundedCornerShape(8.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                            ) { Text("Apply", fontSize = 11.sp) }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Keep active upload always in sight", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                HelpQuestionButton("active_dock")
                            }
                            Text("Pinned mini progress bar across all tabs & scroll.", color = TextMuted, fontSize = 11.sp)
                        }
                        Switch(
                            checked = keepActiveInSight,
                            onCheckedChange = { checked ->
                                keepActiveInSight = checked
                                dbHelper.saveSetting("keep_active_in_sight", checked.toString())
                            },
                            colors = SwitchDefaults.colors(checkedThumbColor = TextPrimary, checkedTrackColor = TelegramBlue)
                        )
                    }
                    HorizontalDivider(color = TelegramBorder, thickness = 1.dp)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Daily summary reminder", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                HelpQuestionButton("reminders")
                            }
                            Text(
                                text = "Scheduled for ${String.format(Locale.US, "%02d:%02d", reminderHour, reminderMinute)}",
                                color = TelegramLightBlue,
                                fontSize = 11.sp
                            )
                        }
                        Switch(
                            checked = reminderEnabled,
                            onCheckedChange = { checked ->
                                reminderEnabled = checked
                                dbHelper.saveSetting("reminder_enabled", checked.toString())
                                if (checked) DailyReminderReceiver.schedule(context, reminderHour, reminderMinute)
                                else DailyReminderReceiver.cancel(context)
                            },
                            colors = SwitchDefaults.colors(checkedThumbColor = TextPrimary, checkedTrackColor = TelegramBlue)
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            TimePickerDialog(context, { _, h, m ->
                                reminderHour = h
                                reminderMinute = m
                                dbHelper.saveSetting("reminder_hour", h.toString())
                                dbHelper.saveSetting("reminder_minute", m.toString())
                                if (reminderEnabled) DailyReminderReceiver.schedule(context, h, m)
                                Toast.makeText(context, "Reminder time set to ${String.format(Locale.US, "%02d:%02d", h, m)}", Toast.LENGTH_SHORT).show()
                            }, reminderHour, reminderMinute, true).show()
                        },
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("⏰ Pick Reminder Time (${String.format(Locale.US, "%02d:%02d", reminderHour, reminderMinute)})", color = TelegramLightBlue, fontSize = 12.sp)
                    }
                    HorizontalDivider(color = TelegramBorder, thickness = 1.dp)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("🔔 Alerts Center & Telegram Bot Push", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        HelpQuestionButton("notifications")
                    }
                    Button(
                        onClick = {
                            notificationsList = dbHelper.getNotifications(150)
                            showNotificationsDialog = true
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = TelegramSecondaryBg),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = if (unreadNotifs > 0) "🔔 View Notifications ($unreadNotifs unread)" else "🔔 View Notifications History",
                            color = if (unreadNotifs > 0) AccentAmber else TelegramLightBlue,
                            fontSize = 12.sp
                        )
                    }
                    OutlinedTextField(
                        value = notifyChatId,
                        onValueChange = { notifyChatId = it },
                        label = { Text("Bot Push Chat ID (Optional)") },
                        placeholder = { Text("Your user ID after /start in bot chat, or -100...") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = notifyOnFileDone,
                            onClick = { notifyOnFileDone = !notifyOnFileDone; dbHelper.saveSetting("notify_on_file_done", notifyOnFileDone.toString()) },
                            label = { Text("File Done", fontSize = 10.sp) }
                        )
                        FilterChip(
                            selected = notifyOnSessionDone,
                            onClick = { notifyOnSessionDone = !notifyOnSessionDone; dbHelper.saveSetting("notify_on_session_done", notifyOnSessionDone.toString()) },
                            label = { Text("Session", fontSize = 10.sp) }
                        )
                        FilterChip(
                            selected = notifyOnCacheCleared,
                            onClick = { notifyOnCacheCleared = !notifyOnCacheCleared; dbHelper.saveSetting("notify_on_cache_cleared", notifyOnCacheCleared.toString()) },
                            label = { Text("Cache", fontSize = 10.sp) }
                        )
                        FilterChip(
                            selected = notifyOnError,
                            onClick = { notifyOnError = !notifyOnError; dbHelper.saveSetting("notify_on_error", notifyOnError.toString()) },
                            label = { Text("Errors", fontSize = 10.sp) }
                        )
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                val clean = notifyChatId.trim()
                                notifyChatId = clean
                                dbHelper.saveSetting("notify_chat_id", clean)
                                Toast.makeText(context, "Alert settings saved!", Toast.LENGTH_SHORT).show()
                            },
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Save", fontSize = 12.sp, color = TelegramLightBlue)
                        }
                        Button(
                            onClick = {
                                val clean = notifyChatId.trim()
                                val token = dbHelper.getSetting("bot_token", "").trim()
                                if (token.isEmpty() || clean.isEmpty()) {
                                    Toast.makeText(context, "Connect Bot Token and enter Chat ID first.", Toast.LENGTH_SHORT).show()
                                    return@Button
                                }
                                dbHelper.saveSetting("notify_chat_id", clean)
                                isTestingPush = true
                                scope.launch {
                                    val base = com.telegram.uploader.network.TelegramApiClient.getEffectiveBotApiBase(dbHelper)
                                    val res = telegramClient.sendTextMessage(token, clean, "🔔 Telegram Uploader ($appVersionLabel): Test notification delivered!", base)
                                    isTestingPush = false
                                    res.onSuccess {
                                        dbHelper.insertNotification("test", "🔔 Test Push Delivered", "Sent test alert to Telegram chat.", "success", telegramSent = true)
                                        unreadNotifs = dbHelper.getUnreadNotificationsCount()
                                        Toast.makeText(context, "Test push delivered!", Toast.LENGTH_SHORT).show()
                                    }.onFailure { ex ->
                                        Toast.makeText(context, "Push failed: ${ex.message}", Toast.LENGTH_LONG).show()
                                    }
                                }
                            },
                            enabled = !isTestingPush,
                            colors = ButtonDefaults.buttonColors(containerColor = TelegramBlue),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (isTestingPush) "Sending..." else "📤 Test Push", fontSize = 12.sp)
                        }
                    }
                }
            }
        }

        // Section: Engine Info, Recent Changes, History & Tips
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = TelegramCardBg),
                shape = RoundedCornerShape(12.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, TelegramBorder)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "About Native Android Engine",
                            color = TextPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        HelpQuestionButton("about")
                    }
                    Text(
                        text = "Version $appVersionLabel • ${com.telegram.uploader.BuildConfig.FLAVOR_LABEL}",
                        color = TelegramLightBlue,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = "Developed by Amol Vasant Bharambe (amolvbharambe)",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                    Button(
                        onClick = { showUserGuide = true },
                        colors = ButtonDefaults.buttonColors(containerColor = TelegramBlue),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("📖 Open End-User Guide ($appVersionLabel)", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                    if (lastUploadEvent.isNotBlank()) {
                        HorizontalDivider(color = TelegramBorder, thickness = 1.dp)
                        Text("🩺 Last Prep / Upload Event (Redacted)", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        Text(lastUploadEvent, color = TextMuted, fontSize = 11.sp, lineHeight = 15.sp)
                    }
                    HorizontalDivider(color = TelegramBorder, thickness = 1.dp)
                    Text("✨ Recent Changes (v1.14.0 Build 32)", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = "• Added TDLib Encrypted DB & Session (Protected) row to Disk Space Breakdown so Total App Data includes filesDir/tdlib/ bytes.\n" +
                               "• Added Network Security Config (strict HTTPS for Telegram/DoH + shared LAN/Tailscale/localhost HTTP guard across Mac Sync, Mac Relay, polling & Local Bot API).\n" +
                               "• Added customizable Accent Color Palette (6 presets + Custom #HEX picker) right alongside Dark / AMOLED #000000 / Light / System themes.\n" +
                               "• Added extra redaction for saved api_hash and TDLib DB key inside Notifications History.",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 18.sp
                    )
                    Text("💡 Tips & Tricks", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = "• Tap Sort Order chips right under Select Media to upload chronologically.\n" +
                               "• Use QoS chips in Queue if other apps need bandwidth mid-upload.\n" +
                               "• Deleted a file inside Telegram? Tap ↻ Forget / Allow Re-upload (or let Full APK TDLib auto-detect the deleted #msg ID).\n" +
                               "• If a Bot login in TDLib reports 'Chat not found', send 1 message (like 'hi') in that group while this app is open so TDLib caches it.",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 18.sp
                    )
                    TextButton(onClick = { showVersionHistory = !showVersionHistory }, contentPadding = PaddingValues(0.dp)) {
                        Text(if (showVersionHistory) "▼ Hide Version History" else "▶ Show Version History", color = TelegramLightBlue, fontSize = 12.sp)
                    }
                    if (showVersionHistory) {
                        Text(
                            text = "• v1.14.0 (Build 32): TDLib disk-usage row, strict HTTPS network_security_config + LAN HTTP guard, custom Accent Color Palette (#HEX + 6 presets) & api_hash/db_key alert redaction.\n" +
                                   "• v1.13.7 (Build 31): Confirmation popup + muted styling on all ↻ Forget / Allow Re-upload buttons (Upload, Queue, Duplicate Scanner) to prevent accidental taps.\n" +
                                   "• v1.13.6 (Build 30): Live smoothed upload speed (MB/s) + ETA on Queue/Compact/mini-bar/notification, bounded WakeLock + low-latency WifiLock for full screen-off Wi-Fi speed & 4 MB TDLib staging buffer.\n" +
                                   "• v1.13.5 (Build 29): ↻ Forget / Allow Re-upload buttons (Upload, Queue, Duplicate Scanner), live TDLib getMessage deleted-check (auto-unlocks 404s) & cleaned stale '/ 4 GB' mode badge.\n" +
                                   "• v1.13.4 (Build 28): TDLib #msg ID normalization (DB v11 migration + deleteMessage shl 20), 0%→100% completed backfill, retired mtproto_premium_4gb cleanup & Compact Queue 1-line ⚡ error hint.\n" +
                                   "• v1.13.3 (Build 27): Fixed TDLib live progress tracking (file.id + canonical path), 100% bar on completion, cleared consumed shared URIs so files don't stay attached, Queue card size truncation fix & #msg ID badge.\n" +
                                   "• v1.13.2 (Build 26): Removed Telegram Premium 4 GB option (fixed 1.9 GB safe split cap for Free accounts & Bots).\n" +
                                   "• v1.13.1 (Build 25): TDLib cold-start wait, CreateSupergroupChat/BasicGroup/Private chat resolution with Bot caching tip, fail-fast auth/config errors & polite FloodWait backoff, Queue button overflow fix & relayed badge color.\n" +
                                   "• v1.13.0 (Build 24): Dual Full (TDLib arm64-v8a Native MTProto default) & Lite (no .so, 3 modes) APK flavors, Keystore api_id/api_hash/DB key, Bot+Phone OTP/2FA login, Mac Relay live completion polling & cross-platform parent_sha256 split-set sync (DB v10).\n" +
                                   "• v1.12.6 (Build 23): Session-end cache sweep + freed-bytes notification, persistent 🔔 Notifications Center (DB v9) + Telegram Bot push, full Disk Space Breakdown + Vacuum DB, and 4-Mode Upload Transport Selector (Tuned Public Bot API 48 MB, Mac Relay 1.9 GB, Local Bot API Server 2 GB, Native MTProto Phase 2 slot).\n" +
                                   "• v1.12.5 (Build 22): Parent SHA-256 split-set duplicate tracking (DB v8, persists past Clear Finished, catches renamed & playable MP4 splits), legacy .partNNN total-size match, Duplicate Scanner split-set list & ✕ Clear button for stale Mac App Server URL.\n" +
                                   "• v1.12.4 (Build 21): Background-safe UploadPrepManager (splitting, hashing & joining survive tab switches), off-main-thread SHA-256 & picker metadata, orphan cache auto-cleanup, Cancel Queued & active-safe Clear Cache, inline banner, redacted Last Event & Session Reports, 1024-char caption clamp, >50 MB fast-fail, scrollable reports dialog, Light-mode contrast, boot-safe reminders & lifecycle-aware polling.\n" +
                                   "• v1.12.3 (Build 20): Full lossless audio MIME routing (.flac/.wav/.ogg/.opus/.aac), RESTORE_INFO.txt SHA-256 & in-app Join Split Parts tool.\n" +
                                   "• v1.12.2 (Build 19): Queue Group Filter dropdown, Compact View toggle, Always Active chip, Custom QoS MB/s & Delete Extra Copy for indexed duplicates.\n" +
                                   "• v1.12.1 (Build 18): Android Keystore AES-256-GCM bot token encryption, allowBackup=false, in-app End-User Guide & full ? Help coverage.\n" +
                                   "• v1.12.0 (Build 17): Themes, reminders, active mini-bar, ? help, QoS, reports, strict order, search/date filters, filename captions.\n" +
                                   "• v1.11.0 (Build 16): Upload sequence sort chips.\n" +
                                   "• v1.10.1 (Build 15): Active upload pinned at top of Queue + live version display.\n" +
                                   "• v1.10.0 (Build 14): Auto-clear temp cache + pinnable top stats.\n" +
                                   "• v1.9.0 (Build 13): Private Telegram Cloud Sync.",
                            color = TextMuted,
                            fontSize = 11.sp,
                            lineHeight = 16.sp
                        )
                    }
                }
            }
        }
    }

    if (showUserGuide) {
        UserGuideDialog(
            versionLabel = appVersionLabel,
            onDismiss = { showUserGuide = false }
        )
    }

    if (showNotificationsDialog) {
        AlertDialog(
            onDismissRequest = { showNotificationsDialog = false },
            containerColor = TelegramCardBg,
            title = { Text("🔔 Notifications History", color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (notificationsList.isEmpty()) {
                        Text("No notifications recorded yet.", color = TextMuted, fontSize = 12.sp)
                    } else {
                        val fmt = remember { java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US) }
                        notificationsList.forEach { n ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(TelegramSecondaryBg, RoundedCornerShape(8.dp))
                                    .padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = (if (!n.isRead) "● " else "") + n.title,
                                    color = when (n.level) {
                                        "error" -> AccentRed
                                        "warning" -> AccentAmber
                                        "success" -> AccentGreen
                                        else -> TextPrimary
                                    },
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                if (n.body.isNotBlank()) {
                                    Text(n.body, color = TextSecondary, fontSize = 11.sp)
                                }
                                Text(
                                    text = fmt.format(java.util.Date(n.createdAt)) + (if (n.telegramSent) " • 📨 Sent to Telegram" else ""),
                                    color = TextMuted,
                                    fontSize = 10.sp
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    dbHelper.markAllNotificationsRead()
                    unreadNotifs = 0
                    notificationsList = dbHelper.getNotifications(150)
                }) { Text("Mark Read", color = TelegramLightBlue) }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        dbHelper.clearNotifications()
                        unreadNotifs = 0
                        notificationsList = emptyList()
                    }) { Text("Clear", color = AccentRed) }
                    TextButton(onClick = { showNotificationsDialog = false }) { Text("Close", color = TextSecondary) }
                }
            }
        )
    }

    pendingClearCategory?.let { (catKey, catLabel) ->
        AlertDialog(
            onDismissRequest = { pendingClearCategory = null },
            containerColor = TelegramCardBg,
            title = { Text(if (catKey == "database") "Compact Database?" else "Clear Storage Category?", color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    text = if (catKey == "database") "Run SQLite VACUUM on \"$catLabel\"? All uploads, groups, and history stay preserved."
                    else "Clear \"$catLabel\"? Active/paused uploads, Keystore token, and gallery originals are never touched.",
                    color = TextSecondary,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingClearCategory = null
                    scope.launch {
                        val (freed, cnt, newSnap) = withContext(Dispatchers.IO) {
                            val (f, c) = StorageAnalyzer.clearCategory(context, dbHelper, catKey)
                            Triple(f, c, StorageAnalyzer.analyze(context, dbHelper))
                        }
                        storageSnapshot = newSnap
                        cacheBytes = newSnap.reclaimableBytes
                        val msg = if (catKey == "database") "Compacted DB (${formatBytes(freed)} freed)" else "Cleared $cnt item(s) (${formatBytes(freed)} freed)"
                        NotificationHub.emit(context, "cache_cleared", "🧹 Storage Cleaned", "$catLabel: $msg", "info")
                        unreadNotifs = dbHelper.getUnreadNotificationsCount()
                        Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                    }
                }) { Text(if (catKey == "database") "Vacuum" else "Clear", color = AccentRed, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { pendingClearCategory = null }) { Text("Cancel", color = TextSecondary) }
            }
        )
    }
}

private fun calculateDirSize(dir: File?): Long {
    if (dir == null || !dir.exists()) return 0L
    return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
}

private fun clearCachePreservingActive(dir: File?, protectedUris: Set<String>): Pair<Long, Int> {
    if (dir == null || !dir.exists()) return 0L to 0
    var freed = 0L
    var kept = 0
    dir.walkBottomUp().forEach { entry ->
        if (entry == dir) return@forEach
        if (entry.isFile) {
            val fileUri = Uri.fromFile(entry).toString()
            if (fileUri in protectedUris) {
                kept++
            } else {
                freed += entry.length()
                entry.delete()
            }
        } else if (entry.isDirectory && (entry.listFiles()?.isEmpty() == true)) {
            entry.delete()
        }
    }
    return freed to kept
}
