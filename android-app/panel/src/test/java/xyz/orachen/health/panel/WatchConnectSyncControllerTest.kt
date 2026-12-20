package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchConnectSyncControllerTest {
    @Test
    fun savedWatchStartsDirectlyEvenWhenSeveralDevicesAreBonded() {
        val saved = WatchSyncCandidate("02:00:00:00:00:01", "HUAWEI WATCH Sample-1A2B")
        val result = WatchSyncTargetResolver.resolve(
            saved.address,
            listOf(
                WatchSyncCandidate("02:00:00:00:00:01", "HUAWEI WATCH Sample-1A2B"),
                WatchSyncCandidate("11:22:33:44:55:66", "HUAWEI WATCH GT 6"),
                WatchSyncCandidate("AA:BB:CC:DD:EE:FF", "HUAWEI FreeBuds Pro"),
            ),
        )

        assertEquals(saved, result.start)
        assertTrue(result.choices.isEmpty())
    }

    @Test
    fun singleWatchStartsWithoutShowingAPicker() {
        val watch = WatchSyncCandidate("02:00:00:00:00:01", "HUAWEI WATCH Sample-1A2B")
        val result = WatchSyncTargetResolver.resolve(
            savedAddress = null,
            bonded = listOf(
                watch,
                WatchSyncCandidate("AA:BB:CC:DD:EE:FF", "HUAWEI FreeBuds Pro"),
            ),
        )

        assertEquals(watch, result.start)
        assertTrue(result.choices.isEmpty())
    }

    @Test
    fun multipleWatchesUseTheHpPickerInStableOrder() {
        val result = WatchSyncTargetResolver.resolve(
            savedAddress = null,
            bonded = listOf(
                WatchSyncCandidate("22:22:22:22:22:22", "HUAWEI WATCH GT 6"),
                WatchSyncCandidate("11:11:11:11:11:11", "HUAWEI WATCH Air"),
            ),
        )

        assertNull(result.start)
        assertEquals(
            listOf("HUAWEI WATCH Air", "HUAWEI WATCH GT 6"),
            result.choices.map { it.name },
        )
    }

    @Test
    fun noEligibleDeviceProducesAnEmptyResolution() {
        val result = WatchSyncTargetResolver.resolve(
            savedAddress = null,
            bonded = listOf(
                WatchSyncCandidate("AA:BB:CC:DD:EE:FF", "EDIFIER S2000MKIII"),
            ),
        )

        assertNull(result.start)
        assertTrue(result.choices.isEmpty())
    }

    @Test
    fun huaweiEarbudsAreNotOfferedAsWatches() {
        val result = WatchSyncTargetResolver.resolve(
            savedAddress = null,
            bonded = listOf(
                WatchSyncCandidate("AA:BB:CC:DD:EE:FF", "HUAWEI FreeBuds Pro"),
            ),
        )

        assertNull(result.start)
        assertTrue(result.choices.isEmpty())
    }

    @Test
    fun stateTellsTheHpDialogWhenRebindIsAvailable() {
        val state = WatchConnectSyncState(
            phase = "error",
            headline = "手表拒绝了本应用当前绑定",
            detail = "会话认证失败",
            devices = emptyList(),
            canRebind = true,
            version = 7,
        )

        assertTrue(state.toJson().getBoolean("can_rebind"))
        assertEquals("error", state.toJson().getString("phase"))
    }
}
