package xyz.orachen.health.panel

import android.content.Context
import xyz.orachen.health.panel.watch.ColorWeatherData
import xyz.orachen.health.panel.watch.WatchSession
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Query only the ColorOS weather provider. Never persist city names or provider output. */
internal object WatchWeatherSync {
    private const val BASE = "content query --uri content://com.coloros.weather.service.provider.data/"
    private const val PREFS = "watch_weather"

    internal fun retryDelayMs(result: String?, manual: Boolean): Long = when {
        result == "current_sent" || result == "forecast_sent" ->
            if (manual) 60_000L else 30 * 60_000L
        manual -> 15_000L
        else -> 5 * 60_000L
    }

    fun reset(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }

    private class QueryFailure(val reason: String) : Exception()

    private fun query(args: String): List<Map<String, String>> {
        val process = ProcessBuilder("su", "-c", BASE + args).redirectErrorStream(true).start()
        val rows = mutableListOf<Map<String, String>>()
        val reader = thread(isDaemon = true, name = "WeatherProvider") {
            runCatching {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.take(64).filter { it.startsWith("Row: ") && it.length <= 1024 }
                        .forEach { rows.add(ColorWeatherData.row(it)) }
                }
            }
        }
        try {
            if (!process.waitFor(2, TimeUnit.SECONDS)) throw QueryFailure("query_timeout")
            if (process.exitValue() != 0) throw QueryFailure("query_failed")
            reader.join(200)
            if (reader.isAlive) throw QueryFailure("reader_timeout")
            return rows
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    fun sync(context: Context, session: WatchSession, address: String, manual: Boolean) {
        if (!WatchFeaturePreferences.read(context).optBoolean("weather_sync") ||
            !WatchPlatformCapabilityDetector.supports(context, "weather")) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = WatchHealthImport.checkpointKey(address)
        val now = System.currentTimeMillis()
        val gap = retryDelayMs(prefs.getString("result_$key", null), manual)
        if (now - prefs.getLong(key, 0) in 0 until gap) return
        var count = 0
        var stage = "city"
        var code = "missing_city"
        val result = try {
            val city = ColorWeatherData.city(query("attent_city --projection _id:current:location:sort:city_name:update_time"))
            val id = city?.get("_id")?.toIntOrNull()
            if (city == null || id == null) "provider_unavailable" else {
                stage = "forecast"
                val rows = query("oppo_weather_info --projection city_id:date:weather_index:current_weather:" +
                    "current_temp:current_expired:day_temp:night_temp:day_weather:sunrise_time:sunset_time:avg_aqi " +
                    "--where city_id=$id")
                val observation = ColorWeatherData.inspect(city, rows, System.currentTimeMillis())
                code = observation.reason
                val weather = observation.weather
                if (weather == null) "refresh_needed"
                else if (!WatchFeaturePreferences.read(context).optBoolean("weather_sync")) "disabled"
                else {
                    stage = "send"
                    count = weather.days.size
                    session.sendWeather(weather)
                }
            }
        } catch (failure: QueryFailure) {
            code = failure.reason
            if (stage == "city") "provider_unavailable" else "refresh_needed"
        } catch (_: Exception) {
            if (stage != "send") code = "provider_error"
            "unconfirmed"
        }
        if (WatchFeaturePreferences.read(context).optBoolean("weather_sync")) {
            prefs.edit().putLong(key, System.currentTimeMillis())
                .putString("result_$key", result).putString("result", result).apply()
        }
        WatchDiagnosticLog.info(context, "sync", "health_stream",
            mapOf("feature" to "weather", "result" to result, "count" to count, "stage" to stage, "code" to code))
    }

    fun status(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("result", null).orEmpty()
}
