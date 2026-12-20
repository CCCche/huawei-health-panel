package xyz.orachen.health.panel.watch

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchRriHrvParserTest {
    @Test
    fun computesRmssdFromGoodQualityIntervals() {
        val samples = WatchRriHrvParser.parse(
            file(intervals = List(30) { index -> if (index % 2 == 0) 800 else 820 }),
        )

        assertEquals(1, samples.size)
        assertEquals("hrv", samples.single().metric)
        assertEquals(1_700_000_000_000L, samples.single().startMs)
        assertEquals(20.0, samples.single().value, 0.0)
    }

    @Test
    fun requiresAtLeastThirtyGoodQualityBeats() {
        assertTrue(
            WatchRriHrvParser.parse(
                file(intervals = List(29) { index -> if (index % 2 == 0) 800 else 820 }),
            ).isEmpty(),
        )
        assertTrue(
            WatchRriHrvParser.parse(
                file(
                    intervals = List(40) {
                        if (it % 2 == 0) 800 else 820
                    },
                    quality = 50,
                ),
            ).isEmpty(),
        )
    }

    @Test
    fun rejectsWrongDictionaryOrTruncatedEntry() {
        assertThrows(WatchProtocolException::class.java) {
            WatchRriHrvParser.parse(
                file(
                    intervals = List(30) { 810 },
                    dictionary = 500044,
                ),
            )
        }
        val valid = file(intervals = List(30) { 810 })
        assertThrows(WatchProtocolException::class.java) {
            WatchRriHrvParser.parse(valid.copyOf(valid.size - 1))
        }
    }

    private fun file(
        intervals: List<Int>,
        quality: Int = 100,
        dictionary: Int = WatchRriHrvParser.DICTIONARY_CLASS,
    ): ByteArray {
        val detail = ByteBuffer.allocate(8 + intervals.size * 4)
            .order(ByteOrder.LITTLE_ENDIAN)
        val startSeconds = 1_700_000_000
        detail.putInt(intervals.size)
        detail.putInt(startSeconds)
        for (interval in intervals) {
            detail.putShort(interval.toShort())
            detail.putShort(quality.toShort())
        }
        val file = ByteBuffer.allocate(32 + 32 + detail.capacity())
            .order(ByteOrder.BIG_ENDIAN)
        file.putInt(file.capacity())
        file.putInt(dictionary)
        file.position(32)
        file.putInt(startSeconds)
        file.putInt(startSeconds + intervals.size)
        file.put(0)
        file.put(0)
        file.putShort(0)
        file.putInt(detail.capacity())
        file.position(64)
        file.put(detail.array())
        return file.array()
    }
}
