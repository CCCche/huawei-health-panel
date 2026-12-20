package xyz.orachen.health.panel

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import xyz.orachen.health.panel.watch.WatchWifiNetwork
import xyz.orachen.health.panel.watch.WatchWifiProtocol

class WatchWifiQueueTest {
    @After
    fun cleanQueue() {
        WatchWifiSyncQueue.clear()
    }

    @Test
    fun queuesSupportedNetworksDeduplicatesAndNeverExposesPasswordsInState() {
        val supported = WatchWifiNetwork(
            ssid = "Home",
            password = "do-not-expose",
            encodeType = WatchWifiProtocol.TYPE_PSK,
            capabilities = WatchWifiProtocol.defaultCapabilities(WatchWifiProtocol.TYPE_PSK),
            hidden = false,
            lastConnectedMs = 1L,
        )
        val enterprise = WatchWifiNetwork(
            ssid = "Office",
            password = "identity",
            encodeType = WatchWifiProtocol.TYPE_EAP,
            capabilities = WatchWifiProtocol.defaultCapabilities(WatchWifiProtocol.TYPE_EAP),
            hidden = false,
            lastConnectedMs = 2L,
        )

        assertEquals(1, WatchWifiSyncQueue.enqueueAll(listOf(supported, enterprise)))
        assertEquals(0, WatchWifiSyncQueue.enqueueAll(listOf(supported)))
        assertTrue(WatchWifiSyncQueue.hasWork())
        val state = WatchWifiSyncQueue.stateJson().toString()
        assertEquals(1, WatchWifiSyncQueue.stateJson().getInt("pending"))
        assertFalse(state.contains("do-not-expose"))
        assertFalse(state.contains("identity"))

        WatchWifiSyncQueue.clear()
        assertFalse(WatchWifiSyncQueue.hasWork())
        assertEquals(0, WatchWifiSyncQueue.stateJson().getInt("pending"))
    }
}
