package app.lanterna

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.math.max
import kotlin.math.min

/**
 * Design system for Lanterna: Material 3 dark,
 * translucent "glass" cards over a background of soft glows.
 *
 * Built for a 32-bit MT9681 that must keep 4K playback smooth:
 *  - the glows are rendered ONCE into a small bitmap per theme and scaled up (no live blur);
 *  - glass = translucent fill + 1 px edge (no backdrop blur);
 *  - focus animates only scale on a hardware layer (no relayout, no shadows);
 *  - drawables for focus states are created once per view, never per focus change.
 */
object Ui {
    // Colours and glass layers
    const val BG = 0xFF0E0B0B.toInt()
    /** The accent (Settings → Home screen → Accent colour; lantern red by default). Refreshed by [sync]. */
    @JvmField var PRIMARY = 0xFFE63946.toInt()
    const val ON_PRIMARY = 0xFFFFFFFF.toInt()
    const val TEXT = 0xFFE3E3DB.toInt()
    const val SUBTLE = 0xFFC9C0B8.toInt()
    const val OUTLINE = 0xFF938A84.toInt()
    const val SEL = 0xFF4A3332.toInt()
    const val ON_SEL = 0xFFF1DCD8.toInt()
    /** Picks up the accent colour the user chose (called whenever a screen draws its background). */
    fun sync(c: Context) { PRIMARY = Metro.accent(c) }
    // Frosted (milky) tiles: light fill over the glows, lighter still when focused.
    const val GLASS = 0x29E3E3DB
    const val EDGE = 0x2EE3E3DB
    const val GLASS_FOCUS = 0x47E3E3DB
    const val LIGHT8 = 0x14E3E3DB
    const val LIGHT10 = 0x1AE3E3DB
    const val LIGHT12 = 0x1FE3E3DB
    // Spec says 55 % with a live blur; this firmware's compositor has no window blur
    // (ro.surface_flinger.supports_background_blur unset), so sheets are opaque frosted grey.
    const val SHEET = 0xFF282423.toInt()
    const val SHEET_TOP = 0xFF302B2A.toInt()
    const val SHEET_EDGE = 0x24E3E3DB
    const val DIM = 0x59000000

    // Older names still used by Page/Speech/Voice screens.
    const val CARD = GLASS
    const val CARD_FOCUS = GLASS_FOCUS
    val ACCENT get() = PRIMARY
    val GOOD get() = PRIMARY

    val EASE = PathInterpolator(0.2f, 0f, 0f, 1f)
    val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    /** Background themes: base colour + the three glows (top-right, bottom-left, centre). */
    class Theme(val base: Int, val glows: IntArray)
    val THEMES = linkedMapOf(
        // Default: warm near-black with lantern-red and ember glows.
        "Lantern" to Theme(0xFF0E0A0A.toInt(), intArrayOf(0xFFE63946.toInt(), 0xFF7A2E1F.toInt(), 0xFF4A1F28.toInt())),
        "Green" to Theme(BG, intArrayOf(0xFF76B900.toInt(), 0xFF1F6E68.toInt(), 0xFF304F00.toInt())),
        "Midnight" to Theme(0xFF0A0D14.toInt(), intArrayOf(0xFF2F5BD8.toInt(), 0xFF1F3F6E.toInt(), 0xFF23305A.toInt())),
        "Aurora" to Theme(0xFF081412.toInt(), intArrayOf(0xFF1FB89A.toInt(), 0xFF1F6E68.toInt(), 0xFF3A2F7A.toInt())),
        "Graphite" to Theme(0xFF101010.toInt(), intArrayOf(0xFF5A5A5A.toInt(), 0xFF3A3A3A.toInt(), 0xFF444444.toInt())),
        "Ember" to Theme(0xFF120A08.toInt(), intArrayOf(0xFFD2691E.toInt(), 0xFF7A2E1F.toInt(), 0xFF5A3A10.toInt())),
        // Deep black with only a whisper of green — best contrast on a projector.
        "Black" to Theme(0xFF000000.toInt(), intArrayOf(0xFF1C2B06.toInt(), 0xFF071414.toInt(), 0xFF0B0B0B.toInt())),
    )

    fun theme(c: Context): String {
        val p = Store.prefs(c)
        // One-time move to the new design's default (old builds defaulted to "Midnight").
        if (!p.getBoolean("theme_v2", false)) p.edit().putString("theme", "Green").putBoolean("theme_v2", true).apply()
        // Lanterna rebrand: the old green default becomes the lantern look.
        if (!p.getBoolean("theme_v3", false)) p.edit().putString("theme", if (p.getString("theme", "Green") == "Green") "Lantern" else p.getString("theme", "Lantern")).putBoolean("theme_v3", true).apply()
        return p.getString("theme", "Lantern")!!.takeIf { it in THEMES } ?: "Lantern"
    }

    private val glowCache = HashMap<String, Bitmap>()

    /** The full-screen background: base colour + pre-rendered glows. Cheap to draw (one bitmap). */
    fun background(c: Context): Drawable = sync(c).let { if (Metro.on(c)) ColorDrawable(Color.BLACK) else GlowDrawable(THEMES[theme(c)]!!, glow(theme(c))) }

    private fun glow(name: String): Bitmap = glowCache.getOrPut(name) {
        val t = THEMES[name]!!
        val w = 384; val h = 216; val s = w / 1920f // render at 1/5 size; gradients scale up smoothly
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val cv = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        // (centre x, centre y, radius x, radius y) in design pixels: the mock-up's ovals plus their blur.
        val ovals = arrayOf(floatArrayOf(1580f, 190f, 630f, 580f), floatArrayOf(260f, 1000f, 636f, 536f), floatArrayOf(990f, 630f, 494f, 394f))
        for (i in 0..2) {
            val col = t.glows[i]
            val g = RadialGradient(0f, 0f, 1f,
                intArrayOf(withAlpha(col, 0.42f), withAlpha(col, 0.24f), withAlpha(col, 0f)),
                floatArrayOf(0f, 0.5f, 1f), Shader.TileMode.CLAMP)
            g.setLocalMatrix(Matrix().apply { setScale(ovals[i][2] * s, ovals[i][3] * s); postTranslate(ovals[i][0] * s, ovals[i][1] * s) })
            p.shader = g
            cv.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        }
        bmp
    }

    private fun withAlpha(c: Int, a: Float) = (c and 0x00FFFFFF) or ((a * 255).toInt() shl 24)

    private class GlowDrawable(private val t: Theme, private val bmp: Bitmap) : Drawable() {
        private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        override fun draw(canvas: Canvas) { canvas.drawColor(t.base); canvas.drawBitmap(bmp, null, bounds, paint) }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.OPAQUE
    }

    fun dp(c: Context, v: Int) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), c.resources.displayMetrics).toInt()

    fun rounded(c: Context, color: Int, radius: Int) = GradientDrawable().apply {
        cornerRadius = if (Metro.on(c)) 0f else dp(c, radius).toFloat(); setColor(color)
    }

    /**
     * Frosted card with a 1 px light edge. The standard fills get a soft top-to-bottom sheen
     * (a 2-stop gradient — no blur, no extra layers).
     */
    fun glass(c: Context, radius: Int, fill: Int = GLASS, edge: Int = EDGE) = if (Metro.on(c)) GradientDrawable().apply {
        // Metro: flat, square, no rim.
        setColor(when (fill) { GLASS -> Metro.TILE; GLASS_FOCUS -> 0xFF3A3A40.toInt(); SHEET -> Metro.PANEL; else -> fill })
    } else GradientDrawable().apply {
        cornerRadius = dp(c, radius).toFloat()
        when (fill) {
            GLASS -> { orientation = GradientDrawable.Orientation.TOP_BOTTOM; colors = intArrayOf(0x38E3E3DB, 0x1FE3E3DB) }
            GLASS_FOCUS -> { orientation = GradientDrawable.Orientation.TOP_BOTTOM; colors = intArrayOf(0x5CE3E3DB, 0x3DE3E3DB) }
            SHEET -> { orientation = GradientDrawable.Orientation.TOP_BOTTOM; colors = intArrayOf(SHEET_TOP, SHEET) }
            else -> setColor(fill)
        }
        setStroke(1, edge)
    }

    fun pillShape(c: Context, fill: Int, edge: Int = 0) = GradientDrawable().apply {
        cornerRadius = if (Metro.on(c)) 0f else 9999f; setColor(fill); if (edge != 0) setStroke(1, edge)
    }

    fun text(c: Context, s: CharSequence, sp: Float, color: Int = TEXT, medium: Boolean = false) = TextView(c).apply {
        text = s; setTextColor(color); setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        if (medium) typeface = MEDIUM
        includeFontPadding = false
    }

    /** A Material glyph from res/drawable/ic_<name>.xml, tinted. */
    fun icon(c: Context, name: String, tint: Int, sizeDp: Int): ImageView = ImageView(c).apply {
        val res = c.resources.getIdentifier("ic_$name", "drawable", c.packageName)
        if (res != 0) setImageDrawable(c.getDrawable(res)!!.mutate().apply { setTint(tint) })
        layoutParams = LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp))
    }

    /** Coloured rounded square holding a glyph (tone colours) or an app's own icon. */
    fun iconBox(c: Context, tone: Looks.Tone, glyph: String?, appIcon: Drawable?, sizeDp: Int, radiusDp: Int): FrameLayout {
        val box = FrameLayout(c).apply {
            background = rounded(c, tone.bg, radiusDp)
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(dp(c, sizeDp), dp(c, sizeDp))
        }
        if (glyph != null) {
            val g = sizeDp * 56 / 100
            box.addView(icon(c, glyph, tone.fg, g), FrameLayout.LayoutParams(dp(c, g), dp(c, g), Gravity.CENTER))
        } else if (appIcon != null) {
            box.addView(ImageView(c).apply { setImageDrawable(appIcon); scaleType = ImageView.ScaleType.FIT_CENTER },
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        return box
    }

    /**
     * The one focus style (spec "Focus & motion"): 3 dp green ring with a gap, scale [scale],
     * 200 ms with the spec's easing. [inner] keeps its own size; the frame adds the ring gap around it.
     * [innerOn]/[innerOff] optionally swap the inner background (e.g. glass -> lighter glass).
     */
    fun focusFrame(
        c: Context, inner: View, radiusDp: Int, scale: Float = 1.06f,
        innerOn: Drawable? = null, innerOff: Drawable? = null, id: String? = null,
        onFocus: ((View) -> Unit)? = null, onLong: (() -> Unit)? = null, ringColor: Int = PRIMARY, ringDp: Int = 3, onClick: (() -> Unit)?,
    ): FrameLayout {
        if (Metro.on(c)) return Metro.focusable(c, inner, scale, innerOn, innerOff, id, onFocus, onLong, onClick)
        val pad = dp(c, 5)
        // Cards (scale != 1) follow Settings → Look; list rows (scale 1) keep the plain ring.
        val ring = if (scale != 1f) Motion.focusDrawable(c, radiusDp, ringColor, ringDp)
            else GradientDrawable().apply { cornerRadius = dp(c, radiusDp + 5).toFloat(); setStroke(dp(c, ringDp), ringColor) }
        return FrameLayout(c).apply {
            setPadding(pad, pad, pad, pad)
            isFocusable = true; isClickable = onClick != null; tag = id
            clipChildren = false; clipToPadding = false
            if (innerOff != null) inner.background = innerOff
            addView(inner)
            setOnFocusChangeListener { v, f ->
                v.background = if (f) ring else null
                if (innerOn != null) inner.background = if (f) innerOn else innerOff
                if (scale != 1f) Motion.focus(v, f, scale, radiusDp)
                if (f) onFocus?.invoke(v)
            }
            if (onClick != null) setOnClickListener { onClick() }
            if (onLong != null) setOnLongClickListener { onLong(); true }
        }
    }

    /** Glass pill button (icon + label), used for inputs and secondary actions. */
    fun pill(
        c: Context, label: CharSequence, icon: String?, iconTint: Int = SUBTLE, heightDp: Int = 43,
        sub: CharSequence? = null, subColor: Int = SUBTLE, fill: Int = GLASS, id: String? = null,
        onFocus: ((View) -> Unit)? = null, onClick: () -> Unit,
    ): FrameLayout {
        val row = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(c, if (icon != null) 13 else 21), 0, dp(c, 17), 0)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(c, heightDp))
        }
        if (icon != null) row.addView(icon(c, icon, iconTint, 19).apply {
            (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(c, 8)
        })
        row.addView(text(c, label, 14f, TEXT, medium = true))
        if (sub != null) row.addView(text(c, sub, 14f, subColor).apply { setPadding(dp(c, 6), 0, 0, 0) })
        return focusFrame(c, row, 9999, innerOff = pillShape(c, fill, EDGE), innerOn = pillShape(c, GLASS_FOCUS, EDGE),
            id = id, onFocus = onFocus, onClick = onClick)
    }

    /** Small key-cap hint: [Hold OK] Options. */
    fun hint(c: Context, key: String, what: String) = LinearLayout(c).apply {
        gravity = Gravity.CENTER_VERTICAL
        addView(text(c, key, 12f, TEXT, medium = true).apply {
            setPadding(dp(c, 7), dp(c, 2), dp(c, 7), dp(c, 2))
            background = GradientDrawable().apply { cornerRadius = dp(c, 5).toFloat(); setStroke(1, 0x4DE3E3DB) }
        })
        addView(text(c, what, 12f, SUBTLE).apply { setPadding(dp(c, 6), 0, 0, 0) })
    }

    fun dashedCard(c: Context, radiusDp: Int) = GradientDrawable().apply {
        cornerRadius = dp(c, radiusDp).toFloat(); setColor(0x0AE3E3DB)
        setStroke(1, 0x47E3E3DB, dp(c, 6).toFloat(), dp(c, 4).toFloat())
    }

    fun toast(c: Context, m: String) = L.toast(c, m, Toast.LENGTH_LONG).show()
}

/**
 * A row that keeps the focused tile in a fixed column (spec: no edge-scrolling).
 * Overrides HorizontalScrollView's own "scroll the child into view" maths.
 */
class FixedRow(c: Context) : HorizontalScrollView(c) {
    init { isHorizontalScrollBarEnabled = false; clipChildren = false; clipToPadding = false; isFillViewport = false }

    override fun computeScrollDeltaToGetChildRectOnScreen(rect: Rect): Int {
        val strip = getChildAt(0) ?: return 0
        val maxScroll = max(0, strip.width - width)
        val target = (rect.left - strip.paddingLeft).coerceIn(0, maxScroll)
        return target - scrollX
    }

    /**
     * ◀ ▶ never leave the row: at either end Android would otherwise search the whole screen and land on the
     * nearest tile of another row (often one scrolled off-screen). At an end the tile stays and gives a small nudge.
     */
    override fun focusSearch(focused: View?, direction: Int): View? = stay(this, focused, direction, super.focusSearch(focused, direction))

    companion object {
        /** ◀ ▶ from inside [row]: a target outside it is refused (the focused tile stays and nudges). ▲ ▼ unchanged. */
        fun stay(row: View, focused: View?, direction: Int, next: View?): View? {
            if (focused == null || (direction != View.FOCUS_LEFT && direction != View.FOCUS_RIGHT)) return next
            if (next != null && inside(next, row)) return next
            bump(focused, if (direction == View.FOCUS_LEFT) -1 else 1)
            return focused
        }

        fun inside(v: View, row: View): Boolean {
            var p: View? = v
            while (p != null) { if (p === row) return true; p = p.parent as? View }
            return false
        }

        /** A short sideways nudge: "this is the end of the row". */
        private val bumping = java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>())
        fun bump(v: View, dir: Int) {
            if (!bumping.add(v)) return
            val d = v.resources.displayMetrics.density * 6 * dir
            v.animate().translationX(d).setDuration(70).withEndAction {
                v.animate().translationX(0f).setDuration(110).withEndAction { bumping.remove(v) }.start()
            }.start()
        }
    }
}

/** A plain row of tiles (no scrolling) that keeps ◀ ▶ inside it, like [FixedRow]. */
open class StayRow(c: Context) : LinearLayout(c) {
    override fun focusSearch(focused: View?, direction: Int): View? = FixedRow.stay(this, focused, direction, super.focusSearch(focused, direction))
}

/** A title's identity that survives reordering (tags tiles, so focus stays on the same title after a reload). */
fun Discover.Item.navKey(): String = tmdb?.takeIf { it != 0 }?.let { "$type:$it" } ?: jf ?: px ?: imdb ?: poster ?: title

/** Device state shown in the top bar. */
object Status {
    fun online(c: Context): Boolean = runCatching {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        cm.getNetworkCapabilities(cm.activeNetwork)?.let {
            it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        } ?: false
    }.getOrDefault(false)

    @Suppress("DEPRECATION")
    fun bluetooth(): Boolean = runCatching { android.bluetooth.BluetoothAdapter.getDefaultAdapter()?.isEnabled == true }.getOrDefault(false)
}

/** Home-screen switches (Home settings → Home screen). */
object HomePrefs {
    fun hints(c: Context) = Store.prefs(c).getBoolean("show_hints", true)
    fun inputs(c: Context) = Store.prefs(c).getBoolean("show_inputs", true)
    fun openLastOnWake(c: Context) = Store.prefs(c).getBoolean("open_last_on_wake", false)
    /** Home layout: true = Cinema (spotlight + content rows, pure black), false = Classic. */
    fun cinema(c: Context) = Store.prefs(c).getBoolean("home_cinema", true)
    /** Home layout: cinema, posters, minimal, metro — or classic (= home_cinema off). */
    val LAYOUTS = linkedMapOf("cinema" to "Cinema", "posters" to "Posters",
        "minimal" to "Minimal", "metro" to "Metro", "classic" to "Classic")
    fun layout(c: Context): String {
        if (!cinema(c)) return "classic"
        val l = Store.prefs(c).getString("home_layout", "cinema") ?: "cinema"
        // "Full-screen art" was a layout until 2026-12-11; its users move to Cinema.
        if (l == "fullbleed") { Store.prefs(c).edit().putString("home_layout", "cinema").apply(); return "cinema" }
        return l
    }
    fun setLayout(c: Context, l: String) = Store.prefs(c).edit().putBoolean("home_cinema", l != "classic")
        .putString("home_layout", if (l == "classic") "cinema" else l).apply()
    /** Liquid Glass style (frosted, blurred panels over the artwork). */
    fun glass(c: Context) = Store.prefs(c).getString("ui_style", "standard") == "glass"
    fun set(c: Context, key: String, on: Boolean) = Store.prefs(c).edit().putBoolean(key, on).apply()
}

// ================================================================ Lanterna launcher

class HomeActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var root: LinearLayout
    private lateinit var clock: TextView
    private lateinit var date: TextView
    private lateinit var wifiIcon: ImageView
    private lateinit var btIcon: ImageView
    private var hdmiPills = mutableMapOf<String, FrameLayout>()
    private var lastSig: String? = null
    private val iconCache = HashMap<String, Drawable?>()

    // banner
    private class Item(val id: String, val title: String, val desc: String, val tone: Looks.Tone, val glyph: String?, val appIcon: Drawable?,
                       val isApp: Boolean)
    private var bannerItems: List<Item> = emptyList()
    private var bannerIndex = 0
    private lateinit var bannerBox: FrameLayout
    private lateinit var bTitle: TextView
    private lateinit var bStatus: TextView
    private lateinit var bResumeLabel: TextView
    private lateinit var bOpen: View
    private lateinit var bDots: LinearLayout
    private lateinit var bArt: FrameLayout
    private lateinit var bResume: View

    private val tick = object : Runnable {
        override fun run() {
            updateClock()
            val now = System.currentTimeMillis()
            handler.postDelayed(this, 60_000 - now % 60_000 + 50) // once a minute, on the minute
        }
    }
    private val rotate = object : Runnable {
        override fun run() {
            if (!cinema && ::bannerBox.isInitialized) {
                val inBanner = currentFocus?.let { isInside(it, bannerBox) } == true
                if (!inBanner && bannerItems.size > 1) { bannerIndex = (bannerIndex + 1) % bannerItems.size; bindBanner() }
            }
            handler.postDelayed(this, 9_000)
        }
    }

    // Move mode for the favourites row (Hold OK → Move).
    private var moving: String? = null
    /** True when Home was opened fresh or via the Home key: focus the banner's Resume button. */
    private var focusResume = true
    /** The saved tile read once when Home was (re)created, before Android's own first focus can overwrite it. */
    private var startFocus: String? = null

    /** Home pressed while Home is already on screen (Metro: jump to the next main tab). */
    private var homeAgain = false
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra("setup_flow", false)) { SetupFlowActivity.start(this, fromStart = true); return }
        if (shot(intent)) return
        if (intent.getBooleanExtra("play_intro", false)) { intro?.skip(); intro = Intro.maybeShow(this, force = true); return }
        homeAgain = metro != null && !stopped && hasWindowFocus()
        focusResume = !homeAgain
        // The Home key: land on what you're watching, also when its row arrives a moment later.
        if (focusResume) { cinTouched = false; pendingFocus = null; startFocus = null }
    }

    /**
     * Screenshot helper for the website: `am start -n app.lanterna/.HomeActivity --es shot <what>`. Works only while the
     * file Android/data/app.lanterna/files/shots exists, which only adb (or the app) can create. Opens a screen; never
     * changes settings except "layout:<key>", which the caller puts back.
     */
    private fun shot(i: Intent): Boolean {
        val what = i.getStringExtra("shot") ?: return false
        // Android 11+ only: there, only adb (or this app) can create a file in the app's own folder.
        if (android.os.Build.VERSION.SDK_INT < 30 || !java.io.File(getExternalFilesDir(null), "shots").exists()) return false
        val c = this
        when {
            what.startsWith("layout:") -> { HomePrefs.setLayout(c, what.removePrefix("layout:")); recreate() }
            what.startsWith("style:") -> { Store.prefs(c).edit().putString("ui_style", what.removePrefix("style:")).apply(); recreate() }
            what.startsWith("settings:") -> startActivity(Intent(c, LauncherSettingsActivity::class.java).putExtra(LauncherSettingsActivity.EXTRA_SECTION, what.removePrefix("settings:")))
            what == "english" -> startActivity(Intent(c, XgimiEnglishActivity::class.java))
            what == "quick" -> startActivity(Intent(c, QuickPanelActivity::class.java))
            what == "keys" -> startActivity(Intent(c, KeysActivity::class.java))
            what == "modelinfo" -> startActivity(Intent(c, ModelInfoActivity::class.java))
            what.startsWith("patterns:") -> PatternsActivity.open(c, what.removePrefix("patterns:"))
            what == "probe" -> PatternsActivity.probeAll(c)
            what.startsWith("pick:") -> startActivity(Intent(c, PickActivity::class.java).putExtra("q", what.removePrefix("pick:")))
            // "open:movie:45745": opens a TMDB title the way a card does (tests Plex/Jellyfin/Nuvio opening).
            what.startsWith("open:") -> what.split(":").let { p -> Discover.io.execute { Discover.openTitle(c, Discover.Item("Test", "", p[1], null, p[2].toIntOrNull(), null))?.let { e -> runOnUiThread { Ui.toast(c, e) } } } }
            what == "title" -> Discover.io.execute { Discover.localTrending(c, "movie").firstOrNull()?.let { runOnUiThread { Track.open(c, it) } } }
            else -> return false
        }
        return true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Android rebuilt Home (memory) while you were in an app: go back to the tile you left, not to the top.
        focusResume = !Layout.focusRecent(this)
        startFocus = if (focusResume) null else Layout.savedFocus(this)
        runCatching { DefaultSetup.ensure(this) }
        window.setBackgroundDrawable(Ui.background(this))
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
        // Scrolls down to the Discover rows (Trakt / TMDB); the first screen looks exactly as before.
        classicView = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false; isFillViewport = true; clipChildren = false; clipToPadding = false
            addView(root, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(classicView)
        // Apps installed / removed: refresh the app rows right away (Home may not be paused, e.g. under XGIMI panels).
        runCatching {
            registerReceiver(pkgChanged, android.content.IntentFilter().apply {
                addAction(Intent.ACTION_PACKAGE_ADDED); addAction(Intent.ACTION_PACKAGE_REMOVED); addAction(Intent.ACTION_PACKAGE_CHANGED)
                addDataScheme("package")
            })
        }
        // Opening animation: once per power-on, above whatever Home shows.
        intro = runCatching { Intro.maybeShow(this) }.getOrNull()
        // First launch: show the setup checklist once.
        // First launch (or a guided setup left half-way): open the guided setup.
        val sp = Store.prefs(this)
        if (!sp.getBoolean(Setup.SEEN, false) || (SetupFlowActivity.pending(this) && sp.contains(SetupFlowActivity.PAGE))) {
            sp.edit().putBoolean(Setup.SEEN, true).apply()
            SetupFlowActivity.start(this)
        }
    }

    private var away = false

    private var langEpoch = L.epoch
    override fun onResume() {
        super.onResume()
        // Language changed in Settings: build Home again so nothing stays in the old language.
        if (langEpoch != L.epoch) { langEpoch = L.epoch; recreate(); return }
        // Key service listed as on but never started (seen after updates): reconnect it, a few seconds after Home shows.
        handler.postDelayed({ Thread { runCatching { A11y.heal(applicationContext) } }.start() }, 9_000)
        // keys.txt dropped in Android/data/app.lanterna/files: picked up by itself (the file is deleted after).
        if (Discover.keysFile(this).exists()) Ui.toast(this, Discover.importKeys(this))
        refresh(force = false)
        metro?.resume(cameBack = stopped); stopped = false
        if (homeAgain) { homeAgain = false; metro?.homeKey() }
        if (away && cinema && metro == null && ::cinRows.isInitialized) { away = false; Motion.enter(this, (0 until cinRows.childCount).map { cinRows.getChildAt(it) }) }
        away = false
        if (cinema || ::discover.isInitialized) runCatching { loadDiscover() }
        handler.removeCallbacks(tick); handler.removeCallbacks(rotate)
        handler.post(tick)
        handler.postDelayed(rotate, 9_000)
    }

    /** Rebuilds the page only when something that affects layout changed; otherwise just updates text. */
    private fun refresh(force: Boolean) {
        Layout.migrate(this)
        apps = Apps.list(this).toMap()
        runCatching { Layout.autoAdd(this, apps.keys) }
        val sig = signature()
        if (force || sig != lastSig) { lastSig = sig; iconCache.clear(); safeBuild(); handler.post { runCatching { restoreFocus() } } }
        else { runCatching { refreshDynamic() }; if (focusResume) handler.post { runCatching { restoreFocus() } } }
    }

    /** pkg -> English name, read once per refresh. */
    private var apps: Map<String, String> = emptyMap()

    /** Everything that changes the layout; when unchanged, onResume only refreshes text. */
    private fun signature(): String {
        val p = Store.prefs(this).all
        return listOf(Ui.theme(this), HomePrefs.cinema(this), p["layout_favs"], p["layout_hidden"], p["layout_renamed"], p["layout_app_order"],
            HomePrefs.hints(this), HomePrefs.inputs(this), Motion.focusStyle(this), HomePrefs.layout(this), HomePrefs.glass(this), Metro.accentKey(this), apps.keys.joinToString()).joinToString("|")
    }

    private val pkgChanged = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, i: Intent) { handler.postDelayed({ runCatching { refresh(force = false) } }, 500) }
    }

    override fun onDestroy() { runCatching { unregisterReceiver(pkgChanged) }; super.onDestroy() }

    private var stopped = false
    override fun onStop() { stopped = true; super.onStop() }

    override fun onPause() {
        away = true
        metro?.pause()
        handler.removeCallbacks(tick); handler.removeCallbacks(rotate)
        moving = null
        moveHint?.let { (it.parent as? ViewGroup)?.removeView(it) }; moveHint = null
        super.onPause()
    }

    private fun dp(v: Int) = Ui.dp(this, v)
    /** While the rows are being rebuilt focus passes through other tiles for a moment: don't remember those. */
    private var rendering = false
    private val saveFocus: (View) -> Unit = { v -> if (!rendering) (v.tag as? String)?.let { Layout.saveFocus(this, it) } }

    private fun appIcon(pkg: String): Drawable? = iconCache.getOrPut(pkg) { runCatching { packageManager.getApplicationIcon(pkg) }.getOrNull() }

    private lateinit var classicView: View
    private var cinema = false
    /** Set when Cinema failed to build this session; Home stays on Classic until the app restarts. */
    private var cinemaBroken = false

    /**
     * Home must never crash (it is the launcher, including right after start-up).
     * Cinema fails -> Classic. Classic fails too -> a plain safe screen with ways out.
     */
    private fun safeBuild() {
        try { build(); return } catch (t: Throwable) { android.util.Log.e("Lanterna", "Home build failed", t) }
        if (cinema) {
            cinemaBroken = true
            try { build(); Ui.toast(this, "Cinema layout had a problem — showing Classic"); return } catch (t: Throwable) { android.util.Log.e("Lanterna", "Classic failed", t) }
        }
        safeScreen()
    }

    private fun safeScreen() {
        val c = this
        val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(64), dp(64), dp(64), dp(64)); setBackgroundColor(Color.BLACK) }
        col.addView(Ui.text(c, "Lanterna", 28f, Color.WHITE, medium = true))
        col.addView(Ui.text(c, "Home couldn't draw. These still work:", 15f, 0xFFB0B0B0.toInt()).apply { setPadding(0, dp(10), 0, dp(20)) })
        fun btn(t: String, go: () -> Unit) = col.addView(Ui.pill(c, t, null, onClick = { runCatching(go) }),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        btn("Open XGIMI home") { startActivity(Intent(Intent.ACTION_MAIN).setComponent(android.content.ComponentName.unflattenFromString(Setup.XGIMI_HOME)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        btn("All apps") { startActivity(Intent(c, AllAppsActivity::class.java)) }
        btn("Lanterna settings") { startActivity(Intent(c, LauncherSettingsActivity::class.java)) }
        btn("Try again") { cinemaBroken = false; refresh(force = true) }
        setContentView(col)
        col.post { col.getChildAt(2)?.requestFocus() }
    }

    private fun build() {
        metro?.pause(); metro = null
        cinema = HomePrefs.cinema(this) && !cinemaBroken
        if (cinema) { buildCinema(); return }
        if (classicView.parent == null) setContentView(classicView)
        window.setBackgroundDrawable(Ui.background(this))
        root.removeAllViews()
        root.setPadding(dp(64) - dp(5), dp(37), dp(64) - dp(5), dp(24))
        hdmiPills.clear()
        val c = this

        // ---- top bar: clock + date | glass pill with status + round buttons
        val top = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(5), 0, 0, 0) }
        clock = Ui.text(c, "", 29f, Ui.TEXT, medium = true).apply { letterSpacing = -0.01f }
        date = Ui.text(c, "", 15f, Ui.SUBTLE).apply { setPadding(dp(13), dp(6), 0, 0) }
        top.addView(clock); top.addView(date); top.addView(weatherView())
        top.addView(View(c), LinearLayout.LayoutParams(0, 1, 1f))
        val pill = LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(0), dp(0), dp(0))
            background = Ui.pillShape(c, Ui.GLASS, Ui.EDGE)
            clipChildren = false; clipToPadding = false
        }
        wifiIcon = Ui.icon(c, "wifi", Ui.SUBTLE, 17).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(8) }
        btIcon = Ui.icon(c, "bluetooth", Ui.SUBTLE, 17)
        pill.addView(wifiIcon); pill.addView(btIcon)
        pill.addView(View(c).apply { setBackgroundColor(0x2EE3E3DB) }, LinearLayout.LayoutParams(1, dp(19)).apply { leftMargin = dp(10); rightMargin = dp(4) })
        fun round(id: String, glyph: String, go: () -> Unit) = Ui.focusFrame(c,
            FrameLayout(c).apply {
                addView(Ui.icon(c, glyph, Ui.TEXT, 17), FrameLayout.LayoutParams(dp(17), dp(17), Gravity.CENTER))
                layoutParams = FrameLayout.LayoutParams(dp(37), dp(37))
            }, 9999, innerOff = Ui.pillShape(c, Ui.LIGHT8), innerOn = Ui.pillShape(c, 0x33E3E3DB), id = id, onFocus = saveFocus) { go() }
        pill.addView(round("hdr:english", "projector") { startActivity(Intent(c, XgimiEnglishActivity::class.java)) })
        pill.addView(round("hdr:voice", "mic") { startActivity(Intent(c, VoiceActivity::class.java)) })
        pill.addView(round("hdr:quick", "tune") { openQuick() })
        pill.addView(round("hdr:settings", "settings") { startActivity(Intent(c, LauncherSettingsActivity::class.java)) })
        top.addView(pill)
        root.addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(47)))

        // ---- "Jump back in" banner
        root.addView(buildBanner(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(280)).apply {
            topMargin = dp(22); leftMargin = dp(5); rightMargin = dp(5)
        })

        // ---- Your apps (favourites) + All apps
        root.addView(Ui.text(c, "Your apps", 17f, Ui.TEXT, medium = true).apply { setPadding(dp(5), dp(22), 0, dp(7)) })
        root.addView(buildFavRow())

        // ---- Inputs + hints
        if (HomePrefs.inputs(c) || HomePrefs.hints(c)) root.addView(buildBottom(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(14) })

        // ---- Discover rows (filled in the background)
        discover = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
        root.addView(discover)
        lastDiscover = 0L; loadDiscover()
        refreshDynamic()
    }

    // ------------------------------------------------------------ Discover (Trakt + TMDB)

    private lateinit var discover: LinearLayout
    private var lastDiscover = 0L

    private fun loadDiscover() {
        val c = this
        if (Discover.tmdbKey(c).isEmpty() && !Discover.traktSignedIn(c) && !YouTube.any(c) && !Jellyfin.on(c) && !Plex.on(c)) { if (!cinema) discover.removeAllViews(); return }
        if (System.currentTimeMillis() - lastDiscover < 60_000L) return // each source keeps its own cache (Trending 3 h)
        lastDiscover = System.currentTimeMillis()
        homeLog("load queued")
        Discover.homeIo.execute {
            // Every source at once, each with a time limit: one slow or stuck source can't hold up the others.
            fun <T> start(name: String, f: () -> List<T>): () -> List<T> {
                val t0 = System.currentTimeMillis()
                val fut = Discover.homeIo.submit(java.util.concurrent.Callable { runCatching(f).onFailure { homeLog("$name failed: $it") }.getOrDefault(emptyList()) })
                return {
                    runCatching { fut.get(maxOf(1L, 30_000L - (System.currentTimeMillis() - t0)), java.util.concurrent.TimeUnit.MILLISECONDS) }
                        .onFailure { homeLog("$name timed out"); fut.cancel(true) }.getOrDefault(emptyList())
                        .also { homeLog("$name: ${it.size} in ${System.currentTimeMillis() - t0} ms") }
                }
            }
            val cw = start("continue") { Discover.withCardArt(c, Discover.withPosters(c, Discover.continueWatching(c))) }
            val lm = start("local movies") { Discover.localTrending(c, "movie") }
            val ls = start("local shows") { Discover.localTrending(c, "tv") }
            val tm = start("trending movies") { Discover.trending(c, "movie") }
            val ts = start("trending shows") { Discover.trending(c, "tv") }
            val yt = start("youtube") { YouTube.rows(c) }
            val rows = listOf(
                "Continue watching" to cw().also { l -> homeLog("continue order: " + l.joinToString(" | ") { "${it.title} (${it.sub})" }) },
                Region.movies(c) to lm(), Region.shows(c) to ls(), "Trending movies" to tm(), "Trending shows" to ts(),
            ).filter { it.second.isNotEmpty() } + yt()
            // Nothing at all (offline at boot, everything timed out): try again shortly instead of staying empty.
            if (rows.isEmpty()) handler.postDelayed({ lastDiscover = 0L; if (!isFinishing) loadDiscover() }, 20_000L)
            handler.post {
                if (isFinishing) return@post
                discRows = rows
                val m = metro
                if (m != null) { runCatching { m.setMedia(rows) }.onFailure { android.util.Log.e("Lanterna", "metro rows failed", it) }; return@post }
                runCatching { if (cinema) renderCinemaRows(keepFocus = true) else showDiscover(rows) }
                    .onFailure { homeLog("render failed: ${it.stackTraceToString().take(1500)}"); android.util.Log.e("Lanterna", "rows failed", it); discRows = emptyList(); runCatching { if (cinema) renderCinemaRows(false) } }
            }
        }
    }

    private fun homeLog(m: String) = if (!Diagnostics.on) Unit else runCatching {
        val f = java.io.File(getExternalFilesDir(null), "home.log"); if (f.length() > 100_000) f.delete()
        f.appendText(java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date()) + " " + m + "\n")
    }

    private fun showDiscover(rows: List<Pair<String, List<Discover.Item>>>) {
        val c = this
        discover.removeAllViews()
        rows.forEach { (title, items) ->
            discover.addView(Ui.text(c, title, 17f, Ui.TEXT, medium = true).apply { setPadding(dp(5), dp(26), 0, dp(7)) })
            val strip = LinearLayout(c).apply { clipChildren = false; clipToPadding = false }
            val yt = title in YouTube.ROWS
            val cw = dp(if (yt) 200 else 112); val ch = dp(if (yt) 112 else 168)
            items.forEach { it ->
                val card = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; layoutParams = FrameLayout.LayoutParams(cw, ViewGroup.LayoutParams.WRAP_CONTENT) }
                val art = FrameLayout(c).apply { background = Ui.rounded(c, Ui.LIGHT10, 11); clipToOutline = true }
                val img = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
                art.addView(Ui.text(c, it.title, 13f, Ui.SUBTLE).apply { gravity = Gravity.CENTER; setPadding(dp(8), 0, dp(8), 0) },
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                art.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                if (it.progress in 1..99) {
                    art.addView(View(c).apply { setBackgroundColor(0x99000000.toInt()) }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4), Gravity.BOTTOM))
                    art.addView(View(c).apply { setBackgroundColor(Ui.PRIMARY) }, FrameLayout.LayoutParams(cw * it.progress / 100, dp(4), Gravity.BOTTOM))
                }
                card.addView(art, LinearLayout.LayoutParams(cw, ch))
                card.addView(Ui.text(c, it.title, 13f, Ui.TEXT, medium = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(dp(2), dp(7), dp(2), 0) })
                card.addView(Ui.text(c, it.sub, 11f, Ui.SUBTLE).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(dp(2), dp(2), dp(2), 0) })
                Discover.poster(c, it.poster, img)
                strip.addView(Ui.focusFrame(c, card, 11, onLong = { mediaLong(title, it) }) { Discover.open(this, it) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(4) })
            }
            discover.addView(FixedRow(c).apply { addView(strip) })
        }
        if (rows.isNotEmpty()) discover.addView(View(c), LinearLayout.LayoutParams(1, dp(24)))
    }

    // ------------------------------------------------------------ banner

    private fun buildBanner(): View {
        val c = this
        bannerBox = FrameLayout(c).apply {
            background = Ui.glass(c, 19, edge = 0x1FE3E3DB)
            clipToOutline = true
            clipChildren = false
        }
        // decorative rings + big icon tile on the right (static: drawn once)
        fun ring(size: Int, right: Int, top: Int, a: Int) = View(c).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setStroke(dp(1) + 1, (a shl 24) or (Ui.PRIMARY and 0xFFFFFF)) }
            layoutParams = FrameLayout.LayoutParams(dp(size), dp(size), Gravity.END or Gravity.TOP).apply { rightMargin = dp(right); topMargin = dp(top) }
        }
        bannerBox.addView(ring(307, 27, -13, 0x4D))
        bannerBox.addView(ring(187, 87, 47, 0x2E))
        bArt = FrameLayout(c).apply { layoutParams = FrameLayout.LayoutParams(dp(133), dp(133), Gravity.END or Gravity.TOP).apply { rightMargin = dp(113); topMargin = dp(73) } }
        bannerBox.addView(bArt)

        val col = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(43), dp(37), dp(43), dp(32))
            clipChildren = false; clipToPadding = false
        }
        val chip = LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(12), 0)
            background = Ui.pillShape(c, Ui.LIGHT10, 0x1FE3E3DB)
        }
        chip.addView(View(c).apply { background = Ui.pillShape(c, Ui.PRIMARY) }, LinearLayout.LayoutParams(dp(7), dp(7)).apply { rightMargin = dp(7) })
        chip.addView(Ui.text(c, "Jump back in", 12f, Ui.TEXT, medium = true))
        col.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(27)))
        bTitle = Ui.text(c, "", 56f, Ui.TEXT, medium = true).apply { letterSpacing = -0.02f; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(9), 0, dp(4)) }
        bStatus = Ui.text(c, "", 17f, Ui.SUBTLE).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
        col.addView(bTitle, LinearLayout.LayoutParams(dp(600), ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(bStatus, LinearLayout.LayoutParams(dp(600), ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(View(c), LinearLayout.LayoutParams(1, 0, 1f))

        val actions = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false }
        val resumeInner = LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(19), 0, dp(24), 0)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48))
            addView(Ui.icon(c, "play", Ui.ON_PRIMARY, 21).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(8) })
        }
        bResumeLabel = Ui.text(c, "Resume", 16f, Ui.ON_PRIMARY, medium = true)
        resumeInner.addView(bResumeLabel)
        bResume = Ui.focusFrame(c, resumeInner, 9999, scale = 1.05f, innerOff = Ui.pillShape(c, Ui.PRIMARY), id = "banner:resume",
            onFocus = saveFocus) { bannerItems.getOrNull(bannerIndex)?.let { open(it, fresh = false) } }
        actions.addView(bResume, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = -dp(5) })
        bOpen = Ui.focusFrame(c, Ui.text(c, "Open app", 16f, Ui.TEXT, medium = true).apply {
            gravity = Gravity.CENTER; setPadding(dp(21), 0, dp(21), 0)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(48))
        }, 9999, scale = 1.05f, innerOff = Ui.pillShape(c, Ui.LIGHT10, 0x29E3E3DB), innerOn = Ui.pillShape(c, 0x33E3E3DB, 0x29E3E3DB), id = "banner:open",
            onFocus = saveFocus) { bannerItems.getOrNull(bannerIndex)?.let { open(it, fresh = true) } }
        actions.addView(bOpen, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(5) })
        bDots = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), 0, 0, 0) }
        actions.addView(bDots)
        col.addView(actions)
        bannerBox.addView(col, FrameLayout.LayoutParams(dp(700), ViewGroup.LayoutParams.MATCH_PARENT))
        return bannerBox
    }

    /** Favourites, most recently used first (never-used ones keep their favourites order). */
    private fun computeBannerItems(): List<Item> {
        val recent = Recent.all(this)
        val favs = Layout.favs(this)
        return favs.mapNotNull { itemFor(it) }
            .sortedWith(compareByDescending<Item> { recent[it.id] ?: 0L }.thenBy { favs.indexOf(it.id) })
            .take(4)
    }

    private fun itemFor(id: String): Item? {
        val hidden = Layout.hidden(this)
        return when {
            id.startsWith("app:") -> {
                val pkg = id.removePrefix("app:")
                if (pkg in hidden) return null
                val label = apps[pkg] ?: return null
                Item(id, label, Looks.describe(pkg), Looks.tone(pkg), Looks.glyph(pkg), appIcon(pkg), true)
            }
            id.startsWith("sc:") -> {
                val s = Shortcuts.find(this, id.removePrefix("sc:"))?.takeIf { it.available(this) } ?: return null
                Item(id, s.label, Looks.shortcutDescribe(this, s.id), Looks.shortcutTone(s.id), s.icon.ifEmpty { "tune" }, null, false)
            }
            else -> null
        }
    }

    private fun bindBanner() {
        val it = bannerItems.getOrNull(bannerIndex) ?: run {
            bTitle.text = "Welcome"; bStatus.text = "Add favourites: hold OK on an app in All apps"
            bResumeLabel.text = "All apps"; bOpen.visibility = View.GONE; bArt.removeAllViews(); bDots.removeAllViews(); return
        }
        bTitle.text = it.title
        val ts = Recent.all(this)[it.id]
        bStatus.text = it.desc + (ts?.let { t -> "  ·  last used ${Recent.ago(t)}" } ?: "")
        bResumeLabel.text = when {
            !it.isApp -> "Open"
            it.id == "app:com.limelight.noir" -> "Resume stream"
            else -> "Resume"
        }
        bOpen.visibility = if (it.isApp) View.VISIBLE else View.GONE
        bArt.removeAllViews()
        bArt.background = Ui.rounded(this, it.tone.bg, 37)
        bArt.clipToOutline = true
        if (it.glyph != null) bArt.addView(Ui.icon(this, it.glyph, it.tone.fg, 80), FrameLayout.LayoutParams(dp(80), dp(80), Gravity.CENTER))
        else if (it.appIcon != null) bArt.addView(ImageView(this).apply { setImageDrawable(it.appIcon) },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        bDots.removeAllViews()
        if (bannerItems.size > 1) bannerItems.indices.forEach { i ->
            bDots.addView(View(this).apply { background = Ui.pillShape(this@HomeActivity, if (i == bannerIndex) Ui.TEXT else 0x59E3E3DB) },
                LinearLayout.LayoutParams(dp(if (i == bannerIndex) 21 else 7), dp(7)).apply { rightMargin = dp(7) })
        }
    }

    private fun open(it: Item, fresh: Boolean) {
        if (bannerItems.isEmpty()) { startActivity(Intent(this, AllAppsActivity::class.java)); return }
        if (it.isApp) {
            val pkg = it.id.removePrefix("app:")
            if (fresh) {
                Recent.mark(this, it.id)
                val i = Apps.launchIntent(this, pkg)?.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
                if (i != null) runCatching { startActivity(i) } else Ui.toast(this, "App not installed")
            } else launchApp(pkg)
        } else runShortcut(it.id.removePrefix("sc:"))
    }

    // ------------------------------------------------------------ favourites row

    private fun buildFavRow(): View {
        val c = this
        val strip = LinearLayout(c).apply { clipChildren = false; clipToPadding = false }
        Layout.favs(c).forEach { id ->
            val it = itemFor(id) ?: return@forEach
            val inner = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(16), dp(16), dp(14))
                layoutParams = FrameLayout.LayoutParams(dp(149), dp(123))
            }
            inner.addView(Ui.iconBox(c, it.tone, it.glyph, it.appIcon, 45, 13))
            inner.addView(View(c), LinearLayout.LayoutParams(1, 0, 1f))
            inner.addView(Ui.text(c, it.title, 15f, Ui.TEXT, medium = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            val desc = if (!it.isApp) Looks.shortcutDescribe(c, id.removePrefix("sc:")) else it.desc
            inner.addView(Ui.text(c, desc, 12f, Ui.SUBTLE).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(2), 0, 0) })
            strip.addView(Ui.focusFrame(c, inner, 19, innerOff = Ui.glass(c, 19), innerOn = Ui.glass(c, 19, Ui.GLASS_FOCUS), id = id,
                onFocus = saveFocus, onLong = { options(id, it.title) }) { if (it.isApp) launchApp(id.removePrefix("app:")) else runShortcut(id.removePrefix("sc:")) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
        }
        val all = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(dp(93), dp(123))
            addView(Ui.icon(c, "apps", Ui.SUBTLE, 27))
            addView(Ui.text(c, "All apps", 13f, Ui.SUBTLE).apply { setPadding(0, dp(7), 0, 0); gravity = Gravity.CENTER })
        }
        strip.addView(Ui.focusFrame(c, all, 19, innerOff = Ui.dashedCard(c, 19), innerOn = Ui.glass(c, 19, Ui.GLASS_FOCUS, 0x47E3E3DB), id = "home:allapps",
            onFocus = saveFocus) { startActivity(Intent(c, AllAppsActivity::class.java)) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
        val get = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(dp(93), dp(123))
            addView(Ui.icon(c, "play_circle", Ui.PRIMARY, 27))
            addView(Ui.text(c, "Get apps", 13f, Ui.SUBTLE).apply { setPadding(0, dp(7), 0, 0); gravity = Gravity.CENTER })
        }
        strip.addView(Ui.focusFrame(c, get, 19, innerOff = Ui.dashedCard(c, 19), innerOn = Ui.glass(c, 19, Ui.GLASS_FOCUS, 0x47E3E3DB), id = "home:getapps",
            onFocus = saveFocus) { LauncherSettingsActivity.openStore(c) })
        return FixedRow(c).apply { addView(strip) }
    }

    // ------------------------------------------------------------ inputs + hints

    private fun buildBottom(): View {
        val c = this
        val row = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false }
        if (HomePrefs.inputs(c)) {
            listOf("hdmi1" to "HDMI 1", "hdmi2" to "HDMI 2").forEach { (id, label) ->
                if (Shortcuts.find(c, id)?.available(c) != true) return@forEach
                val p = Ui.pill(c, label, "hdmi", sub = "", id = "in:$id", onFocus = saveFocus) { runShortcut(id) }
                hdmiPills[id] = p
                row.addView(p, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
            }
            if (Shortcuts.find(c, "mirroring")?.available(c) == true)
                row.addView(Ui.pill(c, "Mirroring", "cast", id = "in:mirroring", onFocus = saveFocus) { runShortcut("mirroring") })
        }
        row.addView(View(c), LinearLayout.LayoutParams(0, 1, 1f))
        if (HomePrefs.hints(c)) {
            row.addView(Ui.hint(c, "Hold OK", "Options"), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(19) })
            row.addView(Ui.hint(c, "Menu", "Quick panel"), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(5) })
        }
        return row
    }

    /** Cheap refresh: text and colours only, no relayout of the page. */
    private fun refreshDynamic() {
        updateClock()
        // Status icons only when something needs attention: Wi-Fi shows (dimmed) only when offline; Bluetooth never.
        wifiIcon.visibility = if (Status.online(this)) View.GONE else View.VISIBLE
        wifiIcon.alpha = 0.6f
        btIcon.visibility = View.GONE
        hdmiPills.forEach { (id, p) ->
            val connected = Inputs.status(this, id)?.contains("connected") == true
            val inner = p.getChildAt(0) as LinearLayout
            (inner.getChildAt(0) as ImageView).drawable.setTint(if (connected) Ui.PRIMARY else Ui.SUBTLE)
            (inner.getChildAt(2) as TextView).apply {
                text = if (connected) "· Connected" else "· No signal"
                setTextColor(if (connected) Ui.PRIMARY else Ui.SUBTLE)
            }
        }
        if (cinema) return
        val items = computeBannerItems()
        if (items.map { it.id } != bannerItems.map { it.id }) { bannerItems = items; bannerIndex = 0 }
        else bannerItems = items
        bindBanner()
    }

    private fun updateClock() {
        if (!::clock.isInitialized) return
        clock.text = Clock.time(this)
        date.text = Clock.date(this)
        updateWeather()
    }

    // ---- weather next to the date (Settings → Home → Weather)
    private var wBox: LinearLayout? = null
    private var wIcon: ImageView? = null
    private var wText: TextView? = null

    private fun weatherView(): View {
        val c = this
        val ic = Ui.icon(c, "cloud", 0xFFB8B8B8.toInt(), 17)
        val tx = Ui.text(c, "", 14f, 0xFF9A9A9A.toInt())
        val box = LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), dp(3), 0, 0); visibility = View.GONE
            addView(ic); addView(tx.apply { setPadding(dp(7), 0, 0, 0) })
        }
        wBox = box; wIcon = ic; wText = tx
        updateWeather()
        return box
    }

    private fun updateWeather() {
        val box = wBox ?: return
        val w = Weather.now(this) { updateWeather() }
        if (w == null) { box.visibility = View.GONE; return }
        val (icon, words) = Weather.describe(w.code, w.day)
        val res = resources.getIdentifier("ic_$icon", "drawable", packageName)
        if (res != 0) wIcon?.setImageDrawable(getDrawable(res)!!.mutate().apply { setTint(0xFFB8B8B8.toInt()) })
        // "sunrise 06:34" → the chosen language ("Sonnenaufgang 06:34").
        val next = Regex("^(sunrise|sunset)").replace(w.next) { m -> if (L.on) L.t(m.value.replaceFirstChar { it.uppercase() }) else m.value }
        wText?.text = "${w.temp}°  ${L.t(words)}   ·   $next"
        box.visibility = View.VISIBLE
    }

    private fun launchApp(pkg: String) {
        Actions.run(this, Action("app", pkg))?.let { Ui.toast(this, it) }
    }

    private fun runShortcut(id: String) {
        val s = Shortcuts.find(this, id) ?: return
        Recent.mark(this, "sc:$id")
        s.launch(this)?.let { Ui.toast(this, "${s.label}: $it") }
    }

    private fun openQuick() = startActivity(Intent(this, QuickPanelActivity::class.java))

    /** Hold OK on a favourite. */
    private fun options(id: String, label: String) {
        val anchor = currentFocus
        OptionsMenu.show(this, anchor, id, label, inFavRow = true,
            onMove = { moving = id; startMoveUi(id) },
            onChanged = { refresh(force = true) })
    }

    private fun restoreFocus() {
        metro?.let { m -> val want = if (focusResume) null else Layout.savedFocus(this); focusResume = false; m.focus(want); return }
        if (cinema) {
            val want = if (focusResume) null else (startFocus ?: Layout.savedFocus(this))
            focusResume = false; startFocus = null
            val firstRow = listOf("Continue watching", "Up next", Region.movies(this), Region.shows(this), "Trending movies", "Trending shows")
                .firstOrNull { t -> discRows.any { it.first == t && it.second.isNotEmpty() } }
            val found = want?.let { window.decorView.findViewWithTag<View>(it) }
            if (found != null) { cinTouched = true; pendingFocus = null; found.requestFocus(); return }
            // A title card whose row hasn't loaded yet: focus it when the row arrives (renderCinemaRows).
            if (want != null && want.startsWith("cin:")) { pendingFocus = want; cinTouched = true }
            (firstRow?.let { rowCards[it]?.firstOrNull() }
                ?: cinRows.findViewWithTag<View>(Layout.favs(this).firstOrNull() ?: "home:allapps"))?.requestFocus()
            return
        }
        if (focusResume && moving == null) { focusResume = false; if (::bResume.isInitialized) { bResume.requestFocus(); return } }
        val want = Layout.savedFocus(this)
        val target = want?.let { root.findViewWithTag<View>(it) } ?: if (::bResume.isInitialized) bResume else null
        target?.requestFocus()
    }

    private fun isInside(v: View, parent: View): Boolean {
        var p: View? = v
        while (p != null) { if (p === parent) return true; p = p.parent as? View }
        return false
    }


    // ============================================================ Cinema layout (spotlight + content rows, pure black)

    private var discRows: List<Pair<String, List<Discover.Item>>> = emptyList()
    private lateinit var cinRows: LinearLayout
    private lateinit var heroImg: ImageView
    private lateinit var heroKicker: TextView
    private lateinit var heroTitle: TextView
    private lateinit var heroLogo: ImageView
    private var heroArtW = 0
    private var lay = "cinema"
    /** Full-screen art sits behind the rows (Liquid Glass, Full-screen art, Minimal). */
    private var glassOn = false
    private lateinit var heroMeta: TextView
    private lateinit var heroText: TextView
    private var heroTask: Runnable? = null
    private lateinit var cinScroll: ScrollView

    private fun dimRows(focused: View?) {
        if (!::cinRows.isInitialized) return
        var inRows = false
        var p: View? = focused
        while (p != null) { if (p === cinRows) { inRows = true; break }; p = p.parent as? View }
        for (i in 0 until cinRows.childCount) {
            val row = cinRows.getChildAt(i)
            var has = false
            var q: View? = focused
            while (q != null && inRows) { if (q === row) { has = true; break }; q = q.parent as? View }
            val a = if (!inRows || has) 1f else 0.45f
            if (row.alpha != a) row.animate().alpha(a).setDuration(180).start()
        }
    }

    /** The visible card inside every focusable tile of a row. */
    private fun cardsIn(v: View, out: MutableList<View> = mutableListOf()): List<View> {
        if (v.isFocusable && v is ViewGroup && v.childCount > 0) { out += v.getChildAt(0); return out }
        if (v is ViewGroup) for (i in 0 until v.childCount) cardsIn(v.getChildAt(i), out)
        return out
    }

    /** Vertical scrolling is the normal ScrollView behaviour. */
    @Suppress("UNUSED_PARAMETER") private fun snapTo(box: View) {}

    private fun rowBox(title: String): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false
        addView(cinemaRowTitle(title)); cinRows.addView(this)
    }
    /** Set once the user presses a direction on Cinema Home; until then, arriving rows may take focus. */
    private var cinTouched = false
    /** A card to focus as soon as its row is drawn (Home rebuilt before the rows loaded). */
    private var pendingFocus: String? = null
    /** Each row's tiles in order (by row title), and where each tile sits: for Back and for focus after a reload. */
    private val rowCards = LinkedHashMap<String, MutableList<View>>() // in screen order
    private val cardPos = HashMap<String, Pair<String, Int>>()
    /** What the spotlight shows for each tile; re-applied after a reload so it always matches the focused tile. */
    private val heroFns = java.util.WeakHashMap<View, () -> Unit>()

    private fun register(row: String, v: View, hero: () -> Unit) {
        val l = rowCards.getOrPut(row) { mutableListOf() }
        (v.tag as? String)?.let { cardPos[it] = row to l.size }
        l += v; heroFns[v] = hero
    }

    private fun firstFocusable(v: View): View? {
        if (v.isFocusable && v.visibility == View.VISIBLE) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) firstFocusable(v.getChildAt(i))?.let { return it }
        return null
    }

    private fun buildCinema() {
        val c = this
        hdmiPills.clear()
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        val W = resources.displayMetrics.widthPixels; val H = resources.displayMetrics.heightPixels
        lay = HomePrefs.layout(c); glassOn = HomePrefs.glass(c)
        if (lay == "metro") { buildMetro(); return }
        // Full-screen art for the full-bleed and minimal layouts, and always for Liquid Glass (glass needs art behind it).
        // Minimal: no artwork at all, just time, weather and your rows on black (Liquid Glass is ignored here).
        if (lay == "minimal") glassOn = false
        // Artwork always sits top-right and fades into black (user: no full-screen art, Liquid Glass included).
        val full = false
        val artW = if (full) W else (W * 0.70f).toInt(); val artH = if (full) H else (H * 0.68f).toInt(); heroArtW = artW // top-right corner; rows sit on black
        val frame = FrameLayout(c).apply { setBackgroundColor(Color.BLACK) }
        Glass.clear()
        // Spotlight artwork, top-right, fading into black on the left and bottom (static gradients; no blur).
        heroImg = HeroImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP; alpha = 0f }
        if (lay == "minimal") heroImg.visibility = View.GONE
        else frame.addView(heroImg, FrameLayout.LayoutParams(artW, artH, Gravity.TOP or Gravity.END))
        if (lay == "minimal") Unit
        else if (full) {
            // Text side: a wide soft shade from the left; rows side: a shade from the bottom (lighter under glass).
            frame.addView(View(c).apply { background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0xE6000000.toInt(), 0x99000000.toInt(), 0x33000000, 0x00000000)) }, FrameLayout.LayoutParams((W * 0.62f).toInt(), H))
            frame.addView(View(c).apply { background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                if (glassOn) intArrayOf(0x00000000, 0x40000000) else intArrayOf(0x00000000, 0xE6000000.toInt(), 0xF5000000.toInt(), 0xFA000000.toInt())) },
                FrameLayout.LayoutParams(W, (H * 0.64f).toInt(), Gravity.BOTTOM))
            if (glassOn) frame.addView(Glass.frost(c), FrameLayout.LayoutParams(W, H))
            frame.addView(View(c).apply { background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x99000000.toInt(), 0x00000000)) },
                FrameLayout.LayoutParams(W, dp(110), Gravity.TOP))
        } else {
        // The art's left edge fades into the black where the title sits.
        frame.addView(View(c).apply {
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.BLACK, 0xB3000000.toInt(), 0x4D000000, 0x00000000))
        }, FrameLayout.LayoutParams((artW * 0.5f).toInt(), artH, Gravity.TOP or Gravity.START).apply { leftMargin = W - artW })
        // Bottom of the art fades into the black behind the rows.
        frame.addView(View(c).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, 0x80000000.toInt(), Color.BLACK))
        }, FrameLayout.LayoutParams(W, (artH * 0.42f).toInt(), Gravity.TOP).apply { topMargin = artH - (artH * 0.42f).toInt() + 1 })
        frame.addView(View(c).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x99000000.toInt(), 0x00000000))
        }, FrameLayout.LayoutParams(W, dp(110), Gravity.TOP))
        }

        val col = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL; clipChildren = true; clipToPadding = false
            setPadding(dp(22), dp(24), dp(22), 0) // tight edges: use the full picture (no TV safe margin; projector shows every pixel)
        }
        // ---- slim top bar
        val top = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(5), 0, 0, 0) }
        val minimal = lay == "minimal"
        clock = Ui.text(c, "", if (minimal) 112f else 22f, Color.WHITE, medium = !minimal).apply { if (minimal) { letterSpacing = -0.03f; typeface = android.graphics.Typeface.create("sans-serif-light", android.graphics.Typeface.NORMAL) } }
        date = Ui.text(c, "", if (minimal) 20f else 14f, if (minimal) 0xFFD0D0D0.toInt() else 0xFF9A9A9A.toInt()).apply { setPadding(dp(if (minimal) 4 else 12), dp(3), 0, 0) }
        val wv = weatherView()
        if (!minimal) { top.addView(clock); top.addView(date); top.addView(wv) }
        if (glassOn) top.setPadding(dp(18), 0, dp(6), 0)
        top.addView(View(c), LinearLayout.LayoutParams(0, 1, 1f))
        wifiIcon = Ui.icon(c, "wifi", 0xFFB0B0B0.toInt(), 16).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(8) }
        btIcon = Ui.icon(c, "bluetooth", 0xFFB0B0B0.toInt(), 16).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(10) }
        top.addView(wifiIcon); top.addView(btIcon)
        // Each top-bar button says what it does in the spotlight (it used to keep the last tile's title).
        fun round(id: String, glyph: String, title: String, desc: String, go: () -> Unit): View {
            val hero = { heroFor(null, title, desc) }
            return Ui.focusFrame(c,
                FrameLayout(c).apply {
                    addView(Ui.icon(c, glyph, Color.WHITE, 16), FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
                    layoutParams = FrameLayout.LayoutParams(dp(34), dp(34))
                }, 9999, innerOff = Ui.pillShape(c, 0x1FFFFFFF), innerOn = Ui.pillShape(c, 0x40FFFFFF), id = id,
                onFocus = { v -> saveFocus(v); hero() }, ringColor = Color.WHITE, ringDp = 2) { go() }.also { heroFns[it] = hero }
        }
        val btns = if (glassOn) LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(5), 0, dp(5), 0); clipChildren = false } else top
        btns.addView(round("hdr:english", "projector", "Settings in English", "XGIMI's own settings, shown in English") { startActivity(Intent(c, XgimiEnglishActivity::class.java)) })
        btns.addView(round("hdr:voice", "mic", "Voice", "Hold the remote's mic button and speak") { startActivity(Intent(c, VoiceActivity::class.java)) })
        btns.addView(round("hdr:quick", "tune", "Quick panel", "Volume, picture, inputs and sleep") { openQuick() })
        btns.addView(round("hdr:settings", "settings", "Lanterna settings", "Home look, remote buttons, accounts") { startActivity(Intent(c, LauncherSettingsActivity::class.java)) })
        if (glassOn) {
            // Only the buttons sit on glass: a small capsule, top right. Clock and weather float on the art.
            listOf(clock, date).forEach { it.setShadowLayer(dp(6).toFloat(), 0f, dp(1).toFloat(), 0xCC000000.toInt()) }
            top.setPadding(dp(5), 0, 0, 0)
            top.addView(Glass.panel(c, btns, 26), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(52)))
            col.addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)))
        } else col.addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)))

        // ---- spotlight text
        val hero = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(5), dp(34), 0, 0) }
        heroKicker = Ui.text(c, "", 12f, Ui.PRIMARY, medium = true).apply { letterSpacing = 0.12f }
        heroTitle = Ui.text(c, "", 34f, Color.WHITE, medium = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(8), 0, 0); letterSpacing = -0.01f }
        heroMeta = Ui.text(c, "", 14f, 0xFFA8A8A8.toInt()).apply { setPadding(0, dp(10), 0, 0) }
        heroText = Ui.text(c, "", 15f, 0xFFBDBDBD.toInt()).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(10), 0, 0); setLineSpacing(0f, 1.18f) }
        heroLogo = ImageView(c).apply { scaleType = ImageView.ScaleType.FIT_START; adjustViewBounds = true; visibility = View.GONE }
        // Text shadows keep the spotlight readable without darkening the left edge of the art.
        listOf(heroKicker, heroTitle, heroMeta, heroText).forEach { it.setShadowLayer(dp(6).toFloat(), 0f, dp(1).toFloat(), 0xE6000000.toInt()) }
        // Calmer spotlight: no coloured label, smaller logo, two-line summary.
        heroKicker.visibility = View.GONE
        hero.addView(heroKicker)
        if (minimal) {
            // Super minimal: just the time, the date and the weather. No artwork, no spotlight title.
            hero.setPadding(dp(5), dp(36), 0, 0)
            hero.addView(clock)
            hero.addView(LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(2), 0, 0); addView(date); addView(wv) })
        } else {
            hero.addView(heroLogo, LinearLayout.LayoutParams(dp(360), dp(72)).apply { topMargin = dp(18); bottomMargin = dp(2) })
            hero.addView(heroTitle, LinearLayout.LayoutParams(dp(640), ViewGroup.LayoutParams.WRAP_CONTENT))
            hero.addView(heroMeta)
            hero.addView(heroText, LinearLayout.LayoutParams(dp(540), ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val heroH = when (lay) { "posters" -> 226; "minimal" -> 300; else -> 262 } - if (glassOn) 12 else 0
        col.addView(hero, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(heroH)))

        // ---- content rows (scroll)
        // The rows scroller MUST clip, or scrolled rows draw over the spotlight. Side/top padding inside it leaves room for focus rings.
        cinRows = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false; setPadding(0, dp(4), 0, dp(40)) }
        cinScroll = ScrollView(c).apply {
            // Rows you're not on fade back a little, so the focused row stands out (Google TV style).
            viewTreeObserver.addOnGlobalFocusChangeListener { _, now -> runCatching { dimRows(now) } }
            isVerticalScrollBarEnabled = false; clipChildren = true; clipToPadding = true
            isVerticalFadingEdgeEnabled = true; setFadingEdgeLength(dp(56))
            addView(cinRows)
        }
        col.addView(cinScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { leftMargin = -dp(22); rightMargin = -dp(22) }) // rows span the full screen width: no clipping line on either side // rows run to the right edge
        frame.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(frame)
        // A fresh open (Home key, start-up) lands on what you're watching; a rebuild while you're using Home
        // (a setting or app list changed) keeps your place, even if that tile's row arrives a moment later.
        cinTouched = !focusResume
        if (!focusResume) pendingFocus = (startFocus ?: Layout.savedFocus(this))?.takeIf { it.startsWith("cin:") }
        renderCinemaRows(keepFocus = false)
        lastDiscover = 0L; loadDiscover()
        refreshDynamic()
    }

    // ============================================================ Metro layout (live tiles, panorama, turnstile motion)

    private var metro: MetroHome? = null

    private fun buildMetro() {
        val c = this
        Glass.clear()
        // The status fields refreshDynamic() touches; Metro draws its own clock.
        clock = TextView(c); date = TextView(c); wifiIcon = ImageView(c); btIcon = ImageView(c)
        val m = MetroHome(this, MetroHome.Hooks(
            favs = { Layout.favs(c).mapNotNull { itemFor(it) }.map { MetroFav(it.id, it.title, it.appIcon, if (it.appIcon == null) it.glyph else null) } },
            launch = { id ->
                when {
                    id.startsWith("app:") -> launchApp(id.removePrefix("app:"))
                    id.startsWith("sc:") -> runShortcut(id.removePrefix("sc:"))
                    id == "u:voice" -> startActivity(Intent(c, VoiceActivity::class.java))
                    id == "u:quick" -> openQuick()
                    id == "u:settings" -> startActivity(Intent(c, LauncherSettingsActivity::class.java))
                    id.startsWith("u:pivotsettings:") -> { startActivity(Intent(c, LauncherSettingsActivity::class.java)
                        .putExtra(LauncherSettingsActivity.EXTRA_PIVOT, id.removePrefix("u:pivotsettings:"))); overridePendingTransition(0, 0) }
                    id == "u:allapps" -> startActivity(Intent(c, AllAppsActivity::class.java))
                    id == "u:getapps" -> LauncherSettingsActivity.openStore(c)
                    id == "pc" -> startActivity(Intent(c, PictureCheckActivity::class.java))
                    id.startsWith("set:") -> startActivity(Intent(c, LauncherSettingsActivity::class.java).putExtra(LauncherSettingsActivity.EXTRA_SECTION, id.removePrefix("set:")))
                }
            },
            long = { id, label -> OptionsMenu.show(this, currentFocus, id, label, inFavRow = true, onMove = null, onChanged = { refresh(force = true) }) },
            openMedia = { Discover.open(this, it) },
            longMedia = { row, it -> mediaLong(row, it) },
            saveFocus = { Layout.saveFocus(c, it) },
        ))
        metro = m
        setContentView(m.root)
        m.setMedia(discRows)
        m.resume(cameBack = false)
        lastDiscover = 0L; loadDiscover()
        refreshDynamic()
    }

    private fun cinemaRowTitle(t: String) = Ui.text(this, t, 16f, 0xFFE8E8E8.toInt(), medium = true).apply { setPadding(dp(22 + 5), dp(18), 0, dp(8)) }

    private fun renderCinemaRows(keepFocus: Boolean) {
        val c = this
        val focusTag = if (keepFocus) currentFocus?.tag as? String else null
        val prevPos = focusTag?.let { cardPos[it] }
        rendering = true
        cinRows.removeAllViews(); rowCards.clear(); cardPos.clear()
        val media = discRows.associate { it.first to it.second }
        media["Continue watching"]?.let { addMediaRow("Continue watching", it, wide = lay != "posters") }
        // Apps: compact dark tiles
        val appsBox = rowBox("Your apps")
        val strip = LinearLayout(c).apply { clipChildren = false; clipToPadding = false; setPadding(dp(22), 0, dp(22), 0) }
        Layout.favs(c).forEach { id ->
            val it = itemFor(id) ?: return@forEach
            val inner = LinearLayout(c).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), 0, dp(14), 0)
                layoutParams = FrameLayout.LayoutParams(dp(176), dp(64))
            }
            inner.addView(Ui.iconBox(c, it.tone, it.glyph, it.appIcon, 38, 10))
            inner.addView(Ui.text(c, it.title, 14f, Color.WHITE, medium = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(dp(11), 0, 0, 0) })
            val hero = { heroFor(null, it.title, if (it.isApp) it.desc else Looks.shortcutDescribe(c, id.removePrefix("sc:"))) }
            val tile = Ui.focusFrame(c, inner, 12, innerOff = if (glassOn) Glass.tile(c, 12, false) else Ui.rounded(c, 0xFF141414.toInt(), 12),
                innerOn = if (glassOn) Glass.tile(c, 12, true) else Ui.rounded(c, 0xFF262626.toInt(), 12), id = id,
                onFocus = { v -> saveFocus(v); snapTo(appsBox); hero() },
                onLong = { options(id, it.title) }, ringColor = Color.WHITE, ringDp = 2) {
                if (it.isApp) launchApp(id.removePrefix("app:")) else runShortcut(id.removePrefix("sc:"))
            }
            register("Your apps", tile, hero)
            strip.addView(tile, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(4) })
        }
        val all = LinearLayout(c).apply {
            gravity = Gravity.CENTER; layoutParams = FrameLayout.LayoutParams(dp(110), dp(64))
            addView(Ui.icon(c, "apps", 0xFFB0B0B0.toInt(), 20))
            addView(Ui.text(c, "All apps", 13f, 0xFFB0B0B0.toInt()).apply { setPadding(dp(8), 0, 0, 0) })
        }
        val allHero = { heroFor(null, "All apps", "Everything installed, with hide, rename and reorder") }
        val allTile = Ui.focusFrame(c, all, 12, innerOff = if (glassOn) Glass.tile(c, 12, false) else Ui.rounded(c, 0xFF0E0E0E.toInt(), 12),
            innerOn = if (glassOn) Glass.tile(c, 12, true) else Ui.rounded(c, 0xFF262626.toInt(), 12), id = "home:allapps",
            onFocus = { v -> saveFocus(v); snapTo(appsBox); allHero() }, ringColor = Color.WHITE, ringDp = 2) {
            startActivity(Intent(c, AllAppsActivity::class.java))
        }
        register("Your apps", allTile, allHero)
        strip.addView(allTile, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(4) })
        val get = LinearLayout(c).apply {
            gravity = Gravity.CENTER; layoutParams = FrameLayout.LayoutParams(dp(120), dp(64))
            addView(Ui.icon(c, "play_circle", Ui.PRIMARY, 20))
            addView(Ui.text(c, "Get apps", 13f, 0xFFB0B0B0.toInt()).apply { setPadding(dp(8), 0, 0, 0) })
        }
        val getHero = { heroFor(null, "Get apps", "SmartTube, Nuvio, game streaming and more, from their official releases") }
        val getTile = Ui.focusFrame(c, get, 12, innerOff = if (glassOn) Glass.tile(c, 12, false) else Ui.rounded(c, 0xFF0E0E0E.toInt(), 12),
            innerOn = if (glassOn) Glass.tile(c, 12, true) else Ui.rounded(c, 0xFF262626.toInt(), 12), id = "home:getapps",
            onFocus = { v -> saveFocus(v); snapTo(appsBox); getHero() }, ringColor = Color.WHITE, ringDp = 2) {
            LauncherSettingsActivity.openStore(c)
        }
        register("Your apps", getTile, getHero)
        strip.addView(getTile)
        appsBox.addView(FixedRow(c).apply { addView(strip) })
        if (lay != "minimal") media[YouTube.ROW_CW]?.let { addMediaRow(YouTube.ROW_CW, it, wide = true) }
        if (lay != "minimal") media[YouTube.ROW_SUBS]?.let { addMediaRow(YouTube.ROW_SUBS, it, wide = true) }
        if (lay != "minimal") listOf("Up next", Region.movies(this), Region.shows(this), "Trending movies", "Trending shows").forEach { t -> media[t]?.let { addMediaRow(t, it, wide = false) } }
        if (lay != "minimal") media[YouTube.ROW_REC]?.let { addMediaRow(YouTube.ROW_REC, it, wide = true) }
        if (media.isEmpty() && Discover.tmdbKey(c).isEmpty() && !Discover.traktSignedIn(c) && !YouTube.any(c) && !Jellyfin.on(c) && !Plex.on(c))
            cinRows.addView(Ui.text(c, "Add TMDB and Trakt under Settings → Movies & shows to fill Home with what you watch.", 13f, 0xFF8A8A8A.toInt()).apply { setPadding(dp(27), dp(22), 0, 0) })
        // Spotlight default: what you're watching, else the top trending title.
        val order = listOf("Continue watching", YouTube.ROW_CW, "Up next", YouTube.ROW_SUBS, "Trending movies", "Trending shows")
        val firstRow = order.firstOrNull { media[it]?.isNotEmpty() == true }
        val first = firstRow?.let { media[it]?.firstOrNull() }
        // Default spotlight only when no tile will be focused (otherwise it showed one title's art under another's name).
        val pend = pendingFocus?.takeIf { cinRows.findViewWithTag<View>(it) != null }
        if (pend == null && focusTag == null && (cinTouched || firstRow == null)) {
            if (first != null) heroFor(first, firstRow!!, null, delay = 0) else heroFor(null, greeting(), "Your apps and inputs are below.", delay = 0)
        }
        handler.post {
            var kept = true
            val target = when {
                pend != null -> { pendingFocus = null; cinRows.findViewWithTag<View>(pend) }
                !cinTouched && firstRow != null -> { kept = false; rowCards[firstRow]?.firstOrNull() } // land on what you're watching
                focusTag != null -> window.decorView.findViewWithTag<View>(focusTag)
                    // The title left its row (watched, removed): the card now at its place, else the row's last one.
                    ?: prevPos?.let { (row, i) -> rowCards[row]?.let { l -> l.getOrNull(minOf(i, l.size - 1)) } }
                    ?: firstRow?.let { rowCards[it]?.firstOrNull() } ?: rowCards["Your apps"]?.firstOrNull()
                else -> null
            }
            target?.requestFocus()
            rendering = false
            // The spotlight follows whatever ended up focused.
            currentFocus?.let { f -> heroFns[f]?.invoke() }
            // Only a tile this render chose is remembered (Android's own first focus must not replace the saved one).
            if (kept && target != null) (currentFocus?.tag as? String)?.let { Layout.saveFocus(this, it) }
        }
    }

    private fun greeting(): String {
        val h = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        return when (h) { in 5..11 -> "Good morning"; in 12..16 -> "Good afternoon"; else -> "Good evening" }
    }

    private fun addMediaRow(title: String, items: List<Discover.Item>, wide: Boolean) {
        val c = this
        val box = rowBox(title)
        val strip = LinearLayout(c).apply { clipChildren = false; clipToPadding = false; setPadding(dp(22), 0, dp(22), 0) }
        val big = lay == "posters"
        val w = if (wide) dp(232) else dp(if (big) 132 else 112); val h = if (wide) dp(131) else dp(if (big) 198 else 168)
        items.forEachIndexed { i, it ->
            val card = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; layoutParams = FrameLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT) }
            val art = FrameLayout(c).apply { background = Ui.rounded(c, 0xFF151515.toInt(), 10); clipToOutline = true }
            art.addView(Ui.text(c, it.title, 13f, 0xFF7A7A7A.toInt()).apply { gravity = Gravity.CENTER; setPadding(dp(8), 0, dp(8), 0) },
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            val img = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            art.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            if (wide && it.logo != null) {
                // Netflix-style: soft bottom shade + the title logo on the art.
                art.addView(View(c).apply { background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, 0x00000000, 0xB3000000.toInt())) },
                    FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                val logo = ImageView(c).apply { scaleType = ImageView.ScaleType.FIT_START; adjustViewBounds = true }
                art.addView(logo, FrameLayout.LayoutParams((w * 0.55f).toInt(), dp(38), Gravity.BOTTOM or Gravity.START).apply { leftMargin = dp(10); bottomMargin = dp(10) })
                Discover.poster(c, it.logo, logo, "w300", fade = true)
            }
            if (it.progress in 1..99) {
                art.addView(View(c).apply { setBackgroundColor(0x66FFFFFF) }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3), Gravity.BOTTOM))
                art.addView(View(c).apply { setBackgroundColor(Color.WHITE) }, FrameLayout.LayoutParams(w * it.progress / 100, dp(3), Gravity.BOTTOM))
            }
            if (wide) {
                // Clean card: the artwork already carries the title, so only a small corner badge ("S2E4 · 54%").
                val ep = if (it.season > 0) "S${it.season}E${it.episode}" else null
                val badge = listOfNotNull(ep, if (it.progress in 1..99) "${it.progress}%" else null).joinToString(" · ")
                if (badge.isNotEmpty()) art.addView(Ui.text(c, badge, 11f, Color.WHITE, medium = true).apply {
                    background = Ui.pillShape(c, 0xB3000000.toInt()); setPadding(dp(8), dp(3), dp(8), dp(3))
                }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply { topMargin = dp(8); rightMargin = dp(8) })
            }
            card.addView(art, LinearLayout.LayoutParams(w, h))
            if (wide && it.type == YouTube.TYPE) {
                Discover.poster(c, it.poster, img, targetW = w) // 320×180 thumbnail; the spotlight gets the big one
            } else if (wide) {
                Discover.poster(c, it.backdrop ?: it.poster, img, if (it.backdrop != null) "w780" else "w342", targetW = w)
            } else Discover.poster(c, it.poster, img)
            val hero = { heroFor(it, title, null) }
            val tile = Ui.focusFrame(c, card, 10, id = "cin:$title:${it.navKey()}", ringColor = Color.WHITE, ringDp = 2,
                onFocus = { v -> saveFocus(v); snapTo(box); hero() },
                onLong = { mediaLong(title, it) }) { Discover.open(this, it) }
            register(title, tile, hero)
            strip.addView(tile, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(4) })
        }
        box.addView(FixedRow(c).apply { addView(strip) })
    }

    /** Hold OK on a media card: YouTube → open in another YouTube app; Continue watching → options; else Trakt rating. */
    private fun mediaLong(row: String, it: Discover.Item) = when {
        it.type == YouTube.TYPE -> YouTube.options(this, it)
        row == "Continue watching" -> continueOptions(it)
        else -> Track.open(this, it)
    }

    /** Hold OK on a Continue watching card. */
    private fun continueOptions(it: Discover.Item) {
        val c = this
        val items = mutableListOf("Open in ${Discover.playerName(c)}", "Hide from this Home")
        if (it.playbackId != 0L) items += "Remove from Continue watching (Trakt, all apps)"
        val rateAt = items.size; items += "Rate / watchlist on Trakt…"
        L.Builder(c).setTitle(it.title).setItems(items.toTypedArray()) { _, which ->
            when (which) {
                0 -> Discover.open(c, it)
                1 -> { Discover.hideHere(c, it); lastDiscover = 0L; loadDiscover(); Ui.toast(c, "Hidden: ${it.title}") }
                rateAt -> Track.open(c, it)
                2 -> Discover.io.execute {
                    val err = Discover.removeFromTrakt(c, it)
                    handler.post {
                        Ui.toast(c, err ?: "Removed from Continue watching")
                        if (err == null) { lastDiscover = 0L; loadDiscover() }
                    }
                }
            }
        }.setNegativeButton("Cancel", null).show()
    }

    /** Updates the spotlight. [it] = a title (artwork + details) or null for an app ([title] + [desc]). Debounced while scrolling. */
    private fun heroFor(it: Discover.Item?, title: String, desc: String?, delay: Long = 160) {
        heroTask?.let { r -> handler.removeCallbacks(r) }
        val r = Runnable {
            heroLogo.visibility = View.GONE; heroLogo.tag = null; heroTitle.visibility = View.VISIBLE
            Motion.reveal(this, heroKicker, heroTitle, heroMeta, heroText)
            if (it == null) {
                heroImg.tag = null; heroImg.animate().cancel(); heroImg.animate().alpha(0f).setDuration(220).start()
                heroKicker.text = "LANTERNA"
                heroTitle.text = title
                heroMeta.text = ""; heroMeta.visibility = View.GONE
                heroText.text = desc ?: ""
                return@Runnable
            }
            heroKicker.text = title.uppercase()
            heroMeta.visibility = View.VISIBLE
            heroTitle.text = it.title
            heroMeta.text = if (it.type == YouTube.TYPE) listOfNotNull("YouTube", it.sub.ifEmpty { null }, it.year.ifEmpty { null },
                if (it.progress in 1..99) "${it.progress}% watched" else null).joinToString("   ·   ") else listOfNotNull(
                it.year.ifEmpty { null }, if (it.type == "movie") "Movie" else "Series",
                if (it.rating > 0) "★ %.1f".format(it.rating) else null,
                it.sub.takeIf { s -> s.isNotEmpty() && s != it.year },
            ).joinToString("   ·   ")
            heroText.text = if (it.type == YouTube.TYPE) "Press OK to play in ${AppActions.youtubeApp(this)?.let { p -> AppActions.label(this, p) } ?: "YouTube"}. Hold OK for other apps."
                else it.overview.ifEmpty { "Press OK to open in ${Discover.playerName(this)}." }
            Discover.poster(this, it.backdrop, heroImg, "w1280", fade = true, targetW = heroArtW, minScale = 1f)
            // Then upgrade to a text-free backdrop and the title logo, if TMDB has them.
            val shown = it
            if (it.type != YouTube.TYPE) Discover.io.execute {
                val (bg, logo) = runCatching { Discover.artFor(this, shown) }.getOrDefault(null to null)
                handler.post {
                    if (heroTitle.text != shown.title) return@post // moved on
                    if (bg != null && bg != shown.backdrop) Discover.poster(this, bg, heroImg, "w1280", fade = true, targetW = heroArtW, minScale = 1f)
                    if (logo != null) {
                        heroLogo.visibility = View.VISIBLE; heroTitle.visibility = View.GONE
                        Discover.poster(this, logo, heroLogo, "w500", fade = true)
                    }
                }
            }
        }
        heroTask = r
        if (it == null) { heroImg.tag = null; heroImg.animate().alpha(0f).setDuration(220).start(); Glass.hide() } // also cancels a pending artwork load
        if (delay == 0L) r.run() else handler.postDelayed(r, delay)
    }

    // ---- moving a tile: it slides in place (no page rebuild), stays focused and outlined, with a hint at the bottom
    private var moveHint: TextView? = null

    private fun movingView(id: String): View? = window.decorView.findViewWithTag(id)

    private fun startMoveUi(id: String) {
        val v = movingView(id) ?: return
        v.requestFocus()
        moveLook(v)
        val name = (apps[id.removePrefix("app:")] ?: id.substringAfter(':'))
        val hint = Ui.text(this, "Moving $name  ·  ◀ ▶ to place  ·  OK to drop", 15f, Color.WHITE, medium = true).apply {
            background = Ui.pillShape(this@HomeActivity, 0xE6141414.toInt()); setPadding(dp(22), dp(10), dp(22), dp(10)); elevation = dp(8).toFloat()
        }
        (window.decorView as ViewGroup).addView(hint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(28) })
        moveHint = hint
    }

    /** Green outline + slightly bigger, re-applied after every step (re-focusing restores the normal look). */
    private fun moveLook(v: View) = v.postDelayed({
        if (moving == null) return@postDelayed
        v.background = GradientDrawable().apply { cornerRadius = dp(17).toFloat(); setStroke(dp(3), Ui.PRIMARY) }
        v.animate().cancel(); v.scaleX = 1.1f; v.scaleY = 1.1f
    }, 220)

    private fun stepMove(id: String, delta: Int) {
        val v = movingView(id)
        val parent = v?.parent as? ViewGroup
        val i = parent?.indexOfChild(v) ?: -1
        val j = i + delta
        val neighbour = if (parent != null && j in 0 until parent.childCount) parent.getChildAt(j) else null
        val tileTag = (neighbour?.tag as? String)?.let { it.startsWith("app:") || it.startsWith("sc:") } == true
        // Already at the start/end of the row: stay put (don't redraw, which would move focus away).
        if (v != null && parent != null && !tileTag) { v.requestFocus(); moveLook(v); return }
        Layout.move(this, id, delta, emptyList())
        Layout.saveFocus(this, id)
        if (v == null || parent == null || !tileTag) { refresh(force = true); return }
        val lp = v.layoutParams
        parent.removeView(v); parent.addView(v, j, lp)
        v.requestFocus()
        v.post { val r = android.graphics.Rect(0, 0, v.width, v.height); v.requestRectangleOnScreen(r, false) }
        moveLook(v)
    }

    private fun endMove() {
        val id = moving
        moving = null
        moveHint?.let { (it.parent as? ViewGroup)?.removeView(it) }; moveHint = null
        // No redraw (that would hand focus to the first row): just give the tile its normal focused look back.
        val v = id?.let { movingView(it) } ?: return
        v.requestFocus()
        v.background = GradientDrawable().apply { cornerRadius = dp(17).toFloat(); setStroke(dp(2), Color.WHITE) }
        v.animate().scaleX(1.06f).scaleY(1.06f).setDuration(150).start()
    }

    /** The release of the OK/Back that dropped a tile must not also open the app. */
    private var swallowUp = -1

    private var intro: IntroView? = null
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        intro?.let { v -> if (v.showing) { if (e.action == KeyEvent.ACTION_DOWN) v.skip(); return true } else intro = null }
        metro?.let { m -> if (moving == null && runCatching { m.key(e) }.getOrDefault(false)) return true }
        if (e.action == KeyEvent.ACTION_DOWN) Motion.lastDx = when (e.keyCode) { KeyEvent.KEYCODE_DPAD_LEFT -> -1; KeyEvent.KEYCODE_DPAD_RIGHT -> 1; else -> 0 }
        if (e.action == KeyEvent.ACTION_UP && e.keyCode == swallowUp) { swallowUp = -1; return true }
        val m = moving
        if (m != null) {
            if (e.action == KeyEvent.ACTION_DOWN) when (e.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> { stepMove(m, if (e.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1); return true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BACK -> { swallowUp = e.keyCode; endMove(); return true }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> return true
            }
            if (e.keyCode in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)) return true
        }
        if (e.action == KeyEvent.ACTION_DOWN && e.keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT) cinTouched = true
        if (e.action == KeyEvent.ACTION_UP && e.keyCode == KeyEvent.KEYCODE_MENU && moving == null) { openQuick(); return true }
        return super.dispatchKeyEvent(e)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (backToStart()) return
        if (!HomeRole.aliasOn(this)) @Suppress("DEPRECATION") super.onBackPressed()
    }

    /** Cinema Home: Back goes to the start of the row, then to the first row's first tile (no long walks back). */
    private fun backToStart(): Boolean {
        if (!cinema || metro != null || moving != null || !::cinRows.isInitialized) return false
        val f = currentFocus ?: return false
        val top = rowCards.values.firstOrNull()?.firstOrNull() ?: return false
        val tag = f.tag as? String
        val pos = tag?.let { cardPos[it] }
        val target = when {
            pos != null && pos.second > 0 -> rowCards[pos.first]?.firstOrNull()
            f !== top && (pos != null || tag?.startsWith("hdr:") == true) -> top
            else -> null
        } ?: return false
        target.requestFocus()
        return true
    }
}

