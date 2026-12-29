package xyz.orachen.health.panel.watch

import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId

internal enum class WatchHealthStream(val key: String, val initialDays: Int, val overlapDays: Long) {
    ACTIVITY("activity", 7, 0),
    ACTIVITY_BACKFILL_OLDEST("activity_backfill_oldest_v2", 7, 0),
    BASIC_SLEEP("basic_sleep", 30, 1),
    TRUE_SLEEP("true_sleep", 30, 1),
    TRUE_SLEEP_DETAILS("true_sleep_details_v2", 30, 1),
    STRESS("stress", 7, 0),
    RRI("rri", 1, 0),
    ECG("ecg", 30, 0),
    HRV("hrv", 30, 0),
    ALTITUDE("altitude", 2, 0),
    OSA("osa", 14, 0),
    // Older local builds advanced "emotion" on a bare ACK. Use a clean cursor.
    EMOTION("emotion_pages", 1, 0),
    GLANCE("glance_report", 7, 0),
    GLANCE_DETAILS("glance_report_details_v4", 7, 0),
    GLANCE_RECHECK("glance_report_recheck", 1, 0),
    EMOTION_CONFIG("emotion_config", 1, 0),
    RINGS("activity_rings", 1, 0),
    RINGS_GOALS("activity_ring_goals_v2", 1, 0),
    RINGS_RECHECK("daily_rings_recheck", 1, 0),
    EMOTION_RECHECK("emotion_recheck_v2", 1, 0),
    INTENSITY("intensity", 2, 0),
    FITNESS_FIELDS("fitness_fields", 1, 0),
    REST_CONFIG("rest_config", 1, 0),
    SKIN("skin_temperature", 7, 0),
    BODY("body_temperature", 7, 0),
    WORKOUT("workout", 90, 1),
    WORKOUT_DETAILS("workout_details_v3", 90, 1),
    HRV_RECHECK("hrv_recheck", 1, 0),
    SKIN_RECHECK("skin_recheck", 1, 0),
    BODY_RECHECK("body_recheck", 1, 0),
    ALTITUDE_RECHECK("altitude_recheck", 1, 0),
    OSA_RECHECK("osa_recheck", 1, 0),
}

internal data class WatchWorkoutWindow(val startMs: Long, val endMs: Long)

internal data class WatchWorkoutBacklog(
    val window: WatchWorkoutWindow,
    val number: Int,
    val pageCount: Int,
    val nextPage: Int,
    val needsGps: Boolean,
    val retryAtMs: Long,
    val failures: Int,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("start_ms", window.startMs).put("end_ms", window.endMs)
        .put("number", number).put("page_count", pageCount).put("next_page", nextPage)
        .put("needs_gps", needsGps).put("retry_at_ms", retryAtMs).put("failures", failures)
}

internal object WatchWorkoutRetryPolicy {
    fun afterAttempt(
        nowMs: Long,
        previous: WatchWorkoutBacklog,
        nextPage: Int,
        needsGps: Boolean,
        attempted: Boolean,
    ): WatchWorkoutBacklog {
        val madeProgress = nextPage > previous.nextPage || (!needsGps && previous.needsGps)
        val failures = if (madeProgress || !attempted) {
            if (madeProgress) 0 else previous.failures
        } else (previous.failures + 1).coerceAtMost(8)
        val retryAt = when {
            madeProgress -> nowMs
            !attempted -> previous.retryAtMs
            else -> nowMs + (900_000L shl (failures - 1)).coerceAtMost(86_400_000L)
        }
        return previous.copy(nextPage = nextPage, needsGps = needsGps, retryAtMs = retryAt, failures = failures)
    }
}

