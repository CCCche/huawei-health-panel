package xyz.orachen.health.panel.watch

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal data class WatchWorkoutGpsPoint(
    val startMs: Long,
    val latitude: Double,
    val longitude: Double,
    val altitudeM: Int? = null,
)

internal object WatchWorkoutGps {
    const val SETTINGS_SERVICE = 1
    const val SETTINGS_COMMAND = 0x31
    const val FILE_TYPE = 0x11
    const val MAX_FILE_BYTES = 2 * 1024 * 1024
    const val MAX_ROUTE_POINTS = 12_000

    private const val EARTH_RADIUS_METERS = 6_378_245.0

    fun settingsRequest(): WatchFields = WatchFields().put(2)

    fun supportsFileDownload(response: WatchFields): Boolean {
        val flags = response.bytesOrEmpty(2)
        return (!response.has(127) || response.resultCode() == 100000) &&
            flags.size == 1 &&
            flags[0].toInt() and 8 != 0
    }

    fun fileName(workoutNumber: Int): String =
        "${workoutNumber.toShort()}_gps.bin"

    fun parse(
        data: ByteArray,
        summary: WatchWorkoutSummary,
    ): List<WatchWorkoutGpsPoint> {
        if (data.isEmpty()) return emptyList()
        if (data.size !in 62..MAX_FILE_BYTES) {
            throw WatchProtocolException("GPS 文件长度异常")
        }
        val input = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        input.position(32)
        val hasAltitude = input.get().toInt() and 3 == 3
        val headerSize = if (hasAltitude) 70 else 62
        val stride = if (hasAltitude) 19 else 15
        if (data.size < headerSize) throw WatchProtocolException("GPS 文件表头不完整")
        var seconds = Integer.toUnsignedLong(input.int)
        val originLongitude = input.double
        val originLatitude = input.double
        if (
            seconds <= 0L ||
            !validCoordinate(originLatitude, originLongitude)
        ) {
            throw WatchProtocolException("GPS 文件起点无效")
        }
        val longitudeScale =
            EARTH_RADIUS_METERS * Math.cos(Math.toRadians(originLatitude))
        if (longitudeScale <= 1.0) throw WatchProtocolException("GPS 文件无法转换经度")
        input.position(headerSize)
        var north = 0.0
        var east = 0.0
        var lastTime = 0L
        val points = ArrayList<WatchWorkoutGpsPoint>()
        while (input.remaining() >= stride) {
            val at = input.position()
            val interval = input.short.toInt()
            input.short
            val dx = input.float
            val dy = input.float
            input.position(at + 14)
            val paused = input.get().toInt() == 1
            val altitude = if (hasAltitude) input.short.toInt().takeIf { it in -500..9000 } else null
            input.position(at + stride)
            if (interval < 0 || !dx.isFinite() || !dy.isFinite()) {
                throw WatchProtocolException("GPS 点增量异常")
            }
            seconds += interval
            east += dx
            north += dy
            val whenMs = seconds * 1000L
            if (
                paused ||
                whenMs !in summary.startMs..summary.endMs ||
                whenMs <= lastTime
            ) {
                continue
            }
            val latitude =
                originLatitude + Math.toDegrees(north / EARTH_RADIUS_METERS)
            var longitude =
                originLongitude + Math.toDegrees(east / longitudeScale)
            if (longitude > 180.0 && longitude < 540.0) longitude -= 360.0
            if (longitude < -180.0 && longitude > -540.0) longitude += 360.0
            if (!validCoordinate(latitude, longitude)) {
                throw WatchProtocolException("GPS 点坐标越界")
            }
            points += WatchWorkoutGpsPoint(whenMs, latitude, longitude, altitude)
            lastTime = whenMs
        }
        if (points.size < 2) return emptyList()
        if (points.size <= MAX_ROUTE_POINTS) return points
        return List(MAX_ROUTE_POINTS) { index ->
            val source =
                (index.toLong() * (points.size - 1) / (MAX_ROUTE_POINTS - 1)).toInt()
            points[source]
        }
    }

    private fun validCoordinate(latitude: Double, longitude: Double): Boolean =
        latitude.isFinite() &&
            longitude.isFinite() &&
            kotlin.math.abs(latitude) < 90.0 &&
            kotlin.math.abs(longitude) < 180.0 &&
            (latitude != 0.0 || longitude != 0.0)
}
