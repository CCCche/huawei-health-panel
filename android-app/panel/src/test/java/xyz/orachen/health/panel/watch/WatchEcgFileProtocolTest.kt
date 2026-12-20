package xyz.orachen.health.panel.watch

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.zip.GZIPInputStream

class WatchEcgFileProtocolTest {
    private val nowMs = 2_000_000_000_000L
    private val startSeconds = 1_800_000_000

    @Test
    fun parsesWaveformAndConvertsNanovoltsToHpMicrovolts() {
        val file = WatchEcgFileParser.parse(
            ecgFile(record(startSeconds, result = 1)),
            nowMs,
        )
        assertEquals(0x18, file.fileType)
        assertEquals("hw.health.ecganalysis", file.packageName)
        assertEquals(1, file.records.size)
        val record = file.records.single()
        assertEquals(startSeconds * 1000L, record.startMs)
        assertEquals((startSeconds + 30L) * 1000L, record.endMs)
        assertEquals(72, record.averageHeartRate)
        assertEquals(1L, record.sourceResult)
        assertEquals("1.2.3", record.sourceVersion)
        assertEquals(15_000, record.waveformMicrovolts.size)
        assertEquals(1_000, record.waveformMicrovolts[0])
        assertEquals(-1_000, record.waveformMicrovolts[1])
        assertTrue(record.waveformMicrovolts.drop(2).all { it == 0 })
    }

    @Test
    fun skipsInvalidRecordsWithoutLosingFollowingRecordFraming() {
        val file = WatchEcgFileParser.parse(
            ecgFile(
                record(startSeconds, result = 3),
                record(startSeconds + 60, result = 2, nonFinite = true),
                record(startSeconds + 120, result = 1),
            ),
            nowMs,
        )
        assertEquals(1, file.records.size)
        assertEquals(2, file.skipped)
        assertEquals((startSeconds + 120L) * 1000L, file.records.single().startMs)
    }

    @Test
    fun rejectsBadHeaderTruncationAndMoreThanThirtyTwoRecords() {
        val unsupported = ecgFile(record(startSeconds)).also { it[7] = 1 }
        assertThrows(WatchProtocolException::class.java) {
            WatchEcgFileParser.parse(unsupported, nowMs)
        }
        val truncated = ecgFile(record(startSeconds)).dropLast(1).toByteArray()
        assertThrows(WatchProtocolException::class.java) {
            WatchEcgFileParser.parse(truncated, nowMs)
        }
        val many = Array(33) { record(startSeconds + it * 60) }
        assertThrows(WatchProtocolException::class.java) {
            WatchEcgFileParser.parse(ecgFile(*many), nowMs)
        }
    }

    @Test
    fun emitsTheCompressedDeltaFormatExpectedByHp() {
        val samples = List(15_000) { index -> if (index == 0) 1_000 else 0 }
        val encoded = WatchEcgFileParser.waveformGzipBase64(samples)
        val raw = GZIPInputStream(
            ByteArrayInputStream(Base64.getDecoder().decode(encoded)),
        ).use { it.readAllBytes() }
        assertEquals(30_000, raw.size)
        val shorts = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val reconstructed = ArrayList<Int>(15_000)
        var value = 0
        repeat(15_000) {
            value += shorts.short.toInt()
            reconstructed += value
        }
        assertEquals(samples, reconstructed)

        val payload = JSONObject(
            WatchFitnessData(
                samples = emptyList(),
                sleepSegments = emptyList(),
                dailyTotals = null,
                ecgRecords = listOf(
                    WatchEcgRecord(
                        startMs = startSeconds * 1000L,
                        endMs = (startSeconds + 30L) * 1000L,
                        averageHeartRate = 72,
                        sourceResult = 1,
                        sourceVersion = "1.2.3",
                        waveformMicrovolts = samples,
                    ),
                ),
            ).toPayloadJson(capturedAtMs = nowMs),
        )
        val item = payload.getJSONArray("ecg_records").getJSONObject(0)
        assertEquals(72, item.getInt("avg_hr"))
        assertEquals(encoded, item.getString("waveform_gz_b64"))
    }

    private fun ecgFile(vararg records: ByteArray): ByteArray {
        val packageName = "hw.health.ecganalysis".toByteArray(StandardCharsets.UTF_8)
        val total = 32 + packageName.size + 1 + records.sumOf { it.size }
        val output = ByteBuffer.allocate(total)
            .putInt(total)
            .putShort(0x18)
            .putShort(0)
            .put((packageName.size + 1).toByte())
            .put(ByteArray(23))
            .put(packageName)
            .put(0)
        for (record in records) output.put(record)
        return output.array()
    }

    private fun record(
        startSeconds: Int,
        result: Int = 1,
        nonFinite: Boolean = false,
    ): ByteArray {
        val output = ByteBuffer.allocate(56 + 15_000 * 4)
            .putInt(startSeconds)
            .putInt(startSeconds + 30)
            .putInt(15_000 * 4)
            .put(ByteArray(32).also {
                val version = "1.2.3".toByteArray(StandardCharsets.UTF_8)
                version.copyInto(it)
            })
            .putInt(result)
            .putShort(72)
            .putShort(0)
            .putInt(0)
        for (index in 0 until 15_000) {
            val sample = when {
                nonFinite && index == 10 -> Float.NaN
                index == 0 -> 1_000_000f
                index == 1 -> -1_000_000f
                else -> 0f
            }
            output.putFloat(sample)
        }
        return output.array()
    }
}
