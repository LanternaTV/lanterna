package app.lanterna

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings

/**
 * "Picture off when idle" — saves laser hours. After N minutes with no remote/phone-remote input and nothing
 * playing, the light source is switched off with XGIMI's own call (IDisplayManager.setScreenOnOffWithAction,
 * the one its Baidu assistant uses as "LED off"; tx 168, verified 2026-11-20). Sound, apps and Wi-Fi keep running.
 * Any remote button (or phone-remote button) turns the picture back on; that press is used only to wake.
 * So does audio starting to play (e.g. unpausing from Bluetooth earphones): the picture only goes off while
 * nothing plays, so playback starting while it's off means someone resumed.
 *
 * Never turns off: while audio is playing, on an HDMI input (its remote's presses don't reach us), in Artemis
 * (gamepad input isn't seen here), or when the option is off (default).
 */
object LightSaver {
    private const val MINUTES = "light_off_minutes"
    private const val SVC = "xgimi.hardware.gmpf.IDisplayManager/default"
    val CHOICES = listOf(0, 2, 5, 10, 15, 30, 60)
    private val NEVER_IN = setOf("com.xgimi.xhplayer", "com.limelight.noir")

    private val h = Handler(Looper.getMainLooper())
    @Volatile private var lastActivity = SystemClock.elapsedRealtime()
    @Volatile var isOff = false; private set
    private const val OFF_FLAG = "light_off_now"
    @Volatile private var warned = false
    @Volatile private var busy = false
    @Volatile private var adbWasOn = true
    @Volatile var front: String? = null
    @Volatile var lastEnglishCheck: String? = null
    private var ctx: Context? = null

    fun minutes(c: Context) = Store.prefs(c).getInt(MINUTES, 0)
    fun setMinutes(c: Context, m: Int) { Store.prefs(c).edit().putInt(MINUTES, m).apply(); touch() }
    fun label(m: Int) = if (m == 0) "Never" else if (m < 60) "After $m min" else "After ${m / 60} h"

    /** Any input or playback: restart the countdown. */
    fun touch() {
        lastActivity = SystemClock.elapsedRealtime()
        if (warned) { warned = false; Voice.hide() }
    }

    fun start(c: Context) {
        ctx = c.applicationContext; touch(); h.removeCallbacks(tick); h.postDelayed(tick, 30_000)
        // Lanterna restarted (update, crash, system) while the light was off: we'd no longer know, and buttons
        // wouldn't wake it. The flag is saved, so turn the light back on now.
        if (Store.prefs(c).getBoolean(OFF_FLAG, false)) { isOff = true; wake(c) }
        runCatching { c.getSystemService(AudioManager::class.java).registerAudioPlaybackCallback(playback, h) }
    }
    fun stop() {
        h.removeCallbacks(tick)
        ctx?.let { c -> runCatching { c.getSystemService(AudioManager::class.java).unregisterAudioPlaybackCallback(playback) } }
        ctx = null
    }

    /** Playback started or stopped somewhere. If the picture is off and media is now playing, turn it back on.
     *  Short delay: the change is reported as the player sets up, slightly before music counts as active. */
    private val playback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<android.media.AudioPlaybackConfiguration>?) {
            if (!isOff) return
            h.removeCallbacks(audioWake); h.postDelayed(audioWake, 400)
        }
    }
    private val audioWake = Runnable { ctx?.let { wakeIfPlaying(it) } }
    private fun wakeIfPlaying(c: Context) {
        if (isOff && c.getSystemService(AudioManager::class.java).isMusicActive) wake(c)
    }

    private val tick = object : Runnable {
        override fun run() {
            val c = ctx ?: return
            h.postDelayed(this, 15_000)
            runCatching { check(c) }
        }
    }

    private fun check(c: Context) {
        if (c.getSystemService(AudioManager::class.java).isMusicActive) Media.lastPlayingAt = SystemClock.elapsedRealtime()
        wakeIfPlaying(c) // backup for the playback callback
        val m = minutes(c)
        if (m == 0 || isOff || busy) return
        val am = c.getSystemService(AudioManager::class.java)
        if (am.isMusicActive || front in NEVER_IN) { touch(); return }
        val idle = SystemClock.elapsedRealtime() - lastActivity
        val limit = m * 60_000L
        if (!warned && idle >= limit - 30_000) {
            warned = true
            Voice.say(c, "Picture turns off in 30 seconds", "Press any button to keep it on · saves laser hours", hideMs = 28_000)
        }
        if (idle >= limit) off(c)
    }

    // ADB is opened just for this call; the ADB watchdog switches it off again a few seconds later
    // (network ADB has no password on this firmware, so it must not stay open while the picture is off).
    private fun call(c: Context, on: Boolean): Boolean = runCatching {
        LocalAdb.ensureOn(c)
        LocalAdb.exec("service call $SVC 168 i32 ${if (on) 1 else 0} i32 0").contains("Parcel")
    }.getOrDefault(false)

    private fun off(c: Context) {
        busy = true
        Thread {
            if (call(c, false)) { isOff = true; Store.prefs(c).edit().putBoolean(OFF_FLAG, true).commit() }
            busy = false
        }.start()
    }

    /** Lanterna Meter: picture off now, to measure the room light alone (any thread but main; true if it went off).
     *  Comes back on after [backMs] by itself, or with any key press like the idle light-off. */
    fun offForMeter(c: Context, backMs: Long = 60_000): Boolean {
        if (!call(c, false)) return false
        isOff = true; Store.prefs(c).edit().putBoolean(OFF_FLAG, true).commit()
        h.postDelayed({ wake(c) }, backMs)
        return true
    }

    /** Turns the picture back on (any thread). Returns true if it was off. */
    fun wake(c: Context): Boolean {
        if (!isOff) { touch(); return false }
        isOff = false; touch()
        Store.prefs(c).edit().putBoolean(OFF_FLAG, false).apply()
        Thread { call(c, true) }.start()
        return true
    }
}

