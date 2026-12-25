package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchPlatformCapabilityPolicyTest {
    private val nonColorOs = WatchPlatformCapabilitySet(
        colorOs = false,
        liveWindow = false,
        deviceSpace = false,
        clock = false,
        calendar = false,
    )

    @Test
    fun disablesOnlyColorOsFeaturesOnOtherSystems() {
        assertEquals(
            setOf(
                "coloros_live",
                "game_flashback",
                "device_space",
                "alarm_bridge",
                "timer_bridge",
                "calendar_bridge",
                "weather_sync",
            ),
            WatchPlatformCapabilityPolicy.unsupportedFeatures(nonColorOs),
        )
        assertFalse(
            WatchPlatformCapabilityPolicy.supportsFeature(nonColorOs, "coloros_live"),
        )
        assertTrue(
            WatchPlatformCapabilityPolicy.supportsFeature(nonColorOs, "background_sync"),
        )
        assertTrue(
            WatchPlatformCapabilityPolicy.supportsFeature(nonColorOs, "notification_bridge"),
        )
        assertTrue(
            WatchPlatformCapabilityPolicy.supportsFeature(nonColorOs, "wifi_sync"),
        )
    }

    @Test
    fun mapsEachFeatureToItsRealSystemComponent() {
        val partial = WatchPlatformCapabilitySet(
            colorOs = true,
            liveWindow = true,
            deviceSpace = false,
            clock = true,
            calendar = false,
        )
        assertTrue(WatchPlatformCapabilityPolicy.supportsFeature(partial, "coloros_live"))
        assertTrue(WatchPlatformCapabilityPolicy.supportsFeature(partial, "game_flashback"))
        assertFalse(WatchPlatformCapabilityPolicy.supportsFeature(partial, "device_space"))
        assertTrue(WatchPlatformCapabilityPolicy.supportsFeature(partial, "alarm_bridge"))
        assertTrue(WatchPlatformCapabilityPolicy.supportsFeature(partial, "timer_bridge"))
        assertFalse(WatchPlatformCapabilityPolicy.supportsFeature(partial, "calendar_bridge"))
        assertTrue(partial.supports("scope_reload"))
    }

    @Test
    fun scopeReloadRequiresAtLeastOneColorOsTarget() {
        assertFalse(nonColorOs.supports("scope_reload"))
        assertTrue(nonColorOs.copy(calendar = true).supports("scope_reload"))
    }
}
