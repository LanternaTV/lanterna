package app.lanterna

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.WeakHashMap

/** A favourite for the Metro Home (app or shortcut). */
data class MetroFav(val id: String, val title: String, val icon: Drawable?, val glyph: String?)

/**
 * Metro rethought for TV.
 * Type is the chrome (giant lowercase pivot headings), content first (the focused title's art fills the screen),
 * flat (no corners, glass, blur or shadow), one accent. Motion carries focus between elements:
 *  - one focus object per screen glides and morphs between a white frame (tiles, art) and an accent bar (lists)
 *    with Fluent's point-to-point curve (0.55,0.55,0,1) 250 ms; rows and pages scroll with the same curve
 *  - pages feather in (0,0,0,1) 333 ms, 33–40 ms apart; leave in 167 ms with a fade
 *  - pivot headings slide as one strip, WinJS curve (0.1,0.9,0.2,1)
 * Budget: only translation, scale and alpha animate; nothing re-lays out while moving; no 3D, blur or shadows.
 */
object Metro {
    const val ACCENT = "metro_accent"
    val ACCENTS = linkedMapOf(
        // Lanterna's own colours first (the logo's red and the intro's pleats), then the classic Metro set.
        "lantern" to 0xFFE63946.toInt(), "ember" to 0xFFD0603F.toInt(), "rose" to 0xFFC4466E.toInt(),
        "plum" to 0xFFB85A9C.toInt(), "dusk" to 0xFF7458B8.toInt(), "harbour" to 0xFF3F8FBF.toInt(),
        "cobalt" to 0xFF1BA1E2.toInt(), "teal" to 0xFF00ABA9.toInt(), "emerald" to 0xFF008A00.toInt(),
        "lime" to 0xFF8CBF26.toInt(), "amber" to 0xFFF0A30A.toInt(), "orange" to 0xFFFA6800.toInt(),
        "crimson" to 0xFFA20025.toInt(), "magenta" to 0xFFD80073.toInt(), "violet" to 0xFFAA00FF.toInt(),
        "steel" to 0xFF647687.toInt(),
    )
    fun accentKey(c: Context) = Store.prefs(c).getString(ACCENT, "lantern") ?: "lantern"
    fun accent(c: Context) = ACCENTS[accentKey(c)] ?: 0xFFE63946.toInt()
    /** The Metro theme is on when Home uses the Metro layout; Lanterna's other screens follow it. */
    fun on(c: Context) = HomePrefs.layout(c) == "metro"
    fun motion(c: Context) = Motion.style(c) != "off"

    val PVL = PathInterpolator(0.1f, 0.9f, 0.2f, 1f)
    val POINT = PathInterpolator(0.55f, 0.55f, 0f, 1f)
    val DIRECT = PathInterpolator(0f, 0f, 0f, 1f)
    val OUT = PathInterpolator(0.7f, 0f, 1f, 0.5f)
    val LIGHT: Typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)

    const val PANEL = 0xFF1C1C1F.toInt()
    const val TILE = 0xFF2A2A2E.toInt()
    const val SUB = 0xFF9C9CA3.toInt()
    const val BODY = 0xFFD2D2D6.toInt()
    const val FAINT = 0x47FFFFFF

    fun text(c: Context, s: CharSequence, sp: Float, color: Int = Color.WHITE, light: Boolean = false) = TextView(c).apply {
        text = s; textSize = sp; setTextColor(color); includeFontPadding = false
        if (light) typeface = LIGHT
    }

    /** Blocks slide in from the side and fade up, one after another. */
    fun feather(c: Context, views: List<View>, dx: Float, delay: Long = 0, step: Long = 33) {
        val on = motion(c)
        views.forEachIndexed { i, v ->
            v.animate().cancel()
            if (!on) { v.alpha = 1f; v.translationX = 0f; return@forEachIndexed }
            v.alpha = 0f; v.translationX = dx
            val a = v.animate().alpha(1f).translationX(0f).setStartDelay(delay + i * step).setDuration(333).setInterpolator(DIRECT)
            val big = v.width * v.height > c.resources.displayMetrics.widthPixels * c.resources.displayMetrics.heightPixels / 4
            if (v is ViewGroup && !big && v.width > 0) a.withLayer()
            a.start()
        }
    }

    /** Pivot-style page heading: giant, light, lowercase. */
    fun heading(c: Context, s: String, sp: Float = 56f) = text(c, s.lowercase(), sp, Color.WHITE, light = true).apply {
        maxLines = 1; setPadding(0, 0, 0, Ui.dp(c, 6))
    }

    private val textColors = WeakHashMap<TextView, Int>()

    private fun texts(v: View, out: MutableList<TextView> = mutableListOf()): List<TextView> {
        if (v is TextView) out += v
        if (v is ViewGroup) for (i in 0 until v.childCount) texts(v.getChildAt(i), out)
        return out
    }

    /** On the accent bar every label turns white (greys are unreadable on the accent); back to its colour after. */
    fun whiten(inner: View, on: Boolean) = texts(inner).forEach { t ->
        if (on) { if (!textColors.containsKey(t)) textColors[t] = t.currentTextColor; t.setTextColor(Color.WHITE) }
        else textColors.remove(t)?.let { t.setTextColor(it) }
    }

    private fun flat(d: Drawable?): Drawable? = when (d) {
        null -> null
        is GradientDrawable -> GradientDrawable().apply { setColor(d.color?.defaultColor ?: d.colors?.firstOrNull() ?: TILE) }
        else -> d
    }

    /**
     * Ui.focusFrame while Metro is on, so every Lanterna screen goes flat: list rows (scale 1) get the accent bar,
     * tiles a square white frame and a small grow. Inside a [MetroFrame.follow] host the one gliding frame draws
     * them; anywhere else the view draws its own.
     */
    fun focusable(c: Context, inner: View, scale: Float, innerOn: Drawable?, innerOff: Drawable?, id: String?,
                  onFocus: ((View) -> Unit)?, onLong: (() -> Unit)?, onClick: (() -> Unit)?): FrameLayout {
        val pad = Ui.dp(c, 5)
        val row = scale == 1f
        val off = flat(innerOff); val on = flat(innerOn) ?: off
        val v = FrameLayout(c).apply {
            setPadding(pad, pad, pad, pad)
            isFocusable = true; isClickable = onClick != null; tag = id
            clipChildren = false; clipToPadding = false
            inner.background = off
            addView(inner)
        }
        if (row) MetroFrame.fill(v)
        val ring by lazy { GradientDrawable().apply { setStroke(Ui.dp(c, 3), Color.WHITE) } }
        v.setOnFocusChangeListener { _, f ->
            inner.background = if (!f) off else if (row) null else on
            if (row) whiten(inner, f)
            if (!MetroFrame.followed(v)) {
                v.background = if (!f) null else if (row) android.graphics.drawable.ColorDrawable(accent(c)) else ring
                if (!row) v.animate().scaleX(if (f) scale else 1f).scaleY(if (f) scale else 1f)
                    .setDuration(if (f) 250 else 167).setInterpolator(if (f) PVL else POINT).start()
            }
            if (f) onFocus?.invoke(v)
        }
        if (onClick != null) v.setOnClickListener { onClick() }
        if (onLong != null) v.setOnLongClickListener { onLong(); true }
        return v
    }

    /** A Metro screen's way in: no system slide, the content feathers in instead. Call from onCreate. */
    fun enter(a: Activity) { a.overridePendingTransition(0, 0) }
    /** And out: a short fade (call after finish()). */
    fun leave(a: Activity) { a.overridePendingTransition(0, android.R.anim.fade_out) }

    private val colors = HashMap<String, Int>()

    /** Tile colour for an app: its icon's strongest hue, kept dark enough for white text. */
    fun tileColor(key: String, d: Drawable?, fallback: Int): Int = colors.getOrPut(key) {
        if (d == null) return@getOrPut fallback
        runCatching {
            val n = 32
            val bmp = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
            val old = Rect(d.bounds)
            d.setBounds(0, 0, n, n); d.draw(Canvas(bmp)); d.bounds = old
            val weight = FloatArray(24); val sum = Array(24) { FloatArray(3) }
            val hsv = FloatArray(3)
            for (y in 0 until n) for (x in 0 until n) {
                val p = bmp.getPixel(x, y)
                if (Color.alpha(p) < 200) continue
                Color.colorToHSV(p, hsv)
                if (hsv[1] < 0.25f || hsv[2] < 0.2f) continue
                val b = (hsv[0] / 15f).toInt().coerceIn(0, 23); val w = hsv[1] * hsv[2]
                weight[b] += w; sum[b][0] += hsv[0] * w; sum[b][1] += hsv[1] * w; sum[b][2] += hsv[2] * w
            }
            bmp.recycle()
            val best = weight.indices.maxByOrNull { weight[it] }!!
            if (weight[best] < 4f) return@runCatching 0xFF2C2C30.toInt()
            val w = weight[best]
            Color.HSVToColor(floatArrayOf(sum[best][0] / w, (sum[best][1] / w).coerceIn(0.5f, 0.9f), (sum[best][2] / w).coerceIn(0.38f, 0.62f)))
        }.getOrDefault(fallback)
    }
}

