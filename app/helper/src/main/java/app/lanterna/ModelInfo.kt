package app.lanterna

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.InputDevice
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * "Help support your model": collects, on the projector itself, what's needed to support another XGIMI model, and
 * saves it as one zip (internal storage, USB stick, and downloadable from the phone remote). Read-only: it changes
 * nothing. Three parts, each optional:
 *  - projector details (system properties, apps, XGIMI screens, inputs, key layouts) via local ADB if it's available;
 *  - remote buttons: every key the remote sends, recorded by the key service while the page is open;
 *  - XGIMI settings pages: the text and a screenshot of each page you open, captured as you move around.
 * Serial numbers, MAC/IP addresses, network and device names are left out; in screenshots they're covered by [PageMask].
 */
object ModelInfo {
    private val main = Handler(Looper.getMainLooper())
    private fun now() = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())

    fun dir(c: Context) = File(c.getExternalFilesDir(null) ?: c.filesDir, "model-info/current").apply { mkdirs() }
    fun reset(c: Context) { File(dir(c).parentFile, "current").deleteRecursively(); keys.clear(); pages = 0; shots.clear(); dir(c) }

    // ---------------------------------------------------------------- privacy

    /** Lines that identify one particular projector or its owner's network. */
    private val PRIVATE = Regex("serial|serialno|mac|addr|bssid|ssid|ipaddr|\\.ip\\]|hostname|uuid|imei|meid|iccid|device_?id|android_id|" +
        "wifi.*(name|interface)|bt\\.name|bluetooth.*name|dhcp|net\\.dns|gsm\\.|ril\\.|wlan|ethaddr|cpuid|hw_id|chipid|" +
        "^device_name|^bluetooth_name|lock_screen_owner_info|account", RegexOption.IGNORE_CASE)
    private val MAC = Regex("([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}")
    private val IP = Regex("(?<![0-9.])(10|172|192|100)\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}(?![0-9.])")
    fun clean(s: String, dropLines: Boolean = true): String =
        (if (dropLines) s.lineSequence().filterNot { PRIVATE.containsMatchIn(it) }.joinToString("\n") else s)
            .replace(MAC, "xx:xx:xx:xx:xx:xx").replace(IP, "x.x.x.x")

    /** Window text of a captured page: MAC/IP as before, plus serial-like codes and quoted names. */
    private fun cleanText(s: String) = clean(s, false)
        .replace(Regex("\\b(?=[A-Z0-9]*\\d)(?=[A-Z0-9]*[A-Z])[A-Z0-9]{9,}\\b"), "[hidden]")
        .replace(Regex("[“\"「『][^”\"」』\\n]{1,60}[”\"」』]"), "“[hidden]”")

    // ---------------------------------------------------------------- 1 · projector details

    fun hasDetails(c: Context) = File(dir(c), "props.txt").exists() || File(dir(c), "device-report.txt").exists()

    /** Blocking; run off the main thread. Returns a short result line. */
    fun collectDetails(c: Context, progress: (String) -> Unit): String {
        val d = dir(c)
        progress("Reading the basics…")
        runCatching { File(d, "device-report.txt").writeText(DeviceReport.build(c)) }
        progress("Starting ADB inside the projector…")
        val wasOn = try { LocalAdb.ensureOn(c) } catch (t: Throwable) {
            return "Basics saved. Full details need ADB, which didn't start here (${t.message}). That's fine, the basics still help."
        }
        fun sh(cmd: String, ms: Int = 30_000) = runCatching { LocalAdb.exec(cmd, ms) }.getOrElse { "(failed: ${it.message})" }
        fun save(name: String, cmd: String, drop: Boolean = true) { progress(name); File(d, name).writeText(clean(sh(cmd), drop) + "\n") }
        try {
            save("props.txt", "getprop")
            save("packages-system.txt", "pm list packages -s -f")
            save("packages-user.txt", "pm list packages -3")
            save("home.txt", "cmd package resolve-activity --brief -c android.intent.category.HOME -a android.intent.action.MAIN")
            progress("XGIMI screens…")
            val pkgs = sh("pm list packages").lines().map { it.removePrefix("package:").trim() }
                .filter { Regex("xgimi|settings|tvinput|hdmi|source|keystone|projector|voice|assistant", RegexOption.IGNORE_CASE).containsMatchIn(it) && Setup.safePkg(it) }
            File(d, "xgimi-activities.txt").writeText(buildString {
                pkgs.sorted().forEach { p ->
                    append("== ").append(p).append('\n')
                    sh("dumpsys package $p").lines().map { it.trim() }
                        .filter { it.contains(" $p/") || it.startsWith("Action: \"") || it.startsWith("Category: \"") }
                        .distinct().forEach { append(it).append('\n') }
                }
            })
            save("input-devices.txt", "getevent -lp")
            val input = sh("dumpsys input")
            File(d, "input-layouts.txt").writeText(clean(input.lines().filter { Regex("Identifier|KeyLayoutFile|KeyCharacterMapFile|Name:").containsMatchIn(it) }.joinToString("\n"), false))
            File(d, "keylayouts").mkdirs()
            Regex("KeyLayoutFile: (\\S+)").findAll(input).map { it.groupValues[1] }.distinct()
                .filter { Regex("^/[A-Za-z0-9_./-]+\\.kl$").matches(it) }
                .forEach { kl -> File(d, "keylayouts/" + kl.substringAfterLast('/')).writeText(sh("cat $kl")) }
            save("tv-inputs.txt", "dumpsys tv_input")
            File(d, "display.txt").writeText(clean(sh("dumpsys display").lines().filter { Regex("mode|DisplayDeviceInfo|refresh|hdr", RegexOption.IGNORE_CASE).containsMatchIn(it) }.take(200).joinToString("\n")))
            save("settings-global.txt", "settings list global")
            save("settings-system.txt", "settings list system")
        } finally {
            if (!wasOn && !Store.prefs(c).getBoolean(Setup.KEEP_ADB, false)) runCatching { AdbState.disable(c) }
        }
        return "Projector details saved."
    }

    // ---------------------------------------------------------------- 2 · remote buttons

    @Volatile var recordingKeys = false
        private set
    val keys: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
    private var backDown = 0L
    private val stopKeys = Runnable { stopKeys() }
    /** Back held for 3 s ends recording. Timed from the press itself: some remotes (RS30 Pro) send no repeats while held. */
    private val backHeld = Runnable { if (recordingKeys) { stopKeys(); changed?.invoke() } }

    fun startKeys(c: Context) {
        keys.clear(); File(dir(c), "remote-presses.txt").writeText("# time key code scan action repeat device source\n")
        recordingKeys = true; main.removeCallbacks(stopKeys); main.postDelayed(stopKeys, 180_000)
    }
    fun stopKeys() { recordingKeys = false; main.removeCallbacks(stopKeys); main.removeCallbacks(backHeld) }

    /** The page isn't on screen (changed is set only while it's resumed). */
    private fun pageHidden() = changed == null

    /** Another app's window has focus, e.g. a screen the projector opened for a button before Lanterna saw it. */
    private fun otherWindowInFront(c: Context): Boolean = (c as? AccessibilityService)?.let { svc ->
        runCatching { svc.rootInActiveWindow?.packageName?.toString() }.getOrNull()?.let { it != svc.packageName }
    } ?: false

    /** Called first by the key service (or the page itself if the service is off). True = the key was recorded. */
    fun onKey(c: Context, e: KeyEvent): Boolean {
        if (!recordingKeys) return false
        val dev = InputDevice.getDevice(e.deviceId)
        val name = KeyEvent.keyCodeToString(e.keyCode)
        runCatching {
            File(dir(c), "remote-presses.txt").appendText("${now()} $name code=${e.keyCode} scan=${e.scanCode} " +
                "${if (e.action == KeyEvent.ACTION_DOWN) "down" else "up"} repeat=${e.repeatCount} " +
                "device=\"${dev?.name ?: "?"}\" vendor=${dev?.vendorId ?: 0} product=${dev?.productId ?: 0} source=0x${Integer.toHexString(e.source)}\n")
        }
        if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) keys += "${name.removePrefix("KEYCODE_")} · scan ${e.scanCode}"
        if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 1) keys += "   (held)"
        if (e.action == KeyEvent.ACTION_UP && e.eventTime - e.downTime >= 1500 && e.keyCode != KeyEvent.KEYCODE_BACK) keys += "   (held)"
        // Hold Back for 3 seconds to finish: a timer from the press (works with or without key repeats).
        if (e.keyCode == KeyEvent.KEYCODE_BACK) {
            if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) { backDown = e.eventTime; main.removeCallbacks(backHeld); main.postDelayed(backHeld, 3000) }
            else if (e.action == KeyEvent.ACTION_DOWN && e.eventTime - backDown > 3000) backHeld.run()
            else if (e.action == KeyEvent.ACTION_UP) main.removeCallbacks(backHeld)
        }
        // Some buttons are handled by the projector before Lanterna sees them and open their own screen. Note it,
        // let Back reach that screen so it can close, and bring this page back if it was covered.
        if (e.action == KeyEvent.ACTION_UP && e.keyCode != KeyEvent.KEYCODE_BACK) main.postDelayed({
            if (!recordingKeys) return@postDelayed
            val covered = pageHidden() || otherWindowInFront(c)
            if (covered) {
                keys += "   (opened another screen)"
                runCatching { File(dir(c), "remote-presses.txt").appendText("${now()} ^ $name opened another screen\n") }
            }
            if (pageHidden()) runCatching {
                c.startActivity(Intent(c, ModelInfoActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            }
        }, 1500)
        if (e.keyCode == KeyEvent.KEYCODE_BACK && otherWindowInFront(c)) return false
        return true
    }

    // ---------------------------------------------------------------- 3 · settings pages

    @Volatile private var captureUntil = 0L
    private var captureStart = 0L
    @Volatile private var pageCount = -1
    /** Pages saved so far (read from the folder after a restart). */
    var pages: Int
        get() = pageCount.takeIf { it >= 0 } ?: 0
        private set(v) { pageCount = v }
    fun load(c: Context) {
        if (pageCount < 0) pageCount = File(dir(c), "pages").listFiles { f -> f.name.endsWith(".jpg") }?.size ?: 0
        if (keys.isEmpty()) runCatching {
            File(dir(c), "remote-presses.txt").readLines().filter { it.contains(" down repeat=0 ") }
                .forEach { l -> keys += l.substringAfter(' ').substringBefore(' ').removePrefix("KEYCODE_") + " · scan " + l.substringAfter("scan=").substringBefore(' ') }
        }
    }
    private var lastWindow = ""
    private const val MAX_PAGES = 60
    fun capturing() = SystemClock.elapsedRealtime() < captureUntil

    fun startPages(c: Context): String? {
        load(c)
        captureStart = SystemClock.elapsedRealtime(); captureUntil = captureStart + 10 * 60_000
        File(dir(c), "pages").mkdirs()
        LiveEnglish.pause(true)   // the English overlay would cover the Chinese text we want to record
        if (XgimiSettings.openMain(c) == null) return null
        return runCatching { c.startActivity(Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); null }
            .getOrElse { "Open your projector's settings with the remote." }
    }
    fun stopPages() { if (captureUntil != 0L) { captureUntil = 0L; LiveEnglish.pause(false); changed?.invoke() } }
    /** Set by the page while it's open, so it can show progress. Called on the main thread. */
    @Volatile var changed: (() -> Unit)? = null

    /** From the key service: a window appeared/changed. */
    fun onWindow(svc: AccessibilityService, pkg: String?, cls: String?) {
        if (!capturing()) return
        if (pkg != null && cls != null && pkg != svc.packageName) lastWindow = "$pkg/$cls"
        schedule(svc)
    }
    /** From the key service: a key moved something on screen. */
    fun onKeyMoved(svc: AccessibilityService) { if (capturing()) schedule(svc) }

    private var pending: Runnable? = null
    private fun schedule(svc: AccessibilityService) {
        pending?.let { main.removeCallbacks(it) }
        pending = Runnable { capture(svc) }.also { main.postDelayed(it, 1400) }
    }

    private fun capture(svc: AccessibilityService) {
        if (!capturing() || pages >= MAX_PAGES) return
        val wins = runCatching { svc.windows }.getOrDefault(emptyList())
        val roots = wins.mapNotNull { w -> runCatching { w.root }.getOrNull() }.filter { it.packageName?.toString() != svc.packageName }
        // Only Lanterna (and the status bar) on screen: the user left XGIMI's settings, so they're done. Show the results.
        if (roots.none { it.packageName?.toString() !in setOf("com.android.systemui", "com.xgimi.systemui") }) {
            if (SystemClock.elapsedRealtime() - captureStart > 4000) {
                stopPages()
                runCatching { svc.startActivity(Intent(svc, ModelInfoActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)) }
            }
            return
        }
        val text = buildString {
            roots.forEach { r -> append("## window ").append(r.packageName).append('\n'); dump(r, 0, this) }
        }
        // XGIMI draws most of its text itself (accessibility often sees none), so pages are told apart by picture.
        shot(svc) { bmp ->
            if (bmp == null || !capturing() || pages >= MAX_PAGES) { bmp?.recycle(); return@shot }
            val sig = fingerprint(bmp)
            if (shots.any { diff(it, sig) < 6 }) { bmp.recycle(); return@shot }
            shots += sig
            val window = lastWindow
            // Private details (serial, MACs, device and phone names, networks, region) are covered before saving.
            PageMask.cover(svc, bmp, window) { res ->
                if (!capturing() || pages >= MAX_PAGES) { res.picture?.takeIf { it !== bmp }?.recycle(); bmp.recycle(); return@cover }
                val n = ++pages
                val base = File(dir(svc), "pages/%02d".format(n))
                res.picture?.let { pic -> runCatching { File(base.path + ".jpg").outputStream().use { pic.compress(Bitmap.CompressFormat.JPEG, 88, it) } } }
                runCatching { File(base.path + "-text.txt").writeText("screen: $window\nprivacy: ${res.note}\n" +
                    cleanText(text).let { t -> if (res.picture == null || res.note.contains("device/network")) t.replace(Regex("(text|desc)=\"[^\"]*\""), "$1=\"[hidden]\"") else t }) }
                res.picture?.takeIf { it !== bmp }?.recycle(); bmp.recycle()
                L.toast(svc, if (res.picture != null) "Lanterna saved page $n" else "Lanterna saved page $n (text only)", Toast.LENGTH_SHORT).show()
                changed?.invoke()
            }
        }
    }

    private val shots = mutableListOf<IntArray>()
    /** 48×27 grey thumbnail. */
    private fun fingerprint(b: Bitmap): IntArray {
        val t = Bitmap.createScaledBitmap(b, 48, 27, true)
        val px = IntArray(48 * 27); t.getPixels(px, 0, 48, 0, 0, 48, 27); if (t != b) t.recycle()
        return IntArray(px.size) { (android.graphics.Color.red(px[it]) * 3 + android.graphics.Color.green(px[it]) * 6 + android.graphics.Color.blue(px[it])) / 10 }
    }
    /** Average difference per cell, 0–255. */
    private fun diff(a: IntArray, b: IntArray): Int { var s = 0L; for (i in a.indices) s += kotlin.math.abs(a[i] - b[i]); return (s / a.size).toInt() }

    private fun dump(n: AccessibilityNodeInfo, depth: Int, sb: StringBuilder) {
        if (depth > 40) return
        val b = Rect(); n.getBoundsInScreen(b)
        sb.append("  ".repeat(depth)).append(n.className?.toString()?.substringAfterLast('.') ?: "?")
        n.viewIdResourceName?.let { sb.append(" id=").append(it.substringAfter(":id/")) }
        n.text?.takeIf { it.isNotBlank() && !n.isPassword }?.let { sb.append(" text=\"").append(it.toString().replace("\n", " ")).append('"') }
        n.contentDescription?.takeIf { it.isNotBlank() }?.let { sb.append(" desc=\"").append(it.toString().replace("\n", " ")).append('"') }
        if (n.isFocused) sb.append(" focused"); if (n.isSelected) sb.append(" selected"); if (n.isCheckable) sb.append(if (n.isChecked) " on" else " off")
        sb.append(" [").append(b.left).append(',').append(b.top).append(' ').append(b.right).append(',').append(b.bottom).append("]\n")
        for (i in 0 until n.childCount) n.getChild(i)?.let { dump(it, depth + 1, sb) }
    }

    private fun shot(svc: AccessibilityService, got: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < 30) return got(null)
        try {
            svc.takeScreenshot(Display.DEFAULT_DISPLAY, svc.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                    val hw = Bitmap.wrapHardwareBuffer(r.hardwareBuffer, r.colorSpace)
                    val bmp = hw?.copy(Bitmap.Config.ARGB_8888, false); r.hardwareBuffer.close(); hw?.recycle(); got(bmp)
                }
                override fun onFailure(code: Int) {
                    if (code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) main.postDelayed({ shot(svc, got) }, 400) else got(null)
                }
            })
        } catch (t: Throwable) { got(null) }
    }

    // ---------------------------------------------------------------- save

    private fun model(): String = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, "ro.xgimi.modelname") as String
    }.getOrDefault("").ifEmpty { Build.MODEL }.replace(Regex("[^A-Za-z0-9._-]"), "_")

    fun latest(c: Context): File? = File(c.getExternalFilesDir(null) ?: c.filesDir, "model-info")
        .listFiles { f -> f.name.endsWith(".zip") }?.maxByOrNull { it.lastModified() }

    /** Zips everything collected and copies it to internal storage (Download) and any USB stick. Blocking. */
    fun save(c: Context): List<String> {
        val d = dir(c)
        File(d, "README.txt").writeText(
            "Lanterna model info\nModel: ${model()}\nAndroid: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})\n" +
                "Lanterna: ${runCatching { c.packageManager.getPackageInfo(c.packageName, 0).versionName }.getOrDefault("?")}\n" +
                "Remote buttons recorded: ${keys.count { !it.startsWith(" ") }}\nSettings pages: $pages\n\n" +
                "Attach this zip to a New model issue: ${Project.SOURCE_URL}/issues/new?template=new-model.yml\n")
        val name = "lanterna-model-${model()}-${SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())}.zip"
        val zip = File(d.parentFile, name)
        d.parentFile?.listFiles { f -> f.name.endsWith(".zip") }?.forEach { it.delete() }
        ZipOutputStream(zip.outputStream().buffered()).use { z ->
            d.walkTopDown().filter { it.isFile }.forEach { f ->
                z.putNextEntry(ZipEntry(name.removeSuffix(".zip") + "/" + f.relativeTo(d).path)); f.inputStream().use { it.copyTo(z) }; z.closeEntry()
            }
        }
        val out = mutableListOf<String>()
        // USB sticks: this app's own folder on each removable volume needs no permission.
        c.getExternalFilesDirs(null).filterNotNull().drop(1).forEach { usb ->
            runCatching { zip.copyTo(File(usb, name), overwrite = true) }.onSuccess { out += "USB stick: ${it.absolutePath}" }
        }
        // Internal storage → Download, where XGIMI's File Manager can see it (needs ADB's shell to write there).
        runCatching {
            val wasOn = LocalAdb.ensureOn(c)
            LocalAdb.exec("cp '${zip.absolutePath}' /sdcard/Download/ && echo ok").let { if (it.trim().endsWith("ok")) out += "Internal storage: Download/$name" }
            if (!wasOn && !Store.prefs(c).getBoolean(Setup.KEEP_ADB, false)) AdbState.disable(c)
        }
        out += "Lanterna's folder: ${zip.absolutePath}"
        return out
    }
}
