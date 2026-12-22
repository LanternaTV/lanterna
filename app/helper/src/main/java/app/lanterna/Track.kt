package app.lanterna

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import org.json.JSONObject

/**
 * Trakt from Lanterna, without opening Nuvio: search movies and shows, add them to your watchlist, rate them 1–10,
 * mark them watched. After a movie or a season/series finale ends, a small sheet asks for a rating, and Lanterna adds
 * the title to your Trakt history if the player app didn't already (Nuvio and Stremio usually do).
 */
object Track {
    fun toJson(it: Discover.Item): String = JSONObject().put("title", it.title).put("sub", it.sub).put("type", it.type)
        .put("imdb", it.imdb ?: "").put("tmdb", it.tmdb ?: 0).put("poster", it.poster ?: "").put("backdrop", it.backdrop ?: "")
        .put("overview", it.overview).put("rating", it.rating).put("year", it.year).toString()

    fun fromJson(s: String): Discover.Item = JSONObject(s).let { o ->
        Discover.Item(o.optString("title"), o.optString("sub"), o.optString("type"), o.optString("imdb").ifEmpty { null },
            o.optInt("tmdb").takeIf { it > 0 }, o.optString("poster").ifEmpty { null }, -1, o.optString("backdrop").ifEmpty { null },
            o.optString("overview"), o.optDouble("rating", 0.0), o.optString("year"))
    }

    /** Opens the title sheet over whatever is on screen. [prompt] = "You finished it" line for the rating ask. */
    fun open(c: Context, it: Discover.Item, prompt: String? = null, season: Int = 0, episode: Int = 0) {
        c.startActivity(Intent(c, TitleActivity::class.java).putExtra("item", toJson(it)).putExtra("prompt", prompt)
            .putExtra("season", season).putExtra("episode", episode)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_USER_ACTION))
    }
}

// ---------------------------------------------------------------- what just finished playing

/**
 * Watches the movie apps' media sessions (Nuvio, Stremio) and decides when a title was watched to the end:
 * at least 90% of a 20 min+ video played, then the player stopped, closed, reached the end or moved to the next title.
 */
object Finished {
    private class Watch(var title: String? = null, var sub: String? = null, var dur: Long = 0, var maxPos: Long = 0,
                        var playingSince: Long = 0, var playingFrom: Long = 0, var speed: Float = 1f)
    private val watches = HashMap<String, Watch>()
    private val done = LinkedHashMap<String, Long>()
    private val main = Handler(Looper.getMainLooper())