// ================================================================ Hold-OK options menu (frosted sheet)

object OptionsMenu {
    /**
     * [id] = "app:pkg" or "sc:id". Items: favourite toggle, Move, Rename…, Hide/Show, App info.
     * [onMove] starts the screen's move mode; [onChanged] re-renders the screen.
     */
    fun show(a: Activity, anchor: View?, id: String, label: String, inFavRow: Boolean, onMove: (() -> Unit)?, onChanged: () -> Unit) {
        val c = a
        val isApp = id.startsWith("app:")
        val pkg = id.removePrefix("app:")
        val d = Dialog(c, android.R.style.Theme_Translucent_NoTitleBar)
        val dp = { v: Int -> Ui.dp(c, v) }
        val metro = Metro.on(c)
        val sheet = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(if (metro) 14 else 8))
            background = Ui.glass(c, 16, Ui.SHEET, Ui.SHEET_EDGE)
            clipChildren = false; clipToPadding = false
        }
        val head = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(19), dp(11), dp(19), dp(9)) }
        head.addView(if (metro) Metro.text(c, label.lowercase(), 28f, Color.WHITE, light = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
            else Ui.text(c, label, 17f, Ui.TEXT, medium = true))
        if (isApp) head.addView(Ui.text(c, pkg + versionOf(c, pkg)?.let { " · v$it" }.orEmpty(), 12f, Ui.SUBTLE).apply { setPadding(0, dp(3), 0, 0) })
        sheet.addView(head)
        if (!metro) sheet.addView(View(c).apply { setBackgroundColor(0x1FE3E3DB) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { bottomMargin = dp(5) })

        fun item(glyph: String, text: String, run: () -> Unit) {
            val row = LinearLayout(c).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(11), 0, dp(11), 0)
                isFocusable = true; isClickable = true
            }
            val ic = Ui.icon(c, glyph, Ui.SUBTLE, 19).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(12) }
            val tx = if (metro) Metro.text(c, text.lowercase(), 20f, Color.WHITE, light = true) else Ui.text(c, text, 15f, Ui.TEXT)
            row.addView(ic); row.addView(tx)
            val on = Ui.rounded(c, Ui.PRIMARY, 8)
            if (metro) { MetroFrame.fill(row); row.setOnFocusChangeListener { _, f -> ic.drawable.setTint(if (f) Color.WHITE else Ui.SUBTLE) } }
            else row.setOnFocusChangeListener { _, f ->
                row.background = if (f) on else null
                ic.drawable.setTint(if (f) Ui.ON_PRIMARY else Ui.SUBTLE)
                tx.setTextColor(if (f) Ui.ON_PRIMARY else Ui.TEXT); tx.typeface = if (f) Ui.MEDIUM else Typeface.DEFAULT
            }
            row.setOnClickListener { d.dismiss(); run() }
            sheet.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(if (metro) 48 else 45)).apply { leftMargin = dp(8); rightMargin = dp(8) })
        }

        val fav = Layout.isFav(c, id)
        item("star", if (fav) "Remove from favourites" else "Add to favourites") { Layout.toggleFav(c, id); onChanged() }
        if (onMove != null && (inFavRow && fav || !inFavRow)) item("open_with", "Move") { onMove() }
        if (isApp) {
            item("edit", "Rename…") { rename(c, pkg, label, onChanged) }
            val hidden = pkg in Layout.hidden(c)
            item(if (hidden) "visibility" else "visibility_off", if (hidden) "Show on home" else "Hide from home") { Layout.setHidden(c, pkg, !hidden); onChanged() }
            item("info", "App info") { info(c, pkg, label) }
            if (Uninstall.allowed(a, pkg)) item("delete", "Uninstall…") { Uninstall.confirm(a, pkg, label) }
        }

        val screen = FrameLayout(c).apply { setBackgroundColor(if (metro) 0x99000000.toInt() else 0x4D000000); setOnClickListener { d.dismiss() } }
        val w = dp(if (metro) 340 else 293)
        val lp = FrameLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT)
        val loc = IntArray(2)
        val scrW = c.resources.displayMetrics.widthPixels; val scrH = c.resources.displayMetrics.heightPixels
        if (anchor != null) {
            anchor.getLocationOnScreen(loc)
            val right = loc[0] + anchor.width + dp(11)
            lp.leftMargin = if (right + w < scrW - dp(32)) right else max(dp(32), loc[0] - w - dp(11))
            lp.topMargin = min(max(dp(32), loc[1]), scrH - dp(360))
        } else { lp.gravity = Gravity.CENTER }
        if (metro) {
            // One gliding accent bar between the rows; the menu unfolds downward and its rows feather in.
            // The panel colour sits on the host, under the gliding bar (on the sheet it would hide the bar).
            sheet.background = null
            val host = FrameLayout(c).apply { setBackgroundColor(Metro.PANEL); addView(sheet, FrameLayout.LayoutParams(-1, -2)); MetroFrame.follow(this, 1f) }
            lp.gravity = Gravity.CENTER; lp.leftMargin = 0; lp.topMargin = 0
            screen.addView(host, lp)
            if (Metro.motion(c)) { host.pivotY = 0f; host.scaleY = 0.9f; host.alpha = 0f
                host.animate().scaleY(1f).alpha(1f).setDuration(250).setInterpolator(Metro.DIRECT).start()
                Metro.feather(c, (0 until sheet.childCount).map { sheet.getChildAt(it) }, dp(24).toFloat(), delay = 40, step = 25) }
        } else screen.addView(sheet, lp)
        d.setContentView(screen)
        d.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        d.show()
        sheet.post { (0 until sheet.childCount).map { sheet.getChildAt(it) }.firstOrNull { it.isFocusable }?.requestFocus() }
    }

    private fun versionOf(c: Context, pkg: String) = runCatching { c.packageManager.getPackageInfo(pkg, 0).versionName }.getOrNull()

    private fun rename(c: Context, pkg: String, current: String, onChanged: () -> Unit) {
        val input = EditText(c).apply { setText(current); inputType = InputType.TYPE_CLASS_TEXT; setSelectAllOnFocus(true)
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE; setSingleLine() }
        val d = L.Builder(c).setTitle("Rename").setView(input)
            .setPositiveButton("Save") { _, _ -> Layout.rename(c, pkg, input.text.toString()); onChanged() }
            .setNeutralButton("Reset name") { _, _ -> Layout.rename(c, pkg, null); onChanged() }
            .setNegativeButton("Cancel", null).show()
        // The keyboard's Done key saves (it used to need ▼ ▶ OK after closing the keyboard).
        input.setOnEditorActionListener { _, a, _ ->
            if (a == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) { d.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.performClick(); true } else false
        }
    }

    private fun info(c: Context, pkg: String, label: String) {
        val pm = c.packageManager
        val pi = runCatching { pm.getPackageInfo(pkg, 0) }.getOrNull()
        val df = java.text.SimpleDateFormat("d MMM yyyy", java.util.Locale.ENGLISH)
        val sys = pi?.applicationInfo?.flags?.and(android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
        val msg = buildString {
            appendLine("Package: $pkg")
            pi?.let {
                appendLine("Version: ${it.versionName} (${it.longVersionCode})")
                appendLine("Installed: ${df.format(java.util.Date(it.firstInstallTime))}")
                appendLine("Updated: ${df.format(java.util.Date(it.lastUpdateTime))}")
            }
            appendLine(if (sys) "Type: XGIMI system app" else "Type: installed by you")
            Recent.all(c)["app:$pkg"]?.let { appendLine("Last opened from Lanterna: ${Recent.ago(it)}") }
        }
        L.Builder(c).setTitle(label).setMessage(msg).setPositiveButton("OK", null)
            .setNeutralButton("Open") { _, _ -> Actions.run(c, Action("app", pkg)) }.show()
    }
}

