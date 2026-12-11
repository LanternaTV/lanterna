package app.lanterna

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * "Get apps": a short list of apps that work well with Lanterna, installed straight from each developer's official
 * GitHub releases. Every download is checked three ways before Android's own installer sees it:
 *  1. the SHA-256 GitHub publishes for the file (when it publishes one),
 *  2. the package name inside the APK,
 *  3. the developer's signing certificate, pinned below (taken from the official releases, 2026-12-11).
 * Installing goes through Android's normal installer with its confirmation screen — no ADB.
 */
object AppStore {
    class App(val id: String, val name: String, val what: String, val pkg: String, val repo: String, val asset: Regex, val cert: String)

    val APPS = listOf(
        App("smarttube", "SmartTube", "YouTube without ads, made for TVs", "org.smarttube.stable", "yuliskov/SmartTube",
            Regex("SmartTube_stable_.*_armeabi-v7a\\.apk"), "109735aa24fe85e2e1623ebb3b1ecc4bf4263f4c6374e4411d646bfa2eda482a"),
        App("tizentube", "TizenTube", "YouTube's TV app with ad-blocking and SponsorBlock", "io.gh.reisxd.tizentube.cobalt", "reisxd/TizenTubeCobalt",
            Regex("cobalt-arm\\.apk"), "378ea3935af1b95c32f6ce193f4ff7f420cdc2d7160c8c866d28d6a91042ec9a"),
        App("nuvio", "Nuvio", "Movies and shows; Lanterna's Continue watching opens here", "com.nuvio.tv", "NuvioMedia/NuvioTV",
            Regex("app-full-armeabi-v7a-release\\.apk"), "1cba06fbdf978d0e3f9ad58de6ba3d69e24a948384adde3aed95451e830e5210"),
        App("artemis", "Artemis", "Stream games from your PC (Moonlight-based)", "com.limelight.noir", "ClassicOldSong/moonlight-android",
            Regex("artemis-nonRoot_game-release\\.apk"), "d06f9a5fadeddef3910b1506e7a24d1c628ce42e72ba3660340dbb9f5dea81d6"),
        App("nightjar", "Nightjar", "Game streaming with a console-style library", "com.butterpollo.client", "RamazanKara/nightjar",
            Regex("nightjar-[0-9.]+\\.apk"), "312ed322c7c29d1aec4fae4a3979ebcb557af44d821d7f4746c0968548eb630b"),
        App("leankeyboard", "LeanKeyboard", "An English keyboard that's easy with a remote", "org.liskovsoft.androidtv.rukeyboard", "yuliskov/LeanKeyboard",
            Regex("LeanKeyboard_.*\\.apk"), "955ef7b51f8fb9e4036678471a9edea0bbb3bb9b02753f796d9d6bf19dc2002d"),
        App("localsend", "LocalSend", "Send files from your phone or computer over Wi-Fi", "org.localsend.localsend_app", "localsend/localsend",
            Regex("LocalSend-.*-android-arm32v7\\.apk"), "3220c353a73cfbd0c2f3052471c445324cf452bcba26de1c473a52fe5c44e1d6"),
        App("obtainium", "Obtainium", "Keeps apps like these updated from their official sources", "dev.imranr.obtainium", "ImranR98/Obtainium",
            Regex("app-armeabi-v7a-release\\.apk"), "b353601f6a1d5fd6603ae2f50be80cf301367b86b6ab8b1f66243da96cd57362"),
    )

    class Release(val tag: String, val url: String, val size: Long, val digest: String?)

    private val cache = HashMap<String, Pair<Long, Release?>>()

