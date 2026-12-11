package app.lanterna

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.dreams.DreamService
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * Lanterna's own screensaver: slow-drifting photos of nature, aerial views, paintings and space, with a clock.
 * Pictures are Wikimedia Commons "featured pictures" (freely licensed, picked by its community), fetched a few at
 * a time and kept in a small local cache, so it keeps going when the internet is down. Credits are shown.
 */
object Screensaver {
    const val PREF_KINDS = "ss_kinds"
    private const val UA = "Lanterna/1.0 (TV screensaver; https://lanternatv.github.io)"
    private const val POOL_MS = 3L * 24 * 3600_000
    private const val MAX_FILES = 60

    /** Kind → Commons categories (searched with deepcat, random order). */
    val KINDS = linkedMapOf(
        "nature" to ("Nature" to listOf("Featured pictures of landscapes", "Featured pictures of mountains", "Featured pictures of waterfalls",
            "Featured pictures of beaches", "Featured pictures of forests", "Featured pictures of sunsets")),
        "aerial" to ("Aerial views" to listOf("Featured pictures from unmanned aerial vehicles")),
        "art" to ("Art" to listOf("Featured pictures of paintings")),
        "space" to ("Space" to listOf("Featured pictures of astronomy")),
    )

    data class Pic(val url: String, val title: String, val credit: String)

    val io = Executors.newSingleThreadExecutor()

    fun kinds(c: Context): Set<String> = Store.prefs(c).getStringSet(PREF_KINDS, null)?.takeIf { it.isNotEmpty() } ?: setOf("nature", "aerial", "art")
    fun setKinds(c: Context, k: Set<String>) = Store.prefs(c).edit().putStringSet(PREF_KINDS, k).apply()
    fun kindsLabel(c: Context) = KINDS.filterKeys { it in kinds(c) }.values.joinToString(", ") { it.first }

    private fun dir(c: Context) = File(c.cacheDir, "screensaver").apply { mkdirs() }
    private fun poolFile(c: Context, cat: String) = File(dir(c), "pool_" + cat.hashCode().toUInt() + ".json")

