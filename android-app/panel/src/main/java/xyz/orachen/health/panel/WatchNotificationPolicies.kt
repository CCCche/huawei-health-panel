package xyz.orachen.health.panel

internal enum class WatchNotificationQuietReason {
    DND,
    PHONE_SILENT,
    FOCUS_OR_ZEN_SPACE,
    GAME_FOREGROUND,
}

internal object WatchNotificationSilenceRules {
    private const val CLOCK_PACKAGE = "com.coloros.alarmclock"

    fun quietReason(
        settings: WatchNotificationManagementSettings,
        phoneDndActive: Boolean,
        phoneNotificationSilent: Boolean,
        focusOrZenSpaceActive: Boolean,
        gameForeground: Boolean,
        packageName: String,
        category: String,
    ): WatchNotificationQuietReason? {
        if (packageName == CLOCK_PACKAGE ||
            category == android.app.Notification.CATEGORY_ALARM ||
            category == android.app.Notification.CATEGORY_CALL
        ) {
            return null
        }
        if (settings.silentOnDnd && phoneDndActive) {
            return WatchNotificationQuietReason.DND
        }
        if (settings.silentOnPhoneSilent && phoneNotificationSilent) {
            return WatchNotificationQuietReason.PHONE_SILENT
        }
        if (settings.silentOnFocus && focusOrZenSpaceActive) {
            return WatchNotificationQuietReason.FOCUS_OR_ZEN_SPACE
        }
        if (settings.silentOnGame && gameForeground) {
            return WatchNotificationQuietReason.GAME_FOREGROUND
        }
        return null
    }

    fun isPhoneDndActive(
        interruptionFilter: Int,
        zenMode: Int,
    ): Boolean {
        return when (interruptionFilter) {
            android.app.NotificationManager.INTERRUPTION_FILTER_ALL -> false
            android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY,
            android.app.NotificationManager.INTERRUPTION_FILTER_NONE,
            android.app.NotificationManager.INTERRUPTION_FILTER_ALARMS,
            -> true
            else -> zenMode > 0
        }
    }

    fun isFocusOrZenSpaceActive(
        secureBreathMode: Int,
        globalBreathMode: Int,
        secureLightBreathMode: Int,
        focusSwitch: Int,
        focusSwitchNew: Int,
    ): Boolean =
        secureBreathMode > 0 ||
            globalBreathMode > 0 ||
            secureLightBreathMode > 0 ||
            focusSwitch > 0 ||
            focusSwitchNew > 0

    fun isGameForegroundActive(
        debugGameModeValue: Int,
        gameModeDelayed: Int,
    ): Boolean = debugGameModeValue > 0 || gameModeDelayed > 0
}

internal class WatchNotificationBurstPolicy {
    data class Plan(
        val mute: Boolean = false,
        val packageName: String? = null,
        val windowMs: Long = 0L,
    )

    private companion object {
        const val MAX_TRACKED_PACKAGES = 128
    }

    private val lastVibrated = LinkedHashMap<String, Long>()

    @Synchronized
    fun plan(
        enabled: Boolean,
        windowSec: Int,
        packageName: String,
        alreadyQuiet: Boolean,
        exempt: Boolean,
        nowElapsedMs: Long,
    ): Plan {
        if (!enabled || windowSec <= 0 || packageName.isBlank() || alreadyQuiet || exempt) {
            return Plan()
        }
        val windowMs = windowSec.coerceIn(1, 300) * 1_000L
        val last = lastVibrated[packageName]
        if (last != null && nowElapsedMs >= last && nowElapsedMs - last < windowMs) {
            return Plan(mute = true)
        }
        return Plan(
            packageName = packageName,
            windowMs = windowMs,
        )
    }

    @Synchronized
    fun committed(plan: Plan, nowElapsedMs: Long) {
        val packageName = plan.packageName ?: return
        val last = lastVibrated[packageName]
        if (last != null && nowElapsedMs >= last && nowElapsedMs - last < plan.windowMs) {
            return
        }
        lastVibrated.remove(packageName)
        lastVibrated[packageName] = nowElapsedMs
        if (lastVibrated.size > MAX_TRACKED_PACKAGES) {
            val iterator = lastVibrated.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (nowElapsedMs < entry.value || nowElapsedMs - entry.value >= plan.windowMs) {
                    iterator.remove()
                }
            }
            while (lastVibrated.size > MAX_TRACKED_PACKAGES) {
                val oldest = lastVibrated.keys.iterator()
                if (!oldest.hasNext()) break
                oldest.next()
                oldest.remove()
            }
        }
    }

    @Synchronized
    fun clear() {
        lastVibrated.clear()
    }
}
