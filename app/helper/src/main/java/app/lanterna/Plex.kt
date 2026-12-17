package app.lanterna

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Plex, free (no Plex Pass, no Trakt): your server's On Deck on Home, titles opened in the Plex app.
 *
 * Sign-in: plex.tv's link code (plex.tv/link, like Trakt). Servers: plex.tv's resource list, each with its own
 * access token and addresses; the first address that answers wins (local, then remote, then relay).
 * Rows: the server's /library/onDeck: started titles → Continue watching, next episodes → Up next, merged with
 * Trakt's and Jellyfin's. Opening: watch.plex.tv title pages (tested with Plex for Android TV 2026.24), which the
 * Plex app opens on the title with Watch Now listing your server; its plex://server/… item links no longer work.
 */
object Plex {
    const val PKG = "com.plexapp.android"
    private const val TOKEN = "px_token"; private const val USER = "px_user"; private const val CID = "px_client"
    private const val SRV = "px_server"; private const val SRV_NAME = "px_server_name"; private const val SRV_TOKEN = "px_server_token"
    private const val SRV_URL = "px_server_url"; private const val SRV_URLS = "px_server_urls"

    private fun p(c: Context) = Store.prefs(c)
    fun on(c: Context) = p(c).getString(TOKEN, "")!!.isNotEmpty() && p(c).getString(SRV, "")!!.isNotEmpty()
    fun signedIn(c: Context) = p(c).getString(TOKEN, "")!!.isNotEmpty()
    fun serverName(c: Context) = p(c).getString(SRV_NAME, "")!!
    fun userName(c: Context) = p(c).getString(USER, "")!!
    fun installed(c: Context) = runCatching { c.packageManager.getPackageInfo(PKG, 0); true }.getOrDefault(false)
    fun signOut(c: Context) { p(c).edit().remove(TOKEN).remove(USER).remove(SRV).remove(SRV_TOKEN).remove(SRV_URL).remove(SRV_URLS).remove(SRV_NAME).apply(); index = null; mem.clear() }

    private fun client(c: Context) = p(c).getString(CID, null) ?: UUID.randomUUID().toString().also { p(c).edit().putString(CID, it).apply() }
    private fun headers(c: Context, token: String?) = buildMap {
        put("Accept", "application/json")
        put("X-Plex-Product", "Lanterna"); put("X-Plex-Client-Identifier", client(c))
        put("X-Plex-Version", runCatching { c.packageManager.getPackageInfo(c.packageName, 0).versionName }.getOrNull() ?: "1")
        put("X-Plex-Platform", "Android"); put("X-Plex-Device", "Projector"); put("X-Plex-Device-Name", "Lanterna")
        if (!token.isNullOrEmpty()) put("X-Plex-Token", token)
    }