/**
 * The one focus object of a screen: a white frame around tiles and art, an accent bar behind list rows.
 * It glides (and morphs between the two) instead of jumping. Draws under the content, so the frame sits just
 * outside a tile and the bar shows through a row's transparent background.
 */
class MetroFrame(c: Context) : View(c) {
    val cur = RectF(); internal var has = false; private var fill = 0f
    private val from = RectF(); private var fromFill = 0f
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * c.resources.displayMetrics.density; color = Color.WHITE }
    private val bar = Paint().apply { color = Metro.accent(c) }
    private var anim: ValueAnimator? = null
    private val motion = Metro.motion(c)
    var out = 6 * c.resources.displayMetrics.density

    init { isClickable = false; isFocusable = false }
    private var fading = false
    internal var target: View? = null
    /** Never makes its parent bigger: it only takes the size it is given exactly. */
    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(
        if (MeasureSpec.getMode(w) == MeasureSpec.EXACTLY) MeasureSpec.getSize(w) else 0,
        if (MeasureSpec.getMode(h) == MeasureSpec.EXACTLY) MeasureSpec.getSize(h) else 0)
    internal val lastR = Rect()
    fun hide() { anim?.cancel(); has = false; redraw() }
    /** Focus left this frame's area (e.g. Settings menu → page): fade out; it reappears where focus comes back. */
    fun fadeOut() { anim?.cancel(); fading = true; animate().alpha(0f).setDuration(120).withEndAction { if (fading) { has = false; alpha = 1f; fading = false; redraw() } }.start() }

    /** [r] = the item's bounds in this view's parent coordinates; [scale] = how much the item grows when focused. */
    fun moveTo(r: RectF, isFill: Boolean, scale: Float = 1.05f, instant: Boolean = false, ms: Long = 250) {
        if (fading) { animate().cancel(); alpha = 1f; fading = false; has = false }
        val to = RectF(r)
        if (!isFill) { val dx = r.width() * (scale - 1) / 2 + out; val dy = r.height() * (scale - 1) / 2 + out; to.inset(-dx, -dy) }
        val toFill = if (isFill) 1f else 0f
        anim?.cancel()
        if (!has || instant || !motion) { cur.set(to); fill = toFill; has = true; redraw(); return }
        from.set(cur); fromFill = fill
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ms; interpolator = Metro.POINT
            addUpdateListener {
                val f = it.animatedValue as Float
                cur.set(from.left + (to.left - from.left) * f, from.top + (to.top - from.top) * f, from.right + (to.right - from.right) * f, from.bottom + (to.bottom - from.bottom) * f)
                fill = fromFill + (toFill - fromFill) * f
                redraw()
            }
            start()
        }
    }

    /**
     * The white frame is drawn by a twin view on top of everything in the same parent (so a neighbouring tile can't
     * cover it); the accent bar stays underneath (it shows through a list row's transparent background).
     */
    private val over = object : View(c) {
        init { isClickable = false; isFocusable = false }
        override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(
            if (MeasureSpec.getMode(w) == MeasureSpec.EXACTLY) MeasureSpec.getSize(w) else 0,
            if (MeasureSpec.getMode(h) == MeasureSpec.EXACTLY) MeasureSpec.getSize(h) else 0)
        override fun onDraw(cv: Canvas) {
            if (!has || fill >= 1f) return
            ring.alpha = (255 * (1 - fill)).toInt(); cv.drawRect(cur, ring)
        }
    }
    private val sync = android.view.ViewTreeObserver.OnPreDrawListener {
        if (over.alpha != alpha) over.alpha = alpha
        val vis = if (visibility == View.VISIBLE) View.VISIBLE else View.INVISIBLE
        if (over.visibility != vis) over.visibility = vis
        val p = parent as? ViewGroup
        if (p != null && p.indexOfChild(over) != p.childCount - 1) { (over.parent as? ViewGroup)?.removeView(over); p.addView(over, ViewGroup.LayoutParams(-1, -1)) }
        true
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); viewTreeObserver.addOnPreDrawListener(sync) }
    override fun onDetachedFromWindow() { viewTreeObserver.removeOnPreDrawListener(sync); super.onDetachedFromWindow() }
    private fun redraw() { invalidate(); over.invalidate() }

    override fun onDraw(cv: Canvas) {
        if (!has) return
        if (fill > 0f) { bar.alpha = (255 * fill).toInt(); cv.drawRect(cur, bar) }
    }

    companion object {
        private val fills = WeakHashMap<View, Boolean>()
        private val hosts = WeakHashMap<View, Boolean>()
        /** True when [v] sits inside a [follow] host (the gliding frame draws its focus). */
        fun followed(v: View): Boolean { var p: View? = v.parent as? View; while (p != null) { if (hosts[p] == true) return true; p = p.parent as? View }; return false }
        /** Marks a list row: the frame becomes an accent bar behind it. */
        fun fill(v: View) { fills[v] = true }

        /**
         * Follows Android focus inside [host] (a FrameLayout; the frame becomes its first child). Focused tiles grow by
         * [scale]; rows marked with [fill] get the bar instead.
         */
        fun follow(host: FrameLayout, scale: Float = 1.04f, outDp: Int = 6): MetroFrame {
            val f = MetroFrame(host.context)
            f.out = outDp * host.resources.displayMetrics.density
            host.addView(f, 0, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            host.clipChildren = false
            hosts[host] = true
            var first = true
            host.viewTreeObserver.addOnGlobalFocusChangeListener { old, now ->
                if (old != null && fills[old] != true && isIn(old, host)) old.animate().scaleX(1f).scaleY(1f).setDuration(167).setInterpolator(Metro.POINT).start()
                if (now == null || !isIn(now, host)) { if (f.has) f.fadeOut(); f.target = null; return@addOnGlobalFocusChangeListener }
                val isFill = fills[now] == true
                if (!isFill) now.animate().scaleX(scale).scaleY(scale).setDuration(250).setInterpolator(Metro.PVL).start()
                val r = Rect(); now.getDrawingRect(r); host.offsetDescendantRectToMyCoords(now, r)
                f.moveTo(RectF(r), isFill, scale, instant = first); first = false; f.target = now; f.lastR.set(r)
            }
            // The page was rebuilt or moved under the focus (new section, late data): put the frame back on it.
            host.viewTreeObserver.addOnGlobalLayoutListener {
                val now = host.findFocus()
                if (now == null) { if (f.target != null && f.target?.isAttachedToWindow != true) { f.target = null; f.hide() }; return@addOnGlobalLayoutListener }
                val r = Rect(); now.getDrawingRect(r); host.offsetDescendantRectToMyCoords(now, r)
                if (now === f.target && r == f.lastR) return@addOnGlobalLayoutListener
                val fresh = now !== f.target
                if (fresh && fills[now] != true) now.animate().scaleX(scale).scaleY(scale).setDuration(250).setInterpolator(Metro.PVL).start()
                f.target = now; f.lastR.set(r)
                f.moveTo(RectF(r), fills[now] == true, scale, instant = first || !fresh); first = false
            }
            return f
        }

        private fun isIn(v: View, host: View): Boolean { var p: View? = v; while (p != null) { if (p === host) return true; p = p.parent as? View }; return false }
    }
}

