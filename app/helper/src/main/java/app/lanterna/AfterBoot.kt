package app.lanterna

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * "English-only voice button": XGIMI re-enables its Baidu voice app (com.xgimi.duertts) on every start-up,
 * and Baidu's accessibility listener reacts to the remote's voice button alongside ours. With this option on,
 * Lanterna switches Baidu off again ~30 s AFTER start-up has finished (so XGIMI's boot always sees its own
 * default state), then puts its key service back. Tested 2026-11-18: the projector also boots fine if Baidu
 * is still off (e.g. after a power cut), and XGIMI turns it back on by itself.
 * Only this one package. Never add boot-tied apps here (adservice etc.: disabling it hangs start-up).
 */
object EnglishVoiceOnly {
    private const val KEY = "voice_english_only"
    private const val LAST = "voice_english_only_last"

    fun on(c: Context) = Store.prefs(c).getBoolean(KEY, false)
    fun last(c: Context) = Store.prefs(c).getString(LAST, null)

    /** Blocking (local ADB): call off the main thread. */
    fun apply(c: Context): String {
        val errs = Setup.shell(c, listOf("pm disable-user --user 0 ${Setup.BAIDU}")) {}
        A11y.setEnabled(c, true)
        val msg = if (errs.isEmpty()) "Baidu voice switched off after start-up" else "Couldn't switch Baidu off: ${errs.first()}"
        Store.prefs(c).edit().putString(LAST, "${java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.ENGLISH).format(java.util.Date())} · $msg").apply()
        return msg
    }

    /** Blocking. Turns Baidu back on and keeps both key services listed (Baidu rewrites the list if its entry is missing). */
    fun undo(c: Context): String {
        val errs = Setup.shell(c, listOf("pm enable ${Setup.BAIDU}")) {}
        val baidu = "${Setup.BAIDU}/${Setup.BAIDU}.MonitorService"
        val ours = "${c.packageName}/${c.packageName}.KeyRemapService"
        android.provider.Settings.Secure.putString(c.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "$baidu:$ours")
        return if (errs.isEmpty()) "Baidu voice is back on" else "Couldn't turn Baidu on: ${errs.first()}"
    }

    fun set(c: Context, v: Boolean) = Store.prefs(c).edit().putBoolean(KEY, v).apply()
}

/**
 * "Start on Lanterna": XGIMI's boot hand-off (adservice) opens com.xgimi.home by component, ignoring the
 * Home-app choice. After start-up has FINISHED (BOOT_COMPLETED), we watch for up to 2 min; if XGIMI's home is
 * the focused screen, we open ours in front of it (an ordinary activity start, nothing is disabled or changed).
 * Stops as soon as anything else is in front (HDMI, an app the user opened, our own Home).
 */
object StartOnHome {
    private const val KEY = "start_on_lanterna"
    private const val LAST = "start_on_lanterna_last"
    fun on(c: Context) = Store.prefs(c).getBoolean(KEY, true)
    fun set(c: Context, v: Boolean) = Store.prefs(c).edit().putBoolean(KEY, v).apply()
    fun last(c: Context) = Store.prefs(c).getString(LAST, null)

    private fun held(c: Context) = runCatching {
        c.getSystemService(android.app.role.RoleManager::class.java).isRoleHeld(android.app.role.RoleManager.ROLE_HOME)
    }.getOrDefault(false)

    /**
     * Blocking: call off the main thread. Watches which app is in front through the key service (no ADB: network
     * ADB has no password on this firmware, so it must not sit open during start-up).
     */
    @Volatile private var started = false
    /** True once start-up has settled on Lanterna (or there was nothing to do): the opening animation waits for it. */
    @Volatile var settled = false; private set

    /** Also called when the key service connects in the first minutes after a restart (backstop if the boot task died). */
    fun maybeStart(c: Context) {
        if (android.os.SystemClock.elapsedRealtime() > 5 * 60_000L) return
        val app = c.applicationContext
        Thread { runCatching { run(app) } }.start()
    }

    fun run(c: Context) {
        synchronized(this) { if (started) return; started = true } // once per boot (static: a new process = a new boot run)
        try { hand(c) } finally { settled = true }
    }

    private fun hand(c: Context) {
        if (!on(c) || !held(c)) return
        // The key service can come up switched off after a restart (seen with the English-only voice option: the list
        // was empty). It's the state we always keep, so put it back first and wait for it to connect.
        if (!A11y.isRunning()) runCatching { A11y.setEnabled(c, true) }
        val ready = android.os.SystemClock.elapsedRealtime() + 20_000
        while (!A11y.isRunning() && android.os.SystemClock.elapsedRealtime() < ready) Thread.sleep(500)
        var msg = if (A11y.isRunning()) "XGIMI home didn't appear; nothing to do" else "Key service didn't start; left XGIMI's home"
        val end = android.os.SystemClock.elapsedRealtime() + 120_000
        while (A11y.isRunning() && android.os.SystemClock.elapsedRealtime() < end) {
            // XGIMI's home may already be showing when the service connects (no window event then): ask directly.
            val front = LightSaver.front ?: runCatching { KeyRemapService.instance?.rootInActiveWindow?.packageName?.toString() }.getOrNull()
            if (front == "com.xgimi.home") {
                Thread.sleep(2_000)  // let XGIMI's own hand-off settle first
                runCatching {
                    c.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                        .setClassName(c.packageName, "${c.packageName}.HomeAlias").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    msg = "Opened Lanterna over XGIMI's home"
                    Thread.sleep(800) // let our screen come to the front before the opening animation starts
                }.onFailure { msg = "Couldn't open Lanterna: ${it.message}" }
                break
            }
            if (front == c.packageName) { msg = "Already on Lanterna"; break }
            if (front != null && front != "com.xgimi.adservice") { msg = "Left alone: something else was open"; break }
            Thread.sleep(1_000)
        }
        Store.prefs(c).edit().putString(LAST, "${java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.ENGLISH).format(java.util.Date())} · $msg").apply()
    }
}

class AfterBootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!EnglishVoiceOnly.on(c) && !StartOnHome.on(c)) return
        // Plain background thread (no goAsync): the waits + ADB can take >60 s, which would trip Android's
        // broadcast timeout. The bound key service keeps our process alive meanwhile. Any failure is swallowed.
        val app = c.applicationContext
        Thread { runCatching { StartOnHome.run(app) } }.start()
        // Independent of the hand-off above, so it's never delayed by it.
        if (EnglishVoiceOnly.on(app)) Thread {
            runCatching { Thread.sleep(30_000); EnglishVoiceOnly.apply(app) }
        }.start()
    }
}
