package xyz.orachen.health.panel

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal data class WatchSleepLinkSettings(
    val fallAsleepEnableDnd: Boolean = false,
    val wakeUpExitDnd: Boolean = false,
    val wakeUpNotifyDuration: Boolean = false,
    val fallAsleepPauseMedia: Boolean = false,
    val fallAsleepStopVideo: Boolean = false,
    val customVideoPackages: Set<String> = emptySet(),
) {
    val anyEnabled: Boolean
        get() = fallAsleepEnableDnd ||
            wakeUpExitDnd ||
            wakeUpNotifyDuration ||
            fallAsleepPauseMedia ||
            fallAsleepStopVideo

    fun normalized(): WatchSleepLinkSettings =
        copy(customVideoPackages = customVideoPackages.mapNotNull(::normalizePackage).toSet())

    fun toJson(): JSONObject = JSONObject()
        .put("fall_asleep_enable_dnd", fallAsleepEnableDnd)
        .put("wake_up_exit_dnd", wakeUpExitDnd)
        .put("wake_up_notify_duration", wakeUpNotifyDuration)
        .put("fall_asleep_pause_media", fallAsleepPauseMedia)
        .put("fall_asleep_stop_video", fallAsleepStopVideo)
        .put(
            "custom_video_packages",
            JSONArray(customVideoPackages.sorted()),
        )

    companion object {
        fun normalizePackage(raw: String): String? =
            raw.trim().lowercase()
                .takeIf { it.matches(Regex("[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)+")) }
                ?.take(160)
    }
}

internal object WatchSleepLinkPreferences {
    private const val PREFERENCES = "watch_sleep_link"
    private const val LAST_EVENT = "last_event"
    private const val LAST_EVENT_MS = "last_event_ms"
    private const val DND_OWNED = "dnd_owned"
    private const val LAST_MEDIA_PAUSE_MS = "last_media_pause_ms"
    private const val SLEEP_STARTED_AT_MS = "sleep_started_at_ms"

    fun read(context: Context): WatchSleepLinkSettings {
        val p = preferences(context)
        val packages = p.getStringSet("custom_video_packages", emptySet()).orEmpty()
        return WatchSleepLinkSettings(
            fallAsleepEnableDnd = p.getBoolean("fall_asleep_enable_dnd", false),
            wakeUpExitDnd = p.getBoolean("wake_up_exit_dnd", false),
            wakeUpNotifyDuration = p.getBoolean("wake_up_notify_duration", false),
            fallAsleepPauseMedia = p.getBoolean("fall_asleep_pause_media", false),
            fallAsleepStopVideo = p.getBoolean("fall_asleep_stop_video", false),
            customVideoPackages = packages,
        ).normalized()
    }

    fun saveJson(context: Context, raw: String): Boolean {
        if (raw.length > 32_000) return false
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        val custom = root.optJSONArray("custom_video_packages")
        val packages = LinkedHashSet<String>()
        if (custom != null) {
            for (index in 0 until minOf(custom.length(), 128)) {
                WatchSleepLinkSettings.normalizePackage(custom.optString(index))
                    ?.let(packages::add)
            }
        }
        val settings = WatchSleepLinkSettings(
            fallAsleepEnableDnd = root.optBoolean("fall_asleep_enable_dnd", false),
            wakeUpExitDnd = root.optBoolean("wake_up_exit_dnd", false),
            wakeUpNotifyDuration = root.optBoolean("wake_up_notify_duration", false),
            fallAsleepPauseMedia = root.optBoolean("fall_asleep_pause_media", false),
            fallAsleepStopVideo = root.optBoolean("fall_asleep_stop_video", false),
            customVideoPackages = packages,
        ).normalized()
        return preferences(context).edit()
            .putBoolean("fall_asleep_enable_dnd", settings.fallAsleepEnableDnd)
            .putBoolean("wake_up_exit_dnd", settings.wakeUpExitDnd)
            .putBoolean("wake_up_notify_duration", settings.wakeUpNotifyDuration)
            .putBoolean("fall_asleep_pause_media", settings.fallAsleepPauseMedia)
            .putBoolean("fall_asleep_stop_video", settings.fallAsleepStopVideo)
            .putStringSet("custom_video_packages", settings.customVideoPackages)
            .commit()
    }

    fun dndOwned(context: Context): Boolean = preferences(context).getBoolean(DND_OWNED, false)

    fun setDndOwned(context: Context, owned: Boolean) {
        preferences(context).edit().putBoolean(DND_OWNED, owned).apply()
    }

    fun lastMediaPauseMs(context: Context): Long =
        preferences(context).getLong(LAST_MEDIA_PAUSE_MS, 0L)

    fun recordMediaPause(context: Context, timestampMs: Long) {
        preferences(context).edit().putLong(LAST_MEDIA_PAUSE_MS, timestampMs).apply()
    }

    fun recordSleepStarted(context: Context, timestampMs: Long) {
        val preferences = preferences(context)
        val existing = preferences.getLong(SLEEP_STARTED_AT_MS, 0L)
        val stale = existing <= 0L ||
            timestampMs < existing ||
            timestampMs - existing > 24L * 60L * 60L * 1_000L
        if (stale) {
            preferences.edit().putLong(SLEEP_STARTED_AT_MS, timestampMs).apply()
        }
    }

    fun consumeSleepStartedAtMs(context: Context): Long {
        val preferences = preferences(context)
        val startedAtMs = preferences.getLong(SLEEP_STARTED_AT_MS, 0L)
        if (startedAtMs > 0L) {
            preferences.edit().remove(SLEEP_STARTED_AT_MS).apply()
        }
        return startedAtMs
    }

    fun recordEvent(context: Context, label: String, timestampMs: Long = System.currentTimeMillis()) {
        WatchDiagnosticLog.legacy(context, "sleep", label)
        preferences(context).edit()
            .putString(LAST_EVENT, label.take(80))
            .putLong(LAST_EVENT_MS, timestampMs)
            .apply()
    }

    fun statusJson(context: Context): JSONObject {
        val p = preferences(context)
        val compatibility = context.applicationContext
            .getSharedPreferences("watch_device_prefs", Context.MODE_PRIVATE)
            .getString("compatibility_profile", null)
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
        val supportsSleep = compatibility?.optBoolean("declares_sleep_status")
        return read(context).toJson()
            .put("policy_access", WatchSleepLinkController.hasPolicyAccess(context))
            .put("media_access", WatchNotificationListener.isAccessGranted(context))
            .put(
                "device_support",
                when (supportsSleep) {
                    true -> "supported"
                    false -> "unsupported"
                    null -> "unknown"
                },
            )
            .put("last_event", p.getString(LAST_EVENT, "") ?: "")
            .put("last_event_ms", p.getLong(LAST_EVENT_MS, 0L))
            .put("dnd_owned", p.getBoolean(DND_OWNED, false))
    }

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
}