    /** Latest official release with a matching file, or null. Cached for an hour (GitHub allows 60 lookups/hour). Blocking. */
    fun latest(app: App): Release? {
        synchronized(cache) { cache[app.id]?.let { (at, r) -> if (System.currentTimeMillis() - at < 3_600_000L) return r } }
        val r = runCatching {
            val conn = (URL("https://api.github.com/repos/${app.repo}/releases/latest").openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000; readTimeout = 15_000
                setRequestProperty("Accept", "application/vnd.github+json"); setRequestProperty("User-Agent", "Lanterna")
            }
            try {
                if (conn.responseCode != 200) return@runCatching null
                val j = JSONObject(conn.inputStream.bufferedReader().readText())
                val assets = j.optJSONArray("assets") ?: return@runCatching null
                (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { app.asset.matches(it.optString("name")) }?.let { a ->
                    val url = a.optString("browser_download_url")
                    if (!url.startsWith("https://github.com/${app.repo}/releases/download/")) return@let null // official repo only
                    Release(j.optString("tag_name"), url, a.optLong("size"), a.optString("digest").removePrefix("sha256:").ifEmpty { null })
                }
            } finally { conn.disconnect() }
        }.getOrNull()
        synchronized(cache) { cache[app.id] = System.currentTimeMillis() to r }
        return r
    }

    fun installedVersion(c: Context, pkg: String): String? =
        runCatching { c.packageManager.getPackageInfo(pkg, 0).versionName ?: "" }.getOrNull()

    /** True when [tag] (e.g. "v1.19.0", "32.80s") is a newer version than [installed]. */
    fun newer(tag: String, installed: String): Boolean {
        val a = Regex("\\d+").findAll(tag).map { it.value.toLong() }.toList()
        val b = Regex("\\d+").findAll(installed).map { it.value.toLong() }.toList()
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** Downloads and checks [rel]; returns the verified APK or throws with a message for the user. Blocking. */
    fun download(c: Context, app: App, rel: Release, progress: (Int) -> Unit): File {
        val dir = File(c.cacheDir, "store").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() } // one download at a time; nothing left behind
        val part = File(dir, "${app.id}.part"); val apk = File(dir, "${app.id}.apk")
        val md = MessageDigest.getInstance("SHA-256")
        val conn = (URL(rel.url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = 30_000; instanceFollowRedirects = true; setRequestProperty("User-Agent", "Lanterna")
        }
        try {
            if (conn.responseCode != 200) error("Download failed (${conn.responseCode})")
            if (!conn.url.protocol.equals("https", true)) error("Download wasn't secure")
            val total = rel.size.takeIf { it > 0 } ?: conn.contentLengthLong
            var got = 0L; var last = -1
            conn.inputStream.use { inp -> part.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = inp.read(buf); if (n < 0) break
                    out.write(buf, 0, n); md.update(buf, 0, n); got += n
                    if (total > 0) { val p = (got * 100 / total).toInt(); if (p != last) { last = p; progress(p) } }
                    if (got > 400_000_000L) error("File is unexpectedly large")
                }
            } }
        } finally { conn.disconnect() }
        val sha = md.digest().joinToString("") { "%02x".format(it) }
        if (rel.digest != null && !rel.digest.equals(sha, true)) { part.delete(); error("The download didn't match GitHub's checksum") }
        part.renameTo(apk)
        verify(c, app, apk)?.let { apk.delete(); error(it) }
        return apk
    }

    /** Right package, signed by the right developer. Returns a problem, or null when it's the genuine app. */
    fun verify(c: Context, app: App, apk: File): String? {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        val info = c.packageManager.getPackageArchiveInfo(apk.path, flags) ?: return "That file isn't an app"
        if (info.packageName != app.pkg) return "That file is a different app (${info.packageName})"
        val sigs = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory }
            else @Suppress("DEPRECATION") info.signatures
        val ok = sigs?.any { s -> MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) } == app.cert } == true
        return if (ok) null else "It isn't signed by ${app.name}'s developer, so it wasn't installed"
    }

    fun canInstall(c: Context) = c.packageManager.canRequestPackageInstalls()

    /** Hands the verified APK to Android's installer, which shows its own confirmation screen. */
    fun install(c: Context, apk: File) {
        val pi = c.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("app.apk", 0, apk.length()).use { out -> apk.inputStream().use { it.copyTo(out) }; s.fsync(out) }
            val intent = Intent(c, InstallResultReceiver::class.java).setPackage(c.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            s.commit(PendingIntent.getBroadcast(c, id, intent, flags).intentSender)
        }
    }
}

/** Installer callbacks: shows Android's confirmation screen, then reports the result. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION") val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                runCatching { c.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            PackageInstaller.STATUS_SUCCESS -> { Ui.toast(c, "Installed"); runCatching { File(c.cacheDir, "store").listFiles()?.forEach { it.delete() } } }
            PackageInstaller.STATUS_FAILURE_ABORTED -> Ui.toast(c, "Install cancelled")
            else -> Ui.toast(c, "Couldn't install: " + (i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "unknown error"))
        }
    }
}
