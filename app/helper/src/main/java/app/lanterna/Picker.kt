package app.lanterna

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.net.Uri
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * "Pick something for me" / "something funny under two hours": the AI picks three titles that fit, preferring
 * your Trakt watchlist and skipping what you've already watched, and shows them as big posters. OK opens one in
 * your movie app (Nuvio, Stremio…). Without a Groq key it picks from your watchlist and what's trending.
 */
object Picker {
    data class Pick(val item: Discover.Item, val reason: String)

    /** What the request asks for. Genres use the names in [GENRES]. */
    data class Want(val type: String? = null, val genres: Set<String> = emptySet(), val lang: String? = null,
                    val maxRuntime: Int? = null, val minYear: Int? = null, val maxYear: Int? = null,
                    /** Words about a specific subject no filter can express: "broadway plays" → [broadway, plays]. */
                    val subject: List<String> = emptyList()) {
        fun empty() = type == null && genres.isEmpty() && lang == null && maxRuntime == null && minYear == null && maxYear == null && subject.isEmpty()
    }

    /** Words that say nothing about what to watch. */
    private val FILLER = ("a an the some few any something anything good great best top nice fun new old latest recent classic classics " +
        "movie movies film films series show shows tv web season seasons episode episodes watch watching to tonight today now " +
        "pick picks me us i we my our for with about on in of and or that which who are is be can could would should please " +
        "suggest recommend recommendation give find show want like love need available streaming stream online free " +
        "under less than within max hour hours hr hrs minutes mins short quick long one two three half this year from " +
        "something's what whats let lets").split(" ").toSet()

    /** Leftover subject words once genres, languages and fillers are taken out. */
    private fun subjectOf(t: String): List<String> {
        val known = WORDS.flatMap { (_, re) -> re.split("|") }.map { it.replace(Regex("[^a-z ]"), "").trim() }.filter { it.length > 2 }
        return t.lowercase().replace(Regex("[^a-z0-9 ]"), " ").split(Regex("\\s+"))
            .filter { w -> w.length > 2 && w !in FILLER && w !in LANGS.keys && !w.all(Char::isDigit) && !Regex("^\\d0s$").matches(w) }
            .filter { w -> known.none { k -> w.startsWith(k) || k.startsWith(w) } }
            .distinct()
    }

    /** genre -> (TMDB movie genre ids, TMDB tv genre ids). TV has no horror/thriller/romance, so it uses the nearest ones. */
    private val GENRES = mapOf(
        "action" to (setOf(28) to setOf(10759)), "adventure" to (setOf(12) to setOf(10759)), "animation" to (setOf(16) to setOf(16)),
        "comedy" to (setOf(35) to setOf(35)), "crime" to (setOf(80) to setOf(80)), "documentary" to (setOf(99) to setOf(99)),
        "drama" to (setOf(18) to setOf(18)), "family" to (setOf(10751) to setOf(10751, 10762)), "fantasy" to (setOf(14) to setOf(10765)),
        "history" to (setOf(36) to setOf(10768)), "horror" to (setOf(27) to setOf(9648)), "music" to (setOf(10402) to setOf(18)),
        "mystery" to (setOf(9648) to setOf(9648)), "romance" to (setOf(10749) to setOf(18)), "scifi" to (setOf(878) to setOf(10765)),
        "thriller" to (setOf(53) to setOf(80, 9648)), "war" to (setOf(10752) to setOf(10768)), "western" to (setOf(37) to setOf(37)))

