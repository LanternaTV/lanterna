package app.lanterna

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Picture check (quick panel → Picture check): reads the projector's geometry and optics — digital keystone corners,
 * digital and optical zoom, 4K pixel shift, mounting — and, in Advanced, the picture settings, then scores how close
 * the picture is to what the panel can show and says what to change. Read-only: it only calls XGIMI's own getters
 * (the same ones XGIMI's Settings reads); every fix opens XGIMI's own page or asks first.
 *
 * The score is an estimate, not a measurement: it counts what the settings throw away (pixels lost to keystone or
 * digital zoom, resampling softness, processing that alters the source) — not focus, screen or room light,
 * which the projector can't report.
 */
object PictureCheck {
    private const val SVC = "xgimi.hardware.gmpf.IDisplayManager/default"
    const val ADVANCED = "picture_check_advanced"
    /** Which room the picture is judged for: "dark" (films at night) or "bright" (daylight, lights on). */
    const val ROOM = "picture_check_room"
    fun bright(c: Context) = Store.prefs(c).getString(ROOM, "dark") == "bright"

    enum class Level { GOOD, OK, BAD, INFO }
    /** One finding: what it is, its value, what to do, how many points it costs, and a fix (shortcut id / action). */
    data class Item(val title: String, val value: String, val tip: String?, val level: Level, val cost: Int, val fix: String? = null, val fixLabel: String? = null)
    data class Report(val score: Int, val geometry: List<Item>, val picture: List<Item>, val error: String? = null)

    // ---------------- reading ----------------

    /** Parcel words after the status word, as ints. */
    private fun words(out: String): List<Int>? {
        if (!out.contains("Parcel(") || out.contains("Error")) return null
        return Regex("\\b([0-9a-f]{8})\\b").findAll(out.substringAfter("Parcel(")).map { it.value.toLong(16).toInt() }.toList()
    }
    private fun call(code: Int, args: String = "") = LocalAdb.exec("service call $SVC $code $args".trim())
    /** Single int result (exception word, then the value). */
    private fun int(code: Int, args: String = ""): Int? = words(call(code, args))?.let { if (it.size >= 2 && it[0] == 0) it[1] else null }

    data class Geo(
        val corners: List<Pair<Int, Int>>?, val opticalZoom: Int?, val opticalMax: Int?, val digitalZoom: Int?, val digitalMax: Int?,
        val xpr: Boolean?, val putMode: Int?, val kstMode: Int?,
    )

    fun readGeo(): Geo {
        val corners = Keystone.parseCorners(call(14))
        // st_ZoomStep: [exc, ret, non-null, size, optical, digital]; st_ZoomStepRange: [exc, ret, non-null, size, optMin, optMax, digMin, digMax]
        val zs = words(call(98)); val zr = words(call(97))
        val opt = zs?.getOrNull(4); val dig = zs?.getOrNull(5)
        val optMax = zr?.getOrNull(5); val digMax = zr?.getOrNull(7)
        return Geo(corners, opt, optMax, dig, digMax, int(45)?.let { it != 0 }, int(3), int(84))
    }

    // ---------------- judging ----------------

    /** Area of the corner quad (TL, TR, BL, BR) as a fraction of the panel. */
    fun areaFraction(cs: List<Pair<Int, Int>>): Double {
        val p = listOf(cs[0], cs[1], cs[3], cs[2]) // clockwise
        var a = 0.0
        for (i in p.indices) { val (x1, y1) = p[i]; val (x2, y2) = p[(i + 1) % p.size]; a += x1.toDouble() * y2 - x2.toDouble() * y1 }
        return kotlin.math.abs(a) / 2 / (Keystone.W.toDouble() * Keystone.H)
    }

    fun judgeGeo(g: Geo): List<Item> {
        val out = mutableListOf<Item>()
        // Keystone: any warp resamples every pixel (softer detail, aliasing on fine lines) and drops the pixels outside the quad.
        val cs = g.corners
        if (cs == null) out += Item("Keystone", "Couldn't read", null, Level.INFO, 0)
        else {
            val off = Keystone.maxOffset(cs)
            val area = areaFraction(cs)
            if (off <= 2) out += Item("Keystone", "None — the picture uses every pixel", null, Level.GOOD, 0)
            else {
                val lost = ((1 - area) * 100)
                val cost = (6 + lost * 1.5).toInt().coerceAtMost(35)
                out += Item("Keystone (digital)", "Corners moved up to $off px · picture uses ${"%.1f".format(area * 100)}% of the panel",
                    "Digital keystone resamples every pixel, which softens fine detail and text. Square the projector to the screen " +
                        "(or use Tilt shift, which moves the lens optically), then Remove keystone. The alignment pattern (Test patterns) helps line it up." +
                        if (off <= 24) " At this size it's mild — most people won't see it from the sofa." else "",
                    if (off <= 24) Level.OK else Level.BAD, if (off <= 24) cost.coerceAtMost(8) else cost, "remove_keystone", "Remove keystone")
            }
        }
        // Digital zoom: shrinks the image inside the panel — fewer pixels, resampled.
        val dz = g.digitalZoom
        if (dz != null) {
            if (dz == 0) out += Item("Digital zoom", "Off", null, Level.GOOD, 0)
            else out += Item("Digital zoom", "Step $dz of ${g.digitalMax ?: "?"}",
                "Digital zoom shrinks the picture inside the panel: fewer pixels and resampled. Use optical zoom (Tilt shift page) " +
                    "or move the projector to size the picture instead, then set digital zoom back to 0.",
                if (dz <= 2) Level.OK else Level.BAD, (4 + dz * 2).coerceAtMost(30), "zoom", "Tilt shift & zoom")
        }
        // Optical zoom / lens shift: lossless.
        if (g.opticalZoom != null) out += Item("Optical zoom", "Step ${g.opticalZoom} of ${g.opticalMax ?: "?"} · lossless",
            "Optical zoom and lens shift move the lens, so they cost no sharpness — the right way to size and place the picture.", Level.GOOD, 0)
        // 4K pixel shift (XPR).
        if (g.xpr != null) {
            if (g.xpr) out += Item("4K pixel shift (XPR)", "On — full 3840 × 2160", null, Level.GOOD, 0)
            else out += Item("4K pixel shift (XPR)", "Off — native panel resolution only",
                "The panel shows 4K by shifting each pixel; with it off, fine detail drops to the panel's native resolution.", Level.BAD, 15, "picture_adjust", "Picture settings")
        }
        // Mounting.
        g.putMode?.let { m ->
            val name = when (m) { 0 -> "Front, table"; 1 -> "Front, ceiling"; 2 -> "Rear, table"; 3 -> "Rear, ceiling"; else -> "Mode $m" }
            out += Item("Projection", name, null, Level.INFO, 0)
        }
        out += Item("Focus", "Not reported by the projector",
            "Open the focus pattern and check the smallest text from your seat. If it's soft, run Auto-correct (it refocuses too).",
            Level.INFO, 0, "patterns:02-focus", "Focus pattern")
        return out
    }

    fun score(items: List<Item>) = (100 - items.sumOf { it.cost }).coerceIn(0, 100)

    fun band(s: Int) = when { s >= 95 -> "Ideal"; s >= 85 -> "Very good"; s >= 70 -> "Good"; s >= 50 -> "Fair"; else -> "Needs work" }

    /** Reads everything (blocking: runs local ADB) and judges it. */
    fun run(c: Context, advanced: Boolean): Report {
        val wasOn = try { LocalAdb.ensureOn(c) } catch (t: Throwable) { return Report(0, emptyList(), emptyList(), t.message ?: "ADB failed") }
        return try {
            val geo = judgeGeo(readGeo())
            val pic = if (advanced) PictureSettings.judge(PictureSettings.read(), bright(c)) else emptyList()
            Report(score(geo + pic), geo, pic)
        } catch (t: Throwable) { Report(0, emptyList(), emptyList(), "Couldn't read: ${t.message ?: t.javaClass.simpleName}") }
        finally { if (!wasOn && !Store.prefs(c).getBoolean(Setup.KEEP_ADB, false)) runCatching { AdbState.disable(c) } }
    }
}

/**
 * The window: a sheet on the right like the quick panel, over whatever is playing (so you can see the picture
 * you're judging). Big score ring, then Geometry & optics, then (Advanced) Picture settings, each with a fix button.
 */
class PictureCheckActivity : Activity() {
    private lateinit var body: LinearLayout
    private val h = Handler(Looper.getMainLooper())
    private val glass by lazy { HomePrefs.glass(this) }
    private val SHEET_BG get() = if (glass) 0xFA101014.toInt() else 0xF50A0A0A.toInt()
    private val TILE get() = if (glass) 0xFF1B1B21.toInt() else 0xFF171717.toInt()
    private val TILE_ON get() = if (glass) 0xFF34343C.toInt() else 0xFF2C2C2C.toInt()
    private val LABEL = 0xFFF2F2F2.toInt()
    private val VALUE = 0xFF9A9A9A.toInt()
    private val HEAD = 0xFF6E6E6E.toInt()
    private val GOOD = 0xFF7BC86C.toInt(); private val OK = 0xFFE8C15A.toInt(); private val BAD = 0xFFE8795A.toInt()
    private var advanced = false
    private var report: PictureCheck.Report? = null

    private fun dp(v: Int) = Ui.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); Motion.screenIn(this)
        advanced = Store.prefs(this).getBoolean(PictureCheck.ADVANCED, false)
        val scrim = FrameLayout(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.RIGHT_LEFT, intArrayOf(0x99000000.toInt(), 0x33000000, 0x00000000))
        }
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(26), dp(26), dp(26), dp(26)); clipChildren = false; clipToPadding = false }
        val sheet = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false; clipChildren = false; clipToPadding = false
            clipToOutline = true // rounded corners clip the scrolling cards (a fading edge drew a hard box here)
            background = if (glass) GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFA1C1C22.toInt(), SHEET_BG, 0xFA08080A.toInt())).apply { cornerRadius = dp(30).toFloat() }
                else GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(SHEET_BG); setStroke(1, 0x1FFFFFFF) }
            addView(body)
        }
        // The glass rim sits on a frame that doesn't scroll (as the ScrollView's foreground it scrolled with the content).
        val frame = FrameLayout(this).apply { if (glass) foreground = Glass.Rim(this@PictureCheckActivity, FloatArray(8) { dp(30).toFloat() }); addView(sheet) }
        scrim.addView(frame, FrameLayout.LayoutParams(dp(520), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END).apply { topMargin = dp(18); bottomMargin = dp(18); rightMargin = dp(18) })
        setContentView(scrim)
    }

    override fun onResume() { super.onResume(); load() }

    /** Each load's number: only the newest answer is drawn (quick Advanced/room toggles start several reads). */
    private var gen = 0
    /** An XGIMI pop-up opened from a fix is on screen; read again when it closes. */
    private var popup = false

    private fun load() {
        // Remember the focused card before anything is redrawn; keep the last result on screen while reading again.
        val keep = currentFocus?.tag as? String
        render(report, keep) // the last result (or "Reading…") with up-to-date chips, until the new one arrives
        val app = applicationContext; val adv = advanced; val n = ++gen
        Thread { val r = PictureCheck.run(app, adv); h.post { if (!isFinishing && n == gen) { report = r; render(r, keep) } } }.start()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && popup) { popup = false; load() }
    }

    private fun render(r: PictureCheck.Report?, keepTag: String? = null) {
        val c = this
        val keep = keepTag ?: currentFocus?.tag
        body.removeAllViews()
        val head = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(5), 0, dp(5), dp(10)) }
        head.addView(Ui.text(c, "Picture check", 22f, LABEL, medium = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val brightRoom = PictureCheck.bright(c)
        head.addView(chip(if (brightRoom) "☀ Bright room" else "☾ Dark room", false, "room") {
            Store.prefs(c).edit().putString(PictureCheck.ROOM, if (brightRoom) "dark" else "bright").apply()
            if (!advanced) { advanced = true; Store.prefs(c).edit().putBoolean(PictureCheck.ADVANCED, true).apply() }
            load()
        })
        head.addView(View(c), LinearLayout.LayoutParams(dp(6), 1))
        head.addView(chip(if (advanced) "Advanced: on" else "Advanced: off", advanced, "adv") {
            advanced = !advanced; Store.prefs(c).edit().putBoolean(PictureCheck.ADVANCED, advanced).apply(); load()
        })
        body.addView(head)
        if (r == null) {
            body.addView(Ui.text(c, "Reading the projector…", 15f, VALUE).apply { setPadding(dp(5), dp(30), 0, dp(30)) })
            body.post { body.findViewWithTag<View>("adv")?.requestFocus() }
            return
        }
        if (r.error != null) {
            body.addView(Ui.text(c, r.error, 15f, BAD).apply { setPadding(dp(5), dp(20), 0, 0) })
            body.post { body.findViewWithTag<View>("adv")?.requestFocus() }
            return
        }
        // Score ring + summary.
        val top = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(5), dp(4), dp(5), dp(6)) }
        top.addView(ScoreRing(c, r.score, colorFor(r.score)), LinearLayout.LayoutParams(dp(96), dp(96)))
        val words = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), 0, 0, 0) }
        words.addView(Ui.text(c, PictureCheck.band(r.score), 20f, LABEL, medium = true))
        val all = r.geometry + r.picture
        val fixes = all.count { it.level == PictureCheck.Level.BAD || it.level == PictureCheck.Level.OK }
        words.addView(Ui.text(c, (if (fixes == 0) "Nothing to fix" else "Things you could improve: $fixes") +
            " · ${r.score}% of the ideal picture", 13f, VALUE).apply { setPadding(0, dp(3), 0, 0) })
        words.addView(Ui.text(c, if (advanced) "Geometry, optics and picture settings · judged for a ${if (PictureCheck.bright(c)) "bright" else "dark"} room"
            else "Geometry and optics · turn on Advanced for picture settings",
            12f, HEAD).apply { setPadding(0, dp(3), 0, 0) })
        top.addView(words, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        body.addView(top)

        // Most important first.
        section("Geometry & optics"); order(r.geometry).forEach { item(it) }
        // Dolby Vision setup: screen size and gain that match the real picture, checked on the Dolby Vision test pattern.
        body.addView(chip("Dolby Vision setup →", false, "dolby") { startActivity(android.content.Intent(c, DolbyGuideActivity::class.java)) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10); leftMargin = dp(5) })
        if (advanced) { section("Picture settings"); if (r.picture.isEmpty()) hint("Couldn't read the picture settings.") else order(r.picture).forEach { item(it) } }
        hint("An estimate from the settings: it counts pixels and detail the settings throw away, not focus, screen or room light. " +
            "Nothing is changed unless you press a button.")
        body.post { (keep?.let { body.findViewWithTag<View>(it) } ?: body.findViewWithTag<View>("adv"))?.requestFocus() }
    }

    /** Biggest losses first, then what's fine, then information. */
    private fun order(l: List<PictureCheck.Item>) = l.sortedWith(compareByDescending<PictureCheck.Item> { it.cost }.thenBy { it.level == PictureCheck.Level.INFO })

    private fun colorFor(s: Int) = when { s >= 85 -> GOOD; s >= 70 -> OK; else -> BAD }

    private fun section(t: String) = body.addView(Ui.text(this, t.uppercase(), 11f, HEAD, medium = true).apply {
        letterSpacing = 0.08f; setPadding(dp(5), dp(16), 0, dp(8))
    })
    private fun hint(t: String) = body.addView(Ui.text(this, t, 12f, HEAD).apply { setPadding(dp(5), dp(14), dp(5), 0) })

    private fun item(it: PictureCheck.Item) {
        val c = this
        val card = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(12)) }
        val row = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL }
        val dot = View(c).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(when (it.level) {
            PictureCheck.Level.GOOD -> GOOD; PictureCheck.Level.OK -> OK; PictureCheck.Level.BAD -> BAD; else -> 0xFF5A5A5A.toInt() }) } }
        row.addView(dot, LinearLayout.LayoutParams(dp(9), dp(9)).apply { rightMargin = dp(10) })
        row.addView(Ui.text(c, it.title, 15f, LABEL, medium = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (it.cost > 0) row.addView(Ui.text(c, "−${it.cost}", 13f, if (it.level == PictureCheck.Level.BAD) BAD else OK, medium = true))
        card.addView(row)
        card.addView(Ui.text(c, it.value, 13f, VALUE).apply { setPadding(dp(19), dp(3), 0, 0) })
        if (it.tip != null && it.level != PictureCheck.Level.GOOD) card.addView(Ui.text(c, it.tip, 12.5f, 0xFFC8C8C8.toInt()).apply { setPadding(dp(19), dp(6), 0, 0); setLineSpacing(0f, 1.15f) })
        if (it.fix != null && it.level != PictureCheck.Level.GOOD) card.addView(Ui.text(c, "OK → ${it.fixLabel ?: "Fix"}", 12f, LABEL, medium = true).apply { setPadding(dp(19), dp(8), 0, 0) })
        val focusable = it.fix != null && it.level != PictureCheck.Level.GOOD
        val v = Ui.focusFrame(c, card, 14, scale = 1.02f, innerOff = Ui.rounded(c, TILE, 14), innerOn = Ui.rounded(c, TILE_ON, 14),
            id = "pc:${it.title}", ringColor = Color.WHITE, ringDp = 2) { if (focusable) fix(it.fix!!) } // no fix: OK does nothing (a toast only repeated the card)
        body.addView(v, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) })
    }

    private fun fix(id: String) {
        if (id == "remove_keystone") { Keystone.confirmRemove(this) { load() }; return }
        // Patterns and XGIMI's pop-ups come back here (Back), with the score read again.
        if (id.startsWith("patterns:")) { PatternsActivity.open(this, id.substringAfter(':')); return }
        val s = Shortcuts.find(this, id) ?: run { Ui.toast(this, "Not available"); return }
        if (s.isPopup(this)) { popup = true; s.launch(applicationContext)?.let { popup = false; Ui.toast(this, "${s.label}: $it") }; return }
        finish()
        h.postDelayed({ s.launch(applicationContext)?.let { L.toast(applicationContext, "${s.label}: $it", Toast.LENGTH_LONG).show() } }, 120)
    }

    private fun chip(label: String, selected: Boolean, tag: String, run: () -> Unit): View {
        val c = this
        val inner = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(13), 0, dp(13), 0)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)) }
        inner.addView(Ui.text(c, label, 13f, if (selected) Color.BLACK else LABEL, medium = true))
        fun shape(fill: Int, edge: Boolean) = GradientDrawable().apply { cornerRadius = 9999f; setColor(fill); if (edge) setStroke(1, 0x33FFFFFF) }
        return Ui.focusFrame(c, inner, 9999, scale = 1.06f, innerOff = if (selected) shape(0xFFF2F2F2.toInt(), false) else shape(Color.TRANSPARENT, true),
            innerOn = if (selected) shape(Color.WHITE, false) else shape(TILE_ON, true), id = tag, ringColor = Color.WHITE, ringDp = 2, onClick = run)
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_UP && e.keyCode == KeyEvent.KEYCODE_MENU) { finish(); return true }
        return super.dispatchKeyEvent(e)
    }
}

