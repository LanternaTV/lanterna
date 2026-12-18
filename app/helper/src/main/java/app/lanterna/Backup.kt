package app.lanterna

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Backup of every Lanterna setting (one SharedPreferences file "lanterna"): API keys, Trakt sign-in, button
 * mappings, Home layout, pins, phone-remote pairings, timers. Saved to Download/Lanterna/ (survives uninstalling
 * Lanterna) and to the app folder (Android/data/app.lanterna/files/lanterna-backup.json, used by Restore).
 * The phone remote can also download and restore it. The file holds your API keys, so keep it private.
 */
object Backup {
    private const val NAME = "lanterna-backup.json"

    /** Never exported: phone pairings (a copy of the file would control the projector) and internal ADB state. */
    private val NEVER_EXPORT = setOf("phone_remote_tokens", "adb_switched_on_by_lanterna")
    /** Never restored: could switch on network ADB, reach a shell command, re-add phone pairings, or redirect voice. */
    private val NEVER_RESTORE = NEVER_EXPORT + setOf(Setup.KEEP_ADB, Setup.ENGLISH_DONE_KEY, "voice_cloud_base")
    /** API keys, client secrets and sign-in tokens. */
    private val SECRETS = setOf("disc_tmdb", "disc_trakt_id", "disc_trakt_secret", "disc_trakt_token", "disc_trakt_refresh",
        "voice_cloud_key", "yt_client_id", "yt_client_secret", "yt_tv_id", "yt_tv_secret", "yt_a_token", "yt_a_refresh", "yt_b_token", "yt_b_refresh")

    /**
     * [secrets] = include API keys and sign-ins. True only for the file saved on the projector itself; the phone
     * remote's download (plain HTTP over Wi-Fi) leaves them out.
     */
    fun export(c: Context, secrets: Boolean = true): JSONObject {
        val prefs = JSONObject()
        Store.prefs(c).all.forEach { (k, v) ->
            if (k in NEVER_EXPORT || (!secrets && k in SECRETS)) return@forEach
            val e = when (v) {
                is String -> JSONObject().put("t", "s").put("v", v)
                is Boolean -> JSONObject().put("t", "b").put("v", v)
                is Int -> JSONObject().put("t", "i").put("v", v)
                is Long -> JSONObject().put("t", "l").put("v", v)
                is Float -> JSONObject().put("t", "f").put("v", v.toDouble())
                is Set<*> -> JSONObject().put("t", "ss").put("v", JSONArray(v.map { it.toString() }))
                else -> null
            }
            if (e != null) prefs.put(k, e)
        }
        val ver = runCatching { c.packageManager.getPackageInfo(c.packageName, 0).versionName }.getOrDefault("")
        return JSONObject().put("app", "Lanterna").put("version", ver).put("created", System.currentTimeMillis()).put("prefs", prefs)
    }

