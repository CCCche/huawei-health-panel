package xyz.orachen.health.panel.watch

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.roundToInt

internal data class WatchWeatherDay(
    val time: Int, val high: Int, val low: Int, val icon: Int?, val sunrise: Int?, val sunset: Int?,
)

internal data class WatchWeather(
    val city: String, val current: Int, val icon: Int?, val aqi: Int?, val days: List<WatchWeatherDay>,
    val updatedSeconds: Int?,
) {
    fun currentFields(flags: Int, extended: Int): WatchFields = WatchFields().apply {
        if (icon != null && (flags and 1 != 0 || extended and 4 != 0)) {
            put(0x81, WatchFields().number(2, icon).encode())
        }
        if (flags and 8 != 0) put(0x85, WatchFields().number(6, days.first().low).number(7, days.first().high).encode())
        if (flags and 16 != 0) put(8, city.toByteArray())
        if (flags and 32 != 0) number(9, current)
        if (flags and 64 != 0) number(10, 0)
        if (flags and 128 != 0 && aqi != null) put(11, ByteBuffer.allocate(2).putShort(aqi.toShort()).array())
        if (extended and 1 != 0 && updatedSeconds != null) integer(12, updatedSeconds)
        if (extended and 2 != 0) put(14, "系统天气".toByteArray())
    }

    fun forecastFields(flags: Int, extended: Int, sun: Boolean): WatchFields {
        val records = ByteArrayOutputStream()
        for (day in days) {
            val row = WatchFields().integer(0x12, day.time)
            if (day.icon != null && (flags and 1 != 0 || extended and 4 != 0)) row.number(0x13, day.icon)
            if (flags and 8 != 0) row.number(0x14, day.high).number(0x15, day.low)
            if (sun && day.sunrise != null && day.sunset != null && day.sunrise < day.sunset) {
                row.integer(0x16, day.sunrise).integer(0x17, day.sunset)
            }
            records.write(WatchFields().put(0x91, row.encode()).encode())
        }
        return WatchFields().put(0x90, records.toByteArray())
    }
}

internal object ColorWeatherData {
    private const val CACHE_GRACE_MS = 2 * 3_600_000L
    private val icons = listOf("晴","多云","阴","阵雨","雷阵雨","雷阵雨伴有冰雹","雨夹雪","小雨",
        "中雨","大雨","暴雨","大暴雨","特大暴雨","阵雪","小雪","中雪","大雪","暴雪","雾","冻雨",
        "沙尘暴","小到中雨","中到大雨","大到暴雨","暴雨到大暴雨","大暴雨到特大暴雨","小到中雪",
        "中到大雪","大到暴雪","浮尘","扬沙","强沙尘暴")

    private fun icon(text: String?) = if (text == "霾") 53 else icons.indexOf(text).takeIf { it >= 0 }

    fun row(line: String): Map<String, String> = line.substringAfter(' ', "").substringAfter(' ', "")
        .split(", ").associate { it.substringBefore('=') to it.substringAfter('=', "") }

    fun city(rows: List<Map<String, String>>) = rows.filter {
        (it["_id"]?.toIntOrNull() ?: 0) > 0 && !it["city_name"].isNullOrBlank() && it["city_name"] != "NULL"
    }.minWithOrNull(compareBy({ it["current"] != "1" }, { it["location"] != "1" },
        { it["sort"]?.toIntOrNull() ?: Int.MAX_VALUE }))

    data class Observation(val reason: String, val weather: WatchWeather? = null)

    fun inspect(city: Map<String, String>, rows: List<Map<String, String>>, now: Long): Observation {
        val name = city["city_name"]?.trim()?.takeIf { it.isNotBlank() && it.toByteArray().size <= 64 }
            ?: return Observation("invalid_city")
        if (rows.isEmpty()) return Observation("empty_provider")
        val forecasts = rows.filter { it["city_id"] == city["_id"] }.associateBy { it["weather_index"]?.toIntOrNull() }
        val current = forecasts[0] ?: return Observation("missing_today")
        val expires = current["current_expired"]?.toLongOrNull() ?: return Observation("missing_expiry")
        // The current forecast can refresh without changing the city row. Bound
        // reuse by its own expiry; neither expiry nor sync time is an observation.
        if (expires <= 0 || expires > now + 86_400_000L) return Observation("invalid_expiry")
        if (expires < now - CACHE_GRACE_MS) return Observation("expired")
        val fresh = expires >= now
        val updated = city["update_time"]?.toLongOrNull()?.takeIf {
            it in (now - CACHE_GRACE_MS)..minOf(now, expires)
        }
        fun String?.degrees() = this?.toDoubleOrNull()?.takeIf { it in -90.0..70.0 }?.roundToInt()
        fun String?.seconds() = this?.toLongOrNull()?.div(1000)?.takeIf { it in 1..Int.MAX_VALUE.toLong() }?.toInt()
        val days = mutableListOf<WatchWeatherDay>()
        for (index in 0..7) {
            val data = forecasts[index] ?: break
            val date = data["date"].seconds() ?: break
            val high = data["day_temp"].degrees() ?: break
            val low = data["night_temp"].degrees() ?: break
            if (high < low || date * 1000L - now !in (index - 1L) * 86_400_000L..index * 86_400_000L) break
            days += WatchWeatherDay(date, high, low, icon(data["day_weather"]),
                data["sunrise_time"].seconds(), data["sunset_time"].seconds())
        }
        if (days.isEmpty()) return Observation("invalid_forecast")
        val temperature = current["current_temp"].degrees() ?: return Observation("invalid_current")
        val weather = WatchWeather(name, temperature, icon(current["current_weather"]),
            current["avg_aqi"]?.toIntOrNull()?.takeIf { it in 0..500 }, days, updated?.div(1000)?.toInt())
        return Observation(if (fresh) "fresh" else "cached", weather)
    }
}
