package app.lanterna

import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.SystemClock
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Talks to the projector's OWN adbd over 127.0.0.1 — the same shell (uid 2000) we used from the
 * Mac, so the app can do the setup steps itself. Works only because this firmware runs ADB with
 * ro.adb.secure=0 (no RSA authorisation). Nothing leaves the device; INTERNET is in the manifest
 * only because Android requires it for any socket, including localhost.
 *
 * Minimal ADB protocol: CNXN handshake, then OPEN "shell:<cmd>", collect WRTE payloads, CLSE.
 */
object LocalAdb {
    private const val HOST = "127.0.0.1"
    const val PORT = 5555
    private const val CNXN = 0x4e584e43
    private const val AUTH = 0x48545541
    private const val OPEN = 0x4e45504f
    private const val OKAY = 0x59414b4f
    private const val CLSE = 0x45534c43
    private const val WRTE = 0x45545257
    private const val VERSION = 0x01000001
    private const val MAX_DATA = 256 * 1024

    private class Msg(val cmd: Int, val a0: Int, val a1: Int, val data: ByteArray)

    fun portOpen(): Boolean = runCatching { Socket().use { it.connect(InetSocketAddress(HOST, PORT), 400); true } }.getOrDefault(false)

    /**
     * Makes sure adbd listens on 127.0.0.1:5555 (turning ADB on if needed, which this firmware
     * lets an app do). Returns whether ADB was already on, so the caller can put it back.
     */
    fun ensureOn(c: Context): Boolean {
        touch()
        if (portOpen()) return true
        val wasOn = AdbState.enabled(c)
        // SECURITY: on this firmware network ADB has no password, so while it's on anyone on the network (and any
        // app on the projector) can get a shell. We note that WE switched it on, and the watchdog below switches it
        // off again as soon as we stop using it — even if the task that needed it crashed half-way.
        if (!wasOn) { Store.prefs(c).edit().putBoolean(OWNED, true).commit(); watch(c) }
        runCatching { ProcessBuilder("setprop", "service.adb.tcp.port", PORT.toString()).start().waitFor() }
        android.provider.Settings.Global.putInt(c.contentResolver, "adb_enabled", 1)
        val end = SystemClock.elapsedRealtime() + 25_000
        var kicked = false; var persisted = false
        while (SystemClock.elapsedRealtime() < end) {
            if (portOpen()) { touch(); return wasOn }
            if (!kicked && SystemClock.elapsedRealtime() > end - 15_000) {
                // adbd sometimes only picks up the TCP port on restart; some builds read only the persist. prop
                // (cleared again when we switch ADB off).
                if (!persisted) { runCatching { ProcessBuilder("setprop", "persist.adb.tcp.port", PORT.toString()).start().waitFor() }; persisted = true }
                runCatching { ProcessBuilder("setprop", "ctl.restart", "adbd").start().waitFor() }; kicked = true
            }
            Thread.sleep(500)
        }
        throw IllegalStateException("ADB did not start on the projector (port $PORT stayed closed).")
    }

    // ---------------------------------------------------------------- ADB safety net

    private const val OWNED = "adb_switched_on_by_lanterna"
    private const val IDLE_OFF_MS = 20_000L
    @Volatile private var lastUse = 0L
    private val busy = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var watching = false
    private fun touch() { lastUse = SystemClock.elapsedRealtime() }

    /** Switches ADB off once Lanterna hasn't used it for [IDLE_OFF_MS], if Lanterna was the one that switched it on. */
    private fun watch(c: Context) {
        val app = c.applicationContext
        synchronized(this) { if (watching) return; watching = true }
        Thread({
            try {
                while (true) {
                    Thread.sleep(5_000)
                    val p = Store.prefs(app)
                    if (!p.getBoolean(OWNED, false) || p.getBoolean(Setup.KEEP_ADB, false)) break
                    if (busy.get() == 0 && SystemClock.elapsedRealtime() - lastUse > IDLE_OFF_MS) { switchOff(app); break }
                }
            } finally { synchronized(this) { watching = false } }
        }, "adb-watchdog").apply { isDaemon = true }.start()
    }

    private fun switchOff(c: Context) {
        runCatching { AdbState.disable(c) }
        Store.prefs(c).edit().putBoolean(OWNED, false).commit()
    }

    /** At start-up: if an earlier run switched ADB on and never got to switch it off (crash, power cut), do it now. */
    fun cleanUp(c: Context) {
        val p = Store.prefs(c)
        if (p.getBoolean(OWNED, false) && !p.getBoolean(Setup.KEEP_ADB, false)) switchOff(c)
    }