    /** Writes the backup to Download/Lanterna/ and the app folder. Returns where it went. */
    fun save(c: Context): String {
        val text = export(c).toString(2)
        File(c.getExternalFilesDir(null), NAME).writeText(text)
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.ENGLISH).format(java.util.Date())
        val shown = "Download/Lanterna/lanterna-backup-$stamp.json"
        runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                val v = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, "lanterna-backup-$stamp.json")
                    put(MediaStore.Downloads.MIME_TYPE, "application/json")
                    put(MediaStore.Downloads.RELATIVE_PATH, "Download/Lanterna")
                }
                val uri = c.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: error("no uri")
                c.contentResolver.openOutputStream(uri)!!.use { it.write(text.toByteArray()) }
            }
        }.onFailure { return "Android/data/app.lanterna/files/$NAME" }
        return shown
    }

    /** The last backup in the app folder (also where a computer can `adb push` one), or null. */
    fun local(c: Context): JSONObject? = listOf(NAME).firstNotNullOfOrNull { n -> runCatching { JSONObject(File(c.getExternalFilesDir(null), n).readText()) }.getOrNull() }

    private val SAVED = Regex("^lanterna-backup-[0-9-]+\\.json$")

    /**
     * The backup Restore should offer: the app folder's, else the newest in Download/Lanterna/. Uninstalling
     * deletes the app folder but not Download, and a reinstalled Lanterna can't see the old install's files there,
     * so those are read through the projector's own ADB (the shell user can). Blocking — call off the main thread.
     */
    fun find(c: Context): JSONObject? = local(c) ?: ownDownload(c) ?: runCatching { adbDownload(c) }.getOrNull()

    /** Newest backup this install saved to Download/Lanterna/ (MediaStore only lists our own files). */
    private fun ownDownload(c: Context): JSONObject? = runCatching {
        if (Build.VERSION.SDK_INT < 29) return null
        c.contentResolver.query(MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME),
            "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?", arrayOf("Download/Lanterna%"), "${MediaStore.Downloads.DATE_MODIFIED} DESC")?.use { cur ->
            while (cur.moveToNext()) {
                if (!SAVED.matches(cur.getString(1))) continue
                val uri = android.content.ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cur.getLong(0))
                return c.contentResolver.openInputStream(uri)?.use { JSONObject(it.readBytes().toString(Charsets.UTF_8)) }
            }
        }
        null
    }.getOrNull()

    /** Newest backup in Download/Lanterna/, read as the shell user (base64, so text in any language survives). */
    private fun adbDownload(c: Context): JSONObject? {
        val wasOn = LocalAdb.ensureOn(c)
        try {
            val dir = "/sdcard/Download/Lanterna"
            val name = LocalAdb.exec("ls -t1 $dir 2>/dev/null").lines().map { it.trim() }.firstOrNull { SAVED.matches(it) } ?: return null
            val b64 = LocalAdb.exec("base64 $dir/$name")
            return JSONObject(String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT), Charsets.UTF_8))
        } finally {
            if (!wasOn && !Store.prefs(c).getBoolean(Setup.KEEP_ADB, false)) runCatching { AdbState.disable(c) }
        }
    }

    fun describe(o: JSONObject): String {
        val n = o.optJSONObject("prefs")?.length() ?: 0
        val at = o.optLong("created").takeIf { it > 0 }?.let { java.text.SimpleDateFormat("d MMM yyyy, HH:mm", java.util.Locale.ENGLISH).format(java.util.Date(it)) }
        return "$n settings" + (at?.let { " · $it" } ?: "") + (o.optString("version").ifEmpty { null }?.let { " · v$it" } ?: "")
    }

    /** Restores every setting in [o] (others are left as they are). Returns how many were written. */
    fun restore(c: Context, o: JSONObject): Int {
        val prefs = o.optJSONObject("prefs") ?: throw IllegalArgumentException("Not a Lanterna backup")
        val ed = Store.prefs(c).edit()
        var n = 0
        prefs.keys().forEach { k ->
            if (k in NEVER_RESTORE) return@forEach
            val e = prefs.optJSONObject(k) ?: return@forEach
            // Layout values are JSON inside a string; a broken one would crash Home on every start.
            if (k.startsWith("layout_") && e.optString("t") == "s") {
                val v = e.optString("v").trim()
                if (v.isNotEmpty() && runCatching { if (v.startsWith("[")) JSONArray(v) else JSONObject(v) }.isFailure) return@forEach
            }
            when (e.optString("t")) {
                "s" -> ed.putString(k, e.optString("v"))
                "b" -> ed.putBoolean(k, e.optBoolean("v"))
                "i" -> ed.putInt(k, e.optInt("v"))
                "l" -> ed.putLong(k, e.optLong("v"))
                "f" -> ed.putFloat(k, e.optDouble("v").toFloat())
                "ss" -> { val a = e.optJSONArray("v") ?: JSONArray(); ed.putStringSet(k, (0 until a.length()).map { a.getString(it) }.toSet()) }
                else -> return@forEach
            }
            n++
        }
        ed.commit()
        runCatching { KeyRemapService.instance?.reload() }
        runCatching { Discover.clearCache(c) }
        return n
    }
}

