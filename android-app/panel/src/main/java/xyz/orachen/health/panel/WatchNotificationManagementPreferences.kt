package xyz.orachen.health.panel

import android.content.Context
import org.json.JSONObject

internal data class WatchNotificationManagementSettings(
    val silentOnDnd: Boolean = false,
    val silentOnPhoneSilent: Boolean = false,
    val silentOnFocus: Boolean = false,
    val silentOnGame: Boolean = false,
    val burstThrottleEnabled: Boolean = false,
    val burstWindowSec: Int = 10,
    val disconnectStageEnabled: Boolean = false,
) {
    fun normalized(): WatchNotificationManagementSettings =
        copy(burstWindowSec = burstWindowSec.coerceIn(1, 300))

    fun toJson(): JSONObject = JSONObject()
        .put("silent_on_dnd", silentOnDnd)
        .put("silent_on_phone_silent", silentOnPhoneSilent)
        .put("silent_on_focus", silentOnFocus)
        .put("silent_on_game", silentOnGame)
        .put("burst_throttle_enabled", burstThrottleEnabled)
        .put("burst_window_sec", burstWindowSec.coerceIn(1, 300))
        .put("disconnect_stage_enabled", disconnectStageEnabled)
}

internal object WatchNotificationManagementPreferences {
    private const val PREFERENCES = "watch_notification_management"

    fun read(context: Context): WatchNotificationManagementSettings {
        val p = context.applicationContext.getSharedPreferences(
            PREFERENCES,
            Context.MODE_PRIVATE,
        )
        return WatchNotificationManagementSettings(
            silentOnDnd = p.getBoolean("silent_on_dnd", false),
            silentOnPhoneSilent = p.getBoolean("silent_on_phone_silent", false),
            silentOnFocus = p.getBoolean("silent_on_focus", false),
            silentOnGame = p.getBoolean("silent_on_game", false),
            burstThrottleEnabled = p.getBoolean("burst_throttle_enabled", false),
            burstWindowSec = p.getInt("burst_window_sec", 10),
            disconnectStageEnabled = p.getBoolean("disconnect_stage_enabled", false),
        ).normalized()
    }

    fun stateJson(context: Context): String = read(context).toJson().toString()

    fun saveJson(context: Context, raw: String): Boolean {
        if (raw.length > 16_000) return false
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        val settings = WatchNotificationManagementSettings(
            silentOnDnd = root.optBoolean("silent_on_dnd", false),
            silentOnPhoneSilent = root.optBoolean("silent_on_phone_silent", false),
            silentOnFocus = root.optBoolean("silent_on_focus", false),
            silentOnGame = root.optBoolean("silent_on_game", false),
            burstThrottleEnabled = root.optBoolean("burst_throttle_enabled", false),
            burstWindowSec = root.optInt("burst_window_sec", 10),
            disconnectStageEnabled = root.optBoolean("disconnect_stage_enabled", false),
        ).normalized()
        return context.applicationContext.getSharedPreferences(
            PREFERENCES,
            Context.MODE_PRIVATE,
        ).edit()
            .putBoolean("silent_on_dnd", settings.silentOnDnd)
            .putBoolean("silent_on_phone_silent", settings.silentOnPhoneSilent)
            .putBoolean("silent_on_focus", settings.silentOnFocus)
            .putBoolean("silent_on_game", settings.silentOnGame)
            .putBoolean("burst_throttle_enabled", settings.burstThrottleEnabled)
            .putInt("burst_window_sec", settings.burstWindowSec)
            .putBoolean("disconnect_stage_enabled", settings.disconnectStageEnabled)
            .commit()
    }
}