    private fun get(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 6000; readTimeout = 12000; setRequestProperty("User-Agent", UA)
        }
        try { return conn.inputStream.bufferedReader().readText() } finally { conn.disconnect() }
    }

    private fun clean(html: String) = android.text.Html.fromHtml(html, android.text.Html.FROM_HTML_MODE_LEGACY).toString()
        .replace(Regex("\\s+"), " ").trim()

    /** Up to 50 landscape-shaped pictures from one category, cached for a few days. */
    private fun pool(c: Context, cat: String): List<Pic> {
        val f = poolFile(c, cat)
        val fresh = f.exists() && System.currentTimeMillis() - f.lastModified() < POOL_MS
        if (!fresh) runCatching {
            val q = "deepcat:\"$cat\""
            val url = "https://commons.wikimedia.org/w/api.php?action=query&format=json&generator=search&gsrnamespace=6" +
                "&gsrsort=random&gsrlimit=50&gsrsearch=" + android.net.Uri.encode(q) +
                "&prop=imageinfo&iiprop=url%7Csize%7Cextmetadata&iiextmetadatafilter=ObjectName%7CArtist&iiurlwidth=1920"
            val pages = JSONObject(get(url)).optJSONObject("query")?.optJSONObject("pages") ?: return@runCatching
            val out = JSONArray()
            pages.keys().forEach { k ->
                val p = pages.getJSONObject(k)
                val ii = p.optJSONArray("imageinfo")?.optJSONObject(0) ?: return@forEach
                val w = ii.optInt("width"); val h = ii.optInt("height")
                if (w < 1600 || h == 0 || w.toFloat() / h < 1.3f) return@forEach
                val thumb = ii.optString("thumburl").ifEmpty { return@forEach }
                if (!thumb.endsWith(".jpg", true) && !thumb.endsWith(".jpeg", true)) return@forEach
                val m = ii.optJSONObject("extmetadata")
                val name = m?.optJSONObject("ObjectName")?.optString("value")?.let(::clean)?.takeIf { it.length in 2..90 }
                    ?: p.optString("title").removePrefix("File:").substringBeforeLast('.').replace('_', ' ')
                val by = m?.optJSONObject("Artist")?.optString("value")?.let(::clean)?.take(60) ?: ""
                out.put(JSONObject().put("u", thumb).put("t", name).put("b", by))
            }
            if (out.length() > 0) f.writeText(out.toString())
        }
        return runCatching {
            val a = JSONArray(f.readText())
            (0 until a.length()).map { a.getJSONObject(it) }.map { Pic(it.getString("u"), it.optString("t"), it.optString("b")) }
        }.getOrDefault(emptyList())
    }

    private fun fileFor(c: Context, url: String) = File(dir(c), MessageDigest.getInstance("MD5").digest(url.toByteArray())
        .joinToString("") { "%02x".format(it) } + ".jpg")

    private fun metaFor(f: File) = File(f.path + ".txt")

    /** Next picture to show (blocking): a new one from the chosen kinds, or a cached one when offline. */
    fun next(c: Context, avoid: File?): Pair<File, Pic>? {
        val cats = kinds(c).flatMap { KINDS[it]?.second ?: emptyList() }
        runCatching {
            val cat = cats.random()
            val pic = pool(c, cat).shuffled().firstOrNull { !fileFor(c, it.url).exists() } ?: pool(c, cat).randomOrNull()
            if (pic != null) {
                val f = fileFor(c, pic.url)
                if (!f.exists() || f.length() == 0L) {
                    val conn = (URL(pic.url).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 6000; readTimeout = 20000; setRequestProperty("User-Agent", UA)
                    }
                    val tmp = File(f.path + ".part")
                    try { conn.inputStream.use { i -> tmp.outputStream().use { i.copyTo(it) } } } finally { conn.disconnect() }
                    tmp.renameTo(f)
                    metaFor(f).writeText(pic.title + "\n" + pic.credit + "\n" + kindOf(cat))
                    trim(c)
                }
                if (f != avoid) return f to pic
            }
        }
        // Offline (or the download failed): any cached picture of the chosen kinds.
        val kinds = kinds(c)
        val cached = dir(c).listFiles { f -> f.name.endsWith(".jpg") }?.filter { it != avoid && it.length() > 0 }
            ?.filter { f -> runCatching { metaFor(f).readLines().getOrNull(2) in kinds }.getOrDefault(true) } ?: emptyList()
        val f = cached.randomOrNull() ?: return null
        val m = runCatching { metaFor(f).readLines() }.getOrDefault(emptyList())
        return f to Pic("", m.getOrElse(0) { "" }, m.getOrElse(1) { "" })
    }

    private fun kindOf(cat: String) = KINDS.entries.firstOrNull { cat in it.value.second }?.key ?: "nature"

    private fun trim(c: Context) {
        val files = dir(c).listFiles { f -> f.name.endsWith(".jpg") }?.sortedBy { it.lastModified() } ?: return
        files.dropLast(MAX_FILES).forEach { it.delete(); metaFor(it).delete() }
    }
}

