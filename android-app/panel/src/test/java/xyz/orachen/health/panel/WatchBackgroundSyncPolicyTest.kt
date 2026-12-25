package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchBackgroundSyncPolicyTest {
    @Test
    fun anInteractionOnlySessionDoesNotCountAsHealthSuccess() {
        assertEquals("not_requested", WatchBackgroundSyncPolicy.healthResult(false, true))
        assertEquals("failed", WatchBackgroundSyncPolicy.healthResult(true, false))
        assertEquals("completed", WatchBackgroundSyncPolicy.healthResult(true, true))
    }
    @Test
    fun doesNotPersistAnIntentionalServicePauseAsASyncFailure() {
        assertFalse(
            WatchBackgroundSyncPolicy.shouldPersistResult(
                success = false,
                serviceStopped = true,
                continuingImmediately = false,
            ),
        )
        assertFalse(
            WatchBackgroundSyncPolicy.shouldPersistResult(
                success = true,
                serviceStopped = true,
                continuingImmediately = false,
            ),
        )
    }

    @Test
    fun waitsForAnImmediateContinuationBeforeShowingAFailure() {
        assertFalse(
            WatchBackgroundSyncPolicy.shouldPersistResult(
                success = false,
                serviceStopped = false,
                continuingImmediately = true,
            ),
        )
        assertTrue(
            WatchBackgroundSyncPolicy.shouldPersistResult(
                success = false,
                serviceStopped = false,
                continuingImmediately = false,
            ),
        )
        assertTrue(
            WatchBackgroundSyncPolicy.shouldPersistResult(
                success = true,
                serviceStopped = false,
                continuingImmediately = true,
            ),
        )
    }

    @Test
    fun completedHealthRunWaitsOneRoutineTenMinuteInterval() {
        assertEquals(
            10L * 60_000L,
            WatchBackgroundSyncPolicy.ROUTINE_INTERVAL_MS,
        )
        assertEquals(
            WatchBackgroundSyncPolicy.ROUTINE_INTERVAL_MS,
            WatchBackgroundSyncPolicy.nextDelayMs(
                lastSuccessfulHealthSyncElapsedMs = 1_000_000L,
                nowElapsedMs = 1_030_000L,
                backgroundEnabled = true,
                completedHealth = true,
            ),
        )
    }

    @Test
    fun eventOnlyRunDoesNotDeferAnOverdueHealthSync() {
        assertEquals(
            0L,
            WatchBackgroundSyncPolicy.nextDelayMs(
                lastSuccessfulHealthSyncElapsedMs = 1_000_000L,
                nowElapsedMs = 1_600_000L,
                backgroundEnabled = true,
                completedHealth = false,
            ),
        )
        assertEquals(
            180_000L,
            WatchBackgroundSyncPolicy.nextDelayMs(
                lastSuccessfulHealthSyncElapsedMs = 1_000_000L,
                nowElapsedMs = 1_420_000L,
                backgroundEnabled = true,
                completedHealth = false,
            ),
        )
        assertEquals(
            0L,
            WatchBackgroundSyncPolicy.nextDelayMs(
                lastSuccessfulHealthSyncElapsedMs = 0L,
                nowElapsedMs = 1_420_000L,
                backgroundEnabled = true,
                completedHealth = false,
            ),
        )
    }

    @Test
    fun notificationWakeDoesNotRefreshHealthEarlyAndRepeatedFailuresBackOff() {
        val lastSuccess = 1_000_000L
        assertFalse(WatchBackgroundSyncPolicy.healthPullDue(lastSuccess, lastSuccess + 120_000))
        assertTrue(WatchBackgroundSyncPolicy.healthPullDue(lastSuccess, lastSuccess + 600_000))
        assertEquals(
            listOf(60_000L, 120_000L, 240_000L, 480_000L, 900_000L, 900_000L),
            (1..6).map(WatchBackgroundSyncPolicy::failureDelayMs),
        )
    }

    @Test
    fun persistedSuccessSurvivesProcessRecreationWithoutCausingAnEarlyPull() {
        val nowWall = 1_800_000_000_000L
        val nowElapsed = 2_000_000L
        val recent = WatchBackgroundSyncPolicy.persistedElapsedMs(
            lastSuccessWallMs = nowWall - 4 * 60_000L,
            nowWallMs = nowWall,
            nowElapsedMs = nowElapsed,
        )
        assertFalse(
            WatchBackgroundSyncPolicy.healthPullDue(
                recent,
                nowElapsed,
            ),
        )
        val overdue = WatchBackgroundSyncPolicy.persistedElapsedMs(
            lastSuccessWallMs = nowWall - 11 * 60_000L,
            nowWallMs = nowWall,
            nowElapsedMs = nowElapsed,
        )
        assertTrue(
            WatchBackgroundSyncPolicy.healthPullDue(
                overdue,
                nowElapsed,
            ),
        )
        assertEquals(
            1L,
            WatchBackgroundSyncPolicy.persistedElapsedMs(
                lastSuccessWallMs = nowWall - 30 * 60_000L,
                nowWallMs = nowWall,
                nowElapsedMs = 10 * 60_000L,
            ),
        )
        assertEquals(
            0L,
            WatchBackgroundSyncPolicy.persistedElapsedMs(
                lastSuccessWallMs = 0L,
                nowWallMs = nowWall,
                nowElapsedMs = nowElapsed,
            ),
        )
    }

    @Test
    fun openingTheAppUsesAForegroundDebounceWithoutChangingBackgroundCadence() {
        assertTrue(WatchBackgroundSyncPolicy.shouldRefreshOnForeground(0L, 1_000_000L))
        assertFalse(
            WatchBackgroundSyncPolicy.shouldRefreshOnForeground(
                1_000_000L,
                1_119_999L,
            ),
        )
        assertTrue(
            WatchBackgroundSyncPolicy.shouldRefreshOnForeground(
                1_000_000L,
                1_120_000L,
            ),
        )
        assertEquals(
            WatchBackgroundSyncPolicy.ROUTINE_INTERVAL_MS,
            WatchBackgroundSyncPolicy.nextDelayMs(
                lastSuccessfulHealthSyncElapsedMs = 0L,
                nowElapsedMs = 1_000_000L,
                backgroundEnabled = false,
                completedHealth = false,
            ),
        )
    }

}
