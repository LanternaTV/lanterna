package app.lanterna

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Xml
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * YouTube rows on Home. SmartTube/TizenTube keep their feeds private, so Lanterna fetches them itself;
 * a card opens the video in the chosen YouTube app (SmartTube by default).
 *
 * A — official (stable): your own Google Cloud OAuth client ("TVs and Limited Input devices", YouTube Data API v3,
 *     scope youtube.readonly). Gives the list of channels you subscribe to; their new uploads come from each channel's
 *     public feed (youtube.com/feeds/videos.xml, no quota), falling back to the API's uploads playlist.
 *     Keys: youtube_id= / youtube_secret= in keys.txt, or typed in Settings → YouTube.
 * B — unofficial (may break): sign-in as YouTube's own TV app (what SmartTube does) and read the TV home
 *     (Recommended), Subscriptions and History (Continue watching = partly watched). Separate code (Google shows google.com/device).
 *     If anything about it fails the rows are simply left out.
 *
 * Rows: "YouTube · Continue watching", "YouTube · New from subscriptions" (A, else B), "YouTube · Recommended".
 * Cached on disk for 30 min (subscription list 24 h), same "disc_" cache as the other rows.
 */
object YouTube {
    const val TYPE = "youtube"
    const val ROW_CW = "YouTube · Continue watching"
    const val ROW_SUBS = "YouTube · New from subscriptions"
    const val ROW_REC = "YouTube · Recommended"
    val ROWS = listOf(ROW_CW, ROW_SUBS, ROW_REC)

    private const val CID = "yt_client_id"; private const val CSEC = "yt_client_secret"
    private const val ATOK = "yt_a_token"; private const val AREF = "yt_a_refresh"; private const val AEXP = "yt_a_expires"
    private const val BTOK = "yt_b_token"; private const val BREF = "yt_b_refresh"; private const val BEXP = "yt_b_expires"
    private const val BON = "yt_b_on"; private const val BERR = "yt_b_error"
    private const val CACHE_MS = 30 * 60_000L

    // YouTube's TV app client is Google's, not ours, so it is never built in: the user imports it
    // (keys.txt lines youtube_tv_id= / youtube_tv_secret=) if they choose the unofficial sign-in.
    private const val TVID = "yt_tv_id"; private const val TVSEC = "yt_tv_secret"
    fun tvClientSet(c: Context) = p(c).getString(TVID, "")!!.isNotEmpty() && p(c).getString(TVSEC, "")!!.isNotEmpty()
    private const val TV_SCOPE = "http://gdata.youtube.com https://www.googleapis.com/auth/youtube-paid-content"
    private const val TV_CLIENT = "TVHTML5"; private const val TV_VERSION = "7.20251120.19.00"

    private fun p(c: Context) = Store.prefs(c)
    fun clientId(c: Context) = p(c).getString(CID, "")!!
    fun clientSecret(c: Context) = p(c).getString(CSEC, "")!!
    fun setClient(c: Context, id: String, secret: String) = p(c).edit().putString(CID, id.trim()).putString(CSEC, secret.trim()).apply()
    fun signedInA(c: Context) = p(c).getString(AREF, "")!!.isNotEmpty()
    fun signedInB(c: Context) = p(c).getString(BREF, "")!!.isNotEmpty()
    fun bOn(c: Context) = p(c).getBoolean(BON, true)
    fun setBOn(c: Context, on: Boolean) { p(c).edit().putBoolean(BON, on).apply(); clearCache(c) }
    /** Last error from the unofficial sign-in (shown in Settings so a break is visible, not silent). */
    fun bError(c: Context) = p(c).getString(BERR, "")!!
    fun any(c: Context) = signedInA(c) || (signedInB(c) && bOn(c))
    fun signOutA(c: Context) { p(c).edit().remove(ATOK).remove(AREF).remove(AEXP).apply(); clearCache(c) }
    fun signOutB(c: Context) { p(c).edit().remove(BTOK).remove(BREF).remove(BEXP).remove(BERR).apply(); clearCache(c) }
    fun clearCache(c: Context) = c.cacheDir.listFiles { f -> f.name.startsWith("disc_yt") }?.forEach { it.delete() }

