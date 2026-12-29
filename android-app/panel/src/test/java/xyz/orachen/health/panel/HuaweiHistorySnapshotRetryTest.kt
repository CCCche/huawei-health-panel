package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class HuaweiHistorySnapshotRetryTest {
    @Test
    fun cachedOrPlainSnapshotDoesNotLaunchHuaweiHealthOrSleep() {
        var launches = 0
        val waits = mutableListOf<Long>()
        val result = HuaweiHistorySnapshotRetry.fetch(
            snapshot = { "ready" },
            launchHealth = { launches++; true },
            waitBeforeRetry = { waits += it },
            onLaunched = { error("unexpected launch") },
        )
        assertEquals("ready", result)
        assertEquals(0, launches)
        assertEquals(emptyList<Long>(), waits)
    }

    @Test
    fun coldHuaweiHealthProcessIsLaunchedOnceAndRetriedUntilReady() {
        var attempts = 0
        var launches = 0
        var launchedCallbacks = 0
        val waits = mutableListOf<Long>()
        val progress = mutableListOf<String>()
        val result = HuaweiHistorySnapshotRetry.fetch(
            snapshot = {
                attempts++
                if (attempts < 3) throw SyncError("not ready", needsHuaweiHealth = true)
                "recovered"
            },
            launchHealth = { launches++; true },
            waitBeforeRetry = { waits += it },
            onLaunched = { launchedCallbacks++ },
            onProgress = { progress += it },
        )
        assertEquals("recovered", result)
        assertEquals(3, attempts)
        assertEquals(1, launches)
        assertEquals(1, launchedCallbacks)
        assertEquals(listOf(1_000L, 1_500L), waits)
        assertEquals(listOf("正在启动华为运动健康以读取历史数据…"), progress)
    }

    @Test
    fun deniedRootOrWrongKeyDoesNotLoopOrLaunch() {
        val denied = SyncError("未取得 Root 权限")
        var launches = 0
        val thrown = assertThrows(SyncError::class.java) {
            HuaweiHistorySnapshotRetry.fetch(
                snapshot = { throw denied },
                launchHealth = { launches++; true },
                waitBeforeRetry = { error("should not wait") },
            )
        }
        assertSame(denied, thrown)
        assertEquals(0, launches)
    }

    @Test
    fun aLaunchThatCannotStartIsAttemptedOnceAndTheLastReadyErrorIsReturned() {
        var launches = 0
        var attempts = 0
        val waits = mutableListOf<Long>()
        val last = SyncError("still starting", needsHuaweiHealth = true)
        val thrown = assertThrows(SyncError::class.java) {
            HuaweiHistorySnapshotRetry.fetch(
                snapshot = {
                    attempts++
                    if (attempts == 3) throw last
                    throw SyncError("not yet", needsHuaweiHealth = true)
                },
                launchHealth = { launches++; false },
                waitBeforeRetry = { waits += it },
                delays = longArrayOf(0L, 100L, 200L),
            )
        }
        assertSame(last, thrown)
        assertEquals(3, attempts)
        assertEquals(1, launches)
        assertEquals(listOf(100L, 200L), waits)
    }
}