/** Tracks confirmed query windows. The importer stores their ends only after saving the data. */
internal class WatchHealthHistory(
    val nowMs: Long,
    private val previous: Map<WatchHealthStream, Long> = emptyMap(),
    val savedGps: Set<WatchWorkoutWindow> = emptySet(),
    val savedWorkoutHeart: Set<WatchWorkoutWindow> = emptySet(),
    val workoutBacklog: List<WatchWorkoutBacklog> = emptyList(),
    private val lookbackMs: Long = DEFAULT_LOOKBACK_MS,
    private val zone: ZoneId = ZoneId.systemDefault(),
) {
    companion object {
        const val DEFAULT_LOOKBACK_MS = 7_200_000L
        const val BACKGROUND_INCREMENTAL_LOOKBACK_MS = 0L
    }

    private val confirmed = linkedMapOf<WatchHealthStream, Long>()
    private val workoutUpdates = linkedMapOf<WatchWorkoutWindow, WatchWorkoutBacklog>()

    fun updateWorkoutBacklog(task: WatchWorkoutBacklog) {
        workoutUpdates[task.window] = task
    }

    fun workoutUpdates(): List<WatchWorkoutBacklog> = workoutUpdates.values.toList()
    val endSeconds = (nowMs / 1000).coerceIn(2, Int.MAX_VALUE.toLong()).toInt()
    private val endMs = endSeconds.toLong() * 1000

    fun startMs(stream: WatchHealthStream): Long {
        val floor = (endMs - stream.initialDays * 86_400_000L).coerceAtLeast(1000)
        val last = previous[stream]?.takeIf { it in floor..endMs } ?: return floor
        if (
            (stream == WatchHealthStream.TRUE_SLEEP &&
                !previous.containsKey(WatchHealthStream.TRUE_SLEEP_DETAILS)) ||
            (stream == WatchHealthStream.GLANCE &&
                !previous.containsKey(WatchHealthStream.GLANCE_DETAILS)) ||
            (stream == WatchHealthStream.WORKOUT &&
                !previous.containsKey(WatchHealthStream.WORKOUT_DETAILS))
        ) return floor
        val overlap = last - lookbackMs.coerceAtLeast(0L)
        // Upgrade once to read the newly supported resting HR and exercise fields.
        if (stream == WatchHealthStream.ACTIVITY && previous.containsKey(WatchHealthStream.ACTIVITY) &&
            !previous.containsKey(WatchHealthStream.FITNESS_FIELDS)
        ) return maxOf(floor, minOf(overlap, endMs - 86_400_000L))
        // Periodic background syncs continue from the stored cursor exactly. Only foreground
        // refreshes keep a bounded overlap to pick up data that became visible late.
        if (lookbackMs <= 0L) return maxOf(floor, last)
        if (stream == WatchHealthStream.RINGS) {
            val midnight = Instant.ofEpochMilli(endMs).atZone(zone).toLocalDate()
                .atStartOfDay(zone).toInstant().toEpochMilli()
            return maxOf(floor, minOf(midnight, overlap))
        }
        if (stream.overlapDays == 0L) return maxOf(floor, overlap)
        // Sleep and workouts can start the previous evening and only become visible after ending.
        val midnight = Instant.ofEpochMilli(overlap)
            .atZone(zone).toLocalDate().minusDays(stream.overlapDays)
            .atStartOfDay(zone).toInstant().toEpochMilli()
        return maxOf(floor, midnight)
    }

    fun startSeconds(stream: WatchHealthStream): Int = (startMs(stream) / 1000).toInt()

    fun checkedThroughMs(stream: WatchHealthStream): Long? =
        previous[stream]?.takeIf { it in startMs(stream)..endMs }

    // This cursor moves backward. The old activity_backfill timestamp pointed in the
    // other direction, so it must not be reused as proof of coverage.
    fun activityBackfillRange(cappedTailOldestMs: Long? = null): IntRange? {
        // Historical catch-up is a foreground activity and must not turn every background
        // health poll into repeated multi-page reads.
        if (lookbackMs <= 0L) return null
        val live = checkedThroughMs(WatchHealthStream.ACTIVITY)?.div(1000)?.toInt()
            ?: confirmed[WatchHealthStream.ACTIVITY]?.div(1000)?.toInt()
            ?: return null
        val floor = activityBackfillFloor()
        val saved = previous[WatchHealthStream.ACTIVITY_BACKFILL_OLDEST]?.div(1000)?.toInt()
        val seam = minOf(live, endSeconds - 7200) / 60 * 60
        val oldestTail = cappedTailOldestMs?.div(1000)?.toInt()?.takeIf { it in floor..live }
        // Keep the initial seam inside recent coverage, including after a capped first sync.
        val end = saved ?: maxOf(seam, oldestTail ?: seam)
        if (end <= floor) return null
        return maxOf(floor, end - 6 * 3600)..end
    }

    private fun activityBackfillFloor(): Int =
        ((endSeconds - WatchHealthStream.ACTIVITY.initialDays * 86400).coerceAtLeast(60) / 60) * 60

    fun confirmActivityBackfill(startSeconds: Int) {
        val stream = WatchHealthStream.ACTIVITY_BACKFILL_OLDEST
        val before = startSeconds * 1000L
        val prior = confirmed[stream] ?: previous[stream]
        if (startSeconds in activityBackfillFloor() until endSeconds && (prior == null || before < prior)) {
            confirmed[stream] = before
        }
    }

    fun confirmPageWindow(stream: WatchHealthStream, endSeconds: Int, capped: Boolean, oldestMs: Long?) {
        val previousEnd = checkedThroughMs(stream)
        // First sync intentionally reads only the latest bounded history if the device has a backlog.
        // Afterward a capped tail must not jump over an interval we have not read.
        if (!capped || previousEnd == null || oldestMs?.let { it <= previousEnd } == true) {
            confirm(stream, endSeconds.toLong() * 1000)
        }
    }

    fun confirm(stream: WatchHealthStream, untilMs: Long = endMs) {
        if (untilMs in 1..endMs && untilMs > (previous[stream] ?: 0L)) {
            confirmed[stream] = maxOf(confirmed[stream] ?: 0L, untilMs)
        }
    }

    fun scheduled(stream: WatchHealthStream, minimumGapMs: Long): Boolean =
        previous[stream]?.let { last -> last > endMs || endMs - last >= minimumGapMs } ?: true

    fun needsUpgrade(marker: WatchHealthStream): Boolean = !previous.containsKey(marker)

    fun checkpoints(): Map<WatchHealthStream, Long> = confirmed.toMap()
}