    private fun http(url: String, method: String, h: Map<String, String>, timeout: Int = 15000): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method; conn.connectTimeout = minOf(timeout, 6000); conn.readTimeout = timeout
            h.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (method == "POST") { conn.doOutput = true; conn.outputStream.use { } }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText() ?: ""
            return code to text
        } finally { conn.disconnect() }
    }

    // ---- signing in (plex.tv/link)

    /** A link code to enter at plex.tv/link: (pin id, code). Blocking. */
    fun pin(c: Context): Pair<Long, String> {
        val (code, text) = http("https://plex.tv/api/v2/pins?strong=false", "POST", headers(c, null))
        if (code !in 200..299) error("plex.tv said $code")
        return JSONObject(text).let { it.getLong("id") to it.getString("code") }
    }

    /** True once the code was entered at plex.tv/link (account saved, first server chosen). Blocking. */
    fun poll(c: Context, id: Long): Boolean = runCatching {
        val (code, text) = http("https://plex.tv/api/v2/pins/$id", "GET", headers(c, null))
        val tok = if (code in 200..299) JSONObject(text).optString("authToken") else ""
        if (tok.isEmpty() || tok == "null") return false
        p(c).edit().putString(TOKEN, tok).apply()
        runCatching { http("https://plex.tv/api/v2/user", "GET", headers(c, tok)) }.getOrNull()?.takeIf { it.first in 200..299 }?.let {
            val u = JSONObject(it.second); p(c).edit().putString(USER, u.optString("username").ifEmpty { u.optString("title") }).apply()
        }
        servers(c).firstOrNull()?.let { choose(c, it) }
        true
    }.getOrDefault(false)

    data class Server(val id: String, val name: String, val token: String, val urls: List<String>, val owned: Boolean)

    /** Your servers (and ones shared with you), owned first. Blocking. */
    fun servers(c: Context): List<Server> {
        val tok = p(c).getString(TOKEN, "")!!; if (tok.isEmpty()) return emptyList()
        val (code, text) = http("https://plex.tv/api/v2/resources?includeHttps=1&includeRelay=1", "GET", headers(c, tok))
        if (code !in 200..299) return emptyList()
        val arr = JSONArray(text)
        return (0 until arr.length()).map { arr.getJSONObject(it) }.filter { it.optString("provides").contains("server") }.map { o ->
            val cons = o.optJSONArray("connections") ?: JSONArray()
            val list = (0 until cons.length()).map { cons.getJSONObject(it) }
                // Local addresses first, relay last: fastest that works.
                .sortedBy { x -> if (x.optBoolean("relay")) 2 else if (x.optBoolean("local")) 0 else 1 }.map { it.optString("uri") }
            Server(o.optString("clientIdentifier"), o.optString("name"), o.optString("accessToken").ifEmpty { tok }, list, o.optBoolean("owned"))
        }.sortedByDescending { it.owned }
    }

    fun choose(c: Context, s: Server) {
        p(c).edit().putString(SRV, s.id).putString(SRV_NAME, s.name).putString(SRV_TOKEN, s.token)
            .putString(SRV_URLS, s.urls.joinToString("\n")).remove(SRV_URL).apply()
        index = null; mem.clear()
    }

    /** The first of the server's addresses that answers (remembered until it stops answering). Blocking. */
    private fun base(c: Context): String? {
        p(c).getString(SRV_URL, null)?.let { return it }
        val tok = p(c).getString(SRV_TOKEN, "")!!
        val ok = p(c).getString(SRV_URLS, "")!!.split("\n").filter { it.isNotBlank() }.firstOrNull { u ->
            runCatching { http("$u/identity", "GET", headers(c, tok), 4000).first in 200..299 }.getOrDefault(false)
        } ?: return null
        p(c).edit().putString(SRV_URL, ok).apply()
        return ok
    }

    private fun call(c: Context, path: String): String? {
        val b = base(c) ?: return null
        val r = runCatching { http(b + path, "GET", headers(c, p(c).getString(SRV_TOKEN, ""))) }.getOrNull()
        if (r == null) { p(c).edit().remove(SRV_URL).apply(); return null }   // try the other addresses next time
        return if (r.first in 200..299) r.second else null
    }

    // ---- rows

    private val mem = HashMap<String, Pair<Long, List<Discover.Item>>>()
    private fun remembered(key: String, ms: Long, load: () -> List<Discover.Item>): List<Discover.Item> {
        mem[key]?.let { (t, v) -> if (System.currentTimeMillis() - t < ms) return v }
        return load().also { mem[key] = System.currentTimeMillis() to it }
    }

    /** What the last look at the server found, for the Settings row ("On Deck: 2 · 192.168.1.5"). */
    @Volatile var status = ""; private set

    private fun deck(c: Context): List<Discover.Item> = if (!on(c)) emptyList() else remembered("deck", 60_000L) {
        val b = base(c)
        if (b == null) {
            val n = p(c).getString(SRV_URLS, "")!!.split("\n").count { it.isNotBlank() }
            status = "Can't reach the server ($n addresses tried)"; return@remembered emptyList()
        }
        val json = call(c, "/library/onDeck?includeGuids=1")
        if (json == null) { status = "The server didn't answer On Deck"; return@remembered emptyList() }
        val arr = JSONObject(json).optJSONObject("MediaContainer")?.optJSONArray("Metadata") ?: JSONArray()
        val host = Uri.parse(b).host ?: b
        status = "On Deck: ${arr.length()} · $host"
        (0 until arr.length()).map { arr.getJSONObject(it) }.mapNotNull { item(c, it) }
    }
    /** Started and not finished. Blocking. */
    fun resume(c: Context) = deck(c).filter { it.progress > 0 }
    /** The next episode of shows you're watching (not started yet). Blocking. */
    fun nextUp(c: Context) = deck(c).filter { it.progress <= 0 && it.type == "series" }

    private fun guids(o: JSONObject?): Pair<String?, Int?> {
        val g = o?.optJSONArray("Guid") ?: return null to null
        val ids = (0 until g.length()).map { g.getJSONObject(it).optString("id") }
        return ids.firstOrNull { it.startsWith("imdb://") }?.removePrefix("imdb://") to
            ids.firstOrNull { it.startsWith("tmdb://") }?.removePrefix("tmdb://")?.toIntOrNull()
    }

    private fun item(c: Context, o: JSONObject): Discover.Item? {
        val dur = o.optLong("duration"); val off = o.optLong("viewOffset")
        val pct = if (dur > 0 && off > 0) (off * 100 / dur).toInt().coerceIn(1, 99) else 0
        val at = o.optLong("lastViewedAt") * 1000
        val key = o.optString("ratingKey")
        return when (o.optString("type")) {
            "movie" -> {
                val (imdb, tmdb) = guids(o)
                Discover.Item(o.optString("title"), if (pct > 0) "${pct}% watched" else "", "movie", imdb, tmdb, art(c, o, tmdb), pct,
                    year = o.optInt("year").takeIf { it > 0 }?.toString() ?: "", px = key, pxOffset = off, at = at)
            }
            "episode" -> {
                val (imdb, tmdb) = show(c, o.optString("grandparentRatingKey"))
                val s = o.optInt("parentIndex"); val e = o.optInt("index")
                Discover.Item(o.optString("grandparentTitle"), if (pct > 0) "S${s}E${e} · ${pct}%" else "Next: S${s}E${e}", "series", imdb, tmdb,
                    art(c, o, tmdb), pct, season = s, episode = e, px = key, pxOffset = off, at = at)
            }
            else -> null
        }
    }

    /** Titles TMDB doesn't know (home videos): the server's own picture, through its photo transcoder. */
    private fun art(c: Context, o: JSONObject, tmdb: Int?): String? {
        if (tmdb != null) return null
        val b = p(c).getString(SRV_URL, null) ?: return null
        val thumb = o.optString("grandparentThumb").ifEmpty { o.optString("thumb") }.ifEmpty { return null }
        return "$b/photo/:/transcode?width=480&height=720&minSize=1&url=${Uri.encode(thumb)}&X-Plex-Token=${p(c).getString(SRV_TOKEN, "")}"
    }

    private val showCache = HashMap<String, Pair<String?, Int?>>()
    private fun show(c: Context, key: String): Pair<String?, Int?> = if (key.isEmpty()) null to null else showCache.getOrPut(key) {
        runCatching { call(c, "/library/metadata/$key?includeGuids=1")?.let { j ->
            guids(JSONObject(j).optJSONObject("MediaContainer")?.optJSONArray("Metadata")?.optJSONObject(0)) } }.getOrNull() ?: (null to null)
    }

    // ---- finding a Trakt / TMDB title on the server

    @Volatile private var index: Pair<Long, Map<String, String>>? = null
    private fun library(c: Context): Map<String, String> {
        index?.let { (t, m) -> if (System.currentTimeMillis() - t < 6 * 3600_000L) return m }
        val secs = call(c, "/library/sections") ?: return index?.second ?: emptyMap()
        val dirs = JSONObject(secs).optJSONObject("MediaContainer")?.optJSONArray("Directory") ?: JSONArray()
        val m = HashMap<String, String>()
        for (i in 0 until dirs.length()) {
            val d = dirs.getJSONObject(i); val kind = d.optString("type")
            if (kind != "movie" && kind != "show") continue
            val all = call(c, "/library/sections/${d.optString("key")}/all?includeGuids=1") ?: continue
            val arr = JSONObject(all).optJSONObject("MediaContainer")?.optJSONArray("Metadata") ?: continue
            for (j in 0 until arr.length()) {
                val o = arr.getJSONObject(j); val (imdb, tmdb) = guids(o); val k = o.optString("ratingKey")
                val t = if (kind == "movie") "movie" else "series"
                imdb?.let { m["imdb:$it"] = k }; tmdb?.let { m["tmdb:$t:$it"] = k }
            }
        }
        index = System.currentTimeMillis() to m
        return m
    }

    /** (ratingKey, resume offset ms) on the server, or null. Episodes: the exact one when known. Blocking. */
    fun find(c: Context, it: Discover.Item): Pair<String, Long>? {
        it.px?.let { k -> return k to it.pxOffset }
        if (!on(c)) return null
        val kind = if (it.type == "movie") "movie" else "series"
        val lib = library(c)
        val k = it.imdb?.let { im -> lib["imdb:$im"] } ?: it.tmdb?.takeIf { t -> t > 0 }?.let { t -> lib["tmdb:$kind:$t"] } ?: return null
        if (kind == "movie" || it.season <= 0 || it.episode <= 0) return k to 0L
        val eps = call(c, "/library/metadata/$k/allLeaves") ?: return k to 0L
        val arr = JSONObject(eps).optJSONObject("MediaContainer")?.optJSONArray("Metadata") ?: return k to 0L
        val ep = (0 until arr.length()).map { arr.getJSONObject(it) }.firstOrNull { e -> e.optInt("parentIndex") == it.season && e.optInt("index") == it.episode }
        return if (ep != null) ep.optString("ratingKey") to ep.optLong("viewOffset") else k to 0L
    }

    /**
     * Plex's short name for a title ("sintel"), for watch.plex.tv links. Asked once per title from Plex's
     * metadata service (needs the plex.tv sign-in) and remembered. Blocking.
     */
    private fun slug(c: Context, it: Discover.Item): String? {
        val type = if (it.type == "movie") 1 else 2
        val guid = it.imdb?.let { im -> "imdb://$im" } ?: it.tmdb?.takeIf { t -> t > 0 }?.let { t -> "tmdb://$t" } ?: return null
        val key = "px_slug_${type}_$guid"
        p(c).getString(key, null)?.let { return it }
        val tok = p(c).getString(TOKEN, "")!!
        val (code, text) = runCatching { http("https://metadata.provider.plex.tv/library/metadata/matches?type=$type&guid=${Uri.encode(guid)}", "GET", headers(c, tok)) }
            .getOrNull() ?: return null
        if (code !in 200..299) return null
        val s = JSONObject(text).optJSONObject("MediaContainer")?.optJSONArray("Metadata")?.optJSONObject(0)?.optString("slug")?.takeIf { x -> x.isNotEmpty() }
            ?: return null
        p(c).edit().putString(key, s).apply()
        return s
    }

    /**
     * Opens the title in the Plex app. The current Plex TV app ignores plex://server/… item links (they land on
     * its Home), but opens watch.plex.tv pages: the title's page, where Watch Now lists your server first and
     * Plex resumes where you stopped. Home videos (no IMDb/TMDB id) open Plex itself. Blocking; error or null.
     */
    fun open(c: Context, it: Discover.Item): String? {
        if (!installed(c)) return "The Plex app isn't installed"
        val s = runCatching { slug(c, it) }.getOrNull()
        val url = when {
            s == null -> null
            it.type == "movie" -> "https://watch.plex.tv/movie/$s"
            it.season > 0 && it.episode > 0 -> "https://watch.plex.tv/show/$s/season/${it.season}/episode/${it.episode}"
            else -> "https://watch.plex.tv/show/$s"
        }
        if (url != null) runCatching {
            c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(PKG).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return null
        }
        return runCatching { c.startActivity(c.packageManager.getLeanbackLaunchIntentForPackage(PKG)!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); null }
            .getOrElse { "Plex didn't open" }
    }
}

