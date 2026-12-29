package com.telegram.uploader.worker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.telegram.uploader.MainActivity
import com.telegram.uploader.data.db.AppDatabaseHelper
import com.telegram.uploader.network.MtprotoProvider
import com.telegram.uploader.network.ProgressRequestBody
import com.telegram.uploader.network.TelegramApiClient
import com.telegram.uploader.utils.FileSplitter
import com.telegram.uploader.utils.NotificationHub
import com.telegram.uploader.utils.SessionReportWriter
import com.telegram.uploader.utils.StorageAnalyzer
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.Call
import java.util.concurrent.ConcurrentHashMap

class UploadWorker(
    private val appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    private val dbHelper = AppDatabaseHelper.getInstance(appContext)
    private val telegramClient = TelegramApiClient.getInstance()
    private val notificationManager =
        appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    companion object {
        const val CHANNEL_ID = "telegram_upload_channel"
        const val NOTIFICATION_ID = 1001
        const val WORK_NAME = "TelegramUploadWork"

        data class LiveSpeedSnapshot(
            val bytesPerSecond: Double,
            val lastBytes: Long,
            val lastTimeMs: Long,
            val totalBytes: Long
        ) {
            val etaSeconds: Long
                get() = if (bytesPerSecond > 1024.0 && totalBytes > lastBytes) {
                    ((totalBytes - lastBytes) / bytesPerSecond).toLong().coerceAtLeast(1L)
                } else 0L
        }

        @Volatile
        var isQueuePausedFlag: Boolean = false

        private val pausedTaskIds = ConcurrentHashMap.newKeySet<Long>()
        private val activeCalls = ConcurrentHashMap<Long, Call>()
        private val liveSpeeds = ConcurrentHashMap<Long, LiveSpeedSnapshot>()

        fun recordLiveProgress(taskId: Long, uploaded: Long, total: Long) {
            val now = System.currentTimeMillis()
            val prev = liveSpeeds[taskId]
            if (prev == null || uploaded < prev.lastBytes) {
                liveSpeeds[taskId] = LiveSpeedSnapshot(0.0, uploaded, now, total)
                return
            }
            val dtMs = now - prev.lastTimeMs
            val dbBytes = uploaded - prev.lastBytes
            if (dtMs >= 200L && dbBytes > 0L) {
                val instant = (dbBytes.toDouble() / dtMs.toDouble()) * 1000.0
                val smoothed = if (prev.bytesPerSecond > 0.0) (0.35 * instant + 0.65 * prev.bytesPerSecond) else instant
                liveSpeeds[taskId] = LiveSpeedSnapshot(smoothed, uploaded, now, total)
            } else if (dtMs > 4000L && dbBytes == 0L) {
                liveSpeeds[taskId] = LiveSpeedSnapshot(0.0, uploaded, now, total)
            }
        }

        fun clearLiveSpeed(taskId: Long) {
            liveSpeeds.remove(taskId)
        }

        fun getLiveSpeed(taskId: Long): LiveSpeedSnapshot? {
            val snap = liveSpeeds[taskId] ?: return null
            return if (System.currentTimeMillis() - snap.lastTimeMs > 12_000L) null else snap
        }

        fun formatSpeed(bytesPerSec: Double): String {
            if (bytesPerSec <= 1024.0) return ""
            val mb = bytesPerSec / (1024.0 * 1024.0)
            return if (mb >= 1.0) "%.1f MB/s".format(mb) else "%.0f KB/s".format(bytesPerSec / 1024.0)
        }

        fun formatEta(seconds: Long): String {
            if (seconds <= 0L) return ""
            return when {
                seconds < 60L -> "${seconds}s"
                seconds < 3600L -> "${seconds / 60L}m ${seconds % 60L}s"
                else -> "${seconds / 3600L}h ${(seconds % 3600L) / 60L}m"
            }
        }

        fun formatSpeedAndEta(taskId: Long): String {
            val snap = getLiveSpeed(taskId) ?: return ""
            val spd = formatSpeed(snap.bytesPerSecond)
            if (spd.isEmpty()) return ""
            val eta = formatEta(snap.etaSeconds)
            return if (eta.isNotEmpty()) "$spd • ETA $eta" else spd
        }

        fun requestPauseTask(taskId: Long) {
            pausedTaskIds.add(taskId)
            activeCalls.remove(taskId)?.cancel()
        }

        fun requestPauseAll() {
            isQueuePausedFlag = true
            activeCalls.values.forEach { it.cancel() }
            activeCalls.clear()
        }

        fun clearPauseFlags(taskId: Long? = null) {
            isQueuePausedFlag = false
            if (taskId != null) {
                pausedTaskIds.remove(taskId)
            } else {
                pausedTaskIds.clear()
            }
        }

        fun enqueueWork(context: Context) {
            val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            val req = OneTimeWorkRequestBuilder<UploadWorker>().setConstraints(constraints).build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, req)
        }

        fun ensureWorkScheduled(context: Context) {
            val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            val req = OneTimeWorkRequestBuilder<UploadWorker>().setConstraints(constraints).build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, req)
        }

        fun pauseAll(context: Context, dbHelper: AppDatabaseHelper): Int {
            requestPauseAll()
            dbHelper.saveSetting("queue_paused", "true")
            val count = dbHelper.pauseAllActiveTasks()
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
            return count
        }

        fun resumeAll(context: Context, dbHelper: AppDatabaseHelper): Int {
            clearPauseFlags()
            dbHelper.saveSetting("queue_paused", "false")
            val count = dbHelper.resumeAllPausedTasks()
            if (count > 0 || dbHelper.getActiveAndPendingTasks().isNotEmpty()) {
                enqueueWork(context)
            }
            return count
        }
    }

    override suspend fun doWork(): Result {
        createNotificationChannel()

        val transportMode = dbHelper.getSetting("upload_transport_mode", com.telegram.uploader.BuildConfig.DEFAULT_TRANSPORT)
        val botToken = dbHelper.getSetting("bot_token", "")
        if (transportMode != "mac_relay" && transportMode != "native_mtproto" && botToken.isEmpty()) {
            return Result.failure(workDataOf("error" to "Bot token not configured"))
        }

        // Apply tuned streaming buffer size (256 KB / 512 KB / 1024 KB)
        val bufferKb = dbHelper.getSetting("upload_buffer_kb", "512").toIntOrNull()?.coerceIn(128, 2048) ?: 512
        ProgressRequestBody.bufferSizeBytes = bufferKb * 1024

        isQueuePausedFlag = dbHelper.getSetting("queue_paused", "false") == "true"
        if (isQueuePausedFlag) {
            return Result.success()
        }

        // Show initial foreground notification safely (Android 12+ may restrict FGS from some background states)
        try {
            setForeground(createForegroundInfo("Preparing uploads...", 0, 0, 0))
        } catch (_: Exception) {}

        // Recover any tasks stuck in 'uploading' if an earlier upload stopped unexpectedly
        dbHelper.recoverInterruptedTasks()

        // Hold CPU WakeLock + low-latency WifiLock only while actively uploading so OxygenOS / Android 17
        // does not throttle Wi-Fi throughput when the screen turns off. Always released in finally.
        val powerMgr = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = try {
            powerMgr?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TelegramUploader:UploadWakeLock")?.apply {
                setReferenceCounted(false)
                acquire(60L * 60L * 1000L)
            }
        } catch (_: Exception) { null }
        val wifiMgr = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        val wifiLock = try {
            wifiMgr?.createWifiLock(wifiMode, "TelegramUploader:UploadWifiLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) { null }

        try {
        var hasFailures = false
        var completedAny = false
        var sessionCompletedCount = 0
        var sessionFailedCount = 0
        var sessionCompletedBytes = 0L
        val skippedThisRun = HashSet<Long>()
        val touchedSessions = HashSet<String>()

        fun applyLiveQos() {
            val mbps = dbHelper.getSetting("speed_limit_mbps", "0").toDoubleOrNull() ?: 0.0
            ProgressRequestBody.maxBytesPerSecond = if (mbps > 0.0) (mbps * 1024.0 * 1024.0).toLong() else 0L
        }
        applyLiveQos()

        fun isTransientNetworkError(msg: String): Boolean {
            val lower = msg.lowercase()
            return lower.contains("unable to resolve host") ||
                lower.contains("unknownhost") ||
                lower.contains("no address associated") ||
                lower.contains("connectexception") ||
                lower.contains("failed to connect") ||
                lower.contains("timeout") ||
                lower.contains("timed out") ||
                lower.contains("network is unreachable") ||
                lower.contains("software caused connection abort") ||
                lower.contains("connection reset") ||
                lower.contains("broken pipe")
        }

        val apiBaseUrl = TelegramApiClient.getEffectiveBotApiBase(dbHelper)
        val effectiveConcurrency = if (
            transportMode == "bot_public" &&
            dbHelper.getSetting("strict_delivery_order", "true") != "true"
        ) {
            (dbHelper.getSetting("bot_concurrency", "2").toIntOrNull() ?: 2).coerceIn(1, 3)
        } else {
            1
        }

        suspend fun processOneTask(task: com.telegram.uploader.data.model.UploadTask): String {
            if (task.sessionId.isNotBlank()) synchronized(touchedSessions) { touchedSessions.add(task.sessionId) }
            pausedTaskIds.remove(task.id)
            var lastNotifyTime = 0L
            try {
                dbHelper.updateTaskStatus(task.id, "uploading")

                if (transportMode == "native_mtproto" && !com.telegram.uploader.BuildConfig.HAS_MTPROTO) {
                    val err = "Native MTProto (TDLib) is not bundled in the Lite APK. Install the Full (arm64-v8a) APK or switch to Public Bot API / Mac Relay / Local Bot API in Settings."
                    dbHelper.updateTaskStatus(task.id, "failed", errorMessage = err)
                    synchronized(skippedThisRun) { skippedThisRun.add(task.id) }
                    NotificationHub.emit(appContext, "error", "❌ Upload Mode Unavailable", err, level = "error", showOsNotification = true)
                    return "permanent_fail"
                }

                val progressCb: (Long, Long) -> Unit = progressLabel@{ uploaded, total ->
                    val now = System.currentTimeMillis()
                    if (now - lastNotifyTime >= 300 || uploaded >= total) {
                        lastNotifyTime = now
                        if (pausedTaskIds.contains(task.id) || isQueuePausedFlag || isStopped) return@progressLabel
                        val current = dbHelper.getTask(task.id)
                        if (current == null || current.status == "paused") return@progressLabel
                        recordLiveProgress(task.id, uploaded, total)
                        val percent = if (total > 0) ((uploaded.toDouble() / total) * 100).toInt() else 0
                        val speedNote = formatSpeedAndEta(task.id).let { if (it.isNotEmpty()) " • $it" else "" }
                        dbHelper.updateTaskProgress(task.id, uploaded)
                        try {
                            notificationManager.notify(
                                NOTIFICATION_ID,
                                buildNotification(
                                    title = "Uploading ${task.fileName}",
                                    text = "${formatBytes(uploaded)} / ${formatBytes(total)} ($percent%)$speedNote",
                                    percent = percent,
                                    ongoing = true
                                )
                            )
                        } catch (_: Exception) {}
                    }
                }

                var usedMacUrl = ""
                val result = when (transportMode) {
                    "native_mtproto" -> {
                        MtprotoProvider.get().uploadFile(
                            context = appContext,
                            task = task,
                            onProgress = progressCb,
                            isAborted = { pausedTaskIds.contains(task.id) || isQueuePausedFlag || isStopped }
                        )
                    }
                    "mac_relay" -> {
                        var macUrl = dbHelper.getSetting("mac_server_url", "").trim()
                        if (macUrl.isEmpty()) {
                            macUrl = telegramClient.discoverDesktopServer(appContext, timeoutMs = 2000L).orEmpty()
                            if (macUrl.isNotEmpty()) dbHelper.saveSetting("mac_server_url", macUrl)
                        }
                        usedMacUrl = macUrl
                        telegramClient.relayFileToDesktopServer(
                            context = appContext,
                            serverUrl = macUrl,
                            task = task,
                            onProgress = progressCb,
                            onCallCreated = { call ->
                                activeCalls[task.id] = call
                                if (pausedTaskIds.contains(task.id) || isQueuePausedFlag || isStopped) call.cancel()
                            },
                            isAborted = { pausedTaskIds.contains(task.id) || isQueuePausedFlag || isStopped }
                        )
                    }
                    else -> {
                        telegramClient.uploadMedia(
                            context = appContext,
                            botToken = botToken,
                            task = task,
                            onProgress = progressCb,
                            onCallCreated = { call ->
                                activeCalls[task.id] = call
                                if (pausedTaskIds.contains(task.id) || isQueuePausedFlag || isStopped) call.cancel()
                            },
                            isAborted = { pausedTaskIds.contains(task.id) || isQueuePausedFlag || isStopped },
                            apiBaseUrl = apiBaseUrl
                        )
                    }
                }

                activeCalls.remove(task.id)
                clearLiveSpeed(task.id)

                val latestTask = dbHelper.getTask(task.id) ?: return "continue"
                if (pausedTaskIds.remove(task.id) || latestTask.status == "paused" || isQueuePausedFlag || isStopped) {
                    if (latestTask.status != "completed") dbHelper.pauseTask(task.id)
                    return "continue"
                }

                if (result.isSuccess) {
                    val returnedId = result.getOrNull()
                    if (transportMode == "mac_relay") {
                        dbHelper.updateRelayedTask(task.id, returnedId ?: 0L, usedMacUrl)
                    } else {
                        dbHelper.updateTaskStatus(task.id, "completed", messageId = returnedId)
                        if (task.parentSha256.isNotBlank() && task.splitTotalParts > 0) {
                            try {
                                dbHelper.recordSplitSetIfComplete(task.copy(status = "completed", telegramMessageId = returnedId))
                            } catch (_: Exception) {}
                        }
                    }
                    if (dbHelper.getSetting("auto_clear_task_cache", "true") == "true") {
                        FileSplitter.cleanupTaskTempCache(appContext, task.uriString)
                    }
                    NotificationHub.emit(
                        appContext,
                        eventType = "file_done",
                        title = if (transportMode == "mac_relay") "🖥 Relayed to Mac: ${task.fileName}" else "✅ Uploaded: ${task.fileName}",
                        body = formatBytes(task.fileSize) + (if (transportMode != "mac_relay" && returnedId != null) " • Msg #$returnedId" else ""),
                        level = "success"
                    )
                    return "completed"
                } else {
                    val rawError = result.exceptionOrNull()?.message ?: "Unknown upload failure"
                    val isTooBig = rawError.contains("Request Entity Too Large", ignoreCase = true) ||
                        rawError.contains("file is too big", ignoreCase = true)
                    val error = if (isTooBig) {
                        if (transportMode == "bot_local_server") {
                            "File exceeds Local Bot API server limit (~2 GB) — keep Auto-Split ON."
                        } else {
                            "File exceeds Public Bot API 50 MB limit — use 48 MB Auto-Split, Mac Relay (1.9 GB), or Local Bot API Server."
                        }
                    } else {
                        rawError
                    }
                    val lowerErr = error.lowercase()
                    val isRateLimited = lowerErr.contains("flood_wait") ||
                        lowerErr.contains("too many requests") ||
                        lowerErr.contains("retry after")
                    val isPermanent = isTooBig ||
                        error.startsWith("Media access expired") ||
                        lowerErr.contains("unauthorized") ||
                        lowerErr.contains("chat not found") ||
                        lowerErr.contains("tdlib cannot access chat") ||
                        lowerErr.contains("supergroup not found") ||
                        lowerErr.contains("basic group not found") ||
                        lowerErr.contains("enter your api_id and api_hash") ||
                        lowerErr.contains("not signed in yet") ||
                        lowerErr.contains("not bundled in the lite apk")
                    if (isPermanent) {
                        dbHelper.updateTaskStatus(task.id, "failed", errorMessage = error)
                        synchronized(skippedThisRun) { skippedThisRun.add(task.id) }
                        NotificationHub.emit(appContext, "error", "❌ Upload Failed: ${task.fileName}", error, level = "error", showOsNotification = true)
                        return "permanent_fail"
                    } else if (isRateLimited || isTransientNetworkError(error)) {
                        val prefix = if (isRateLimited) "Rate-limited by Telegram (backing off): " else "Waiting for network: "
                        dbHelper.updateTaskStatus(task.id, "retrying", errorMessage = "$prefix$error")
                        return "transient_break"
                    } else {
                        synchronized(skippedThisRun) { skippedThisRun.add(task.id) }
                        val canRetry = dbHelper.incrementRetryCount(task.id, error)
                        if (!canRetry) {
                            NotificationHub.emit(appContext, "error", "❌ Upload Failed: ${task.fileName}", error, level = "error", showOsNotification = true)
                        }
                        return if (canRetry) "retry_fail" else "permanent_fail"
                    }
                }
            } catch (e: Exception) {
                activeCalls.remove(task.id)
                clearLiveSpeed(task.id)
                val latestTask = dbHelper.getTask(task.id) ?: return "continue"
                if (pausedTaskIds.remove(task.id) || latestTask.status == "paused" || isQueuePausedFlag || isStopped) {
                    if (latestTask.status != "completed") dbHelper.pauseTask(task.id)
                    return "continue"
                }
                val errMsg = e.message ?: "Exception occurred"
                return if (isTransientNetworkError(errMsg)) {
                    dbHelper.updateTaskStatus(task.id, "retrying", errorMessage = "Waiting for network: $errMsg")
                    "transient_break"
                } else {
                    synchronized(skippedThisRun) { skippedThisRun.add(task.id) }
                    val canRetry = dbHelper.incrementRetryCount(task.id, errMsg)
                    if (!canRetry) {
                        NotificationHub.emit(appContext, "error", "❌ Upload Failed: ${task.fileName}", errMsg, level = "error", showOsNotification = true)
                    }
                    if (canRetry) "retry_fail" else "permanent_fail"
                }
            }
        }

        while (true) {
            if (isQueuePausedFlag || dbHelper.getSetting("queue_paused", "false") == "true" || isStopped) {
                break
            }
            applyLiveQos()
            val strictOrder = dbHelper.getSetting("strict_delivery_order", "true") == "true"

            if (effectiveConcurrency > 1) {
                val batch = mutableListOf<com.telegram.uploader.data.model.UploadTask>()
                val batchExclude = HashSet(skippedThisRun)
                repeat(effectiveConcurrency) {
                    val nxt = dbHelper.getNextPendingTask(batchExclude) ?: return@repeat
                    batch.add(nxt)
                    batchExclude.add(nxt.id)
                }
                if (batch.isEmpty()) break
                val outcomes = coroutineScope {
                    batch.map { t -> async { t to processOneTask(t) } }.awaitAll()
                }
                var breakLoop = false
                for ((t, outcome) in outcomes) {
                    when (outcome) {
                        "completed" -> { completedAny = true; sessionCompletedCount++; sessionCompletedBytes += t.fileSize }
                        "transient_break" -> { hasFailures = true; breakLoop = true }
                        "retry_fail" -> { hasFailures = true }
                        "permanent_fail" -> { sessionFailedCount++ }
                    }
                }
                if (breakLoop) break
            } else {
                val task = dbHelper.getNextPendingTask(skippedThisRun) ?: break
                val outcome = processOneTask(task)
                when (outcome) {
                    "completed" -> { completedAny = true; sessionCompletedCount++; sessionCompletedBytes += task.fileSize }
                    "transient_break" -> { hasFailures = true; break }
                    "retry_fail" -> {
                        hasFailures = true
                        if (strictOrder && !task.skipOrderHold) break
                    }
                    "permanent_fail" -> {
                        sessionFailedCount++
                        if (strictOrder && !task.skipOrderHold) break
                    }
                }
            }
        }

        // Poll Mac Relay tasks to sync final Telegram delivery status & #msg ID
        val relayedTasks = dbHelper.getRelayedTasks()
        for (rt in relayedTasks) {
            val pollUrl = rt.relayedMacUrl.ifBlank { dbHelper.getSetting("mac_server_url", "").trim() }
            if (pollUrl.isEmpty() || rt.relayedMacTaskId <= 0L) continue
            telegramClient.pollDesktopTaskStatus(pollUrl, rt.relayedMacTaskId).onSuccess { st ->
                when (st.status) {
                    "completed" -> {
                        dbHelper.updateTaskStatus(rt.id, "completed", errorMessage = "Delivered via Mac Relay", messageId = st.messageId)
                        if (rt.parentSha256.isNotBlank() && rt.splitTotalParts > 0) {
                            try {
                                dbHelper.recordSplitSetIfComplete(rt.copy(status = "completed", telegramMessageId = st.messageId))
                            } catch (_: Exception) {}
                        }
                        NotificationHub.emit(
                            appContext,
                            "file_done",
                            "✅ Mac Relay Delivered: ${rt.fileName}",
                            formatBytes(rt.fileSize) + (st.messageId?.let { " • Msg #$it" } ?: ""),
                            level = "success"
                        )
                    }
                    "failed", "cancelled" -> {
                        dbHelper.updateTaskStatus(rt.id, st.status, errorMessage = st.errorMessage ?: "Failed on Mac Relay")
                        NotificationHub.emit(
                            appContext,
                            "error",
                            "❌ Mac Relay ${st.status.uppercase()}: ${rt.fileName}",
                            st.errorMessage ?: "Check Mac app queue",
                            level = "error",
                            showOsNotification = true
                        )
                    }
                }
            }
        }

        // Write updated per-session report files locally
        for (sid in touchedSessions) {
            try {
                val sTasks = dbHelper.getTasksBySession(sid)
                if (sTasks.isNotEmpty()) {
                    SessionReportWriter.writeSessionReport(appContext, sid, sTasks)
                }
            } catch (_: Exception) {}
        }

        if (completedAny) {
            val syncChannelId = dbHelper.getSetting("sync_channel_id", "").trim()
            if (syncChannelId.isNotEmpty() && botToken.isNotEmpty()) {
                try {
                    val syncRes = telegramClient.syncWithTelegramCloud(botToken, syncChannelId, dbHelper)
                    syncRes.onSuccess { cData ->
                        dbHelper.saveSetting("cloud_sync_status", "✅ ${cData.message}")
                    }
                } catch (_: Exception) {}
            }
        }

        // Session-end cache sweep + notifications
        val activeCount = dbHelper.getActiveAndPendingTasks().size
        val pausedCount = dbHelper.getPausedTasksCount()
        if (activeCount == 0 && pausedCount == 0 && (sessionCompletedCount > 0 || sessionFailedCount > 0)) {
            var freedBytes = 0L
            var deletedCount = 0
            if (dbHelper.getSetting("auto_clear_task_cache", "true") == "true") {
                val protectedUris = dbHelper.getAllTasks()
                    .filter { it.status in setOf("pending", "uploading", "retrying", "paused") }
                    .map { it.uriString }
                    .toSet()
                val res = StorageAnalyzer.sweepAllReclaimableCaches(appContext, protectedUris)
                freedBytes = res.first
                deletedCount = res.second
                if (freedBytes > 0L || deletedCount > 0) {
                    NotificationHub.emit(
                        appContext,
                        eventType = "cache_cleared",
                        title = "🧹 Session Upload Cache Cleared",
                        body = "Freed ${formatBytes(freedBytes)} across $deletedCount temp file(s).",
                        level = "info",
                        showOsNotification = false
                    )
                }
            }
            val cacheNote = if (freedBytes > 0L) " • Cache freed: ${formatBytes(freedBytes)}" else " • Cache clean"
            NotificationHub.emit(
                appContext,
                eventType = "session_done",
                title = "🎉 Upload Session Completed",
                body = "$sessionCompletedCount done (${formatBytes(sessionCompletedBytes)}) • $sessionFailedCount failed$cacheNote",
                level = if (sessionFailedCount > 0) "warning" else "success",
                showOsNotification = true
            )
        }
        try {
            if (activeCount == 0 && pausedCount > 0) {
                notificationManager.notify(
                    NOTIFICATION_ID,
                    buildNotification(
                        title = "Uploads Paused ($pausedCount)",
                        text = "Saved for later. Tap Resume in Queue when ready.",
                        percent = 0,
                        ongoing = false
                    )
                )
            } else if (activeCount == 0 && !hasFailures) {
                notificationManager.notify(
                    NOTIFICATION_ID,
                    buildNotification(
                        title = "Uploads Completed",
                        text = "All media successfully delivered to Telegram!",
                        percent = 100,
                        ongoing = false
                    )
                )
            }
        } catch (_: Exception) {}

        return if (hasFailures) Result.retry() else Result.success()
        } finally {
            liveSpeeds.clear()
            try { if (wifiLock?.isHeld == true) wifiLock.release() } catch (_: Exception) {}
            try { if (wakeLock?.isHeld == true) wakeLock.release() } catch (_: Exception) {}
        }
    }

    private fun createForegroundInfo(
        title: String,
        uploaded: Long,
        total: Long,
        percent: Int
    ): ForegroundInfo {
        val notification = buildNotification(
            title = title,
            text = if (total > 0) "${formatBytes(uploaded)} of ${formatBytes(total)}" else "Starting...",
            percent = percent,
            ongoing = true
        )

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(
        title: String,
        text: String,
        percent: Int,
        ongoing: Boolean
    ) = NotificationCompat.Builder(appContext, CHANNEL_ID)
        .setContentTitle(title)
        .setContentText(text)
        .setSmallIcon(android.R.drawable.stat_sys_upload)
        .setOngoing(ongoing)
        .setOnlyAlertOnce(true)
        .setProgress(100, percent, percent == 0)
        .setContentIntent(
            PendingIntent.getActivity(
                appContext,
                0,
                Intent(appContext, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        .build()

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Telegram Upload Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows progress of background media uploads to Telegram"
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        val digitGroups = (Math.log10(bytes.toDouble()) / Math.log10(1024.0)).toInt().coerceIn(0, units.size - 1)
        val value = bytes / Math.pow(1024.0, digitGroups.toDouble())
        return "%.1f %s".format(value, units[digitGroups])
    }
}