// ================================================================ All apps (8-column grid)

class AllAppsActivity : Activity() {
    companion object { const val EXTRA_TAB = "tab" }
    private lateinit var root: LinearLayout
    private var tab = "shown" // shown | hidden | az
    private var moving: String? = null
    private var shownOrder: List<String> = emptyList()
    private val metro by lazy { Metro.on(this) }

    override fun finish() { super.finish(); if (metro) Metro.leave(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (metro) Metro.enter(this)
        // Same black as Home in the Cinema family of layouts (the red theme gradient belongs to Classic).
        window.setBackgroundDrawable(if (HomePrefs.layout(this) in setOf("cinema", "posters", "minimal")) ColorDrawable(Color.BLACK) else Ui.background(this))
        tab = intent.getStringExtra(EXTRA_TAB) ?: "shown"
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
        setContentView(root)
    }

    /** The tile you were on when another screen opened (Get apps, uninstall, an app): focus goes back to it. */
    private var keepTag: String? = null
    override fun onPause() { keepTag = currentFocus?.tag as? String ?: keepTag; super.onPause() }
    override fun onResume() { super.onResume(); build(keepTag) }

    private fun dp(v: Int) = Ui.dp(this, v)

    private fun build(focusId: String?) {
        val c = this
        root.removeAllViews()
        root.setPadding(dp(64) - dp(5), dp(43), dp(64) - dp(5), dp(24))
        val hidden = Layout.hidden(c)
        val all = Apps.list(c)
        val shown = Layout.orderedApps(c, all.filter { it.first !in hidden })
        shownOrder = shown.map { it.first }
        val list = when (tab) {
            "hidden" -> all.filter { it.first in hidden }
            "az" -> all.filter { it.first !in hidden }.sortedBy { it.second.lowercase() }
            else -> shown
        }

        val head = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(5), 0, 0, 0); clipChildren = false; clipToPadding = false }
        if (metro) {
            head.addView(Metro.heading(c, "all apps"))
            head.addView(Metro.text(c, "${shown.size} shown · ${hidden.size} hidden", 16f, Metro.SUB).apply { setPadding(dp(18), dp(14), 0, 0) })
        } else {
        head.addView(Ui.text(c, "All apps", 32f))
        head.addView(Ui.text(c, "${shown.size} shown · ${hidden.size} hidden", 15f, Ui.SUBTLE).apply { setPadding(dp(13), dp(8), 0, 0) })
        }
        head.addView(View(c), LinearLayout.LayoutParams(0, 1, 1f))
        val seg = LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(4), dp(4), dp(4), dp(4))
            background = Ui.pillShape(c, Ui.GLASS, Ui.EDGE); clipChildren = false; clipToPadding = false
        }
        listOf("shown" to "Shown", "hidden" to "Hidden", "az" to "A–Z").forEach { (k, label) ->
            val sel = k == tab
            val t = Ui.text(c, label, 13f, if (sel) Ui.ON_SEL else Ui.SUBTLE, medium = true).apply {
                gravity = Gravity.CENTER; setPadding(dp(19), 0, dp(19), 0)
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(35))
            }
            seg.addView(Ui.focusFrame(c, t, 9999, scale = 1f, innerOff = if (sel) Ui.pillShape(c, Ui.SEL) else null,
                innerOn = Ui.pillShape(c, if (sel) Ui.SEL else Ui.LIGHT10), id = "tab:$k") { tab = k; moving = null; build("tab:$k") })
        }
        head.addView(seg)
        root.addView(head)

        // 8 columns across 1280 dp - 2×64 margins, 16 dp gaps (ring frames add 5 dp each side)
        val cols = 8
        val tileW = (resources.displayMetrics.widthPixels - dp(128) - dp(16) * (cols - 1)) / cols
        // ◀ ▶ stay in the grid (▶ on the last column could reach the Shown/Hidden/A–Z pills above).
        val grid = object : GridLayout(c) {
            override fun focusSearch(focused: View?, direction: Int): View? = FixedRow.stay(this, focused, direction, super.focusSearch(focused, direction))
        }.apply { columnCount = cols; clipChildren = false; clipToPadding = false }
        if (tab == "shown") {
            val inner = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(8), dp(16), dp(8), dp(11)); layoutParams = FrameLayout.LayoutParams(tileW, dp(117))
            }
            val icon = FrameLayout(c).apply { background = Ui.rounded(c, Ui.PRIMARY, 11)
                addView(Ui.icon(c, "play_circle", Color.WHITE, 26), FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER)) }
            inner.addView(icon, LinearLayout.LayoutParams(dp(48), dp(48)))
            inner.addView(View(c), LinearLayout.LayoutParams(1, 0, 1f))
            inner.addView(Ui.text(c, "Get apps", 13f, Ui.TEXT, medium = true).apply { gravity = Gravity.CENTER; maxLines = 1 })
            grid.addView(Ui.focusFrame(c, inner, 19, innerOff = Ui.dashedCard(c, 19), innerOn = Ui.glass(c, 19, Ui.GLASS_FOCUS), id = "store:get") {
                LauncherSettingsActivity.openStore(c)
            }, GridLayout.LayoutParams().apply { setMargins(0, 0, dp(16) - dp(10), dp(16) - dp(10)) })
        }
        list.forEach { (pkg, label) ->
            val id = "app:$pkg"
            val inner = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(8), dp(16), dp(8), dp(11))
                layoutParams = FrameLayout.LayoutParams(tileW, dp(117))
            }
            val appIcon = runCatching { packageManager.getApplicationIcon(pkg) }.getOrNull()
            var off = Ui.glass(c, 19)
            var glassOn = if (moving == id) Ui.glass(c, 19, (Ui.PRIMARY and 0x00FFFFFF) or 0x40000000, Ui.PRIMARY) else Ui.glass(c, 19, Ui.GLASS_FOCUS)
            if (metro) {
                // Flat tile in the icon's own colour, name bottom-left (like the Metro Home apps page).
                inner.gravity = Gravity.START; inner.setPadding(dp(12), dp(14), dp(10), dp(10))
                inner.addView(if (appIcon != null) ImageView(c).apply { setImageDrawable(appIcon) } else Ui.iconBox(c, Looks.tone(pkg), Looks.glyph(pkg), null, 44, 0),
                    LinearLayout.LayoutParams(dp(44), dp(44)))
                inner.addView(View(c), LinearLayout.LayoutParams(1, 0, 1f))
                inner.addView(Metro.text(c, label, 13f).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
                val col = if (moving == id) Metro.accent(c) else Metro.tileColor(id, appIcon, Metro.TILE)
                off = Ui.rounded(c, col, 0); glassOn = off
            } else {
            inner.addView(Ui.iconBox(c, Looks.tone(pkg), Looks.glyph(pkg), appIcon, 48, 11))
            inner.addView(View(c), LinearLayout.LayoutParams(1, 0, 1f))
            inner.addView(Ui.text(c, label, 13f, Ui.TEXT, medium = moving == id).apply {
                gravity = Gravity.CENTER; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            })
            }
            grid.addView(Ui.focusFrame(c, inner, 19, innerOff = off, innerOn = glassOn, id = id,
                onLong = { options(id, label) }) { if (moving != null) { moving = null; build(id) } else Actions.run(c, Action("app", pkg))?.let { Ui.toast(c, it) } },
                GridLayout.LayoutParams().apply { setMargins(0, 0, dp(16) - dp(10), dp(16) - dp(10)) })
        }
        if (list.isEmpty()) grid.addView(Ui.text(c, if (tab == "hidden") "No hidden apps." else "No apps.", 15f, Ui.SUBTLE).apply { setPadding(dp(5), dp(20), 0, 0) })
        root.addView(ScrollView(c).apply {
            isVerticalScrollBarEnabled = false; clipChildren = false; clipToPadding = false
            setPadding(0, dp(22), 0, dp(10))
            addView(if (metro) FrameLayout(c).apply { clipChildren = false; clipToPadding = false
                addView(grid, FrameLayout.LayoutParams(-1, -2)); MetroFrame.follow(this, 1.06f) } else grid)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        if (metro && focusId == null && moving == null)
            Metro.feather(c, listOf(head) + (0 until minOf(grid.childCount, 24)).map { grid.getChildAt(it) }, dp(40).toFloat(), step = 12)

        val foot = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(5), dp(8), 0, 0) }
        if (moving != null) foot.addView(Ui.hint(c, "◀ ▶ ▲ ▼", "Move it, OK to drop"), LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(27) })
        else foot.addView(Ui.hint(c, "Hold OK", "Options: favourite, move, rename, hide, info"), LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(27) })
        foot.addView(Ui.hint(c, "Back", if (moving != null) "Drop" else "Close"))
        root.addView(foot)

        root.post {
            val target = (focusId ?: moving)?.let { root.findViewWithTag<View>(it) } ?: grid.getChildAt(0)?.takeIf { it.isFocusable }
            target?.requestFocus()
        }
    }

    private fun options(id: String, label: String) {
        OptionsMenu.show(this, currentFocus, id, label, inFavRow = false,
            onMove = if (tab == "shown") ({ moving = id; build(id) }) else null,
            onChanged = { build(id) })
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val m = moving
        if (m != null && e.action == KeyEvent.ACTION_DOWN) {
            val delta = when (e.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> -1; KeyEvent.KEYCODE_DPAD_RIGHT -> 1
                KeyEvent.KEYCODE_DPAD_UP -> -8; KeyEvent.KEYCODE_DPAD_DOWN -> 8
                KeyEvent.KEYCODE_BACK -> { moving = null; build(m); return true }
                else -> 0
            }
            if (delta != 0) { Layout.moveApp(this, m.removePrefix("app:"), delta, shownOrder); build(m); return true }
        }
        return super.dispatchKeyEvent(e)
    }
}

