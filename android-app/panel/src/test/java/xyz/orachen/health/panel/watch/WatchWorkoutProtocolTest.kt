package xyz.orachen.health.panel.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

class WatchWorkoutProtocolTest {
    @Test
    fun readsWorkoutMetadataAndBuildsThePagedHeartRateRequest() {
        val list = ByteArrayOutputStream().also { output ->
            record(
                output,
                0x85,
                WatchFields()
                    .number(6, 17)
                    .number(7, 4)
                    .number(8, 2)
                    .number(0x0e, 1)
                    .encode(),
            )
        }.toByteArray()

        val id = WatchWorkoutProtocol.count(WatchFields().put(0x81, list)).single()
        assertEquals(17, id.number)
        assertEquals(4, id.dataCount)
        assertEquals(2, id.paceCount)
        assertTrue(id.hasTrajectory)

        val request = WatchWorkoutProtocol.dataRequest(0x1234, 5)
        val inner = WatchFields.parse(request.requireBytes(0x81))
        assertEquals(0x1234, inner.unsigned(2, -1))
        assertEquals(5, inner.unsigned(3, -1))
        assertTrue(inner.has(7))
        assertTrue(inner.bytesOrEmpty(7).isEmpty())
    }

    @Test
    fun readsTheHeartRateColumnUsingTheDeclaredRowWidth() {
        val firstSeconds = 1_800_000_010
        val summary = summary(firstSeconds - 10, firstSeconds + 60)
        val header = header(
            workout = 7,
            page = 2,
            firstSeconds = firstSeconds,
            intervalSeconds = 5,
            count = 3,
            width = 3,
            columns = 3,
        )
        val data = byteArrayOf(
            70, 0, 11,
            71, 0, 12,
            99, 0, 13,
        )

        val samples = WatchWorkoutProtocol.heartRatePage(
            dataReply(7, 2, header, data),
            expectedNumber = 7,
            expectedPage = 2,
            summary = summary,
        )
        assertEquals(listOf(70, 71, 99), samples.map { it.bpm })
        assertEquals(
            listOf(
                firstSeconds * 1000L,
                (firstSeconds + 5L) * 1000L,
                (firstSeconds + 10L) * 1000L,
            ),
            samples.map { it.startMs },
        )
    }

    @Test
    fun ignoresSamplesOutsideTheWorkoutAndColumnsWithoutHeartRate() {
        val firstSeconds = 1_800_000_010
        val summary = summary(firstSeconds, firstSeconds + 8)
        val header = header(
            workout = 7,
            page = 0,
            firstSeconds = firstSeconds,
            intervalSeconds = 5,
            count = 3,
            width = 1,
            columns = 1,
        )
        val samples = WatchWorkoutProtocol.heartRatePage(
            dataReply(7, 0, header, byteArrayOf(70, 0, 71)),
            expectedNumber = 7,
            expectedPage = 0,
            summary = summary,
        )
        assertEquals(listOf(70), samples.map { it.bpm })

        val noHeart = WatchWorkoutProtocol.heartRatePage(
            dataReply(
                7,
                0,
                header(
                    workout = 7,
                    page = 0,
                    firstSeconds = firstSeconds,
                    intervalSeconds = 5,
                    count = 2,
                    width = 2,
                    columns = 2,
                ),
                byteArrayOf(1, 2, 3, 4),
            ),
            expectedNumber = 7,
            expectedPage = 0,
            summary = summary,
        )
        assertTrue(noHeart.isEmpty())
    }

    @Test
    fun rejectsMismatchedOrTruncatedWorkoutData() {
        val summary = summary(1_800_000_000, 1_800_000_600)
        val header = header(7, 0, 1_800_000_010, 1, 2, 2, 1)

        assertThrows(WatchProtocolException::class.java) {
            WatchWorkoutProtocol.heartRatePage(
                dataReply(7, 1, header, byteArrayOf(70, 1, 71, 2)),
                7,
                0,
                summary,
            )
        }
        assertThrows(WatchProtocolException::class.java) {
            WatchWorkoutProtocol.heartRatePage(
                dataReply(7, 0, header, byteArrayOf(70, 1, 71)),
                7,
                0,
                summary,
            )
        }
        val rejected = WatchFields().integer(127, 100004)
        assertFalse(rejected.has(0x81))
        assertThrows(WatchProtocolException::class.java) {
            WatchWorkoutProtocol.heartRatePage(rejected, 7, 0, summary)
        }
    }

