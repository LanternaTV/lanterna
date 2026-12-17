package app.lanterna

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Weather and sunrise/sunset next to the clock, from Open-Meteo (free, no key, no account). Only the city you pick
 * (its latitude/longitude) is sent. Off until you choose a city in Settings → Home → Weather. Refreshed every 20 min.
 */
object Weather {
    private const val LAT = "weather_lat"; private const val LON = "weather_lon"; private const val PLACE = "weather_place"
    private const val CACHE = "weather_cache"; private const val AT = "weather_cache_at"
    private const val MAX_AGE = 20 * 60_000L
    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var busy = false

    data class Now(val temp: Int, val code: Int, val day: Boolean, val next: String) // next = "sunset 5:48 pm"
    data class Place(val name: String, val lat: Double, val lon: Double)

    fun place(c: Context): String? = Store.prefs(c).getString(PLACE, null)
    fun on(c: Context) = place(c) != null
    fun set(c: Context, p: Place?) {
        val e = Store.prefs(c).edit().remove(CACHE).remove(AT)
        if (p == null) e.remove(PLACE).remove(LAT).remove(LON)
        else e.putString(PLACE, p.name).putFloat(LAT, p.lat.toFloat()).putFloat(LON, p.lon.toFloat())
        e.apply()
    }

    private fun get(url: String): String? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply { connectTimeout = 5000; readTimeout = 8000; setRequestProperty("User-Agent", "Lanterna/1.0") }
        try { if (conn.responseCode in 200..299) conn.inputStream.bufferedReader().readText() else null } finally { conn.disconnect() }
    }.getOrNull()

    /** City search (Open-Meteo geocoding). Blocking. */
    fun search(name: String): List<Place> {
        val json = get("https://geocoding-api.open-meteo.com/v1/search?count=8&language=${L.code}&format=json&name=" + Uri.encode(name.trim())) ?: return emptyList()
        val a = runCatching { JSONObject(json).optJSONArray("results") }.getOrNull() ?: return emptyList()
        return (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map { o ->
            Place(listOfNotNull(o.optString("name"), o.optString("admin1").ifBlank { null }, o.optString("country").ifBlank { null }).distinct().joinToString(", "),
                o.optDouble("latitude"), o.optDouble("longitude"))
        }
    }

    /** What to show now (cached; refreshes in the background when stale). Calls [done] on the main thread after a refresh. */
    fun now(c: Context, done: (() -> Unit)? = null): Now? {
        val p = Store.prefs(c)
        if (!on(c)) return null
        val cached = p.getString(CACHE, null)
        if ((cached == null || System.currentTimeMillis() - p.getLong(AT, 0) > MAX_AGE) && !busy) {
            busy = true
            io.execute {
                val lat = p.getFloat(LAT, 0f); val lon = p.getFloat(LON, 0f)
                get("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=temperature_2m,weather_code,is_day" +
                    "&daily=sunrise,sunset&timezone=auto&forecast_days=2")?.let { p.edit().putString(CACHE, it).putLong(AT, System.currentTimeMillis()).apply() }
                busy = false
                if (done != null) android.os.Handler(android.os.Looper.getMainLooper()).post(done)
            }
        }
        return cached?.let { parse(c, it) }
    }

    private fun parse(c: Context, json: String): Now? = runCatching {
        val o = JSONObject(json)
        val cur = o.getJSONObject("current")
        val d = o.getJSONObject("daily")
        val rises = d.getJSONArray("sunrise"); val sets = d.getJSONArray("sunset")
        val now = cur.optString("time") // local time at the place, e.g. 2026-11-23T14:30
        val events = listOf(rises.getString(0) to "sunrise", sets.getString(0) to "sunset", rises.getString(1) to "sunrise", sets.getString(1) to "sunset")
        val (at, what) = events.firstOrNull { it.first > now } ?: events.last()
        val t = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm", java.util.Locale.US).parse(at)!!
        val fmt = java.text.SimpleDateFormat(if (android.text.format.DateFormat.is24HourFormat(c)) "HH:mm" else "h:mm a", java.util.Locale.ENGLISH)
        Now(Math.round(cur.getDouble("temperature_2m")).toInt(), cur.optInt("weather_code"), cur.optInt("is_day", 1) == 1, "$what ${fmt.format(t).lowercase()}")
    }.getOrNull()

    /** WMO weather code -> (icon, words). */
    fun describe(code: Int, day: Boolean): Pair<String, String> = when (code) {
        0 -> (if (day) "sunny" else "night") to "Clear"
        1, 2 -> (if (day) "partly" else "night") to if (code == 1) "Mostly clear" else "Partly cloudy"
        3 -> "cloud" to "Cloudy"
        45, 48 -> "fog" to "Fog"
        in 51..57 -> "rain" to "Drizzle"
        in 61..67, in 80..82 -> "rain" to "Rain"
        in 71..77, 85, 86 -> "snow" to "Snow"
        in 95..99 -> "storm" to "Thunderstorm"
        else -> "cloud" to "Cloudy"
    }
}
