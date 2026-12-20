package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.orachen.health.panel.watch.WatchAuthenticationProtocol
import xyz.orachen.health.panel.watch.WatchBattery
import xyz.orachen.health.panel.watch.WatchCapabilities
import xyz.orachen.health.panel.watch.WatchSessionSummary

class WatchCompatibilityProfileTest {
    @Test
    fun capabilitiesDriveProfileWithoutInspectingTheDeviceName() {
        val bits = ByteArray(32)
        for (bit in listOf(84, 94, 136, 241, 235)) {
            bits[bit / 8] = (bits[bit / 8].toInt() or (1 shl (bit % 8))).toByte()
        }
        val summary = WatchSessionSummary(
            authenticationProtocol = WatchAuthenticationProtocol.HICHAIN,
            protocolVersion = 1,
            deviceType = 3,
            authenticationVersion = 3,
            encryptionMethod = 0,
            fragmentSize = 244,
            createdBinding = false,
            battery = WatchBattery(70, false),
            capabilities = WatchCapabilities(bits),
            healthCapabilities = null,
        )

        val profile = WatchCompatibilityProfile.from(summary)
        val json = profile.toJson()

        assertTrue(profile.declaresLiveWindow)
        assertTrue(profile.declaresSilentPush)
        assertTrue(profile.declaresSleepStatus)
        assertTrue(profile.declaresNewWifi)
        assertTrue(profile.declaresDaytimeHrv)
        assertFalse(profile.declaresEcg)
        assertTrue(json.getBoolean("declares_live_window"))
        assertTrue(json.getBoolean("declares_silent_push"))
        assertTrue(json.getBoolean("declares_new_wifi"))
        assertEquals("hichain", json.getString("authentication_protocol"))
        assertEquals("HiChain", json.getString("authentication_protocol_label"))
    }
}
