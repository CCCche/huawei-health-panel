package xyz.orachen.health.panel.watch

import org.junit.Assert.*
import org.junit.Test
import xyz.orachen.health.panel.WatchWeatherSync

class WatchWeatherTest {
    private val city = ColorWeatherData.row("Row: 0 _id=7, current=1, location=0, sort=2, city_name=测试城市")
    private val today = ColorWeatherData.row("Row: 0 city_id=7, weather_index=0, date=1800000000000, " +
        "current_expired=1800003600000, current_weather=多云, current_temp=-5, day_temp=1, night_temp=-7, day_weather=阴")
    private val now = 1800001200000L

    @Test
    fun joinsOnlyCurrentCityAndSkipsExpiredOrMissingDays() {
        val other = city + mapOf("_id" to "8", "location" to "1", "current" to "0")
        assertEquals(city, ColorWeatherData.city(listOf(other, city)))
        assertEquals("missing_today", ColorWeatherData.inspect(other, listOf(today), now).reason)
        assertEquals("expired", ColorWeatherData.inspect(city, listOf(today), now + 10_000_000).reason)
        val later = today + mapOf("weather_index" to "2", "date" to "1800172800000")
        val weather = ColorWeatherData.inspect(city, listOf(later, today), now).weather!!
        assertEquals(1, weather.days.size)
        val fields = weather.currentFields(32, 0)
        assertEquals(-5, fields.requireBytes(9).single().toInt())
        assertFalse(fields.has(8))
        assertFalse(fields.has(0x85))
    }

    @Test
    fun sendsOrderedForecastIncludingFreezingTemperatures() {
        val next = today + mapOf("weather_index" to "1", "date" to "1800086400000", "night_temp" to "-9")
        val weather = ColorWeatherData.inspect(city, listOf(next, today), now).weather!!
        val rows = WatchWire.records(weather.forecastFields(9, 0, false).requireBytes(0x90))
        assertEquals(listOf(-7, -9), rows.map { WatchFields.parse(it.value).requireBytes(0x15).single().toInt() })
        assertEquals(1, WatchFields.parse(weather.currentFields(1, 0).requireBytes(0x81)).unsigned(2, -1))
    }

    @Test
    fun distinguishesShortExpiryFromStaleCacheAndMissingData() {
        val observation = city + ("update_time" to now.toString())
        val cached = ColorWeatherData.inspect(observation, listOf(today), now + 3_600_000)
        assertEquals("cached", cached.reason)
        assertEquals((now / 1000).toInt(), cached.weather!!.updatedSeconds)
        val stale = ColorWeatherData.inspect(observation, listOf(today), 1_800_003_600_000L + 7_200_001)
        assertEquals("expired", stale.reason)
        assertNull(stale.weather)
        assertEquals("empty_provider", ColorWeatherData.inspect(observation, emptyList(), now).reason)
        assertEquals("invalid_current", ColorWeatherData.inspect(city, listOf(today - "current_temp"), now).reason)
    }

    @Test
    fun refreshedForecastHasItsOwnExpiryEvenWithAnOldCityTimestamp() {
        val oldCity = city + ("update_time" to (now - 4 * 3_600_000L).toString())
        val expires = today.getValue("current_expired").toLong()
        assertEquals("fresh", ColorWeatherData.inspect(oldCity, listOf(today), now).reason)
        val cached = ColorWeatherData.inspect(oldCity, listOf(today), expires + 7_200_000)
        assertEquals("cached", cached.reason)
        assertNull(cached.weather!!.updatedSeconds)
        assertFalse(cached.weather.currentFields(32, 1).has(12))
        assertNull(ColorWeatherData.inspect(oldCity, listOf(today), expires + 7_200_001).weather)
        assertNull(ColorWeatherData.inspect(city, listOf(today + ("current_expired" to "0")), now).weather)
    }

    @Test
    fun failedQueriesCanRetryBeforeTheRegularSendInterval() {
        for (result in listOf("refresh_needed", "provider_unavailable", "unconfirmed", "start_rejected")) {
            assertEquals(300_000L, WatchWeatherSync.retryDelayMs(result, manual = false))
            assertEquals(15_000L, WatchWeatherSync.retryDelayMs(result, manual = true))
        }
        assertEquals(1_800_000L, WatchWeatherSync.retryDelayMs("forecast_sent", manual = false))
        assertEquals(60_000L, WatchWeatherSync.retryDelayMs("current_sent", manual = true))
    }
}