    /** Runs a shell command as the adb shell user; returns its output. Blocking — call off the main thread. */
    fun exec(cmd: String, timeoutMs: Int = 30_000): String {
        busy.incrementAndGet(); touch()
        try { return execRaw(cmd, timeoutMs) } finally { busy.decrementAndGet(); touch() }
    }

    private fun execRaw(cmd: String, timeoutMs: Int): String {
        Socket().use { s ->
            s.connect(InetSocketAddress(HOST, PORT), 2_000)
            s.soTimeout = timeoutMs
            val out = s.getOutputStream()
            val inp = DataInputStream(s.getInputStream().buffered())
            send(out, CNXN, VERSION, MAX_DATA, "host::\u0000".toByteArray())
            while (true) {
                val m = read(inp)
                if (m.cmd == CNXN) break
                if (m.cmd == AUTH) throw IllegalStateException("ADB asked for authorisation (ro.adb.secure is on).")
            }
            send(out, OPEN, 1, 0, "shell:$cmd\u0000".toByteArray())
            val sb = StringBuilder()
            var remote = 0
            while (true) {
                val m = read(inp)
                when (m.cmd) {
                    OKAY -> remote = m.a0
                    WRTE -> { sb.append(String(m.data)); send(out, OKAY, 1, m.a0, ByteArray(0)) }
                    CLSE -> { runCatching { send(out, CLSE, 1, if (remote != 0) remote else m.a0, ByteArray(0)) }; break }
                }
            }
            return sb.toString().replace("\r\n", "\n").trim()
        }
    }

    private fun send(out: OutputStream, cmd: Int, a0: Int, a1: Int, data: ByteArray) {
        var sum = 0
        for (b in data) sum += (b.toInt() and 0xff)
        val h = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(cmd).putInt(a0).putInt(a1).putInt(data.size).putInt(sum).putInt(cmd.inv())
        out.write(h.array()); out.write(data); out.flush()
    }

    private fun read(inp: DataInputStream): Msg {
        val h = ByteArray(24); inp.readFully(h)
        val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = b.int; val a0 = b.int; val a1 = b.int; val len = b.int
        val data = ByteArray(len); if (len > 0) inp.readFully(data)
        return Msg(cmd, a0, a1, data)
    }
}

/**
 * The setup steps, which the app can check, apply and undo itself.
 * apply/undo run on a background thread; [sh] runs a shell command through LocalAdb.
 */
object Setup {
    const val SEEN = "setup_seen"
    const val KEEP_ADB = "setup_keep_adb"
    private const val ENGLISH_DONE = "setup_english_apps"
    const val BAIDU = "com.xgimi.duertts"
    const val XGIMI_HOME = "com.xgimi.home/com.xgimi.module.cellview.home.ui.HomeActivity"

    class Step(
        val id: String, val title: String, val what: String,
        val done: (Context) -> Boolean,
        val needsShell: Boolean,
        val apply: (Context, (String) -> String) -> String?,
        val undo: ((Context, (String) -> String) -> String?)?,
    )