    // ------------------------------------------------------------ HTTP

    private fun http(url: String, method: String = "GET", body: String? = null, type: String = "application/json",
                     headers: Map<String, String> = emptyMap()): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method; connectTimeout = 6000; readTimeout = 12000
            setRequestProperty("Accept-Language", "en")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (body != null) { doOutput = true; setRequestProperty("Content-Type", type) }
        }
        try {
            if (body != null) conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText() ?: ""
            return code to text
        } finally { conn.disconnect() }
    }

    private fun form(vararg kv: Pair<String, String>) = kv.joinToString("&") { (k, v) -> k + "=" + URLEncoder.encode(v, "UTF-8") }

    private fun cached(c: Context, name: String, maxAge: Long = CACHE_MS, load: () -> String?): String? {
        val f = File(c.cacheDir, "disc_yt_$name.json")
        if (f.exists() && System.currentTimeMillis() - f.lastModified() < maxAge) return f.readText()
        val fresh = runCatching { load() }.getOrNull()
        if (fresh != null) { f.writeText(fresh); return fresh }
        return if (f.exists()) f.readText() else null // offline: last good copy
    }

    // ------------------------------------------------------------ OAuth device flow (A and B share the shape)

    private class Flow(val codeUrl: String, val tokenUrl: String, val id: () -> String, val secret: () -> String, val scope: String,
                       val tok: String, val ref: String, val exp: String)

    private fun flowA(c: Context) = Flow("https://oauth2.googleapis.com/device/code", "https://oauth2.googleapis.com/token",
        { clientId(c) }, { clientSecret(c) }, "https://www.googleapis.com/auth/youtube.readonly", ATOK, AREF, AEXP)
    private fun flowB(c: Context) = Flow("https://www.youtube.com/o/oauth2/device/code", "https://www.youtube.com/o/oauth2/token",
        { p(c).getString(TVID, "")!! }, { p(c).getString(TVSEC, "")!! }, TV_SCOPE, BTOK, BREF, BEXP)
    private fun flow(c: Context, official: Boolean) = if (official) flowA(c) else flowB(c)

    /** Step 1: returns user_code, verification_url, device_code, interval, expires_in. */
    fun deviceCode(c: Context, official: Boolean): JSONObject {
        val f = flow(c, official)
        val extra = if (official) emptyArray() else arrayOf("device_id" to java.util.UUID.randomUUID().toString().replace("-", ""), "device_model" to "ytlr::")
        val (code, text) = http(f.codeUrl, "POST", form("client_id" to f.id(), "scope" to f.scope, *extra), "application/x-www-form-urlencoded")
        if (code !in 200..299) throw IllegalStateException(errText(code, text))
        return JSONObject(text).also { o -> if (!o.has("verification_url")) o.put("verification_url", o.optString("verification_uri", "youtube.com/activate")) }
    }

    /** Step 2 (repeat every interval s): true once signed in; throws if the code was refused. */
    fun pollToken(c: Context, official: Boolean, deviceCode: String): Boolean {
        val f = flow(c, official)
        // Google's standard device grant (A); the TV endpoint still takes the older form (B).
        val grant = if (official) arrayOf("device_code" to deviceCode, "grant_type" to "urn:ietf:params:oauth:grant-type:device_code")
            else arrayOf("code" to deviceCode, "grant_type" to "http://oauth.net/grant_type/device/1.0")
        val (code, text) = http(f.tokenUrl, "POST", form("client_id" to f.id(), "client_secret" to f.secret(), *grant), "application/x-www-form-urlencoded")
        val o = runCatching { JSONObject(text) }.getOrDefault(JSONObject())
        if (o.has("access_token")) { save(c, f, o); if (!official) p(c).edit().remove(BERR).apply(); clearCache(c); return true }
        val err = o.optString("error")
        if (err == "authorization_pending" || err == "slow_down" || err.isEmpty() && code in 200..299) return false
        throw IllegalStateException(errText(code, text))
    }

    private fun save(c: Context, f: Flow, o: JSONObject) {
        val e = p(c).edit().putString(f.tok, o.getString("access_token"))
            .putLong(f.exp, System.currentTimeMillis() + o.optLong("expires_in", 3600) * 1000 - 120_000)
        o.optString("refresh_token").takeIf { it.isNotEmpty() }?.let { e.putString(f.ref, it) }
        e.apply()
    }

    private fun token(c: Context, official: Boolean): String? {
        val f = flow(c, official)
        val ref = p(c).getString(f.ref, "")!!; if (ref.isEmpty()) return null
        if (System.currentTimeMillis() < p(c).getLong(f.exp, 0)) return p(c).getString(f.tok, null)
        val (code, text) = http(f.tokenUrl, "POST", form("client_id" to f.id(), "client_secret" to f.secret(), "refresh_token" to ref,
            "grant_type" to "refresh_token"), "application/x-www-form-urlencoded")
        if (code !in 200..299) {
            if (!official) p(c).edit().putString(BERR, errText(code, text)).apply()
            if (text.contains("invalid_grant")) { if (official) signOutA(c) else p(c).edit().remove(BTOK).remove(BREF).apply() }
            return null
        }
        save(c, f, JSONObject(text)); return p(c).getString(f.tok, null)
    }

    private fun errText(code: Int, text: String): String {
        val o = runCatching { JSONObject(text) }.getOrNull()
        val msg = o?.optString("error_description")?.ifEmpty { null } ?: o?.optJSONObject("error")?.optString("message")
            ?: o?.optString("error")?.ifEmpty { null } ?: text.take(120)
        return "HTTP $code: $msg"
    }

    // ------------------------------------------------------------ rows

    /** All YouTube rows that have something, in Home order. Blocking; call on Discover.io. */
    fun rows(c: Context): List<Pair<String, List<Discover.Item>>> {
        val b = signedInB(c) && bOn(c)
        val history = if (b) runCatching { tvBrowse(c, "FEhistory") }.getOrDefault(emptyList()) else emptyList()
        val cw = history.filter { it.progress in 3..94 }.distinctBy { it.imdb }.take(15)
        val subs = when {
            signedInA(c) -> runCatching { subscriptionUploads(c) }.getOrDefault(emptyList())
            b -> runCatching { tvBrowse(c, "FEsubscriptions") }.getOrDefault(emptyList())
            else -> emptyList()
        }.let { l -> withProgress(l, history) }.take(25)
        val rec = if (b) runCatching { tvBrowse(c, "FEwhat_to_watch") }.getOrDefault(emptyList())
            .filter { r -> cw.none { it.imdb == r.imdb } }.take(25) else emptyList()
        return listOf(ROW_CW to cw, ROW_SUBS to subs, ROW_REC to rec).filter { it.second.isNotEmpty() }
    }

    private fun withProgress(l: List<Discover.Item>, history: List<Discover.Item>): List<Discover.Item> {
        if (history.isEmpty()) return l
        val seen = history.associateBy { it.imdb }
        return l.map { v -> seen[v.imdb]?.let { h -> v.copy(progress = maxOf(v.progress, h.progress)) } ?: v }
    }

    private fun thumb(id: String) = "https://i.ytimg.com/vi/$id/mqdefault.jpg"
    /** Big art for the spotlight: maxres when the video has it, else hq (the loader tries them in order). */
    private fun bigThumb(id: String) = "https://i.ytimg.com/vi/$id/maxresdefault.jpg|https://i.ytimg.com/vi/$id/hqdefault.jpg"

    private fun item(id: String, title: String, channel: String, ago: String, progress: Int = -1, extra: String = "") =
        Discover.Item(title = title, sub = channel, type = TYPE, imdb = id, tmdb = null, poster = thumb(id), progress = progress,
            backdrop = bigThumb(id), overview = listOf(channel, ago, extra).filter { it.isNotEmpty() }.joinToString("  ·  "), year = ago)

    // ---- A: official API + public feeds

    private fun api(c: Context, path: String): JSONObject? {
        val t = token(c, true) ?: return null
        val (code, text) = http("https://www.googleapis.com/youtube/v3/$path", headers = mapOf("Authorization" to "Bearer $t"))
        return if (code in 200..299) JSONObject(text) else null
    }

    /** Channel ids you subscribe to (cached 24 h). */
    private fun subscriptionIds(c: Context): List<String> {
        val raw = cached(c, "subs_ids", 24 * 3600_000L) {
            val ids = JSONArray(); var page = ""
            for (n in 0 until 40) { // up to 2000 channels
                val o = api(c, "subscriptions?part=snippet&mine=true&maxResults=50&order=alphabetical" + (if (page.isNotEmpty()) "&pageToken=$page" else ""))
                    ?: return@cached if (ids.length() > 0) ids.toString() else null
                val items = o.optJSONArray("items") ?: JSONArray()
                for (i in 0 until items.length()) items.getJSONObject(i).optJSONObject("snippet")?.optJSONObject("resourceId")
                    ?.optString("channelId")?.takeIf { it.isNotEmpty() }?.let { ids.put(it) }
                page = o.optString("nextPageToken"); if (page.isEmpty()) break
            }
            ids.toString()
        } ?: return emptyList()
        val a = JSONArray(raw); return (0 until a.length()).map { a.getString(it) }
    }

    private data class Upload(val id: String, val title: String, val channel: String, val published: Long)

    private val pool = Executors.newFixedThreadPool(4)

    /** Newest uploads across your subscriptions, no Shorts, newest first (last 14 days). */
    private fun subscriptionUploads(c: Context): List<Discover.Item> {
        val raw = cached(c, "subs_feed") {
            val ids = subscriptionIds(c); if (ids.isEmpty()) return@cached null
            val jobs = ids.map { ch -> pool.submit(Callable { runCatching { channelFeed(ch) }.getOrNull() ?: runCatching { uploadsViaApi(c, ch) }.getOrDefault(emptyList()) }) }
            val cutoff = System.currentTimeMillis() - 14 * 86400_000L
            val all = jobs.flatMap { runCatching { it.get(20, TimeUnit.SECONDS) }.getOrDefault(emptyList()) }
                .filter { it.published > cutoff }.sortedByDescending { it.published }.take(40)
            JSONArray().apply { all.forEach { u -> put(JSONObject().put("id", u.id).put("t", u.title).put("ch", u.channel).put("at", u.published)) } }.toString()
        } ?: return emptyList()
        val a = JSONArray(raw)
        return (0 until a.length()).map { a.getJSONObject(it) }.map { o -> item(o.getString("id"), o.getString("t"), o.getString("ch"), ago(o.getLong("at"))) }
    }

    /** A channel's public feed (latest ~15). Shorts are links to /shorts/ there and are skipped. Null if the feed failed. */
    private fun channelFeed(channel: String): List<Upload>? {
        val (code, text) = http("https://www.youtube.com/feeds/videos.xml?channel_id=$channel")
        if (code !in 200..299) return null
        val out = mutableListOf<Upload>()
        val x = Xml.newPullParser().apply { setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false); setInput(text.reader()) }
        var inEntry = false; var id = ""; var title = ""; var author = ""; var published = 0L; var shorts = false; var inAuthor = false; var channelName = ""
        while (x.next() != XmlPullParser.END_DOCUMENT) {
            when (x.eventType) {
                XmlPullParser.START_TAG -> when (x.name) {
                    "entry" -> { inEntry = true; id = ""; title = ""; author = ""; published = 0L; shorts = false }
                    "author" -> inAuthor = true
                    "yt:videoId" -> if (inEntry) id = x.nextText()
                    "title" -> if (inEntry) title = x.nextText()
                    "name" -> if (inAuthor) { val n = x.nextText(); if (inEntry) author = n else channelName = n }
                    "published" -> if (inEntry) published = parseTime(x.nextText())
                    "link" -> if (inEntry && x.getAttributeValue(null, "href")?.contains("/shorts/") == true) shorts = true
                }
                XmlPullParser.END_TAG -> when (x.name) {
                    "author" -> inAuthor = false
                    "entry" -> { inEntry = false; if (id.isNotEmpty() && !shorts) out += Upload(id, title, author.ifEmpty { channelName }, published) }
                }
            }
        }
        return out
    }

    /** Fallback when the public feed is down: the channel's uploads playlist (1 quota unit). */
    private fun uploadsViaApi(c: Context, channel: String): List<Upload> {
        if (!channel.startsWith("UC")) return emptyList()
        val o = api(c, "playlistItems?part=snippet,contentDetails&maxResults=10&playlistId=UU" + channel.substring(2)) ?: return emptyList()
        val items = o.optJSONArray("items") ?: return emptyList()
        return (0 until items.length()).mapNotNull { i ->
            val s = items.getJSONObject(i).optJSONObject("snippet") ?: return@mapNotNull null
            val id = s.optJSONObject("resourceId")?.optString("videoId") ?: return@mapNotNull null
            Upload(id, s.optString("title"), s.optString("channelTitle"), parseTime(items.getJSONObject(i).optJSONObject("contentDetails")?.optString("videoPublishedAt") ?: s.optString("publishedAt")))
        }
    }

    private fun parseTime(s: String): Long = runCatching { java.time.OffsetDateTime.parse(s).toInstant().toEpochMilli() }.getOrDefault(0L)

    private fun ago(t: Long): String {
        if (t <= 0) return ""
        val m = (System.currentTimeMillis() - t) / 60_000
        return when {
            m < 60 -> "${maxOf(m, 1)} min ago"
            m < 24 * 60 -> "${m / 60} h ago"
            m < 2 * 24 * 60 -> "yesterday"
            else -> "${m / (24 * 60)} days ago"
        }
    }

    // ---- B: YouTube TV app's own API (unofficial)

    /** Videos on a TV browse page (FEwhat_to_watch, FEsubscriptions, FEhistory). Cached 30 min. */
    private fun tvBrowse(c: Context, browseId: String): List<Discover.Item> {
        val raw = cached(c, "tv_$browseId") {
            val t = token(c, false) ?: return@cached null
            val body = JSONObject().put("browseId", browseId).put("context", JSONObject().put("client", JSONObject()
                .put("clientName", TV_CLIENT).put("clientVersion", TV_VERSION).put("hl", "en").put("gl", Region.gl(c))))
            val (code, text) = http("https://www.youtube.com/youtubei/v1/browse?prettyPrint=false", "POST", body.toString(),
                headers = mapOf("Authorization" to "Bearer $t", "User-Agent" to "Mozilla/5.0 (Linux; Tizen 6.5) Cobalt/25 (unlike Gecko) v8/8.8 gles Starboard/15, YouTube TV",
                    "Origin" to "https://www.youtube.com", "Referer" to "https://www.youtube.com/tv"))
            if (code !in 200..299) { p(c).edit().putString(BERR, "$browseId: " + errText(code, text)).apply(); return@cached null }
            val vids = JSONArray(); collect(JSONObject(text), vids, HashSet())
            if (vids.length() == 0) p(c).edit().putString(BERR, "$browseId: no videos found (YouTube may have changed its TV app)").apply()
            else p(c).edit().remove(BERR).apply()
            vids.toString()
        } ?: return emptyList()
        val a = JSONArray(raw)
        return (0 until a.length()).map { a.getJSONObject(it) }.map { o ->
            item(o.getString("id"), o.getString("t"), o.optString("ch"), o.optString("ago"), o.optInt("pct", -1), o.optString("views"))
        }
    }

    /** Walks any response shape and picks out video tiles (TV tileRenderer, plus the web/grid renderers as a fallback). */
    private fun collect(n: Any?, out: JSONArray, seen: HashSet<String>) {
        when (n) {
            is JSONObject -> {
                n.optJSONObject("tileRenderer")?.let { tile(it, out, seen) }
                listOf("videoRenderer", "gridVideoRenderer", "compactVideoRenderer").forEach { k -> n.optJSONObject(k)?.let { web(it, out, seen) } }
                // Shorts shelves: skip entirely.
                if (n.has("reelShelfRenderer") || n.has("shortsLockupViewModel")) return
                n.keys().forEach { k -> val v = n.opt(k); if (v is JSONObject || v is JSONArray) collect(v, out, seen) }
            }
            is JSONArray -> for (i in 0 until n.length()) collect(n.opt(i), out, seen)
        }
    }

    private fun text(o: JSONObject?): String {
        if (o == null) return ""
        o.optString("simpleText").takeIf { it.isNotEmpty() }?.let { return it }
        val runs = o.optJSONArray("runs") ?: return o.optString("content")
        return (0 until runs.length()).joinToString("") { runs.getJSONObject(it).optString("text") }
    }

    private fun tile(t: JSONObject, out: JSONArray, seen: HashSet<String>) {
        val type = t.optString("contentType")
        if (type.isNotEmpty() && type != "TILE_CONTENT_TYPE_VIDEO") return
        val id = t.optString("contentId").ifEmpty { t.optJSONObject("onSelectCommand")?.optJSONObject("watchEndpoint")?.optString("videoId") ?: "" }
        if (id.isEmpty() || !seen.add(id)) return
        val md = t.optJSONObject("metadata")?.optJSONObject("tileMetadataRenderer")
        val title = text(md?.optJSONObject("title")).ifEmpty { return }
        // lines → lineRenderer → items → lineItemRenderer.text: channel, then views · age
        val parts = mutableListOf<String>()
        md?.optJSONArray("lines")?.let { lines ->
            for (i in 0 until lines.length()) {
                val items = lines.getJSONObject(i).optJSONObject("lineRenderer")?.optJSONArray("items") ?: continue
                for (j in 0 until items.length()) text(items.getJSONObject(j).optJSONObject("lineItemRenderer")?.optJSONObject("text"))
                    .takeIf { it.isNotBlank() && it.trim() != "•" }?.let { parts += it.trim() }
            }
        }
        if (parts.any { it.equals("Shorts", true) }) return
        val pct = findInt(t, "percentDurationWatched")
        out.put(JSONObject().put("id", id).put("t", title).put("ch", parts.getOrElse(0) { "" })
            .put("ago", parts.firstOrNull { it.contains("ago") } ?: "").put("views", parts.firstOrNull { it.contains("view") } ?: "").put("pct", pct))
    }

    private fun web(v: JSONObject, out: JSONArray, seen: HashSet<String>) {
        val id = v.optString("videoId"); if (id.isEmpty() || !seen.add(id)) return
        out.put(JSONObject().put("id", id).put("t", text(v.optJSONObject("title"))).put("ch", text(v.optJSONObject("shortBylineText")))
            .put("ago", text(v.optJSONObject("publishedTimeText"))).put("views", text(v.optJSONObject("shortViewCountText")))
            .put("pct", findInt(v, "percentDurationWatched")))
    }

    private fun findInt(n: Any?, key: String): Int = when (n) {
        is JSONObject -> if (n.has(key)) n.optInt(key, -1) else n.keys().asSequence().map { findInt(n.opt(it), key) }.firstOrNull { it >= 0 } ?: -1
        is JSONArray -> (0 until n.length()).asSequence().map { findInt(n.opt(it), key) }.firstOrNull { it >= 0 } ?: -1
        else -> -1
    }

    // ------------------------------------------------------------ opening

    private fun watch(id: String) = Uri.parse("https://www.youtube.com/watch?v=$id")

    /** Opens the video in the chosen YouTube app (Settings → App actions; SmartTube by default). */
    fun open(a: Activity, it: Discover.Item, pkg: String? = null) {
        val id = it.imdb ?: return
        val app = pkg ?: AppActions.youtubeApp(a)
        // CLEAR_TOP|SINGLE_TOP: an app already running in the background gets the link (onNewIntent). With NEW_TASK
        // alone Android just brings its task forward and TizenTube shows whatever it had (tested 2026-11-25).
        val i = Intent(Intent.ACTION_VIEW, watch(id)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
            Intent.FLAG_ACTIVITY_SINGLE_TOP).apply { if (app != null) setPackage(app) }
        fun start(x: Intent) = runCatching { a.startActivity(x); true }.getOrElse { Ui.toast(a, "No app opened the video"); false }
        if (app !in COLD_START_DROPS) { start(i); return }
        // TizenTube drops a link it gets while starting up (shows its own home). If it wasn't running, send it again once
        // loaded. Only then: a second link to an app that's already playing could restart the video.
        Thread {
            val running = runCatching { LocalAdb.exec("pidof $app", 3000).trim().isNotEmpty() }.getOrNull()
            mainH.post {
                if (start(i) && running != true) mainH.postDelayed({ if (LightSaver.front == app) runCatching { a.startActivity(Intent(i)) } }, 9000)
            }
        }.start()
    }
    private val mainH = Handler(Looper.getMainLooper())
    private val COLD_START_DROPS = setOf("io.gh.reisxd.tizentube.cobalt")

    /** Hold OK on a YouTube card: open in another YouTube app. */
    fun options(a: Activity, it: Discover.Item) {
        val apps = AppActions.youtubeApps(a)
        val labels = apps.map { "Open in " + (AppActions.label(a, it) ?: it) }
        AlertDialog.Builder(a).setTitle(it.title).setItems(labels.toTypedArray()) { _, which -> open(a, it, apps[which]) }
            .setNegativeButton("Cancel", null).show()
    }

    /** Imports youtube_id= / youtube_secret= lines from keys.txt (called by Discover.importKeys before it deletes the file). */
    fun importLines(c: Context, lines: List<String>): List<String> {
        val got = mutableListOf<String>(); val e = p(c).edit()
        lines.map { it.trim() }.filter { "=" in it }.forEach { l ->
            val (k, v) = l.split("=", limit = 2).map { it.trim() }
            when (k.lowercase()) {
                "youtube_id" -> { e.putString(CID, v); got += "YouTube ID" }
                "youtube_secret" -> { e.putString(CSEC, v); got += "YouTube secret" }
                "youtube_tv_id" -> { e.putString(TVID, v); got += "YouTube TV ID" }
                "youtube_tv_secret" -> { e.putString(TVSEC, v); got += "YouTube TV secret" }
            }
        }
        e.apply(); return got
    }
}