/** The picture show itself, used by the screensaver and its preview. */
class SlideshowView(ctx: Context) : FrameLayout(ctx) {
    private val main = Handler(Looper.getMainLooper())
    private val u = minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) / 720f
    private val layer = FrameLayout(ctx)
    private val clock = TextView(ctx)
    private val caption = TextView(ctx)
    private var current: File? = null
    private var running = false
    private val stepMs = 30_000L

    init {
        setBackgroundColor(Color.BLACK)
        addView(layer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // Soft dark corner so the clock reads on bright pictures.
        addView(View(ctx).apply {
            background = GradientDrawable(GradientDrawable.Orientation.BL_TR, intArrayOf(0x99000000.toInt(), 0x00000000))
        }, LayoutParams((620 * u).toInt(), (300 * u).toInt(), Gravity.BOTTOM or Gravity.START))
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding((48 * u).toInt(), 0, (48 * u).toInt(), (40 * u).toInt()) }
        clock.apply {
            setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_PX, 64 * u)
            typeface = Typeface.create("sans-serif-light", Typeface.NORMAL); setShadowLayer(12 * u, 0f, 0f, 0x80000000.toInt())
        }
        caption.apply {
            setTextColor(0xCCFFFFFF.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_PX, 15 * u); maxLines = 2
            setShadowLayer(8 * u, 0f, 0f, 0x99000000.toInt()); maxWidth = (760 * u).toInt()
        }
        col.addView(clock); col.addView(caption)
        addView(col, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.START))
    }

    private val tick = object : Runnable {
        override fun run() {
            clock.text = java.text.SimpleDateFormat(if (android.text.format.DateFormat.is24HourFormat(context)) "HH:mm" else "h:mm", java.util.Locale.ENGLISH).format(java.util.Date())
            main.postDelayed(this, 10_000)
        }
    }

    private val advance = Runnable { load() }

    fun start() {
        if (running) return
        running = true
        tick.run()
        load()
    }

    fun stop() {
        running = false
        main.removeCallbacks(tick); main.removeCallbacks(advance)
        layer.removeAllViews()
    }

    private fun load() {
        if (!running) return
        val app = context.applicationContext
        Screensaver.io.execute {
            val next = runCatching { Screensaver.next(app, current) }.getOrNull()
            val bmp = next?.let { decode(it.first) }
            main.post {
                if (!running) return@post
                if (next != null && bmp != null) { current = next.first; show(bmp, next.second) }
                main.postDelayed(advance, if (bmp == null) 15_000 else stepMs)
            }
        }
    }

    private fun decode(f: File): Bitmap? = runCatching {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, o)
        val target = resources.displayMetrics.widthPixels.coerceAtMost(1920)
        var s = 1; while (o.outWidth / (s * 2) >= target) s *= 2
        BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = s })
    }.getOrNull()

    private fun show(b: Bitmap, pic: Screensaver.Pic) {
        val iv = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setImageBitmap(b); alpha = 0f }
        layer.addView(iv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        // Slow drift and zoom (alternating direction), crossfade in, then drop the old picture.
        val dir = if (layer.childCount % 2 == 0) 1 else -1
        val drift = 40 * u
        iv.scaleX = 1.04f; iv.scaleY = 1.04f; iv.translationX = -dir * drift
        android.animation.ObjectAnimator.ofFloat(iv, View.ALPHA, 0f, 1f).apply {
            duration = 2200
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) {
                    while (layer.childCount > 1) {
                        val old = layer.getChildAt(0) as? ImageView
                        old?.animate()?.cancel(); layer.removeViewAt(0)
                        ((old?.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap)?.let { if (it != b) it.recycle() }
                    }
                }
            })
        }.start()
        android.animation.AnimatorSet().apply {
            playTogether(
                android.animation.ObjectAnimator.ofFloat(iv, View.SCALE_X, 1.04f, 1.16f),
                android.animation.ObjectAnimator.ofFloat(iv, View.SCALE_Y, 1.04f, 1.16f),
                android.animation.ObjectAnimator.ofFloat(iv, View.TRANSLATION_X, -dir * drift, dir * drift),
            )
            duration = stepMs + 3000; interpolator = LinearInterpolator()
        }.start()
        caption.text = listOf(pic.title, pic.credit.takeIf { it.isNotBlank() }?.let { "© $it · Wikimedia Commons" }).filterNotNull().joinToString("\n")
    }
}

/** Android screensaver ("daydream") entry: Settings → Home → Screensaver → Lanterna pictures. */
class ScreensaverDream : DreamService() {
    private var view: SlideshowView? = null
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isInteractive = false; isFullscreen = true; isScreenBright = true
        view = SlideshowView(this).also { setContentView(it) }
    }
    override fun onDreamingStarted() { super.onDreamingStarted(); view?.start() }
    override fun onDreamingStopped() { view?.stop(); super.onDreamingStopped() }
    override fun onDetachedFromWindow() { view?.stop(); super.onDetachedFromWindow() }
}

/** Preview from Settings: any button closes it. */
class ScreensaverPreview : Activity() {
    private lateinit var view: SlideshowView
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        view = SlideshowView(this); setContentView(view)
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    override fun onResume() { super.onResume(); view.start() }
    override fun onPause() { view.stop(); super.onPause() }
    override fun dispatchKeyEvent(e: KeyEvent): Boolean { if (e.action == KeyEvent.ACTION_UP) finish(); return true }
}