// ================================================================ Home settings (section list + cards)

class LauncherSettingsActivity : Activity() {
    companion object { const val EXTRA_SECTION = "section"; const val EXTRA_WELCOME = "welcome"; const val EXTRA_PIVOT = "pivot_prev"; const val EXTRA_SOLO = "solo"
        /** Get apps as a page of its own. */
        fun openStore(c: Context) = c.startActivity(Intent(c, LauncherSettingsActivity::class.java).putExtra(EXTRA_SECTION, "getapps").putExtra(EXTRA_SOLO, true))
    }
    private lateinit var nav: LinearLayout
    private lateinit var main: LinearLayout
    private var section = "home"
    private var welcome = false

    /** Metro: Settings is Home's last pivot page, so it also carries Home's two shortcuts (picture check, projector). */
    private val sections by lazy { (if (metro) listOf(Triple("pc", "Picture check", "auto_fix"), Triple("projector", "Projector", "settings")) else emptyList()) + baseSections }
    /** Everyday things first; set-up, undo and developer things at the bottom. */
    private val baseSections = listOf(
        Triple("home", "Home screen", "home"),
        Triple("watch", "Watching", "play_circle"),
        Triple("keys", "Remote & phone", "remote"),
        Triple("voice", "Voice", "mic"),
        Triple("accounts", "Accounts", "star"),
        Triple("startup", "Start-up & idle", "bedtime"),
        Triple("setup", "Setup & undo", "auto_fix"),
        Triple("about", "About & advanced", "info"),
    )
    /** Section names used before the regrouping (other screens and old shortcuts still open these). */
    private val OLD_SECTIONS = mapOf("discover" to "accounts", "youtube" to "accounts", "apps" to "watch", "phone" to "keys",
        "device" to "about", "restore" to "setup")
    private lateinit var mainScroll: ScrollView
    private var built = false
    /** Android focuses the first menu item by itself on open; ignore that so we stay on the requested section. */
    private var navReady = false
    private val BG = Color.BLACK
    private val CARD = 0xFF121212.toInt()
    private val ROW_ON = 0xFF232323.toInt()
    private val LABEL = 0xFFF0F0F0.toInt()
    private val MUTED = 0xFF8C8C8C.toInt()
    private val metro by lazy { Metro.on(this) }
    /** Opened at a section (e.g. from Home's settings page): start on its first option, Back closes. */
    private var direct = false
    /** Opened as a page of its own (e.g. Get apps from All apps): no Settings sidebar. */
    private var solo = false

