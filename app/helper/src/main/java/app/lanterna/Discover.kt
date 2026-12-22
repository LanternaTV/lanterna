package app.lanterna

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Home "Discover" rows: Continue watching + Up next from Trakt, Trending from TMDB.
 * Titles open in Nuvio (nuvio://detail/{movie|series}/{imdbId}, verified on the device).
 * Light by design: JSON cached on disk for 3 h, small posters (w185, RGB_565) loaded only for built rows,
 * one background thread, nothing runs while another app is in front.
 * Keys: typed by the user, or imported once from Android/data/app.lanterna/files/keys.txt (deleted after):
 *   tmdb=...   trakt_id=...   trakt_secret=...
 */
object Discover {
    private const val TMDB = "disc_tmdb"; private const val TID = "disc_trakt_id"; private const val TSEC = "disc_trakt_secret"
    private const val TTOK = "disc_trakt_token"; private const val TREF = "disc_trakt_refresh"; private const val TEXP = "disc_trakt_expires"
    private const val CACHE_MS = 3 * 3600_000L
    val io = Executors.newSingleThreadExecutor()
    /** Home's rows load here, not on [io]: a stuck job there (sign-in, tracking) must not leave Home empty. */
    val homeIo: java.util.concurrent.ExecutorService = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())

    data class Item(val title: String, val sub: String, val type: String, val imdb: String?, val tmdb: Int?, val poster: String?, val progress: Int = -1,
               val backdrop: String? = null, val overview: String = "", val rating: Double = 0.0, val year: String = "",
               val logo: String? = null, val season: Int = 0, val episode: Int = 0, val playbackId: Long = 0,
               /** Jellyfin item id (from your Jellyfin server); [at]: when it was last watched, for merging sources. */
               val jf: String? = null, val at: Long = 0,
               /** Plex ratingKey on your Plex server, and where you stopped (ms). */
               val px: String? = null, val pxOffset: Long = 0)

    private fun p(c: Context) = Store.prefs(c)
    fun tmdbKey(c: Context) = p(c).getString(TMDB, "")!!
    fun traktId(c: Context) = p(c).getString(TID, "")!!
    fun traktSecret(c: Context) = p(c).getString(TSEC, "")!!
    fun traktSignedIn(c: Context) = p(c).getString(TTOK, "")!!.isNotEmpty()
    fun setTmdb(c: Context, k: String) = p(c).edit().putString(TMDB, k.trim()).apply()
    fun signOut(c: Context) { p(c).edit().remove(TTOK).remove(TREF).remove(TEXP).apply(); clearCache(c) }
    fun mask(s: String) = if (s.length < 8) "not set" else s.take(4) + "…" + s.takeLast(4)

    fun keysFile(c: Context) = File(c.getExternalFilesDir(null), "keys.txt")
    /** Imports tmdb= / trakt_id= / trakt_secret= lines and deletes the file. Returns what was found. */
    fun importKeys(c: Context): String {
        val f = keysFile(c)
        val lines = runCatching { f.readLines() }.getOrDefault(emptyList()); runCatching { f.delete() }
        val got = mutableListOf<String>(); val e = p(c).edit()
        lines.map { it.trim() }.filter { "=" in it }.forEach { l ->
            val (k, v) = l.split("=", limit = 2).map { it.trim() }
            when (k.lowercase()) {
                "tmdb" -> { e.putString(TMDB, v); got += "TMDB" }
                "trakt_id" -> { e.putString(TID, v); got += "Trakt ID" }
                "trakt_secret" -> { e.putString(TSEC, v); got += "Trakt secret" }
                "groq" -> { CloudSpeech.setKey(c, v); got += "Groq (online voice)" }
            }
        }
        e.apply(); clearCache(c)
        got += YouTube.importLines(c, lines)
        return if (got.isEmpty()) "No keys found in keys.txt" else "Imported: " + got.joinToString()
    }

    // ------------------------------------------------------------ HTTP + cache

    private fun http(url: String, method: String = "GET", body: String? = null, headers: Map<String, String> = emptyMap()): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method; connectTimeout = 6000; readTimeout = 10000
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (body != null) { doOutput = true; setRequestProperty("Content-Type", "application/json") }
        }
        try {
            if (body != null) conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText() ?: ""
            return code to text
        } finally { conn.disconnect() }
    }

    // Per language, so switching language never shows the old language's titles and overviews.
    private fun cacheFile(c: Context, name: String) = File(c.cacheDir, "disc_$name" + (if (L.on) "_${L.code}" else "") + ".json")
    fun clearCache(c: Context) = c.cacheDir.listFiles { f -> f.name.startsWith("disc_") }?.forEach { it.delete() }

    private fun cached(c: Context, name: String, maxAge: Long = CACHE_MS, load: () -> String?): String? {
        val f = cacheFile(c, name)
        if (f.exists() && System.currentTimeMillis() - f.lastModified() < maxAge) return f.readText()
        val fresh = runCatching { load() }.getOrNull()
        if (fresh != null) { f.writeText(fresh); return fresh }
        return if (f.exists()) f.readText() else null // offline: show the last good copy
    }

    // ------------------------------------------------------------ TMDB

    /** TMDB's language for the launcher language ("de-DE"); null for English. */
    private fun tmdbLang(): String? = if (!L.on) null else when (L.code) {
        "pt" -> "pt-PT"; "nl" -> "nl-NL"; "pl" -> "pl-PL"; "de" -> "de-DE"; "fr" -> "fr-FR"; "es" -> "es-ES"; "it" -> "it-IT"; else -> L.code
    }
    /** Image languages to ask for: the launcher language first, then English and text-free. */
    private fun imgLangs() = if (L.on) "${L.code},en,null" else "en,null"

    /**
     * [localize]: titles and overviews in the launcher language. Searches made for English voice
     * commands pass false, so the names TMDB returns still match what was said.
     */
    private fun tmdb(c: Context, path: String, localize: Boolean = true): String? {
        val k = tmdbKey(c); if (k.isEmpty()) return null
        val bearer = k.startsWith("eyJ")
        val lang = tmdbLang()?.takeIf { localize && "language=" !in path }?.let { (if ("?" in path) "&" else "?") + "language=$it" } ?: ""
        val p = path + lang
        val url = "https://api.themoviedb.org/3$p" + if (bearer) "" else (if ("?" in p) "&" else "?") + "api_key=$k"
        val (code, text) = http(url, headers = if (bearer) mapOf("Authorization" to "Bearer $k") else emptyMap())
        return if (code in 200..299) text else null
    }

    /** Titles shown on Home recently: given to the online speech service as spelling hints ("Oppenheimer", not "Panheimer"). */
    private val seen = java.util.concurrent.ConcurrentLinkedDeque<String>()
    private val seenItems = java.util.concurrent.ConcurrentHashMap<String, Item>()
    private fun note(items: List<Item>) = items.also { l ->
        l.forEach { seenItems[it.title] = it; if (it.title !in seen) { seen.addFirst(it.title); while (seen.size > 40) seen.pollLast() } }
    }
    fun knownTitles(): List<String> = seen.toList()

    fun trending(c: Context, type: String): List<Item> = note(trending0(c, type))
    private fun trending0(c: Context, type: String): List<Item> {
        val json = cached(c, "trend_$type") { tmdb(c, "/trending/$type/week") } ?: return emptyList()
        val arr = JSONObject(json).optJSONArray("results") ?: return emptyList()
        return (0 until minOf(arr.length(), 20)).map { arr.getJSONObject(it) }.map { o ->
            val date = o.optString(if (type == "movie") "release_date" else "first_air_date")
            Item(o.optString(if (type == "movie") "title" else "name"), date.take(4), if (type == "movie") "movie" else "series",
                null, o.optInt("id"), o.optString("poster_path").ifEmpty { null }, -1,
                o.optString("backdrop_path").ifEmpty { null }, o.optString("overview"), o.optDouble("vote_average", 0.0), date.take(4))
        }
    }

    /** Popular titles made in your country ([Region]) released in the last ~18 months (TMDB discover). Empty when off. */
    fun localTrending(c: Context, type: String): List<Item> = if (!Region.on(c)) emptyList() else note(localTrending0(c, type))
    private fun localTrending0(c: Context, type: String): List<Item> {
        val cc = Region.code(c)
        val t = if (type == "movie") "movie" else "tv"
        val since = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date(System.currentTimeMillis() - 548L * 86_400_000L))
        val dateKey = if (t == "movie") "primary_release_date.gte" else "first_air_date.gte"
        val json = cached(c, "local_${cc}_$t") { tmdb(c, "/discover/$t?with_origin_country=$cc&sort_by=popularity.desc&$dateKey=$since&vote_count.gte=3&include_adult=false") } ?: return emptyList()
        val arr = JSONObject(json).optJSONArray("results") ?: return emptyList()
        return (0 until minOf(arr.length(), 20)).map { arr.getJSONObject(it) }.map { o ->
            val date = o.optString(if (t == "movie") "release_date" else "first_air_date")
            Item(o.optString(if (t == "movie") "title" else "name"), date.take(4), if (t == "movie") "movie" else "series",
                null, o.optInt("id"), o.optString("poster_path").ifEmpty { null }, -1,
                o.optString("backdrop_path").ifEmpty { null }, o.optString("overview"), o.optDouble("vote_average", 0.0), date.take(4))
        }
    }

    /**
     * Spotlight art for a title: a text-free backdrop (best rated) and an English PNG title logo, from TMDB's image list.
     * Cached 3 h like everything else. Blocking.
     */
    fun artFor(c: Context, it: Item): Pair<String?, String?> {
        if (it.tmdb == null || it.tmdb == 0 || tmdbKey(c).isEmpty()) return null to null
        val t = if (it.type == "movie") "movie" else "tv"
        val json = cached(c, "img_${t}_${it.tmdb}") { tmdb(c, "/$t/${it.tmdb}/images?include_image_language=${imgLangs()}") } ?: return null to null
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return null to null
        fun pick(key: String, lang: (String) -> Boolean): String? {
            val a = o.optJSONArray(key) ?: return null
            return (0 until a.length()).map { a.getJSONObject(it) }
                .filter { x -> lang(x.optString("iso_639_1", "")) && x.optString("file_path").endsWith(".png").let { png -> key != "logos" || png } }
                .maxByOrNull { x -> x.optDouble("vote_average", 0.0) * 10 + x.optInt("width") / 1000.0 }?.optString("file_path")
        }
        val backdrop = pick("backdrops") { l -> l.isEmpty() || l == "null" }
        // Title logo in the launcher language when TMDB has one, else English.
        val logo = (if (L.on) pick("logos") { l -> l == L.code } else null) ?: pick("logos") { l -> l == "en" }
        return backdrop to logo
    }

    /** The studio's English landscape key art (title + cast, made for tiles), if TMDB has one. Blocking. */
    fun keyArtFor(c: Context, it: Item): String? {
        if (it.tmdb == null || it.tmdb == 0 || tmdbKey(c).isEmpty()) return null
        val t = if (it.type == "movie") "movie" else "tv"
        val json = cached(c, "img_${t}_${it.tmdb}") { tmdb(c, "/$t/${it.tmdb}/images?include_image_language=${imgLangs()}") } ?: return null
        val a = runCatching { JSONObject(json).optJSONArray("backdrops") }.getOrNull() ?: return null
        val all = (0 until a.length()).map { a.getJSONObject(it) }
        val mine = if (L.on) all.filter { x -> x.optString("iso_639_1") == L.code } else emptyList()
        return mine.ifEmpty { all.filter { x -> x.optString("iso_639_1") == "en" } }
            .maxByOrNull { x -> x.optDouble("vote_average", 0.0) * 10 + x.optInt("vote_count") + x.optInt("width") / 10000.0 }?.optString("file_path")
    }

    /**
     * Better art for wide cards: the episode's own still (shows), else the best text-free backdrop, plus the title logo.
     * One cached TMDB call per title (and per episode). Blocking.
     */
    fun withCardArt(c: Context, items: List<Item>): List<Item> = items.map { it ->
        val (clean, logo) = runCatching { artFor(c, it) }.getOrDefault(null to null)
        val still = if (it.type == "series" && it.season > 0 && it.episode > 0 && it.tmdb != null && it.tmdb != 0) runCatching {
            val json = cached(c, "ep_${it.tmdb}_${it.season}_${it.episode}") { tmdb(c, "/tv/${it.tmdb}/season/${it.season}/episode/${it.episode}") }
            json?.let { j -> JSONObject(j).optString("still_path").ifEmpty { null } }
        }.getOrNull() else null
        // Shows: the episode still (+ logo). Movies/shows without one: studio key art (already titled), else clean art + logo.
        val key = if (still == null) runCatching { keyArtFor(c, it) }.getOrNull() else null
        when {
            still != null -> it.copy(backdrop = still, logo = logo)
            key != null -> it.copy(backdrop = key, logo = null)
            else -> it.copy(backdrop = clean ?: it.backdrop, logo = logo)
        }
    }

    /** TMDB details for an id (cached per id): poster, backdrop, overview, rating, year. */
    private fun metaFor(c: Context, type: String, id: Int?): JSONObject? {
        if (id == null || id == 0 || tmdbKey(c).isEmpty()) return null
        val t = if (type == "movie") "movie" else "tv"
        val json = cached(c, "meta_${t}_$id") { tmdb(c, "/$t/$id") } ?: return null
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
        // TMDB has no overview in every language: borrow the English one rather than show nothing.
        if (L.on && o.optString("overview").isBlank())
            cached(c, "meta_en_${t}_$id") { tmdb(c, "/$t/$id", localize = false) }?.let { e ->
                runCatching { JSONObject(e).optString("overview") }.getOrNull()?.takeIf { it.isNotBlank() }?.let { o.put("overview", it) } }
        return o
    }

    private fun imdbFor(c: Context, it: Item): String? {
        if (it.imdb != null) return it.imdb
        val t = if (it.type == "movie") "movie" else "tv"
        val json = cached(c, "ext_${t}_${it.tmdb}") { tmdb(c, "/$t/${it.tmdb}/external_ids") } ?: return null
        return runCatching { JSONObject(json).optString("imdb_id").ifEmpty { null } }.getOrNull()
    }

    // ------------------------------------------------------------ Trakt

    private fun traktHeaders(c: Context) = mapOf("trakt-api-version" to "2", "trakt-api-key" to traktId(c),
        "Authorization" to "Bearer " + p(c).getString(TTOK, ""))

    private fun trakt(c: Context, path: String): String? {
        if (!traktSignedIn(c)) return null
        refreshIfNeeded(c)
        val (code, text) = http("https://api.trakt.tv$path", headers = traktHeaders(c))
        return if (code in 200..299) text else null
    }

    private fun refreshIfNeeded(c: Context) {
        if (System.currentTimeMillis() < p(c).getLong(TEXP, Long.MAX_VALUE) - 86_400_000L) return
        val body = JSONObject().put("refresh_token", p(c).getString(TREF, "")).put("client_id", traktId(c))
            .put("redirect_uri", "urn:ietf:wg:oauth:2.0:oob").put("grant_type", "refresh_token")
            .apply { if (traktSecret(c).isNotEmpty()) put("client_secret", traktSecret(c)) }
        val (code, text) = http("https://api.trakt.tv/oauth/token", "POST", body.toString())
        if (code in 200..299) runCatching { saveToken(c, JSONObject(text)) }
    }

    private fun saveToken(c: Context, o: JSONObject) = p(c).edit().putString(TTOK, o.getString("access_token"))
        .putString(TREF, o.optString("refresh_token")).putLong(TEXP, (o.optLong("created_at") + o.optLong("expires_in")) * 1000).apply()

    /** Device sign-in step 1: returns (user_code, verification_url, device_code, interval s, expires s). */
    fun deviceCode(c: Context): JSONObject {
        val (code, text) = http("https://api.trakt.tv/oauth/device/code", "POST", JSONObject().put("client_id", traktId(c)).toString())
        if (code !in 200..299) throw IllegalStateException("Trakt said $code: ${text.take(120)}")
        return JSONObject(text)
    }

    /** Device sign-in step 2 (poll). Returns true when signed in, false while pending; throws when it failed/expired. */
    fun pollToken(c: Context, deviceCode: String): Boolean {
        // New Trakt apps (PKCE) have no secret: send it only if we have one.
        val body = JSONObject().put("code", deviceCode).put("client_id", traktId(c)).apply { if (traktSecret(c).isNotEmpty()) put("client_secret", traktSecret(c)) }
        val (code, text) = http("https://api.trakt.tv/oauth/device/token", "POST", body.toString())
        return when (code) {
            200 -> { saveToken(c, JSONObject(text)); clearCache(c); true }
            400, 429 -> false // pending / slow down
            else -> throw IllegalStateException(when (code) { 404 -> "Invalid code"; 409 -> "Code already used"; 410 -> "Code expired"; 418 -> "You declined"; else -> "Trakt error $code" })
        }
    }

    fun continueWatching(c: Context): List<Item> {
        val paused = note(merge(merge(runCatching { continueWatching0(c) }.getOrDefault(emptyList()), runCatching { Jellyfin.resume(c) }.getOrDefault(emptyList())),
            runCatching { Plex.resume(c) }.getOrDefault(emptyList())))
        // Shows you're partway through but have no paused episode (you finished the last one): their next episode,
        // like Trakt's own Continue watching. Sorted in by when you last watched.
        val next = runCatching { upNext(c) }.getOrDefault(emptyList()).filter { n -> paused.none { same(it, n) } }
        return (paused + next).withIndex().sortedWith(compareByDescending<IndexedValue<Item>> { it.value.at }.thenBy { it.index }).map { it.value }
            .filter { hideKey(it) !in hidden(c) }
    }

    /**
     * Two sources together (Trakt, Jellyfin, Plex), newest first. A title in both shows once: the first source's
     * card, which also remembers the other's Jellyfin / Plex id so it can open there.
     */
    private fun merge(trakt: List<Item>, jelly: List<Item>): List<Item> {
        if (jelly.isEmpty()) return trakt
        if (trakt.isEmpty()) return jelly
        val left = jelly.toMutableList()
        val both = trakt.map { t ->
            val j = left.firstOrNull { j -> same(t, j) && (t.type == "movie" || (t.season == j.season && t.episode == j.episode) || t.season == 0) }
            if (j != null) { left.remove(j); t.copy(jf = j.jf ?: t.jf, px = j.px ?: t.px, pxOffset = if (j.px != null) j.pxOffset else t.pxOffset, at = maxOf(t.at, j.at)) } else t
        }
        // Trakt items keep their own order when neither side knows a time.
        return (both + left).withIndex().sortedWith(compareByDescending<IndexedValue<Item>> { it.value.at }.thenBy { it.index }).map { it.value }
    }
    @Volatile var lastPlaybackCount = 0
    private fun continueWatching0(c: Context): List<Item> {
        // Short cache: what you just paused in Nuvio should appear when you come back to Home.
        // All of them: Trakt doesn't return newest first, and each half-watched episode is its own entry, so a
        // limit dropped recent shows (Succession, Spy x Family were on Trakt but not here). Sorted here instead.
        val json = cached(c, "playback3", 60_000L) { trakt(c, "/sync/playback?page=1&limit=100") } ?: return emptyList()
        val arr = JSONArray(json)
        lastPlaybackCount = arr.length()
        return (0 until arr.length()).map { arr.getJSONObject(it) }.sortedByDescending { when_(it) }.mapNotNull { o ->
            val pct = o.optDouble("progress", 0.0).toInt()
            if (o.optString("type") == "movie") {
                val m = o.getJSONObject("movie"); val ids = m.getJSONObject("ids")
                Item(m.optString("title"), "${pct}% watched", "movie", ids.optString("imdb").ifEmpty { null }, ids.optInt("tmdb"), null, pct, playbackId = o.optLong("id"), at = when_(o))
            } else {
                val s = o.optJSONObject("show") ?: return@mapNotNull null; val e = o.optJSONObject("episode") ?: return@mapNotNull null
                val ids = s.getJSONObject("ids")
                Item(s.optString("title"), "S%dE%d · %d%%".format(e.optInt("season"), e.optInt("number"), pct), "series",
                    ids.optString("imdb").ifEmpty { null }, ids.optInt("tmdb"), null, pct, season = e.optInt("season"), episode = e.optInt("number"), playbackId = o.optLong("id"), at = when_(o))
            }
        }.distinctBy { it.imdb ?: it.title }.filter { hideKey(it) !in hidden(c) }.take(30)
    }

    private fun when_(o: JSONObject) = runCatching { java.time.Instant.parse(o.optString("paused_at")).toEpochMilli() }.getOrDefault(0L)

    // ---- removing titles from Continue watching
    private const val HIDDEN = "disc_cw_hidden"
    private fun hideKey(it: Item) = it.imdb ?: "${it.type}:${it.title}"
    fun hidden(c: Context): Set<String> = p(c).getStringSet(HIDDEN, emptySet())!!

    /** Hides the title on this Home only (Trakt and Nuvio keep it). */
    fun hideHere(c: Context, it: Item) { p(c).edit().putStringSet(HIDDEN, hidden(c) + hideKey(it)).apply() }
    fun unhideAll(c: Context) = p(c).edit().remove(HIDDEN).apply()

    /** Removes the paused position from Trakt (so other Trakt apps drop it too). Blocking; returns an error or null. */
    fun removeFromTrakt(c: Context, it: Item): String? {
        if (it.playbackId == 0L) return "Not from Trakt"
        return runCatching {
            refreshIfNeeded(c)
            val (code, text) = http("https://api.trakt.tv/sync/playback/${it.playbackId}", "DELETE", headers = traktHeaders(c))
            if (code !in 200..299) return "Trakt said $code ${text.take(80)}"
            cacheFile(c, "playback3").delete(); null
        }.getOrElse { "Couldn't reach Trakt" }
    }

    fun upNext(c: Context): List<Item> {
        val trakt = runCatching { upNext0(c) }.getOrDefault(emptyList())
        val jelly = runCatching { Jellyfin.nextUp(c) }.getOrDefault(emptyList()) + runCatching { Plex.nextUp(c) }.getOrDefault(emptyList())
        // Jellyfin's next episode of a show Trakt already lists: Trakt's card, with the Jellyfin id to open it.
        val left = jelly.toMutableList()
        val both = trakt.map { t -> left.firstOrNull { j -> same(t, j) }?.let { j -> left.remove(j)
            if (t.season == j.season && t.episode == j.episode) t.copy(jf = j.jf ?: t.jf, px = j.px ?: t.px) else t } ?: t }
        // A show both servers list: once.
        return note(both + left.distinctBy { "${it.imdb ?: it.title}:${it.season}:${it.episode}" })
    }
    private fun upNext0(c: Context): List<Item> {
        val hist = cached(c, "history", 15 * 60_000L) { trakt(c, "/sync/history/episodes?limit=60") } ?: return emptyList()
        val arr = JSONArray(hist)
        // Newest first, with when each show was last watched (so they sort in with paused titles).
        val latest = (0 until arr.length()).map { arr.getJSONObject(it) }.distinctBy { it.getJSONObject("show").getJSONObject("ids").optInt("trakt") }.take(12)
        return latest.mapNotNull { h ->
            val s = h.getJSONObject("show")
            val watchedAt = runCatching { java.time.Instant.parse(h.optString("watched_at")).toEpochMilli() }.getOrDefault(0L)
            val ids = s.getJSONObject("ids"); val tid = ids.optInt("trakt")
            val prog = cached(c, "prog_$tid", 15 * 60_000L) { trakt(c, "/shows/$tid/progress/watched?hidden=false&specials=false") } ?: return@mapNotNull null
            val next = JSONObject(prog).optJSONObject("next_episode") ?: return@mapNotNull null
            Item(s.optString("title"), "Next: S${next.optInt("season")}E${next.optInt("number")}", "series",
                ids.optString("imdb").ifEmpty { null }, ids.optInt("tmdb"), null, season = next.optInt("season"), episode = next.optInt("number"), at = watchedAt)
        }
    }

    /** Fills in artwork, summary, rating and year for Trakt items (from TMDB). */
    fun withPosters(c: Context, items: List<Item>) = items.map {
        val m = metaFor(c, it.type, it.tmdb) ?: return@map it
        val date = m.optString(if (it.type == "movie") "release_date" else "first_air_date")
        // copy(): keeps season/episode, the Trakt playback id and the Jellyfin id.
        it.copy(poster = it.poster ?: m.optString("poster_path").ifEmpty { null }, backdrop = m.optString("backdrop_path").ifEmpty { null },
            overview = m.optString("overview"), rating = m.optDouble("vote_average", 0.0), year = date.take(4))
    }

    // ------------------------------------------------------------ picker and pause card

    /** Your Trakt watchlist (movies and shows), newest first. */
    fun watchlist(c: Context): List<Item> {
        if (!traktSignedIn(c)) return emptyList()
        val json = cached(c, "watchlist", 30 * 60_000L) {
            trakt(c, "/sync/watchlist?sort_by=added&sort_how=desc&limit=100")?.also { t ->
                runCatching { val a = JSONArray(t); traktLog(c, "watchlist read: ${a.length()} items, " +
                    (0 until a.length()).groupingBy { i -> a.getJSONObject(i).optString("type") }.eachCount()) }
            }
        } ?: return emptyList()
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).map { arr.getJSONObject(it) }.mapNotNull { o ->
            val isMovie = o.optString("type") == "movie"
            val m = o.optJSONObject(if (isMovie) "movie" else "show") ?: return@mapNotNull null
            val ids = m.getJSONObject("ids")
            Item(m.optString("title"), m.optInt("year").takeIf { it > 0 }?.toString() ?: "", if (isMovie) "movie" else "series",
                ids.optString("imdb").ifEmpty { null }, ids.optInt("tmdb"), null, year = m.optInt("year").takeIf { it > 0 }?.toString() ?: "")
        }
    }

    // ------------------------------------------------------------ Trakt: your watchlist, ratings and history

    /** Same title? (tmdb id, else IMDb id; movie vs show must match.) */
    fun same(a: Item, b: Item) = (a.type == "movie") == (b.type == "movie") &&
        (((a.tmdb ?: 0) > 0 && a.tmdb == b.tmdb) || (a.imdb != null && a.imdb == b.imdb))

    private fun ref(it: Item) = JSONObject().put("ids", JSONObject().apply {
        if ((it.tmdb ?: 0) > 0) put("tmdb", it.tmdb); it.imdb?.let { i -> put("imdb", i) }
    })
    private fun listOf1(it: Item, o: JSONObject) = JSONObject().put(if (it.type == "movie") "movies" else "shows", JSONArray().put(o))

    /** Short log of what Lanterna changed on Trakt: Android/data/app.lanterna/files/trakt.log (logcat is off here). */
    fun traktLog(c: Context, msg: String) = runCatching {
        if (!Diagnostics.on) return@runCatching // viewing history: only kept when you turn Diagnostics on
        val f = File(c.getExternalFilesDir(null), "trakt.log")
        if (f.length() > 64_000) f.writeText(f.readLines().takeLast(200).joinToString("\n") + "\n")
        f.appendText(java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date()) + "  " + msg + "\n")
    }

    /** POST to Trakt. Blocking; returns an error or null. Trakt answers 201 even when it couldn't match the title,
     *  listing it under "not_found" — that counts as an error here. */
    private fun traktPost(c: Context, path: String, body: JSONObject): String? {
        if (!traktSignedIn(c)) return "Sign in to Trakt first (Settings → Movies & shows)"
        refreshIfNeeded(c)
        val (code, text) = runCatching { http("https://api.trakt.tv$path", "POST", body.toString(), traktHeaders(c)) }
            .getOrElse { traktLog(c, "POST $path failed: ${it.message}"); return "No connection to Trakt" }
        traktLog(c, "POST $path ${body.toString().take(160)} -> $code ${text.take(300)}")
        if (code !in 200..299) return "Trakt said $code ${text.take(60)}"
        val missing = runCatching { JSONObject(text).optJSONObject("not_found") }.getOrNull()
        val notFound = missing?.keys()?.asSequence()?.any { k -> (missing.optJSONArray(k)?.length() ?: 0) > 0 } == true
        return if (notFound) "Trakt couldn't find this title" else null
    }

    /** TMDB keyword ids for a word ("broadway" → broadway, broadway musical…). Cached. Blocking. */
    fun keywordIds(c: Context, word: String): List<Int> {
        val json = cached(c, "kw_" + word.lowercase().hashCode().toUInt().toString(16), 7 * 86_400_000L) {
            tmdb(c, "/search/keyword?query=" + Uri.encode(word), localize = false)
        } ?: return emptyList()
        val arr = runCatching { JSONObject(json).optJSONArray("results") }.getOrNull() ?: return emptyList()
        val w = word.lowercase()
        return (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { o -> o.optString("name").lowercase().let { n -> n == w || n.startsWith("$w ") || n.endsWith(" $w") || n.contains(" $w ") } }
            .take(6).map { it.optInt("id") }
    }

    fun onWatchlist(c: Context, it: Item) = watchlist(c).any { w -> same(w, it) }

    /** Adds to / removes from your Trakt watchlist. Blocking; returns an error or null. */
    fun setWatchlist(c: Context, it: Item, on: Boolean): String? =
        traktPost(c, if (on) "/sync/watchlist" else "/sync/watchlist/remove", listOf1(it, ref(it)))
            .also { e -> if (e == null) cacheFile(c, "watchlist").delete() }

    private fun ratingsKey(it: Item) = if (it.type == "movie") "movies" else "shows"

    /** Your Trakt rating 1–10, or 0 if not rated. Blocking. */
    fun myRating(c: Context, it: Item): Int {
        if (!traktSignedIn(c)) return 0
        val k = ratingsKey(it)
        val json = cached(c, "ratings_$k", 6 * 3600_000L) { trakt(c, "/sync/ratings/$k") } ?: return 0
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return 0
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i); val m = o.optJSONObject(if (it.type == "movie") "movie" else "show") ?: continue
            val ids = m.optJSONObject("ids") ?: continue
            val x = Item(m.optString("title"), "", it.type, ids.optString("imdb").ifEmpty { null }, ids.optInt("tmdb"), null)
            if (same(x, it)) return o.optInt("rating")
        }
        return 0
    }

    /** Rates 1–10 on Trakt (0 = remove your rating). Blocking; returns an error or null. */
    fun rate(c: Context, it: Item, stars: Int): String? =
        (if (stars <= 0) traktPost(c, "/sync/ratings/remove", listOf1(it, ref(it)))
         else traktPost(c, "/sync/ratings", listOf1(it, ref(it).put("rating", stars))))
            .also { e -> if (e == null) cacheFile(c, "ratings_${ratingsKey(it)}").delete() }

    fun movieWatched(c: Context, it: Item) = (it.tmdb ?: 0) > 0 && "movie:${it.tmdb}" in watched(c).first

    /** Adds a movie, or one episode of a show ([season]/[episode] > 0), to your Trakt history now. Blocking. */
    fun markWatched(c: Context, it: Item, season: Int = 0, episode: Int = 0): String? {
        val o = ref(it)
        if (it.type != "movie") {
            if (season <= 0 || episode <= 0) return "Pick an episode in your movie app to mark a show"
            o.put("seasons", JSONArray().put(JSONObject().put("number", season).put("episodes", JSONArray().put(JSONObject().put("number", episode)))))
        }
        return traktPost(c, "/sync/history", listOf1(it, o)).also { e ->
            if (e == null) listOf("watched_movie", "watched_series", "history").forEach { n -> cacheFile(c, n).delete() }
        }
    }

    /** Was this movie / episode added to your Trakt history in the last [hours] (by Nuvio, Stremio…)? Blocking; null = couldn't check. */
    fun inRecentHistory(c: Context, it: Item, season: Int = 0, episode: Int = 0, hours: Int = 12): Boolean? {
        val since = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date(System.currentTimeMillis() - hours * 3600_000L))
        val kind = if (it.type == "movie") "movies" else "episodes"
        val json = trakt(c, "/sync/history/$kind?start_at=$since&limit=50") ?: return null
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return null
        val want = it
        return (0 until arr.length()).map { i -> arr.getJSONObject(i) }.any { o ->
            val m = o.optJSONObject(if (want.type == "movie") "movie" else "show") ?: return@any false
            val ids = m.optJSONObject("ids") ?: return@any false
            val x = Item(m.optString("title"), "", want.type, ids.optString("imdb").ifEmpty { null }, ids.optInt("tmdb"), null)
            if (!same(x, want)) return@any false
            if (want.type == "movie") true
            else o.optJSONObject("episode")?.let { e -> e.optInt("season") == season && e.optInt("number") == episode } ?: false
        }
    }

    /** TMDB search for movies and shows, best matches first. Blocking. */
    fun searchAll(c: Context, q: String): List<Item> {
        if (q.isBlank() || tmdbKey(c).isEmpty()) return emptyList()
        val json = tmdb(c, "/search/multi?include_adult=false&query=" + Uri.encode(q.trim()), localize = false) ?: return emptyList()
        val arr = runCatching { JSONObject(json).optJSONArray("results") }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).map { i -> arr.getJSONObject(i) }.filter { o -> o.optString("media_type") in listOf("movie", "tv") }.map { o ->
            val movie = o.optString("media_type") == "movie"
            val date = o.optString(if (movie) "release_date" else "first_air_date")
            Item(o.optString(if (movie) "title" else "name"), date.take(4), if (movie) "movie" else "series", null, o.optInt("id"),
                o.optString("poster_path").ifEmpty { null }, -1, o.optString("backdrop_path").ifEmpty { null }, o.optString("overview"),
                o.optDouble("vote_average", 0.0), date.take(4))
        }
    }

    /** Number of episodes in a season, and the show's last season number (from TMDB). Blocking; null if unknown. */
    fun seasonInfo(c: Context, it: Item, season: Int): Pair<Int, Int>? {
        val m = metaFor(c, "series", it.tmdb) ?: return null
        val seasons = m.optJSONArray("seasons") ?: return null
        val list = (0 until seasons.length()).map { i -> seasons.getJSONObject(i) }.filter { o -> o.optInt("season_number") > 0 }
        val count = list.firstOrNull { it.optInt("season_number") == season }?.optInt("episode_count") ?: return null
        return count to (list.maxOfOrNull { it.optInt("season_number") } ?: season)
    }

    /** Titles you've already watched on Trakt: tmdb ids ("movie:123" / "series:456") and names. */
    fun watched(c: Context): Pair<Set<String>, List<String>> {
        if (!traktSignedIn(c)) return emptySet<String>() to emptyList()
        val ids = mutableSetOf<String>(); val names = mutableListOf<String>()
        for ((path, type, key) in listOf(Triple("/sync/watched/movies", "movie", "movie"), Triple("/sync/watched/shows", "series", "show"))) {
            val json = cached(c, "watched_$type", 6 * 3600_000L) { trakt(c, path) } ?: continue
            val arr = runCatching { JSONArray(json) }.getOrNull() ?: continue
            for (i in 0 until arr.length()) {
                val m = arr.getJSONObject(i).optJSONObject(key) ?: continue
                m.optJSONObject("ids")?.optInt("tmdb")?.takeIf { it > 0 }?.let { ids += "$type:$it" }
                names += m.optString("title")
            }
        }
        return ids to names
    }

    /** TMDB search for an exact title (+ year); null unless the name really matches. */
    fun search(c: Context, title: String, year: String?, type: String?): Item? {
        if (tmdbKey(c).isEmpty()) return null
        val path = when (type) { "movie" -> "/search/movie"; "series" -> "/search/tv"; else -> "/search/multi" }
        val json = tmdb(c, "$path?include_adult=false&query=" + Uri.encode(title), localize = false) ?: return null
        val arr = JSONObject(json).optJSONArray("results") ?: return null
        val q = norm(title).removePrefix("the ")
        fun name(o: JSONObject) = o.optString("title").ifEmpty { o.optString("name") }
        fun date(o: JSONObject) = o.optString("release_date").ifEmpty { o.optString("first_air_date") }
        val hits = (0 until arr.length()).map { arr.getJSONObject(it) }
            .filter { type != null || it.optString("media_type") in listOf("movie", "tv") }
            .filter { likeness(q, norm(name(it)).removePrefix("the ")) >= 0.8 }
        val best = hits.firstOrNull { year.isNullOrBlank() || date(it).startsWith(year) } ?: hits.firstOrNull() ?: return null
        val t = type ?: if (best.optString("media_type") == "movie") "movie" else "series"
        return Item(name(best), date(best).take(4), t, null, best.optInt("id"), best.optString("poster_path").ifEmpty { null }, year = date(best).take(4))
    }

    /** TMDB /discover for the picker: [t] = "movie" or "tv", [query] = the filter part. Cached 3 h. Blocking. */
    fun discover(c: Context, t: String, query: String): List<Item> {
        val json = cached(c, "disc_${t}_" + query.hashCode().toUInt().toString(16)) { tmdb(c, "/discover/$t?include_adult=false&$query") } ?: return emptyList()
        val arr = runCatching { JSONObject(json).optJSONArray("results") }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).map { arr.getJSONObject(it) }.map { o ->
            val date = o.optString(if (t == "movie") "release_date" else "first_air_date")
            Item(o.optString(if (t == "movie") "title" else "name"), date.take(4), if (t == "movie") "movie" else "series",
                null, o.optInt("id"), o.optString("poster_path").ifEmpty { null }, -1,
                o.optString("backdrop_path").ifEmpty { null }, o.optString("overview"), o.optDouble("vote_average", 0.0), date.take(4))
        }
    }

    /** TMDB details (genres, runtime, tagline…) for a title. */
    fun meta(c: Context, it: Item): JSONObject? = metaFor(c, it.type, it.tmdb)

    /** Top cast names. */
    fun cast(c: Context, it: Item, n: Int = 5): List<String> {
        val id = it.tmdb ?: return emptyList(); if (id == 0) return emptyList()
        val t = if (it.type == "movie") "movie" else "tv"
        val json = cached(c, "cast_${t}_$id") { tmdb(c, "/$t/$id/" + if (t == "tv") "aggregate_credits" else "credits") } ?: return emptyList()
        val a = runCatching { JSONObject(json).optJSONArray("cast") }.getOrNull() ?: return emptyList()
        return (0 until minOf(n, a.length())).map { a.getJSONObject(it).optString("name") }.filter { it.isNotBlank() }
    }

    // ------------------------------------------------------------ open in Nuvio

    private fun norm(x: String) = x.lowercase().replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()

    /**
     * Voice: finds a movie/show by spoken name. Your Continue watching / Up next first (so "continue the bear"
     * hits the show you're on), then TMDB search. [kind] = "movie", "series" or null. Blocking.
     */
    fun findTitle(c: Context, spoken: String, kind: String?): Item? {
        lookup(c, spoken, kind)?.let { return it }
        // "Jailer 1", "Dune one": try again without a trailing number.
        val bare = spoken.replace(Regex("\\s+(?:\\d+|one|two|three|part \\w+)$", RegexOption.IGNORE_CASE), "").trim()
        return if (bare != spoken.trim() && bare.isNotEmpty()) lookup(c, bare, kind) else null
    }

    private fun lookup(c: Context, spoken: String, kind: String?): Item? {
        val q = norm(spoken).removePrefix("the ").ifEmpty { return null }
        val mine = runCatching { continueWatching(c) + upNext(c) }.getOrDefault(emptyList())
        mine.firstOrNull { (kind == null || it.type == kind) && norm(it.title).removePrefix("the ") == q }?.let { return it }
        // Near-misses of what's on Home ("panheimer" → Oppenheimer): your titles first, then trending.
        val pool = mine + seenItems.values.filter { s -> mine.none { it.title == s.title } }
        fun close(min: Double) = pool.filter { kind == null || it.type == kind }
            .map { it to likeness(q, norm(it.title).removePrefix("the ")) }.filter { it.second >= min }.maxByOrNull { it.second }?.first
        close(0.75)?.let { return it }
        if (tmdbKey(c).isEmpty()) return close(0.6)
        val path = when (kind) { "movie" -> "/search/movie"; "series" -> "/search/tv"; else -> "/search/multi" }
        val json = tmdb(c, "$path?include_adult=false&query=" + Uri.encode(spoken), localize = false) ?: return null
        val arr = JSONObject(json).optJSONArray("results") ?: return null
        val hits = (0 until arr.length()).map { arr.getJSONObject(it) }.filter { o ->
            when (kind) { "movie", "series" -> true; else -> o.optString("media_type") in listOf("movie", "tv") }
        }.take(8)
        fun type(o: JSONObject) = when (kind) { "movie" -> "movie"; "series" -> "series"; else -> if (o.optString("media_type") == "movie") "movie" else "series" }
        fun name(o: JSONObject) = o.optString("title").ifEmpty { o.optString("name") }
        // An exact name match wins over TMDB's order (e.g. "dune" → Dune, not a documentary about it).
        val best = hits.filter { norm(name(it)).removePrefix("the ") == q }.maxByOrNull { it.optDouble("popularity", 0.0) } ?: hits.firstOrNull() ?: return close(0.6)
        val date = best.optString("release_date").ifEmpty { best.optString("first_air_date") }
        return Item(name(best), date.take(4), type(best), null, best.optInt("id"), best.optString("poster_path").ifEmpty { null })
    }

    /** 0..1: how alike two titles are, ignoring spaces (edit distance). */
    private fun likeness(a0: String, b0: String): Double {
        val a = a0.replace(" ", ""); val b = b0.replace(" ", "")
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = d[0]; d[0] = i
            for (j in 1..b.length) { val t = d[j]; d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1); prev = t }
        }
        return 1.0 - d[b.length].toDouble() / maxOf(a.length, b.length)
    }

    // ------------------------------------------------------------ which app opens titles

    private const val PLAYER = "open_titles_in"
    private fun nuvioUri(type: String, imdb: String) = Uri.parse("nuvio://detail/$type/$imdb")
    /**
     * Stremio's own detail link (also understood by Nuvio). Movies repeat the id as the video id; for an episode the
     * video id is "imdb:season:episode", which opens that episode's streams directly. (Nuvio ignores the episode
     * part and shows its own "Resume SxEy" button instead.)
     */
    private fun stremioUri(type: String, imdb: String, season: Int = 0, episode: Int = 0) = Uri.parse("stremio:///detail/$type/$imdb" +
        when { type == "movie" -> "/$imdb"; season > 0 && episode > 0 -> "/$imdb:$season:$episode"; else -> "" })
    private fun handles(c: Context, pkg: String?, uri: Uri) =
        c.packageManager.queryIntentActivities(Intent(Intent.ACTION_VIEW, uri).apply { if (pkg != null) setPackage(pkg) }, 0)

    /** Installed apps that can open a movie/show page from its IMDb id (Nuvio, Stremio, …): package → name. */
    fun players(c: Context): List<Pair<String, String>> =
        (handles(c, null, nuvioUri("movie", "tt0111161")) + handles(c, null, stremioUri("movie", "tt0111161")))
            .map { it.activityInfo.packageName }.distinct().filter { it != c.packageName }
            .map { it to label(c, it) } +
            // Jellyfin opens titles your server has (found by IMDb/TMDB id); others fall back to the next app.
            (if (Jellyfin.on(c) && Jellyfin.installed(c)) listOf(Jellyfin.PKG to label(c, Jellyfin.PKG)) else emptyList()) +
            (if (Plex.on(c) && Plex.installed(c)) listOf(Plex.PKG to label(c, Plex.PKG)) else emptyList())

    fun label(c: Context, pkg: String) = Apps.list(c).firstOrNull { it.first == pkg }?.second
        ?: runCatching { c.packageManager.getApplicationLabel(c.packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)

    /** The chosen app if it's still installed, else Nuvio, else the first app that can. Null = none installed. */
    fun player(c: Context): String? {
        val all = players(c).map { it.first }
        return p(c).getString(PLAYER, null)?.takeIf { it in all } ?: "com.nuvio.tv".takeIf { it in all } ?: all.firstOrNull()
    }
    fun setPlayer(c: Context, pkg: String) = p(c).edit().putString(PLAYER, pkg).apply()
    fun playerName(c: Context) = player(c)?.let { label(c, it) } ?: "no app"

    fun titleIntentForTest(c: Context) = titleIntent(c, "movie", "tt0111161")
    private fun titleIntent(c: Context, type: String, imdb: String, season: Int = 0, episode: Int = 0): Intent? {
        val servers = setOf(Jellyfin.PKG, Plex.PKG)
        val pkg = player(c)?.takeIf { it !in servers } ?: players(c).map { it.first }.firstOrNull { it !in servers } ?: return null
        val uri = if (handles(c, pkg, nuvioUri(type, imdb)).isNotEmpty()) nuvioUri(type, imdb) else stremioUri(type, imdb, season, episode)
        // Nuvio (single-top) ignores a second link while its screen is open: a new search kept showing the last title.
        // Start its screen afresh with the new title instead.
        return Intent(Intent.ACTION_VIEW, uri).setPackage(pkg).apply { if (pkg == "com.nuvio.tv") addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK) }
    }

    /** Opens the title's page in the chosen app from any context (voice). Blocking; returns an error or null. */
    fun openTitle(c: Context, it: Item): String? {
        // Jellyfin: when it's the chosen app, or the title only came from your Jellyfin server (that's where its progress is).
        // Plex: chosen, or the title only came from your Plex server.
        if (Plex.installed(c) && (player(c) == Plex.PKG || (it.px != null && it.playbackId == 0L && it.jf == null))) {
            // On your server (or from it): its page in Plex. Not on your server: the next app (Nuvio…).
            val f = runCatching { Plex.find(c, it) }.getOrNull()
            if (f != null) return Plex.open(c, it)
            if (it.imdb == null && it.tmdb == null) return "Couldn't find “${it.title}” on your Plex server"
        }
        if (Jellyfin.installed(c) && (player(c) == Jellyfin.PKG || (it.jf != null && it.playbackId == 0L))) {
            val id = runCatching { Jellyfin.find(c, it) }.getOrNull()
            if (id != null) return Jellyfin.open(c, id)
            if (it.imdb == null && it.tmdb == null) return "Couldn't find “${it.title}” on your Jellyfin server"
        }
        val imdb = runCatching { imdbFor(c, it) }.getOrNull() ?: return "Couldn't find “${it.title}” on IMDb"
        val i = titleIntent(c, it.type, imdb, it.season, it.episode)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) ?: return "No app installed that opens movies (Nuvio, Stremio…)"
        return runCatching { c.startActivity(i); null }.getOrElse { "${playerName(c)} didn't open" }
    }

    fun open(a: Activity, it: Item) {
        if (it.type == YouTube.TYPE) { YouTube.open(a, it); return }
        io.execute {
            val err = openTitle(a, it)
            if (err != null) main.post { Ui.toast(a, err) }
        }
    }

    // ------------------------------------------------------------ posters

    private val mem = object : LruCache<String, Bitmap>(16 * 1024 * 1024) { override fun sizeOf(k: String, b: Bitmap) = b.byteCount }
    /** Separate thread for images so artwork never waits behind API calls. */
    private val img = Executors.newFixedThreadPool(2)
    /** Frees decoded posters (Android is short of RAM, e.g. Stremio playing). They reload from disk. */
    fun trimImages() = mem.evictAll()

    /** TMDB image at [size] (w185 posters, w300 card art, w780 spotlight) into [into]; [fade] animates it in. */
    fun poster(c: Context, path: String?, into: ImageView, size: String = "w185", fade: Boolean = false, targetW: Int = 0, minScale: Float = 1.5f) {
        if (path == null) { into.setImageDrawable(null); into.tag = null; return }
        val key = size + path
        into.tag = key
        mem.get(key)?.let { into.setImageBitmap(it)
            // Already loaded: Smooth/Cinematic still animate it in (Classic shows it at once, as before).
            if (fade && Motion.fancy(c)) { into.alpha = 0f; Motion.artIn(c, into) } else into.alpha = 1f
            return }
        if (fade) into.alpha = 0f
        img.execute {
            // Full URLs (YouTube thumbnails) may list fallbacks "a|b": the first that downloads wins.
            val web = path.startsWith("https://") || path.startsWith("http://")   // http: your own Jellyfin server
            // TMDB paths look like "/abc123.jpg"; anything else (e.g. "../") must not reach the file system.
            if (!web && !Regex("^/[A-Za-z0-9._-]+$").matches(path)) return@execute
            val f = (if (web) File(c.cacheDir, "posters/web/" + Integer.toHexString(path.hashCode()) + ".jpg")
                else File(c.cacheDir, "posters/$size/" + path.trim('/'))).apply { parentFile?.mkdirs() }
            if (!f.exists()) (if (web) path.split('|') else listOf("https://image.tmdb.org/t/p/$size$path")).firstOrNull { u ->
                runCatching { URL(u).openStream().use { input -> f.outputStream().use { input.copyTo(it) } }; true }
                    .getOrElse { f.delete(); false }
            }
            // Decode at (about) the size shown: halve while still at least 1.5x the target width.
            var sample = 1
            if (targetW > 0) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(f.path, bounds)
                while (bounds.outWidth / (sample * 2) >= targetW * minScale) sample *= 2
            }
            val logo = path.endsWith(".png") // TMDB logos are PNG (posters/backdrops are JPG): keep transparency
            val b = runCatching { BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply {
                inPreferredConfig = if (logo) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565; inSampleSize = sample }) }.getOrNull() ?: return@execute
            mem.put(key, b)
            main.post {
                if (into.tag != key) return@post
                into.setImageBitmap(b)
                if (fade) Motion.artIn(c, into) else into.alpha = 1f
            }
        }
    }
}

