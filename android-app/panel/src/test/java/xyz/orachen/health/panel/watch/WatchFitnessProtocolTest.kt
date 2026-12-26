package xyz.orachen.health.panel.watch

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

class WatchFitnessProtocolTest {
    @Test
    fun intensityFramesDeduplicateOverlapsAndRespectTheQueryWindow() {
        val start = 1_800_000_000
        val nested = ByteArrayOutputStream().apply {
            fun interval(from: Int, to: Int, sport: Int) {
                record(this, 0x83, WatchFields().integer(4, start + from)
                    .integer(5, start + to).number(6, sport).encode())
            }
            interval(-60, 120, 1)
            interval(60, 180, 2)
            interval(180, 240, 255)
            interval(240, 120, 1)
            interval(360, 420, 1)
        }
        val page = WatchFields().number(1, 0).put(0x82, nested.toByteArray())
        val stats = WatchFitnessProtocol.IntervalStats()
        assertEquals(setOf(0L, 60L, 120L).map { (start + it) * 1000 }.toSet(),
            WatchFitnessProtocol.intensityMinutes(page, start, start + 240, stats))
        assertEquals(5, stats.entries)
        assertEquals(1, stats.invalid)
        assertEquals(1, stats.unknown)
        assertEquals(1, stats.clipped)
    }

    @Test
    fun parsesStepPageIntoActivityHeartRateAndOxygenSamples() {
        val baseSeconds = 1_800_000_000
        val stepBytes = byteArrayOf(
            0xce.toByte(),
            0x01,
            0x00, 0x64,
            0x00, 0x05,
            0x00, 0x50,
            70,
            98,
        )
        val row = WatchFields()
            .number(5, 5)
            .put(6, stepBytes)
            .encode()
        val nested = ByteArrayOutputStream().apply {
            record(this, 0x03, ByteBuffer.allocate(4).putInt(baseSeconds).array())
            record(this, 0x84, row)
        }.toByteArray()
        val samples = WatchFitnessProtocol.stepPage(WatchFields().put(0x81, nested))
        assertEquals(1, samples.size)
        val sample = samples.single()
        assertEquals((baseSeconds + 300L) * 1000L, sample.startMs)
        assertEquals(100, sample.steps)
        assertEquals(5, sample.calories)
        assertEquals(80, sample.distanceM)
        assertEquals(70, sample.heartRate)
        assertEquals(98, sample.oxygen)
    }

    @Test
    fun rejectsStructuralDamageInsteadOfSilentlyInventingSamples() {
        val malformed = WatchFields()
            .put(0x81, byteArrayOf(0x03, 0x01, 0x01))
            .encode()
        val failure = org.junit.Assert.assertThrows(WatchProtocolException::class.java) {
            WatchFitnessProtocol.stepPage(WatchFields.parse(malformed))
        }
        assertTrue(failure.message.orEmpty().contains("时间戳"))
        assertEquals(0, WatchFitnessProtocol.pageCount(WatchFields().integer(127, 100004)))
        assertEquals(
            3,
            WatchFitnessProtocol.pageCount(
                WatchFields().put(
                    0x81,
                    WatchFields().put(2, byteArrayOf(0, 3)).encode(),
                ),
            ),
        )
    }

    @Test
    fun selectsTheNewestBoundedPageTailInsteadOfReplayingOldPages() {
        assertEquals(listOf(286, 287, 288, 289, 290, 291, 292, 293, 294, 295, 296, 297, 298, 299),
            WatchFitnessProtocol.latestPageIndexes(pageCount = 300, limit = 14))
        assertEquals(listOf(0, 1, 2), WatchFitnessProtocol.latestPageIndexes(3, 14))
        assertTrue(WatchFitnessProtocol.latestPageIndexes(0, 14).isEmpty())
        assertTrue(WatchFitnessProtocol.latestPageIndexes(10, 0).isEmpty())
    }

