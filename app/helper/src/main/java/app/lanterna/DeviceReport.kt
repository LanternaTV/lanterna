package app.lanterna

import android.content.Context
import android.content.Intent
import android.hardware.input.InputManager
import android.media.MediaCodecList
import android.os.Build
import android.provider.Settings
import android.view.InputDevice
import android.view.accessibility.AccessibilityManager
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Collects everything readable about the projector WITHOUT any special permission and WITHOUT
 * changing anything. Pure reads: Build fields, system properties, packages, decoders, inputs.
 * Output is one plain-text report to attach to a bug report about this device.
 */
object DeviceReport {

    /** Lines that identify one particular projector or the owner's network are left out, so the report can be posted publicly. */
    private val PRIVATE = Regex("serial|serialno|mac|addr|bssid|ssid|ipaddr|\\.ip\\]|hostname|uuid|imei|meid|iccid|device_?id|android_id|wifi.*(name|interface)|bt\\.name|bluetooth.*name|dhcp|net\\.dns|gsm\\.|ril\\.|wlan|ethaddr|cpuid|hw_id|chipid", RegexOption.IGNORE_CASE)

    fun fileName(): String =
        "lanterna-report-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(System.currentTimeMillis()) + ".txt"

    fun build(c: Context): String = buildString {
        val sb = this
        fun h(title: String) { sb.append("\n==== ").append(title).append(" ====\n") }
        fun kv(k: String, v: Any?) { sb.append(k).append(": ").append(v).append('\n') }

        sb.append("Lanterna device report\n")
        kv("report_version", 1)
        kv("generated", SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(System.currentTimeMillis()))
        kv("app_version", runCatching { c.packageManager.getPackageInfo(c.packageName, 0).versionName }.getOrDefault("?"))

        h("Build")
        for ((k, v) in listOf(
            "MANUFACTURER" to Build.MANUFACTURER, "BRAND" to Build.BRAND, "MODEL" to Build.MODEL,
            "DEVICE" to Build.DEVICE, "PRODUCT" to Build.PRODUCT, "BOARD" to Build.BOARD,
            "HARDWARE" to Build.HARDWARE, "DISPLAY" to Build.DISPLAY, "ID" to Build.ID,
            "TYPE" to Build.TYPE, "TAGS" to Build.TAGS, "FINGERPRINT" to Build.FINGERPRINT,
            "SUPPORTED_ABIS" to Build.SUPPORTED_ABIS.joinToString(","),
            "Android release" to Build.VERSION.RELEASE, "SDK_INT" to Build.VERSION.SDK_INT,
            "INCREMENTAL" to Build.VERSION.INCREMENTAL, "SECURITY_PATCH" to Build.VERSION.SECURITY_PATCH,
        )) kv(k, v)

        h("System properties (getprop)")
        sb.append(runReadOnly(listOf("getprop"))?.lineSequence()?.filterNot { PRIVATE.containsMatchIn(it) }?.joinToString("\n") ?: "(could not run getprop)\n")

        h("Security posture (read-only)")
        kv("getenforce (SELinux)", runReadOnly(listOf("getenforce"))?.trim() ?: "(unavailable)")
        kv("ro.adb.secure", prop("ro.adb.secure"))
        kv("ro.xgimi.modelname", prop("ro.xgimi.modelname"))
        kv("ro.xgimi.gmui.version", prop("ro.xgimi.gmui.version"))

        h("Displays & refresh rates")
        try {
            val dm = c.resources.displayMetrics
            kv("density", dm.density); kv("size_px", "${dm.widthPixels}x${dm.heightPixels}"); kv("dpi", dm.densityDpi)
            @Suppress("DEPRECATION") val disp = (c.getSystemService(Context.WINDOW_SERVICE) as android.view.WindowManager).defaultDisplay
            disp.supportedModes.forEach { m -> kv("mode", "${m.physicalWidth}x${m.physicalHeight} @ ${m.refreshRate}Hz") }
        } catch (t: Throwable) { kv("display_error", t.message) }

        h("Video decoders (for streaming: Artemis/Moonlight, etc.)")
        try {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
                .filter { !it.isEncoder }
                .forEach { ci ->
                    val vids = ci.supportedTypes.filter { it.startsWith("video/") }
                    if (vids.isNotEmpty()) kv("decoder", "${ci.name}  [${vids.joinToString(",")}]")
                }
        } catch (t: Throwable) { kv("codec_error", t.message) }

        h("Remote / input devices (to identify which keys we can remap)")
        try {
            val im = c.getSystemService(Context.INPUT_SERVICE) as InputManager
            im.inputDeviceIds.forEach { id ->
                InputDevice.getDevice(id)?.let { d ->
                    kv("input", "${d.name}  id=$id sources=0x${Integer.toHexString(d.sources)} vendor=${d.vendorId} product=${d.productId}")
                }
            }
        } catch (t: Throwable) { kv("input_error", t.message) }

        h("Home launcher now")
        kv("resolves_to", HomeRole.currentHome(c))

        h("XGIMI shortcut candidates — which screens actually exist on THIS device")
        try {
            Shortcuts.all(c).forEach { s -> kv(s.id, if (s.available(c)) "FOUND" else "missing") }
        } catch (t: Throwable) { kv("shortcut_error", t.message) }

        h("Accessibility services installed (confirms the key remapper can run)")
        try {
            val am = c.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
            am.installedAccessibilityServiceList.forEach { kv("a11y", it.id) }
        } catch (t: Throwable) { kv("a11y_error", t.message) }

        h("Readable locale settings")
        kv("default_locale", Locale.getDefault().toLanguageTag())
        for (key in listOf("system_locales")) runCatching {
            kv("system.$key", Settings.System.getString(c.contentResolver, key))
        }

        h("Installed packages (name | versionName (versionCode) | system? | enabled? | has launcher?)")
        try {
            val pm = c.packageManager
            val launchers = buildSet {
                listOf(Intent.CATEGORY_LAUNCHER, Intent.CATEGORY_LEANBACK_LAUNCHER).forEach { cat ->
                    pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(cat), 0)
                        .forEach { add(it.activityInfo.packageName) }
                }
            }
            pm.getInstalledPackages(0).sortedBy { it.packageName }.forEach { p ->
                val ai = p.applicationInfo
                val isSystem = ai != null && (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                val enabled = ai == null || ai.enabled
                kv(p.packageName, "${p.versionName} (${versionCode(p)}) | ${if (isSystem) "system" else "user"} | " +
                    "${if (enabled) "enabled" else "DISABLED"} | ${if (p.packageName in launchers) "launcher" else "-"}")
            }
        } catch (t: Throwable) { kv("packages_error", t.message) }

        sb.append("\n==== end of report ====\n")
    }

    @Suppress("DEPRECATION")
    private fun versionCode(p: android.content.pm.PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()

    /** Runs a read-only command and returns stdout, or null. Only ever used for getprop/getenforce. */
    private fun runReadOnly(cmd: List<String>): String? = try {
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        out
    } catch (t: Throwable) { null }

    private fun prop(name: String): String = try {
        @Suppress("PrivateApi")
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
            .invoke(null, name) as? String ?: ""
    } catch (t: Throwable) { "" }
}