    fun isHome(c: Context): Boolean = runCatching {
        c.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_HOME)
    }.getOrDefault(false)

    private fun baiduDisabled(c: Context) = runCatching {
        c.packageManager.getApplicationEnabledSetting(BAIDU) == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
    }.getOrDefault(true) // not installed = nothing to do

    /** Apps you installed yourself (launchable, not system) — the ones we pin to English. */
    fun userApps(c: Context): List<String> = Apps.list(c).map { it.first }.filter { pkg ->
        runCatching { c.packageManager.getApplicationInfo(pkg, 0).flags and ApplicationInfo.FLAG_SYSTEM == 0 }.getOrDefault(false)
    }

    const val ENGLISH_DONE_KEY = ENGLISH_DONE
    /** Android package names only ever contain these; anything else must never reach a shell command. */
    fun safePkg(p: String) = Regex("^[A-Za-z0-9_.]+$").matches(p)
    fun englishDone(c: Context): Set<String> = Store.prefs(c).getStringSet(ENGLISH_DONE, emptySet())!!

    val STEPS = listOf(
        Step("perms", "App permissions", "Lets Lanterna change system settings and use the microphone",
            done = { c ->
                listOf(android.Manifest.permission.WRITE_SECURE_SETTINGS, android.Manifest.permission.CHANGE_CONFIGURATION,
                    android.Manifest.permission.RECORD_AUDIO).all { c.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED } &&
                    c.packageManager.canRequestPackageInstalls() // Get apps
            },
            needsShell = true,
            apply = { c, sh ->
                val err = listOf("WRITE_SECURE_SETTINGS", "CHANGE_CONFIGURATION", "RECORD_AUDIO")
                    .map { sh("pm grant ${c.packageName} android.permission.$it") }.firstOrNull { it.isNotBlank() }
                sh("pm grant ${c.packageName} android.permission.DUMP") // Playback info (optional: no error if refused)
                sh("appops set ${c.packageName} REQUEST_INSTALL_PACKAGES allow") // Get apps (installs still ask you to confirm)
                err
            },
            undo = null),
        Step("keys", "Key service", "Voice button, remote shortcuts and sleep timer",
            done = { c -> A11y.isEnabled(c) }, needsShell = false,
            apply = { c, _ -> A11y.setEnabled(c, true) },
            undo = { c, _ -> A11y.setEnabled(c, false) }),
        Step("home", "Lanterna as Home", "The Home button opens Lanterna instead of XGIMI's Chinese home",
            done = { c -> isHome(c) }, needsShell = true,
            apply = { c, sh -> HomeRole.setAlias(c, true); sh(HomeRole.setHomeCmd(ComponentName(c.packageName, "${c.packageName}.HomeAlias"))).takeIf { !it.startsWith("Success") && it.isNotBlank() } },
            undo = { _, sh ->
                sh("pm enable com.xgimi.home") // may have been turned off by the debloat list
                sh(HomeRole.setHomeCmd(ComponentName.unflattenFromString(XGIMI_HOME)!!)).takeIf { !it.startsWith("Success") && it.isNotBlank() }
            }),
        // "Free the voice button" (pm disable-user com.xgimi.duertts) removed 2026-11-18: duertts listens for XGIMI's
        // boot actions (BOOT_RUN etc.), so it counts as boot-tied. Never disable XGIMI packages from the app.
        Step("english", "English in your apps", "Pins every app you installed to English. XGIMI's own apps stay Chinese: the firmware locks the system language",
            done = { c -> userApps(c).all { it in englishDone(c) } }, needsShell = true,
            apply = { c, sh ->
                val done = englishDone(c).toMutableSet()
                userApps(c).forEach { pkg -> sh("cmd locale set-app-locales $pkg --user 0 --locales en-US"); done += pkg }
                Store.prefs(c).edit().putStringSet(ENGLISH_DONE, done).apply(); null
            },
            undo = { c, sh ->
                englishDone(c).filter { safePkg(it) }.forEach { pkg -> sh("cmd locale set-app-locales $pkg --user 0") }
                Store.prefs(c).edit().remove(ENGLISH_DONE).apply(); null
            }),
        Step("time", "Local time zone", "XGIMI ships China time (Asia/Shanghai)",
            done = { c -> Clock.zoneId(c) != "Asia/Shanghai" }, needsShell = false,
            apply = { _, _ -> null }, // needs a choice: handled by the screen (opens the time zone picker)
            undo = { c, _ -> Clock.restoreChina(c) }),
    )

    // ---------------------------------------------------------------- keyboard

    const val LEANKEY_PKG = "org.liskovsoft.androidtv.rukeyboard"
    const val LEANKEY = "$LEANKEY_PKG/com.liskovsoft.leankeyboard.ime.LeanbackImeService"
    const val SOGOU = "com.sogou.inputmethod.iot/com.sogou.iot.SogouInputMethodService"

    fun currentKeyboard(c: Context): String =
        android.provider.Settings.Secure.getString(c.contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD) ?: ""

    fun installed(c: Context, pkg: String) = runCatching { c.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)

    // Debloat list removed 2026-11-18: disabling com.xgimi.adservice hung boot.

    fun isDisabled(c: Context, pkg: String) = runCatching {
        c.packageManager.getApplicationEnabledSetting(pkg).let {
            it == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER || it == PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
    }.getOrDefault(false)

    /** Runs shell commands through local ADB (turning it on/off as needed). Returns errors. */
    fun shell(c: Context, cmds: List<String>, progress: (String) -> Unit): List<String> {
        val errors = mutableListOf<String>()
        progress("Starting ADB inside the projector…")
        val wasOn = try { LocalAdb.ensureOn(c) } catch (t: Throwable) { return listOf(t.message ?: "ADB failed") }
        cmds.forEach { cmd ->
            progress(cmd)
            try {
                val out = LocalAdb.exec(cmd)
                if (out.contains("Exception") || out.contains("Error", ignoreCase = false)) errors += "$cmd: $out"
            } catch (t: Throwable) { errors += "$cmd: ${t.message}" }
        }
        if (!wasOn && !Store.prefs(c).getBoolean(KEEP_ADB, false)) { progress("Turning ADB off again…"); AdbState.disable(c) }
        return errors
    }

    /**
     * Applies [steps] one by one for the guided setup, reporting each: [onStep] gets (step, null) when it starts and
     * (step, "" or error) when it ends. [extra] runs at the end with the shell still open (e.g. reading the Wi-Fi
     * country). Returns an error only if local ADB could not be reached at all.
     */
    fun runEach(c: Context, steps: List<Step>, extra: ((String) -> String) -> Unit, onStep: (Step, String?) -> Unit): String? {
        val wasOn = try { LocalAdb.ensureOn(c) } catch (t: Throwable) { return t.message ?: "ADB failed" }
        val sh: (String) -> String = { cmd -> LocalAdb.exec(cmd) }
        for (s in steps) {
            onStep(s, null)
            val err = if (s.done(c)) null else try { s.apply(c, sh) } catch (t: Throwable) { t.message ?: t.javaClass.simpleName }
            onStep(s, err ?: "")
        }
        runCatching { extra(sh) }
        if (!wasOn && !Store.prefs(c).getBoolean(KEEP_ADB, false)) AdbState.disable(c)
        return null
    }

    /** A time zone for the Wi-Fi country code ("IN" -> Asia/Kolkata), or null. China gives null (that's the default). */
    fun zoneForCountry(cc: String): String? {
        val code = cc.trim().uppercase()
        if (code.length != 2 || code == "CN" || code == "00") return null
        val ids = runCatching { android.icu.util.TimeZone.getAvailableIDs(code) }.getOrNull() ?: return null
        // Most populous zone first where a country has several.
        val prefer = mapOf("US" to "America/New_York", "CA" to "America/Toronto", "AU" to "Australia/Sydney",
            "BR" to "America/Sao_Paulo", "RU" to "Europe/Moscow", "MX" to "America/Mexico_City", "ID" to "Asia/Jakarta")
        return prefer[code] ?: ids.firstOrNull { it.contains('/') && !it.startsWith("Etc") }
    }

    /**
     * Runs [steps] (apply or undo). Turns ADB on for the shell steps if needed and puts it back
     * afterwards unless "keep ADB on" is set. [progress] gets one line per step.
     */
    fun run(c: Context, steps: List<Step>, undo: Boolean, progress: (String) -> Unit): List<String> {
        val errors = mutableListOf<String>()
        val shell = steps.any { it.needsShell }
        var wasOn = true
        if (shell) {
            progress("Starting ADB inside the projector…")
            wasOn = try { LocalAdb.ensureOn(c) } catch (t: Throwable) { return listOf(t.message ?: "ADB failed") }
        }
        val sh: (String) -> String = { cmd -> LocalAdb.exec(cmd) }
        for (s in steps) {
            progress((if (undo) "Undoing: " else "") + s.title + "…")
            val err = try { (if (undo) s.undo else s.apply)?.invoke(c, sh) } catch (t: Throwable) { t.message ?: t.javaClass.simpleName }
            if (err != null) errors += "${s.title}: $err"
        }
        if (shell && !wasOn && !Store.prefs(c).getBoolean(KEEP_ADB, false)) {
            progress("Turning ADB off again…")
            AdbState.disable(c)
        }
        return errors
    }
}

