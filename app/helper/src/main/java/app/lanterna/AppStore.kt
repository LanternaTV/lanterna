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

    /** [source]: "GitHub", or the mirror it came from (the file is still checked for the developer's signature). */
    class Release(val tag: String, val url: String, val size: Long, val digest: String?, val source: String = "GitHub")

    private val cache = HashMap<String, Pair<Long, Release?>>()

    /** Why the last [latest] lookup failed (what went wrong and what to try), or null when it worked. */
    @Volatile var lastProblem: Net.Problem? = null

    /**
     * Latest official release with a matching file, or null. Answers are cached for an hour (GitHub allows 60
     * lookups/hour); a failed lookup isn't, so "Try again" works as soon as the network does. Blocking.
     */
    fun latest(app: App): Release? {
        synchronized(cache) { cache[app.id]?.let { (at, r) -> if (System.currentTimeMillis() - at < 3_600_000L) return r } }
        var failed = false
        val r = runCatching {
            val conn = Net.get("https://api.github.com/repos/${app.repo}/releases/latest", mapOf("Accept" to "application/vnd.github+json"), 10_000, 15_000)
            try {
                if (conn.code != 200) { failed = true; lastProblem = Net.http(conn.code, "api.github.com"); return@runCatching null }
                val j = JSONObject(conn.stream.bufferedReader().readText())
                val assets = j.optJSONArray("assets") ?: return@runCatching null
                (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { app.asset.matches(it.optString("name")) }?.let { a ->
                    val url = a.optString("browser_download_url")
                    if (!url.startsWith("https://github.com/${app.repo}/releases/download/")) return@let null // official repo only
                    Release(j.optString("tag_name"), url, a.optLong("size"), a.optString("digest").removePrefix("sha256:").ifEmpty { null })
                }
            } finally { conn.close() }
        }.getOrElse { failed = true; lastProblem = Net.explain(it, "github.com"); null }
        if (failed) mirror(app)?.let { m -> synchronized(cache) { cache[app.id] = System.currentTimeMillis() to m }; return m }
        if (!failed) { lastProblem = null; synchronized(cache) { cache[app.id] = System.currentTimeMillis() to r } }
        return r
    }

    /**
     * IzzyOnDroid republishes some of these apps with the developer's own signature (F-Droid re-signs, so it can't be
     * used: the signature check would refuse it, and Android couldn't update a GitHub install with it). Today that's
     * Obtainium only; others are tried in case they're added. Blocking.
     */
    private fun mirror(app: App): Release? = runCatching {
        val r = Net.get("https://apt.izzysoft.de/fdroid/api/v1/packages/${app.pkg}", emptyMap(), 10_000, 15_000)
        try {
            if (r.code != 200) return@runCatching null
            val j = JSONObject(r.stream.bufferedReader().readText())
            val vc = j.optString("suggestedVersionCode").takeIf { Regex("^\\d{1,12}$").matches(it) } ?: return@runCatching null
            val name = j.optJSONArray("packages")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) }.firstOrNull { it.optString("versionCode") == vc }?.optString("versionName") } ?: vc
            Release(name, "https://apt.izzysoft.de/fdroid/repo/${app.pkg}_$vc.apk", 0, null, "IzzyOnDroid")
        } finally { r.close() }
    }.getOrNull()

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
        val host = runCatching { URL(rel.url).host }.getOrDefault(rel.source)
        val conn = try { Net.get(rel.url, emptyMap(), 15_000, 30_000) } catch (t: Throwable) { error(Net.explain(t, host).toString()) }
        try {
            if (conn.code != 200) error(Net.http(conn.code, host).toString())
            val total = rel.size.takeIf { it > 0 } ?: conn.length
            var got = 0L; var last = -1
            try { conn.stream.use { inp -> part.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = inp.read(buf); if (n < 0) break
                    out.write(buf, 0, n); md.update(buf, 0, n); got += n
                    if (total > 0) { val p = (got * 100 / total).toInt(); if (p != last) { last = p; progress(p) } }
                    if (got > 400_000_000L) error("File is unexpectedly large")
                }
            } } } catch (e: java.io.IOException) { part.delete(); error(Net.explain(e, host).toString()) }
        } finally { conn.close() }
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
        abiProblem(apk)?.let { return it }
        val sigs = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.let { if (it.hasMultipleSigners()) it.apkContentsSigners else it.signingCertificateHistory }
            else @Suppress("DEPRECATION") info.signatures
        val ok = sigs?.any { s -> MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) } == app.cert } == true
        return if (ok) null else "It isn't signed by ${app.name}'s developer, so it wasn't installed"
    }

    /** An APK with native code only for other processors (e.g. 64-bit only on this 32-bit projector) won't install. */
    private fun abiProblem(apk: File): String? = runCatching {
        val abis = java.util.zip.ZipFile(apk).use { z -> z.entries().asSequence().map { it.name }.filter { it.startsWith("lib/") && it.count { ch -> ch == '/' } >= 2 }
            .map { it.split('/')[1] }.toSet() }
        if (abis.isEmpty() || abis.any { it in Build.SUPPORTED_ABIS }) null
        else "That file is for another kind of processor (${abis.joinToString()}); this projector needs ${Build.SUPPORTED_ABIS.firstOrNull() ?: "?"}"
    }.getOrNull()

    /**
     * Apps from this list found in the Download folder or on a USB stick: copied in, then checked like a download
     * (right app, developer's signature, right processor). Others are ignored. Blocking.
     */
    fun fromStorage(c: Context): List<Pair<App, File>> = Storage.session(c) {
        val dir = File(c.getExternalFilesDir(null) ?: c.filesDir, "incoming").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
        // Only files named like one of these apps (as their releases name them, or containing the app's name or package):
        // copying every APK in Download just to read it would be slow.
        Storage.find(c, listOf("*.apk")).filter { path ->
            val n = path.substringAfterLast('/')
            APPS.any { a -> a.asset.matches(n) || n.contains(a.name, true) || n.contains(a.pkg, true) }
        }.take(20).mapIndexedNotNull { i, path ->
            val f = File(dir, "found-$i.apk")
            if (!Storage.copy(c, path, f)) return@mapIndexedNotNull null
            val pkg = runCatching { c.packageManager.getPackageArchiveInfo(f.path, 0)?.packageName }.getOrNull()
            val app = APPS.firstOrNull { it.pkg == pkg }
            if (app == null || verify(c, app, f) != null) { f.delete(); null } else app to f
        }.distinctBy { it.first.id }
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
