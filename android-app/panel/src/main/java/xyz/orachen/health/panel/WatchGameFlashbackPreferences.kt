package xyz.orachen.health.panel

import android.content.Context
import org.json.JSONObject

internal data class WatchGameFlashbackSettings(
    val enabled: Boolean = false,
    val leadSeconds: Int = 5,
) {
    fun normalized(): WatchGameFlashbackSettings =
        copy(leadSeconds = leadSeconds.coerceIn(0, 300))

    fun toJson(): JSONObject = JSONObject()
        .put("enabled", enabled)
        .put("lead_seconds", leadSeconds.coerceIn(0, 300))
}

/**
 * Game Flashback has its own lead time while its on/off state stays in the common watch feature
 * map. Keeping the state in those two existing stores avoids a second source of truth for
 * whether the background owner should stay alive.
 */
internal object WatchGameFlashbackPreferences {
    private const val PREFERENCES = "watch_game_flashback"
    private const val LEAD_SECONDS = "lead_seconds"

    fun read(context: Context): WatchGameFlashbackSettings {
        val preferences = context.applicationContext.getSharedPreferences(
            PREFERENCES,
            Context.MODE_PRIVATE,
        )
        return WatchGameFlashbackSettings(
            enabled = WatchFeaturePreferences.read(context).optBoolean("game_flashback", false),
            leadSeconds = preferences.getInt(LEAD_SECONDS, 5),
        ).normalized()
    }

    fun saveLeadSeconds(context: Context, seconds: Int): Boolean =
        context.applicationContext.getSharedPreferences(
            PREFERENCES,
            Context.MODE_PRIVATE,
        ).edit()
            .putInt(LEAD_SECONDS, seconds.coerceIn(0, 300))
            .commit()

    fun stateJson(context: Context): String = read(context).toJson().toString()
}