/** Trakt device sign-in: shows a short code; you enter it at trakt.tv/activate on your phone. */
class TraktLoginActivity : Page() {
    private val h = Handler(Looper.getMainLooper())
    @Volatile private var stop = false
    private var status = "Getting a code…"
    private var msg: android.widget.TextView? = null
    /** The page to open on the phone (shown as a QR code too), and whether only "Try again" is left. */
    private var url: String? = null
    private var failed = false

    private fun show(t: String) = h.post { status = t; msg?.text = t }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        start()
    }

    /** An expired code is replaced by itself (twice); after that, or on an error, a Try again button appears. */
    private fun start(attempt: Int = 0) {
        Discover.io.execute {
            try {
                val d = Discover.deviceCode(this)
                url = d.optString("verification_url").ifEmpty { null }
                show("On your phone, open\n\n    ${d.optString("verification_url")}\n\nand enter the code\n\n    ${d.optString("user_code")}\n\nThis page closes by itself when you're signed in.")
                h.post { if (!isFinishing) refresh() }
                val end = System.currentTimeMillis() + d.optLong("expires_in", 600) * 1000
                while (!stop && System.currentTimeMillis() < end) {
                    Thread.sleep(d.optLong("interval", 5) * 1000)
                    if (Discover.pollToken(this, d.getString("device_code"))) { h.post { Ui.toast(this, "Signed in to Trakt"); finish() }; return@execute }
                }
                if (stop) return@execute
                if (attempt < 2) { show("The code expired. Getting a new one…"); start(attempt + 1) }
                else { failed = true; show("The code expired."); h.post { if (!isFinishing) refresh() } }
            } catch (t: Throwable) { failed = true; show("Couldn't sign in: ${t.message}"); h.post { if (!isFinishing) refresh() } }
        }
    }

    override fun build() {
        title("Sign in to Trakt")
        msg = Ui.text(this, status, 22f, Ui.TEXT).apply { setLineSpacing(0f, 1.3f) }
        body.addView(msg)
        url?.takeIf { !failed }?.let { u ->
            runCatching { QrCode.bitmap(u, 8) }.getOrNull()?.let { bmp ->
                body.addView(android.widget.ImageView(this).apply { setImageBitmap(bmp); adjustViewBounds = true },
                    android.widget.LinearLayout.LayoutParams(dp(220), dp(220)).apply { topMargin = dp(12) })
                note("Or scan this with the phone's camera.")
            }
        }
        if (failed) button("Try again") { failed = false; url = null; status = "Getting a code…"; refresh(); start() }
    }

    override fun onDestroy() { stop = true; super.onDestroy() }
}
