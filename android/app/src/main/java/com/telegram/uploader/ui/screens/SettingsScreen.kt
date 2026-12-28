package com.telegram.uploader.ui.screens

import android.app.TimePickerDialog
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
import com.telegram.uploader.worker.DailyReminderReceiver
import kotlinx.coroutines.launch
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
    var keepActiveInSight by remember { mutableStateOf(dbHelper.getSetting("keep_active_in_sight", "true") == "true") }
    var reminderEnabled by remember { mutableStateOf(dbHelper.getSetting("reminder_enabled", "false") == "true") }
    var reminderHour by remember { mutableStateOf(dbHelper.getSetting("reminder_hour", "21").toIntOrNull() ?: 21) }
    var reminderMinute by remember { mutableStateOf(dbHelper.getSetting("reminder_minute", "0").toIntOrNull() ?: 0) }
    var showVersionHistory by remember { mutableStateOf(false) }
    var showUserGuide by remember { mutableStateOf(false) }
    var cacheBytes by remember { mutableStateOf(calculateDirSize(context.cacheDir) + (context.externalCacheDir?.let { calculateDirSize(it) } ?: 0L)) }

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

                    Button(
                        onClick = {
                            scope.launch {
                                isSyncingMac = true
                                var targetUrl = macServerUrl.trim()
                                if (targetUrl.isEmpty()) {
                                    targetUrl = telegramClient.discoverDesktopServer(context).orEmpty()
                                }
                                var res = if (targetUrl.isNotEmpty()) {
                                    telegramClient.syncFromDesktopServer(targetUrl)
                                } else {
                                    Result.failure(Exception("Could not auto-discover Mac on local Wi-Fi. Enter http://<mac-ip>:8080 manually."))
                                }
                                if (res.isFailure && macServerUrl.trim().isNotEmpty()) {
                                    val fallbackUrl = telegramClient.discoverDesktopServer(context)
                                    if (!fallbackUrl.isNullOrBlank() && fallbackUrl != targetUrl) {
                                        res = telegramClient.syncFromDesktopServer(fallbackUrl)
                                    }
                                }
                                res.onSuccess { syncData ->
                                    macServerUrl = syncData.normalizedBaseUrl
                                    dbHelper.saveSetting("mac_server_url", syncData.normalizedBaseUrl)
                                    dbHelper.markDialogsMigrated(syncData.migrations)
                                    dbHelper.saveKnownDialogs(syncData.dialogs, unhide = true)
                                    dbHelper.saveSyncedFiles(syncData.completedFiles)
                                    val msg = "Synced ${syncData.dialogs.size} group(s) & ${syncData.completedFiles.size} file record(s)"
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
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(if (isSyncingMac) "Syncing from Mac..." else "🔄 Sync Groups & Files from Mac")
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
                            text = "💾 Storage & App Cache",
                            color = TextPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f)
                        )
                        HelpQuestionButton("cache")
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Temporary Cache Size: ${formatBytes(cacheBytes)}",
                        color = TelegramLightBlue,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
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
                            val freed = clearDirectoryContents(context.cacheDir) +
                                (context.externalCacheDir?.let { clearDirectoryContents(it) } ?: 0L)
                            cacheBytes = calculateDirSize(context.cacheDir) +
                                (context.externalCacheDir?.let { calculateDirSize(it) } ?: 0L)
                            Toast.makeText(
                                context,
                                "Cleared ${formatBytes(freed)} of temporary app cache",
                                Toast.LENGTH_SHORT
                            ).show()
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
                        text = "Version $appVersionLabel",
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
                    HorizontalDivider(color = TelegramBorder, thickness = 1.dp)
                    Text("✨ Recent Changes (v1.12.3 Build 20)", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = "• Full audio format MIME routing (.flac, .wav, .ogg, .opus, .aac, .wma, .aiff, .alac, .ape, .wv) — lossless bit-for-bit.\n" +
                               "• Auto-uploaded .RESTORE_INFO.txt with SHA-256 + Mac/Windows join commands for binary split files.\n" +
                               "• New 🧩 Join Downloaded Split Parts button (rebuilds .part001/.part002 into Downloads/TelegramUploader/Joined with SHA-256 verification).\n" +
                               "• Keeps Group filter, Compact View, Always Active chip, Custom QoS, Delete Extra Copy & Keystore encryption.",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 18.sp
                    )
                    Text("💡 Tips & Tricks", color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = "• Tap Sort Order chips right under Select Media to upload chronologically.\n" +
                               "• Use QoS chips in Queue if other apps need bandwidth mid-upload.\n" +
                               "• Files > 48 MB split automatically for Phone Bot API (or pick 1.9 GB export mode for Mac).",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 18.sp
                    )
                    TextButton(onClick = { showVersionHistory = !showVersionHistory }, contentPadding = PaddingValues(0.dp)) {
                        Text(if (showVersionHistory) "▼ Hide Version History" else "▶ Show Version History", color = TelegramLightBlue, fontSize = 12.sp)
                    }
                    if (showVersionHistory) {
                        Text(
                            text = "• v1.12.3 (Build 20): Full lossless audio MIME routing (.flac/.wav/.ogg/.opus/.aac), RESTORE_INFO.txt SHA-256 & in-app Join Split Parts tool.\n" +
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
}

private fun calculateDirSize(dir: File?): Long {
    if (dir == null || !dir.exists()) return 0L
    return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
}

private fun clearDirectoryContents(dir: File?): Long {
    if (dir == null || !dir.exists()) return 0L
    var freed = 0L
    dir.listFiles()?.forEach { child ->
        freed += calculateDirSize(child)
        child.deleteRecursively()
    }
    return freed
}