    private fun titleOf(m: MediaMetadata?) = m?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: m?.getString(MediaMetadata.METADATA_KEY_TITLE)
    private fun subOf(m: MediaMetadata?) = m?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE) ?: m?.getString(MediaMetadata.METADATA_KEY_ARTIST)

    private fun movieApp(c: Context, pkg: String) = runCatching { Discover.players(c).any { it.first == pkg } }.getOrDefault(false)

    /** Folds the time played since the last report into the furthest position reached. */
    private fun advance(w: Watch) {
        if (w.playingSince == 0L) return
        val pos = w.playingFrom + ((SystemClock.elapsedRealtime() - w.playingSince) * w.speed).toLong()
        w.maxPos = maxOf(w.maxPos, if (w.dur > 0) minOf(pos, w.dur) else pos)
    }

    private fun qualifies(w: Watch) = w.title != null && w.dur >= 20 * 60_000L && w.maxPos >= w.dur * 0.9

    fun state(c: Context, mc: MediaController, s: PlaybackState?) {
        val pkg = mc.packageName
        if (!Discover.traktSignedIn(c) || !movieApp(c, pkg)) return
        val w = watches.getOrPut(pkg) { Watch() }
        if (w.title == null) { w.title = titleOf(mc.metadata); w.sub = subOf(mc.metadata) }
        mc.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.takeIf { it > 0 }?.let { w.dur = it }
        advance(w)
        if (s == null) return
        w.maxPos = maxOf(w.maxPos, s.position.coerceAtLeast(0))
        if (s.state == PlaybackState.STATE_PLAYING) {
            val upd = if (s.lastPositionUpdateTime > 0) s.lastPositionUpdateTime else SystemClock.elapsedRealtime()
            w.playingSince = upd; w.playingFrom = s.position; w.speed = if (s.playbackSpeed > 0) s.playbackSpeed else 1f
        } else w.playingSince = 0
        when (s.state) {
            PlaybackState.STATE_STOPPED, PlaybackState.STATE_NONE, PlaybackState.STATE_SKIPPING_TO_NEXT -> finish(c, pkg, "stopped")
            PlaybackState.STATE_PAUSED -> if (w.dur > 0 && s.position >= w.dur - 30_000) finish(c, pkg, "paused at the end")
            else -> {}
        }
    }

    fun meta(c: Context, mc: MediaController, m: MediaMetadata?) {
        val w = watches[mc.packageName] ?: return
        val t = titleOf(m) ?: return
        if (t != w.title) { advance(w); finish(c, mc.packageName, "next title"); watches[mc.packageName] = Watch(t, subOf(m)) }
    }

    fun gone(c: Context, pkg: String) { watches[pkg]?.let { advance(it); finish(c, pkg, "closed") } }

    private fun finish(c: Context, pkg: String, why: String) {
        val w = watches.remove(pkg) ?: return
        if (!qualifies(w)) return
        val key = "${w.title}|${w.sub}"
        val now = System.currentTimeMillis()
        done.entries.removeAll { now - it.value > 6 * 3600_000L }
        if (key in done) return
        done[key] = now
        PauseCard.log(c, "finished ($why): ${w.title} / ${w.sub}")
        val app = c.applicationContext
        Discover.io.execute { runCatching { handle(app, w.title!!, w.sub) }.onFailure { PauseCard.log(app, "finished: ${it.message}") } }
    }

    private val EP = Regex("(?i)\\bS(\\d{1,2})\\s*[:·.-]?\\s*E(\\d{1,3})\\b")
    private val EP2 = Regex("(?i)season\\s*(\\d{1,2}).{0,12}episode\\s*(\\d{1,3})")

    /** Works out what finished, asks for a rating when it's worth it, and fills in Trakt history if the app didn't. */
    private fun handle(c: Context, title: String, sub: String?) {
        val ep = listOfNotNull(title, sub).firstNotNullOfOrNull { s -> (EP.find(s) ?: EP2.find(s))?.groupValues?.let { it[1].toInt() to it[2].toInt() } }
        val clean = { s: String -> s.replace(EP, "").replace(EP2, "").replace(Regex("\\s*\\(\\d{4}\\)$"), "").trim(' ', '-', '·', ':') }
        val names = listOfNotNull(title, sub).map(clean).filter { it.length >= 2 }.distinct()
        val hit = names.firstNotNullOfOrNull { n -> runCatching { Discover.search(c, n, null, if (ep != null) "series" else null) }.getOrNull() } ?: run {
            PauseCard.log(c, "finished: no match for $names"); return
        }
        val it = runCatching { Discover.withPosters(c, listOf(hit)).first() }.getOrDefault(hit)
        val (season, episode) = if (it.type == "movie") 0 to 0 else ep ?: (0 to 0)
        // Ask for a rating: movies, and the last episode of a season or of the show.
        val prompt: String? = when {
            it.type == "movie" -> "You finished it. How was it?"
            season > 0 -> Discover.seasonInfo(c, it, season)?.let { (count, last) ->
                when { episode < count -> null; season >= last -> "Series finale. How was the show?"; else -> "Season $season finale. How's the show?" }
            }
            else -> null
        }
        PauseCard.log(c, "finished: ${it.title} ${if (season > 0) "S${season}E$episode" else ""} prompt=${prompt != null}")
        if (prompt != null && Discover.myRating(c, it) == 0) main.post { runCatching { Track.open(c, it, prompt, season, episode) } }
        // The player usually logs it to Trakt itself when it stops; give it a few minutes, then add it only if missing.
        if (it.type == "movie" || (season > 0 && episode > 0)) main.postDelayed({
            Discover.io.execute {
                val there = runCatching { Discover.inRecentHistory(c, it, season, episode) }.getOrNull()
                if (there == false) {
                    val err = Discover.markWatched(c, it, season, episode)
                    PauseCard.log(c, "finished: added to Trakt history ${err ?: "ok"}")
                } else PauseCard.log(c, "finished: history already has it ($there)")
            }
        }, 3 * 60_000L)
    }
}

// ---------------------------------------------------------------- glass sheet shared by the Trakt screens

/** Liquid Glass side sheet like the quick panel: smoked gradient, hairline rim, scrim over the app underneath. */
object GlassSheet {
    const val SHEET = 0xFA101014.toInt()
    const val TILE = 0xFF1B1B21.toInt()
    const val TILE_ON = 0xFF34343C.toInt()
    const val LABEL = 0xFFF2F2F2.toInt()
    const val VALUE = 0xFF8C8C8C.toInt()
    const val HEAD = 0xFF6E6E6E.toInt()
    const val GOLD = 0xFFF2C14E.toInt()

