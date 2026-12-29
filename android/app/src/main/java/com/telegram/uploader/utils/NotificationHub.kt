package com.telegram.uploader.utils

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.telegram.uploader.MainActivity
import com.telegram.uploader.data.db.AppDatabaseHelper
import com.telegram.uploader.network.TelegramApiClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object NotificationHub {
    const val ALERTS_CHANNEL_ID = "telegram_upload_alerts"
    private const val ALERT_NOTIF_BASE = 3000

    fun redactSecrets(raw: String, extraSecrets: List<String> = emptyList()): String {
        var out = raw.replace(Regex("\\b\\d{6,12}:[A-Za-z0-9_-]{20,}\\b"), "[REDACTED_TOKEN]")
        extraSecrets.forEach { sec ->
            val clean = sec.trim()
            if (clean.length >= 8) out = out.replace(clean, "[REDACTED_SECRET]")
        }
        return out
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        val digitGroups = (Math.log10(bytes.toDouble()) / Math.log10(1024.0)).toInt().coerceIn(0, units.size - 1)
        val value = bytes / Math.pow(1024.0, digitGroups.toDouble())
        return "%.1f %s".format(value, units[digitGroups])
    }

    suspend fun emit(
        context: Context,
        eventType: String,
        title: String,
        body: String,
        level: String = "info",
        forceTelegram: Boolean = false,
        showOsNotification: Boolean = false
    ) = withContext(Dispatchers.IO) {
        val db = AppDatabaseHelper.getInstance(context)
        val savedHash = db.getSetting("mtproto_api_hash", "")
        val savedDbKey = db.getSetting("tdlib_db_key", "")
        val extras = listOf(savedHash, savedDbKey)
        val safeTitle = redactSecrets(title, extras).trim()
        val safeBody = redactSecrets(body, extras).trim()

        val botToken = db.getSetting("bot_token", "").trim()
        val notifyChatId = db.getSetting("notify_chat_id", "").trim()
        val toggleKey = when (eventType) {
            "file_done" -> "notify_on_file_done"
            "session_done" -> "notify_on_session_done"
            "cache_cleared" -> "notify_on_cache_cleared"
            "error" -> "notify_on_error"
            else -> ""
        }
        val defaultOn = eventType != "file_done"
        val shouldPushTg = forceTelegram || (
            botToken.isNotEmpty() &&
                notifyChatId.isNotEmpty() &&
                toggleKey.isNotEmpty() &&
                db.getSetting(toggleKey, defaultOn.toString()) == "true"
            )

        var tgSent = false
        if (shouldPushTg && botToken.isNotEmpty() && notifyChatId.isNotEmpty()) {
            val baseApiUrl = TelegramApiClient.getEffectiveBotApiBase(db)
            val text = if (safeBody.isNotEmpty()) "$safeTitle\n$safeBody" else safeTitle
            val res = TelegramApiClient.getInstance().sendTextMessage(botToken, notifyChatId, text, baseApiUrl)
            tgSent = res.isSuccess
        }

        val id = db.insertNotification(
            eventType = eventType,
            title = safeTitle,
            body = safeBody,
            level = level,
            telegramSent = tgSent
        )
        if (showOsNotification) {
            postOsAlert(context, ALERT_NOTIF_BASE + (id % 50).toInt(), safeTitle, safeBody)
        }
        id
    }

    private fun postOsAlert(context: Context, notifId: Int, title: String, body: String) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        ALERTS_CHANNEL_ID,
                        "Upload & Cache Alerts",
                        NotificationManager.IMPORTANCE_DEFAULT
                    ).apply {
                        description = "Session completion, cache cleared, and error notifications"
                    }
                )
            }
            val openIntent = PendingIntent.getActivity(
                context,
                notifId,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(context, ALERTS_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(openIntent)
                .setAutoCancel(true)
                .build()
            nm.notify(notifId, notif)
        } catch (_: SecurityException) {
        } catch (_: Exception) {}
    }
}