/**
 * Uninstall from Home (hold OK on an app → Uninstall…). Only apps you installed yourself: XGIMI's built-in
 * (system) apps never get the option, since removing those can break start-up. Asks first; runs `pm uninstall`
 * through the projector's own ADB (TV firmware has no uninstall screen for other apps).
 */
object Uninstall {
    fun allowed(c: Context, pkg: String): Boolean = pkg != c.packageName && runCatching {
        val f = c.packageManager.getApplicationInfo(pkg, 0).flags
        f and android.content.pm.ApplicationInfo.FLAG_SYSTEM == 0 && f and android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP == 0
    }.getOrDefault(false)

    fun confirm(a: android.app.Activity, pkg: String, label: String) {
        L.Builder(a).setTitle("Uninstall $label?")
            .setMessage("Removes the app and its data from the projector. You'd need its APK to install it again.")
            .setPositiveButton("Uninstall") { _, _ ->
                val app = a.applicationContext
                Thread {
                    val msg = runCatching {
                        val wasOn = LocalAdb.ensureOn(app)
                        val out = LocalAdb.exec("pm uninstall $pkg")
                        if (!wasOn && !Store.prefs(app).getBoolean(Setup.KEEP_ADB, false)) runCatching { AdbState.disable(app) }
                        if (out.contains("Success")) "$label uninstalled" else "Couldn't uninstall: ${out.trim().take(80)}"
                    }.getOrElse { "Couldn't uninstall: ${it.message}" }
                    a.runOnUiThread { Ui.toast(app, msg) }
                }.start()
            }.setNegativeButton("Cancel", null).show()
    }
}

/**
 * "Install unknown apps" for other apps, so self-updating apps (SmartTube, Obtainium, …) can install their
 * updates. XGIMI's firmware has no screen for it. Only apps that ask for the permission are listed. Writes the
 * same app-op Android's own setting uses, through the projector's ADB: allow, or back to default (= not allowed).
 */
object InstallPermission {
    private const val PERM = "android.permission.REQUEST_INSTALL_PACKAGES"
    private const val OP = "android:request_install_packages"
    private const val CACHE = "install_ok_"

    fun candidates(c: Context): List<Pair<String, String>> = Apps.list(c).filter { (pkg, _) ->
        runCatching { c.packageManager.getPackageInfo(pkg, android.content.pm.PackageManager.GET_PERMISSIONS).requestedPermissions?.contains(PERM) == true }.getOrDefault(false)
    }

    /** Reading another app's op may need a permission Lanterna lacks; then use what ADB last reported. */
    fun allowed(c: Context, pkg: String): Boolean = runCatching {
        val uid = c.packageManager.getApplicationInfo(pkg, 0).uid
        c.getSystemService(android.app.AppOpsManager::class.java).unsafeCheckOpNoThrow(OP, uid, pkg) == android.app.AppOpsManager.MODE_ALLOWED
    }.getOrElse { Store.prefs(c).getBoolean(CACHE + pkg, false) }

    private fun readAdb(c: Context, pkg: String): Boolean =
        LocalAdb.exec("appops get $pkg REQUEST_INSTALL_PACKAGES").contains(": allow").also { Store.prefs(c).edit().putBoolean(CACHE + pkg, it).apply() }

    /** Blocking — call off the main thread. Returns an error, or null. */
    fun set(c: Context, changes: Map<String, Boolean>): String? {
        if (changes.isEmpty()) return null
        return runCatching {
            val wasOn = LocalAdb.ensureOn(c)
            LocalAdb.exec(changes.entries.joinToString("; ") { (pkg, on) -> "appops set $pkg REQUEST_INSTALL_PACKAGES ${if (on) "allow" else "default"}" })
            val bad = changes.filter { (pkg, on) -> readAdb(c, pkg) != on }.keys
            if (!wasOn && !Store.prefs(c).getBoolean(Setup.KEEP_ADB, false)) runCatching { AdbState.disable(c) }
            if (bad.isEmpty()) null else "Couldn't change: " + bad.joinToString { Discover.label(c, it) }
        }.getOrElse { "Couldn't change it: ${it.message}" }
    }
}