/**
 * Keeps your installed apps in English: when one comes to the front with no language of its own set (a new install,
 * or an app whose own "System language" option cleared it), Lanterna sets it to English through the local ADB.
 * Only once "English in your apps" is on (Projector setup), and at most once per app every 10 minutes.
 */
object AutoEnglish {
    private val checked = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun onFront(c: Context, pkg: String) {
        if (pkg == c.packageName || Setup.englishDone(c).isEmpty() || !Setup.safePkg(pkg)) return
        val now = android.os.SystemClock.elapsedRealtime()
        if ((checked[pkg] ?: -1L) > 0 && now - checked[pkg]!! < 10 * 60_000L) return
        checked[pkg] = now
        if (pkg !in Setup.userApps(c)) return
        val app = c.applicationContext
        Thread {
            runCatching {
                if (!AdbState.enabled(app)) return@runCatching // never switch ADB on just for this
                val cur = LocalAdb.exec("cmd locale get-app-locales $pkg --user 0", 4000)
                if (Regex("\\[(en[^\\]]*)\\]").containsMatchIn(cur)) return@runCatching
                LocalAdb.exec("cmd locale set-app-locales $pkg --user 0 --locales en-US", 4000)
                Store.prefs(app).edit().putStringSet(Setup.ENGLISH_DONE_KEY, Setup.englishDone(app) + pkg).apply()
            }
        }.start()
    }
}