/** Score ring: grey track, coloured arc, number in the middle. Static (drawn once). */
class ScoreRing(c: Context, private val score: Int, color: Int) : View(c) {
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = Ui.dp(c, 7).toFloat(); this.color = 0xFF2A2A2A.toInt() }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = Ui.dp(c, 7).toFloat(); strokeCap = Paint.Cap.ROUND; this.color = color }
    private val num = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = Color.WHITE; textAlign = Paint.Align.CENTER; textSize = Ui.dp(c, 30).toFloat(); typeface = Ui.MEDIUM }
    private val r = RectF()
    override fun onDraw(cv: Canvas) {
        val s = track.strokeWidth / 2; r.set(s, s, width - s, height - s)
        cv.drawArc(r, 0f, 360f, false, track)
        cv.drawArc(r, -90f, 360f * score / 100f, false, arc)
        cv.drawText("$score", width / 2f, height / 2f - (num.descent() + num.ascent()) / 2, num)
    }
}

/**
 * Advanced: the picture settings, read from XGIMI's TV manager (IGmTvManager, window 0) and display manager — the same
 * getters XGIMI's picture page uses. Judged against a reference picture for films and shows (accurate colour,
 * nothing invented or removed), the way a calibrator would set it up.
 */
object PictureSettings {
    private const val TV = "xgimi.hardware.gmpf.IGmTvManager/default"
    private const val DM = "xgimi.hardware.gmpf.IDisplayManager/default"

