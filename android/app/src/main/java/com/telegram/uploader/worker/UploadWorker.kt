package com.telegram.uploader.worker

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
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
import com.telegram.uploader.network.ProgressRequestBody
import com.telegram.uploader.network.TelegramApiClient
import com.telegram.uploader.utils.FileSplitter
import com.telegram.uploader.utils.SessionReportWriter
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

        @Volatile
        var isQueuePausedFlag: Boolean = false

        private val pausedTaskIds = ConcurrentHashMap.newKeySet<Long>()
        private val activeCalls = ConcurrentHashMap<Long, Call>()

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

        val botToken = dbHelper.getSetting("bot_token", "")
        if (botToken.isEmpty()) {
            return Result.failure(workDataOf("error" to "Bot token not configured"))
        }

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

        var hasFailures = false
        var completedAny = false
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

        while (true) {
            if (isQueuePausedFlag || dbHelper.getSetting("queue_paused", "false") == "true" || isStopped) {
                break
            }
            applyLiveQos()
            val strictOrder = dbHelper.getSetting("strict_delivery_order", "true") == "true"
            val task = dbHelper.getNextPendingTask(skippedThisRun) ?: break
            if (task.sessionId.isNotBlank()) touchedSessions.add(task.sessionId)
            pausedTaskIds.remove(task.id)
            var lastNotifyTime = 0L

            try {
                dbHelper.updateTaskStatus(task.id, "uploading")

                val result = telegramClient.uploadMedia(
                    context = appContext,
                    botToken = botToken,
                    task = task,
                    onProgress = { uploaded, total ->
                        val now = System.currentTimeMillis()
                        if (now - lastNotifyTime >= 300 || uploaded >= total) {
                            lastNotifyTime = now
                            if (pausedTaskIds.contains(task.id) || isQueuePausedFlag || isStopped) return@uploadMedia
                            val current = dbHelper.getTask(task.id)
                            if (current == null || current.status == "paused") return@uploadMedia
                            val percent = if (total > 0) ((uploaded.toDouble() / total) * 100).toInt() else 0
                            dbHelper.updateTaskProgress(task.id, uploaded)

                            // Update foreground notification with live progress
                            try {
                                notificationManager.notify(
                                    NOTIFICATION_ID,
                                    buildNotification(
                                        title = "Uploading ${task.fileName}",
                                        text = "${formatBytes(uploaded)} / ${formatBytes(total)} ($percent%)",
                                        percent = percent,
                                        ongoing = true
                                    )
                                )
                            } catch (_: Exception) {}
                        }
                    },
                    onCallCreated = { call ->
                        activeCalls[task.id] = call
                        if (pausedTaskIds.contains(task.id) || isQueuePausedFlag || isStopped) {
                            call.cancel()
                        }
                    },
                    isAborted = {
                        pausedTaskIds.contains(task.id) || isQueuePausedFlag || isStopped
                    }
                )

                activeCalls.remove(task.id)

                // Check if user paused or removed the task mid-flight
                val latestTask = dbHelper.getTask(task.id) ?: continue
                if (pausedTaskIds.remove(task.id) || latestTask.status == "paused" || isQueuePausedFlag || isStopped) {
                    if (latestTask.status != "completed") {
                        dbHelper.pauseTask(task.id)
                    }
                    continue
                }

                if (result.isSuccess) {
                    val messageId = result.getOrNull()
                    dbHelper.updateTaskStatus(task.id, "completed", messageId = messageId)
                    if (dbHelper.getSetting("auto_clear_task_cache", "true") == "true") {
                        FileSplitter.cleanupTaskTempCache(appContext, task.uriString)
                    }
                    completedAny = true
                } else {
                    val error = result.exceptionOrNull()?.message ?: "Unknown upload failure"
                    val isPermanent = error.startsWith("Media access expired") ||
                        error.contains("Unauthorized", ignoreCase = true) ||
                        error.contains("chat not found", ignoreCase = true)
                    if (isPermanent) {
                        dbHelper.updateTaskStatus(task.id, "failed", errorMessage = error)
                        skippedThisRun.add(task.id)
                    } else if (isTransientNetworkError(error)) {
                        // Do NOT burn max_retries or cascade failures across all 30 tasks on a DNS/offline blip
                        dbHelper.updateTaskStatus(task.id, "retrying", errorMessage = "Waiting for network: $error")
                        hasFailures = true
                        break
                    } else {
                        skippedThisRun.add(task.id)
                        val canRetry = dbHelper.incrementRetryCount(task.id, error)
                        if (canRetry) {
                            hasFailures = true
                        }
                        if (strictOrder && !task.skipOrderHold) {
                            break
                        }
                    }
                }
            } catch (e: Exception) {
                activeCalls.remove(task.id)
                val latestTask = dbHelper.getTask(task.id) ?: continue
                if (pausedTaskIds.remove(task.id) || latestTask.status == "paused" || isQueuePausedFlag || isStopped) {
                    if (latestTask.status != "completed") {
                        dbHelper.pauseTask(task.id)
                    }
                    continue
                }
                val errMsg = e.message ?: "Exception occurred"
                if (isTransientNetworkError(errMsg)) {
                    dbHelper.updateTaskStatus(task.id, "retrying", errorMessage = "Waiting for network: $errMsg")
                    hasFailures = true
                    break
                } else {
                    skippedThisRun.add(task.id)
                    val canRetry = dbHelper.incrementRetryCount(task.id, errMsg)
                    if (canRetry) {
                        hasFailures = true
                    }
                    if (strictOrder && !task.skipOrderHold) {
                        break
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
            if (syncChannelId.isNotEmpty()) {
                try {
                    val syncRes = telegramClient.syncWithTelegramCloud(botToken, syncChannelId, dbHelper)
                    syncRes.onSuccess { cData ->
                        dbHelper.saveSetting("cloud_sync_status", "✅ ${cData.message}")
                    }
                } catch (_: Exception) {}
            }
        }

        // Final notification update
        val activeCount = dbHelper.getActiveAndPendingTasks().size
        val pausedCount = dbHelper.getPausedTasksCount()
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

        return if (hasFailures) Result.retry() else Result.success()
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