    @Test
    fun decodesMetricPaceSplitsWithWholeKilometresAndCorrectionWeights() {
        val blocks = ByteArrayOutputStream().also { output ->
            record(
                output,
                0x83,
                WatchFields()
                    .put(4, ByteBuffer.allocate(2).putShort(1).array())
                    .number(5, 0)
                    .put(6, ByteBuffer.allocate(4).putInt(300).array())
                    .put(9, ByteBuffer.allocate(2).putShort(4500).array())
                    .encode(),
            )
            record(
                output,
                0x83,
                WatchFields()
                    .put(4, ByteBuffer.allocate(2).putShort(1).array())
                    .number(5, 1) // miles
                    .put(6, ByteBuffer.allocate(4).putInt(500).array())
                    .put(9, ByteBuffer.allocate(2).putShort(9000).array())
                    .encode(),
            )
        }.toByteArray()
        val splits = WatchWorkoutProtocol.pacePage(blocksResponse(blocks), 7, 0)
        assertEquals(
            listOf(WatchPaceSplit(300, 145_000, 4500)),
            splits,
        )
    }

    @Test
    fun convertsWorkoutAltitudeAndReadsDirectOrInnerCadenceColumns() {
        val response = ByteArrayOutputStream().also { output ->
            record(output, 0x02, ByteBuffer.allocate(2).putShort(7).array())
            record(output, 0x04, ByteBuffer.allocate(4).putInt(1_800_000_000).array())
            record(output, 0x05, ByteBuffer.allocate(4).putInt(1_800_000_600).array())
            record(output, 0x07, ByteBuffer.allocate(4).putInt(1000).array())
            record(output, 0x0b, ByteBuffer.allocate(4).putInt(125).array())
            record(output, 0x1c, ByteBuffer.allocate(4).putInt(1470).array())
        }.toByteArray()
        val summary = WatchWorkoutProtocol.totals(
            WatchFields().put(0x81, response),
            expectedNumber = 7,
        )
        assertEquals(12.5, summary.elevationGain!!, 0.001)
        assertEquals(147.0, summary.maxAltitude!!, 0.001)

        val first = 1_800_000_010
        val directHeader = header(7, 0, first, 5, 2, 2, 0x05)
        val direct = WatchWorkoutProtocol.dataPage(
            dataReply(7, 0, directHeader, byteArrayOf(70, 168.toByte(), 71, 176.toByte())),
            7,
            0,
            summary,
        )
        assertEquals(listOf(70, 71), direct.map { it.bpm })
        assertEquals(listOf(168, 176), direct.map { it.cadenceSpm })

        val innerHeader = header(7, 0, first, 5, 2, 2, 0x40)
        val innerReply = WatchFields().put(
            0x81,
            WatchFields().number(2, 7).number(3, 0).put(4, innerHeader)
                .put(5, byteArrayOf(0, 164.toByte(), 0, 172.toByte())).number(8, 2).number(9, 1).encode(),
        )
        val inner = WatchWorkoutProtocol.dataPage(innerReply, 7, 0, summary)
        assertEquals(listOf(164, 172), inner.map { it.cadenceSpm })
        assertTrue(inner.all { it.bpm == null })
    }

    private fun summary(startSeconds: Int, endSeconds: Int) = WatchWorkoutSummary(
        startMs = startSeconds * 1000L,
        endMs = endSeconds * 1000L,
        sportTypeId = 257,
        durationSeconds = (endSeconds - startSeconds).toLong(),
        distanceM = 1000,
        caloriesKcal = 50,
        steps = 900,
    )

    private fun dataReply(
        workout: Int,
        page: Int,
        header: ByteArray,
        data: ByteArray,
    ): WatchFields {
        val nested = WatchFields()
            .number(2, workout)
            .number(3, page)
            .put(4, header)
            .put(5, data)
            .encode()
        return WatchFields().put(0x81, nested)
    }

    private fun blocksResponse(blocks: ByteArray): WatchFields {
        val nested = ByteArrayOutputStream().also { output ->
            record(output, 0x02, ByteBuffer.allocate(2).putShort(7).array())
            record(output, 0x08, ByteBuffer.allocate(2).putShort(0).array())
            output.write(blocks)
        }.toByteArray()
        return WatchFields().put(0x81, nested)
    }

    private fun header(
        workout: Int,
        page: Int,
        firstSeconds: Int,
        intervalSeconds: Int,
        count: Int,
        width: Int,
        columns: Int,
    ) = ByteBuffer.allocate(14)
        .putShort(workout.toShort())
        .putShort(page.toShort())
        .putInt(firstSeconds)
        .put(intervalSeconds.toByte())
        .putShort(count.toShort())
        .put(width.toByte())
        .putShort(columns.toShort())
        .array()

    private fun record(output: ByteArrayOutputStream, tag: Int, value: ByteArray) {
        output.write(tag)
        var length = value.size
        if (length >= 16384) output.write(0x80 or (length ushr 14))
        if (length >= 128) output.write(0x80 or ((length ushr 7) and 0x7f))
        output.write(length and 0x7f)
        output.write(value)
    }
}
