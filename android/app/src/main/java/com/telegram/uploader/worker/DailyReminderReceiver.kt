package com.telegram.uploader.worker

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.telegram.uploader.MainActivity
import com.telegram.uploader.data.db.AppDatabaseHelper
import java.util.Calendar

class DailyReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val db = AppDatabaseHelper.getInstance(context)
        if (db.getSetting("reminder_enabled", "false") != "true") return
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            val h = db.getSetting("reminder_hour", "21").toIntOrNull() ?: 21
            val m = db.getSetting("reminder_minute", "0").toIntOrNull() ?: 0
            schedule(context, h, m)
            return
        }
        val tasks = db.getAllTasks()
        val done = tasks.count { it.status == "completed" }
        val active = tasks.count { it.status == "uploading" || it.status == "pending" || it.status == "retrying" }
        val failed = tasks.count { it.status == "failed" }
        val paused = tasks.count { it.status == "paused" }

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Daily Upload Summary", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val openIntent = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("Telegram Uploader Summary")
            .setContentText("$done done • $active active • $paused paused • $failed failed")
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .build()
        try {
            nm.notify(NOTIF_ID, notif)
        } catch (_: SecurityException) {}
    }

    companion object {
        private const val CHANNEL_ID = "telegram_upload_reminders"
        private const val NOTIF_ID = 2002
        private const val REQ_CODE = 4201

        fun schedule(context: Context, hour: Int, minute: Int) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = PendingIntent.getBroadcast(
                context, REQ_CODE, Intent(context, DailyReminderReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val cal = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0)
                if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
            }
            am.setInexactRepeating(AlarmManager.RTC_WAKEUP, cal.timeInMillis, AlarmManager.INTERVAL_DAY, pi)
        }

        fun cancel(context: Context) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = PendingIntent.getBroadcast(
                context, REQ_CODE, Intent(context, DailyReminderReceiver::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            am.cancel(pi)
        }
    }
}
