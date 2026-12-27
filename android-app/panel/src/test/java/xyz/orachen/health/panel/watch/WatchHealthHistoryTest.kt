package xyz.orachen.health.panel.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class WatchHealthHistoryTest {
    private val now = Instant.parse("2026-12-22T01:00:00Z").toEpochMilli()
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test
    fun activityResumesByTimestampWhileSleepIncludesThePreviousEvening() {
        val prior = Instant.parse("2026-12-22T00:50:00Z").toEpochMilli()
        val history = WatchHealthHistory(
            now,
            mapOf(
                WatchHealthStream.ACTIVITY to prior,
                WatchHealthStream.TRUE_SLEEP to prior,
                WatchHealthStream.TRUE_SLEEP_DETAILS to prior,
                WatchHealthStream.FITNESS_FIELDS to prior,
            ),
            zone = zone,
        )
        assertEquals(Instant.parse("2026-12-21T22:50:00Z").toEpochMilli(), history.startMs(WatchHealthStream.ACTIVITY))
        assertEquals(Instant.parse("2026-12-20T16:00:00Z").toEpochMilli(), history.startMs(WatchHealthStream.TRUE_SLEEP))
        assertEquals(now - 7L * 86_400_000L, history.startMs(WatchHealthStream.STRESS))
    }

    @Test
    fun newFieldsAndEmotionUseOnlyTheLastDayOnUpgrade() {
        val history = WatchHealthHistory(now, mapOf(WatchHealthStream.ACTIVITY to now - 600_000L), zone = zone)
        for (stream in listOf(WatchHealthStream.ACTIVITY, WatchHealthStream.EMOTION, WatchHealthStream.RINGS)) {
            assertEquals(now - 86_400_000L, history.startMs(stream))
        }
    }

    @Test
    fun detailedSleepWorkoutAndGlanceUpgradeOnceFromTheirFullBoundedWindows() {
        val prior = now - 600_000L
        val history = WatchHealthHistory(
            now,
            mapOf(
                WatchHealthStream.TRUE_SLEEP to prior,
                WatchHealthStream.WORKOUT to prior,
                WatchHealthStream.GLANCE to prior,
            ),
            zone = zone,
        )
        assertEquals(now - 30L * 86_400_000L, history.startMs(WatchHealthStream.TRUE_SLEEP))
        assertEquals(now - 90L * 86_400_000L, history.startMs(WatchHealthStream.WORKOUT))
        assertEquals(now - 7L * 86_400_000L, history.startMs(WatchHealthStream.GLANCE))
    }

    @Test
    fun backfillResumesIndependentlyOfLiveActivity() {
        val live = WatchHealthStream.ACTIVITY to now
        val first = WatchHealthHistory(now, mapOf(live)).activityBackfillRange()!!
        assertEquals((now / 1000 - 7 * 86400).toInt(), first.first)
        val partial = first.first + 21600
        val resumed = WatchHealthHistory(now, mapOf(live, WatchHealthStream.ACTIVITY_BACKFILL to partial * 1000L))
        assertEquals(partial, resumed.activityBackfillRange()!!.first)
        assertEquals(null, WatchHealthHistory(now, mapOf(live,
            WatchHealthStream.ACTIVITY_BACKFILL to now - 7200000L)).activityBackfillRange())
    }

    @Test
    fun cappedTailCannotAdvancePastUnreadDataAfterBootstrap() {
        val last = now - 3_600_000L
        val history = WatchHealthHistory(now, mapOf(WatchHealthStream.ACTIVITY to last), zone = zone)
        history.confirmPageWindow(WatchHealthStream.ACTIVITY, history.endSeconds, true, last + 300_000L)
        assertTrue(history.checkpoints().isEmpty())
        history.confirmPageWindow(WatchHealthStream.ACTIVITY, history.endSeconds, true, last)
        assertEquals(mapOf(WatchHealthStream.ACTIVITY to now), history.checkpoints())
    }

    @Test
    fun deferringAnEmptyTemperatureRequestDoesNotMoveTheTemperatureDataCursor() {
        val last = now - 60_000L
        val history = WatchHealthHistory(now, mapOf(WatchHealthStream.SKIN_RECHECK to last), zone = zone)
        assertFalse(history.scheduled(WatchHealthStream.SKIN_RECHECK, 30 * 60_000L))
        assertEquals(now - 7L * 86_400_000L, history.startMs(WatchHealthStream.SKIN))
    }

    @Test
    fun workoutDetailResumesFromTheSavedPageAndOnlyBacksOffOnFailure() {
        val before = WatchWorkoutBacklog(WatchWorkoutWindow(now - 300_000, now - 60_000), 3, 8, 2, true, 0, 0)
        val progressed = WatchWorkoutRetryPolicy.afterAttempt(now, before, 5, true, true)
        assertEquals(5, progressed.nextPage)
        assertEquals(now, progressed.retryAtMs)
        val skippedForBudget = WatchWorkoutRetryPolicy.afterAttempt(now + 1000, progressed, 5, true, false)
        assertEquals(progressed, skippedForBudget)
        val failed = WatchWorkoutRetryPolicy.afterAttempt(now, progressed, 5, true, true)
        assertEquals(now + 900_000, failed.retryAtMs)
        assertEquals(1, failed.failures)
    }
}
