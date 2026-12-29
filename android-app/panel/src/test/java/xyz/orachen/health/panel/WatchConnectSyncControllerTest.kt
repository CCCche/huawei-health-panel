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
            headline = "设备拒绝了本应用当前绑定",
            detail = "会话认证失败",
            progress = 43,
            devices = emptyList(),
            canRebind = true,
            version = 7,
        )

        assertTrue(state.toJson().getBoolean("can_rebind"))
        assertEquals("error", state.toJson().getString("phase"))
        assertEquals(43, state.toJson().getInt("progress"))
    }

    @Test
    fun connectionStagesAdvanceAndNeverRewind() {
        var progress = WatchConnectProgress.CONNECTING
        val stages = listOf(
            "经典蓝牙已连接，正在完成本应用与设备的认证",
            "本应用已完成设备认证（HiChain）",
            "同步步数、心率与血氧 1/4",
            "同步基础睡眠 1/2",
            "同步运动摘要 2/3",
            "同步运动 GPS 轨迹",
            "同步真睡眠文件 40%",
            "同步体征字典 1/2",
            "下载自动心电图文件 50%",
            "下载脉搏波心律失常 60%",
        )
        for (stage in stages) {
            val next = WatchConnectProgress.forStage(stage, progress)
            assertTrue("$stage regressed from $progress to $next", next >= progress)
            progress = next
        }
        assertTrue(progress in 88..WatchConnectProgress.RUNNING_MAX)

        assertEquals(
            progress,
            WatchConnectProgress.forStage("同步步数、心率与血氧 1/20", progress),
        )
    }

    @Test
    fun runningProgressCannotClaimCompletionBeforeSuccess() {
        val progress = WatchConnectProgress.forStage("下载脉搏波心律失常 100%", 95)
        assertEquals(95, progress)
        assertTrue(progress < 100)
    }
}
