package app.lanterna

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Live English on XGIMI's own Settings: while an XGIMI Settings window is on screen, read its Chinese text from a
 * screenshot (on-device OCR) and paint the English over it, on a patch of the background colour behind it.
 * Re-read after every remote press (once the page settles) and when an XGIMI window appears. The overlay hides
 * itself before each screenshot (so it never reads its own English) and while the page moves.
 * Settings → Projector settings → "English over XGIMI settings". Does nothing anywhere else.
 */
object LiveEnglish {
    private const val PREF = "live_english"
    private const val XGIMI = "com.android.newsettings"
    private val main = Handler(Looper.getMainLooper())
    private val ocr by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }
    private var dict: Map<String, String> = emptyMap()
    private var overlay: Layer? = null
    private var svcRef: AccessibilityService? = null
    @Volatile private var running = false
    private var again = false
    private var log: java.io.File? = null

    fun enabled(c: Context) = Store.prefs(c).getBoolean(PREF, true)
    fun setEnabled(c: Context, on: Boolean) { Store.prefs(c).edit().putBoolean(PREF, on).apply(); if (!on) hide(remove = true) }

    private fun trace(m: String) = if (!Diagnostics.on) Unit else runCatching { log?.appendText(java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date()) + " " + m + "\n") }

    private fun norm(s: String) = s.replace(Regex("[\\s·:：()（）>›》〉〈《<‹]"), "").lowercase()

    private var dictLang = ""
    private fun load(c: Context) {
        L.init(c)
        if (dict.isNotEmpty() && dictLang == L.code) return
        dictLang = L.code; byLength = emptyList()
        log = java.io.File(c.getExternalFilesDir(null), "live.log").also { if (it.length() > 300_000) it.delete() }
        dict = runCatching {
            val j = JSONObject(c.assets.open("xgimi_zh_en.json").bufferedReader().readText())
            j.keys().asSequence().associate { norm(it) to L.t(j.getString(it)) }   // English, or the chosen language
        }.getOrDefault(emptyMap())
    }

    /** Remote press (from the key service). The page is about to move: hide now, read again when it settles. */
    fun onKey(svc: AccessibilityService, e: KeyEvent) {
        if (e.action != KeyEvent.ACTION_DOWN) return
        if (overlay?.shown == true) hide()
        schedule(svc, 300)
    }

    /** A window appeared or changed. */
    fun onWindow(svc: AccessibilityService) = schedule(svc, 450)

    /** The row locator reads the screen too: keep the English out of its way while it works. */
    @Volatile var paused = false
    fun pause(on: Boolean) { paused = on; if (on) { main.removeCallbacks(pass); hide() } else svcRef?.let { schedule(it, 300) } }

    private fun schedule(svc: AccessibilityService, ms: Long) {
        if (!enabled(svc) || paused) return
        svcRef = svc
        main.removeCallbacks(pass); main.postDelayed(pass, ms)
    }

    private fun xgimiWindows(svc: AccessibilityService): List<Rect> = runCatching {
        svc.windows.filter { w -> w.root?.packageName?.toString() == XGIMI || w.title?.toString()?.contains("newsettings") == true }
            .map { w -> Rect().also { w.getBoundsInScreen(it) } }
    }.getOrDefault(emptyList())
    private fun xgimiShowing(svc: AccessibilityService) = xgimiWindows(svc).isNotEmpty()

    /** The area to read: XGIMI's own windows (so Home behind them is never read), else the left 62 %. */
    private fun area(svc: AccessibilityService, b: Bitmap): Rect {
        val ws = xgimiWindows(svc).filter { it.width() > 40 && it.height() > 40 }
        if (ws.isEmpty()) return Rect(0, 0, b.width * 62 / 100, b.height)
        val u = Rect(ws[0]); ws.drop(1).forEach { u.union(it) }
        if (!u.intersect(0, 0, b.width, b.height)) return Rect(0, 0, b.width * 62 / 100, b.height)
        return u
    }

    private val pass = Runnable { run() }

    private fun shot(svc: AccessibilityService, got: (Bitmap?) -> Unit) {
        try {
            svc.takeScreenshot(Display.DEFAULT_DISPLAY, svc.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                    val hw = Bitmap.wrapHardwareBuffer(r.hardwareBuffer, r.colorSpace)
                    val bmp = hw?.copy(Bitmap.Config.ARGB_8888, false); r.hardwareBuffer.close(); hw?.recycle(); got(bmp)
                }
                override fun onFailure(code: Int) {
                    if (code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) main.postDelayed({ shot(svc, got) }, 340) else got(null)
                }
            })
        } catch (t: Throwable) { trace("shot threw $t"); got(null) }
    }

    /** Coarse fingerprint of the left 62 % (a grid of averaged cells), skipping the areas in [skip]. */
    private fun sig(b: Bitmap, skip: List<RectF> = emptyList()): IntArray {
        val cw = 24; val ch = 18; val w = b.width
        val out = IntArray((w / cw) * (b.height / ch))
        var i = 0
        for (gy in 0 until b.height / ch) for (gx in 0 until w / cw) {
            val x = gx * cw + cw / 2; val y = gy * ch + ch / 2
            out[i++] = if (skip.any { it.contains(x.toFloat(), y.toFloat()) }) -1 else lum255(b.getPixel(x, y))
        }
        return out
    }
    private fun lum255(c: Int) = (Color.red(c) * 3 + Color.green(c) * 6 + Color.blue(c)) / 10
    private fun same(a: IntArray, b: IntArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) if (a[i] >= 0 && b[i] >= 0 && abs(a[i] - b[i]) > 18) diff++
        return diff <= a.size / 400
    }

    private var baseline: IntArray? = null
    private var focusRow: RectF? = null

    /** XGIMI's focused row (a wide solid white band), where long names scroll by themselves; null if none. */
    private fun whiteRow(b: Bitmap): RectF? {
        var top = -1; var bottom = -1; var l = b.width; var r = 0
        val w = b.width * 62 / 100; val px = IntArray(w)
        var y = 0
        while (y < b.height) {
            b.getPixels(px, 0, w, 0, y, w, 1)
            var n = 0; var minX = -1; var maxX = -1
            for (x in 0 until w step 3) { val p = px[x]; if ((p shr 16 and 0xff) > 228 && (p shr 8 and 0xff) > 228 && (p and 0xff) > 228) { n += 3; if (minX < 0) minX = x; maxX = x } }
            if (minX >= 0 && maxX - minX > b.width / 9 && n * 100 >= (maxX - minX) * 35) { if (top < 0) top = y; bottom = y; l = min(l, minX); r = max(r, maxX) }
            else if (top >= 0 && y - bottom > 6) break
            y += 3
        }
        return if (top >= 0 && bottom - top > b.height / 30) RectF(l.toFloat(), top.toFloat(), r.toFloat(), bottom.toFloat()) else null
    }
    /** Word boxes of each OCR line (by the line's box), for translating only the Chinese words of a mixed line. */
    private val words = HashMap<Rect, List<Pair<String, Rect>>>()
    private var shownItems: List<Item> = emptyList()

    private fun run() {
        val svc = svcRef ?: return
        if (paused) return
        load(svc)
        if (!xgimiShowing(svc)) { hide(remove = true); stopWatch(); return }
        if (running) { again = true; return }
        running = true; again = false
        stopWatch(); hide()
        val t0 = SystemClock.uptimeMillis()
        // Wait for the page to stop moving: two screenshots ~1/3 s apart must match.
        fun settle(prev: Bitmap?, tries: Int) {
            shot(svc) { bmp ->
                if (bmp == null) { prev?.recycle(); done(); return@shot }
                if (prev != null && (same(sig(prev), sig(bmp)) || tries >= 3)) { prev.recycle(); read(svc, bmp, t0); return@shot }
                prev?.recycle()
                main.postDelayed({ settle(bmp, tries + 1) }, 60)
            }
        }
        main.postDelayed({ settle(null, 0) }, 70)
    }

    private fun read(svc: AccessibilityService, bmp: Bitmap, t0: Long) {
        val t1 = SystemClock.uptimeMillis()
        // OCR only XGIMI's windows, scaled to 3/4 (the text is large; smaller is faster).
        val a = area(svc, bmp)
        val crop = Bitmap.createScaledBitmap(Bitmap.createBitmap(bmp, a.left, a.top, a.width(), a.height()), a.width() * 3 / 4, a.height() * 3 / 4, true)
        ocr.process(InputImage.fromBitmap(crop, 0)).addOnSuccessListener { res ->
            val k = 4f / 3f
            fun sc(r: Rect) = Rect((r.left * k).toInt() + a.left, (r.top * k).toInt() + a.top, (r.right * k).toInt() + a.left, (r.bottom * k).toInt() + a.top)
            words.clear()
            val blocks = res.textBlocks.map { b -> b.lines.mapNotNull { l -> l.boundingBox?.let { r ->
                val box = sc(r); words[box] = l.elements.mapNotNull { e -> e.boundingBox?.let { eb -> e.text to sc(eb) } }; l.text to box } } }
            val lines = blocks.flatten()
            val items = translate(bmp, lines, blocks)
            val t2 = SystemClock.uptimeMillis()
            trace("settle ${t1 - t0}ms ocr ${t2 - t1}ms lines ${lines.size} translated ${items.size}")
            if (!paused && xgimiShowing(svc)) {
                focusRow = whiteRow(bmp)
                show(svc, items); shownItems = items; baseline = sig(bmp, items.map { it.box } + listOfNotNull(focusRow)); startWatch(svc)
            } else hide(remove = true)
            crop.recycle(); bmp.recycle(); done()
        }.addOnFailureListener { crop.recycle(); bmp.recycle(); done() }
    }

    // While the English is up: every second, compare the screen outside the English patches with the last reading.
    private val watch = Runnable { check() }
    private fun startWatch(svc: AccessibilityService) { main.removeCallbacks(watch); main.postDelayed(watch, 1000) }
    private fun stopWatch() = main.removeCallbacks(watch)
    private fun check() {
        val svc = svcRef ?: return
        if (running || paused) return
        if (!xgimiShowing(svc)) { hide(remove = true); return }
        shot(svc) { bmp ->
            if (bmp == null) return@shot
            val changed = baseline?.let { !same(it, sig(bmp, shownItems.map { i -> i.box } + listOfNotNull(focusRow))) } ?: true
            bmp.recycle()
            if (changed) { trace("screen changed"); schedule(svc, 0) } else main.postDelayed(watch, 1000)
        }
    }

    private fun done() { running = false; if (again) { again = false; svcRef?.let { schedule(it, 120) } } }

    // ------------------------------------------------------------------ translate + layout

    class Item(val box: RectF, val text: String, val bg: Int, val fg: Int, val size: Float, val wrap: Boolean = false)

    private fun isCjk(s: String) = s.any { it.code in 0x4E00..0x9FFF }

    /** Returns (English, matched Chinese key) or null. Exact first; else at most one misread character in 4+. */
    private fun lookup(raw: String): Pair<String, String>? {
        val k = norm(raw); if (k.isEmpty()) return null
        dict[k]?.let { return it to k }
        if (k.length < 4) return null
        var best: String? = null; var bestKey = ""; var bestScore = 0.0
        for ((z, en) in dict) {
            if (abs(z.length - k.length) > (if (k.length >= 10) 3 else 1)) continue
            val s = 1.0 - lev(z, k).toDouble() / max(z.length, k.length)
            if (s > bestScore) { bestScore = s; best = en; bestKey = z }
        }
        return if (best != null && bestScore >= 0.75) best to bestKey else null
    }

    /** Piece by piece: replace every known phrase inside the line (longest first); only if no Chinese is left. */
    private fun pieces(raw: String): String? {
        var t = raw.trim()
        if (byLength.isEmpty()) byLength = dict.keys.filter { it.isNotEmpty() && isCjk(it) }.sortedByDescending { it.length }
        for (k in byLength) if (t.contains(k)) t = t.replace(k, " " + dict[k] + " ")
        t = t.replace(Regex("\\s+"), " ").trim()
        return t.takeIf { !isCjk(it) && it.isNotEmpty() }
    }
    private var byLength: List<String> = emptyList()

    private fun cjkRun(s: String): String? = Regex("[\\u4e00-\\u9fff]{2,}").findAll(s).maxByOrNull { it.value.length }?.value

    private fun translate(b: Bitmap, lines: List<Pair<String, Rect>>, blocks: List<List<Pair<String, Rect>>>): List<Item> {
        val out = ArrayList<Item>()
        // Wrapped sentences (tooltips, hints): translate the whole paragraph and cover all its lines.
        val done = HashSet<Rect>()
        for (bl in blocks) {
            if (bl.size < 2 || bl.none { isCjk(it.first) }) continue
            val hit = lookup(bl.joinToString("") { it.first }) ?: continue
            val box = Rect(bl.minOf { it.second.left }, bl.minOf { it.second.top }, bl.maxOf { it.second.right }, bl.maxOf { it.second.bottom })
            val bg = background(b, bl.first().second) ?: continue
            val fg = textColour(b, bl.first().second, bg)
            out += Item(RectF(box.left - 3f, box.top - 3f, box.right + 3f, box.bottom + 3f), hit.first, bg, fg, bl.first().second.height() * 0.72f, wrap = true)
            bl.forEach { done += it.second }
        }
        // Another language chosen: XGIMI's own English labels are translated too (exact matches only).
        fun foreign(t: String) = L.on && !isCjk(t) && t.count { it.isLetter() } >= 3 && L.t(t.trim()) != t.trim()
        val cjk = lines.filter { (isCjk(it.first) || foreign(it.first)) && it.second !in done }
        val used = HashMap<Rect, String>()   // line box → Chinese phrase it was translated from
        for ((txt, r1) in cjk.sortedBy { it.second.top }) {
            var r0 = r1
            var hit = if (!isCjk(txt)) L.t(txt.trim()) to norm(txt) else lookup(txt)
            if (hit == null && words[r1]?.any { !isCjk(it.first) } == true) {
                // Mixed line ("Pixel 已连接"): translate and cover only its runs of Chinese words, leave the rest as it is.
                val ws = words[r1]!!
                var i = 0
                while (i < ws.size) {
                    if (!isCjk(ws[i].first)) { i++; continue }
                    var j = i; val box = Rect(ws[i].second); val sb = StringBuilder()
                    while (j < ws.size && isCjk(ws[j].first)) { box.union(ws[j].second); sb.append(ws[j].first); j++ }
                    val en = lookup(sb.toString())?.first ?: pieces(sb.toString())
                    val bg = background(b, box)
                    if (en != null && bg != null) {
                        val fg = textColour(b, box, bg)
                        // Same room rule as whole lines: stop before an arrow, a switch or the panel edge; shrink to fit.
                        val maxW = (freeRight(b, box, bg) - box.left).toFloat().coerceAtLeast(box.width().toFloat())
                        var size = box.height() * 0.8f
                        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); textSize = size }
                        if (p.measureText(en) > maxW) { size = max(box.height() * 0.42f, size * maxW / p.measureText(en)); p.textSize = size }
                        val tw = min(maxW, max(box.width().toFloat(), p.measureText(en)))
                        out += Item(RectF(box.left - 2f, box.top - 2f, box.left + tw + 2f, box.bottom + 2f), en, bg, fg, size)
                    }
                    i = j
                }
                continue
            }
            if (hit == null) hit = pieces(txt)?.let { it to norm(txt) }
            // A badge or symbol glued to the label ("光圈调节 IRIS"): translate just the Chinese part, cover just it.
            if (hit == null) cjkRun(txt)?.let { run ->
                lookup(run)?.let { h ->
                    val start = txt.indexOf(run); val per = r1.width().toFloat() / txt.length.coerceAtLeast(1)
                    r0 = Rect(r1.left + (start * per).toInt(), r1.top, r1.left + ((start + run.length) * per).toInt(), r1.bottom); hit = h
                }
            }
            if (hit == null) {
                // The second line of a wrapped sentence whose first line above was already translated: cover it.
                val above = used.entries.firstOrNull { (o, key) -> o.bottom <= r1.top + 4 && r1.top - o.bottom < r1.height() * 2 &&
                    abs(o.left - r1.left) < r1.height() * 3 && norm(txt).length >= 2 && key.contains(norm(txt).take(3)) }
                if (above != null) background(b, r1)?.let { bg -> out += Item(RectF(r1.left - 2f, r1.top - 2f, r1.right + 2f, r1.bottom + 2f), "", bg, bg, 1f) }
                continue
            }
            val (en, key) = hit!!
            used[r1] = key
            // OCR reads XGIMI's "›" arrow as part of a value ("AI音效》"): keep the arrow visible.
            val r = if (txt.trimEnd().lastOrNull() in setOf('》', '>', '〉', '›', ')')) Rect(r0.left, r0.top, r0.right - (r0.height() * 0.7f).toInt(), r0.bottom) else r0
            val bg = background(b, r) ?: continue
            val fg = textColour(b, r, bg)
            // Free room to the right: until the background changes (an arrow, a switch, the panel edge) or the next text.
            val next = lines.filter { (_, o) -> o !== r && o.left > r.right && abs(o.centerY() - r.centerY()) < r.height() / 2 }.minOfOrNull { it.second.left }
            val free = freeRight(b, r, bg)
            val limit = minOf(next?.minus(14) ?: Int.MAX_VALUE, free)
            val maxW = (limit - r.left).toFloat().coerceAtLeast(r.width().toFloat())
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
            var size = r.height() * 0.8f
            p.textSize = size
            val w = p.measureText(en)
            if (w > maxW) { size = max(r.height() * 0.42f, size * maxW / w); p.textSize = size }
            val tw = min(maxW, max(r.width().toFloat(), p.measureText(en)))
            out += Item(RectF(min(r.left, r1.left) - 3f, r.top - 3f, max(r.left + tw, r.right.toFloat()) + 3f, r.bottom + 3f), en, bg, fg, size)
        }
        return out
    }

    private fun sample(b: Bitmap, x: Int, y: Int): Int? = if (x in 0 until b.width && y in 0 until b.height) b.getPixel(x, y) else null

    /** Background behind a text: the median colour just above and just below it (not beside it, where icons sit). */
    private fun background(b: Bitmap, r: Rect): Int? {
        val px = ArrayList<Int>()
        for (y in intArrayOf(r.top - 4, r.bottom + 4)) for (x in r.left until r.right step 6) sample(b, x, y)?.let { px += it }
        if (px.isEmpty()) return null
        px.sortBy { lum(it) }
        return px[px.size / 2]
    }

    /** Rightmost x the English may reach: scanning right from the text, stop where the background changes. */
    private fun freeRight(b: Bitmap, r: Rect, bg: Int): Int {
        val y = r.centerY().coerceIn(0, b.height - 1)
        var x = r.right + 2; var odd = 0
        while (x < b.width - 1) {
            val p = b.getPixel(x, y)
            val d = abs(Color.red(p) - Color.red(bg)) + abs(Color.green(p) - Color.green(bg)) + abs(Color.blue(p) - Color.blue(bg))
            if (d > 45) { if (++odd >= 2) return x - 10 } else odd = 0
            x += 3
        }
        return b.width - 10
    }

    /** The text's own colour: the pixel inside the box that differs most from the background. */
    private fun textColour(b: Bitmap, r: Rect, bg: Int): Int {
        var best = if (lum(bg) > 0.5) Color.BLACK else Color.WHITE; var bestD = 0
        val y = r.centerY().coerceIn(0, b.height - 1)
        for (x in max(0, r.left) until min(b.width, r.right) step 2) {
            val p = b.getPixel(x, y)
            val d = abs(Color.red(p) - Color.red(bg)) + abs(Color.green(p) - Color.green(bg)) + abs(Color.blue(p) - Color.blue(bg))
            if (d > bestD) { bestD = d; best = p }
        }
        return best or 0xFF000000.toInt()
    }
    private fun lum(c: Int) = (0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)) / 255.0

    private fun lev(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]; dp[0] = i
            for (j in 1..b.length) { val t = dp[j]; dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1); prev = t }
        }
        return dp[b.length]
    }

    // ------------------------------------------------------------------ overlay window

    private fun show(svc: AccessibilityService, items: List<Item>) {
        if (items.isEmpty()) { hide(); return }
        val o = overlay ?: Layer(svc).also { l ->
            val lp = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT)
            runCatching { svc.getSystemService(WindowManager::class.java).addView(l, lp) }
            overlay = l
        }
        o.set(items)
    }

    private fun hide(remove: Boolean = false) {
        val o = overlay ?: return
        o.set(emptyList())
        if (remove) { runCatching { (o.context.getSystemService(WindowManager::class.java)).removeView(o) }; overlay = null }
    }

    private class Layer(c: Context) : View(c) {
        private var items: List<Item> = emptyList()
        val shown get() = items.isNotEmpty()
        private val bgP = Paint()
        private val txP = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
        fun set(l: List<Item>) { items = l; invalidate() }
        override fun onDraw(cv: Canvas) {
            for (it in items) {
                bgP.color = it.bg; cv.drawRect(it.box, bgP)
                if (it.text.isEmpty()) continue
                txP.color = it.fg; txP.textSize = it.size
                if (it.wrap) {
                    val tp = android.text.TextPaint(txP)
                    val w = (it.box.width() - 6).toInt().coerceAtLeast(10)
                    var size = it.size
                    var lay = android.text.StaticLayout.Builder.obtain(it.text, 0, it.text.length, tp, w).build()
                    while (lay.height > it.box.height() && size > it.size * 0.55f) {
                        size *= 0.92f; tp.textSize = size
                        lay = android.text.StaticLayout.Builder.obtain(it.text, 0, it.text.length, tp, w).build()
                    }
                    cv.save(); cv.translate(it.box.left + 3f, it.box.top + (it.box.height() - lay.height) / 2f); lay.draw(cv); cv.restore()
                } else {
                    val fm = txP.fontMetrics
                    cv.drawText(it.text, it.box.left + 3f, it.box.centerY() - (fm.ascent + fm.descent) / 2, txP)
                }
            }
        }
    }
}
