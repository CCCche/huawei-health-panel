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
            width = 2,
            columns = 3,
        )
        val data = byteArrayOf(
            70, 11,
            71, 12,
            99, 13,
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
                    width = 1,
                    columns = 2,
                ),
                byteArrayOf(1, 2),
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