    private val WORDS = listOf(
        "comedy" to "funny|comed|laugh|hilarious|light ?hearted|sitcom", "horror" to "horror|scary|spooky|creepy|haunt|ghost|zombie",
        "thriller" to "thrill|suspense|tense|edge of", "action" to "action|fight|explosive|martial arts", "romance" to "roman|love story|date night|rom ?com",
        "scifi" to "sci ?fi|science fiction|space|futur|alien|robot", "animation" to "animat|cartoon|anime|pixar", "documentary" to "documentar|docu|true story|real life",
        "crime" to "crime|heist|gangster|detective|cop|mafia", "mystery" to "myster|whodunn?it|puzzle", "family" to "family|kids|children",
        "fantasy" to "fantasy|magic|dragon|wizard", "war" to "\\bwar\\b", "drama" to "drama|emotional|cry|tear ?jerk", "adventure" to "adventure|quest|epic",
        "history" to "histor|biopic|period", "music" to "music|musical", "western" to "western|cowboy")
    private val LANGS = mapOf("hindi" to "hi", "bollywood" to "hi", "tamil" to "ta", "telugu" to "te", "tollywood" to "te", "malayalam" to "ml",
        "kannada" to "kn", "bengali" to "bn", "marathi" to "mr", "punjabi" to "pa", "korean" to "ko", "k drama" to "ko", "kdrama" to "ko",
        "japanese" to "ja", "english" to "en", "hollywood" to "en", "spanish" to "es", "french" to "fr", "german" to "de", "chinese" to "zh", "turkish" to "tr")