    /** Builds the sheet into [a] and returns its scroll content's parent (add your views to [body]). */
    fun install(a: Activity, widthDp: Int, body: LinearLayout): ScrollView {
        val dp = { v: Int -> Ui.dp(a, v) }
        if (Metro.on(a)) {
            // Metro: a full-screen page over a near-black scrim; one gliding focus frame for the whole page.
            Metro.enter(a)
            val scrim = FrameLayout(a).apply { setBackgroundColor(0xF5000000.toInt()) }
            val sheet = ScrollView(a).apply { isVerticalScrollBarEnabled = false; clipChildren = false; clipToPadding = false; isFillViewport = true }
            val host = FrameLayout(a).apply { clipChildren = false; clipToPadding = false }
            body.setPadding(dp(64), dp(64), dp(64), dp(40))
            host.addView(body, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            MetroFrame.follow(host, 1.04f)
            sheet.addView(host)
            scrim.addView(sheet, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            if (Metro.motion(a)) { scrim.alpha = 0f; scrim.animate().alpha(1f).setDuration(200).setInterpolator(Metro.DIRECT).start() }
            a.setContentView(scrim)
            return sheet
        }
        val glass = HomePrefs.glass(a)
        val scrim = FrameLayout(a).apply {
            background = GradientDrawable(GradientDrawable.Orientation.RIGHT_LEFT, intArrayOf(0xB3000000.toInt(), 0x40000000, 0x00000000))
            setOnClickListener { a.finish() }
        }
        val sheet = ScrollView(a).apply {
            isVerticalScrollBarEnabled = false; clipChildren = false; clipToPadding = false; clipToOutline = true
            isClickable = true // taps on the sheet don't fall through to the scrim
            background = if (glass) GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFA1C1C22.toInt(), SHEET, 0xFA08080A.toInt())).apply { cornerRadius = dp(30).toFloat() }
                else GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(0xF50A0A0A.toInt()); setStroke(1, 0x1FFFFFFF) }
            addView(body)
        }
        val frame = FrameLayout(a).apply { if (glass) foreground = Glass.Rim(a, FloatArray(8) { dp(30).toFloat() }); addView(sheet) }
        scrim.addView(frame, FrameLayout.LayoutParams(dp(widthDp), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END).apply {
            topMargin = dp(18); bottomMargin = dp(18); rightMargin = dp(18)
        })
        a.setContentView(scrim)
        return sheet
    }

    fun section(a: Context, body: LinearLayout, t: String, top: Int = 22) = body.addView(Ui.text(a, t.uppercase(), 11f, HEAD, medium = true).apply {
        letterSpacing = 0.12f; setPadding(Ui.dp(a, 5), Ui.dp(a, top), 0, Ui.dp(a, 8))
    })

    /** Quick-panel tile: icon + label + value underneath. */
    fun tile(a: Context, glyph: String, label: String, value: String?, widthPx: Int, tag: String, on: Boolean = false, run: () -> Unit): View {
        val dp = { v: Int -> Ui.dp(a, v) }
        val inner = LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(12), 0)
            layoutParams = FrameLayout.LayoutParams(widthPx, dp(if (value != null) 60 else 52))
        }
        inner.addView(Ui.icon(a, glyph, if (on) GOLD else 0xFFBDBDBD.toInt(), 20).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(12) })
        val tx = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        tx.addView(Ui.text(a, label, 14f, LABEL, medium = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        if (value != null) tx.addView(Ui.text(a, value, 12f, if (on) GOLD else VALUE).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(2), 0, 0) })
        inner.addView(tx)
        return Ui.focusFrame(a, inner, 14, scale = 1.04f, innerOff = Ui.rounded(a, TILE, 14), innerOn = Ui.rounded(a, TILE_ON, 14),
            id = tag, ringColor = Color.WHITE, ringDp = 2, onClick = run)
    }
}

// ---------------------------------------------------------------- one title: watchlist, rating, watched

class TitleActivity : Activity() {
    private lateinit var body: LinearLayout
    private lateinit var item: Discover.Item
    private val h = Handler(Looper.getMainLooper())
    private val W = 440
    private var prompt: String? = null
    private var season = 0; private var episode = 0
    private var rating = -1; private var listed: Boolean? = null; private var seen: Boolean? = null
    private var busy = false
    private val metro by lazy { Metro.on(this) }
    private var shown = false

    private fun dp(v: Int) = Ui.dp(this, v)

    override fun finish() { super.finish(); if (metro) Metro.leave(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); if (!Metro.on(this)) Motion.screenIn(this)
        item = Track.fromJson(intent.getStringExtra("item") ?: run { finish(); return })
        prompt = intent.getStringExtra("prompt"); season = intent.getIntExtra("season", 0); episode = intent.getIntExtra("episode", 0)
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
        GlassSheet.install(this, W, body)
        render()
        load()
    }

    private fun load() {
        val app = applicationContext; val it = item
        Discover.io.execute {
            val full = if (it.backdrop == null || it.overview.isBlank()) runCatching { Discover.withPosters(app, listOf(it)).first() }.getOrDefault(it) else it
            val r = runCatching { Discover.myRating(app, full) }.getOrDefault(0)
            val l = runCatching { Discover.onWatchlist(app, full) }.getOrNull()
            val s = if (full.type == "movie") runCatching { Discover.movieWatched(app, full) }.getOrNull() else null
            h.post { if (!isFinishing) { item = full; rating = r; listed = l; seen = s; render() } }
        }
    }

