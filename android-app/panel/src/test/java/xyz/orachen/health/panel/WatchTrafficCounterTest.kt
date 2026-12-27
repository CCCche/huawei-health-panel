package xyz.orachen.health.panel

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class WatchTrafficCounterTest {
    @Test
    fun countsExactBytesReadFromAndWrittenToWrappedStreams() {
        val counter = WatchTrafficCounter()
        val input = counter.trackInput(
            ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)),
        )
        val target = ByteArrayOutputStream()
        val output = counter.trackOutput(target)

        val buffer = ByteArray(3)
        assertEquals(3, input.read(buffer, 0, buffer.size))
        assertEquals(4, input.read())
        assertEquals(-1, input.read())

        output.write(byteArrayOf(5, 6, 7))
        output.write(8)
        output.flush()

        assertEquals(4L, counter.bytesReceived)
        assertEquals(4L, counter.bytesSent)
        assertEquals(listOf<Byte>(5, 6, 7, 8), target.toByteArray().toList())
    }
}