    /** Runs a shell command for the getters: ADB's shell by default; Playback info may pass its own. */
    @Volatile var shell: (String) -> String = { LocalAdb.exec(it) }

    private fun get(svc: String, code: Int, args: String = ""): Int? {
        val out = shell("service call $svc $code $args".trim())
        if (!out.contains("Parcel(") || out.contains("Error")) return null
        val w = Regex("\\b([0-9a-f]{8})\\b").findAll(out.substringAfter("Parcel(")).map { it.value.toLong(16).toInt() }.toList()
        return if (w.size >= 2 && w[0] == 0) w[1] else null
    }
    private fun tv(code: Int, win: Boolean = true) = get(TV, code, if (win) "i32 0" else "")

    data class Pic(
        val mode: Int?, val brightness: Int?, val contrast: Int?, val saturation: Int?, val sharpness: Int?, val hue: Int?,
        val gains: List<Int?>, val gamma: Int?, val memc: Int?, val originalFps: Int?, val nr: Int?, val localContrast: Int?,
        val dynContrast: Int?, val aiContrast: Int?, val colorEnhance: Int?, val superRes: Int?, val signal: Int?, val hdrTone: Int?,
        val iris: Int?, val colorTemp: Int?, val colorSpace: Int?, val laser: Int?, val dynBlack: Int?, val contrastEnh: Int?,
        val boost: Int?, val dvMode: Int?, val dvSize: Int?, val dvGain: Int?, val ambient: Int?,
    )

