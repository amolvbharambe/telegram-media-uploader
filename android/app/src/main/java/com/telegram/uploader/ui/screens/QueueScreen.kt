package com.telegram.uploader.ui.screens

import android.app.DatePickerDialog
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.work.*
import com.telegram.uploader.data.db.AppDatabaseHelper
import com.telegram.uploader.data.model.UploadTask
import com.telegram.uploader.network.ProgressRequestBody
import com.telegram.uploader.ui.components.HelpQuestionButton
import com.telegram.uploader.ui.components.formatBytes
import com.telegram.uploader.ui.theme.*
import com.telegram.uploader.utils.FileSplitter
import com.telegram.uploader.utils.SessionReportWriter
import com.telegram.uploader.worker.UploadWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private fun dateKeyForMs(ms: Long): String {
    if (ms <= 0L) return ""
    return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ms))
}

private fun offsetDateKey(offsetDays: Int): String {
    val cal = Calendar.getInstance()
    cal.add(Calendar.DAY_OF_YEAR, offsetDays)
    return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueScreen() {
    val context = LocalContext.current
    val dbHelper = remember { AppDatabaseHelper.getInstance(context) }
    var tasks by remember { mutableStateOf(listOf<UploadTask>()) }
    var isQueuePaused by remember { mutableStateOf(dbHelper.getSetting("queue_paused", "false") == "true") }
    var searchQuery by remember { mutableStateOf("") }
    var selectedGroupId by remember { mutableStateOf("") }
    var groupMenuExpanded by remember { mutableStateOf(false) }
    var dateFilter by remember { mutableStateOf("all") } // all, today, yesterday, 7d, custom
    var pickedDateKey by remember { mutableStateOf("") }
    var statusFilter by remember { mutableStateOf("all") } // all, active, paused, failed, completed, cancelled
    var alwaysShowActive by remember { mutableStateOf(dbHelper.getSetting("always_show_active", "true") == "true") }
    var viewMode by remember { mutableStateOf(dbHelper.getSetting("queue_view_mode", "cards")) } // cards | compact
    var qosMbps by remember { mutableStateOf(dbHelper.getSetting("speed_limit_mbps", "0").toDoubleOrNull() ?: 0.0) }
    var showCustomQos by remember { mutableStateOf(false) }
    var customQosInput by remember { mutableStateOf(if (qosMbps > 0.0) qosMbps.toString() else "") }
    var showReportsDialog by remember { mutableStateOf(false) }
    var pendingForgetTask by remember { mutableStateOf<UploadTask?>(null) }

    // Auto-refresh tasks every 1 second only while the app is visible (stops background CPU drain)
    LaunchedEffect(context) {
        val apiClient = com.telegram.uploader.network.TelegramApiClient.getInstance()
        val owner = context as? LifecycleOwner
        var tick = 0
        if (owner != null) {
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    val (loadedTasks, pausedFlag) = withContext(Dispatchers.IO) {
                        dbHelper.getAllTasks() to (dbHelper.getSetting("queue_paused", "false") == "true")
                    }
                    tasks = loadedTasks
                    isQueuePaused = pausedFlag
                    // Poll Mac Relay tasks every ~5s for live final Telegram delivery status & #msg ID
                    if (tick % 5 == 0) {
                        val relayed = loadedTasks.filter { it.status == "relayed" && it.relayedMacTaskId > 0L }
                        if (relayed.isNotEmpty()) {
                            withContext(Dispatchers.IO) {
                                relayed.forEach { rt ->
                                    val pollUrl = rt.relayedMacUrl.ifBlank { dbHelper.getSetting("mac_server_url", "").trim() }
                                    if (pollUrl.isNotEmpty()) {
                                        apiClient.pollDesktopTaskStatus(pollUrl, rt.relayedMacTaskId).onSuccess { st ->
                                            when (st.status) {
                                                "completed" -> {
                                                    dbHelper.updateTaskStatus(rt.id, "completed", errorMessage = "Delivered via Mac Relay", messageId = st.messageId)
                                                    if (rt.parentSha256.isNotBlank() && rt.splitTotalParts > 0) {
                                                        try { dbHelper.recordSplitSetIfComplete(rt.copy(status = "completed", telegramMessageId = st.messageId)) } catch (_: Exception) {}
                                                    }
                                                }
                                                "failed", "cancelled" -> {
                                                    dbHelper.updateTaskStatus(rt.id, st.status, errorMessage = st.errorMessage ?: "Failed on Mac Relay")
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    tick++
                    delay(1000)
                }
            }
        } else {
            tasks = dbHelper.getAllTasks()
            isQueuePaused = dbHelper.getSetting("queue_paused", "false") == "true"
        }
    }

    val completedCount = tasks.count { it.status == "completed" }
    val activeCount = tasks.count { it.status == "uploading" || it.status == "pending" || it.status == "retrying" }
    val queuedCount = tasks.count { it.status == "pending" || it.status == "retrying" }
    val pausedCount = tasks.count { it.status == "paused" }
    val failedCount = tasks.count { it.status == "failed" }
    val totalUploadedBytes = tasks.filter { it.status == "completed" }.sumOf { it.fileSize }

    val todayKey = remember(tasks.size) { offsetDateKey(0) }
    val yesterdayKey = remember(tasks.size) { offsetDateKey(-1) }
    val sevenDaysCutoff = remember(tasks.size) {
        Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -7) }.timeInMillis
    }

    val groupOptions = remember(tasks) {
        val map = linkedMapOf<String, String>()
        tasks.forEach { t ->
            if (t.targetChat.isNotBlank() && t.targetChat !in map) {
                map[t.targetChat] = t.chatTitle.ifBlank { t.targetChat }
            }
        }
        map.entries.map { it.key to it.value }
    }

    val sortedTasks = remember(tasks, searchQuery, selectedGroupId, dateFilter, pickedDateKey, statusFilter, alwaysShowActive) {
        val q = searchQuery.trim().lowercase()
        tasks.filter { t ->
            val isActive = t.status == "uploading" || itMatchesActive(t.status)
            val groupOk = selectedGroupId.isEmpty() || t.targetChat == selectedGroupId
            val statusOk = when (statusFilter) {
                "active" -> isActive
                "all" -> true
                else -> t.status == statusFilter
            }
            val searchOk = q.isEmpty() ||
                "${t.fileName} ${t.chatTitle} ${t.targetChat} ${t.caption} #${t.telegramMessageId ?: ""} ${t.id}".lowercase().contains(q)
            val dateOk = if (dateFilter == "all" || (alwaysShowActive && isActive)) {
                true
            } else {
                val ts = t.completedAt ?: t.createdAt
                val dk = dateKeyForMs(ts)
                when (dateFilter) {
                    "today" -> dk == todayKey
                    "yesterday" -> dk == yesterdayKey
                    "7d" -> ts >= sevenDaysCutoff
                    "custom" -> pickedDateKey.isEmpty() || dk == pickedDateKey
                    else -> true
                }
            }
            groupOk && statusOk && searchOk && dateOk
        }.sortedWith(
            compareBy<UploadTask>(
                {
                    when (it.status) {
                        "uploading" -> 0
                        "retrying" -> 1
                        "pending", "queued" -> 2
                        "paused" -> 3
                        "failed" -> 4
                        "completed" -> 5
                        "cancelled" -> 6
                        else -> 7
                    }
                },
                { -it.id }
            )
        )
    }

    fun pauseAllUploads() {
        val count = UploadWorker.pauseAll(context, dbHelper)
        isQueuePaused = true
        tasks = dbHelper.getAllTasks()
        Toast.makeText(context, "Paused $count upload(s). Safe to shift or finish later!", Toast.LENGTH_SHORT).show()
    }

    fun resumeAllUploads() {
        val count = UploadWorker.resumeAll(context, dbHelper)
        isQueuePaused = false
        tasks = dbHelper.getAllTasks()
        Toast.makeText(context, "Resuming $count upload(s)!", Toast.LENGTH_SHORT).show()
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(TelegramDarkBg)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Stats Overview Row
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                StatBox(
                    label = if (pausedCount > 0 && activeCount == 0) "Paused" else "Active",
                    value = if (pausedCount > 0 && activeCount == 0) pausedCount.toString() else activeCount.toString(),
                    sub = if (pausedCount > 0) "$pausedCount paused" else "In queue",
                    color = if (pausedCount > 0 && activeCount == 0) AccentPurple else TelegramLightBlue,
                    modifier = Modifier.weight(1f)
                )
                StatBox(
                    label = "Delivered",
                    value = completedCount.toString(),
                    sub = "Delivered",
                    color = AccentGreen,
                    modifier = Modifier.weight(1f)
                )
                StatBox(
                    label = "Total Sent",
                    value = formatBytes(totalUploadedBytes),
                    sub = "Data uploaded",
                    color = TelegramBlue,
                    modifier = Modifier.weight(1.2f)
                )
            }
        }

        // Header with Pause All / Resume All / Refresh / Clear
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Upload Queue (${tasks.size} total • $completedCount done)",
                            color = TextPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        HelpQuestionButton("queue_controls")
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedButton(
                            onClick = {
                                tasks = dbHelper.getAllTasks()
                                isQueuePaused = dbHelper.getSetting("queue_paused", "false") == "true"
                            },
                            shape = RoundedCornerShape(6.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                        ) {
                            Text("🔄 Refresh", fontSize = 11.sp, color = TelegramLightBlue)
                        }
                        if (completedCount > 0) {
                            Button(
                                onClick = {
                                    dbHelper.clearCompletedTasks()
                                    tasks = dbHelper.getAllTasks()
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = TelegramSecondaryBg),
                                shape = RoundedCornerShape(6.dp),
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                            ) {
                                Text("Clear Finished", fontSize = 11.sp, color = TextSecondary)
                            }
                        }
                    }
                }

                if (failedCount > 0) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                val retried = dbHelper.retryAllFailedTasks()
                                UploadWorker.clearPauseFlags()
                                dbHelper.saveSetting("queue_paused", "false")
                                UploadWorker.enqueueWork(context)
                                tasks = dbHelper.getAllTasks()
                                Toast.makeText(context, "Retrying $retried failed upload(s)...", Toast.LENGTH_SHORT).show()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = AccentAmber.copy(alpha = 0.25f)),
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text("↻ Retry Failed ($failedCount)", fontSize = 12.sp, color = AccentAmber)
                        }
                        OutlinedButton(
                            onClick = {
                                val failedTasks = dbHelper.getFailedTasks()
                                failedTasks.forEach { FileSplitter.cleanupCachedSplitUri(context, it.uriString) }
                                val removed = dbHelper.clearFailedTasks()
                                tasks = dbHelper.getAllTasks()
                                Toast.makeText(context, "Cleared $removed failed item(s)", Toast.LENGTH_SHORT).show()
                            },
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text("🗑 Clear Failed ($failedCount)", fontSize = 12.sp, color = AccentRed)
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { pauseAllUploads() },
                        enabled = !isQueuePaused || activeCount > 0,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = if (isQueuePaused && activeCount == 0) "⏸ Paused" else "⏸ Pause All",
                            fontSize = 12.sp,
                            color = AccentAmber,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Button(
                        onClick = { resumeAllUploads() },
                        enabled = isQueuePaused || pausedCount > 0,
                        colors = ButtonDefaults.buttonColors(containerColor = TelegramBlue),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = if (pausedCount > 0) "▶ Resume All ($pausedCount)" else "▶ Resume All",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                // Live QoS, Cancel Queued & Session Reports Bar
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (queuedCount > 0) {
                        OutlinedButton(
                            onClick = {
                                val toCancel = dbHelper.getAllTasks().filter { it.status == "pending" || it.status == "retrying" }
                                val cancelled = dbHelper.cancelQueuedTasks()
                                toCancel.forEach { FileSplitter.cleanupCachedSplitUri(context, it.uriString) }
                                tasks = dbHelper.getAllTasks()
                                Toast.makeText(context, "Cancelled $cancelled queued upload(s).", Toast.LENGTH_SHORT).show()
                            },
                            shape = RoundedCornerShape(8.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("✕ Cancel Queued ($queuedCount)", fontSize = 11.sp, color = AccentRed)
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            if (tasks.isNotEmpty()) {
                                val sid = dbHelper.getLatestSessionId().ifEmpty { SessionReportWriter.makeSessionId() }
                                val sTasks = if (sid.startsWith("session_") && dbHelper.getTasksBySession(sid).isNotEmpty()) {
                                    dbHelper.getTasksBySession(sid)
                                } else tasks
                                SessionReportWriter.writeSessionReport(context, sid, sTasks)
                            }
                            showReportsDialog = true
                        },
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("📄 Session Reports", fontSize = 11.sp, color = TelegramLightBlue)
                    }
                }

                // Live QoS Speed Limit Chips + Custom MB/s Input
                val presetQos = remember { listOf(0.0 to "∞ Max", 1.0 to "1 MB/s", 2.0 to "2 MB/s", 5.0 to "5 MB/s", 10.0 to "10 MB/s") }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("🚦 QoS:", color = TextSecondary, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                    HelpQuestionButton("qos")
                    presetQos.forEach { (limit, label) ->
                        FilterChip(
                            selected = !showCustomQos && qosMbps == limit,
                            onClick = {
                                showCustomQos = false
                                qosMbps = limit
                                dbHelper.saveSetting("speed_limit_mbps", limit.toString())
                                ProgressRequestBody.maxBytesPerSecond = if (limit > 0.0) (limit * 1024.0 * 1024.0).toLong() else 0L
                                Toast.makeText(context, if (limit > 0.0) "QoS limit: $label" else "QoS: Unlimited", Toast.LENGTH_SHORT).show()
                            },
                            label = { Text(label, fontSize = 10.sp) }
                        )
                    }
                    FilterChip(
                        selected = showCustomQos || presetQos.none { it.first == qosMbps },
                        onClick = {
                            showCustomQos = !showCustomQos
                            if (qosMbps > 0.0) customQosInput = qosMbps.toString()
                        },
                        label = {
                            Text(
                                text = if (qosMbps > 0.0 && presetQos.none { it.first == qosMbps }) "${qosMbps} MB/s" else "Custom",
                                fontSize = 10.sp
                            )
                        }
                    )
                }
                if (showCustomQos) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = customQosInput,
                            onValueChange = { customQosInput = it.filter { ch -> ch.isDigit() || ch == '.' } },
                            placeholder = { Text("MB/s (e.g. 0.5, 3, 15)", fontSize = 12.sp) },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(8.dp)
                        )
                        Button(
                            onClick = {
                                val parsed = customQosInput.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0
                                qosMbps = parsed
                                dbHelper.saveSetting("speed_limit_mbps", parsed.toString())
                                ProgressRequestBody.maxBytesPerSecond = if (parsed > 0.0) (parsed * 1024.0 * 1024.0).toLong() else 0L
                                showCustomQos = false
                                Toast.makeText(context, if (parsed > 0.0) "QoS limit: $parsed MB/s" else "QoS: Unlimited", Toast.LENGTH_SHORT).show()
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = TelegramBlue),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Text("Apply", fontSize = 12.sp)
                        }
                    }
                }

                // Search Bar + Group Filter + Compact View Toggle
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text("🔍 Search filename, group, or #msg ID...", fontSize = 12.sp) },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(8.dp)
                    )
                    HelpQuestionButton("queue_filters")
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ExposedDropdownMenuBox(
                        expanded = groupMenuExpanded,
                        onExpandedChange = { groupMenuExpanded = !groupMenuExpanded },
                        modifier = Modifier.weight(1f)
                    ) {
                        val activeLabel = if (selectedGroupId.isEmpty()) "All Groups / Chats"
                        else groupOptions.firstOrNull { it.first == selectedGroupId }?.second ?: selectedGroupId
                        OutlinedTextField(
                            value = activeLabel,
                            onValueChange = {},
                            readOnly = true,
                            singleLine = true,
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = groupMenuExpanded) },
                            modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth(),
                            textStyle = LocalTextStyle.current.copy(fontSize = 12.sp),
                            shape = RoundedCornerShape(8.dp)
                        )
                        ExposedDropdownMenu(
                            expanded = groupMenuExpanded,
                            onDismissRequest = { groupMenuExpanded = false },
                            modifier = Modifier.background(TelegramCardBg)
                        ) {
                            DropdownMenuItem(
                                text = { Text("All Groups / Chats", color = TextPrimary, fontSize = 12.sp) },
                                onClick = {
                                    selectedGroupId = ""
                                    groupMenuExpanded = false
                                }
                            )
                            groupOptions.forEach { (gid, gTitle) ->
                                DropdownMenuItem(
                                    text = { Text(gTitle, color = TextPrimary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    onClick = {
                                        selectedGroupId = gid
                                        groupMenuExpanded = false
                                    }
                                )
                            }
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            viewMode = if (viewMode == "compact") "cards" else "compact"
                            dbHelper.saveSetting("queue_view_mode", viewMode)
                        },
                        shape = RoundedCornerShape(8.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                    ) {
                        Text(
                            text = if (viewMode == "compact") "🃏 Cards" else "🗂 Compact",
                            fontSize = 11.sp,
                            color = TelegramLightBlue,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    listOf("all" to "All Dates", "today" to "Today", "yesterday" to "Yesterday", "7d" to "7 Days").forEach { (key, label) ->
                        FilterChip(
                            selected = dateFilter == key,
                            onClick = {
                                dateFilter = key
                                if (key != "custom") pickedDateKey = ""
                            },
                            label = { Text(label, fontSize = 10.sp) }
                        )
                    }
                    FilterChip(
                        selected = dateFilter == "custom",
                        onClick = {
                            val cal = Calendar.getInstance()
                            DatePickerDialog(
                                context,
                                { _, year, month, day ->
                                    pickedDateKey = String.format(Locale.US, "%04d-%02d-%02d", year, month + 1, day)
                                    dateFilter = "custom"
                                },
                                cal.get(Calendar.YEAR),
                                cal.get(Calendar.MONTH),
                                cal.get(Calendar.DAY_OF_MONTH)
                            ).show()
                        },
                        label = { Text(if (pickedDateKey.isNotEmpty()) "📅 $pickedDateKey" else "📅 Date", fontSize = 10.sp) }
                    )
                    FilterChip(
                        selected = alwaysShowActive,
                        onClick = {
                            val next = !alwaysShowActive
                            alwaysShowActive = next
                            dbHelper.saveSetting("always_show_active", next.toString())
                        },
                        label = { Text("📌 Always Active", fontSize = 10.sp) }
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf("all" to "All", "active" to "Active", "paused" to "Paused", "failed" to "Failed", "completed" to "Done", "cancelled" to "Cancelled").forEach { (key, label) ->
                        FilterChip(
                            selected = statusFilter == key,
                            onClick = { statusFilter = key },
                            label = { Text(label, fontSize = 10.sp) }
                        )
                    }
                }

                if (isQueuePaused || pausedCount > 0) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = AccentPurple.copy(alpha = 0.14f)),
                        shape = RoundedCornerShape(8.dp),
                        border = androidx.compose.foundation.BorderStroke(1.dp, AccentPurple.copy(alpha = 0.35f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = if (pausedCount > 0) {
                                "⏸ $pausedCount upload(s) paused — completed files remain delivered. Tap ▶ Resume whenever you're ready."
                            } else {
                                "⏸ Queue is paused — tap ▶ Resume Queue to allow uploads to start."
                            },
                            color = TextPrimary,
                            fontSize = 11.sp,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }
        }

        if (tasks.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 40.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("📬", fontSize = 36.sp)
                        Spacer(modifier = Modifier.height(8.dp))
                        Text("No uploads in queue", color = TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Text("Selected files will appear here with live progress tracking.", color = TextMuted, fontSize = 12.sp)
                    }
                }
            }
        } else if (sortedTasks.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 28.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "No uploads match your current search, group, date, or status filters.",
                        color = TextMuted,
                        fontSize = 12.sp
                    )
                }
            }
        } else {
            items(sortedTasks, key = { it.id }) { task ->
                val onPauseAct = {
                    UploadWorker.requestPauseTask(task.id)
                    dbHelper.pauseTask(task.id)
                    tasks = dbHelper.getAllTasks()
                    Toast.makeText(context, "Paused ${task.fileName}", Toast.LENGTH_SHORT).show()
                }
                val onResumeAct = {
                    UploadWorker.clearPauseFlags(task.id)
                    dbHelper.saveSetting("queue_paused", "false")
                    dbHelper.resumeTask(task.id)
                    isQueuePaused = false
                    UploadWorker.enqueueWork(context)
                    tasks = dbHelper.getAllTasks()
                    Toast.makeText(context, "Resuming ${task.fileName}", Toast.LENGTH_SHORT).show()
                }
                val onCancelAct = {
                    UploadWorker.requestPauseTask(task.id)
                    dbHelper.deleteTask(task.id)
                    FileSplitter.cleanupCachedSplitUri(context, task.uriString)
                    tasks = dbHelper.getAllTasks()
                }
                val onRetryAct = {
                    UploadWorker.clearPauseFlags(task.id)
                    dbHelper.saveSetting("queue_paused", "false")
                    dbHelper.resetTaskForRetry(task.id)
                    isQueuePaused = false
                    UploadWorker.enqueueWork(context)
                    tasks = dbHelper.getAllTasks()
                }
                val onSkipAct = {
                    dbHelper.setSkipOrderHold(task.id, true)
                    tasks = dbHelper.getAllTasks()
                    Toast.makeText(context, "Released delivery-order hold", Toast.LENGTH_SHORT).show()
                }
                val onForgetAct = {
                    pendingForgetTask = task
                }
                if (viewMode == "compact") {
                    CompactTaskRow(
                        task = task,
                        onResume = onResumeAct,
                        onRetry = onRetryAct,
                        onSkipHold = onSkipAct,
                        onCancel = onCancelAct
                    )
                } else {
                    TaskCard(
                        task = task,
                        onPause = onPauseAct,
                        onResume = onResumeAct,
                        onCancel = onCancelAct,
                        onRetry = onRetryAct,
                        onSkipHold = onSkipAct,
                        onForget = onForgetAct
                    )
                }
            }
        }
    }

    pendingForgetTask?.let { ft ->
        AlertDialog(
            onDismissRequest = { pendingForgetTask = null },
            title = { Text("Forget Completed Record?", fontWeight = FontWeight.Bold, color = TextPrimary) },
            text = {
                Text(
                    text = "Remove local completion history for \"${ft.fileName}\" so it can be re-uploaded with Auto-skip ON?\n\nThis does NOT delete the file from Telegram or your phone.",
                    fontSize = 13.sp,
                    color = TextSecondary
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingForgetTask = null
                        dbHelper.forgetCompletedRecord(
                            targetChat = ft.targetChat,
                            fileName = ft.fileName,
                            fileSize = ft.fileSize,
                            messageId = ft.telegramMessageId,
                            parentSha256 = ft.parentSha256
                        )
                        tasks = dbHelper.getAllTasks()
                        Toast.makeText(context, "Forgot '${ft.fileName}' locally — re-upload allowed.", Toast.LENGTH_SHORT).show()
                    }
                ) {
                    Text("Yes, Forget", color = AccentAmber, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingForgetTask = null }) {
                    Text("Cancel", color = TextSecondary)
                }
            },
            containerColor = TelegramCardBg
        )
    }

    if (showReportsDialog) {
        val reportsList = remember(showReportsDialog, tasks.size) { SessionReportWriter.listReports(context) }
        AlertDialog(
            onDismissRequest = { showReportsDialog = false },
            title = { Text("📄 Upload Session Reports", color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 380.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (reportsList.isEmpty()) {
                        Text("No session reports generated yet.", color = TextSecondary, fontSize = 12.sp)
                    } else {
                        reportsList.forEach { rep ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(rep.sessionId, color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                    Text(rep.summaryLine, color = TextSecondary, fontSize = 10.sp)
                                }
                                TextButton(onClick = {
                                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_SUBJECT, "Upload Report: ${rep.sessionId}")
                                        putExtra(Intent.EXTRA_TEXT, rep.txtFile.readText())
                                    }
                                    context.startActivity(Intent.createChooser(shareIntent, "Share Upload Report"))
                                }) {
                                    Text("Share", color = TelegramLightBlue, fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showReportsDialog = false }) { Text("Close", color = TelegramLightBlue) }
            },
            containerColor = TelegramCardBg
        )
    }
}