/**
 * Home's background art with its shades already painted in (black on the left where the text is, at the bottom where
 * the rows are, and under the headings). Done once per picture on a worker thread, so each frame draws one bitmap
 * instead of the art plus three full-screen gradients (the projector's GPU could not keep 60 fps with those).
 */
class ShadedArt(c: Context, private val w: Int, private val h: Int) : ImageView(c) {
    private var baked: Bitmap? = null
    private var gen = 0
    override fun hasOverlappingRendering() = false
    override fun setImageDrawable(d: Drawable?) {
        val src = (d as? android.graphics.drawable.BitmapDrawable)?.bitmap
        if (src == null || src === baked) { super.setImageDrawable(d); return }
        val my = ++gen
        worker.execute {
            val out = runCatching { bake(src) }.getOrNull()
            post { if (my == gen) { baked = out; if (out != null) super.setImageDrawable(android.graphics.drawable.BitmapDrawable(resources, out)) else super.setImageDrawable(d) } }
        }
    }
    private fun bake(src: Bitmap): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        // centre-crop the source
        val s = maxOf(w / src.width.toFloat(), h / src.height.toFloat())
        val dw = src.width * s; val dh = src.height * s
        cv.drawBitmap(src, null, RectF((w - dw) / 2, (h - dh) / 2, (w + dw) / 2, (h + dh) / 2), Paint(Paint.FILTER_BITMAP_FLAG))
        val p = Paint()
        fun shade(x0: Float, y0: Float, x1: Float, y1: Float, colors: IntArray, r: RectF) {
            p.shader = android.graphics.LinearGradient(x0, y0, x1, y1, colors, null, android.graphics.Shader.TileMode.CLAMP); cv.drawRect(r, p)
        }
        shade(0f, 0f, w * 0.5f, 0f, intArrayOf(Color.BLACK, 0xCC000000.toInt(), 0), RectF(0f, 0f, w * 0.5f, h.toFloat()))
        shade(0f, h * 0.45f, 0f, h.toFloat(), intArrayOf(0, 0xB3000000.toInt(), Color.BLACK), RectF(0f, h * 0.45f, w.toFloat(), h.toFloat()))
        val top = 160 * resources.displayMetrics.density
        shade(0f, 0f, 0f, top, intArrayOf(0x99000000.toInt(), 0), RectF(0f, 0f, w.toFloat(), top))
        return out
    }
    companion object { private val worker = java.util.concurrent.Executors.newSingleThreadExecutor() }
}

/** Ten flat squares for a 1–10 rating: filled ones in the accent (white on an accent bar), the rest outlined. */
class MetroStars(c: Context) : View(c) {
    var n = 0
        set(v) { field = v; invalidate() }
    var light = false
        set(v) { field = v; invalidate() }
    private val fillP = Paint()
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2 * c.resources.displayMetrics.density }
    override fun onDraw(cv: Canvas) {
        val d = resources.displayMetrics.density; val s = height.toFloat(); val gap = 6 * d
        fillP.color = if (light) Color.WHITE else Metro.accent(context)
        line.color = if (light) 0x8CFFFFFF.toInt() else 0x59FFFFFF
        for (i in 0 until 10) {
            val x = i * (s + gap)
            if (i < n) cv.drawRect(x, 0f, x + s, s, fillP) else cv.drawRect(x + d, d, x + s - d, s - d, line)
        }
    }
    override fun onMeasure(w: Int, h: Int) {
        val s = MeasureSpec.getSize(h).takeIf { MeasureSpec.getMode(h) == MeasureSpec.EXACTLY } ?: (22 * resources.displayMetrics.density).toInt()
        setMeasuredDimension((s * 10 + 9 * 6 * resources.displayMetrics.density).toInt(), s)
    }
}

/** Ten flat segments (volume, brightness): filled ones in the accent (white on an accent bar). */
class MetroSeg(c: Context) : View(c) {
    private var frac = 0f
    private val on = Paint().apply { color = Metro.accent(c) }
    private val off = Paint().apply { color = 0x2EFFFFFF }
    var light = false
        set(v) { field = v; invalidate() }
    fun set(f: Float) { val n = f.coerceIn(0f, 1f); if (n != frac) { frac = n; invalidate() } }
    override fun onDraw(cv: Canvas) {
        val n = 10; val gap = 4 * resources.displayMetrics.density; val w = (width - gap * (n - 1)) / n
        val lit = Math.round(frac * n)
        on.color = if (light) Color.WHITE else Metro.accent(context)
        for (i in 0 until n) { val x = i * (w + gap); cv.drawRect(x, 0f, x + w, height.toFloat(), if (i < lit) on else off) }
    }
}

// ====================================================================== Home: the pivot