    /** Dolby Vision setup: laser level, iris (f × 10), Dolby screen size (inches) and gain (× 10). */
    fun dolby() = listOf(get(DM, 7), tv(200, false), tv(76, false), tv(77, false))

    /** What Playback info needs: picture mode, motion smoothing level, original-frame-rate switch, super resolution, signal. */
    data class Brief(val mode: Int?, val memc: Int?, val originalFps: Int?, val superRes: Int?, val signal: Int?,
                     val iris: Int? = null, val dvGain: Int? = null)
    fun brief(): Brief { val sig = tv(78, false); return Brief(tv(34), tv(32), tv(161), tv(121, false), sig, tv(200, false), if (sig == 2) tv(77, false) else null) }

    /** Just what the quick panel shows: picture mode, laser level (1–10), iris (f × 10). Needs ADB already on. */
    fun quick(): Triple<Int?, Int?, Int?> = Triple(tv(34), get(DM, 7), tv(200, false))

    fun read(): Pic {
        val mode = tv(34)
        return Pic(mode, tv(8), tv(6), tv(10), tv(12), tv(14), listOf(18, 20, 22, 24, 26, 28).map { tv(it) }, tv(116), tv(32), tv(161), tv(30),
            tv(49), tv(114), tv(157), tv(112), tv(121, false), tv(78, false), tv(175), tv(200, false), get(DM, 5),
            mode?.let { get(DM, 103, "i32 0 i32 $it") }, get(DM, 7), get(DM, 174), get(DM, 167),
            get(DM, 152), tv(75, false), tv(76, false), tv(77, false), get(DM, 60))
    }