/**
 * Which screensaver runs after the projector sits idle: Off, XGIMI's own, or Lanterna pictures (ScreensaverDream).
 * Uses Android's standard screensaver settings (the same switch XGIMI's Screensaver setting uses). Off also sets
 * the screen timeout to "never": with no screensaver Android would otherwise sleep the projector at that point.
 * Lanterna's Picture off when idle still turns the light off later.
 */
object XgimiScreensaver {
    private const val PREV = "xgimi_ss_prev_timeout"
    private const val MIN = "ss_minutes"
    private const val NEVER = Int.MAX_VALUE
    const val XGIMI = "com.xgimi.screensaver/com.xgimi.screensaver.service.ScreenSaverDreamService"
    const val OURS = "app.lanterna/app.lanterna.ScreensaverDream"
    val MINUTES = listOf(2, 5, 10, 15, 30)
    private val SECURE = listOf("screensaver_enabled", "screensaver_activate_on_sleep", "screensaver_activate_on_dock")

    fun on(c: Context) = runCatching { Settings.Secure.getInt(c.contentResolver, "screensaver_enabled") }.getOrDefault(1) == 1

    /** "off", or the running screensaver's component ("pkg/class"). */
    fun mode(c: Context): String = if (!on(c)) "off"
        else Settings.Secure.getString(c.contentResolver, "screensaver_components")?.split(",")?.firstOrNull()?.takeIf { it.contains('/') } ?: XGIMI

    /** Every installed screensaver (Lanterna pictures, XGIMI's, Aerial Views…): component → name. */
    fun installed(c: Context): List<Pair<String, String>> = c.packageManager
        .queryIntentServices(android.content.Intent("android.service.dreams.DreamService"), android.content.pm.PackageManager.GET_META_DATA)
        .map { r -> "${r.serviceInfo.packageName}/${r.serviceInfo.name}" to label(c, "${r.serviceInfo.packageName}/${r.serviceInfo.name}") }
        .sortedBy { (k, _) -> when { k == OURS -> 0; k == XGIMI -> 2; else -> 1 } }

    fun label(c: Context, comp: String): String = when {
        comp == "off" -> "Off"
        comp == OURS -> "Lanterna pictures"
        comp == XGIMI -> "XGIMI"
        else -> runCatching {
            val cn = android.content.ComponentName.unflattenFromString(comp)!!
            c.packageManager.getServiceInfo(cn, 0).loadLabel(c.packageManager).toString()
                .let { l -> val app = Discover.label(c, cn.packageName); if (l.equals(app, true) || l.isBlank()) app else "$app · $l" }
        }.getOrDefault(comp.substringBefore('/'))
    }

    /** Minutes until it starts. */
    fun minutes(c: Context) = runCatching { Settings.System.getInt(c.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT) }.getOrDefault(300_000)
        .takeIf { it in 1 until NEVER }?.let { it / 60_000 } ?: Store.prefs(c).getInt(MIN, 5)

    /** Old entry point: on = XGIMI's screensaver, off = none. */
    fun set(c: Context, on: Boolean): String? = setMode(c, if (on) XGIMI else "off", null)

    /** Blocking (may use the projector's own ADB) — call off the main thread. Returns an error, or null. */
    fun setMode(c: Context, mode: String, minutes: Int?): String? {
        val cr = c.contentResolver
        val cur = runCatching { Settings.System.getInt(cr, Settings.System.SCREEN_OFF_TIMEOUT) }.getOrDefault(300_000)
        if (cur in 60_000 until NEVER) Store.prefs(c).edit().putInt(PREV, cur).apply()
        minutes?.let { Store.prefs(c).edit().putInt(MIN, it).apply() }
        val on = mode != "off"
        val timeout = when {
            !on -> NEVER
            minutes != null -> minutes * 60_000
            else -> Store.prefs(c).getInt(PREV, 300_000).takeIf { it in 60_000 until NEVER } ?: 300_000
        }
        val comp = mode
        val v = if (on) 1 else 0
        // Secure settings: Lanterna holds WRITE_SECURE_SETTINGS. The timeout is a system setting; try directly, else via ADB.
        val secureOk = runCatching {
            SECURE.forEach { Settings.Secure.putInt(cr, it, v) }
            if (on) Settings.Secure.putString(cr, "screensaver_components", comp)
            true
        }.getOrDefault(false)
        val timeoutOk = runCatching { Settings.System.putInt(cr, Settings.System.SCREEN_OFF_TIMEOUT, timeout) }.getOrDefault(false)
        if (secureOk && timeoutOk) return null
        return runCatching {
            val wasOn = LocalAdb.ensureOn(c)
            val cmds = (if (secureOk) emptyList() else SECURE.map { "settings put secure $it $v" } + (if (on && Regex("^[A-Za-z0-9_.$/]+$").matches(comp)) listOf("settings put secure screensaver_components $comp") else emptyList())) +
                (if (timeoutOk) emptyList() else listOf("settings put system screen_off_timeout $timeout"))
            LocalAdb.exec(cmds.joinToString("; "))
            if (!wasOn && !Store.prefs(c).getBoolean(Setup.KEEP_ADB, false)) runCatching { AdbState.disable(c) }
            if (mode(c) != mode) "The projector didn't accept the change" else null
        }.getOrElse { "Couldn't change it: ${it.message}" }
    }
}
