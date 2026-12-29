package xyz.orachen.health.panel

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent

internal object WatchSleepWakeNotification {
    private const val CHANNEL_ID = "watch_sleep_wake"
    private const val NOTIFICATION_ID = 0x4850534c
    private const val MIN_DURATION_MS = 60_000L
    private const val MAX_DURATION_MS = 24L * 60L * 60L * 1_000L

    fun durationLabel(durationMs: Long?): String? {
        val duration = durationMs ?: return null
        if (duration !in MIN_DURATION_MS..MAX_DURATION_MS) return null
        val totalMinutes = ((duration + 30_000L) / 60_000L).coerceAtLeast(1L)
        val hours = totalMinutes / 60L
        val minutes = totalMinutes % 60L
        return when {
            hours > 0L && minutes > 0L -> "$hours 小时 $minutes 分钟"
            hours > 0L -> "$hours 小时"
            else -> "$minutes 分钟"
        }
    }

    fun show(context: Context, startedAtMs: Long, endedAtMs: Long): Boolean {
        val app = context.applicationContext
        val manager = app.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "醒来提醒",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "醒来后提示穿戴设备报告的本次睡眠时长"
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                enableVibration(true)
            },
        )
        val duration = durationLabel(
            if (startedAtMs > 0L && endedAtMs > startedAtMs) {
                endedAtMs - startedAtMs
            } else {
                null
            },
        )
        val text = if (duration != null) {
            "本次睡眠约 $duration"
        } else {
            "穿戴设备检测到你已醒来，可打开应用查看本次睡眠"
        }
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(
            app,
            13,
            Intent(app, PanelActivity::class.java),
            flags,
        )
        val notification = Notification.Builder(app, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_health)
            .setContentTitle("睡眠醒来")
            .setContentText(text)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .build()
        return runCatching {
            manager.notify(NOTIFICATION_ID, notification)
            true
        }.getOrDefault(false)
    }
}