    val MODES = mapOf(1 to "Movie", 3 to "Custom", 4 to "Game", 5 to "Performance", 9 to "Sport", 10 to "AI picture", 26 to "HDR Vivid", 29 to "Master colour accuracy", 40 to "Office", 2 to "IMAX Enhanced")
    val LEVEL = listOf("Off", "Weak", "Medium", "Strong", "Auto")
    /** Iris f-number (× 10) → share of full light, from the firmware's table. */
    val IRIS_PCT = mapOf(20 to 100, 30 to 80, 40 to 60, 55 to 40, 70 to 20)
    fun irisShare(i: Int?): Int = if (i == null) 100 else IRIS_PCT[i] ?: IRIS_PCT.entries.minByOrNull { Math.abs(it.key - i) }!!.value
    private fun gammaName(g: Int) = when (g) { in 0..8 -> "Gamma %.1f".format(1.8 + g * 0.1); 10 -> "BT.1886"; 11 -> "ST.2084 (PQ)"; 12 -> "HLG"; else -> "Mode $g" }
    fun signalName(s: Int?) = when (s) { 1 -> "HDR10"; 2 -> "Dolby Vision"; 4 -> "HLG"; 5 -> "HDR10+"; 6 -> "HDR Vivid"; else -> "SDR" }