/** Metro ◀ ▶: two items share a row when their centres are closer than half the taller one (SelfTest checks this). */
fun sameBand(ay: Float, ah: Int, by: Float, bh: Int): Boolean = Math.abs(by - ay) < maxOf(ah, bh) / 2f

class MetroHome(private val a: Activity, private val h: Hooks) {
    class Hooks(
        val favs: () -> List<MetroFav>,
        val launch: (String) -> Unit,
        val long: (String, String) -> Unit,
        val openMedia: (Discover.Item) -> Unit,
        val longMedia: (String, Discover.Item) -> Unit,
        val saveFocus: (String) -> Unit,
    )

    private val c: Context = a
    private val handler = Handler(Looper.getMainLooper())
    private val density = c.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density + 0.5f).toInt()
    private fun dpf(v: Int) = v * density
    private val W = c.resources.displayMetrics.widthPixels
    private val H = c.resources.displayMetrics.heightPixels
    private val accent = Metro.accent(c)
    private val motion = Metro.motion(c)
    private fun D(ms: Long) = if (motion) ms else 0L
    private val LEFT = dp(64)

    val root = FrameLayout(c).apply { setBackgroundColor(Color.BLACK); clipChildren = true }

    // ---- artwork behind (two layers that cross-fade)
    // Same box as Cinema: top-right, 70 % wide and 68 % tall (about a backdrop's own shape, so the whole picture shows
    // instead of a zoomed-in middle), fading into black on the left and above the rows.
    private val artW = (W * 0.70f).toInt()
    private val artH = (H * 0.68f).toInt()
    private val artBoxes = Array(2) { object : FrameLayout(c) { override fun hasOverlappingRendering() = false }.apply { alpha = 0f; addView(ShadedArt(c, artW, artH).apply { scaleType = ImageView.ScaleType.CENTER_CROP },
        FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) } }
    private var artFront = 0
    private var artKey: String? = null
    private var artTask: Runnable? = null
    private var shownItem: Discover.Item? = null

    // ---- pivot headings and clock
    private val pivotBox = FrameLayout(c).apply { clipChildren = false }
    private val strip = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false }
    private val underline = View(c).apply { setBackgroundColor(accent); pivotX = 0f; scaleX = 0f }
    private val clock = Metro.text(c, "", 30f, light = true).apply { setShadowLayer(dpf(8), 0f, 0f, 0xB3000000.toInt()) }
    private val weather = Metro.text(c, "", 13f, 0xFFC8C8CE.toInt()).apply { setShadowLayer(dpf(6), 0f, 0f, 0xB3000000.toInt()) }
    private val pagesBox = FrameLayout(c)

    // ---- pages
    private class Track(val v: FrameLayout, val w: Int) { var tx = 0f }
    private class It(
        val v: View, val x: Int, val y: Int, val w: Int, val hgt: Int, val track: Track?, val fill: Boolean, val tag: String,
        val vy: Int?, val zoom: Boolean, val onFocus: (() -> Unit)?, val ok: () -> Unit, val long: (() -> Unit)?,
    )
    private inner class Page(val name: String, val art: Boolean) {
        val view = FrameLayout(c).apply { clipChildren = true; visibility = View.GONE }
        val blocks = mutableListOf<View>()
        val content = FrameLayout(c).apply { clipChildren = false; clipToPadding = false }
        val frame = MetroFrame(c)
        val items = mutableListOf<It>()
        var i = -1
        lateinit var head: TextView
        init { content.addView(frame, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) }
        /** Clipped area that holds the moving content, at [top] in the page. */
        fun viewport(top: Int): FrameLayout {
            val vp = FrameLayout(c).apply { clipChildren = true; addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2400))) }
            view.addView(vp, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply { topMargin = top })
            blocks += vp
            return vp
        }
    }
    private val pages = mutableListOf<Page>()
    private var cur = 0
    private var header = false
    private var media: List<Pair<String, List<Discover.Item>>> = emptyList()
    private var mediaSig: String? = null
    private var exiting = false

    init {
        val artLeft = W - artW
        artBoxes.forEach { root.addView(it, FrameLayout.LayoutParams(artW, artH).apply { leftMargin = artLeft }) }
        // The shades (left, bottom, top) are baked into the art picture itself (ShadedArt): one full-screen layer, not four.
        pivotBox.addView(strip, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(96)))
        pivotBox.addView(underline, FrameLayout.LayoutParams(dp(100), dp(5)).apply { topMargin = dp(84) })
        root.addView(pivotBox, FrameLayout.LayoutParams(dp(4000), dp(100)).apply { topMargin = dp(22) }) // wider than the screen: headings never get cut
        // Headings slide under the clock: fade them out before they reach it.
        // Headings that would run under the clock fade out instead (placePivot): no box over the art.
        val cb = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.END; addView(clock); addView(weather.apply { setPadding(0, dp(6), 0, 0) }) }
        root.addView(cb, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END or Gravity.TOP).apply { rightMargin = LEFT; topMargin = dp(42) })
        root.addView(pagesBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply { topMargin = dp(150) })
        updateClock()
    }

    // ================================================================== building

    fun setMedia(rows: List<Pair<String, List<Discover.Item>>>) {
        val sig = rows.joinToString("|") { (t, l) -> t + ":" + l.joinToString(",") { it.title + it.progress } }
        if (sig == mediaSig && pages.isNotEmpty()) return
        val first = pages.isEmpty()
        media = rows; mediaSig = sig
        val keepPage = pages.getOrNull(cur)?.name
        val keepTag = pages.getOrNull(cur)?.let { p -> p.items.getOrNull(p.i)?.tag }
        build()
        val j = pages.indexOfFirst { it.name == keepPage }.takeIf { it >= 0 } ?: 0
        show(j, keepTag, animate = first)
    }

    private fun build() {
        pages.forEach { pagesBox.removeView(it.view) }; pages.clear(); strip.removeAllViews()
        val m = media.associate { it.first to it.second }
        // watching: what you're in the middle of
        val watchRows = listOf("Continue watching" to "continue watching", YouTube.ROW_CW to "youtube · continue", "Up next" to "up next")
            .mapNotNull { (k, n) -> m[k]?.takeIf { it.isNotEmpty() }?.let { Triple(k, n, it) } }
        if (watchRows.isNotEmpty()) mediaPage("watching", watchRows)
        val ytRows = listOf(YouTube.ROW_SUBS to "new from subscriptions", YouTube.ROW_REC to "recommended")
            .mapNotNull { (k, n) -> m[k]?.takeIf { it.isNotEmpty() }?.let { Triple(k, n, it) } }
        if (ytRows.isNotEmpty()) mediaPage("youtube", ytRows)
        appsPage()
        val discRows = listOf(Region.movies(c) to "trending in ${Region.name(c).lowercase()}", Region.shows(c) to "shows in ${Region.name(c).lowercase()}",
            "Trending movies" to "trending movies", "Trending shows" to "trending shows")
            .mapNotNull { (k, n) -> m[k]?.takeIf { it.isNotEmpty() }?.let { Triple(k, n, it) } }
        discoverPage(discRows)
        settingsPage()
        pages.forEach { p ->
            p.head = Metro.text(c, p.name, 68f, Metro.FAINT, light = true).apply { letterSpacing = -0.02f; gravity = Gravity.CENTER_VERTICAL }
            strip.addView(p.head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(96)).apply { rightMargin = dp(44) })
            pagesBox.addView(p.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }

    private fun add(p: Page, it: It) { p.items += it }

    /** Hero text for the focused title; returns a binder. */
    private fun hero(p: Page): (Discover.Item) -> Unit {
        val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(66), dp(26), 0, 0) }
        val k = Metro.text(c, "", 15f, accent)
        val t = Metro.text(c, "", 54f, light = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END; letterSpacing = -0.01f; setLineSpacing(0f, 0.92f) }
        val m = Metro.text(c, "", 16f, Metro.SUB)
        val o = Metro.text(c, "", 17f, Metro.BODY).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setLineSpacing(0f, 1.3f) }
        fun lp(w: Int, top: Int) = LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) }
        box.addView(k, lp(ViewGroup.LayoutParams.WRAP_CONTENT, 0))
        box.addView(t, lp(dp(860), 2).apply { leftMargin = -dp(4) })
        box.addView(m, lp(ViewGroup.LayoutParams.WRAP_CONTENT, 10))
        box.addView(o, lp(dp(600), 10))
        p.view.addView(box, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(270)))
        p.blocks += box
        var shown: Discover.Item? = null
        return { it ->
            if (shown !== it) {
                shown = it
                val yt = it.type == YouTube.TYPE
                k.text = when {
                    it.season > 0 && it.progress in 1..99 -> "S${it.season} E${it.episode} · ${it.progress}% watched"
                    it.progress in 1..99 -> "${it.progress}% watched"
                    yt -> "youtube"
                    else -> ""
                }
                t.text = it.title
                // Long titles: two smaller lines instead of one cut-off line; the overview then gives way.
                val long = it.title.length > 26
                t.textSize = if (long) 40f else 54f
                o.maxLines = if (long) 1 else 2
                m.text = if (yt) listOf(it.sub, it.year).filter { s -> s.isNotEmpty() }.joinToString(" · ")
                    else listOfNotNull(it.year.ifEmpty { null }, if (it.type == "movie") "movie" else "series", if (it.rating > 0) "★ %.1f".format(it.rating) else null).joinToString(" · ")
                o.text = if (yt) "OK plays in ${AppActions.youtubeApp(c)?.let { p -> AppActions.label(c, p) } ?: "YouTube"} · hold OK for more"
                    else it.overview.ifEmpty { "OK opens in ${Discover.playerName(c)} · hold OK to rate or add to your watchlist" }
                Metro.feather(c, listOf(k, t, m, o), dpf(24), 0, 30)
            }
            setArt(it) // also when coming back to the page (another page may have cleared it)
        }
    }

    private fun card(it: Discover.Item, w: Int, hgt: Int, poster: Boolean): FrameLayout {
        val card = FrameLayout(c).apply { setBackgroundColor(0xFF161618.toInt()) }
        card.addView(Metro.text(c, it.title, 13f, 0xFF8A8A90.toInt()).apply { gravity = Gravity.CENTER; setPadding(dp(10), 0, dp(10), 0) },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val img = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        card.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        when {
            it.type == YouTube.TYPE -> Discover.poster(c, it.poster, img, targetW = w)
            poster -> Discover.poster(c, it.poster, img, "w342", targetW = w)
            else -> Discover.poster(c, it.backdrop ?: it.poster, img, if (it.backdrop != null) "w780" else "w342", targetW = w)
        }
        if (it.progress in 1..99) {
            card.addView(View(c).apply { setBackgroundColor(0x40FFFFFF) }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4), Gravity.BOTTOM))
            card.addView(View(c).apply { setBackgroundColor(accent) }, FrameLayout.LayoutParams(w * it.progress / 100, dp(4), Gravity.BOTTOM))
        }
        return card
    }

    private fun under(parent: FrameLayout, x: Int, y: Int, w: Int, title: String, sub: String) {
        val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        box.addView(Metro.text(c, title, 14f).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        if (sub.isNotEmpty()) box.addView(Metro.text(c, sub, 13f, Metro.SUB).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(4), 0, 0) })
        parent.addView(box, FrameLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = x; topMargin = y })
    }

    private fun subOf(it: Discover.Item) = when {
        it.type == YouTube.TYPE -> listOf(it.sub, if (it.progress in 1..99) "${it.progress}%" else "").filter { s -> s.isNotEmpty() }.joinToString(" · ")
        it.season > 0 -> "S${it.season} E${it.episode}" + if (it.progress in 1..99) " · ${it.progress}%" else ""
        it.progress in 1..99 -> "${it.progress}%"
        else -> it.year
    }

    /** watching / youtube: hero text over the art, rows of wide cards below; the focused row rises to the top. */
    private fun mediaPage(name: String, rows: List<Triple<String, String, List<Discover.Item>>>) {
        val p = Page(name, art = true); pages += p
        val bind = hero(p)
        p.viewport(dp(268))
        val cw = dp(256); val ch = dp(144); val step = dp(272); val rowH = dp(250)
        rows.forEachIndexed { r, (key, label, items) ->
            val y0 = dp(10) + r * rowH
            p.content.addView(Metro.text(c, label, 22f, light = true), FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = LEFT; topMargin = y0 })
            val list = items.take(20)
            val tr = Track(FrameLayout(c).apply { clipChildren = false }, LEFT + list.size * step + dp(48))
            p.content.addView(tr.v, FrameLayout.LayoutParams(tr.w, dp(220)).apply { topMargin = y0 + dp(40) })
            list.forEachIndexed { i, it ->
                val x = LEFT + i * step
                val v = card(it, cw, ch, poster = false)
                tr.v.addView(v, FrameLayout.LayoutParams(cw, ch).apply { leftMargin = x })
                under(tr.v, x, ch + dp(10), cw, it.title, subOf(it))
                add(p, It(v, x, y0 + dp(40), cw, ch, tr, false, "m:$key:$i", -r * rowH, true, { bind(it) }, { h.openMedia(it) }, { h.longMedia(key, it) }))
            }
        }
    }

    private fun appsPage() {
        val p = Page("apps", art = false); pages += p
        p.viewport(0)
        p.content.addView(Metro.text(c, "apps", 22f, light = true), FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = LEFT })
        val t = dp(168); val g = dp(176)
        h.favs().forEachIndexed { i, f ->
            val col = i % 4; val row = i / 4
            val x = LEFT + col * g; val y = dp(42) + row * g
            val color = if (f.icon != null) Metro.tileColor(f.id, f.icon, Metro.TILE) else accent
            val v = FrameLayout(c).apply { setBackgroundColor(color) }
            if (f.icon != null) v.addView(ImageView(c).apply { setImageDrawable(f.icon); scaleType = ImageView.ScaleType.FIT_CENTER },
                FrameLayout.LayoutParams(dp(76), dp(76), Gravity.CENTER).apply { bottomMargin = dp(12) })
            else v.addView(Ui.icon(c, f.glyph ?: "apps", Color.WHITE, 52), FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER).apply { bottomMargin = dp(12) })
            v.addView(Metro.text(c, f.title, 14f).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END },
                FrameLayout.LayoutParams(t - dp(24), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply { leftMargin = dp(12); bottomMargin = dp(10) })
            p.content.addView(v, FrameLayout.LayoutParams(t, t).apply { leftMargin = x; topMargin = y })
            add(p, It(v, x, y, t, t, null, false, f.id, if (row >= 2) -(dp(42) + (row - 1) * g) else 0, true, null, { h.launch(f.id) }, { h.long(f.id, f.title) }))
        }
        // inputs and the rest: big type, accent bar
        val lx = dp(820)
        p.content.addView(Metro.text(c, "inputs", 22f, light = true), FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = lx + dp(16) })
        val rows = mutableListOf<Triple<String, String, String>>() // id, label, icon
        listOf("hdmi1" to "hdmi 1", "hdmi2" to "hdmi 2").forEach { (id, n) -> if (Shortcuts.find(c, id)?.available(c) == true) rows += Triple("sc:$id", n, "hdmi") }
        if (Shortcuts.find(c, "mirroring")?.available(c) == true) rows += Triple("sc:mirroring", "mirroring", "cast")
        rows += Triple("u:allapps", "all apps", "apps")
        rows += Triple("u:getapps", "get apps", "play_circle")
        rows.forEachIndexed { i, (id, n, ic) ->
            val y = dp(42) + i * dp(64)
            val sub = when (id) { "sc:hdmi1" -> Inputs.status(c, "hdmi1"); "sc:hdmi2" -> Inputs.status(c, "hdmi2"); else -> null }?.removePrefix("● ")
            val r = listRow(n, ic, sub)
            p.content.addView(r, FrameLayout.LayoutParams(dp(380), dp(58)).apply { leftMargin = lx; topMargin = y })
            add(p, It(r, lx, y, dp(380), dp(58), null, true, id, 0, false, null, { h.launch(id) }, null))
        }
    }

    private fun listRow(label: String, icon: String?, sub: String?, sp: Float = 30f): LinearLayout = LinearLayout(c).apply {
        gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), 0, dp(12), 0)
        if (icon != null) addView(Ui.icon(c, icon, Color.WHITE, 28).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(14) })
        addView(Metro.text(c, label, sp, light = true))
        if (!sub.isNullOrEmpty()) addView(Metro.text(c, sub, 14f, 0xB3FFFFFF.toInt()).apply { setPadding(dp(14), dp(4), 0, 0) })
    }

    private fun discoverPage(rows: List<Triple<String, String, List<Discover.Item>>>) {
        val p = Page("discover", art = true); pages += p
        p.viewport(0)
        val s = listRow("search movies & shows", "search", "or hold the mic")
        p.content.addView(s, FrameLayout.LayoutParams(dp(600), dp(56)).apply { leftMargin = dp(48) })
        add(p, It(s, dp(48), 0, dp(600), dp(56), null, true, "d:search", 0, false, { setArt(null) }, { h.launch("sc:trakt_search") }, null))
        val pw = dp(150); val ph = dp(225); val step = dp(166); val rowH = dp(318)
        rows.forEachIndexed { r, (key, label, items) ->
            val y0 = dp(82) + r * rowH
            p.content.addView(Metro.text(c, label, 22f, light = true), FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = LEFT; topMargin = y0 })
            val list = items.take(20)
            val tr = Track(FrameLayout(c).apply { clipChildren = false }, LEFT + list.size * step + dp(48))
            p.content.addView(tr.v, FrameLayout.LayoutParams(tr.w, dp(290)).apply { topMargin = y0 + dp(40) })
            list.forEachIndexed { i, it ->
                val x = LEFT + i * step
                val v = card(it, pw, ph, poster = true)
                tr.v.addView(v, FrameLayout.LayoutParams(pw, ph).apply { leftMargin = x })
                under(tr.v, x, ph + dp(9), pw, it.title, it.year)
                add(p, It(v, x, y0 + dp(40), pw, ph, tr, false, "m:$key:$i", if (r == 0) 0 else -(y0 - dp(10)), true, { setArt(it) }, { h.openMedia(it) }, { h.longMedia(key, it) }))
            }
        }
    }

    private class Setting(val label: String, val desc: String, val id: String)
    /** Settings is a real screen (LauncherSettingsActivity) laid out as this pivot's last page: here it is only the heading. */
    private fun settingsPage() { pages += Page("settings", art = false) }

    // ================================================================== artwork

    /** Hero background per title: TMDB's best text-free backdrop (cards use stills / titled key art, which look bad big). */
    private val heroArt = HashMap<String, String>()
    private var heroFor: String? = null

    private fun setArt(it: Discover.Item?) {
        artTask?.let { handler.removeCallbacks(it) }
        val id = it?.let { x -> "${x.type}:${x.tmdb}" }
        val clean = id?.let { k -> heroArt[k] }
        if (it != null && it.type != YouTube.TYPE && (it.tmdb ?: 0) != 0 && clean == null && heroFor != id) {
            // Look the clean backdrop up once (cached by Discover), then show it.
            heroFor = id
            val app = c.applicationContext
            Discover.io.execute {
                val path = runCatching { Discover.artFor(app, it).first }.getOrNull() ?: ""
                handler.post { heroArt[id!!] = path; heroFor = null; if (shownItem === it) setArt(it) }
            }
            shownItem = it
            return // shown when the lookup answers (usually cached: a few ms)
        }
        shownItem = it
        val path = when { it == null -> null; !clean.isNullOrEmpty() -> clean; it.type == YouTube.TYPE -> it.backdrop ?: it.poster; else -> it.backdrop ?: it.poster }
        val size = if (!clean.isNullOrEmpty() || it?.backdrop != null) "w1280" else "w780"
        val r = Runnable {
            if (path == artKey) return@Runnable
            artKey = path
            val back = 1 - artFront
            val bv = artBoxes[back]; val img = bv.getChildAt(0) as ImageView
            artBoxes[artFront].animate().alpha(0f).setDuration(D(333)).start()
            if (path != null) {
                Discover.poster(c, path, img, size, fade = false, targetW = artW, minScale = 1f)
                bv.animate().cancel(); bv.alpha = 0f
                bv.animate().alpha(1f).setStartDelay(D(60)).setDuration(D(420)).start()
            }
            artFront = back
        }
        artTask = r
        handler.postDelayed(r, if (it == null) 0 else 150)
    }

    // ================================================================== focus and motion

    private fun vx(it: It) = it.x + (it.track?.tx ?: 0f)

    private fun frameFor(p: Page, it: It, instant: Boolean, scale: Float = 1.05f) {
        p.frame.moveTo(RectF(vx(it), it.y.toFloat(), vx(it) + it.w, (it.y + it.hgt).toFloat()), it.fill, scale, instant)
    }

    private fun focus(p: Page, k: Int, instant: Boolean = false) {
        val prev = p.items.getOrNull(p.i)
        if (prev != null && prev !== p.items[k] && !prev.fill) prev.v.animate().scaleX(1f).scaleY(1f).setDuration(D(167)).setInterpolator(Metro.POINT).start()
        p.i = k
        val it = p.items[k]
        it.track?.let { t ->
            var tx = -(it.x - LEFT).toFloat()
            tx = tx.coerceIn(-(t.w - W + LEFT).toFloat().coerceAtLeast(0f), 0f)
            if (t.w <= W) tx = 0f
            t.tx = tx
            if (instant) { t.v.animate().cancel(); t.v.translationX = tx } else t.v.animate().translationX(tx).setDuration(D(250)).setInterpolator(Metro.POINT).start()
        }
        it.vy?.let { vy -> if (instant) { p.content.animate().cancel(); p.content.translationY = vy.toFloat() } else p.content.animate().translationY(vy.toFloat()).setDuration(D(250)).setInterpolator(Metro.POINT).start() }
        if (!it.fill) { if (instant) { it.v.scaleX = 1.05f; it.v.scaleY = 1.05f } else it.v.animate().scaleX(1.05f).scaleY(1.05f).setDuration(D(250)).setInterpolator(Metro.PVL).start() }
        frameFor(p, it, instant)
        it.onFocus?.invoke()
        h.saveFocus(it.tag)
    }

    private fun nav(p: Page, dir: Int): Int? {
        val cIt = p.items.getOrNull(p.i) ?: return null
        val ax = vx(cIt) + cIt.w / 2f; val ay = cIt.y + cIt.hgt / 2f
        var best: Int? = null; var bs = Float.MAX_VALUE
        p.items.forEachIndexed { k, it ->
            if (k == p.i) return@forEachIndexed
            val bx = vx(it) + it.w / 2f; val by = it.y + it.hgt / 2f
            val (pr, s) = when (dir) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> (bx - ax) to Math.abs(by - ay) * 4
                KeyEvent.KEYCODE_DPAD_LEFT -> (ax - bx) to Math.abs(by - ay) * 4
                KeyEvent.KEYCODE_DPAD_DOWN -> (by - ay) to Math.abs(bx - ax) * 1.5f
                else -> (ay - by) to Math.abs(bx - ax) * 1.5f
            }
            if (pr <= dpf(4)) return@forEachIndexed
            // Only things really above/below (or beside): something just a little higher in another column is
            // "beside", not "up" (▲ on the top row of tiles must reach the headings, not the inputs list).
            val vertical = dir == KeyEvent.KEYCODE_DPAD_UP || dir == KeyEvent.KEYCODE_DPAD_DOWN
            // ◀ ▶ stay in the row: at its end they turn the page (switchTo), never jump to a longer row below/above.
            if (!vertical && !sameBand(ay, cIt.hgt, by, it.hgt)) return@forEachIndexed
            if (pr < (if (vertical) cIt.hgt else cIt.w) / 2f) return@forEachIndexed
            if (pr + s < bs) { bs = pr + s; best = k }
        }
        return best
    }

    private fun edgeItem(p: Page, fromLeft: Boolean, y: Float): Int {
        var best = 0; var bs = Float.MAX_VALUE
        p.items.forEachIndexed { k, it ->
            val s = (if (fromLeft) vx(it) else -(vx(it) + it.w)) + Math.abs(it.y + it.hgt / 2f + (it.vy ?: 0) - y) * 3
            if (s < bs) { bs = s; best = k }
        }
        return best
    }

    private fun placePivot(animate: Boolean) {
        val p = pages.getOrNull(cur) ?: return
        pages.forEach { it.head.setTextColor(if (it === p) Color.WHITE else Metro.FAINT) }
        val go = {
            val tx = (LEFT - dp(4) - p.head.left).toFloat()
            if (animate && motion) pivotBox.animate().translationX(tx).setDuration(333).setInterpolator(Metro.PVL).start() else pivotBox.translationX = tx
            val limit = W - dp(250)
            pages.forEach { pg -> val a = if (pg.head.left + tx + pg.head.width > limit) 0f else 1f
                if (animate && motion) pg.head.animate().alpha(a).setDuration(250).start() else pg.head.alpha = a }
            underline.layoutParams = (underline.layoutParams as FrameLayout.LayoutParams).apply { leftMargin = p.head.left + dp(4); width = (p.head.width - dp(8)).coerceAtLeast(1) }
            underline.requestLayout()
        }
        if (p.head.width == 0) p.head.post(go) else go()
    }

    private fun setHeader(on: Boolean) {
        header = on
        val p = pages.getOrNull(cur) ?: return
        underline.animate().scaleX(if (on) 1f else 0f).setDuration(D(250)).setInterpolator(Metro.POINT).start()
        p.frame.animate().alpha(if (on) 0f else 1f).setStartDelay(0).setDuration(D(167)).start()
        p.items.getOrNull(p.i)?.takeIf { !it.fill }?.let { val sc = if (on) 1f else 1.05f; it.v.animate().scaleX(sc).scaleY(sc).setDuration(D(200)).setInterpolator(Metro.POINT).start() }
    }

    /** Shows page [j] (no slide) and focuses [tag] or its first item. */
    private fun show(j: Int, tag: String?, animate: Boolean) {
        cur = j.coerceIn(0, pages.size - 1)
        if (pages[cur].name == "settings" && cur > 0) cur -= 1
        pages.forEachIndexed { k, p -> p.view.visibility = if (k == cur) View.VISIBLE else View.GONE; p.view.alpha = 1f; p.view.translationX = 0f }
        val p = pages[cur]
        placePivot(false)
        if (!p.art) setArt(null)
        val k = tag?.let { t -> p.items.indexOfFirst { it.tag == t } }?.takeIf { it >= 0 } ?: 0
        if (p.items.isNotEmpty()) focus(p, k, instant = true)
        header = false; underline.scaleX = 0f; p.frame.alpha = 1f
        if (animate) enter()
    }

    private fun switchTo(j: Int, dir: Int, toHeader: Boolean, y: Float = 0f) {
        if (j !in pages.indices || j == cur) return
        if (pages[j].name == "settings") { h.launch("u:pivotsettings:" + pages[cur].name); return }
        val a0 = pages[cur]; val b = pages[j]; cur = j
        a0.view.animate().alpha(0f).translationX(-dir * dpf(50)).setDuration(D(167)).setInterpolator(Metro.OUT).withEndAction {
            if (pages.getOrNull(cur) !== a0) { a0.view.visibility = View.GONE; a0.view.alpha = 1f; a0.view.translationX = 0f }
        }.start()
        b.view.animate().cancel(); b.view.alpha = 1f; b.view.translationX = 0f; b.view.visibility = View.VISIBLE
        placePivot(true)
        Metro.feather(c, b.blocks, dir * dpf(70), 60, 40)
        if (!b.art) setArt(null)
        if (b.items.isEmpty()) return
        val k = if (!toHeader && y > 0f) edgeItem(b, dir > 0, y) else b.i.coerceAtLeast(0)
        focus(b, k, instant = true)
        b.frame.animate().cancel()
        if (toHeader) { b.frame.alpha = 0f; header = true; underline.scaleX = 1f; b.items.getOrNull(b.i)?.takeIf { !it.fill }?.v?.let { it.scaleX = 1f; it.scaleY = 1f } }
        else { header = false; underline.scaleX = 0f; b.frame.alpha = 0f; b.frame.animate().alpha(1f).setStartDelay(D(220)).setDuration(D(167)).start() }
    }

    /** Home arrives: headings and the page's blocks feather in from the right. */
    private fun enter() {
        exiting = false
        val p = pages.getOrNull(cur) ?: return
        pages.forEach { pg -> pg.items.forEach { it.v.alpha = 1f } }
        p.items.getOrNull(p.i)?.let { if (!it.fill) { it.v.scaleX = 1.05f; it.v.scaleY = 1.05f } }
        Metro.feather(c, listOf<View>(strip) + p.blocks, dpf(70), 0, 45)
        p.frame.animate().cancel(); p.frame.alpha = 0f
        if (!header) p.frame.animate().alpha(1f).setStartDelay(D(260)).setDuration(D(167)).start()
    }

    /** Leaving for an app: the chosen tile zooms toward you and fades, the page steps back; then [go]. */
    private fun leave(p: Page, it: It, go: () -> Unit) {
        if (!motion || !it.zoom) { go(); return }
        if (exiting) return
        exiting = true
        p.frame.animate().alpha(0f).setStartDelay(0).setDuration(90).start()
        it.v.animate().scaleX(1.3f).scaleY(1.3f).alpha(0f).setDuration(240).setInterpolator(Metro.OUT).start()
        p.blocks.forEach { b -> b.animate().alpha(0.25f).setStartDelay(0).setDuration(167).start() }
        handler.postDelayed({ runCatching(go) }, 70)
        // Nothing opened (an error toast, a menu): come back.
        handler.postDelayed({ if (exiting && a.hasWindowFocus()) { it.v.scaleX = 1.05f; it.v.scaleY = 1.05f; enter() } }, 1500)
    }

    // ================================================================== keys

    private var pressed: It? = null
    private var longFired = false
    private val longRun = Runnable {
        val it = pressed ?: return@Runnable
        longFired = true
        if (!it.fill) it.v.animate().scaleX(1.05f).scaleY(1.05f).setDuration(D(150)).start()
        pages.getOrNull(cur)?.let { p -> frameFor(p, it, false) }
        it.long?.invoke()
    }

    /** Handles the remote on Home. Returns true when used. */
    fun key(e: KeyEvent): Boolean {
        val code = e.keyCode
        val dirs = code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT || code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN
        val ok = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER
        val back = code == KeyEvent.KEYCODE_BACK
        if (!dirs && !ok && !back) return false
        val p = pages.getOrNull(cur) ?: return false
        if (e.action == KeyEvent.ACTION_DOWN) {
            if (dirs) { move(p, code); return true }
            // A held button repeats (or carries the long-press flag): that's a hold, whatever the timer says.
            if (ok && (e.repeatCount > 0 || e.isLongPress) && pressed != null && !longFired) { handler.removeCallbacks(longRun); longRun.run(); return true }
            if (ok && e.repeatCount == 0) {
                if (header) return true
                val it = p.items.getOrNull(p.i) ?: return true
                pressed = it; longFired = false
                if (!it.fill && motion) { it.v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(100).setInterpolator(Metro.POINT).start(); frameFor(p, it, false, 0.96f) }
                handler.postDelayed(longRun, 550)
            }
            return true
        }
        if (e.action == KeyEvent.ACTION_UP) {
            if (ok) {
                handler.removeCallbacks(longRun)
                if (header) { setHeader(false); return true }
                val it = pressed; pressed = null
                if (it == null || longFired) return true
                if (!it.fill) { it.v.animate().scaleX(1.05f).scaleY(1.05f).setDuration(D(120)).start(); frameFor(p, it, false) }
                leave(p, it, it.ok)
                return true
            }
            if (back) {
                when {
                    header -> if (cur != 0) switchTo(0, -1, true)
                    p.items.isNotEmpty() -> setHeader(true)
                }
                return true
            }
        }
        return true
    }

    private fun move(p: Page, code: Int) {
        if (header) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> switchTo(cur - 1, -1, true)
                KeyEvent.KEYCODE_DPAD_RIGHT -> switchTo(cur + 1, 1, true)
                KeyEvent.KEYCODE_DPAD_DOWN -> setHeader(false)
            }
            return
        }
        if (p.items.isEmpty()) { if (code == KeyEvent.KEYCODE_DPAD_UP) setHeader(true); return }
        val n = nav(p, code)
        if (n != null) { focus(p, n); return }
        val it = p.items[p.i]; val y = it.y + it.hgt / 2f + (it.vy ?: 0)
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> setHeader(true)
            KeyEvent.KEYCODE_DPAD_RIGHT -> switchTo(cur + 1, 1, false, y.coerceAtLeast(1f))
            KeyEvent.KEYCODE_DPAD_LEFT -> switchTo(cur - 1, -1, false, y.coerceAtLeast(1f))
        }
    }

    // ================================================================== lifecycle

    private val tick = object : Runnable { override fun run() { updateClock(); handler.postDelayed(this, 30_000) } }

    fun resume(cameBack: Boolean) {
        handler.removeCallbacks(tick); handler.post(tick)
        if (pages.isEmpty()) { build(); show(0, null, animate = true); return }
        if (exiting || cameBack) enter()
    }

    /**
     * The Home button while Home is showing: hop between the main tabs — watching → youtube → apps → discover → watching —
     * landing on the item you were last on in that tab. One press to your apps or to new movies from anywhere.
     */
    fun homeKey() {
        if (pages.isEmpty()) return
        val order = listOf("watching", "youtube", "apps", "discover").map { n -> pages.indexOfFirst { it.name == n } }.filter { it >= 0 }.distinct()
        val at = order.indexOf(cur)
        val j = order[(if (at < 0) 0 else at + 1) % order.size]
        if (j == cur) return
        if (header) setHeader(false)
        switchTo(j, if (j > cur) 1 else -1, false)
    }

    fun pause() { handler.removeCallbacks(tick); handler.removeCallbacks(longRun); pressed = null }

    /** Focuses the item tagged [tag] (any page), else the first thing on the first page. */
    fun focus(tag: String?): Boolean {
        if (pages.isEmpty()) return false
        val j = tag?.let { t -> pages.indexOfFirst { p -> p.items.any { it.tag == t } } }?.takeIf { it >= 0 } ?: 0
        show(j, tag, animate = false)
        return true
    }

    fun updateClock() {
        clock.text = Clock.time(c)
        val w = Weather.now(c) { handler.post { updateClock() } }
        weather.text = if (w != null) "${w.temp}° · ${Weather.describe(w.code, w.day).second.lowercase()}" else Clock.date(c).lowercase()
    }
}
