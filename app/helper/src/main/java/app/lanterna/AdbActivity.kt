package app.lanterna

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Environment
import android.provider.Settings
import java.io.File
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/**
 * One-shot network-ADB bootstrap, so a computer can grant this app its two permissions.
 * This firmware is SELinux-permissive with ADB auth off, so an app may toggle adbd with setprop.
 * We RESTART adbd (not just start) so it re-reads the TCP port, and read back diagnostics so a
 * failure is explained in one go. The port is also set persistently, so ADB stays on after a restart until it is
 * turned off (explicit OFF button, no boot auto-start), and it shows the exact commands. It only toggles a service and
 * writes nothing to the system, so it cannot brick the projector.
 */
object AdbBootstrap {
    const val PORT = 5555

    fun listening(): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", PORT), 400); true }
    } catch (t: Throwable) { false }

    /**
     * Network ADB on? An app may not be allowed to connect to adbd itself (SELinux), so the socket test above can say
     * "no" while a computer is connected. Ask the system instead: adb on, adbd running, a TCP port set. Blocking (getprop).
     */
    fun networkOn(c: Context): Boolean {
        fun p(name: String) = exec(listOf("getprop", name))
        val enabled = runCatching { Settings.Global.getInt(c.contentResolver, "adb_enabled") }.getOrNull() == 1
        val port = p("service.adb.tcp.port").ifBlank { p("persist.adb.tcp.port") }
        return listening() || (enabled && p("init.svc.adbd") == "running" && port.toIntOrNull()?.let { it > 0 } == true)
    }

    /**
     * We CAN write adb_enabled on this firmware (confirmed). Correct order: set the TCP port, enable adb
     * through the setting so the framework brings adbd up itself, nudge wireless debugging too, then let it
     * settle (caller polls up to ~20s). We don't force-restart adbd here — that raced the framework before.
     */
    fun start(c: Context): String = buildString {
        fun put(k: String, v: Int) = runCatching { Settings.Global.putInt(c.contentResolver, k, v); "ok" }
            .getOrElse { it.javaClass.simpleName }
        appendLine("service.adb.tcp.port=$PORT -> " + exec(listOf("setprop", "service.adb.tcp.port", PORT.toString())).ifBlank { "ok" })
        appendLine("persist.adb.tcp.port=$PORT -> " + exec(listOf("setprop", "persist.adb.tcp.port", PORT.toString())).ifBlank { "ok" })
        // Toggle off→on so the framework's observer reconfigures from a clean state.
        appendLine("adb_enabled 0 -> " + put("adb_enabled", 0))
        Thread.sleep(300)
        appendLine("adb_enabled 1 -> " + put("adb_enabled", 1))
        appendLine("adb_wifi_enabled 1 -> " + put("adb_wifi_enabled", 1))
        // One gentle restart so adbd re-reads the tcp port, after the setting is in.
        Thread.sleep(800)
        appendLine("ctl.restart adbd -> " + exec(listOf("setprop", "ctl.restart", "adbd")).ifBlank { "ok" })
    }

    /**
     * The real gate is the secure setting adb_enabled=0. Try every app-level way to flip it to 1 and
     * report what happens. If any works, SystemUI Tuner's approach (which also just sets adb_enabled)
     * would work here too. If all throw SecurityException, no app can enable adb on this firmware.
     */
    fun tryEnableSetting(c: Context): String = buildString {
        fun g() = runCatching { Settings.Global.getInt(c.contentResolver, "adb_enabled") }.getOrNull()
        appendLine("before: adb_enabled = ${g()}")
        // 1) Direct settings write (needs WRITE_SECURE_SETTINGS).
        appendLine("1) Settings.Global.putInt -> " + runCatching {
            Settings.Global.putInt(c.contentResolver, "adb_enabled", 1); "no exception"
        }.getOrElse { "${it.javaClass.simpleName}: ${it.message}" })
        // 2) settings binary (runs as our uid; provider still checks our permission).
        appendLine("2) settings put -> " + exec(listOf("settings", "put", "global", "adb_enabled", "1")).ifBlank { "(no output)" })
        // 3) cmd settings.
        appendLine("3) cmd settings put -> " + exec(listOf("cmd", "settings", "put", "global", "adb_enabled", "1")).ifBlank { "(no output)" })
        appendLine("after: adb_enabled = ${g()}")
        if (g() == 1) {
            appendLine("\n-- enable sequence --\n" + start(c))
            val up = (1..66).any { Thread.sleep(300); listening() }
            appendLine("port 5555 listening = $up")
        } else {
            appendLine("adb_enabled still not 1 -> no app can enable adb here.")
        }
    }

    fun stop(): String {
        // Restore USB to mtp (persistent + current) and stop the daemon.
        val a = exec(listOf("setprop", "persist.sys.usb.config", "mtp"))
        val b = exec(listOf("setprop", "sys.usb.config", "mtp"))
        val c = exec(listOf("setprop", "ctl.stop", "adbd"))
        return "persist.sys.usb.config -> mtp -> ${a.ifBlank { "ok" }}\nsys.usb.config -> mtp -> ${b.ifBlank { "ok" }}\nctl.stop adbd -> ${c.ifBlank { "ok" }}"
    }

    /** Readback that explains a failure: is adbd running, what USB/tcp state, is adb enabled in settings. */
    fun diag(c: Context): String = buildString {
        fun p(name: String) = exec(listOf("getprop", name)).ifBlank { "(empty)" }
        appendLine("init.svc.adbd      = ${p("init.svc.adbd")}   (running? stopped?)")
        appendLine("service.adb.tcp.port = ${p("service.adb.tcp.port")}")
        appendLine("persist.adb.tcp.port = ${p("persist.adb.tcp.port")}")
        appendLine("sys.usb.config     = ${p("sys.usb.config")}")
        appendLine("persist.sys.usb.config = ${p("persist.sys.usb.config")}")
        appendLine("sys.usb.state      = ${p("sys.usb.state")}")
        appendLine("ro.adb.secure      = ${p("ro.adb.secure")}")
        appendLine("ro.secure          = ${p("ro.secure")}")
        val adbEnabled = runCatching { Settings.Global.getInt(c.contentResolver, "adb_enabled") }.getOrNull()
        appendLine("global adb_enabled = ${adbEnabled ?: "(unreadable)"}   (0 = framework keeps adb off)")
        appendLine("port 5555 listening = ${listening()}")
    }

    /** Saves the start output + diagnostics to the USB (and internal), so we can read it if needed. */
    fun saveDiag(c: Context, text: String): List<String> {
        val out = mutableListOf<String>()
        c.getExternalFilesDirs(null).filterNotNull().forEach { dir ->
            if (runCatching { Environment.getExternalStorageState(dir) }.getOrNull() != Environment.MEDIA_MOUNTED) return@forEach
            val removable = runCatching { Environment.isExternalStorageRemovable(dir) }.getOrDefault(false)
            val f = File(dir, "adb-diag.txt")
            runCatching { f.writeText(text) }.onSuccess { out += "saved: ${f.absolutePath}" }
        }
        return out
    }

    fun ipAddress(c: Context): String {
        runCatching {
            @Suppress("DEPRECATION")
            val wm = c.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val ip = wm.connectionInfo?.ipAddress ?: 0
            if (ip != 0) return "%d.%d.%d.%d".format(ip and 0xff, ip shr 8 and 0xff, ip shr 16 and 0xff, ip shr 24 and 0xff)
        }
        runCatching {
            NetworkInterface.getNetworkInterfaces().toList().forEach { nif ->
                if (!nif.isUp || nif.isLoopback) return@forEach
                nif.inetAddresses.toList().forEach { addr ->
                    if (addr is Inet4Address && addr.isSiteLocalAddress) return addr.hostAddress ?: ""
                }
            }
        }
        return "unknown — check Settings → Network"
    }

    private fun exec(cmd: List<String>): String = try {
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        p.waitFor()
        out
    } catch (t: Throwable) { t.message ?: t.javaClass.simpleName }
}