    private fun words(n: Int) = listOf("", "Awful", "Terrible", "Bad", "Poor", "Meh", "Fair", "Good", "Great", "Superb", "Masterpiece")[n.coerceIn(0, 10)]

    private fun render() {
        if (metro) { renderMetro(); return }
        val c = this
        val keep = currentFocus?.tag
        body.removeAllViews()
        val inner = dp(W) - 2 * dp(26)

        // ---- Hero: backdrop art fading into the glass, title over it.
        val hero = FrameLayout(c).apply { clipChildren = false }
        val art = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(0xFF15151A.toInt()) }
        hero.addView(art, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(230)))
        Discover.poster(c, item.backdrop ?: item.poster, art, if (item.backdrop != null) "w780" else "w342", fade = true, targetW = dp(W))
        hero.addView(View(c).apply { background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0x33101014, 0x80101014.toInt(), 0xF0101014.toInt(), GlassSheet.SHEET)) },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(232)))
        prompt?.let { p -> hero.addView(Ui.text(c, p, 13f, Color.BLACK, medium = true).apply {
            background = Ui.pillShape(c, GlassSheet.GOLD); setPadding(dp(12), dp(5), dp(12), dp(5))
        }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply { leftMargin = dp(26); topMargin = dp(22) }) }
        val titleCol = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(31), 0, dp(31), dp(4)) }
        titleCol.addView(Ui.text(c, item.title, 26f, Color.WHITE, medium = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setShadowLayer(12f, 0f, 2f, 0xCC000000.toInt()) })
        val kind = if (item.type == "movie") "Movie" else if (season > 0) "Show · S${season}E$episode" else "Show"
        val facts = listOfNotNull(item.year.ifBlank { null }, kind, item.rating.takeIf { it > 0 }?.let { "TMDB %.1f".format(it) }).joinToString("   ·   ")
        titleCol.addView(Ui.text(c, facts, 13f, 0xD9FFFFFF.toInt()).apply { setPadding(0, dp(4), 0, 0) })
        hero.addView(titleCol, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        body.addView(hero, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(232)))

        val content = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(26), dp(6), dp(26), dp(26)); clipChildren = false; clipToPadding = false }
        body.addView(content)
        if (item.overview.isNotBlank()) content.addView(Ui.text(c, item.overview, 13f, 0xB3FFFFFF.toInt()).apply {
            maxLines = 4; ellipsize = TextUtils.TruncateAt.END; setPadding(dp(5), 0, dp(5), 0); setLineSpacing(0f, 1.2f) })

        if (!Discover.traktSignedIn(c)) {
            GlassSheet.section(c, content, "Trakt")
            content.addView(Ui.text(c, "Sign in to Trakt in Lanterna Settings → Movies & shows to rate and keep a watchlist.", 12f, GlassSheet.VALUE).apply { setPadding(dp(5), 0, dp(5), dp(10)) })
            content.addView(GlassSheet.tile(c, "play", "Open in ${Discover.playerName(c)}", null, inner, "open") { Discover.open(this, item); finish() })
            body.post { body.findViewWithTag<View>("open")?.requestFocus() }
            return
        }

        // ---- Rating: one control, ◀ ▶ picks 1–10 stars, OK saves.
        GlassSheet.section(c, content, if (item.type == "movie") "Your rating" else "Your rating for the show")
        content.addView(ratingBar(inner))

        // ---- Actions as quick-panel tiles.
        GlassSheet.section(c, content, "On Trakt")
        val cell = (inner - dp(12)) / 2
        val g = android.widget.GridLayout(c).apply { columnCount = 2; clipChildren = false; clipToPadding = false }
        fun add(v: View) = g.addView(v, android.widget.GridLayout.LayoutParams().apply { setMargins(0, 0, dp(2), dp(2)) })
        add(GlassSheet.tile(c, if (listed == true) "bookmark" else "bookmark_add", "Watchlist",
            when (listed) { true -> "On your list · remove"; false -> "Add to your list"; null -> "Checking…" }, cell, "wl", on = listed == true) { toggleWatchlist() })
        if (item.type == "movie") add(GlassSheet.tile(c, "check", "Watched", if (seen == true) "In your history" else "Mark as watched", cell, "seen", on = seen == true) { markSeen() })
        else if (season > 0 && episode > 0) add(GlassSheet.tile(c, "check", "Watched", "Mark S${season}E$episode", cell, "seen") { markSeen() })
        add(GlassSheet.tile(c, "play", "Open", Discover.playerName(c), cell, "open") { Discover.open(this, item); finish() })
        if (rating > 0) add(GlassSheet.tile(c, "close", "Clear rating", "Remove your $rating/10", cell, "clear") { rate(0) })
        content.addView(g)

        body.post {
            val first = keep?.let { body.findViewWithTag<View>(it) } ?: body.findViewWithTag<View>(if (prompt != null || rating <= 0) "rate" else "wl")
            first?.requestFocus()
        }
    }

    /**
     * Metro title page: the art on the left, type on the right — accent
     * kicker, giant light title, facts, overview — then the actions as big list rows under one gliding accent bar.
     * The rating is a row of ten squares: ◀ ▶ (or 1–0) choose, OK saves.
     */
    private fun renderMetro() {
        val c = this
        val keep = currentFocus?.tag
        body.removeAllViews()
        val acc = Metro.accent(c)
        val row = LinearLayout(c).apply { clipChildren = false; clipToPadding = false }
        val art = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(Metro.TILE); pivotX = 0f; pivotY = 0f }
        row.addView(art, LinearLayout.LayoutParams(dp(480), dp(270)).apply { topMargin = dp(8) })
        Discover.poster(c, item.backdrop ?: item.poster, art, if (item.backdrop != null) "w780" else "w342", fade = true, targetW = dp(480))
        val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false; setPadding(dp(36), 0, 0, 0) }
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        body.addView(row)

        val kind = if (item.type == "movie") "movie" else if (season > 0) "show · S${season}E$episode" else "show"
        val blocks = mutableListOf<View>()
        fun add(v: View, top: Int = 0) { col.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) }); blocks += v }
        add(Metro.text(c, (prompt ?: kind).lowercase(), 15f, acc).apply { setPadding(dp(5), 0, 0, 0) })
        add(Metro.text(c, item.title, 44f, Color.WHITE, light = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setLineSpacing(0f, 0.95f); setPadding(dp(2), 0, 0, 0) }, 4)
        val facts = listOfNotNull(item.year.ifBlank { null }, if (prompt != null) kind else null, item.rating.takeIf { it > 0 }?.let { "TMDB %.1f".format(it) }).joinToString("  ·  ")
        if (facts.isNotEmpty()) add(Metro.text(c, facts, 16f, Metro.SUB).apply { setPadding(dp(5), 0, 0, 0) }, 8)
        if (item.overview.isNotBlank()) add(Metro.text(c, item.overview, 15f, Metro.BODY).apply {
            maxLines = 4; ellipsize = TextUtils.TruncateAt.END; setLineSpacing(0f, 1.25f); setPadding(dp(5), 0, dp(20), 0) }, 14)

        fun action(tag: String, label: String, value: String?, run: () -> Unit) {
            val inner = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(14), 0)
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)) }
            inner.addView(Metro.text(c, label, 24f, Color.WHITE, light = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (value != null) inner.addView(Metro.text(c, value, 15f, Metro.SUB))
            add(Ui.focusFrame(c, inner, 0, scale = 1f, id = tag, onClick = run), if (blocks.size == 0 || col.findViewWithTag<View>("open") == null) 18 else 0)
        }
        val player = Discover.playerName(c)
        if (!Discover.traktSignedIn(c)) {
            action("open", "open in $player", null) { Discover.open(this, item); finish() }
            add(Metro.text(c, "Sign in to Trakt in Lanterna Settings → Movies & shows to rate and keep a watchlist.", 14f, Metro.SUB).apply { setPadding(dp(19), dp(10), 0, 0) })
        } else {
            action("open", "open in $player", null) { Discover.open(this, item); finish() }
            action("wl", when (listed) { true -> "on your watchlist"; false -> "add to watchlist"; null -> "watchlist" },
                when (listed) { true -> "remove"; false -> null; null -> "checking…" }) { toggleWatchlist() }
            add(metroRating())
            if (item.type == "movie") action("seen", if (seen == true) "watched" else "mark watched", if (seen == true) "in your history" else null) { markSeen() }
            else if (season > 0 && episode > 0) action("seen", "mark S${season}E$episode watched", null) { markSeen() }
            if (rating > 0) action("clear", "clear rating", "$rating / 10") { rate(0) }
        }

        if (!shown) {
            shown = true
            if (Metro.motion(c)) {
                art.alpha = 0f; art.scaleX = 0.92f; art.scaleY = 0.92f
                art.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(380).setInterpolator(Metro.PVL).start()
            }
            Metro.feather(c, blocks, dp(40).toFloat(), delay = 120, step = 33)
        }
        body.post {
            val first = keep?.let { body.findViewWithTag<View>(it) } ?: body.findViewWithTag<View>(if (prompt != null && Discover.traktSignedIn(c)) "rate" else "open")
            first?.requestFocus()
        }
    }

    private fun metroRating(): View {
        val c = this
        var pick = if (rating > 0) rating else 7
        var focused = false
        val inner = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(14), 0)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)) }
        inner.addView(Metro.text(c, "rate", 24f, Color.WHITE, light = true), LinearLayout.LayoutParams(dp(96), ViewGroup.LayoutParams.WRAP_CONTENT))
        val stars = MetroStars(c)
        inner.addView(stars, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(20)))
        val word = Metro.text(c, "", 15f, Metro.SUB).apply { maxLines = 1; setPadding(dp(16), 0, 0, 0) }
        inner.addView(word)
        fun paint() {
            val n = if (focused) pick else rating.coerceAtLeast(0)
            stars.n = n; stars.light = focused
            word.text = when {
                focused && pick != rating -> "$pick · ${words(pick).lowercase()} · OK saves"
                n > 0 -> "$n · ${words(n).lowercase()}"
                else -> "not rated"
            }
        }
        paint()
        val frame = Ui.focusFrame(c, inner, 0, scale = 1f, id = "rate") { rate(pick) }
        val base = frame.onFocusChangeListener
        frame.setOnFocusChangeListener { v, f -> base?.onFocusChange(v, f); focused = f; if (f && rating > 0) pick = rating; paint() }
        frame.setOnKeyListener { _, code, e ->
            if (e.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { pick = (pick - 1).coerceAtLeast(1); paint(); true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { pick = (pick + 1).coerceAtMost(10); paint(); true }
                in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9 -> { pick = code - KeyEvent.KEYCODE_0; paint(); true }
                KeyEvent.KEYCODE_0 -> { pick = 10; paint(); true }
                else -> false
            }
        }
        return frame
    }

    /** Ten stars in a glass pill. While focused, ◀ ▶ preview a rating; OK saves it. */
    private fun ratingBar(widthPx: Int): View {
        val c = this
        var pick = if (rating > 0) rating else 7
        val row = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), 0, dp(16), 0)
            layoutParams = FrameLayout.LayoutParams(widthPx, dp(64)) }
        val stars = (1..10).map { ImageView(c) }
        val starsBox = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL }
        stars.forEach { starsBox.addView(it, LinearLayout.LayoutParams(dp(22), dp(22)).apply { rightMargin = dp(3) }) }
        row.addView(starsBox)
        val num = Ui.text(c, "", 22f, Color.WHITE, medium = true).apply { gravity = Gravity.END }
        val word = Ui.text(c, "", 11f, GlassSheet.VALUE).apply { gravity = Gravity.END }
        val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.END; addView(num); addView(word) }
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        var focused = false
        fun paint() {
            val shown = if (focused) pick else rating.coerceAtLeast(0)
            stars.forEachIndexed { i, v ->
                val full = i < shown
                v.setImageDrawable(getDrawable(if (full) R.drawable.ic_star else R.drawable.ic_star_border)!!.mutate().apply {
                    setTint(if (full) GlassSheet.GOLD else 0x66FFFFFF) })
            }
            num.text = if (shown > 0) "$shown" else "—"
            num.setTextColor(if (focused && pick != rating) GlassSheet.GOLD else Color.WHITE)
            word.text = when {
                focused && pick != rating -> "${words(pick)} · OK to save"
                shown > 0 -> words(shown) + if (rating > 0) " · your rating" else ""
                else -> "Not rated · select to rate"
            }
        }
        paint()
        val frame = Ui.focusFrame(c, row, 14, scale = 1.03f, innerOff = Ui.rounded(c, GlassSheet.TILE, 14), innerOn = Ui.rounded(c, GlassSheet.TILE_ON, 14),
            id = "rate", ringColor = Color.WHITE, ringDp = 2) { rate(pick) }
        val base = frame.onFocusChangeListener
        frame.setOnFocusChangeListener { v, f -> base?.onFocusChange(v, f); focused = f; if (f && rating > 0) pick = rating; paint() }
        frame.setOnKeyListener { _, code, e ->
            if (e.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> { pick = (pick - 1).coerceAtLeast(1); paint(); true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> { pick = (pick + 1).coerceAtMost(10); paint(); true }
                in KeyEvent.KEYCODE_1..KeyEvent.KEYCODE_9 -> { pick = code - KeyEvent.KEYCODE_0; paint(); true }
                KeyEvent.KEYCODE_0 -> { pick = 10; paint(); true }
                else -> false
            }
        }
        return frame
    }

    private fun work(task: () -> String?, ok: String, after: () -> Unit = {}) {
        if (busy) return
        busy = true
        val app = applicationContext
        Discover.io.execute {
            val err = runCatching { task() }.getOrElse { it.message ?: "Failed" }
            h.post {
                busy = false
                Ui.toast(app, err ?: ok)
                if (err == null) after()
                if (!isFinishing) render()
            }
        }
    }

    private fun rate(n: Int) {
        if (n > 0 && n == rating) return
        val app = applicationContext
        work({ Discover.rate(app, item, n) }, if (n > 0) "Rated $n/10 on Trakt" else "Rating removed") {
            rating = n
            if (prompt != null && n > 0) h.postDelayed({ finish() }, 700)
        }
    }

    private fun toggleWatchlist() {
        val on = listed != true; val app = applicationContext
        work({ Discover.setWatchlist(app, item, on) }, if (on) "Added to your Trakt watchlist" else "Removed from your watchlist") { listed = on }
    }

    private fun markSeen() {
        if (item.type == "movie" && seen == true) { Ui.toast(this, "Already in your Trakt history"); return }
        val app = applicationContext
        work({ Discover.markWatched(app, item, season, episode) }, "Added to your Trakt history") { if (item.type == "movie") seen = true }
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_UP && e.keyCode == KeyEvent.KEYCODE_MENU) { finish(); return true }
        return super.dispatchKeyEvent(e)
    }
}