    /** Understands the request locally (no AI needed): "funny hindi movie under two hours", "90s horror", "a new korean series". */
    fun understand(request: String): Want {
        val t = request.lowercase()
        val genres = WORDS.filter { (_, re) -> Regex(re).containsMatchIn(t) }.map { it.first }.toMutableSet()
        if ("romance" in genres && Regex("rom ?com").containsMatchIn(t)) genres += "comedy"
        val type = when { Regex("\\b(movies?|films?)\\b").containsMatchIn(t) -> "movie"; Regex("\\b(series|tv shows?|web ?series|seasons?|shows|a show)\\b").containsMatchIn(t) -> "series"; else -> null }
        val lang = LANGS.entries.firstOrNull { Regex("\\b${it.key}\\b").containsMatchIn(t) }?.value
        val num = mapOf("one" to 1, "an" to 1, "a" to 1, "two" to 2, "three" to 3, "half" to 0)
        var runtime: Int? = null
        Regex("(?:under|less than|within|max(?:imum)?|shorter than|below) (an hour and a half|\\d+|one|an|a|two|three) ?(hours?|hrs?|h|minutes?|mins?)").find(t)?.let { m ->
            runtime = if (m.groupValues[1] == "an hour and a half") 90 else {
                val n = m.groupValues[1].toIntOrNull() ?: num[m.groupValues[1]] ?: 2
                if (m.groupValues[2].startsWith("h")) n * 60 else n
            }
        }
        if (runtime == null && Regex("\\b(short|quick)\\b").containsMatchIn(t)) runtime = 100
        val now = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR)
        var minY: Int? = null; var maxY: Int? = null
        Regex("\\b(?:19|20)?([0-9])0s\\b").find(t)?.let { m ->
            val d = m.groupValues[1].toInt(); val base = if (m.value.length == 5) m.value.take(4).toInt() else if (d >= 3) 1900 + d * 10 else 2000 + d * 10
            minY = base; maxY = base + 9
        }
        if (Regex("\\b(new|newest|latest|recent|this year)\\b").containsMatchIn(t)) minY = now - 2
        if (Regex("\\b(old|classic|vintage)\\b").containsMatchIn(t)) maxY = 1999
        return Want(type, genres, lang, runtime, minY, maxY, subjectOf(t))
    }

    /** Short line shown on the screen so you can see what it understood: "Comedy · Hindi · under 2h". */
    fun label(w: Want): String = listOfNotNull(
        w.genres.joinToString(" + ") { if (it == "scifi") "Sci-fi" else it.replaceFirstChar { ch -> ch.uppercase() } }.ifBlank { null },
        w.lang?.let { l -> LANGS.entries.firstOrNull { it.value == l && it.key[0].isLetter() && !it.key.endsWith("wood") }?.key?.replaceFirstChar { it.uppercase() } },
        w.type?.let { if (it == "movie") "movies" else "series" },
        w.maxRuntime?.let { r -> if (r % 60 == 0) "under ${r / 60}h" else "under $r min" },
        when { w.minYear != null && w.maxYear != null -> "${w.minYear}s"; w.minYear != null -> "recent"; w.maxYear != null -> "classics"; else -> null },
        w.subject.joinToString(" ").ifBlank { null }?.replaceFirstChar { it.uppercase() },
    ).joinToString(" · ")

    /** Picker log: Android/data/app.lanterna/files/picker.log. */
    private fun log(c: Context, msg: String) = runCatching {
        if (!Diagnostics.on) return@runCatching // viewing history: only kept when you turn Diagnostics on
        val f = java.io.File(c.getExternalFilesDir(null), "picker.log")
        if (f.length() > 64_000) f.writeText(f.readLines().takeLast(200).joinToString("\n") + "\n")
        f.appendText(java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date()) + "  " + msg + "\n")
    }

    /** Only the hard limits (type, language, length, years): for titles the AI chose for a subject genres can't describe. */
    private fun fitsHard(c: Context, it: Discover.Item, w: Want) = fits(c, it, w.copy(genres = emptySet()))

    /** Titles tagged on TMDB with the subject's keywords ("broadway" → filmed Broadway shows). */
    private fun keywordPool(c: Context, w: Want): List<Discover.Item> {
        val words = w.subject.flatMap { listOf(it, it.removeSuffix("s")) }.distinct()
        val phrase = w.subject.joinToString(" ")
        val ids = (listOf(phrase) + words).distinct().flatMap { runCatching { Discover.keywordIds(c, it) }.getOrDefault(emptyList()) }.distinct().take(12)
        log(c, "keywords for $words: $ids")
        if (ids.isEmpty()) return emptyList()
        val types = when (w.type) { "movie" -> listOf("movie"); "series" -> listOf("tv"); else -> listOf("movie", "tv") }
        return types.flatMap { t ->
            val q = "sort_by=popularity.desc&vote_count.gte=5&with_keywords=" + Uri.encode(ids.joinToString("|")) +
                (w.lang?.let { "&with_original_language=$it" } ?: "")
            (1..2).flatMap { page -> runCatching { Discover.discover(c, t, "$q&page=$page") }.getOrDefault(emptyList()) }
        }.sortedByDescending { it.rating }
    }

    /** Does this title fit what was asked? Uses TMDB details (cached). */
    private fun fits(c: Context, it: Discover.Item, w: Want): Boolean {
        if (w.type != null && it.type != w.type) return false
        if (w.genres.isEmpty() && w.lang == null && w.maxRuntime == null && w.minYear == null && w.maxYear == null) return true
        val m = runCatching { Discover.meta(c, it) }.getOrNull() ?: return false
        val ids = m.optJSONArray("genres")?.let { a -> (0 until a.length()).map { a.getJSONObject(it).optInt("id") }.toSet() } ?: emptySet()
        if (w.genres.any { g -> GENRES[g]?.let { (mv, tv) -> (if (it.type == "movie") mv else tv).none { id -> id in ids } } == true }) return false
        if (w.lang != null && m.optString("original_language") != w.lang) return false
        val year = (m.optString("release_date").ifEmpty { m.optString("first_air_date") }).take(4).toIntOrNull()
        if (w.minYear != null && (year == null || year < w.minYear)) return false
        if (w.maxYear != null && (year == null || year > w.maxYear)) return false
        if (w.maxRuntime != null) {
            val rt = if (it.type == "movie") m.optInt("runtime") else m.optJSONArray("episode_run_time")?.optInt(0) ?: 0
            if (rt <= 0 || rt > w.maxRuntime) return false
        }
        return true
    }

    /** Well-rated titles that match, straight from TMDB — the safety net when the AI's ideas don't fit. */
    private fun pool(c: Context, w: Want): List<Discover.Item> {
        val types = when (w.type) { "movie" -> listOf("movie"); "series" -> listOf("tv"); else -> listOf("movie", "tv") }
        return types.flatMap { t ->
            val ids = w.genres.mapNotNull { g -> GENRES[g]?.let { (mv, tv) -> (if (t == "movie") mv else tv).joinToString("|") } }
            val q = buildList {
                add("sort_by=popularity.desc"); add("vote_average.gte=6.3")
                add("vote_count.gte=" + if (w.lang != null && w.lang != "en") 40 else 300)
                if (ids.isNotEmpty()) add("with_genres=" + Uri.encode(ids.joinToString(",")))
                w.lang?.let { add("with_original_language=$it") }
                if (t == "movie") w.maxRuntime?.let { add("with_runtime.lte=$it") }
                val dk = if (t == "movie") "primary_release_date" else "first_air_date"
                w.minYear?.let { add("$dk.gte=$it-01-01") }; w.maxYear?.let { add("$dk.lte=$it-12-31") }
            }.joinToString("&")
            (1..3).flatMap { page -> runCatching { Discover.discover(c, t, "$q&page=$page") }.getOrDefault(emptyList()) }
        }
    }

    fun open(c: Context, request: String) {
        c.startActivity(Intent(c, PickActivity::class.java).putExtra("q", request).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
    }

    /** Blocking. Returns the picks and a label of what it understood. */
    fun pick(c: Context, request: String, avoid: Set<String> = emptySet()): Pair<List<Pick>, String> {
        var want = understand(request)
        val wl = runCatching { Discover.watchlist(c) }.getOrDefault(emptyList())
        val (seenIds, seenNames) = runCatching { Discover.watched(c) }.getOrDefault(emptySet<String>() to emptyList())
        fun key(it: Discover.Item) = "${it.type}:${it.tmdb}"
        fun fresh(it: Discover.Item) = key(it) !in seenIds && key(it) !in avoid && it.tmdb != null && it.tmdb != 0

        val out = mutableListOf<Pick>()
        val answer = if (CloudSpeech.hasKey(c)) CloudSpeech.ask(c,
            """You pick movies and TV shows for a household in ${Region.name(Region.gl(c))} watching on a home projector.
First line: FILTER: type=<movie|series|any>; genres=<comma list from: ${GENRES.keys.joinToString(",")}, or none>; language=<ISO 639-1 code or any>; max_runtime=<minutes or any>; years=<from-to or any>
It must describe exactly what the request asks for (e.g. "something to cry to" -> genres=drama). Only use language if the request names one.
If the request is about a specific subject (e.g. Broadway shows, a person, a place, an event, a franchise), use genres=none and make every title about that subject: that matters more than the watchlist.
Then exactly 8 lines, each: Title | year | movie or series | why it fits (max 8 words).
Every title MUST match the filter (its main genre on TMDB, its language, its length). Prefer titles from the watchlist when they fit; otherwise choose well-known, well-rated titles. Never pick anything from the already-watched list.""",
            "Request: ${request.ifBlank { "something good to watch tonight" }}\n" +
                "Watchlist: ${wl.take(60).joinToString("; ") { "${it.title} (${it.year}, ${it.type})" }}\n" +
                "Already watched: ${seenNames.shuffled().take(120).joinToString("; ")}\n" +
                "Already shown, skip: ${avoid.size} titles", maxTokens = 2000, temperature = 0.7) else null

        // The AI's reading of the request fills in whatever the simple parser missed.
        answer?.lineSequence()?.firstOrNull { it.trim().startsWith("FILTER", true) }?.let { f ->
            fun v(k: String) = Regex("$k=([^;]*)", RegexOption.IGNORE_CASE).find(f)?.groupValues?.get(1)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && it != "any" && it != "none" }
            val g = v("genres")?.split(",")?.map { it.trim().replace("-", "").replace(" ", "").replace("sciencefiction", "scifi") }?.filter { it in GENRES }?.toSet() ?: emptySet()
            val yrs = v("years")?.let { Regex("(\\d{4})\\D+(\\d{4})").find(it) }
            want = want.copy(
                type = want.type ?: v("type")?.let { if (it.startsWith("mov")) "movie" else if (it.startsWith("ser") || it == "tv") "series" else null },
                genres = want.genres.ifEmpty { g },
                lang = want.lang ?: v("language")?.take(2)?.takeIf { it.all(Char::isLetter) },
                maxRuntime = want.maxRuntime ?: v("max_runtime")?.filter(Char::isDigit)?.toIntOrNull()?.takeIf { it in 30..400 },
                minYear = want.minYear ?: yrs?.groupValues?.get(1)?.toInt(), maxYear = want.maxYear ?: yrs?.groupValues?.get(2)?.toInt())
        }
        answer?.lineSequence()?.forEach { line ->
            if (out.size >= (if (want.subject.isNotEmpty()) 8 else 3) || line.trim().startsWith("FILTER", true)) return@forEach
            val parts = line.trim().trimStart('-', '*', ' ', '•').split("|").map { it.trim() }
            if (parts.size < 3) return@forEach
            val type = if (parts[2].contains("ser", true) || parts[2].contains("show", true) || parts[2].contains("tv", true)) "series" else "movie"
            val title = parts[0].replace(Regex("^\\d+[.)]\\s*"), "")
            val hit = wl.firstOrNull { it.title.equals(title, true) && it.type == type }
                ?: runCatching { Discover.search(c, title, parts[1].take(4), type) }.getOrNull() ?: return@forEach
            val ok = if (want.subject.isNotEmpty()) fitsHard(c, hit, want) else fits(c, hit, want)
            if (!fresh(hit) || out.any { key(it.item) == key(hit) } || !ok) { log(c, "AI pick rejected: $title (fresh=${fresh(hit)} fits=$ok)"); return@forEach }
            out += Pick(hit, parts.getOrElse(3) { "" })
        }
        log(c, "request='$request' want=$want ai=${if (answer == null) "none (${CloudSpeech.lastSmartError ?: "no key"})" else "${answer.lines().size} lines"} aiPicks=${out.size}")
        // A specific subject: the AI's ideas that TMDB also tags with it come first, then other tagged titles, then the
        // AI's untagged ideas (often a film adaptation, not the thing asked for). Never pad with unrelated titles.
        if (want.subject.isNotEmpty()) {
            val tagged = keywordPool(c, want).filter { fresh(it) && fitsHard(c, it, want) }
            val taggedKeys = tagged.map { key(it) }.toSet()
            val ai = out.toList(); out.clear()
            out += ai.filter { key(it.item) in taggedKeys }
            out += tagged.filter { t -> out.none { o -> key(o.item) == key(t) } }.take(maxOf(0, 3 - out.size))
                .map { Pick(it, "Tagged “${want.subject.joinToString(" ")}” on TMDB") }
            out += ai.filter { a -> out.none { o -> key(o.item) == key(a.item) } }.take(maxOf(0, 3 - out.size))
            log(c, "subject: ai=${ai.map { it.item.title }} tagged=${tagged.take(6).map { it.title }} -> ${out.take(3).map { it.item.title }}")
            while (out.size > 3) out.removeAt(out.size - 1)
        }
        // Top-up: matching titles from your watchlist, then well-rated matches from TMDB (or trending if nothing was asked).
        if (out.size < 3 && want.subject.isEmpty()) wl.shuffled().filter { fresh(it) && out.none { o -> key(o.item) == key(it) } }.asSequence()
            .filter { fits(c, it, want) }.take(3 - out.size).forEach { out += Pick(it, "From your watchlist") }
        if (out.size < 3 && want.subject.isEmpty()) {
            val more = if (want.empty()) runCatching { Discover.trending(c, "movie") + Discover.trending(c, "tv") }.getOrDefault(emptyList()) else pool(c, want)
            more.filter { fresh(it) && out.none { o -> key(o.item) == key(it) } && (it.type == "movie" || want.maxRuntime == null || fits(c, it, want)) }
                .shuffled().take(3 - out.size).forEach { out += Pick(it, if (want.empty()) "Trending this week" else "★ %.1f on TMDB".format(it.rating)) }
        }
        val picks = out.mapNotNull { p -> runCatching { Discover.withPosters(c, listOf(p.item)).first() }.getOrNull()?.let { Pick(it, p.reason) } }
        return picks to label(want)
    }
}

class PickActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var root: FrameLayout
    private lateinit var row: LinearLayout
    private lateinit var status: TextView
    private var request = ""
    private val shown = mutableSetOf<String>()
    private var u = 1f

    private fun px(v: Float) = (v * u).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); Motion.screenIn(this)
        u = minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) / 720f
        root = FrameLayout(this).apply { setBackgroundColor(0xF2000000.toInt()) }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(px(60f), px(40f), px(60f), px(30f)) }
        col.addView(text("Picked for you", 30f, Color.WHITE, bold = true))
        status = text("", 16f, 0xB3FFFFFF.toInt()).apply { setPadding(0, px(6f), 0, px(26f)); gravity = Gravity.CENTER }
        col.addView(status)
        row = LinearLayout(this).apply { gravity = Gravity.CENTER; clipChildren = false; clipToPadding = false }
        col.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        col.addView(text("OK opens it · ▶ / Play for three more · Back closes", 13f, 0x80FFFFFF.toInt()).apply { setPadding(0, px(18f), 0, 0) })
        root.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.clipChildren = false; col.clipChildren = false
        setContentView(root)
        onNewIntent(intent)
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        request = i.getStringExtra("q") ?: ""
        shown.clear(); load()
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        // Both halves of the press are ours: a lone key-down used to reach the paused player behind and start it.
        if (e.keyCode in listOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MENU)) {
            if (e.action == KeyEvent.ACTION_UP) load()
            return true
        }
        return super.dispatchKeyEvent(e)
    }

    /** A pick is on its way: more presses wait for it (two at once gave six cards or a false "nothing found"). */
    private var loading = false

    private fun text(s: String, sp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s; setTextColor(color); setTextSize(TypedValue.COMPLEX_UNIT_PX, sp * u)
        typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun load() {
        if (loading) return
        loading = true
        // "Three more" keeps you in the same column.
        val col = (0 until row.childCount).indexOfFirst { row.getChildAt(it).hasFocus() }.coerceAtLeast(0)
        row.removeAllViews()
        status.text = "Picking " + (request.ifBlank { "something good" }.let { "“$it”" }) + "…"
        val app = applicationContext
        val avoid = shown.toSet()
        Discover.io.execute {
            val (picks, understood) = runCatching { Picker.pick(app, request, avoid) }.getOrDefault(emptyList<Picker.Pick>() to "")
            main.post {
                loading = false
                if (isFinishing) return@post
                if (picks.isEmpty()) {
                    status.text = if (request.isNotBlank()) "Nothing on TMDB matched “$request”. Try other words." else "Couldn't find anything. Check the internet, or the TMDB key in Settings."
                    row.addView(Ui.pill(this, "Try again", null) { load() }); row.getChildAt(0)?.requestFocus()
                    return@post
                }
                status.text = request.ifBlank { "Something good to watch" }.replaceFirstChar { it.uppercase() } + (if (understood.isNotBlank()) "   ·   $understood" else "")
                picks.forEach { shown += "${it.item.type}:${it.item.tmdb}"; row.addView(card(it)) }
                (row.getChildAt(minOf(col, row.childCount - 1)) ?: row.getChildAt(0))?.requestFocus()
            }
        }
    }

    private fun card(p: Picker.Pick): View {
        val it = p.item
        val w = px(230f)
        val inner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        val img = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setBackgroundColor(0xFF1A1A1A.toInt()); clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() { override fun getOutline(v: View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, px(12f).toFloat()) } } }
        inner.addView(img, LinearLayout.LayoutParams(w, (w * 1.5f).toInt()))
        Discover.poster(this, it.poster, img, "w342", fade = true)
        inner.addView(text(it.title, 17f, Color.WHITE, bold = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER; setPadding(0, px(10f), 0, 0) },
            LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT))
        val facts = listOfNotNull(it.year.ifBlank { null }, if (it.type == "movie") "Movie" else "Series", it.rating.takeIf { r -> r > 0 }?.let { r -> "★ %.1f".format(r) }).joinToString(" · ")
        inner.addView(text(facts, 13f, 0xB3FFFFFF.toInt()).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (p.reason.isNotBlank()) inner.addView(text(p.reason, 13f, 0xFF9FD356.toInt()).apply { maxLines = 2; gravity = Gravity.CENTER; setPadding(0, px(4f), 0, 0) },
            LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT))
        return Ui.focusFrame(this, inner, 12, scale = 1.06f, ringColor = Color.WHITE, ringDp = 3, onClick = { Discover.open(this, it) }).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = px(18f); rightMargin = px(18f) }
        }
    }
}