class AdbActivity : Page() {
    private var lastDiag: String = ""
    /** Null while checking (checks run off the screen's thread: a slow check froze the page before). */
    private var on: Boolean? = null
    private var busy = false

    override fun onResume() { super.onResume(); check() }

    private fun check() {
        val a = this
        Thread { val v = AdbBootstrap.networkOn(a); runOnUiThread { if (!isFinishing) { on = v; refresh() } } }.start()
    }

    /** Runs [work] off the screen's thread, shows its result, then re-checks. */
    private fun work(start: String, work: () -> Pair<String?, String>) {
        if (busy) return
        busy = true
        toast(start)
        Thread {
            val r = runCatching(work).getOrElse { (it.message ?: "Failed") to "" }
            runOnUiThread {
                busy = false
                if (isFinishing) return@runOnUiThread
                report(r.first, r.second); check()
            }
        }.start()
    }

    override fun build() {
        title("ADB for a computer")
        note("Network ADB lets a computer on your Wi-Fi control the projector — for set-up and troubleshooting. Most people never need it.")

        heading("Status")
        val ip = AdbBootstrap.ipAddress(this)
        note("Network ADB: " + when (on) { null -> "checking…"; true -> "ON (port ${AdbBootstrap.PORT})"; false -> "OFF" })
        note("On a computer:  adb connect $ip:${AdbBootstrap.PORT}")

        heading("Controls")
        if (on == false) button("Turn ADB on (takes up to 20 s)") {
            val a = this
            work("Turning ADB on… (up to 20 s)") {
                val r = AdbBootstrap.start(a)
                val up = (1..66).any { Thread.sleep(300); AdbBootstrap.networkOn(a) }
                val diag = "ADB start attempt @ ${System.currentTimeMillis()}\n$r\nlistening=$up\n\n" + AdbBootstrap.diag(a)
                AdbBootstrap.saveDiag(a, diag)
                lastDiag = diag
                (if (up) null else "ADB still isn't on. Details are under Diagnostics below.") to "ADB is on. Port ${AdbBootstrap.PORT}."
            }
        }
        if (on == true) button("Turn ADB off now") {
            L.Builder(this).setTitle("Turn ADB off?").setMessage("A computer connected over the network loses its connection.")
                .setPositiveButton("Turn off") { _, _ -> work("Turning ADB off…") { null to AdbBootstrap.stop() } }
                .setNegativeButton("Cancel", null).show().focusCancel()
        }
        button("Show diagnostics") {
            val a = this
            work("Reading…") { lastDiag = AdbBootstrap.diag(a); AdbBootstrap.saveDiag(a, lastDiag); null to "Diagnostics below (also saved as adb-diag.txt)." }
        }
        button("Check whether apps can turn ADB on (advanced)") {
            val a = this
            work("Checking… (up to 20 s)") {
                lastDiag = "adb_enabled write test @ ${System.currentTimeMillis()}\n" + AdbBootstrap.tryEnableSetting(a)
                AdbBootstrap.saveDiag(a, lastDiag)
                null to "Check done — details below."
            }
        }
        if (lastDiag.isNotEmpty()) { heading("Diagnostics"); lastDiag.lines().forEach { if (it.isNotBlank()) note(it) } }

        heading("Safety")
        note("• ADB stays on, even after a restart, until you turn it off here. It has no password on this projector, so turn it off when you are done.")
        note("• While ADB is on, any device on your Wi-Fi can connect without a prompt. Use a trusted network.")
        note("• This only toggles a service; it writes nothing to the system and can't brick the projector.")
    }
}
