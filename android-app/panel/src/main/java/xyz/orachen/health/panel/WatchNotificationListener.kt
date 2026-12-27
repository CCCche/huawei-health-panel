package xyz.orachen.health.panel

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.Process
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class WatchNotificationListener : NotificationListenerService() {
    companion object {
        private const val DIAGNOSTICS = "watch_notification_diagnostics"
        private const val LAST_EVENT = "last_event"
        private const val LAST_EVENT_MS = "last_event_ms"

        internal val BLOCKED_PACKAGES = setOf(
            "android",
            "com.android.systemui",
            "com.huawei.health",
            "com.coloros.alarmclock",
            "com.android.deskclock",
        )

        fun isAccessGranted(context: Context): Boolean = runCatching {
            context.getSystemService(NotificationManager::class.java)
                .isNotificationListenerAccessGranted(
                    ComponentName(context, WatchNotificationListener::class.java),
                )
        }.getOrDefault(false)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        record("connected")
        WatchMediaLiveMonitor.refresh(applicationContext)
        WatchMusicControlBridge.refresh(applicationContext)
    }

    override fun onNotificationPosted(
        sbn: StatusBarNotification?,
        rankingMap: RankingMap?,
    ) {
        if (sbn == null) {
            record("post-ignored:null")
            return
        }
        if (!Process.myUserHandle().equals(sbn.user)) {
            record("post-ignored:user")
            return
        }
        if (WatchReminderInbox.onPosted(applicationContext, sbn)) return
        if (WatchCallInbox.onPosted(applicationContext, sbn)) return
        if (!WatchFeaturePreferences.read(applicationContext).optBoolean("notification_bridge", false)) {
            record("post-ignored:disabled")
            return
        }
        val notification = sbn.notification
        if (notification == null) {
            record("post-ignored:no-notification")
            return
        }
        val packageName = sbn.packageName
        if (packageName in BLOCKED_PACKAGES || packageName == applicationContext.packageName) {
            record("post-ignored:package")
            return
        }
        if (!WatchNotificationAppPreferences.allows(applicationContext, packageName)) {
            record("post-ignored:app-selection")
            return
        }
        val ignoreFlags = if (packageName == WatchCallPackages.WECHAT_PACKAGE) {
            Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_FOREGROUND_SERVICE
        } else {
            Notification.FLAG_GROUP_SUMMARY or
                Notification.FLAG_LOCAL_ONLY or
                Notification.FLAG_FOREGROUND_SERVICE
        }
        if (notification.visibility == Notification.VISIBILITY_SECRET ||
            sbn.isOngoing ||
            notification.flags and ignoreFlags != 0
        ) {
            record("post-ignored:visibility-or-flags")
            return
        }
        if (notification.category in setOf(
                Notification.CATEGORY_CALL,
                Notification.CATEGORY_ALARM,
                Notification.CATEGORY_PROGRESS,
                Notification.CATEGORY_TRANSPORT,
            )
        ) {
            record("post-ignored:category")
            return
        }
        val extras = notification.extras
        val title = text(extras, Notification.EXTRA_TITLE)
            .ifBlank { packageName }
        val body = text(extras, Notification.EXTRA_BIG_TEXT)
            .ifBlank { text(extras, Notification.EXTRA_TEXT) }
        if (title.isBlank() && body.isBlank()) {
            record("post-ignored:empty")
            return
        }
        val reminderMode = WatchNotificationReminderPreferences.read(applicationContext)
        val screenInteractive =
            getSystemService(PowerManager::class.java)?.isInteractive == true
        // If KeyguardManager is unavailable, keep mirroring rather than suppressing silently.
        val keyguardLocked =
            getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false
        if (!WatchNotificationReminderPolicy.shouldMirror(
                reminderMode,
                screenInteractive,
                keyguardLocked,
            )
        ) {
            record("post-ignored:single-device-$packageName:${sbn.id}")
            return
        }
        val management = WatchNotificationManagementPreferences.read(applicationContext)
        val nowElapsed = SystemClock.elapsedRealtime()
        val manager = getSystemService(NotificationManager::class.java)
        val phoneDndActive = WatchNotificationSilenceRules.isPhoneDndActive(
            runCatching { manager.currentInterruptionFilter }.getOrDefault(0),
            globalInt("zen_mode", -1),
        )
        val phoneNotificationSilent = isPhoneNotificationSilent(sbn, rankingMap)
        val focusOrZenSpaceActive = WatchNotificationSilenceRules.isFocusOrZenSpaceActive(
            secureInt("op_breath_mode_status", 0),
            globalInt("op_breath_mode_status", 0),
            secureInt("op_light_breath_mode_status", 0),
            secureInt("focusmode_switch", 0),
            secureInt("focusmode_switch_new", 0),
        )
        val gameForeground = WatchNotificationSilenceRules.isGameForegroundActive(
            globalInt("debug_gamemode_value", 0),
            globalInt("gamemode_delayed", 0),
        )
        val quietReason = WatchNotificationSilenceRules.quietReason(
            management,
            phoneDndActive,
            phoneNotificationSilent,
            focusOrZenSpaceActive,
            gameForeground,
            packageName,
            notification.category.orEmpty(),
        )
        val baseQuiet = quietReason != null
        val burstPlan = WatchNotificationQueue.burstThrottle.plan(
            enabled = management.burstThrottleEnabled,
            windowSec = management.burstWindowSec,
            packageName = packageName,
            alreadyQuiet = baseQuiet,
            exempt = false,
            nowElapsedMs = nowElapsed,
        )
        val quiet = baseQuiet || burstPlan.mute
        val category = if (packageName == WatchCallPackages.WECHAT_PACKAGE) {
            Notification.CATEGORY_MESSAGE
        } else {
            notification.category.orEmpty()
        }
        val accepted = WatchNotificationQueue.bridge.enqueue(
            WatchNoticeItem(
                key = sbn.key,
                packageName = packageName,
                channel = notification.channelId.orEmpty(),
                category = category,
                id = sbn.id,
                postedMs = sbn.postTime,
                title = title,
                body = body,
                quiet = quiet,
                stagedAtElapsedMs = nowElapsed,
                originallyQuiet = baseQuiet,
                stagingEligible = management.disconnectStageEnabled,
            ),
        )
        if (accepted) {
            WatchNotificationQueue.burstThrottle.committed(burstPlan, nowElapsed)
            val detail = when {
                burstPlan.mute -> ":burst"
                quietReason != null -> ":quiet-${quietReason.name.lowercase()}"
                else -> ""
            }
            record("post-queued:$packageName:${sbn.id}$detail")
            WatchAutoSyncService.syncNow(applicationContext)
        } else {
            record("post-rejected:$packageName:${sbn.id}")
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null || !Process.myUserHandle().equals(sbn.user)) return
        if (WatchReminderInbox.onRemoved(applicationContext, sbn)) return
        if (WatchCallInbox.onRemoved(applicationContext, sbn)) return
        if (!WatchFeaturePreferences.read(applicationContext).optBoolean("notification_bridge", false)) {
            return
        }
        if (WatchNotificationQueue.bridge.removed(sbn.key, sbn.postTime)) {
            record("remove-queued:${sbn.packageName}:${sbn.id}")
            WatchAutoSyncService.syncNow(applicationContext)
        }
    }

    private fun record(event: String) {
        WatchDiagnosticLog.legacy(applicationContext, "notification", event)
        getSharedPreferences(DIAGNOSTICS, MODE_PRIVATE).edit()
            .putString(LAST_EVENT, event.take(200))
            .putLong(LAST_EVENT_MS, System.currentTimeMillis())
            .commit()
    }

    private fun isPhoneNotificationSilent(
        sbn: StatusBarNotification,
        rankingMap: RankingMap?,
    ): Boolean {
        val ranking = Ranking()
        if (rankingMap?.getRanking(sbn.key, ranking) != true) return false
        val channel = ranking.channel
        return WatchNotificationSilence.phoneNotificationSilent(
            rankingImportance = ranking.importance,
            ambient = ranking.isAmbient,
            hasChannel = channel != null,
            channelImportance = channel?.importance ?: NotificationManager.IMPORTANCE_UNSPECIFIED,
            channelHasSound = channel?.sound != null,
            channelShouldVibrate = channel?.shouldVibrate() == true,
        )
    }

    private fun text(extras: Bundle?, key: String): String =
        extras?.getCharSequence(key)?.toString()?.trim().orEmpty()

    private fun globalInt(key: String, fallback: Int): Int = runCatching {
        Settings.Global.getInt(contentResolver, key, fallback)
    }.getOrDefault(fallback)

    private fun secureInt(key: String, fallback: Int): Int = runCatching {
        Settings.Secure.getInt(contentResolver, key, fallback)
    }.getOrDefault(fallback)
}