/** Settings → Movies & shows → Plex: plex.tv/link code, then (if you have several) the server. */
class PlexLoginActivity : Page() {
    private val h = Handler(Looper.getMainLooper())
    @Volatile private var stop = false
    private var code: String? = null
    private var status = "Getting a code…"
    private var servers: List<Plex.Server>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Its own thread: the code is polled for up to 15 minutes and must not hold up Home's rows.
        Thread {
            try {
                val (id, k) = Plex.pin(this)
                h.post { code = k; status = ""; refresh() }
                val end = System.currentTimeMillis() + 15 * 60_000L
                while (!stop && System.currentTimeMillis() < end) {
                    Thread.sleep(3000)
                    if (Plex.poll(this, id)) {
                        val list = Plex.servers(this)
                        h.post {
                            if (list.size <= 1) { Ui.toast(this, if (list.isEmpty()) "Signed in, but no Plex server found" else "Connected to Plex"); finish() }
                            else { servers = list; refresh() }
                        }
                        return@Thread
                    }
                }
                if (!stop) h.post { status = "The code expired. Go back and try again."; refresh() }
            } catch (t: Throwable) { h.post { status = "Couldn't reach plex.tv"; refresh() } }
        }.start()
    }

    override fun build() {
        title("Connect Plex")
        val list = servers
        if (list != null) {
            note("Which server should Home use?")
            list.forEach { s -> button(s.name + if (s.owned) "" else "  ·  shared") { Plex.choose(this, s); Ui.toast(this, "Connected to Plex"); finish() } }
            return
        }
        note("Your Plex server's On Deck joins the rows on Home, and titles open in the Plex app. Free: no Plex Pass needed.")
        val k = code
        if (k != null) {
            note("On your phone or computer, go to")
            body.addView(Ui.text(this, "plex.tv/link", 30f, Ui.PRIMARY, medium = true).apply { setPadding(0, dp(10), 0, 0) })
            note("and enter this code:")
            body.addView(Ui.text(this, k, 54f, Ui.TEXT, medium = true).apply { setPadding(0, dp(14), 0, dp(14)); letterSpacing = 0.18f })
            note("This page closes by itself when you're signed in.")
        }
        if (status.isNotEmpty()) note(status)
    }

    override fun onDestroy() { stop = true; super.onDestroy() }
}
