package app.lanterna

import android.app.AlarmManager
import android.app.AlertDialog
import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Clock + time zone. The China firmware ships Asia/Shanghai with automatic time zone on.
 * SET_TIME_ZONE is privileged, so we use what this firmware allows an app to do (same route as the
 * language/ADB work): turn auto time zone off (WRITE_SECURE_SETTINGS) and set persist.sys.timezone
 * with setprop. Native code sees it at once; Java apps (including XGIMI's) pick it up when they
 * restart or after a reboot. Nothing in XGIMI's software resets the time zone.
 */
object Clock {
    private const val ORIGINAL = "original_tz"
    private const val H24 = "clock_24h"
    private var cachedZone: String? = null
    private var cachedAt = 0L

    fun zoneId(c: Context): String {
        val now = SystemClock.elapsedRealtime()
        if (cachedZone == null || now - cachedAt > 30_000) {
            cachedZone = getprop("persist.sys.timezone").ifBlank { TimeZone.getDefault().id }
            cachedAt = now
        }
        return cachedZone!!
    }

    private fun zone(c: Context) = TimeZone.getTimeZone(zoneId(c))

    fun is24h(c: Context) = Store.prefs(c).getBoolean(H24, true)
    fun set24h(c: Context, on: Boolean) = Store.prefs(c).edit().putBoolean(H24, on).apply()

    fun time(c: Context): String = fmt(c, if (is24h(c)) "HH:mm" else "h:mm a")
    fun date(c: Context): String = fmt(c, if (L.on) android.text.format.DateFormat.getBestDateTimePattern(L.locale(), "EEEEdMMMM") else "EEEE, d MMMM")
    private fun fmt(c: Context, p: String) =
        SimpleDateFormat(p, L.locale()).apply { timeZone = zone(c) }.format(Date())

    /** "Kolkata · GMT+05:30" */
    fun zoneLabel(c: Context): String = label(zoneId(c))

    fun label(id: String): String {
        val tz = TimeZone.getTimeZone(id)
        val off = tz.getOffset(System.currentTimeMillis()) / 60_000
        val sign = if (off >= 0) "+" else "-"
        val a = Math.abs(off)
        return "${id.substringAfterLast('/').replace('_', ' ')} · GMT$sign%02d:%02d".format(a / 60, a % 60)
    }

    /** Sets the system time zone. Saves the original once, for undo. Returns an error or null. */
    fun setZone(c: Context, id: String): String? = try {
        val p = Store.prefs(c)
        if (!p.contains(ORIGINAL)) p.edit().putString(ORIGINAL, zoneId(c)).apply()
        Settings.Global.putInt(c.contentResolver, Settings.Global.AUTO_TIME_ZONE, 0)
        ProcessBuilder("setprop", "persist.sys.timezone", id).start().waitFor()
        // Tell the framework too, if this firmware lets us (normally SecurityException: privileged permission).
        runCatching { c.getSystemService(AlarmManager::class.java).setTimeZone(id) }
        TimeZone.setDefault(TimeZone.getTimeZone(id))
        cachedZone = null
        if (getprop("persist.sys.timezone") == id) null else "The firmware refused the change (persist.sys.timezone is still ${getprop("persist.sys.timezone")})."
    } catch (t: Throwable) { t.message ?: t.javaClass.simpleName }

    /** Back to XGIMI's default: Asia/Shanghai with automatic time zone on. */
    fun restoreChina(c: Context): String? {
        val err = setZone(c, "Asia/Shanghai")
        runCatching { Settings.Global.putInt(c.contentResolver, Settings.Global.AUTO_TIME_ZONE, 1) }
        Store.prefs(c).edit().remove(ORIGINAL).apply()
        return err
    }

    private fun getprop(key: String): String = runCatching {
        ProcessBuilder("getprop", key).start().inputStream.bufferedReader().use { it.readText().trim() }
    }.getOrDefault("")
}

class TimeActivity : Page() {
    private val common = listOf(
        "Asia/Kolkata", "Asia/Dubai", "Asia/Singapore", "Asia/Tokyo", "Europe/London", "Europe/Berlin",
        "Europe/Paris", "America/New_York", "America/Chicago", "America/Los_Angeles", "Australia/Sydney", "Asia/Shanghai",
    )

    override fun build() {
        title("Time zone & clock")
        note("Now: ${Clock.time(this)}  —  ${Clock.date(this)}")
        note("Time zone: ${Clock.zoneLabel(this)}   (${Clock.zoneId(this)})")
        note("The home clock updates at once. XGIMI's own screens and other apps switch after they restart or after the next reboot.")

        heading("Clock")
        row(
            (if (Clock.is24h(this)) "● 24-hour" else "24-hour") to { Clock.set24h(this, true); refresh() },
            (if (!Clock.is24h(this)) "● 12-hour" else "12-hour") to { Clock.set24h(this, false); refresh() },
        )

        heading("Pick a time zone")
        grid(3, common.map { id ->
            (if (id == Clock.zoneId(this)) "● " else "") + Clock.label(id) to { apply(id) }
        })
        button("All time zones…") { pickAny() }
    }

    private fun apply(id: String) {
        report(Clock.setZone(this, id), "Time zone set to ${Clock.label(id)}")
        refresh()
    }

    private fun pickAny() {
        val ids = TimeZone.getAvailableIDs()
            .filter { it.contains('/') && !it.startsWith("Etc/") && !it.startsWith("SystemV/") }
            .sorted()
        L.Builder(this).setTitle("Time zone")
            .setItems(ids.map { "$it   (${Clock.label(it).substringAfter("· ")})" }.toTypedArray()) { _, i -> apply(ids[i]) }
            .setNegativeButton("Cancel", null).show()
    }
}
