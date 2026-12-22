package xyz.orachen.health.panel.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WatchTrueSleepParserTest {
    @Test
    fun parsesTrueSleepStagesAndSummaryMetrics() {
        val startSeconds = 1_800_000_000
        val endSeconds = startSeconds + 3600
        val summary = ByteArrayOutputStream().apply {
            item(this, 700013298, 4, intBytes(startSeconds))
            item(this, 700013686, 4, intBytes(startSeconds))
            item(this, 700013156, 4, intBytes(endSeconds))
            item(this, 700013786, 4, intBytes(3600))
            item(this, 700013245, 4, intBytes(88))
            item(this, 700013580, 4, intBytes(61))
            item(this, 700013468, 6, ByteBuffer.allocate(8).putDouble(97.0).array())
            item(this, 700013878, 4, intBytes(54))
            item(this, 700013886, 4, intBytes(15))
        }.toByteArray()
        val details = ByteArrayOutputStream().apply {
            stage(this, 1800, 1)
            stage(this, 1800, 3)
        }.toByteArray()
        val file = buildFile(startSeconds, endSeconds, summary, details)
        val nights = WatchTrueSleepParser.parse(file, supportsBedTime = true)
        assertEquals(1, nights.size)
        val night = nights.single()
        assertEquals(startSeconds * 1000L, night.startMs)
        assertEquals(endSeconds * 1000L, night.endMs)
        assertEquals(listOf("light", "deep"), night.stages.map { it.stage })
        assertEquals(30 * 60_000L, night.stages.first().endMs - night.stages.first().startMs)
        assertEquals(88, night.sleepScore)
        assertEquals(61, night.avgHeartRate)
        assertEquals(97, night.avgOxygen)
        assertEquals(54, night.avgHrv)
        assertEquals(15, night.avgBreathRate)
    }

    @Test
    fun rejectsShortOrWrongDictionaryFiles() {
        assertThrows(WatchProtocolException::class.java) {
            WatchTrueSleepParser.parse(ByteArray(12), supportsBedTime = true)
        }
        val wrong = buildFile(
            1_800_000_000,
            1_800_003_600,
            ByteArray(0),
            ByteArray(0),
            dictionary = 123,
        )
        val error = assertThrows(WatchProtocolException::class.java) {
            WatchTrueSleepParser.parse(wrong, supportsBedTime = true)
        }
        assertEquals("真睡眠字典编号不匹配", error.message)
    }

    @Test
    fun keepsExplicitNapSeparateFromAdjacentLightSleep() {
        val start = 1_800_000_000
        val details = ByteArrayOutputStream().apply {
            stage(this, 1200, 5)
            stage(this, 1800, 1)
        }.toByteArray()
        val file = buildFile(start, start + 3000, ByteArray(0), details)
        val stages = WatchTrueSleepParser.parse(file, supportsBedTime = true).single().stages
        assertEquals(listOf("nap", "light"), stages.map { it.stage })
        assertEquals((start + 1200) * 1000L, stages[1].startMs)
    }

    private fun buildFile(
        startSeconds: Int,
        endSeconds: Int,
        summary: ByteArray,
        details: ByteArray,
        dictionary: Int = WatchTrueSleepParser.DICTIONARY_CLASS,
    ): ByteArray {
        val sequenceLength = 32 + summary.size + details.size
        return ByteBuffer.allocate(32 + sequenceLength)
            .order(ByteOrder.BIG_ENDIAN)
            .putInt(32 + sequenceLength)
            .putInt(dictionary)
            .putShort(0)
            .putShort(1)
            .put(ByteArray(20))
            .putInt(startSeconds)
            .putInt(endSeconds)
            .put(1)
            .put(2)
            .putShort(summary.size.toShort())
            .putInt(details.size)
            .put(ByteArray(16))
            .put(summary)
            .put(details)
            .array()
    }

    private fun item(output: ByteArrayOutputStream, id: Int, type: Int, value: ByteArray) {
        val leaf = WatchFields()
            .put(3, intBytes(id))
            .number(4, type)
            .put(5, value)
            .encode()
        record(output, 0x85, leaf)
    }

    private fun stage(output: ByteArrayOutputStream, duration: Int, status: Int) {
        val bytes = ByteBuffer.allocate(8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(duration)
            .put(status.toByte())
            .put(byteArrayOf(0, 0, 0))
            .array()
        output.write(bytes)
    }

    private fun record(output: ByteArrayOutputStream, tag: Int, value: ByteArray) {
        output.write(tag)
        output.write(value.size and 0x7f)
        output.write(value)
    }

    private fun intBytes(value: Int): ByteArray =
        ByteBuffer.allocate(4).putInt(value).array()
}
