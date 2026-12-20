package xyz.orachen.health.panel

internal data class PanelThemeSelection(
    val mode: String,
    val dark: Boolean,
)

/**
 * Keeps the WebView and native system bars on the same light/dark decision.
 *
 * Existing builds always persisted light or dark. On upgrade, old light values migrate to
 * follow-phone mode, while an explicitly selected dark appearance is preserved.
 */
internal object PanelThemePolicy {
    fun normalize(value: String?): String =
        value?.takeIf { it == "system" || it == "light" || it == "dark" } ?: "system"

    fun migrate(storedMode: String?, legacyTheme: String?): String =
        if (storedMode == "system" || storedMode == "light" || storedMode == "dark") {
            storedMode
        } else if (legacyTheme == "dark") {
            "dark"
        } else {
            "system"
        }

    fun resolve(
        storedMode: String?,
        legacyTheme: String?,
        systemNight: Boolean,
        explicitMode: Boolean = false,
    ): PanelThemeSelection {
        val mode = if (explicitMode) normalize(storedMode) else migrate(storedMode, legacyTheme)
        val dark = when (mode) {
            "dark" -> true
            "light" -> false
            else -> systemNight
        }
        return PanelThemeSelection(mode, dark)
    }
}
