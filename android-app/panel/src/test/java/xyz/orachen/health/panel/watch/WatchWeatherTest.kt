package xyz.orachen.health.panel.watch

import org.junit.Assert.*
import org.junit.Test

class WatchWeatherTest {
    private val city = ColorWeatherData.row("Row: 0 _id=7, current=1, location=0, sort=2, city_name=测试城市")
    private val today = ColorWeatherData.row("Row: 0 city_id=7, weather_index=0, date=1800000000000, " +
        "current_expired=1800003600000, current_weather=多云, current_temp=-5, day_temp=1, night_temp=-7, day_weather=阴")
    private val now = 1800001200000L

    @Test
    fun joinsOnlyCurrentCityAndSkipsExpiredOrMissingDays() {
        val other = city + mapOf("_id" to "8", "location" to "1", "current" to "0")
        assertEquals(city, ColorWeatherData.city(listOf(other, city)))
        assertNull(ColorWeatherData.parse(other, listOf(today), now))
        assertNull(ColorWeatherData.parse(city, listOf(today), now + 3600000))
        val later = today + mapOf("weather_index" to "2", "date" to "1800172800000")
        val weather = ColorWeatherData.parse(city, listOf(later, today), now)!!
        assertEquals(1, weather.days.size)
        val fields = weather.currentFields(32, 0)
        assertEquals(-5, fields.requireBytes(9).single().toInt())
        assertFalse(fields.has(8))
        assertFalse(fields.has(0x85))
    }

    @Test
    fun sendsOrderedForecastIncludingFreezingTemperatures() {
        val next = today + mapOf("weather_index" to "1", "date" to "1800086400000", "night_temp" to "-9")
        val weather = ColorWeatherData.parse(city, listOf(next, today), now)!!
        val rows = WatchWire.records(weather.forecastFields(9, 0, false).requireBytes(0x90))
        assertEquals(listOf(-7, -9), rows.map { WatchFields.parse(it.value).requireBytes(0x15).single().toInt() })
        assertEquals(1, WatchFields.parse(weather.currentFields(1, 0).requireBytes(0x81)).unsigned(2, -1))
    }
}
