package xyz.orachen.health.panel

import android.content.Context

internal enum class WatchNotificationReminderMode(val wireValue: String) {
    SIMULTANEOUS("simultaneous"),
    SINGLE_DEVICE("single_device"),
    ;

    companion object {
        fun fromWire(value: String?): WatchNotificationReminderMode =
            fromWireOrNull(value) ?: SIMULTANEOUS

        fun fromWireOrNull(value: String?): WatchNotificationReminderMode? =
            entries.firstOrNull { it.wireValue == value }
    }
}

/** Decides whether an arriving ordinary notification should be mirrored to the watch. */
internal object WatchNotificationReminderPolicy {
    fun shouldMirror(
        mode: WatchNotificationReminderMode,
        screenInteractive: Boolean,
        keyguardLocked: Boolean,
    ): Boolean =
        mode != WatchNotificationReminderMode.SINGLE_DEVICE ||
            !screenInteractive ||
            keyguardLocked
}

/** Persists the reminder mode independently from Huawei Health and other HP preferences. */
internal object WatchNotificationReminderPreferences {
    private const val PREFERENCES = "watch_notification_reminder_mode"
    private const val KEY_MODE = "mode"

    fun read(context: Context): WatchNotificationReminderMode {
        val preferences = context.applicationContext.getSharedPreferences(
            PREFERENCES,
            Context.MODE_PRIVATE,
        )
        return WatchNotificationReminderMode.fromWire(preferences.getString(KEY_MODE, null))
    }

    fun saveWire(context: Context, value: String): Boolean {
        val mode = WatchNotificationReminderMode.fromWireOrNull(value) ?: return false
        return context.applicationContext.getSharedPreferences(
            PREFERENCES,
            Context.MODE_PRIVATE,
        ).edit().putString(KEY_MODE, mode.wireValue).commit()
    }
}