    /** [bright] = judge for a lit room (daylight): more light, lifted shadows and contrast help there; accuracy rules the dark. */
    fun judge(p: Pic, bright: Boolean = false): List<PictureCheck.Item> {
        val G = PictureCheck.Level.GOOD; val O = PictureCheck.Level.OK; val B = PictureCheck.Level.BAD; val I = PictureCheck.Level.INFO
        fun item(t: String, v: String, tip: String?, l: PictureCheck.Level, cost: Int, fix: String? = "picture_adjust", fl: String? = "Picture settings") =
            PictureCheck.Item(t, v, tip, l, cost, fix, fl)
        val out = mutableListOf<PictureCheck.Item>()
        val hdr = p.signal != null && p.signal != 0
        val dolby = p.signal == 2
        out += item("Signal", signalName(p.signal) + " · what's playing now", null, I, 0, null, null)

        if (dolby) {
            // Dolby Vision has its own two modes and Dolby's own tone mapping; XGIMI's processing is off in both.
            val dvName = when (p.dvMode) { 0 -> "Dolby Vision Bright"; 1 -> "Dolby Vision Soft"; 2 -> "Dolby Vision Custom"; else -> "Dolby Vision" }
            out += when {
                p.dvMode == 1 && !bright -> item("Picture mode", "$dvName · Dolby's reference", null, G, 0)
                p.dvMode == 0 && bright -> item("Picture mode", "$dvName · made for lit rooms", null, G, 0)
                p.dvMode == 0 -> item("Picture mode", dvName, "Bright lifts Dolby's tone curve (+0.3) for lit rooms. In the dark, Soft shows it as mastered.", O, 2, "picture_mode", "Picture mode")
                p.dvMode == 1 -> item("Picture mode", dvName, "In a lit room Bright lifts shadows and mid-tones inside Dolby's tone mapping, without clipping.", O, 2, "picture_mode", "Picture mode")
                else -> item("Picture mode", dvName, null, I, 0, "picture_mode", "Picture mode")
            }
            if (p.dvSize != null && p.dvGain != null) {
                // Dolby tone-maps for the light it expects (screen size × gain). A narrowed iris cuts the real light, so the
                // picture comes out darker than Dolby planned: dull midtones. Matching gain = screen gain × iris light share.
                val share = irisShare(p.iris)
                val match = Math.round(p.dvGain * share / 100.0).toInt().coerceAtLeast(5)   // tenths
                val f = "%.1f".format(java.util.Locale.US, (p.iris ?: 20) / 10.0); val g = "%.1f".format(java.util.Locale.US, match / 10.0)
                out += if (share < 95 && p.dvGain - match >= 2) item("Dolby screen", "${p.dvSize}\" · gain %.1f".format(p.dvGain / 10.0),
                    "The iris (f/$f) lets through only $share% of the light, so Dolby expects a brighter picture than you get and midtones look dull. " +
                        "Set the Dolby screen gain to $g, or open the iris to f/2.0.", O, 3)
                else item("Dolby screen", "${p.dvSize}\" · gain %.1f".format(p.dvGain / 10.0),
                    "Dolby uses these to work out how bright the picture really is (about 307 nits on a 100\", gain-1.0 screen). Enter your real screen size and gain " +
                        "(a plain wall is about 1.0). A lower gain makes Dolby render brighter.", I, 0)
            }
        } else p.mode?.let { m ->
            val name = MODES[m] ?: "Mode $m"
            out += when (m) {
                29 -> item("Picture mode", "$name · XGIMI's reference", null, G, 0)
                2, 26 -> item("Picture mode", name, null, G, 0)
                1 -> item("Picture mode", name, "Movie starts with DCI-P3 colour, the warm Movie white and extra processing; the checks below score how yours is set. " +
                    "Master colour accuracy is the reference: Rec.709, BT.1886, D65, processing off.", I, 0, "picture_mode", "Picture mode")
                3 -> item("Picture mode", name, "Custom modes start from Movie, Sport or Master colour accuracy; the checks below score how it's set.", I, 0, "picture_mode", "Picture mode")
                10 -> item("Picture mode", name, "AI picture is a fixed vivid preset: oversaturated colour table, widest gamut and a cool white, with AI contrast and super-resolution on. " +
                    "Its scene-detection AI never runs on this firmware, and its settings are locked. " + if (bright) "Fine for daytime TV; Movie gives more control." else "Use Master colour accuracy for films.",
                    if (bright) O else B, if (bright) 5 else 12, "picture_mode", "Picture mode")
                9 -> item("Picture mode", name, "Sport stretches normal video to BT.2020 colour (oversaturated) with the vivid colour table and noise reduction off.", if (bright) O else B, if (bright) 5 else 10, "picture_mode", "Picture mode")
                5 -> item("Picture mode", name, "Performance forces Boost light and the widest gamut, with a loud fan and mains power only. " +
                    if (bright) "It's the brightest option for a very bright room." else "Too much light and colour for a dark room.", if (bright) I else B, if (bright) 0 else 10, "picture_mode", "Picture mode")
                4 -> item("Picture mode", name, "Game cuts input lag for playing; for films use Master colour accuracy or Movie.", O, 4, "picture_mode", "Picture mode")
                40 -> item("Picture mode", name, "Office is Rec.709 with a warm white, tuned for slides. Movie or Master colour accuracy suit films.", O, 3, "picture_mode", "Picture mode")
                else -> item("Picture mode", name, "Master colour accuracy shows films and shows as mastered.", O, 4, "picture_mode", "Picture mode")
            }
        }
        // Processing that changes the source.
        val memcOn = p.memc != null && p.memc > 0 && p.originalFps != 1
        out += if (!memcOn) item("Motion smoothing", if (p.originalFps == 1) "Original frame rate" else "Off", null, G, 0)
            else item("Motion smoothing", LEVEL.getOrElse(p.memc!!) { "${p.memc}" }, "Smoothing invents in-between frames: films look like video (\"soap opera\") and fast motion can warp. " +
                "Set it to Off or Original frame rate for films; Weak is fine for sport.", if (p.memc == 1) O else B, if (p.memc == 1) 3 else 8)
        p.sharpness?.let { s ->
            out += when {
                s <= 30 -> item("Sharpness", "$s", null, G, 0)
                s <= 50 -> item("Sharpness", "$s", "Sharpening above ~30 adds halos around edges and grain. 0–25 shows the detail that's really there.", O, 3)
                else -> item("Sharpness", "$s", "High sharpening adds visible halos and harsh grain. Bring it down to 0–25.", B, 7)
            }
        }
        p.nr?.let { n ->
            out += when (n) {
                0 -> item("Noise reduction", "Off", null, G, 0)
                1, 4 -> item("Noise reduction", LEVEL[n], "Fine for streams; with good sources (Blu-ray, 4K remux) Off keeps film grain and fine texture.", O, 1)
                2 -> item("Noise reduction", "Medium", "Medium smooths away film grain and fine texture (skin, fabric). Weak or Off looks more natural on good streams.", O, 4)
                else -> item("Noise reduction", LEVEL.getOrElse(n) { "$n" }, "Strong noise reduction wipes out fine detail and makes faces waxy. Use Off or Weak.", B, 8)
            }
        }
        // Hidden by XGIMI while HDR plays, so they can't be changed (or scored) then.
        if (!hdr) {
            if (bright) {
                val punch = listOfNotNull(p.localContrast?.takeIf { it > 0 }?.let { "local contrast" }, p.dynContrast?.takeIf { it == 1 }?.let { "dynamic contrast" },
                    p.aiContrast?.takeIf { it == 1 }?.let { "AI contrast" })
                out += if (punch.isNotEmpty()) item("Contrast helpers", punch.joinToString(", ") + " on", null, G, 0)
                    else item("Contrast helpers", "All off", "In a lit room, dynamic contrast, AI contrast and local contrast (Medium) add the punch that room light washes out.", O, 3)
            } else {
                p.localContrast?.let { l -> out += if (l == 0) item("Local contrast", "Off", null, G, 0)
                    else item("Local contrast", LEVEL.getOrElse(l) { "$l" }, "Local contrast reshapes tones per area: punchy, but it crushes shadow detail and changes the look. Off for accuracy.", if (l == 1) O else B, if (l == 1) 1 else 4) }
                if (p.dynContrast == 1) out += item("Dynamic contrast", "On", "Changes the tone curve scene by scene, so brightness pumps and shadows shift. Off for films.", O, 3)
                if (p.aiContrast == 1) out += item("AI contrast", "On", "Adjusts contrast on its own per scene. Off for an accurate picture.", O, 3)
            }
            if (p.colorEnhance == 1) out += item("Colour optimisation", "On", "Pushes colours beyond the source (oversaturated skin and skies). " + if (bright) "Optional in daylight." else "Off for accurate colour.", if (bright) I else O, if (bright) 0 else 4)
        }
        if (p.dynBlack == 1) {
            val tint = (p.laser ?: 10) <= 5 && p.colorTemp == 0
            out += when {
                bright -> item("Dynamic black", "On", "It deepens projected black in dark scenes, but in a lit room the black you see is room light on the screen, so it does almost nothing.", I, 0)
                tint -> item("Dynamic black", "On", "At low brightness with the cool Standard white, the laser dimming tints dark scenes blue (it skips the calibrated colour table). Turn it off, or use a warmer white.", O, 2)
                else -> item("Dynamic black", "On", "Dims the laser in dark scenes and lifts the pixels to match: darker bars and fades. Off if you see brightness pumping or a blue cast.", I, 0)
            }
        }
        if (p.superRes != null && p.superRes != 0) out += item("Super resolution", "On", "Adds artificial edge detail; can look crisp on low-res streams but adds artefacts on 4K.", O, 2)

        // Tone and colour.
        p.gamma?.let { g ->
            out += when {
                hdr -> item("Gamma", gammaName(g), null, I, 0)
                bright -> when {
                    g in 2..4 -> item("Gamma", gammaName(g) + " · lifts shadows above the room light", null, G, 0)
                    g == 10 || g in 5..8 -> item("Gamma", gammaName(g), "In a lit room ${gammaName(g)} sinks dark detail below the room light on the screen. Use 2.2, or 2.0–2.1 in strong sun.", O, 3)
                    else -> item("Gamma", gammaName(g), "Too flat even for daylight: the picture looks washed out. Use 2.0–2.2.", O, 2)
                }
                g == 10 || g in 5..6 -> item("Gamma", gammaName(g) + " · reference for dark rooms", null, G, 0)
                g == 4 -> item("Gamma", gammaName(g), "2.2 is fine with some light on; in a dark room BT.1886 or 2.4 gives the depth films are graded with.", O, 1)
                g in 2..7 -> item("Gamma", gammaName(g), "For films in the dark use BT.1886 or 2.4. ${gammaName(g)} makes shadows ${if (g < 4) "washed out" else "too dark"}.", O, 2)
                else -> item("Gamma", gammaName(g), "BT.1886 (dark room) or 2.2 (some light) matches how films are mastered.", B, 5)
            }
        }
        p.colorSpace?.let { cs ->
            val n = when (cs) { 1 -> "BT.2020"; 2 -> "DCI-P3"; 3 -> "Rec.709"; 4 -> "Native (widest)"; 7 -> "Adobe RGB"; else -> "Mode $cs" }
            out += when {
                hdr -> if (cs == 1 || cs == 2) item("Colour space", n, null, G, 0) else item("Colour space", n, "For HDR use BT.2020 (or Auto) so the wide colours land where they should.", O, 3)
                cs == 3 -> item("Colour space", "$n · right for SDR", null, G, 0)
                bright && (cs == 2 || cs == 4) -> item("Colour space", n, "Wider than the Rec.709 that SDR is made in: more vivid, which helps against room light, but skin and greens drift.", O, 2)
                else -> item("Colour space", n, "SDR films and shows are made in Rec.709. $n stretches them: oversaturated, orange skin, neon greens.", B, 8)
            }
        }
        p.colorTemp?.let { t ->
            out += when (t) {
                24 -> item("Colour temperature", "D65 · the film standard", null, G, 0)
                16, 17 -> item("Colour temperature", if (t == 16) "Movie" else "Warm", "D65 is the white point films are graded on; ${if (t == 16) "Movie" else "Warm"} is close.", O, 2, "brightness", "Brightness & colour")
                0 -> item("Colour temperature", "Standard (cool)", "Standard is bluish. D65 (or Warm) is the white films are graded on.", B, 5, "brightness", "Brightness & colour")
                else -> item("Colour temperature", "Mode $t", "D65 is the white point films are graded on.", I, 0, "brightness", "Brightness & colour")
            }
        }
        fun near(v: Int?, name: String, lo: Int, hi: Int, tip: String) { v ?: return
            out += if (v in lo..hi) item(name, "$v", null, G, 0) else item(name, "$v", tip, if (v in lo - 10..hi + 10) O else B, if (v in lo - 10..hi + 10) 2 else 5) }
        near(p.brightness, "Brightness (black level)", 45, 55, "This sets the black level, not light output: too high greys out blacks, too low crushes shadow detail. Keep it near 50.")
        near(p.contrast, "Contrast (white level)", 45, 60, "Too high clips bright detail (clouds, faces in sunlight); too low dulls the picture. Keep it near 50.")
        near(p.saturation, "Colour (saturation)", 45, if (bright) 58 else 55, "Away from 50 colours drift from the source. 50 is accurate" + if (bright) "; 52–56 counters room light." else ".")
        near(p.hue, "Tint", 48, 52, "Tint shifts skin tones toward green or magenta. 50 is neutral.")
        val wb = p.gains.filterNotNull()
        if (wb.isNotEmpty()) out += if (wb.all { it == 50 }) item("White balance", "Factory (all 50)", null, G, 0)
            else item("White balance", "Custom (${wb.joinToString("/")})", "Custom gains: fine if you calibrated with a meter; otherwise put them back to 50.", I, 0)

        // Light: depends on the room. Iris f-number → share of full light (firmware table).
        val irisPct = IRIS_PCT
        p.iris?.let { i ->
            val v = "f/%.1f".format(i / 10.0) + (irisPct[i]?.let { " · $it% of full light" } ?: "")
            out += if (bright) when {
                i <= 20 -> item("Iris", "$v · wide open", null, G, 0, "iris", "Iris")
                i <= 30 -> item("Iris", v, "Open it to f/2.0 for 25% more light against the room.", O, 2, "iris", "Iris")
                else -> item("Iris", v, "In a lit room light beats contrast: f/2.0 lets ${(100.0 / (irisPct[i] ?: 100) - 1).times(100).toInt()}% more light through.", B, 6, "iris", "Iris")
            } else when {
                i in 30..55 -> item("Iris", v, null, G, 0, "iris", "Iris")
                i < 30 -> item("Iris", v, "Wide open gives the most light but the greyest blacks. f/3.0–5.5 deepens blacks in a dark room.", I, 0, "iris", "Iris")
                else -> item("Iris", v, "f/7.0 gives the deepest blacks but only 20% of the light, and locks the brightness setting. Fine on a small screen.", I, 0, "iris", "Iris")
            }
        }
        if (p.boost == 1) out += item("Light (laser)", "Boost (10+) · maximum", if (bright) null else "Boost is for bright rooms: in the dark it greys blacks and widens colour.",
            if (bright) G else O, if (bright) 0 else 3, "brightness", "Brightness")
        else p.laser?.let { l ->
            out += if (bright) when {
                l >= 9 -> item("Light (laser)", "$l of 10", null, G, 0, "brightness", "Brightness")
                l >= 6 -> item("Light (laser)", "$l of 10", "Turn it up to 9–10 (or Boost): more projected light is the only thing that beats room light.", O, 3, "brightness", "Brightness")
                else -> item("Light (laser)", "$l of 10", "Far too dim for a lit room: the room light on the screen becomes your black. Turn it up to 9–10.", B, 7, "brightness", "Brightness")
            } else when {
                l in 3..7 -> item("Light (laser)", "$l of 10", null, G, 0, "brightness", "Brightness")
                l < 3 -> item("Light (laser)", "$l of 10", "Very dim: fine on a small screen, but HDR loses its highlights.", I, 0, "brightness", "Brightness")
                else -> item("Light (laser)", "$l of 10", "In a dark room 3–7 is easier on the eyes and quieter, and blacks look deeper. Keep 8–10 for HDR or daytime.", I, 0, "brightness", "Brightness")
            }
        }
        if (bright && p.ambient == 1) out += item("Ambient adaptation", "On", "It runs the laser at full in a lit room and dims it when the room goes dark. Any manual brightness change switches it off.", I, 0)
        if (hdr) p.hdrTone?.let { t -> out += if (t == 1) item("HDR tone mapping", "Dynamic", null, G, 0)
            else item("HDR tone mapping", "Static", "Dynamic tone mapping adapts each scene to what the projector can show: more highlight detail in HDR.", O, 3) }
        return out
    }
}
