package app.lanterna

import android.content.Context
import java.util.Locale

/**
 * The viewer's country: drives the "Trending in <country>" rows (TMDB titles made there), YouTube's region and the
 * hints given to the language model. Chosen in Settings → Movies & shows; until then it follows the time zone
 * (Asia/Kolkata → India). "off" hides the local rows.
 */
object Region {
    private const val KEY = "country"
    const val OFF = "off"

    /** Two-letter code, or "off". Never CN by default: that's only XGIMI's factory time zone. */
    fun code(c: Context): String {
        Store.prefs(c).getString(KEY, null)?.let { return it }
        val fromZone = runCatching { android.icu.util.TimeZone.getRegion(Clock.zoneId(c)) }.getOrNull()
        return fromZone?.takeIf { it.length == 2 && it != "CN" && it != "00" } ?: "US"
    }

    fun set(c: Context, code: String) { Store.prefs(c).edit().putString(KEY, code).apply(); Discover.clearCache(c) }
    fun chosen(c: Context) = Store.prefs(c).contains(KEY)
    fun on(c: Context) = code(c) != OFF

    fun name(code: String): String = if (code == OFF) "Off" else Locale("", code).getDisplayCountry(Locale.ENGLISH).ifEmpty { code }
    fun name(c: Context) = name(code(c))

    /** YouTube's gl: the country, or US when off. */
    fun gl(c: Context) = code(c).takeIf { it != OFF } ?: "US"

    /** Row titles (also the rows' keys) for the local trending rows. */
    fun movies(c: Context) = "Trending in ${name(c)} · Movies"
    fun shows(c: Context) = "Trending in ${name(c)} · Shows"

    /** All countries, by English name, with the current one, India and the US first for quick picking. */
    fun all(c: Context): List<String> {
        val list = Locale.getISOCountries().filter { it != "CN" || code(c) == "CN" }.sortedBy { name(it) }
        val first = listOf(code(c), "IN", "US", "GB").filter { it != OFF }.distinct()
        return first + list.filter { it !in first }
    }
}