    override fun finish() { super.finish(); if (metro) Metro.leave(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); if (metro) Metro.enter(this) else Motion.screenIn(this)
        window.setBackgroundDrawable(ColorDrawable(BG))
        section = (intent.getStringExtra(EXTRA_SECTION) ?: "home").let { OLD_SECTIONS[it] ?: it }
        if (section != "getapps" && sections.none { it.first == section }) section = "home"
        welcome = intent.getBooleanExtra(EXTRA_WELCOME, false)
        direct = intent.hasExtra(EXTRA_SECTION) && !welcome
        solo = intent.getBooleanExtra(EXTRA_SOLO, false)
        // The page scrolls to the bottom edge of the screen and is cut there (it used to keep drawing rows into a
        // black band below the fade); the menu keeps its own bottom margin for the version line.
        // clipChildren: each column is cut at its own edges (the page used to draw rows above and below its fade).
        val row = LinearLayout(this).apply { setPadding(dp(64) - dp(5), dp(43), dp(64) - dp(5), 0); clipChildren = true; clipToPadding = false }
        nav = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false; setPadding(0, 0, 0, dp(32)) }
        main = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false; setPadding(dp(14), 0, dp(19), dp(56)) }
        // Metro: one gliding accent bar per column (each column scrolls on its own).
        row.addView(if (metro) ScrollView(this).apply { isVerticalScrollBarEnabled = false; clipChildren = false; clipToPadding = false
                isVerticalFadingEdgeEnabled = true; setFadingEdgeLength(dp(30))
                addView(FrameLayout(this@LauncherSettingsActivity).apply { clipChildren = false; addView(nav, FrameLayout.LayoutParams(-1, -2)); MetroFrame.follow(this, 1.03f) })
            } else nav,
            LinearLayout.LayoutParams(if (solo) 0 else dp(if (metro) 320 else 293), ViewGroup.LayoutParams.MATCH_PARENT))
        if (solo) nav.visibility = View.GONE
        mainScroll = ScrollView(this).apply {
            // Cut at its own edges, top and bottom; the page's side padding leaves room for focus rings and Metro's grow-on-focus.
            isVerticalScrollBarEnabled = false; clipChildren = true; clipToPadding = true
            isVerticalFadingEdgeEnabled = true; setFadingEdgeLength(dp(40))
            addView(if (metro) FrameLayout(this@LauncherSettingsActivity).apply { clipChildren = false; clipToPadding = false
                addView(main, FrameLayout.LayoutParams(-1, -2)); MetroFrame.follow(this, 1.03f) } else main)
        }
        row.addView(mainScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { leftMargin = dp(37) - dp(14); rightMargin = -dp(14) })
        if (!metro) { setContentView(row); return }
        // Same header as Home's pivot, so Settings reads as Home's last page rather than a new window.
        val outer = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val head = FrameLayout(this)
        intent.getStringExtra(EXTRA_PIVOT)?.let { prev ->
            head.addView(Metro.text(this, prev, 68f, Metro.FAINT, light = true).apply { gravity = Gravity.END or Gravity.CENTER_VERTICAL; maxLines = 1 },
                FrameLayout.LayoutParams(dp(600), dp(96)).apply { leftMargin = dp(16) - dp(600) })
        }
        head.addView(Metro.text(this, "settings", 68f, Color.WHITE, light = true).apply { gravity = Gravity.CENTER_VERTICAL; letterSpacing = -0.02f },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(96)).apply { leftMargin = dp(60) })
        head.addView(Metro.text(this, Clock.time(this), 30f, Color.WHITE, light = true),
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END).apply { rightMargin = dp(64); topMargin = dp(20) })
        outer.addView(head, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(120)).apply { topMargin = dp(22) })
        row.setPadding(dp(48) - dp(5), 0, dp(64) - dp(5), 0)
        outer.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply { topMargin = dp(150) })
        setContentView(outer)
    }

    override fun onResume() {
        super.onResume()
        window.setBackgroundDrawable(ColorDrawable(BG))
        if (built) {
            // Back from a sub-screen (keys, voice, a dialog app…): refresh values, keep the page and the focused row.
            val y = mainScroll.scrollY
            buildNav(); rebuildKeep(); mainScroll.post { mainScroll.scrollTo(0, y) }
            return
        }
        built = true
        navReady = false
        buildNav(); buildMain()
        if (metro) { Metro.feather(this, (0 until nav.childCount).map { nav.getChildAt(it) }, dp(40).toFloat(), step = 25); featherMain() }
        nav.post { nav.findViewWithTag<View>("nav:$section")?.requestFocus(); navReady = true; if (direct) focusMain() }
    }

    private fun dp(v: Int) = Ui.dp(this, v)

    private fun buildNav() {
        val c = this
        nav.removeAllViews()
        if (!metro) nav.addView(Ui.text(c, "Settings", 30f, LABEL, medium = true).apply { setPadding(dp(5), 0, 0, dp(21)) })
        sections.forEach { (k, label, glyph) ->
            val sel = k == section
            val inner = LinearLayout(c).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), 0, dp(16), 0)
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(if (metro) 46 else 51))
                if (metro) addView(Metro.text(c, label.lowercase(), 21f, if (sel) Color.WHITE else MUTED, light = true))
                else {
                addView(Ui.icon(c, glyph, if (sel) LABEL else MUTED, 20).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(13) })
                addView(Ui.text(c, label, 16f, if (sel) LABEL else MUTED, medium = true))
                }
            }
            nav.addView(Ui.focusFrame(c, inner, 9999, scale = 1f, innerOff = if (sel) Ui.pillShape(c, 0xFF262626.toInt()) else null,
                innerOn = Ui.pillShape(c, 0xFF333333.toInt()), id = "nav:$k", ringColor = Color.WHITE, ringDp = 2,
                onFocus = { if (navReady && section != k) { section = k; buildNav(); buildMain(); featherMain(); mainScroll.scrollTo(0, 0); nav.findViewWithTag<View>("nav:$k")?.requestFocus() } }) { if (!openShortcut(k)) focusMain() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        if (metro) return // the menu scrolls in Metro; the version is under Device & ADB
        nav.addView(View(c), LinearLayout.LayoutParams(1, 0, 1f))
        val v = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrDefault("")
        nav.addView(Ui.text(c, "Lanterna $v", 12f, 0xFF5E5E5E.toInt()).apply { setPadding(dp(5), dp(12), 0, 0) })
    }

    /** Picture check / projector open their own screens straight from the menu (OK on the menu item). */
    private fun openShortcut(k: String): Boolean {
        when (k) {
            "pc" -> startActivity(Intent(this, PictureCheckActivity::class.java))
            "projector" -> startActivity(Intent(this, XgimiEnglishActivity::class.java))
            else -> return false
        }
        return true
    }

    private fun shortcutPage(title: String, what: String, open: () -> Unit) {
        val k = card()
        row(k, title, "$what  ·  OK or ▶ on the menu opens it", chevron(), onClick = open)
    }

    /** Metro: the page's blocks slide in from the right one after another (a pivot swing). */
    private fun featherMain() { if (metro) Metro.feather(this, (0 until minOf(main.childCount, 7)).map { main.getChildAt(it) }, dp(48).toFloat(), step = 33) }

    private fun focusMain() { main.post { firstFocusable(main)?.requestFocus(); mainScroll.smoothScrollTo(0, 0) } }

    private fun isIn(v: View?, parent: View): Boolean {
        var p: View? = v
        while (p != null) { if (p === parent) return true; p = p.parent as? View }
        return false
    }

    /**
     * Predictable remote navigation: Right from the menu goes to the first item of the page; Left (when nothing
     * is further left on the page) and Back go to the menu; Back on the menu closes Settings.
     */
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_DOWN) {
            val f = currentFocus
            val inMain = isIn(f, main)
            when (e.keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (isIn(f, nav)) { if (!openShortcut(section)) focusMain(); return true }
                // ▲ ▼ stay in the menu (past its ends they used to jump onto a button in the page).
                // ▲ ▼ past the last (or first) row of a page stay on the page too: they used to land on a menu
                // item, which switched to another section.
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> if (f != null && (isIn(f, nav) || inMain)) {
                    val up = e.keyCode == KeyEvent.KEYCODE_DPAD_UP
                    val next = android.view.FocusFinder.getInstance().findNextFocus(window.decorView as ViewGroup, f,
                        if (up) View.FOCUS_UP else View.FOCUS_DOWN)
                    if (next == null || !isIn(next, if (inMain) main else nav)) {
                        if (inMain) { if (up) mainScroll.smoothScrollTo(0, 0) else mainScroll.fullScroll(View.FOCUS_DOWN); f.requestFocus() }
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> if (metro && isIn(f, nav)) { finish(); return true } else if (inMain && f != null && steppers[f] != true) {
                    val next = android.view.FocusFinder.getInstance().findNextFocus(main, f, View.FOCUS_LEFT)
                    if (next == null) { nav.findViewWithTag<View>("nav:$section")?.requestFocus(); return true }
                }
                // Opened straight at a section (from Home): Back closes from anywhere — no stop at the menu first.
                KeyEvent.KEYCODE_BACK -> if (inMain && !direct) { nav.findViewWithTag<View>("nav:$section")?.requestFocus(); return true }
            }
        }
        return super.dispatchKeyEvent(e)
    }

    private fun firstFocusable(v: View): View? {
        if (v.isFocusable && v.visibility == View.VISIBLE) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) firstFocusable(v.getChildAt(i))?.let { return it }
        return null
    }

    // ------------------------------------------------------------ building blocks

    private fun card(padV: Int = 8): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(0, dp(padV), 0, dp(padV))
        background = if (metro) null else Ui.rounded(this@LauncherSettingsActivity, CARD, 16)
        clipChildren = false; clipToPadding = false
        main.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(19) })
    }

    private fun divider(card: LinearLayout) = card.addView(View(this).apply { setBackgroundColor(0x14FFFFFF) },
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply { leftMargin = dp(21); rightMargin = dp(21) })

    /** A focusable settings row: title, optional sub line, optional trailing view. */
    /** Rows that change their value with ◀ ▶ right where they are (no dialog). */
    private val steppers = java.util.WeakHashMap<View, Boolean>()

    /** Next/previous entry of [list] after [cur] (wraps). */
    private fun <T> cyc(list: List<T>, cur: T?, d: Int): T = list[((list.indexOf(cur).coerceAtLeast(0) + d) % list.size + list.size) % list.size]

    /** The ◀ value ▶ hint on a stepping row. */
    private fun arrows() = Ui.text(this, "◀ ▶", 14f, Ui.SUBTLE).apply { setPadding(dp(12), 0, 0, 0) }

    /**
     * A focusable settings row. With [step], ◀ ▶ change the value in place (step gets -1 / +1, then the page
     * refreshes); OK still opens the full list.
     */
    private fun row(card: LinearLayout, title: String, sub: String?, trailing: View? = null, step: ((Int) -> Unit)? = null, onClick: (() -> Unit)?) {
        val c = this
        val inner = LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(21), dp(14), dp(21), dp(14))
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            minimumHeight = if (sub != null) dp(64) else dp(52)
        }
        val texts = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(Ui.text(c, title, 16f, LABEL, medium = true))
        if (sub != null) texts.addView(Ui.text(c, sub, 13f, MUTED).apply { setPadding(0, dp(3), 0, 0); maxLines = 3; ellipsize = TextUtils.TruncateAt.END })
        inner.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (step != null) inner.addView(arrows()) else if (trailing != null) inner.addView(trailing)
        val f = if (onClick != null) Ui.focusFrame(c, inner, 10, scale = 1f, innerOn = Ui.rounded(c, ROW_ON, 10), innerOff = null,
            ringColor = Color.WHITE, ringDp = 2, onClick = onClick)
        else FrameLayout(c).apply { setPadding(dp(5), dp(5), dp(5), dp(5)); addView(inner) }
        if (step != null) {
            steppers[f] = true
            f.setOnKeyListener { _, code, e ->
                if (e.action == KeyEvent.ACTION_DOWN && (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                    runCatching { step(if (code == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1) }; rebuildKeep(); true
                } else false
            }
        }
        card.addView(f, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(3); rightMargin = dp(3) })
    }

    private fun chevron() = Ui.icon(this, "chevron", Ui.SUBTLE, 21)

    /** Material switch, drawn statically for its state. */
    private fun switch(on: Boolean): View {
        val c = this
        return FrameLayout(c).apply {
            layoutParams = LinearLayout.LayoutParams(dp(51), dp(29))
            background = if (on) Ui.pillShape(c, if (metro) Metro.accent(c) else Ui.PRIMARY) else GradientDrawable().apply { cornerRadius = if (metro) 0f else 9999f; setColor(Ui.LIGHT12); setStroke(dp(1) + 1, Ui.OUTLINE) }
            addView(View(c).apply { background = Ui.pillShape(c, if (on) (if (metro) Color.WHITE else Ui.ON_PRIMARY) else Ui.OUTLINE) },
                FrameLayout.LayoutParams(dp(if (on) 21 else 16), dp(if (on) 21 else 16), Gravity.CENTER_VERTICAL or if (on) Gravity.END else Gravity.START)
                    .apply { if (on) rightMargin = dp(4) else leftMargin = dp(6) })
        }
    }

    private fun toggle(card: LinearLayout, title: String, sub: String, on: Boolean, set: (Boolean) -> Unit) =
        row(card, title, sub, switch(on)) { set(!on); rebuildKeep() }

    /** Button inside a row. Focus: lighter fill and the same white ring as rows (the old faint glow was hard to see). */
    private fun pillButton(text: String, onClick: () -> Unit): View {
        val t = Ui.text(this, text, 14f, Ui.TEXT, medium = true).apply {
            gravity = Gravity.CENTER; setPadding(dp(21), 0, dp(21), 0)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40))
        }
        return Ui.focusFrame(this, t, 9999, scale = 1f, innerOff = Ui.pillShape(this, Ui.LIGHT8), innerOn = Ui.pillShape(this, 0xFF4A4A4A.toInt()),
            ringColor = Color.WHITE, ringDp = 2, onClick = onClick)
    }

    /** Redraws the page after a change, keeping the scroll position and the focused row (never jumps to the top). */
    /** Which app opens a movie or show (Home cards, voice "play …", the picker). */
    private fun stepPlayer(d: Int) {
        val apps = Discover.players(this).map { it.first }
        if (apps.isNotEmpty()) Discover.setPlayer(this, cyc(apps, Discover.player(this), d))
    }

    private fun choosePlayer() {
        val c = this
        val apps = Discover.players(c)
        if (apps.isEmpty()) { Ui.toast(c, "No app installed that opens movie pages (Nuvio, Stremio…)"); return }
        val cur = apps.indexOfFirst { it.first == Discover.player(c) }
        L.Builder(c).setTitle("Open movies & shows in")
            .setSingleChoiceItems(apps.map { it.second }.toTypedArray(), cur) { d, which -> Discover.setPlayer(c, apps[which].first); d.dismiss(); rebuildKeep() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun rebuildKeep() {
        val idx = indexOfFocus()
        val inNav = isIn(currentFocus, nav)
        val y = mainScroll.scrollY
        // Rebuilding drops focus for a moment and Android hands it to the first menu item, which would
        // switch the page to "Home screen". Ignore menu focus until the row's focus is put back.
        val wasReady = navReady; navReady = false
        buildMain()
        mainScroll.scrollTo(0, y)
        main.post {
            mainScroll.scrollTo(0, y)
            if (inNav) nav.findViewWithTag<View>("nav:$section")?.requestFocus()
            else focusables(main).getOrNull(idx)?.requestFocus() ?: nav.findViewWithTag<View>("nav:$section")?.requestFocus()
            navReady = wasReady
        }
    }

    private fun focusables(v: View, out: MutableList<View> = mutableListOf()): List<View> {
        if (v.isFocusable) out += v
        if (v is ViewGroup) for (i in 0 until v.childCount) focusables(v.getChildAt(i), out)
        return out
    }

    private fun indexOfFocus(): Int = focusables(main).indexOf(currentFocus)

    // ------------------------------------------------------------ sections

    private fun buildMain() {
        main.removeAllViews()
        main.addView(View(this), LinearLayout.LayoutParams(1, dp(59)))
        when (section) {
            "setup" -> { setupSection(); restoreSection() }
            "home" -> homeSection()
            "watch" -> watchSection()
            "keys" -> { keysSection(); phoneSection() }
            "voice" -> { voiceSection(); searchInAppsSection() }
            "accounts" -> { discoverSection(); youtubeSection() }
            "startup" -> startupSection()
            "getapps" -> getAppsSection()
            "about" -> deviceSection()
            "pc" -> shortcutPage("Picture check", "Scores the picture for this room and suggests what to change.") { openShortcut("pc") }
            "projector" -> shortcutPage("Projector settings", "XGIMI's own settings in English: picture, sound, network, system.") { openShortcut("projector") }
            else -> homeSection()
        }
    }

    // ------------------------------------------------------------ Projector setup

    private fun primaryButton(text: String, onClick: () -> Unit): View {
        val t = Ui.text(this, text, 15f, Ui.ON_PRIMARY, medium = true).apply {
            gravity = Gravity.CENTER; setPadding(dp(21), 0, dp(21), 0)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40))
        }
        return Ui.focusFrame(this, t, 9999, scale = 1.05f, innerOff = Ui.pillShape(this, Ui.PRIMARY), onClick = onClick)
    }

    private fun setupSection() {
        val c = this
        val steps = Setup.STEPS
        val done = steps.count { it.done(c) }
        val hero = LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(21), dp(19), dp(16), dp(19))
            background = Ui.glass(c, 19); clipChildren = false; clipToPadding = false
        }
        hero.addView(FrameLayout(c).apply {
            background = Ui.pillShape(c, Ui.PRIMARY)
            addView(Ui.icon(c, "auto_fix", Ui.ON_PRIMARY, 23), FrameLayout.LayoutParams(dp(23), dp(23), Gravity.CENTER))
        }, LinearLayout.LayoutParams(dp(43), dp(43)).apply { rightMargin = dp(16) })
        val t = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        t.addView(Ui.text(c, if (welcome) "Welcome to Lanterna" else "Projector setup", 17f, Ui.TEXT, medium = true))
        t.addView(Ui.text(c, (if (welcome) "Let's make this projector English-friendly. " else "") +
            "$done of ${steps.size} done. Everything here can be undone.", 13f, Ui.SUBTLE).apply { setPadding(0, dp(4), dp(12), 0) })
        hero.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        hero.addView(primaryButton(if (done < steps.size) "Guided setup" else "Run guided setup again") { SetupFlowActivity.start(c, fromStart = true) })
        main.addView(hero, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(19) })

        val k = card()
        steps.forEach { s ->
            val ok = s.done(c)
            val extra = when (s.id) {
                "english" -> " · ${Setup.englishDone(c).size} of ${Setup.userApps(c).size} apps"
                "time" -> " · ${Clock.zoneId(c)}"
                else -> ""
            }
            val btn = when {
                !ok -> pillButton(if (s.id == "time") "Choose" else "Apply") { runSteps(listOf(s), undo = false) }
                s.undo != null -> pillButton("Undo") { confirmUndo(s) }
                else -> null
            }
            row(k, (if (ok) "✓  " else "") + s.title, s.what + extra, btn, onClick = null)
        }
        // English keyboard
        divider(k)
        val kb = Setup.currentKeyboard(c)
        val lean = Setup.installed(c, Setup.LEANKEY_PKG)
        row(k, (if (kb == Setup.LEANKEY) "✓  " else "") + "English keyboard",
            when {
                !lean -> "LeanKeyboard isn't installed — install it from Get apps"
                kb == Setup.LEANKEY -> "LeanKeyboard (remote-friendly). Sogou stays installed as a backup"
                else -> "Now: Sogou (Chinese). Switch to LeanKeyboard"
            },
            when {
                !lean -> null
                kb == Setup.LEANKEY -> pillButton("Use Sogou") { runShell("Keyboard", listOf("ime set ${Setup.SOGOU}")) }
                else -> pillButton("Use LeanKeyboard") { runShell("Keyboard", listOf("ime enable ${Setup.LEANKEY}", "ime set ${Setup.LEANKEY}")) }
            }, onClick = null)
        divider(k)
        toggle(k, "English over XGIMI settings", "Reads XGIMI's Chinese menus and shows English on top (about 1–2 s after each press). Only while XGIMI Settings is open.", LiveEnglish.enabled(c)) { LiveEnglish.setEnabled(c, it) }
    }

    /** About & advanced: ADB with its safety switch (one place only). */
    private fun adbRows(k: LinearLayout) {
        val c = this
        val adbOn = AdbState.enabled(c)
        row(k, "ADB (network debugging)", if (adbOn) "On · anything on your Wi-Fi can control the projector" else "Off",
            if (adbOn) pillButton("Turn off") {
                L.Builder(c).setTitle("Turn ADB off?").setMessage("A computer connected over the network loses its connection.")
                    .setPositiveButton("Turn off") { _, _ -> Ui.toast(c, AdbState.disable(c) ?: "ADB turned off"); rebuildKeep() }
                    .setNegativeButton("Cancel", null).show().focusCancel()
            } else null, onClick = null)
        toggle(k, "Keep ADB on afterwards", "Off is safer: this projector's ADB has no password, so while it's on anything on your Wi-Fi can control the projector.",
            Store.prefs(c).getBoolean(Setup.KEEP_ADB, false)) { on ->
            if (!on) { Store.prefs(c).edit().putBoolean(Setup.KEEP_ADB, false).apply(); return@toggle }
            L.Builder(c).setTitle("Keep ADB on?")
                .setMessage("This projector's ADB has no password. While it's on, any phone, computer or app on your Wi-Fi can take full control of the projector: install apps, read files, see the screen.\n\nOnly turn this on while you're using a computer with it, on a network you trust, and turn it off afterwards.")
                .setPositiveButton("Keep it on") { _, _ -> Store.prefs(c).edit().putBoolean(Setup.KEEP_ADB, true).apply(); rebuildKeep() }
                .setNegativeButton("Cancel") { _, _ -> rebuildKeep() }.show()
        }
        row(k, "ADB for a computer", "Turn network ADB on for a computer, with diagnostics", chevron()) { startActivity(Intent(c, AdbActivity::class.java)) }
    }

    /** Runs shell commands via local ADB with the same progress dialog, then refreshes. */
    private fun runShell(title: String, cmds: List<String>) = runShellThen(title, cmds, null)

    private fun runShellThen(title: String, cmds: List<String>, after: (() -> Unit)?) {
        val c = this
        val msg = Ui.text(c, "Starting…", 15f, Ui.TEXT).apply { setPadding(dp(24), dp(20), dp(24), dp(20)) }
        val dlg = L.Builder(c).setTitle(title).setView(msg).setCancelable(false).create()
        dlg.show()
        Thread {
            val errors = Setup.shell(c, cmds) { line -> runOnUiThread { msg.text = line } }
            runOnUiThread {
                runCatching { dlg.dismiss() }
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (errors.isEmpty()) { if (after != null) after() else Ui.toast(c, "Done") }
                else L.Builder(c).setTitle("Didn't work").setMessage(errors.joinToString("\n\n")).setPositiveButton("OK", null).show()
                rebuildKeep()
            }
        }.start()
    }

    private fun confirmUndo(s: Setup.Step) {
        L.Builder(this).setTitle("Undo: ${s.title}?").setMessage(s.what)
            .setPositiveButton("Undo") { _, _ -> runSteps(listOf(s), undo = true) }
            .setNegativeButton("Cancel", null).show()
    }

    /** Runs setup steps on a background thread with a small progress dialog. */
    private fun runSteps(steps: List<Setup.Step>, undo: Boolean) {
        val c = this
        val needTime = !undo && steps.any { it.id == "time" }
        val work = steps.filter { it.id != "time" || undo }
        if (work.isEmpty()) { if (needTime) startActivity(Intent(c, TimeActivity::class.java)); return }
        val msg = Ui.text(c, "Starting…", 15f, Ui.TEXT).apply { setPadding(dp(24), dp(20), dp(24), dp(20)) }
        val dlg = L.Builder(c).setTitle(if (undo) "Undoing" else "Setting up").setView(msg).setCancelable(false).create()
        dlg.show()
        Thread {
            val errors = Setup.run(c, work, undo) { line -> runOnUiThread { msg.text = line } }
            runOnUiThread {
                runCatching { dlg.dismiss() }
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (errors.isEmpty()) Ui.toast(c, if (undo) "Undone" else "Done")
                else L.Builder(c).setTitle("Some steps didn't work").setMessage(errors.joinToString("\n\n")).setPositiveButton("OK", null).show()
                rebuildKeep()
                if (needTime) startActivity(Intent(c, TimeActivity::class.java))
            }
        }.start()
    }

    /** Small grey heading at the top of a card. */
    private fun caption(card: LinearLayout, text: String, sub: String? = null) {
        card.addView(Ui.text(this, text.uppercase(), 11f, 0xFF6E6E6E.toInt(), medium = true).apply { letterSpacing = 0.12f; setPadding(dp(26), dp(10), dp(26), dp(4)) })
        if (sub != null) card.addView(Ui.text(this, sub, 13f, MUTED).apply { setPadding(dp(26), 0, dp(26), dp(8)) })
    }

    private fun homeSection() {
        val c = this
        val isHome = Setup.isHome(c)
        val hero = LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(21), dp(19), dp(16), dp(19))
            background = Ui.glass(c, 19); clipChildren = false; clipToPadding = false
        }
        hero.addView(FrameLayout(c).apply {
            background = Ui.pillShape(c, Ui.PRIMARY)
            addView(Ui.icon(c, "home", Ui.ON_PRIMARY, 23), FrameLayout.LayoutParams(dp(23), dp(23), Gravity.CENTER))
        }, LinearLayout.LayoutParams(dp(43), dp(43)).apply { rightMargin = dp(16) })
        val t = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        t.addView(Ui.text(c, if (isHome) "Lanterna is your home screen" else "Lanterna is not your home screen", 17f, Ui.TEXT, medium = true))
        t.addView(Ui.text(c, if (isHome) "The Home key opens it. XGIMI's own home stays installed and can come back any time."
            else "Choose Lanterna to open it with the Home key.", 13f, Ui.SUBTLE).apply { setPadding(0, dp(4), dp(12), 0) })
        hero.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        hero.addView(pillButton("Choose home app") { chooseHome() })
        main.addView(hero, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(19) })

        // ---- How it looks
        val pk = card()
        caption(pk, "Look")
        row(pk, "Home layout", HomePrefs.LAYOUTS[HomePrefs.layout(c)] + "", chevron()) {
            val keys = HomePrefs.LAYOUTS.keys.toList()
            L.Builder(c).setTitle("Home layout")
                .setSingleChoiceItems(arrayOf("Cinema — spotlight artwork top-right, content rows",
                    "Posters — tall poster cards in every row, smaller spotlight",
                    "Minimal — no artwork: a big clock, weather, your apps and Continue watching",
                    "Metro — giant type pages, the focused title fills the screen; restyles the quick panel too",
                    "Classic — the first Lanterna look: banner, app tiles, glows"), keys.indexOf(HomePrefs.layout(c))) { d, w ->
                    HomePrefs.setLayout(c, keys[w]); d.dismiss(); rebuildKeep()
                }.setNegativeButton("Cancel", null).show()
        }
        row(pk, "Style", if (HomePrefs.glass(c)) "Liquid Glass · frosted panels over the artwork" else "Standard · solid black panels", chevron(),
            step = { _ -> Store.prefs(c).edit().putString("ui_style", if (HomePrefs.glass(c)) "standard" else "glass").apply() }) {
            val keys = listOf("standard", "glass")
            L.Builder(c).setTitle("Style")
                .setSingleChoiceItems(arrayOf("Standard — solid black panels (original)",
                    "Liquid Glass — the artwork melts into frosted glass, glass tiles and buttons"),
                    if (HomePrefs.glass(c)) 1 else 0) { d, w ->
                    Store.prefs(c).edit().putString("ui_style", keys[w]).apply(); d.dismiss(); rebuildKeep()
                }.setNegativeButton("Cancel", null).show()
        }
        row(pk, "Accent colour", Metro.accentKey(c).replaceFirstChar { it.uppercase() } +
            (if (HomePrefs.layout(c) == "metro") " · Lantern matches the logo" else " · used by the Metro layout"), chevron(),
            step = { d -> Store.prefs(c).edit().putString(Metro.ACCENT, cyc(Metro.ACCENTS.keys.toList(), Metro.accentKey(c), d)).apply() }) {
            val keys = Metro.ACCENTS.keys.toList()
            L.Builder(c).setTitle("Accent colour")
                .setSingleChoiceItems(keys.map { it.replaceFirstChar { ch -> ch.uppercase() } }.toTypedArray(), keys.indexOf(Metro.accentKey(c))) { d, w ->
                    Store.prefs(c).edit().putString(Metro.ACCENT, keys[w]).apply(); d.dismiss(); rebuildKeep()
                }.setNegativeButton("Cancel", null).show()
        }
        // Background: theme circles
        val themeRow = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(26), dp(10), dp(21), dp(10)); clipChildren = false; clipToPadding = false }
        val tt = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        tt.addView(Ui.text(c, "Background", 16f, Ui.TEXT, medium = true))
        tt.addView(Ui.text(c, Ui.theme(c), 13f, Ui.SUBTLE).apply { setPadding(0, dp(3), 0, 0) })
        themeRow.addView(tt, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        Ui.THEMES.forEach { (name, th) ->
            val sel = name == Ui.theme(c)
            val dot = View(c).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(th.glows[0]); setStroke(if (sel) dp(3) else 1, if (sel) Ui.TEXT else 0x40E3E3DB) }
                layoutParams = FrameLayout.LayoutParams(dp(37), dp(37))
            }
            themeRow.addView(Ui.focusFrame(c, dot, 9999, scale = 1.1f) {
                Store.prefs(c).edit().putString("theme", name).apply(); rebuildKeep()
            })
        }
        pk.addView(themeRow)
        row(pk, "Motion", Motion.STYLES[Motion.style(c)] + " · how Home moves when you press a button", chevron(),
            step = { d -> Motion.set(c, Motion.KEY, cyc(Motion.STYLES.keys.toList(), Motion.style(c), d)) }) {
            val keys = Motion.STYLES.keys.toList()
            L.Builder(c).setTitle("Motion")
                .setSingleChoiceItems(arrayOf("Classic — the original look", "Smooth — softer easing, text glides in, rows rise in",
                    "Cinematic — smooth + artwork push-in and cards swing in from the side", "Off — no animation (fastest)"), keys.indexOf(Motion.style(c))) { d, w ->
                    Motion.set(c, Motion.KEY, keys[w]); d.dismiss(); rebuildKeep()
                }.setNegativeButton("Cancel", null).show()
        }
        row(pk, "Selected card looks like", Motion.FOCUS_STYLES[Motion.focusStyle(c)] + "", chevron(),
            step = { d -> Motion.set(c, Motion.FOCUS, cyc(Motion.FOCUS_STYLES.keys.toList(), Motion.focusStyle(c), d)) }) {
            val keys = Motion.FOCUS_STYLES.keys.toList()
            L.Builder(c).setTitle("Selected card looks like")
                .setSingleChoiceItems(keys.map { Motion.FOCUS_STYLES[it] }.toTypedArray(), keys.indexOf(Motion.focusStyle(c))) { d, w ->
                    Motion.set(c, Motion.FOCUS, keys[w]); d.dismiss(); rebuildKeep()
                }.setNegativeButton("Cancel", null).show()
        }
        toggle(pk, "Show remote hints", "Key hints along the bottom of Home", HomePrefs.hints(c)) { HomePrefs.set(c, "show_hints", it) }

        // ---- What's on it
        val k = card()
        caption(k, "What's on Home")
        toggle(k, "Show Inputs row", "HDMI and mirroring on Home", HomePrefs.inputs(c)) { HomePrefs.set(c, "show_inputs", it) }
        row(k, "Shortcut tiles on Home", "Quick panel, HDMI, Wi-Fi… as favourites", chevron()) { pickShortcutTiles() }
        val hidden = Layout.hidden(c).size
        row(k, "Hidden apps", if (hidden == 0) "None hidden" else "$hidden apps hidden from Home", chevron()) {
            startActivity(Intent(c, AllAppsActivity::class.java).putExtra(AllAppsActivity.EXTRA_TAB, "hidden"))
        }
        row(k, "Reset Home layout", "Favourites, order, names and hidden apps back to default", null) {
            L.Builder(c).setTitle("Reset Home layout?")
                .setMessage("Favourites, order, renamed and hidden apps go back to the defaults.")
                .setPositiveButton("Reset") { _, _ -> Layout.reset(c); Ui.toast(c, "Layout reset"); rebuildKeep() }
                .setNegativeButton("Cancel", null).show().focusCancel()
        }
        row(k, "Saved Home setup", DefaultSetup.savedAt(c).takeIf { it > 0 }?.let { "Saved " + java.text.SimpleDateFormat("d MMM, HH:mm", java.util.Locale.ENGLISH).format(java.util.Date(it)) +
            " · layout, theme, app rows, remote buttons, motion" } ?: "Not saved yet · save how Home looks now, to come back to later", chevron()) {
            L.Builder(c).setTitle("Saved Home setup")
                .setItems(arrayOf("Go back to the saved setup", "Save how it is now")) { _, w ->
                    if (w == 0) { if (DefaultSetup.restore(c)) Ui.toast(c, "Saved setup restored") else Ui.toast(c, "Nothing saved yet") }
                    else { DefaultSetup.save(c); Ui.toast(c, "Saved") }
                    rebuildKeep()
                }.setNegativeButton("Cancel", null).show()
        }

        // ---- Clock, weather, language
        val ck = card()
        caption(ck, "Clock, weather & language")
        toggle(ck, "24-hour clock", Clock.time(c), Clock.is24h(c)) { Clock.set24h(c, it) }
        row(ck, "Time zone", Clock.zoneLabel(c), chevron()) { startActivity(Intent(c, TimeActivity::class.java)) }
        row(ck, "Weather", Weather.place(c)?.let { "$it · temperature, sky and sunrise/sunset next to the clock (Open-Meteo)" } ?: "Off · choose your city", chevron()) {
            val input = android.widget.EditText(c).apply { hint = "City, e.g. Pune"; setSingleLine(); setText(Weather.place(c)?.substringBefore(",") ?: "") }
            val b = L.Builder(c).setTitle("Weather for").setView(android.widget.FrameLayout(c).apply { setPadding(dp(24), dp(8), dp(24), 0); addView(input) })
                .setPositiveButton("Search") { _, _ ->
                    val q = input.text.toString().trim(); if (q.isEmpty()) return@setPositiveButton
                    Thread {
                        val found = runCatching { Weather.search(q) }.getOrDefault(emptyList())
                        runOnUiThread {
                            if (isFinishing) return@runOnUiThread
                            if (found.isEmpty()) { Ui.toast(c, "No city called \"$q\" — check the spelling or the internet"); return@runOnUiThread }
                            L.Builder(c).setTitle("Which one?").setItems(found.map { it.name }.toTypedArray()) { _, w ->
                                Weather.set(c, found[w]); Ui.toast(c, "Weather: ${found[w].name}"); rebuildKeep()
                            }.setNegativeButton("Cancel", null).show()
                        }
                    }.start()
                }.setNegativeButton("Cancel", null)
            if (Weather.on(c)) b.setNeutralButton("Turn off") { _, _ -> Weather.set(c, null); rebuildKeep() }
            b.show()
        }
        row(ck, "Lanterna's language", L.name(c) + " · the words in Lanterna's own screens", chevron()) {
            val langs = L.LANGS
            L.Builder(c).setTitle("Lanterna's language")
                .setSingleChoiceItems(langs.map { it.second }.toTypedArray(), langs.indexOfFirst { it.first == L.current(c) }.coerceAtLeast(0)) { d, w ->
                    d.dismiss(); if (langs[w].first == L.current(c)) return@setSingleChoiceItems
                    L.set(c, langs[w].first); recreate()
                }.setNegativeButton("Cancel", null).show()
        }
    }

    /** Start-up (what turns on, the intro) and what happens when nobody presses a button. */
    private fun startupSection() {
        val c = this
        val k = card()
        caption(k, "When the projector turns on")
        toggle(k, "Start on Lanterna", "Replaces XGIMI's home after start-up" +
            (StartOnHome.last(c)?.let { "\nLast start-up: $it" } ?: ""), StartOnHome.on(c)) { StartOnHome.set(c, it) }
        row(k, "Projector turns on to", BootSource.current(c) + " · changed in XGIMI's own page", chevron()) { BootSource.change(c) }
        toggle(k, "Open last app on power-on", "Skip Home after standby" + (Recent.lastApp(c)?.let { p -> " · now: " + (Apps.list(c).toMap()[p] ?: p) } ?: ""),
            HomePrefs.openLastOnWake(c)) { HomePrefs.set(c, "open_last_on_wake", it) }
        toggle(k, "Opening animation", "The lantern intro, once after the projector turns on. Any button skips it.", Intro.enabled(c)) { Intro.setEnabled(c, it) }
        row(k, "Play opening animation", "See it now", chevron()) { startActivity(Intent(c, HomeActivity::class.java).putExtra("play_intro", true).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }

        // One "When idle" setting: a screensaver, the picture (laser) off, or nothing — with one shared timer.
        val pk = card()
        caption(pk, "When nobody presses a button")
        val ssMode = XgimiScreensaver.mode(c)
        val idleMode = if (ssMode != "off") ssMode else if (LightSaver.minutes(c) > 0) "picture_off" else "off"
        val idleMin = when (idleMode) { "picture_off" -> LightSaver.minutes(c); "off" -> Store.prefs(c).getInt("idle_minutes", 10)
            else -> XgimiScreensaver.minutes(c) }
        fun applyIdle(mode: String, min: Int) = Thread {
            Store.prefs(c).edit().putInt("idle_minutes", min).apply()
            val err = runCatching { when (mode) {
                "picture_off" -> { LightSaver.setMinutes(c, min); XgimiScreensaver.setMode(c, "off", null) }
                "off" -> { LightSaver.setMinutes(c, 0); XgimiScreensaver.setMode(c, "off", null) }
                else -> { LightSaver.setMinutes(c, 0); XgimiScreensaver.setMode(c, mode, min) }
            } }.getOrElse { it.message }
            runOnUiThread { if (err != null) Ui.toast(c, err); if (!isFinishing) rebuildKeep() }
        }.start()
        fun idleName(m: String) = when (m) {
            "picture_off" -> "Picture off (saves laser hours)"; "off" -> "Nothing"
            XgimiScreensaver.OURS -> "Lanterna pictures (nature, aerial, art)"; else -> XgimiScreensaver.label(c, m) }
        row(pk, "When idle", idleName(idleMode) + if (idleMode == "off") "" else " · after $idleMin min without a button press", chevron()) {
            val modes = XgimiScreensaver.installed(c).map { it.first } + "picture_off" + "off"
            L.Builder(c).setTitle("When the projector is idle")
                .setSingleChoiceItems(modes.map { idleName(it) }.toTypedArray(), modes.indexOf(idleMode)) { d, w ->
                    d.dismiss(); applyIdle(modes[w], idleMin)
                }.setNegativeButton("Cancel", null).show()
        }
        if (idleMode != "off") row(pk, "Idle timer", "$idleMin minutes" + if (idleMode == "picture_off") " (only when nothing is playing)" else "", chevron()) {
            val ch = listOf(2, 5, 10, 15, 30, 60)
            L.Builder(c).setTitle("Start after")
                .setSingleChoiceItems(ch.map { if (it < 60) "$it minutes" else "1 hour" }.toTypedArray(), ch.indexOf(idleMin)) { d, w ->
                    d.dismiss(); applyIdle(idleMode, ch[w])
                }.setNegativeButton("Cancel", null).show()
        }
        if (ssMode == XgimiScreensaver.OURS) {
            row(pk, "Pictures", Screensaver.kindsLabel(c), chevron()) {
                val keys = Screensaver.KINDS.keys.toList()
                val on = keys.map { it in Screensaver.kinds(c) }.toBooleanArray()
                L.Builder(c).setTitle("Show pictures of")
                    .setMultiChoiceItems(keys.map { Screensaver.KINDS[it]!!.first }.toTypedArray(), on) { _, w, v -> on[w] = v }
                    .setPositiveButton("Save") { _, _ ->
                        val pick = keys.filterIndexed { i, _ -> on[i] }.toSet()
                        if (pick.isEmpty()) Ui.toast(c, "Pick at least one") else { Screensaver.setKinds(c, pick); rebuildKeep() }
                    }.setNegativeButton("Cancel", null).show()
            }
            row(pk, "Preview screensaver", "Any button closes it", chevron()) {
                startActivity(Intent(c, ScreensaverPreview::class.java))
            }
        }
    }

    /** Which apps open things, and the info shown when you pause. */
    private fun watchSection() {
        val c = this
        val k = card()
        caption(k, "Which app opens…")
        row(k, "Movies & shows", Discover.playerName(c) + " · Home cards, voice “play …” and the picker", chevron(), step = { d -> stepPlayer(d) }) { choosePlayer() }
        val yt = AppActions.youtubeApp(c)
        row(k, "YouTube videos", yt?.let { AppActions.label(c, it) } ?: "None installed", chevron(),
            step = { d -> AppActions.youtubeApps(c).takeIf { it.isNotEmpty() }?.let { AppActions.setYoutubeApp(c, cyc(it, yt, d)) } }) {
            val list = AppActions.youtubeApps(c)
            if (list.isEmpty()) { Ui.toast(c, "No app that plays YouTube links"); return@row }
            L.Builder(c).setTitle("Open YouTube videos in")
                .setSingleChoiceItems(list.map { AppActions.label(c, it) }.toTypedArray(), list.indexOf(yt)) { d, w -> AppActions.setYoutubeApp(c, list[w]); d.dismiss(); rebuildKeep() }
                .setNegativeButton("Cancel", null).show()
        }
        val br = AppActions.browser(c)
        row(k, "Web pages", br?.let { AppActions.label(c, it) } ?: "No web browser installed", chevron(),
            step = { d -> AppActions.browsers(c).takeIf { it.isNotEmpty() }?.let { AppActions.setBrowser(c, cyc(it, br, d)) } }) {
            val list = AppActions.browsers(c)
            if (list.isEmpty()) { Ui.toast(c, "No web browser installed"); return@row }
            L.Builder(c).setTitle("Open web pages in")
                .setSingleChoiceItems(list.map { AppActions.label(c, it) }.toTypedArray(), list.indexOf(br)) { d, w -> AppActions.setBrowser(c, list[w]); d.dismiss(); rebuildKeep() }
                .setNegativeButton("Cancel", null).show()
        }
        row(k, "Country", Region.name(c) + (if (Region.chosen(c)) "" else " · from your time zone") +
            " · Trending rows, YouTube region and voice hints", chevron()) {
            val codes = listOf(Region.OFF) + Region.all(c)
            L.Builder(c).setTitle("Country")
                .setSingleChoiceItems(codes.map { if (it == Region.OFF) "Off — no local trending rows" else Region.name(it) }.toTypedArray(),
                    codes.indexOf(Region.code(c))) { d, w -> Region.set(c, codes[w]); d.dismiss(); rebuildKeep() }
                .setNegativeButton("Cancel", null).show()
        }

        val pk = card()
        caption(pk, "When you pause")
        toggle(pk, "Info card", "Title, rating, cast and end time when you pause a movie or show",
            PauseCard.on(c)) { PauseCard.set(c, it) }
        if (PauseCard.on(c)) row(pk, "Info card in these apps", PauseCard.apps(c).filter { it !in PauseCard.offApps(c) }.joinToString { Discover.label(c, it) ?: it }.ifBlank { "None" }, chevron()) {
            val apps = PauseCard.apps(c)
            if (apps.isEmpty()) { Ui.toast(c, "No supported player app installed"); return@row }
            val on = apps.map { it !in PauseCard.offApps(c) }.toBooleanArray()
            L.Builder(c).setTitle("Show the info card in")
                .setMultiChoiceItems(apps.map { Discover.label(c, it) ?: it }.toTypedArray(), on) { _, w, v -> on[w] = v }
                .setPositiveButton("Save") { _, _ -> PauseCard.setOffApps(c, apps.filterIndexed { i, _ -> !on[i] }.toSet()); rebuildKeep() }
                .setNegativeButton("Cancel", null).show()
        }
        toggle(pk, "Playback info", "Resolution, HDR, codec, frame rate and audio when you pause, with tips on motion smoothing and super resolution",
            Tech.onPause(c)) { on -> Tech.setOnPause(c, on); if (on) Thread { runCatching { Tech.allow(c) } }.start() }
        if (Tech.onPause(c)) row(pk, "Playback info look", Tech.STYLES.first { it.first == Tech.style(c) }.second + " · " +
                (if (Tech.style(c) == "band") "one thin line across the top" else "a small panel, top right"), chevron(),
            step = { d -> Tech.setStyle(c, cyc(Tech.STYLES.map { it.first }, Tech.style(c), d)) }) {
            val keys = Tech.STYLES
            L.Builder(c).setTitle("Playback info look")
                .setSingleChoiceItems(arrayOf("Card — a small panel, top right", "Band — one thin line across the top"), keys.indexOfFirst { it.first == Tech.style(c) }) { d, w ->
                    Tech.setStyle(c, keys[w].first); d.dismiss(); rebuildKeep()
                }.setNegativeButton("Cancel", null).show()
        }
    }

    private fun keysSection() {
        val c = this
        val k = card()
        caption(k, "Remote buttons")
        val n = Rules.load(c).size
        val status = when {
            !A11y.isEnabled(c) -> "Off · changed buttons do their normal job until you turn this on"
            Store.prefs(c).getBoolean(KeyRemapService.PAUSED, false) -> "Paused · every button does its normal job"
            n == 0 -> "No buttons changed"
            else -> "$n button" + (if (n == 1) "" else "s") + " changed"
        }
        row(k, "Change what a button does", "$status · open an app, the quick panel, play/pause…", chevron()) { startActivity(Intent(c, KeysActivity::class.java)) }
        row(k, "Try your buttons", "Press any button to see its name and what it does now", chevron()) { startActivity(Intent(c, KeyTestActivity::class.java)) }
    }

    private fun voiceSection() {
        val c = this
        val k = card()
        toggle(k, "Voice button", "Hold the remote's mic button and speak (English, offline)", Voice.enabled(c)) { Voice.setEnabled(c, it) }
        toggle(k, "Keep voice ready", "Instant on-projector replies; uses ~290 MB",
            Speech.keepLoaded(c)) { Speech.setKeepLoaded(c, it) }
        row(k, "Microphone & commands", "Pick the mic, test it, see what you can say", chevron()) { startActivity(Intent(c, VoiceActivity::class.java)) }
        divider(k)
        val online = CloudSpeech.on(c)
        toggle(k, "Online voice (${CloudSpeech.model(c)})",
            "Sends the clip recorded while you hold the button to ${CloudSpeech.base(c).removePrefix("https://").substringBefore('/')}, " +
                "with the titles on your Home screen so names are heard right. Faster and frees ~276 MB. Needs internet and an API key.", online) { v ->
            if (v && !CloudSpeech.hasKey(c) && !CloudSpeech.importKeyFile(c)) { askKey(); return@toggle }
            CloudSpeech.setOn(c, v); if (v) Speech.release()
        }
        row(k, "Offline voice pack", when {
                VoicePack.inAssets(c) -> "Built into this build"
                VoicePack.installed(c) -> "Installed (${VoicePack.SIZE_MB} MB) · works without internet · OK to remove"
                else -> "Not installed · ${VoicePack.SIZE_MB} MB download · only needed for voice without internet"
            }, chevron()) {
            when {
                VoicePack.inAssets(c) -> Unit
                VoicePack.installed(c) -> L.Builder(c).setTitle("Remove the offline voice pack?")
                    .setMessage("Frees ${VoicePack.SIZE_MB} MB. Voice keeps working with an online key.")
                    .setPositiveButton("Remove") { _, _ -> VoicePack.remove(c); rebuildKeep() }.setNegativeButton("Cancel", null).show()
                else -> {
                    Ui.toast(c, "Downloading the voice pack (${VoicePack.SIZE_MB} MB)…")
                    Thread {
                        var last = -1
                        val err = VoicePack.download(c) { p -> if (p / 10 != last / 10) { last = p; runOnUiThread { Ui.toast(c, "Voice pack $p%") } } }
                        runOnUiThread {
                            if (isFinishing || isDestroyed) { Ui.toast(c, err?.substringBefore('\n') ?: "Voice pack installed"); return@runOnUiThread }
                            if (err == null) Ui.toast(c, "Voice pack installed" + (VoicePack.lastSource?.let { " (from $it)" } ?: ""))
                            else L.Builder(c).setTitle("Voice pack not downloaded").setMessage(err + "\n\nOr download ${VoicePack.FILES.joinToString(", ") { it.name }} " +
                                "on a phone or computer (from ${VoicePack.sources().last().second}), put them in the Download folder or on a USB stick, " +
                                "and use \"Voice pack from USB or Download\" below.").setPositiveButton("OK", null).show()
                            rebuildKeep()
                        }
                    }.start()
                }
            }
        }
        if (!VoicePack.available(c)) row(k, "Voice pack from USB or Download", "No internet here? Put ${VoicePack.FILES.joinToString(", ") { it.name }} " +
            "on a USB stick or in the Download folder. Each file is checked byte for byte.", pillButton("Copy") {
            Ui.toast(c, "Looking for the voice pack…")
            Thread {
                val err = runCatching { VoicePack.fromStorage(c) }.getOrElse { "Couldn't look: ${it.message}" }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (err == null) Ui.toast(c, "Voice pack installed")
                    else L.Builder(c).setTitle("Voice pack not copied").setMessage(err).setPositiveButton("OK", null).show()
                    rebuildKeep()
                }
            }.start()
        }, onClick = null)
        row(k, "API key", CloudSpeech.masked(c) + " · free key: console.groq.com → API Keys", pillButton("Type") { askKey() }, onClick = null)
        row(k, "Import key from file", "From a computer: adb shell 'echo YOUR_KEY > /sdcard/Android/data/app.lanterna/files/voice_api_key.txt' — then press Import (the file is deleted)",
            pillButton("Import") { Ui.toast(c, if (CloudSpeech.importKeyFile(c)) "Key imported" else "No key file found"); rebuildKeep() }, onClick = null)
        row(k, "Service", "${CloudSpeech.base(c)} · ${CloudSpeech.model(c)}", pillButton("Change") { askService() }, onClick = null)
        toggle(k, "Smarter understanding", "Fixes misheard names and commands with Groq's free text model", CloudSpeech.smart(c)) { CloudSpeech.setSmart(c, it) }
        toggle(k, "Fall back to on-projector voice", "Use the built-in model if online fails", CloudSpeech.fallback(c)) { CloudSpeech.setFallback(c, it) }
        val eo = EnglishVoiceOnly.on(c)
        toggle(k, "English only (no Chinese pop-up)",
            "XGIMI turns its Baidu voice back on at every start-up. On: Lanterna switches it off 30 s after start-up finishes." +
                (EnglishVoiceOnly.last(c)?.let { "\nLast: $it" } ?: ""), eo) { v ->
            EnglishVoiceOnly.set(c, v)
            Ui.toast(c, if (v) "Switching Baidu voice off…" else "Turning Baidu voice back on…")
            Thread {
                val m = if (v) EnglishVoiceOnly.apply(c) else EnglishVoiceOnly.undo(c)
                runOnUiThread { Ui.toast(c, m); if (!isFinishing) rebuildKeep() }
            }.start()
        }
    }

    private fun showPairQr() {
        val c = this
        val base = PhoneRemote.addresses().firstOrNull { !it.contains("//127.") } ?: run { Ui.toast(c, "Not connected to a network"); return }
        val code = PhoneRemote.newCode(c, announce = false, ms = 180_000)
        val url = "http://${Mdns.HOST}:${PhoneRemote.PORT}/#c=$code"
        val img = android.widget.ImageView(c).apply { setImageBitmap(QrCode.bitmap(url, 12)); adjustViewBounds = true }
        val box = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(24), dp(12), dp(24), dp(8))
            addView(img, LinearLayout.LayoutParams(dp(300), dp(300)))
            addView(Ui.text(c, "Scan with your phone's camera", 16f, Ui.TEXT, medium = true).apply { gravity = Gravity.CENTER; setPadding(0, dp(14), 0, 0) })
            addView(Ui.text(c, "Or open http://${Mdns.HOST}:${PhoneRemote.PORT} (or $base) and enter code $code · valid for 3 minutes", 13f, Ui.SUBTLE).apply { gravity = Gravity.CENTER; setPadding(0, dp(4), 0, 0) })
        }
        // Closes by itself when the phone pairs; the page is refreshed however the dialog closes (Done or Back).
        val before = PhoneRemote.phones(c)
        val d = L.Builder(c).setTitle("Connect a phone").setView(box).setPositiveButton("Done", null)
            .setOnDismissListener { if (!isFinishing) rebuildKeep() }.show()
        val h = android.os.Handler(android.os.Looper.getMainLooper())
        val watch = object : Runnable { override fun run() {
            if (!d.isShowing) return
            if (PhoneRemote.phones(c) > before) { Ui.toast(c, "Phone connected"); d.dismiss(); return }
            h.postDelayed(this, 1000)
        } }
        h.postDelayed(watch, 1000)
    }

    /** Lets apps such as SmartTube install their own updates (About & advanced). */
    private fun installUpdatesRow(k: LinearLayout) {
        val c = this
        val inst = InstallPermission.candidates(c)
        val instOn = inst.filter { InstallPermission.allowed(c, it.first) }
        row(k, "Apps that can install updates",
            if (inst.isEmpty()) "No installed app asks for this"
            else if (instOn.isEmpty()) "None · lets apps like SmartTube update themselves"
            else instOn.joinToString { it.second }, chevron()) {
            if (inst.isEmpty()) { Ui.toast(c, "No installed app asks to install apps"); return@row }
            val checked = inst.map { p -> instOn.any { it.first == p.first } }.toBooleanArray()
            L.Builder(c).setTitle("Can install apps and updates")
                .setMultiChoiceItems(inst.map { it.second }.toTypedArray(), checked) { _, w, v -> checked[w] = v }
                .setPositiveButton("Save") { _, _ ->
                    val changes = inst.indices.filter { i -> checked[i] != instOn.any { it.first == inst[i].first } }
                        .associate { inst[it].first to checked[it] }
                    if (changes.isEmpty()) return@setPositiveButton
                    Ui.toast(c, "Changing…")
                    Thread {
                        val err = runCatching { InstallPermission.set(c, changes) }.getOrElse { it.message }
                        runOnUiThread { Ui.toast(c, err ?: "Saved"); if (!isFinishing) rebuildKeep() }
                    }.start()
                }.setNegativeButton("Cancel", null).show()
        }
    }

    /**
     * Voice: how “search <app> for …” works in each app. Apps that can search (or that you set up) are listed;
     * the rest (screensavers, system apps…) sit behind one row so the list stays short.
     */
    private fun searchInAppsSection() {
        val c = this
        val a = card()
        caption(a, "Search inside apps", "Say “search <app> for …” or “… on <app>”. Automatic uses what the app supports.")
        val (can, cannot) = Apps.list(c).partition { (pkg, _) -> !AppActions.isAuto(c, pkg) || AppActions.method(c, pkg) != "off" }
        can.forEach { (pkg, label) ->
            val m = AppActions.method(c, pkg)
            row(a, label, AppActions.describe(m) + if (AppActions.isAuto(c, pkg)) " · automatic" else "", chevron()) { chooseSearch(pkg, label) }
        }
        if (cannot.isNotEmpty()) row(a, "Other apps", "${cannot.size} apps with no search of their own · choose one to give it a search", chevron()) {
            L.Builder(c).setTitle("Set up search in")
                .setItems(cannot.map { it.second }.toTypedArray()) { _, w -> chooseSearch(cannot[w].first, cannot[w].second) }
                .setNegativeButton("Cancel", null).show()
        }
    }

    private fun chooseSearch(pkg: String, label: String) {
        val c = this
        val auto = AppActions.detect(c, pkg)
        val opts = listOf(
            "auto" to "Automatic (${AppActions.describe(auto)})",
            AppActions.YT_LINK to "YouTube search",
            AppActions.WEB_LINK to "Web search (Google)",
            "media" to "Android TV search",
            "search" to "In-app search",
            "custom" to "Custom link…",
            "off" to "No search, just open the app",
        )
        val cur = if (AppActions.isAuto(c, pkg)) 0 else opts.indexOfFirst { it.first == AppActions.method(c, pkg) }.let { if (it < 0) 5 else it }
        L.Builder(c).setTitle("Search in $label")
            .setSingleChoiceItems(opts.map { it.second }.toTypedArray(), cur) { d, w ->
                d.dismiss()
                if (opts[w].first != "custom") { AppActions.setMethod(c, pkg, opts[w].first); rebuildKeep(); return@setSingleChoiceItems }
                val input = EditText(c).apply {
                    setSingleLine(); hint = "https://example.com/search?q={q}"
                    setText(AppActions.method(c, pkg).takeIf { it.startsWith("link:") }?.removePrefix("link:") ?: "")
                }
                L.Builder(c).setTitle("Link for $label").setMessage("{q} is replaced by what you say.").setView(input)
                    .setPositiveButton("Save") { _, _ ->
                        val v = input.text.toString().trim()
                        if ("{q}" in v) { AppActions.setMethod(c, pkg, "link:$v"); rebuildKeep() } else Ui.toast(c, "The link needs {q}")
                    }.setNegativeButton("Cancel", null).show()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun phoneSection() {
        val c = this
        val k = card()
        caption(k, "Phone remote")
        toggle(k, "Phone remote", "Remote and keyboard on your phone (same Wi-Fi)",
            PhoneRemote.on(c)) { PhoneRemote.set(c, it) }
        if (PhoneRemote.on(c)) {
            divider(k)
            val addr = PhoneRemote.addresses()
            row(k, "Connect a phone", "Scan a QR code with the phone camera", chevron()) { showPairQr() }
            divider(k)
            row(k, "Address", if (addr.isEmpty()) "Not connected to a network"
                else "http://${Mdns.HOST}:${PhoneRemote.PORT}   ·   or " + addr.joinToString("   ·   "), null, onClick = null)
            divider(k)
            row(k, "Paired phones", "${PhoneRemote.phones(c)} · a new phone asks for a 6-digit code shown here", pillButton("Forget all") {
                L.Builder(c).setTitle("Forget all phones?").setMessage("Every paired phone will need a new code to work as a remote again.")
                    .setPositiveButton("Forget all") { _, _ -> PhoneRemote.forgetPhones(c); Ui.toast(c, "Phones forgotten: they'll need a new code"); rebuildKeep() }
                    .setNegativeButton("Cancel", null).show()
            }, onClick = null)
            divider(k)
            row(k, "Tip", "Add the page to your phone's home screen. Typing needs a text box selected on the projector.", null, onClick = null)
        }
    }

    private fun discoverSection() {
        val c = this
        val k = card()
        caption(k, "Movies & shows", "Continue watching, Up next and Trending rows on Home. Which app opens them, and your country, are under Watching.")
        row(k, "TMDB key", Discover.mask(Discover.tmdbKey(c)) + " · free: themoviedb.org → Settings → API", pillButton("Type") {
            val input = EditText(c).apply { setSingleLine(); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD }
            L.Builder(c).setTitle("TMDB API key (v3) or read token").setView(input)
                .setPositiveButton("Save") { _, _ -> Discover.setTmdb(c, input.text.toString()); Discover.clearCache(c); rebuildKeep() }
                .setNegativeButton("Cancel", null).show()
        }, onClick = null)
        row(k, "Trakt app", "ID ${Discover.mask(Discover.traktId(c))} · secret ${Discover.mask(Discover.traktSecret(c))} · free: trakt.tv/oauth/applications", null, onClick = null)
        row(k, "Import keys from file", "From a computer, put lines tmdb=…  trakt_id=…  (trakt_secret=… only if your app has one) in Android/data/app.lanterna/files/keys.txt, then press Import (the file is deleted)",
            pillButton("Import") { Ui.toast(c, Discover.importKeys(c)); rebuildKeep() }, onClick = null)
        divider(k)
        val signed = Discover.traktSignedIn(c)
        row(k, "Trakt account", if (signed) "Signed in" else "Not signed in — you'll enter a short code on your phone",
            if (signed) pillButton("Sign out") { Discover.signOut(c); rebuildKeep() }
            else pillButton("Sign in") {
                if (Discover.traktId(c).isEmpty()) Ui.toast(c, "Import the Trakt Client ID first")
                else startActivity(Intent(c, TraktLoginActivity::class.java))
            }, onClick = null)
        divider(k)
        row(k, "Jellyfin", if (Jellyfin.on(c)) (if (Jellyfin.installed(c)) "${Jellyfin.serverName(c)} · ${Jellyfin.userName(c)} · Continue watching and Next up join the rows"
                else "${Jellyfin.serverName(c)} · ${Jellyfin.userName(c)} · install the Jellyfin app to open titles")
            else "Your own server: its Continue watching and Next up on Home, titles open in the Jellyfin app",
            if (Jellyfin.on(c)) pillButton("Sign out") { Discover.io.execute { Jellyfin.signOut(c); Discover.clearCache(c); runOnUiThread { if (!isFinishing) rebuildKeep() } } }
            else pillButton("Connect") { startActivity(Intent(c, JellyfinLoginActivity::class.java)) }, onClick = null)
        row(k, "Plex", if (Plex.on(c)) (if (Plex.status.isNotEmpty()) "${Plex.serverName(c)} · ${Plex.userName(c)} · ${Plex.status}"
                else if (Plex.installed(c)) "${Plex.serverName(c)} · ${Plex.userName(c)} · On Deck joins the rows, titles open in Plex"
                else "${Plex.serverName(c)} · ${Plex.userName(c)} · install the Plex app to open titles")
            else "Your Plex server's On Deck on Home, titles open in the Plex app. Free, no Plex Pass",
            if (Plex.signedIn(c)) pillButton("Sign out") { Plex.signOut(c); Discover.clearCache(c); rebuildKeep() }
            else pillButton("Connect") { startActivity(Intent(c, PlexLoginActivity::class.java)) }, onClick = null)
        val nHidden = Discover.hidden(c).size
        if (nHidden > 0) row(k, "Hidden from Continue watching", "Titles: $nHidden (hold OK on a card to hide)",
            pillButton("Show again") { Discover.unhideAll(c); Ui.toast(c, "They'll be back next time you open Home"); rebuildKeep() }, onClick = null)
        row(k, "Refresh now", "Rows refresh by themselves every 3 hours", pillButton("Refresh") { Discover.clearCache(c); Ui.toast(c, "Will refresh next time you open Home") }, onClick = null)
    }

    // ------------------------------------------------------------ Get apps

    private val storeInfo = HashMap<String, AppStore.Release?>()

    private fun getAppsSection() {
        val c = this
        if (solo) main.addView(Ui.text(c, "Get apps", 30f, LABEL, medium = true).apply { setPadding(dp(5), 0, 0, dp(18)) })
        val k = card()
        row(k, "Useful apps", "Straight from each developer's official GitHub releases. Every download is checked — right app, right developer signature — and Android asks you before installing.", null, onClick = null)
        if (!AppStore.canInstall(c)) row(k, "Allow Lanterna to install apps", "Needed once. Uses ADB for a moment, like setup does.", pillButton("Allow") {
            runShellThen("Allow installs", listOf("appops set $packageName REQUEST_INSTALL_PACKAGES allow")) { rebuildKeep() }
        }, onClick = null)
        val problem = AppStore.lastProblem
        if (problem != null && AppStore.APPS.any { it.id in storeInfo && storeInfo[it.id] == null }) {
            row(k, problem.title, problem.advice, pillButton("Try again") {
                AppStore.APPS.filter { storeInfo[it.id] == null }.forEach { storeInfo.remove(it.id) }; rebuildKeep()
            }, onClick = null)
        }
        divider(k)
        val loading = AppStore.APPS.filter { it.id !in storeInfo }
        AppStore.APPS.forEach { app ->
            val have = AppStore.installedVersion(c, app.pkg)
            val rel = storeInfo[app.id]
            val known = app.id in storeInfo
            val status = when {
                have != null && rel != null && AppStore.newer(rel.tag, have) -> "Installed $have · update ${rel.tag}"
                have != null -> "Installed $have"
                rel != null -> "Not installed · " + (if (rel.size > 0) "${"%.0f".format(rel.size / 1e6)} MB · " else "") + rel.tag
                known -> "Not installed · couldn't reach GitHub (see above)"
                else -> "Not installed · checking…"
            }
            val btn = when {
                have != null && rel != null && AppStore.newer(rel.tag, have) -> pillButton("Update") { storeInstall(app, rel) }
                have != null -> pillButton("Open") { packageManager.getLeanbackLaunchIntentForPackage(app.pkg)?.let { startActivity(it) } ?: packageManager.getLaunchIntentForPackage(app.pkg)?.let { startActivity(it) } }
                rel != null -> pillButton("Install") { storeInstall(app, rel) }
                else -> null
            }
            row(k, app.name, "${app.what}\n$status" + (rel?.source?.takeIf { it != "GitHub" }?.let { " · from $it (developer-signed copy)" } ?: ""), btn, onClick = null)
        }
        divider(k)
        row(k, "From a USB stick or the Download folder", "No internet here? Download an app's APK from its GitHub page on a phone or computer and " +
            "put it on a USB stick or in the Download folder, keeping its file name. Only the apps above, and only when the developer's signature checks out.",
            pillButton("Search") { storeFromStorage() }, onClick = null)
        if (loading.isNotEmpty()) Thread {
            loading.forEach { a -> val r = AppStore.latest(a); runOnUiThread { storeInfo[a.id] = r } }
            runOnUiThread { if (section == "getapps") rebuildKeep() }
        }.start()
    }

    private fun storeFromStorage() {
        val c = this
        if (!AppStore.canInstall(c)) { Ui.toast(c, "Allow Lanterna to install apps first (top of this page)"); return }
        Ui.toast(c, "Looking for apps…")
        Thread {
            val found = runCatching { AppStore.fromStorage(c) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val list = found.getOrNull()
                when {
                    list == null -> L.Builder(c).setTitle("Couldn't look").setMessage(found.exceptionOrNull()?.message ?: "Something went wrong").setPositiveButton("OK", null).show()
                    list.isEmpty() -> L.Builder(c).setTitle("No apps found").setMessage("No APK of the apps on this page, signed by its developer, was found in Download or on a USB stick (up to two folders deep).").setPositiveButton("OK", null).show()
                    else -> L.Builder(c).setTitle("Install which app?")
                        .setItems(list.map { (a, f) -> "${a.name} ${runCatching { packageManager.getPackageArchiveInfo(f.path, 0)?.versionName }.getOrNull() ?: ""}".trim() }.toTypedArray()) { _, w ->
                            Thread { runCatching { AppStore.install(c, list[w].second) }.onFailure { e -> runOnUiThread { Ui.toast(c, "Couldn't install: ${e.message}") } } }.start()
                        }.setNegativeButton("Cancel", null).show()
                }
            }
        }.start()
    }

    private fun storeInstall(app: AppStore.App, rel: AppStore.Release) {
        val c = this
        if (!AppStore.canInstall(c)) { Ui.toast(c, "Allow Lanterna to install apps first (top of this page)"); return }
        val msg = Ui.text(c, "Downloading ${app.name}…", 15f, Ui.TEXT).apply { setPadding(dp(24), dp(20), dp(24), dp(20)) }
        val dlg = L.Builder(c).setTitle(app.name).setView(msg).setCancelable(false).create()
        dlg.show()
        Thread {
            val res = runCatching {
                val apk = AppStore.download(c, app, rel) { p -> runOnUiThread { msg.text = "Downloading ${app.name}… $p%" } }
                runOnUiThread { msg.text = "Checked: genuine ${app.name}. Opening the installer…" }
                AppStore.install(c, apk)
            }
            runOnUiThread {
                runCatching { dlg.dismiss() }
                if (isFinishing || isDestroyed) return@runOnUiThread
                res.exceptionOrNull()?.let { L.Builder(c).setTitle("Not installed").setMessage(it.message ?: "Something went wrong").setPositiveButton("OK", null).show() }
            }
        }.start()
    }

    private fun youtubeSection() {
        val c = this
        val k = card()
        caption(k, "YouTube", "Continue watching, New from subscriptions and Recommended rows on Home. Videos open in " +
            (AppActions.youtubeApp(c)?.let { AppActions.label(c, it) } ?: "your YouTube app") + " (change under Watching).")
        // A — official
        row(k, "Official sign-in (stable)", "Gives New from subscriptions. Needs your own free Google Cloud app: console.cloud.google.com → " +
            "enable YouTube Data API v3 → OAuth consent screen (External, then Publish app) → Credentials → OAuth client ID → " +
            "TVs and Limited Input devices.", null, onClick = null)
        row(k, "Google app", "ID ${Discover.mask(YouTube.clientId(c))} · secret ${Discover.mask(YouTube.clientSecret(c))} · or keys.txt lines youtube_id=… youtube_secret=… (Movies & shows → Import)",
            pillButton("Type") {
                val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
                val id = EditText(c).apply { setSingleLine(); hint = "…apps.googleusercontent.com"; setText(YouTube.clientId(c)) }
                val sec = EditText(c).apply { setSingleLine(); hint = "GOCSPX-…"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD }
                box.addView(Ui.text(c, "Client ID", 13f, Ui.SUBTLE)); box.addView(id)
                box.addView(Ui.text(c, "Client secret (leave empty to keep)", 13f, Ui.SUBTLE).apply { setPadding(0, dp(10), 0, 0) }); box.addView(sec)
                L.Builder(c).setTitle("Google OAuth client").setView(box)
                    .setPositiveButton("Save") { _, _ -> YouTube.setClient(c, id.text.toString(), sec.text.toString().ifBlank { YouTube.clientSecret(c) }); rebuildKeep() }
                    .setNegativeButton("Cancel", null).show()
            }, onClick = null)
        val a = YouTube.signedInA(c)
        row(k, "Official account", if (a) "Signed in" else "Not signed in — you'll enter a short code on your phone",
            if (a) pillButton("Sign out") { YouTube.signOutA(c); rebuildKeep() }
            else pillButton("Sign in") {
                if (YouTube.clientId(c).isEmpty() || YouTube.clientSecret(c).isEmpty()) Ui.toast(c, "Add the Google client ID and secret first")
                else startActivity(Intent(c, YouTubeLoginActivity::class.java).putExtra(YouTubeLoginActivity.EXTRA_OFFICIAL, true))
            }, onClick = null)
        divider(k)
        // B — unofficial
        val b = YouTube.signedInB(c)
        row(k, "TV app sign-in (unofficial)", "Gives Recommended and Continue watching (and subscriptions if you skip the official one). " +
            "Signs in the way SmartTube does, with a code on your phone. Not allowed by YouTube's terms and may stop working at any time.", null, onClick = null)
        row(k, "TV app account", if (b) "Signed in" else "Not signed in",
            if (b) pillButton("Sign out") { YouTube.signOutB(c); rebuildKeep() }
            else pillButton("Sign in") {
                if (!YouTube.tvClientSet(c)) Ui.toast(c, "Import the TV client first: keys.txt lines youtube_tv_id=… youtube_tv_secret=… (Movies & shows → Import)")
                else startActivity(Intent(c, YouTubeLoginActivity::class.java).putExtra(YouTubeLoginActivity.EXTRA_OFFICIAL, false))
            }, onClick = null)
        if (b) toggle(k, "Use TV app rows", "Off hides Recommended and Continue watching without signing out", YouTube.bOn(c)) { YouTube.setBOn(c, it) }
        YouTube.bError(c).takeIf { it.isNotEmpty() && b }?.let { row(k, "Last problem", it, null, onClick = null) }
        divider(k)
        row(k, "Refresh now", "YouTube rows refresh by themselves every 30 minutes", pillButton("Refresh") { YouTube.clearCache(c); Ui.toast(c, "Will refresh next time you open Home") }, onClick = null)
    }

    private fun askKey() {
        val c = this
        val input = EditText(c).apply { setSingleLine(); hint = "gsk_…"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD }
        L.Builder(c).setTitle("Online voice API key").setView(input)
            .setPositiveButton("Save") { _, _ ->
                val k = input.text.toString().trim()
                if (k.isNotEmpty()) { CloudSpeech.setKey(c, k); CloudSpeech.setOn(c, true); Speech.release(); Ui.toast(c, "Online voice on") }
                rebuildKeep()
            }.setNegativeButton("Cancel", null).show()
    }

    private fun askService() {
        val c = this
        val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        val base = EditText(c).apply { setSingleLine(); setText(CloudSpeech.base(c)) }
        val model = EditText(c).apply { setSingleLine(); setText(CloudSpeech.model(c)) }
        box.addView(Ui.text(c, "Address (OpenAI-style, ends in /v1)", 13f, Ui.SUBTLE)); box.addView(base)
        box.addView(Ui.text(c, "Model", 13f, Ui.SUBTLE).apply { setPadding(0, dp(10), 0, 0) }); box.addView(model)
        L.Builder(c).setTitle("Online voice service").setView(box)
            .setPositiveButton("Save") { _, _ -> CloudSpeech.setService(c, base.text.toString(), model.text.toString()); rebuildKeep() }
            .setNeutralButton("Groq default") { _, _ -> CloudSpeech.setService(c, CloudSpeech.DEFAULT_BASE, CloudSpeech.DEFAULT_MODEL); rebuildKeep() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun deviceSection() {
        val c = this
        val k = card()
        caption(k, "About")
        row(k, "About", "Lanterna ${packageManager.getPackageInfo(packageName, 0).versionName} · free and open source", chevron()) {
            L.Builder(c).setTitle("Lanterna")
                .setMessage("A clean English home screen and tools for the XGIMI RS 30 Ultra Max. Everything it changes is reversible under Setup & undo." +
                    (if (Project.SOURCE_URL.isNotEmpty()) "\n\nSource: ${Project.SOURCE_URL}" else ""))
                .setPositiveButton("OK", null).show()
        }
        row(k, "Credits & notices", "TMDB, speech model, libraries", chevron()) {
            L.Builder(c).setTitle("Credits").setMessage(Project.CREDITS).setPositiveButton("OK", null).show()
        }
        if (Project.DONATE_URL.isNotEmpty() || Project.UPI_ID.isNotEmpty()) row(k, "Support Lanterna", "Scan with your phone to chip in · thank you", chevron()) {
            val box = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER; setPadding(dp(20), dp(12), dp(20), 0) }
            fun qr(label: String, text: String) {
                val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER_HORIZONTAL; setPadding(dp(16), 0, dp(16), 0) }
                col.addView(android.widget.ImageView(c).apply { setImageBitmap(QrCode.bitmap(text, 8)) }, LinearLayout.LayoutParams(dp(200), dp(200)))
                col.addView(Ui.text(c, label, 14f, Ui.TEXT).apply { setPadding(0, dp(8), 0, 0) })
                box.addView(col)
            }
            if (Project.DONATE_URL.isNotEmpty()) qr("Ko-fi · card or PayPal", Project.DONATE_URL)
            if (Project.UPI_ID.isNotEmpty()) qr("UPI (India)", "upi://pay?pa=${Project.UPI_ID}&pn=Lanterna&cu=INR")
            L.Builder(c).setTitle("Support Lanterna").setView(box).setPositiveButton("Close", null).show()
        }

        val a = card()
        caption(a, "Advanced")
        row(a, "Projector's system language", "Opens XGIMI's hidden Chinese / English switch · Lanterna's own language is under Home screen", chevron()) {
            startActivity(Intent(c, LanguageActivity::class.java))
        }
        installUpdatesRow(a)
        row(a, "Help support your model", "Collect what's needed to support another XGIMI model", chevron()) { startActivity(Intent(c, ModelInfoActivity::class.java)) }
        Diagnostics.load(c)
        toggle(a, "Diagnostics", "Keeps small trace files for bug reports (Android/data/app.lanterna/files). Off normally.", Diagnostics.on) { Diagnostics.set(c, it) }

        val d = card()
        caption(d, "ADB (for a computer)")
        adbRows(d)
    }

    /** Setup & undo, lower half: backups and putting XGIMI's own choices back. Every undo asks first. */
    private fun restoreSection() {
        val c = this
        val b = card()
        caption(b, "Back up")
        row(b, "Back up settings", "Keys, Trakt sign-in, button changes, Home layout, pins. Saved to Download/Lanterna.", chevron()) {
            Thread { val m = runCatching { "Saved to " + Backup.save(c) }.getOrElse { "Backup failed: ${it.message}" }; runOnUiThread { Ui.toast(c, m) } }.start()
        }
        val last = Backup.local(c)
        row(b, "Restore settings", last?.let { "Last backup: " + Backup.describe(it) } ?: "Finds your newest backup in Download/Lanterna, also after a reinstall.", chevron()) {
            Ui.toast(c, "Looking for a backup…")
            Thread {
                val o = runCatching { Backup.find(c) }.getOrNull()
                runOnUiThread {
                    if (isFinishing) return@runOnUiThread
                    if (o == null) { Ui.toast(c, "No backup found in Download/Lanterna. You can also restore from the phone remote."); return@runOnUiThread }
                    L.Builder(c).setTitle("Restore settings?").setMessage("Restores ${Backup.describe(o)}. Settings not in the backup stay as they are.")
                        .setPositiveButton("Restore") { _, _ ->
                            Ui.toast(c, runCatching { "Restored ${Backup.restore(c, o)} settings" }.getOrElse { "That file isn't a Lanterna backup" }); rebuildKeep()
                        }.setNegativeButton("Cancel", null).show().focusCancel()
                }
            }.start()
        }

        val k = card()
        caption(k, "Put XGIMI's choices back", "Each one asks before it changes anything.")
        row(k, "Default home app", if (Setup.isHome(c)) "Lanterna" else HomeRole.currentHome(c),
            pillButton("Choose") { chooseHome() }, onClick = null)
        val remap = A11y.isEnabled(c)
        row(k, "Key service", (if (remap) "On" else "Off") + " · runs changed remote buttons, the voice button, the quick panel button and the phone remote",
            if (remap) pillButton("Turn off") {
                L.Builder(c).setTitle("Turn the key service off?")
                    .setMessage("Changed remote buttons, the voice button, the quick panel button and the phone remote stop working until you turn it back on.")
                    .setPositiveButton("Turn off") { _, _ -> Ui.toast(c, A11y.setEnabled(c, false) ?: "Key service off"); rebuildKeep() }
                    .setNegativeButton("Cancel", null).show().focusCancel()
            } else pillButton("Turn on") { Ui.toast(c, A11y.setEnabled(c, true) ?: "Key service on"); rebuildKeep() }, onClick = null)
        val china = Clock.zoneId(c) == "Asia/Shanghai"
        row(k, "Time zone", Clock.zoneId(c) + if (china) " · XGIMI's default" else " · XGIMI's default is China time (Asia/Shanghai, automatic)",
            if (!china) pillButton("Back to China time") {
                L.Builder(c).setTitle("Back to China time?").setMessage("The clock switches to Asia/Shanghai with automatic time zone, as XGIMI ships it.")
                    .setPositiveButton("Change") { _, _ -> Ui.toast(c, Clock.restoreChina(c) ?: "Time zone restored"); rebuildKeep() }
                    .setNegativeButton("Cancel", null).show()
            } else null, onClick = null)
        val tag = Locales.current().toLanguageTags()
        val zh = tag.startsWith("zh")
        row(k, "Projector's system language", if (zh) "Chinese · XGIMI's default. Lanterna shows English inside each app instead"
                else "$tag · XGIMI's default is Chinese",
            if (!zh) pillButton("Back to Chinese") {
                L.Builder(c).setTitle("Projector language back to Chinese?").setMessage("XGIMI's own menus switch to Chinese after a restart.")
                    .setPositiveButton("Change") { _, _ -> Ui.toast(c, Revert.systemLanguageChinese(c) ?: "Set to Chinese — restart to apply fully"); rebuildKeep() }
                    .setNegativeButton("Cancel", null).show()
            } else null, onClick = null)
        row(k, "XGIMI apps", if (Setup.isDisabled(c, Setup.BAIDU)) "Baidu voice is switched off — turn it back on from a computer: adb shell pm enable com.xgimi.duertts"
            else "All on. Lanterna never switches XGIMI apps off (one is needed at start-up).", null, onClick = null)
    }

    /** Pick the default Home app (or let Android ask on the next Home press). */
    private fun chooseHome() {
        val c = this
        val list = HomeRole.candidates(c)
        val labels = list.map { it.second } + "Ask me every time (Android's chooser)"
        L.Builder(c).setTitle("Default home app")
            .setItems(labels.toTypedArray()) { _, i ->
                if (i == list.size) {
                    runShellThen("Home app", listOf(HomeRole.ASK_CMD)) { HomeRole.showChooser(c) }
                } else {
                    val (cn, name) = list[i]
                    if (cn.packageName == c.packageName) HomeRole.setAlias(c, true)
                    runShellThen("Home app: $name", listOf(HomeRole.setHomeCmd(cn))) { Ui.toast(c, "$name is now the home app") }
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun pickShortcutTiles() {
        val list = Shortcuts.available(this).filter { it.id !in setOf("language", "keys", "xgimi_home") }
        val checked = list.map { Layout.isFav(this, "sc:${it.id}") }.toBooleanArray()
        L.Builder(this).setTitle("Shortcut tiles on Home")
            .setMultiChoiceItems(list.map { it.label }.toTypedArray(), checked) { _, i, on -> checked[i] = on }
            .setPositiveButton("Save") { _, _ ->
                list.forEachIndexed { i, s -> if (Layout.isFav(this, "sc:${s.id}") != checked[i]) Layout.toggleFav(this, "sc:${s.id}") }
                Ui.toast(this, "Saved")
            }.setNegativeButton("Cancel", null).show()
    }
}

/** Reverts and small helpers used by the settings page. */
object Revert {
    /** Puts the system language back to Chinese. Uses setprop (works on this permissive firmware); needs a reboot to fully apply. */
    fun systemLanguageChinese(c: Context): String? = try {
        ProcessBuilder("setprop", "persist.sys.locale", "zh-CN").start().waitFor()
        Store.prefs(c).edit().remove("original_locales").apply()
        null
    } catch (t: Throwable) { t.message }
}

object AdbState {
    fun enabled(c: Context) = runCatching {
        android.provider.Settings.Global.getInt(c.contentResolver, "adb_enabled")
    }.getOrNull() == 1

    fun disable(c: Context): String? = try {
        android.provider.Settings.Global.putInt(c.contentResolver, "adb_enabled", 0)
        android.provider.Settings.Global.putInt(c.contentResolver, "adb_wifi_enabled", 0)
        ProcessBuilder("setprop", "persist.sys.usb.config", "mtp").start().waitFor()
        // Network ADB port: cleared so a later "USB debugging on" doesn't quietly open the network port too.
        runCatching { ProcessBuilder("setprop", "persist.adb.tcp.port", "").start().waitFor() }
        runCatching { ProcessBuilder("setprop", "service.adb.tcp.port", "").start().waitFor() }
        null
    } catch (t: Throwable) { t.message }
}
