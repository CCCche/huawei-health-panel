package xyz.orachen.health.panel

import android.content.Context
import org.json.JSONObject

internal object WatchFeaturePreferences {
    private const val PREFERENCES = "watch_feature_prefs"
    private val defaults = linkedMapOf(
        "background_sync" to true,
        "coloros_live" to false,
        "game_flashback" to false,
        "music_control" to false,
        "wifi_sync" to false,
        "weather_sync" to false,
        "notification_bridge" to false,
        "call_bridge" to false,
        "alarm_bridge" to false,
        "timer_bridge" to false,
        "calendar_bridge" to false,
        "device_space" to false,
    )

    fun read(context: Context): JSONObject {
        val preferences = context.applicationContext.getSharedPreferences(
            PREFERENCES,
            Context.MODE_PRIVATE,
        )
        return JSONObject().also { result ->
            for ((key, fallback) in defaults) {
                result.put(key, preferences.getBoolean(key, fallback))
            }
        }
    }

    fun set(context: Context, key: String, enabled: Boolean): Boolean {
        if (key !in defaults) return false
        return context.applicationContext.getSharedPreferences(
            PREFERENCES,
            Context.MODE_PRIVATE,
        ).edit().putBoolean(key, enabled).commit()
    }
}
