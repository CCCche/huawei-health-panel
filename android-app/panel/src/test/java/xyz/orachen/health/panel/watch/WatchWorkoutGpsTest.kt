package xyz.orachen.health.panel.watch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos

class WatchWorkoutGpsTest {
    @Test
    fun readsSettingsAndUsesTheSignedWorkoutFileName() {
        val request = WatchWorkoutGps.settingsRequest()
        assertTrue(request.has(2))
        assertTrue(request.bytesOrEmpty(2).isEmpty())
        assertTrue(WatchWorkoutGps.supportsFileDownload(WatchFields().number(2, 8)))
        assertFalse(WatchWorkoutGps.supportsFileDownload(WatchFields().number(2, 4)))
        assertFalse(
            WatchWorkoutGps.supportsFileDownload(
                WatchFields().number(2, 8).integer(127, 100004),
            ),
        )
        assertEquals("32767_gps.bin", WatchWorkoutGps.fileName(32767))
        assertEquals("-32768_gps.bin", WatchWorkoutGps.fileName(32768))
        assertEquals("-2_gps.bin", WatchWorkoutGps.fileName(0xfffe))
    }

    @Test
    fun convertsRelativeMetersToTimestampsAndCoordinates() {
        val startSeconds = 1_800_000_000
        val summary = summary(startSeconds)
        val route = WatchWorkoutGps.parse(
            gpsFile(startSeconds, withAltitude = false),
            summary,
        )
        assertEquals(2, route.size)
        val firstEast = 10.0
        val firstNorth = 20.0
        val secondEast = 15.0
        val secondNorth = 30.0
        val radius = 6_378_245.0
        val longitudeScale = radius * cos(Math.toRadians(31.0))
        val first = route[0]
        assertEquals((startSeconds + 5L) * 1000L, first.startMs)
        assertEquals(31.0 + Math.toDegrees(firstNorth / radius), first.latitude, 1e-10)
        assertEquals(121.0 + Math.toDegrees(firstEast / longitudeScale), first.longitude, 1e-10)
        val second = route[1]
        assertEquals((startSeconds + 10L) * 1000L, second.startMs)
        assertEquals(31.0 + Math.toDegrees(secondNorth / radius), second.latitude, 1e-10)
        assertEquals(
            121.0 + Math.toDegrees(secondEast / longitudeScale),
            second.longitude,
            1e-10,
        )
    }

    @Test
    fun handlesAltitudeRowsAndRejectsMalformedFiles() {
        val startSeconds = 1_800_000_000
        val route = WatchWorkoutGps.parse(
            gpsFile(startSeconds, withAltitude = true),
            summary(startSeconds),
        )
        assertEquals(2, route.size)
        assertEquals(31.0, route.first().latitude, 0.01)
        assertEquals(150, route[0].altitudeM)
        assertEquals(160, route[1].altitudeM)
        assertTrue(WatchWorkoutGps.parse(ByteArray(0), summary(startSeconds)).isEmpty())
        assertThrows(WatchProtocolException::class.java) {
            WatchWorkoutGps.parse(ByteArray(61), summary(startSeconds))
        }
    }

    private fun summary(startSeconds: Int) = WatchWorkoutSummary(
        startMs = startSeconds * 1000L,
        endMs = (startSeconds + 600L) * 1000L,
        sportTypeId = 257,
        durationSeconds = 600,
        distanceM = 800,
        caloriesKcal = 60,
        steps = 900,
    )

    private fun gpsFile(startSeconds: Int, withAltitude: Boolean): ByteArray {
        val headerSize = if (withAltitude) 70 else 62
        val stride = if (withAltitude) 19 else 15
        val buffer = ByteBuffer.allocate(headerSize + stride * 3)
            .order(ByteOrder.LITTLE_ENDIAN)
        buffer.position(32)
        buffer.put((if (withAltitude) 3 else 0).toByte())
        buffer.putInt(startSeconds)
        buffer.putDouble(121.0)
        buffer.putDouble(31.0)
        buffer.position(headerSize)
        appendPoint(buffer, 5, 10f, 20f, false, stride, altitudeM = 150)
        appendPoint(buffer, 5, 5f, 10f, false, stride, altitudeM = 160)
        appendPoint(buffer, 5, 50f, 50f, true, stride, altitudeM = 170)
        return buffer.array()
    }

    private fun appendPoint(
        buffer: ByteBuffer,
        intervalSeconds: Int,
        dx: Float,
        dy: Float,
        paused: Boolean,
        stride: Int,
        altitudeM: Int,
    ) {
        val start = buffer.position()
        buffer.putShort(intervalSeconds.toShort())
        buffer.putShort(0)
        buffer.putFloat(dx)
        buffer.putFloat(dy)
        buffer.position(start + 14)
        buffer.put((if (paused) 1 else 0).toByte())
        if (stride == 19) {
            buffer.putShort(altitudeM.toShort())
            buffer.putShort(0)
        }
        buffer.position(start + stride)
    }
}