private fun itMatchesActive(status: String): Boolean {
    return status == "pending" || status == "queued" || status == "retrying"
}

@Composable
private fun CompactTaskRow(
    task: UploadTask,
    onResume: () -> Unit,
    onRetry: () -> Unit,
    onSkipHold: () -> Unit,
    onCancel: () -> Unit
) {
    val statusColor = when (task.status) {
        "completed" -> AccentGreen
        "uploading" -> TelegramBlue
        "relayed" -> TelegramLightBlue
        "retrying" -> AccentAmber
        "paused" -> AccentPurple
        "failed" -> AccentRed
        else -> TextSecondary
    }
    val dateLabel = dateKeyForMs(task.completedAt ?: task.createdAt).ifEmpty { "-" }
    val msgLabel = task.telegramMessageId?.let { "#$it" } ?: ""
    val isUploading = task.status == "uploading"

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (isUploading) TelegramBlue.copy(alpha = 0.10f) else TelegramCardBg)
            .border(1.dp, if (isUploading) TelegramBlue else TelegramBorder, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = task.fileName,
                color = TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = "${task.chatTitle.ifBlank { task.targetChat }} • ${formatBytes(task.fileSize)} • $dateLabel" +
                    (if (msgLabel.isNotEmpty()) " • $msgLabel" else ""),
                color = TextSecondary,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (!task.errorMessage.isNullOrEmpty() && task.status != "completed" && task.status != "paused") {
                Text(
                    text = "⚡ ${task.errorMessage}",
                    color = AccentAmber,
                    fontSize = 9.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        val compactSpeed = if (isUploading) UploadWorker.formatSpeed(UploadWorker.getLiveSpeed(task.id)?.bytesPerSecond ?: 0.0) else ""
        Text(
            text = when {
                isUploading && compactSpeed.isNotEmpty() -> "$compactSpeed • ${task.progressPercent}%"
                isUploading -> "${task.progressPercent}%"
                else -> task.status.uppercase()
            },
            color = statusColor,
            fontSize = 9.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .clip(RoundedCornerShape(4.dp))
                .background(statusColor.copy(alpha = 0.15f))
                .padding(horizontal = 5.dp, vertical = 2.dp)
        )
        if (task.status == "paused") {
            TextButton(onClick = onResume, contentPadding = PaddingValues(horizontal = 4.dp), modifier = Modifier.height(24.dp)) {
                Text("▶", fontSize = 11.sp, color = TelegramLightBlue)
            }
        } else if (task.status == "failed" || task.status == "retrying") {
            TextButton(onClick = onRetry, contentPadding = PaddingValues(horizontal = 4.dp), modifier = Modifier.height(24.dp)) {
                Text("↻", fontSize = 12.sp, color = TelegramLightBlue)
            }
        }
        if (task.status == "retrying" && !task.skipOrderHold) {
            TextButton(onClick = onSkipHold, contentPadding = PaddingValues(horizontal = 4.dp), modifier = Modifier.height(24.dp)) {
                Text("⏭", fontSize = 11.sp, color = AccentAmber)
            }
        }
        if (task.status != "completed" && task.status != "cancelled") {
            TextButton(onClick = onCancel, contentPadding = PaddingValues(horizontal = 4.dp), modifier = Modifier.height(24.dp)) {
                Text("✕", fontSize = 11.sp, color = AccentRed)
            }
        }
    }
}

@Composable
private fun StatBox(
    label: String,
    value: String,
    sub: String,
    color: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = TelegramCardBg),
        shape = RoundedCornerShape(10.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, TelegramBorder),
        modifier = modifier
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Text(text = label, color = TextMuted, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
            Text(text = value, color = color, fontSize = 16.sp, fontWeight = FontWeight.Bold)
            Text(text = sub, color = TextSecondary, fontSize = 9.sp)
        }
    }
}