// ---------------------------------------------------------------- search movies and shows (glass sheet over the app)

class TraktSearchActivity : Activity() {
    private lateinit var body: LinearLayout
    private lateinit var grid: LinearLayout
    private lateinit var status: android.widget.TextView
    private lateinit var box: EditText
    private val h = Handler(Looper.getMainLooper())
    private var pending: Runnable? = null
    private var query = ""
    private var loaded = false
    private val W = 720
    private val metro by lazy { Metro.on(this) }
    private val COLS get() = if (metro) 6 else 4

    private fun dp(v: Int) = Ui.dp(this, v)

    override fun finish() { super.finish(); if (metro) Metro.leave(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); if (!Metro.on(this)) Motion.screenIn(this)
        val c = this
        body = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(26), dp(26), dp(26), dp(26)); clipChildren = false; clipToPadding = false }
        GlassSheet.install(this, W, body)
        val head = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(5), 0, dp(5), dp(14)) }
        head.addView(if (metro) Metro.heading(c, "search") else Ui.text(c, "Movies & shows", 22f, GlassSheet.LABEL, medium = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(Ui.text(c, if (metro) (if (Discover.traktSignedIn(c)) "movies & shows · trakt ✓" else "movies & shows · trakt not signed in") else if (Discover.traktSignedIn(c)) "Trakt ✓" else "Trakt: not signed in", if (metro) 16f else 13f, if (metro) Metro.SUB else GlassSheet.VALUE))
        body.addView(head)
        box = EditText(c).apply {
            hint = "Search a movie or show · or hold the voice button"; setHintTextColor(0xFF6E6E6E.toInt()); setTextColor(Color.WHITE); textSize = 16f
            isSingleLine = true; inputType = InputType.TYPE_CLASS_TEXT; imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(dp(20), 0, dp(20), 0); tag = "box"
            setCompoundDrawablesRelativeWithIntrinsicBounds(getDrawable(R.drawable.ic_search)!!.mutate().apply { setTint(0xFF8C8C8C.toInt()); setBounds(0, 0, dp(18), dp(18)) }, null, null, null)
            compoundDrawablePadding = dp(10)
            background = GradientDrawable().apply { cornerRadius = 9999f; setColor(GlassSheet.TILE); setStroke(1, 0x26FFFFFF) }
            if (metro) {
                // Flat box; focused, the page's accent bar slides in behind it.
                background = GradientDrawable().apply { setColor(Metro.TILE) }; textSize = 20f; setHintTextColor(0x99FFFFFF.toInt())
                MetroFrame.fill(this)
                setOnFocusChangeListener { v, f -> (v.background as GradientDrawable).setColor(if (f) 0 else Metro.TILE) }
            } else
            setOnFocusChangeListener { v, f -> (v.background as GradientDrawable).apply { setColor(if (f) GlassSheet.TILE_ON else GlassSheet.TILE); setStroke(if (f) dp(2) else 1, if (f) Color.WHITE else 0x26FFFFFF) } }
            setOnEditorActionListener { _, a, _ -> if (a == EditorInfo.IME_ACTION_SEARCH || a == EditorInfo.IME_ACTION_DONE) { search(text.toString(), now = true); true } else false }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
                override fun afterTextChanged(s: Editable?) { search(s?.toString() ?: "") }
            })
        }
        body.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(if (metro) 56 else 48)).apply { leftMargin = dp(5); rightMargin = dp(5) })
        status = if (metro) Metro.text(c, "", 22f, Color.WHITE, light = true).apply { setPadding(dp(5), dp(26), 0, dp(10)) }
            else Ui.text(c, "", 11f, GlassSheet.HEAD, medium = true).apply { letterSpacing = 0.12f; setPadding(dp(5), dp(22), 0, dp(8)) }
        body.addView(status)
        grid = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
        body.addView(grid)
        intent.getStringExtra("q")?.takeIf { it.isNotBlank() }?.let { box.setText(it) }
        if (box.text.isEmpty()) showWatchlist()
        box.requestFocus()
        if (metro) Metro.feather(c, listOf(head, box, status), dp(40).toFloat(), delay = 60)
    }

    private fun setStatus(t: String) { status.text = if (metro) t.lowercase() else t.uppercase() }

    private fun search(q: String, now: Boolean = false) {
        pending?.let { h.removeCallbacks(it) }
        val t = q.trim()
        if (t.isEmpty()) { query = ""; showWatchlist(); return }
        pending = Runnable { run(t) }.also { h.postDelayed(it, if (now) 0 else 700) }
    }

    private fun run(q: String) {
        if (q == query) return
        query = q
        setStatus("Searching…")
        val app = applicationContext
        Discover.io.execute {
            val found = runCatching { Discover.searchAll(app, q) }.getOrDefault(emptyList()).take(20)
            h.post {
                if (isFinishing || q != query) return@post
                setStatus(when {
                    Discover.tmdbKey(app).isEmpty() -> "Search needs a TMDB key (Settings → Movies & shows)"
                    found.isEmpty() -> "Nothing found"
                    else -> "Results · OK to rate or add · hold OK to open"
                })
                fill(found)
            }
        }
    }

    private fun showWatchlist(keep: String? = null) {
        query = ""
        val app = applicationContext
        if (!Discover.traktSignedIn(app)) { setStatus("Sign in to Trakt to keep a watchlist"); fill(emptyList()); return }
        setStatus("Your watchlist")
        Discover.io.execute {
            val wl = runCatching { Discover.withPosters(app, Discover.watchlist(app)) }.getOrDefault(emptyList())
            h.post {
                if (isFinishing || query.isNotEmpty()) return@post
                loaded = true
                setStatus(if (wl.isEmpty()) "Your watchlist is empty · search to add" else "Your watchlist · ${wl.size}")
                fill(wl, keep)
            }
        }
    }

    /** [keep]: the card that had focus before the redraw (a title opened from the watchlist): it gets it back. */
    private fun fill(items: List<Discover.Item>, keep: String? = null) {
        val c = this
        val keepAt = keep?.let { k -> (0 until grid.childCount).flatMap { r -> (grid.getChildAt(r) as ViewGroup).let { row -> (0 until row.childCount).map { row.getChildAt(it) } } }.indexOfFirst { it.tag == k } } ?: -1
        grid.removeAllViews()
        val inner = if (metro) resources.displayMetrics.widthPixels - dp(128) else dp(W) - 2 * dp(26)
        val cellW = inner / COLS - dp(10)
        val posterW = cellW - dp(10)
        items.chunked(COLS).forEachIndexed { r, chunk ->
            val row = StayRow(c).apply { clipChildren = false; clipToPadding = false } // ◀ ▶ never jump to another row
            chunk.forEachIndexed { i, it ->
                val card = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
                val img = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true
                    background = Ui.rounded(c, GlassSheet.TILE, 12) }
                card.addView(img, LinearLayout.LayoutParams(posterW, posterW * 3 / 2))
                Discover.poster(c, it.poster, img, "w185")
                card.addView(Ui.text(c, it.title, 13f, GlassSheet.LABEL, medium = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(dp(2), dp(7), 0, 0) },
                    LinearLayout.LayoutParams(posterW, ViewGroup.LayoutParams.WRAP_CONTENT))
                card.addView(Ui.text(c, listOf(it.year, if (it.type == "movie") "Movie" else "Show").filter { s -> s.isNotBlank() }.joinToString(" · "), 11f, GlassSheet.VALUE)
                    .apply { setPadding(dp(2), dp(1), 0, 0) })
                row.addView(Ui.focusFrame(c, card, 12, scale = 1.06f, id = "t:${it.navKey()}", ringColor = Color.WHITE, ringDp = 2,
                    onLong = { Discover.open(this, it) }) { Track.open(c, it) },
                    LinearLayout.LayoutParams(cellW, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8); rightMargin = dp(10) })
            }
            grid.addView(row)
        }
        if (metro) Metro.feather(c, (0 until grid.childCount).map { grid.getChildAt(it) }, dp(40).toFloat(), step = 40)
        if (keep != null) grid.post {
            val cards = (0 until grid.childCount).flatMap { r -> (grid.getChildAt(r) as ViewGroup).let { row -> (0 until row.childCount).map { row.getChildAt(it) } } }
            // Same title, else the card now in its place (it was removed from the watchlist), else stay where Android put it.
            (cards.firstOrNull { it.tag == keep } ?: cards.getOrNull(minOf(keepAt, cards.size - 1).coerceAtLeast(0)).takeIf { keepAt >= 0 })?.requestFocus()
        }
    }

    private val dictate: (String) -> Unit = { words ->
        if (!isFinishing && words.isNotBlank()) {
            box.setText(words); box.setSelection(box.text.length)
            search(words, now = true)
        }
    }

    override fun onResume() {
        super.onResume()
        Voice.dictation = dictate // voice button and phone mic type into the search box while this sheet is on top
        // Reflect watchlist changes made in the title sheet, keeping the card you opened in focus.
        if (query.isEmpty() && loaded) showWatchlist(currentFocus?.tag as? String)
    }

    override fun onPause() {
        if (Voice.dictation === dictate) Voice.dictation = null
        super.onPause()
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_UP && e.keyCode == KeyEvent.KEYCODE_MENU) { finish(); return true }
        return super.dispatchKeyEvent(e)
    }
}