/** YouTube device sign-in. [EXTRA_OFFICIAL] = own Google client (A); otherwise the YouTube TV sign-in (B). */
class YouTubeLoginActivity : Page() {
    companion object { const val EXTRA_OFFICIAL = "official" }
    private val h = Handler(Looper.getMainLooper())
    @Volatile private var stop = false
    private var status = "Getting a code…"
    private var msg: android.widget.TextView? = null
    private val official by lazy { intent.getBooleanExtra(EXTRA_OFFICIAL, true) }

    private fun show(t: String) = h.post { status = t; msg?.text = t }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Discover.io.execute {
            try {
                val d = YouTube.deviceCode(this, official)
                val url = d.optString("verification_url").removePrefix("https://")
                show("On your phone, open\n\n    $url\n\nand enter the code\n\n    ${d.optString("user_code")}\n\n" +
                    (if (official) "Google may warn that the app isn't verified: it's your own app, choose Advanced → Continue.\n\n" else "") +
                    "This page closes by itself when you're signed in.")
                val end = System.currentTimeMillis() + d.optLong("expires_in", 600) * 1000
                while (!stop && System.currentTimeMillis() < end) {
                    Thread.sleep(maxOf(d.optLong("interval", 5), 5) * 1000)
                    if (YouTube.pollToken(this, official, d.getString("device_code"))) { h.post { Ui.toast(this, "Signed in to YouTube"); finish() }; return@execute }
                }
                if (!stop) show("The code expired. Go back and try again.")
            } catch (t: Throwable) { show("Couldn't sign in: ${t.message}") }
        }
    }

    override fun build() {
        title(if (official) "Sign in to YouTube (official)" else "Sign in to YouTube (TV app)")
        msg = Ui.text(this, status, 22f, Ui.TEXT).apply { setLineSpacing(0f, 1.3f) }
        body.addView(msg)
    }

    override fun onDestroy() { stop = true; super.onDestroy() }
}
