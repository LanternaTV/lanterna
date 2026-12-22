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

    private const val TRACE_ALWAYS = false   // true only in overlay test builds
    private fun trace(m: String) = if (!Diagnostics.on && !TRACE_ALWAYS) Unit else runCatching { log?.appendText(java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date()) + " " + m + "\n") }

    /**
     * OCR reads some characters in their traditional or look-alike form (設置, 網絡, 已達接, 图橡楼式 in live-missing.log):
     * fold them to the simplified ones the dictionary uses before looking anything up.
     */
    private val FOLD = mapOf('設' to '设', '網' to '网', '絡' to '络', '連' to '连', '達' to '连', '橡' to '像', '楼' to '模',
        '畫' to '画', '面' to '面', '聲' to '声', '響' to '响', '開' to '开', '關' to '关', '換' to '换', '機' to '机', '裝' to '装',
        '設' to '设', '衝' to '衡', '嗓' to '噪', '資' to '资', '動' to '动', '圖' to '图', '圈' to '圈', '調' to '调', '節' to '节')
    private fun fold(s: String) = String(CharArray(s.length) { FOLD[s[it]] ?: s[it] })
    private fun norm(s: String) = fold(s).replace(Regex("[\\s·:：()（）>›》〉〈《<‹]"), "").lowercase()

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
        if (overlay?.shown == true) {
            // Android 14 can capture XGIMI's window without this overlay on top: keep the English up, fix its colours
            // as soon as the highlight has moved, and swap in the new reading when it's ready. Older: hide and re-read.
            // OK / Back open or close a page: everything under the English changes, so take it down at once.
            val pageChange = e.keyCode in setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE)
            if (winShots && !pageChange) {
                // Up/down: check right after the highlight moves and again once a scroll has finished.
                main.removeCallbacks(recolourRun); main.removeCallbacks(recolourLate); recolourSvc = svc
                main.postDelayed(recolourRun, 90); main.postDelayed(recolourLate, 260)
            } else hide()
        }
        schedule(svc, if (winShots) 160 else 300)
    }

    /** True while capturing XGIMI's window alone works (Android 14+), so the English never has to leave the screen. */
    @Volatile private var winShots = android.os.Build.VERSION.SDK_INT >= 34
    private var fullUntil = 0L
    /** Window capture didn't work this time (XGIMI was rebuilding the window): full screenshots for 8 s, then window
     *  capture again. Before, one failure meant hiding the English before every reading until XGIMI closed: flicker. */
    private fun fallBack(why: String) {
        winShots = false; fullUntil = SystemClock.uptimeMillis() + 8000; trace("$why; full screenshots for 8 s")
    }
    private fun winShotsAgain() { if (!winShots && android.os.Build.VERSION.SDK_INT >= 34 && SystemClock.uptimeMillis() > fullUntil) winShots = true }

    /**
     * XGIMI's windows only, drawn into a full-screen bitmap at their places (so every coordinate stays the same as a
     * full screenshot), without the English layer. Falls back to a full screenshot (with the layer hidden first).
     */
    /** The capture that gets read: the English goes fully transparent for it (about two frames), so the reading can
     *  never contain our own text. This firmware's window capture sometimes includes our layer. */
    private fun captureClean(svc: AccessibilityService, got: (Bitmap?) -> Unit) {
        val o = overlay
        if (o == null || !o.shown) { capture(svc, hideFirst = true, got = got); return }
        o.alpha = 0f
        main.postDelayed({
            capture(svc, hideFirst = false) { b -> o.alpha = 1f; got(b) }
        }, 40)
    }

    private fun capture(svc: AccessibilityService, hideFirst: Boolean = true, retry: Int = 0, got: (Bitmap?) -> Unit) {
        if (!winShots || android.os.Build.VERSION.SDK_INT < 34) {
            // Full screenshot: give the hidden overlay a frame to disappear before the capture.
            if (hideFirst && overlay?.shown == true) { hide(); main.postDelayed({ shot(svc, got) }, 50) } else shot(svc, got)
            return
        }
        val wins = runCatching { svc.windows.filter { w -> w.root?.packageName?.toString() == XGIMI || w.title?.toString()?.contains("newsettings") == true } }
            .getOrDefault(emptyList())
        if (wins.isEmpty()) { got(null); return }
        val m = svc.getSystemService(WindowManager::class.java).currentWindowMetrics.bounds
        val full = Bitmap.createBitmap(m.width(), m.height(), Bitmap.Config.ARGB_8888)
        val cv = Canvas(full)
        var left = wins.size; var ok = 0; var gone = false
        fun one() {
            if (--left != 0) return
            when {
                ok > 0 -> got(full)
                // 5 = the window was replaced (XGIMI rebuilds it when the page changes): look it up again.
                gone && retry < 2 -> { full.recycle(); main.postDelayed({ capture(svc, hideFirst, retry + 1, got) }, 120) }
                else -> { full.recycle(); fallBack("window capture failed"); capture(svc, hideFirst, 0, got) }
            }
        }
        fun take(w: android.view.accessibility.AccessibilityWindowInfo, r: Rect, tries: Int) {
            try {
                svc.takeScreenshotOfWindow(w.id, svc.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(res: AccessibilityService.ScreenshotResult) {
                        val hw = Bitmap.wrapHardwareBuffer(res.hardwareBuffer, res.colorSpace)
                        hw?.copy(Bitmap.Config.ARGB_8888, false)?.let { b ->
                            // A window's capture can be bigger than its bounds (a margin for its shadow): centre it on them.
                            val x = r.left - (b.width - r.width()) / 2f; val y = r.top - (b.height - r.height()) / 2f
                            if (b.width != r.width() || b.height != r.height()) {
                                val key = "${b.width}x${b.height}@${r.toShortString()}"
                                if (sizesSeen.add(key)) trace("window ${b.width}x${b.height} bounds ${r.width()}x${r.height()} at ${r.left},${r.top} (${w.title})")
                            }
                            cv.drawBitmap(b, x, y, null); b.recycle(); ok++ }
                        res.hardwareBuffer.close(); hw?.recycle(); one()
                    }
                    override fun onFailure(code: Int) {
                        // 3 = too soon after the last capture (Android allows ~3 a second): wait and try again.
                        if (code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && tries < 4) main.postDelayed({ take(w, r, tries + 1) }, 340)
                        else { if (code == 5) gone = true; trace("window shot failed $code"); one() }
                    }
                })
            } catch (t: Throwable) { trace("window shot threw $t"); one() }
        }
        for (w in wins) take(w, Rect().also { w.getBoundsInScreen(it) }, 0)
    }

    private val sizesSeen = HashSet<String>()
    private var recolourSvc: AccessibilityService? = null
    private val recolourRun = Runnable { recolourSvc?.let { recolour(it) } }
    private val recolourLate = Runnable { recolourSvc?.let { recolour(it) } }

    /** Right after a press: the highlight moved, so take each English patch's colours from what's under it now. */
    private fun recolour(svc: AccessibilityService) {
        val o = overlay ?: return
        if (!o.shown || !winShots) return   // also while a reading runs: that's when you're moving
        capture(svc, hideFirst = false) { b ->
            if (b == null) return@capture
            val now = shownItems.mapNotNull { it ->
                // The text under this patch moved or changed (scrolled, new page): take the English off now.
                val m0 = it.mark; val m1 = mark(b, it.box)
                if (m0 != null && (m1 == null || !matches(m0, m1))) return@mapNotNull null
                val r = Rect(it.box.left.toInt() + 3, it.box.top.toInt() + 3, it.box.right.toInt() - 3, it.box.bottom.toInt() - 3)
                val bg = background(b, r)
                if (bg == null || it.text.isEmpty()) it else Item(it.box, it.text, bg, textColour(b, r, bg), it.size, it.wrap, m0)
            }
            b.recycle()
            if (overlay?.shown == true) { shownItems = now; o.set(now) }
        }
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
    private var misses = 0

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
    /** Where XGIMI's menu panel is (from the last reading's English): changes outside it are the video behind. */
    private var panel: RectF? = null
    private fun panelSkip(): List<RectF> {
        val p = panel ?: return emptyList()
        // Everything outside the panel is skipped: four bands around it.
        return listOf(RectF(0f, 0f, p.left, 99999f), RectF(p.right, 0f, 99999f, 99999f), RectF(0f, 0f, 99999f, p.top), RectF(0f, p.bottom, 99999f, 99999f))
    }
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
        if (!xgimiShowing(svc)) {
            // Gone for a moment while XGIMI rebuilds the page? Look again before taking the English away.
            if (++misses < 3) { main.postDelayed(pass, 150); return }
            hide(remove = true); stopWatch(); panel = null; fullUntil = 0; winShots = android.os.Build.VERSION.SDK_INT >= 34; return
        }
        misses = 0
        winShotsAgain()
        if (running) { again = true; return }
        running = true; again = false
        stopWatch(); if (!winShots) hide()
        val t0 = SystemClock.uptimeMillis()
        // Wait for the page to stop moving: two captures a moment apart must match.
        fun settle(prev: Bitmap?, tries: Int) {
            capture(svc, hideFirst = !winShots) { bmp ->
                if (bmp == null) { prev?.recycle(); done(); return@capture }
                if (prev != null && (same(sig(prev, panelSkip()), sig(bmp, panelSkip())) || tries >= 3)) {
                    prev.recycle(); bmp.recycle()
                    if (!winShots) { capture(svc) { b -> if (b == null) done() else read(svc, b, t0) }; return@capture }
                    captureClean(svc) { b -> if (b == null) done() else read(svc, b, t0) }
                    return@capture
                }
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
            if (lines.isEmpty() && winShots) {
                fallBack("window capture had no text")
                crop.recycle(); bmp.recycle(); running = false; schedule(svc, 0); return@addOnSuccessListener
            }
            val items = translate(bmp, lines, blocks)
            if (winShots) items.forEach { it.mark = mark(bmp, it.box) }
            val t2 = SystemClock.uptimeMillis()
            trace("${if (winShots) "win" else "full"} settle ${t1 - t0}ms ocr ${t2 - t1}ms lines ${lines.size} translated ${items.size}")
            logMissing(svc, lines, items)
            val keepOld = items.isEmpty() && shownItems.isNotEmpty() && lines.none { isCjk(it.first) }
            if (keepOld) trace("no Chinese read this time: keeping the English")
            if (!paused && xgimiShowing(svc) && !keepOld) {
                focusRow = whiteRow(bmp)
                // The menu panel: the left-hand column of English (XGIMI's side panel), a little wider.
                val left = items.filter { it.box.left < bmp.width * 0.4f }
                panel = if (left.size >= 3) RectF(left.minOf { it.box.left } - 30f, 0f, left.maxOf { it.box.right } + 30f, bmp.height.toFloat()) else null
                show(svc, items); shownItems = items; baseline = sig(bmp, items.map { it.box } + listOfNotNull(focusRow) + panelSkip()); startWatch(svc)
            } else if (!keepOld) hide(remove = true) else startWatch(svc)
            crop.recycle(); bmp.recycle(); done()
        }.addOnFailureListener { crop.recycle(); bmp.recycle(); done() }
    }

    private val missingSeen = HashSet<String>()
    /** Chinese lines that got no English (no dictionary entry or a misread): written once each, to add them later. */
    private fun logMissing(c: Context, lines: List<Pair<String, Rect>>, items: List<Item>) = if (!Diagnostics.on && !TRACE_ALWAYS) Unit else runCatching {
        val covered = items.map { it.box }
        val miss = lines.filter { (t, r) -> isCjk(t) && covered.none { b -> b.contains(r.exactCenterX(), r.exactCenterY()) } }
            .map { it.first.trim() }.filter { missingSeen.add(it) }
        if (miss.isEmpty()) return@runCatching
        val f = java.io.File(c.getExternalFilesDir(null), "live-missing.log"); if (f.length() > 100_000) f.delete()
        f.appendText(miss.joinToString("") { "$it\n" })
    }

    // While the English is up: every second, compare the screen outside the English patches with the last reading.
    private val watch = Runnable { check() }
    private fun startWatch(svc: AccessibilityService) { main.removeCallbacks(watch); main.postDelayed(watch, 1000) }
    private fun stopWatch() = main.removeCallbacks(watch)
    private fun check() {
        val svc = svcRef ?: return
        if (running || paused) return
        if (!xgimiShowing(svc)) { schedule(svc, 0); return }   // run() decides, after looking twice more
        capture(svc, hideFirst = false) { bmp ->
            if (bmp == null) return@capture
            val changed = baseline?.let { !same(it, sig(bmp, shownItems.map { i -> i.box } + listOfNotNull(focusRow) + panelSkip())) } ?: true
            bmp.recycle()
            if (changed) { trace("screen changed"); schedule(svc, 0) } else main.postDelayed(watch, 1000)
        }
    }

    private fun done() { running = false; if (again) { again = false; svcRef?.let { schedule(it, 120) } } }

    // ------------------------------------------------------------------ translate + layout

    class Item(val box: RectF, val text: String, val bg: Int, val fg: Int, val size: Float, val wrap: Boolean = false, var mark: FloatArray? = null)

    /**
     * A patch's "fingerprint": the brightness pattern of what's under it (16 × 4 cells), centred and normalised, so
     * the same text still matches when its row turns highlighted (colours invert: the match is then strongly negative).
     */
    private fun mark(b: Bitmap, box: RectF): FloatArray? {
        val l = box.left.toInt().coerceAtLeast(0); val t = box.top.toInt().coerceAtLeast(0)
        val r = box.right.toInt().coerceAtMost(b.width - 1); val btm = box.bottom.toInt().coerceAtMost(b.height - 1)
        if (r - l < 16 || btm - t < 6) return null
        val gx = 16; val gy = 4; val v = FloatArray(gx * gy)
        for (j in 0 until gy) for (i in 0 until gx) {
            var sum = 0; var n = 0
            val x0 = l + (r - l) * i / gx; val x1 = l + (r - l) * (i + 1) / gx; val y0 = t + (btm - t) * j / gy; val y1 = t + (btm - t) * (j + 1) / gy
            var y = y0; while (y < y1) { var x = x0; while (x < x1) { sum += lum255(b.getPixel(x, y)); n++; x += 2 }; y += 2 }
            v[j * gx + i] = if (n > 0) sum.toFloat() / n else 0f
        }
        val mean = v.average().toFloat(); var norm = 0f
        for (k in v.indices) { v[k] -= mean; norm += v[k] * v[k] }
        if (norm < 400f) return null   // flat: nothing to compare
        val inv = 1f / Math.sqrt(norm.toDouble()).toFloat(); for (k in v.indices) v[k] *= inv
        return v
    }
    private fun matches(a: FloatArray, b: FloatArray): Boolean { var d = 0f; for (k in a.indices) d += a[k] * b[k]; return abs(d) > 0.55f }

    /** SelfTest: a label with a badge read as letters is treated as a badge (only the Chinese gets English). */
    fun testBadge(txt: String): Boolean {
        val rest = txt.filter { !isCjk(it.toString()) }.trim()
        return cjkRun(txt) != null && rest.any { it.isLetter() }
    }

    /** SelfTest: what the overlay would write for this Chinese text. */
    fun testLookup(c: Context, raw: String): String? { load(c); return lookup(raw)?.first ?: pieces(raw) }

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
        var t = fold(raw.trim())
        if (byLength.isEmpty()) byLength = dict.keys.filter { it.isNotEmpty() && isCjk(it) }.sortedByDescending { it.length }
        for (k in byLength) if (t.contains(k)) t = t.replace(k, " " + dict[k] + " ")
        t = t.replace(Regex("\\s+"), " ").trim()
        return t.takeIf { !isCjk(it) && it.isNotEmpty() }
    }
    private var byLength: List<String> = emptyList()

    /** Where [run] sits inside [txt] drawn in [r]: Chinese characters are about twice as wide as Latin ones. */
    private fun subBox(txt: String, run: String, r: Rect): Rect {
        fun wgt(ch: Char) = if (isCjk(ch.toString()) || ch in "》〉") 1f else if (ch == ' ') 0.3f else 0.55f
        val total = txt.sumOf { wgt(it).toDouble() }.toFloat().coerceAtLeast(1f)
        val start = txt.indexOf(run).coerceAtLeast(0); val per = r.width() / total
        val x0 = txt.take(start).sumOf { wgt(it).toDouble() }.toFloat() * per
        val x1 = x0 + run.sumOf { wgt(it).toDouble() }.toFloat() * per
        return Rect(r.left + x0.toInt() - 2, r.top, r.left + x1.toInt() + 2, r.bottom)
    }

    private fun cjkRun(s: String): String? = Regex("[\\u4e00-\\u9fff]{2,}").findAll(s).maxByOrNull { it.value.length }?.value

    private fun translate(b: Bitmap, lines: List<Pair<String, Rect>>, blocks: List<List<Pair<String, Rect>>>): List<Item> {
        val out = ArrayList<Item>()
        // Wrapped sentences (tooltips, hints): translate the whole paragraph and cover all its lines.
        val done = HashSet<Rect>()
        // OCR sometimes splits one tip into two paragraphs (first line alone): join a paragraph to the one right under it
        // when they start at the same place.
        val merged = ArrayList<List<Pair<String, Rect>>>()
        for (bl in blocks.filter { it.isNotEmpty() }.sortedBy { it.first().second.top }) {
            val prev = merged.lastOrNull()
            val a = prev?.last()?.second; val c = bl.first().second
            if (prev != null && a != null && prev.any { isCjk(it.first) } && bl.any { isCjk(it.first) } &&
                c.top - a.bottom in -4..(a.height()) && abs(c.left - prev.first().second.left) < a.height() * 2)
                merged[merged.size - 1] = prev + bl
            else merged += bl
        }
        for (bl in merged) {
            if (bl.size < 2 || bl.none { isCjk(it.first) }) continue
            // Lines join without a space, except between two Latin words ("Ultra" / "Max").
            val joined = bl.map { it.first }.reduce { x, y -> if (x.lastOrNull()?.isLetterOrDigit() == true && !isCjk(x.last().toString()) && y.firstOrNull()?.isLetter() == true && !isCjk(y.first().toString())) "$x $y" else x + y }
            val hit = lookup(joined) ?: pieces(joined)?.let { it to norm(joined) } ?: continue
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
                    // Latin glued to the Chinese in one OCR word ("Pixel..未连接》"): keep the Latin, replace only the Chinese.
                    cjkRun(sb.toString())?.takeIf { run -> sb.any { it.isLetter() && !isCjk(it.toString()) } }?.let { run ->
                        val sub = subBox(sb.toString(), run, box); val tail = sb.substring(sb.indexOf(run) + run.length)
                        box.set(sub); sb.setLength(0); sb.append(run).append(tail)
                    }
                    val en = lookup(sb.toString())?.first ?: pieces(sb.toString())
                    // "未连接》": the arrow is XGIMI's, keep it visible (as for whole lines).
                    if (sb.trimEnd().lastOrNull() in setOf('》', '>', '〉', '›', ')')) box.right -= (box.height() * 0.7f).toInt()
                    val bg = background(b, box)
                    if (en != null && bg != null) {
                        val fg = textColour(b, box, bg)
                        // Same room rule as whole lines: stop before an arrow, a switch or the panel edge; shrink to fit.
                        val maxW = (freeRight(b, box, bg) - box.left).toFloat().coerceAtLeast(box.width().toFloat())
                        fit(b, box, box, en, bg, fg, maxW)?.let { out += it }
                    }
                    i = j
                }
                continue
            }
            // A badge read as letters ("光圈调节 IRIS" → "光圈调节 ORS" / "@R"): not words to keep. Translate only the
            // Chinese and cover only it (below), so the badge stays visible instead of becoming "Iris (aperture) ORS".
            val rest = txt.filter { !isCjk(it.toString()) }.trim()
            // Any Latin text next to the Chinese (a badge "ORS", or a device name "Rathish's Pixel.. 未连接"): don't redraw
            // the whole line, translate only the Chinese run and cover only it.
            val badge = cjkRun(txt) != null && rest.any { it.isLetter() }
            if (hit == null && !badge) hit = pieces(txt)?.let { it to norm(txt) }
            // A badge or symbol glued to the label ("光圈调节 IRIS"): translate just the Chinese part, cover just it.
            if (hit == null) cjkRun(txt)?.let { run ->
                lookup(run)?.let { h ->
                    r0 = subBox(txt, run, r1); hit = h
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
            val coverLeft = if (r0 !== r1) r.left else min(r.left, r1.left)   // only the Chinese run: leave the name visible
            fit(b, r, Rect(coverLeft, r.top, r.right, r.bottom), en, bg, fg, maxW)?.let { out += it }
        }
        return out
    }

    /**
     * One line, shrunk a little if needed (not below 62 % of the Chinese size). Still too long: two lines in the room
     * above and below the text (as far as the background stays the same), never past the free space on the right.
     */
    private fun fit(b: Bitmap, r: Rect, cover: Rect, en: String, bg: Int, fg: Int, maxW: Float): Item? {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
        // Size from the Chinese characters' real height on screen (ink ≈ 0.9 of their size), so English matches them.
        // OCR's box can be much taller (a status next to a big device name shares the name's line box).
        val h = (inkHeight(b, r, bg)?.let { it / 0.9f / 0.8f } ?: r.height().toFloat()).coerceAtMost(r.height().toFloat())
        p.textSize = h * 0.8f
        val w = p.measureText(en)
        if (w <= maxW || h * 0.8f * maxW / w >= h * 0.62f) {
            val size = if (w <= maxW) h * 0.8f else h * 0.8f * maxW / w
            p.textSize = size
            val tw = min(maxW, max(cover.width().toFloat(), p.measureText(en)))
            return Item(RectF(cover.left - 3f, cover.top - 3f, max(cover.left + tw, cover.right.toFloat()) + 3f, cover.bottom + 3f), en, bg, fg, size)
        }
        val (up, down) = roomAboveBelow(b, cover, bg, (h * 0.75f).toInt())
        return Item(RectF(cover.left - 3f, cover.top - 3f - up, cover.left + maxW + 3f, cover.bottom + 3f + down), en, bg, fg, h * 0.62f, wrap = true)
    }

    /** Height of the text's own pixels inside [r] (rows that differ from the background), or null if unclear. */
    private fun inkHeight(b: Bitmap, r: Rect, bg: Int): Float? {
        var top = -1; var bottom = -1
        for (y in max(0, r.top) until min(b.height, r.bottom)) {
            var hit = 0; var x = max(0, r.left)
            while (x < min(b.width, r.right)) {
                val px = b.getPixel(x, y)
                if (abs(Color.red(px) - Color.red(bg)) + abs(Color.green(px) - Color.green(bg)) + abs(Color.blue(px) - Color.blue(bg)) > 90) hit++
                x += 2
            }
            if (hit >= 2) { if (top < 0) top = y; bottom = y }
        }
        return if (top >= 0 && bottom - top >= 6) (bottom - top + 1).toFloat() else null
    }

    /** How far the background stays plain above and below a text, up to [limit] px each way. */
    private fun roomAboveBelow(b: Bitmap, r: Rect, bg: Int, limit: Int): Pair<Float, Float> {
        fun plainRow(y: Int): Boolean {
            if (y !in 0 until b.height) return false
            var x = r.left
            while (x < r.right) {
                val px = b.getPixel(x.coerceIn(0, b.width - 1), y)
                if (abs(Color.red(px) - Color.red(bg)) + abs(Color.green(px) - Color.green(bg)) + abs(Color.blue(px) - Color.blue(bg)) > 45) return false
                x += 4
            }
            return true
        }
        var up = 0; while (up < limit && plainRow(r.top - 4 - up)) up += 2
        var down = 0; while (down < limit && plainRow(r.bottom + 4 + down)) down += 2
        return up.toFloat() to down.toFloat()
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
                cv.save(); cv.clipRect(it.box)
                if (it.text.isEmpty()) { cv.restore(); continue }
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
                cv.restore()
            }
        }
    }
}