@Composable
private fun TaskCard(
    task: UploadTask,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onSkipHold: () -> Unit,
    onForget: () -> Unit = {}
) {
    val statusColor = when (task.status) {
        "completed" -> AccentGreen
        "uploading" -> TelegramBlue
        "relayed" -> TelegramLightBlue
        "retrying" -> AccentAmber
        "paused" -> AccentPurple
        "failed" -> AccentRed
        else -> TextSecondary
    }

    val icon = when (task.mediaType) {
        "video" -> "🎬"
        "photo" -> "🖼"
        "audio" -> "🎵"
        else -> "📄"
    }

    val isUploading = task.status == "uploading"
    val borderStroke = if (isUploading) {
        androidx.compose.foundation.BorderStroke(1.5.dp, TelegramBlue)
    } else {
        androidx.compose.foundation.BorderStroke(1.dp, TelegramBorder)
    }

    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (isUploading) TelegramBlue.copy(alpha = 0.08f) else TelegramCardBg
        ),
        shape = RoundedCornerShape(10.dp),
        border = borderStroke,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(text = icon, fontSize = 18.sp)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = task.fileName,
                            color = TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "To: ${task.chatTitle.ifEmpty { task.targetChat }}",
                                color = TextSecondary,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false)
                            )
                            Text(
                                text = " • ${formatBytes(task.fileSize)}",
                                color = TextSecondary,
                                fontSize = 11.sp,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }

                // Status Badge
                Text(
                    text = if (isUploading) "📌 UPLOADING NOW" else task.status.uppercase(),
                    color = statusColor,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(statusColor.copy(alpha = 0.15f))
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Progress Bar
            LinearProgressIndicator(
                progress = { task.progressPercent / 100f },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp)),
                color = if (task.status == "completed") AccentGreen else TelegramBlue,
                trackColor = TelegramSecondaryBg,
            )

            Spacer(modifier = Modifier.height(6.dp))

            // Progress Metrics & Actions (stacked cleanly so 4 action buttons never clip)
            val liveMetrics = if (isUploading) UploadWorker.formatSpeedAndEta(task.id) else ""
            Text(
                text = "${formatBytes(task.bytesUploaded)} of ${formatBytes(task.fileSize)} (${task.progressPercent}%)" +
                    (if (liveMetrics.isNotEmpty()) " • $liveMetrics" else ""),
                color = if (liveMetrics.isNotEmpty()) TelegramLightBlue else TextSecondary,
                fontSize = 11.sp
            )

            Spacer(modifier = Modifier.height(4.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (task.status == "uploading" || task.status == "pending" || task.status == "retrying") {
                        TextButton(
                            onClick = onPause,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(26.dp)
                        ) {
                            Text("⏸ Pause", fontSize = 11.sp, color = AccentAmber)
                        }
                    } else if (task.status == "paused") {
                        TextButton(
                            onClick = onResume,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(26.dp)
                        ) {
                            Text("▶ Resume", fontSize = 11.sp, color = TelegramLightBlue)
                        }
                    }

                    if (task.status == "failed" || task.status == "retrying") {
                        TextButton(
                            onClick = onRetry,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(26.dp)
                        ) {
                            Text("Retry", fontSize = 11.sp, color = TelegramLightBlue)
                        }
                    }
                    if (task.status == "retrying" && !task.skipOrderHold) {
                        TextButton(
                            onClick = onSkipHold,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(26.dp)
                        ) {
                            Text("⏭ Skip", fontSize = 11.sp, color = AccentAmber)
                        }
                    }

                    if (task.status != "completed" && task.status != "cancelled") {
                        TextButton(
                            onClick = onCancel,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(26.dp)
                        ) {
                            Text("Cancel", fontSize = 11.sp, color = AccentRed)
                        }
                    } else if (task.status == "completed") {
                        val msgTag = task.telegramMessageId?.let { " • #$it" } ?: ""
                        TextButton(
                            onClick = onForget,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(24.dp)
                        ) {
                            Text("↻ Forget…", fontSize = 10.sp, color = TextMuted)
                        }
                        Text(
                            text = "Delivered ✓$msgTag",
                            color = AccentGreen,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            if (task.status == "paused") {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "⏸ Paused — ready to resume whenever you're ready",
                    color = AccentPurple,
                    fontSize = 10.sp
                )
            } else if (!task.errorMessage.isNullOrEmpty() && task.status != "completed") {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "⚡ ${task.errorMessage} (Attempt ${task.retryCount}/${task.maxRetries})",
                    color = AccentAmber,
                    fontSize = 10.sp
                )
            }
        }
    }
}