    @Test
    fun parsesClassicSleepSegmentsAndDailyTotals() {
        val startSeconds = 1_800_000_000
        val stamp = ByteBuffer.allocate(6)
            .putInt(startSeconds)
            .putShort(45)
            .array()
        val sleepRecord = WatchFields()
            .number(4, 7)
            .put(5, stamp)
            .encode()
        val sleepReply = WatchFields().put(
            0x81,
            ByteArrayOutputStream().apply { record(this, 0x83, sleepRecord) }.toByteArray(),
        )
        val segments = WatchFitnessProtocol.sleepPage(sleepReply)
        assertEquals(1, segments.size)
        assertEquals("deep", segments.single().stage)
        assertEquals(startSeconds * 1000L, segments.single().startMs)
        assertEquals(45 * 60_000L, segments.single().endMs - segments.single().startMs)

        val totalRecord = WatchFields()
            .put(5, ByteBuffer.allocate(4).putInt(1200).array())
            .put(6, ByteBuffer.allocate(2).putShort(42).array())
            .put(7, ByteBuffer.allocate(4).putInt(950).array())
            .encode()
        val totals = WatchFitnessProtocol.totals(
            WatchFields().put(
                0x81,
                ByteArrayOutputStream().apply { record(this, 0x83, totalRecord) }.toByteArray(),
            ),
        )
        assertEquals(1200, totals.steps)
        assertEquals(42, totals.calories)
        assertEquals(950, totals.distanceM)
        assertTrue(totals.endMs > totals.startMs)
    }

    @Test
    fun serializesACompactPayloadForThePythonHpImporter() {
        val data = WatchFitnessData(
            samples = listOf(
                WatchFitnessSample(
                    startMs = 1_800_000_000_000,
                    steps = 12,
                    calories = 1,
                    distanceM = 8,
                    heartRate = 72,
                    oxygen = null,
                ),
            ),
            sleepSegments = listOf(
                WatchSleepSegment(
                    startMs = 1_799_996_400_000,
                    endMs = 1_799_998_200_000,
                    stage = "light",
                ),
            ),
            dailyTotals = WatchDailyTotals(
                startMs = 1_799_996_400_000,
                endMs = 1_800_000_000_000,
                steps = 500,
                distanceM = 400,
                calories = 20,
            ),
            workouts = listOf(
                WatchWorkoutSummary(
                    startMs = 1_800_000_000_000,
                    endMs = 1_800_000_120_000,
                    sportTypeId = 257,
                    durationSeconds = 120,
                    distanceM = 180,
                    caloriesKcal = 12,
                    steps = 200,
                    heartRates = listOf(
                        WatchWorkoutHeartRate(1_800_000_005_000, 91),
                    ),
                    gpsPoints = listOf(
                        WatchWorkoutGpsPoint(1_800_000_005_000, 31.0, 121.0),
                        WatchWorkoutGpsPoint(1_800_000_010_000, 31.0001, 121.0001),
                    ),
                ),
            ),
        )
        val json = JSONObject(data.toPayloadJson(capturedAtMs = 1_800_000_001_000))
        assertEquals("watch_independent_v1", json.getString("source"))
        assertEquals(
            72,
            json.getJSONArray("activity_samples").getJSONObject(0).getInt("heart_rate"),
        )
        assertFalse(
            json.getJSONArray("activity_samples").getJSONObject(0).has("spo2"),
        )
        assertEquals("light", json.getJSONArray("sleep_segments").getJSONObject(0).getString("stage"))
        assertEquals(500, json.getJSONObject("daily_totals").getInt("steps"))
        val workout = json.getJSONArray("workouts").getJSONObject(0)
        val heartRate = workout.getJSONArray("heart_rate_samples").getJSONObject(0)
        assertEquals(91, heartRate.getInt("bpm"))
        assertEquals(1_800_000_005_000L, heartRate.getLong("start_ms"))
        val gps = workout.getJSONArray("gps_points")
        assertEquals(2, gps.length())
        assertEquals(31.0, gps.getJSONArray(0).getDouble(1), 0.0)
        assertEquals(121.0, gps.getJSONArray(0).getDouble(2), 0.0)
        assertTrue(WatchFitnessData(emptyList(), emptyList(), null).isEmpty)
    }

    private fun record(output: ByteArrayOutputStream, tag: Int, value: ByteArray) {
        output.write(tag)
        var length = value.size
        if (length >= 16384) output.write(0x80 or (length ushr 14))
        if (length >= 128) output.write(0x80 or ((length ushr 7) and 0x7f))
        output.write(length and 0x7f)
        output.write(value)
    }
}
