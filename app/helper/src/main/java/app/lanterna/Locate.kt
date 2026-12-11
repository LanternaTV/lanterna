package app.lanterna

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Display
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlin.math.abs
import kotlin.math.max

/**
 * Puts XGIMI Settings' cursor on one row, by looking at the screen (XGIMI draws its menu without an accessibility tree):
 *   screenshot (key service) → the focused row is a solid white block → read the row labels with on-device Chinese OCR
 *   → press ▲ / ▼ until the white block sits on the row whose label matches. Scrolls down (then up) if it isn't visible.
 * Never changes a value: only ▲ ▼ are pressed, plus one ▶ when the cursor is still on XGIMI's left-hand menu
 * (there ▶ only moves into the page).
 */
object XgimiLocate {
    private const val TAG = "XgimiLocate"
    private val main = Handler(Looper.getMainLooper())
    private val ocr by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }
    @Volatile private var busy = false

    private val MENU = setOf("画面校正", "亮度与显示", "网络", "信号源", "蓝牙与配件", "声音", "通用")
    private const val CENTER = 23
    private const val UP = 16; private const val DOWN = 17; private const val RIGHT = 19   // AccessibilityService.GLOBAL_ACTION_DPAD_*

    // Trace for diagnosis (this projector's logcat is off): Android/data/app.lanterna/files/locate.log + locate_last.png
    private var logFile: java.io.File? = null
    private fun trace(m: String) { if (!Diagnostics.on) return; Log.i(TAG, m); runCatching { logFile?.appendText(java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date()) + " " + m + "\n") } }
    private fun keep(b: Bitmap) = if (!Diagnostics.on) Unit else runCatching { logFile?.parentFile?.let { d -> java.io.FileOutputStream(java.io.File(d, "locate_last.png")).use { b.compress(Bitmap.CompressFormat.PNG, 90, it) } } }

    /** Starts the search; [done] gets null on success or a short reason. */
    fun focusRow(c: Context, zh: String, keepPaused: Boolean = false, done: (String?) -> Unit) {
        if (logFile == null) logFile = java.io.File(c.getExternalFilesDir(null), "locate.log").also { if (it.length() > 200_000) it.delete() }
        trace("start '$zh' svc=${KeyRemapService.instance != null}")
        val svc = KeyRemapService.instance ?: return done("the remote-button service is off")
        if (busy) return done("busy")
        busy = true
        LiveEnglish.pause(true)
        val target = norm(zh)
        var steps = 0; var scrolls = 0; var dir = DOWN; var lastSig = ""; var entered = false
        fun finish(r: String?) { trace("finish ${r ?: "ok"}"); busy = false; if (!keepPaused) LiveEnglish.pause(false); main.post { done(r) } }

        fun round() {
            if (steps++ > 14) return finish("couldn't line it up")
            shot(svc) { bmp ->
                if (bmp == null) return@shot finish("no screenshot (allow screenshots for the remote-button service)")
                keep(bmp)
                val focus = focusBlock(bmp)
                trace("shot ${bmp.width}x${bmp.height} focus=$focus")
                if (focus == null) return@shot finish("the XGIMI page isn't showing")
                read(bmp, focus) { lines ->
                    trace("ocr " + lines.joinToString(" | ") { "${it.text}@${it.box.left},${it.box.centerY()}" })
                    // Cursor on XGIMI's left-hand menu? Decided by the text inside the cursor (one of the 7 menu names).
                    // Then one ▶ steps into the page; only ever once (▶ on a row could change its value).
                    val onMenu = lines.any { it.box.right < bmp.width / 4 && it.box.centerY() in focus.top..focus.bottom && norm(it.text) in MENU }
                    if (onMenu) {
                        if (entered) return@read finish("the cursor stayed on XGIMI's menu")
                        entered = true; trace("press right (menu)")
                        press(svc, RIGHT); main.postDelayed({ round() }, 500); return@read
                    }
                    entered = true
                    // The label column: the most common left edge among lines inside the cursor's horizontal range.
                    val inPanel = lines.filter { it.box.left > focus.left - 10 && it.box.left < focus.left + (focus.width() * 0.35f) }
                    val col = inPanel.groupingBy { it.box.left / 12 }.eachCount().maxByOrNull { it.value }?.key?.times(12)
                    val labels = if (col == null) emptyList() else lines.filter { abs(it.box.left - col) <= 24 }
                    val hit = labels.filter { score(norm(it.text), target) >= 0.6 }.maxByOrNull { score(norm(it.text), target) }
                    if (hit == null) {
                        // Not on screen: scroll a page (down first, then up), stop when the screen stops changing.
                        val sig = labels.joinToString("|") { it.text }
                        if (sig == lastSig) { if (dir == DOWN) dir = UP else return@read finish("not on this page") }
                        lastSig = sig
                        if (scrolls++ > 10) return@read finish("not on this page")
                        repeat(5) { k -> main.postDelayed({ press(svc, dir) }, k * 90L) }
                        main.postDelayed({ round() }, 5 * 90L + 400); return@read
                    }
                    val dy = hit.box.centerY() - focus.centerY()
                    trace("target y=${hit.box.centerY()} cursor y=${focus.centerY()}")
                    // Arrived when the target's middle is inside the white block, or within half a row of its middle.
                    if (hit.box.centerY() in focus.top..focus.bottom || abs(dy) < bmp.height / 22) return@read finish(null)
                    // Rows between the cursor and the target (labels of other rows, not section titles) → how many presses.
                    val rowH = labels.filter { it.box.height() >= hit.box.height() * 0.8 }.map { it.box.centerY() }.sorted()
                    val between = rowH.count { y -> if (dy > 0) y > focus.centerY() + 8 && y < hit.box.centerY() - 8 else y < focus.centerY() - 8 && y > hit.box.centerY() + 8 }
                    val n = max(1, between + 1)
                    val key = if (dy > 0) DOWN else UP
                    trace("press ${if (key == DOWN) "down" else "up"} x$n")
                    repeat(n) { k -> main.postDelayed({ press(svc, key) }, k * 110L) }
                    main.postDelayed({ round() }, n * 110L + 380)
                }
            }
        }
        round()
    }

    /**
     * Opens XGIMI Settings from its main menu and walks there like the remote would: menu → [path] rows (OK on each
     * one in between, which only opens that sub-page) → the last row; OK on it too when [okAtEnd] (it is itself a page).
     * Walking keeps XGIMI's full menu behind the page, so its sub-pages open (a direct link opens a page that can't).
     */
    fun openPath(c: Context, path: List<String>, okAtEnd: Boolean, done: (String?) -> Unit) {
        val svc = KeyRemapService.instance ?: return done("the remote-button service is off")
        logFile = java.io.File(c.getExternalFilesDir(null), "locate.log")
        trace("path ${path.joinToString(" > ")} ok=$okAtEnd")
        XgimiSettings.openMain(c)?.let { return done(it) }
        LiveEnglish.pause(true)
        fun end(r: String?) { LiveEnglish.pause(false); main.post { done(r) } }
        fun step(i: Int) {
            if (i >= path.size) { if (okAtEnd) press(svc, CENTER); return end(null) }
            focusRow(c, path[i], keepPaused = true) { err ->
                if (err != null) return@focusRow end(err)
                if (i < path.size - 1) { press(svc, CENTER); main.postDelayed({ step(i + 1) }, 1000) }
                else { if (okAtEnd) press(svc, CENTER); end(null) }
            }
        }
        // The main menu opens on its first item: move its cursor to the category, then the row search steps in.
        main.postDelayed({ menuTo(svc, path.first()) { err -> if (err != null) end(err) else step(1) } }, 1300)
    }

    /** Moves the cursor of XGIMI's left-hand menu onto [zh] (one of the 7 menu names). */
    private fun menuTo(svc: AccessibilityService, zh: String, done: (String?) -> Unit) {
        val order = listOf("画面校正", "亮度与显示", "网络", "信号源", "蓝牙与配件", "声音", "通用")
        val want = order.indexOf(zh); if (want < 0) return done("unknown menu $zh")
        var tries = 0
        fun round() {
            if (tries++ > 5) return done("couldn't reach $zh")
            shot(svc) { bmp ->
                if (bmp == null) return@shot done("no screenshot")
                val focus = focusBlock(bmp) ?: return@shot done("XGIMI Settings didn't open")
                read(bmp, focus) { lines ->
                    val cur = lines.firstOrNull { it.box.right < bmp.width / 4 && it.box.centerY() in focus.top..focus.bottom && norm(it.text) in MENU }
                        ?.let { order.indexOf(norm(it.text)) } ?: return@read done("cursor not on XGIMI's menu")
                    trace("menu at $cur want $want")
                    if (cur == want) return@read done(null)
                    val n = abs(want - cur); val key = if (want > cur) DOWN else UP
                    repeat(n) { k -> main.postDelayed({ press(svc, key) }, k * 140L) }
                    main.postDelayed({ round() }, n * 140L + 700)
                }
            }
        }
        round()
    }

    private fun press(svc: AccessibilityService, action: Int) { runCatching { svc.performGlobalAction(action) } }

    private fun shot(svc: AccessibilityService, got: (Bitmap?) -> Unit) {
        try {
            svc.takeScreenshot(Display.DEFAULT_DISPLAY, svc.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(r: AccessibilityService.ScreenshotResult) {
                    val hw = Bitmap.wrapHardwareBuffer(r.hardwareBuffer, r.colorSpace)
                    val b = hw?.copy(Bitmap.Config.ARGB_8888, false)
                    r.hardwareBuffer.close(); hw?.recycle()
                    got(b)
                }
                override fun onFailure(code: Int) {
                    trace("screenshot failed $code")
                    if (code == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) main.postDelayed({ shot(svc, got) }, 350) else got(null)
                }
            })
        } catch (t: Throwable) { trace("screenshot threw $t"); got(null) }
    }

    /**
     * The focused row: a solid white block (dark text inside it is fine). A line counts when its white pixels span
     * > 1/9 of the width and fill at least half of that span; consecutive such lines make the block. Left ~55 % only.
     */
    private fun focusBlock(b: Bitmap): Rect? {
        val w = b.width; val h = b.height; val maxX = w * 55 / 100
        val row = IntArray(maxX)
        var best: Rect? = null; var top = -1; var l = 0; var r = 0
        var y = 0
        while (y < h) {
            b.getPixels(row, 0, maxX, 0, y, maxX, 1)
            var n = 0; var minX = -1; var maxXw = -1
            for (x in 0 until maxX step 2) {
                val p = row[x]
                if ((p shr 16 and 0xff) > 228 && (p shr 8 and 0xff) > 228 && (p and 0xff) > 228) { n += 2; if (minX < 0) minX = x; maxXw = x }
            }
            val span = maxXw - minX
            val wide = minX >= 0 && span > w / 9 && n * 100 >= span * 35
            if (wide && top < 0) { top = y; l = minX; r = maxXw }
            if (wide) { l = minOf(l, minX); r = maxOf(r, maxXw) }
            if ((!wide || y + 2 >= h) && top >= 0) {
                val rect = Rect(l, top, r, y)
                if (rect.height() > h / 30 && (best == null || rect.width() * rect.height() > best.width() * best.height())) best = rect
                top = -1
            }
            y += 2
        }
        return best
    }

    private class Line(val text: String, val box: Rect)

    /** OCR of the area around the menu (the left ~55 % of the screen). */
    private fun read(b: Bitmap, focus: Rect, got: (List<Line>) -> Unit) {
        val cropW = minOf(b.width, max(focus.right + 40, b.width * 55 / 100))
        val crop = Bitmap.createBitmap(b, 0, 0, cropW, b.height)
        ocr.process(InputImage.fromBitmap(crop, 0))
            .addOnSuccessListener { res -> got(res.textBlocks.flatMap { bl -> bl.lines.mapNotNull { ln -> ln.boundingBox?.let { Line(ln.text, it) } } }) }
            .addOnFailureListener { trace("ocr failed $it"); got(emptyList()) }
    }

    private fun norm(s: String) = s.replace(Regex("[\\s·:：()（）>›]"), "").lowercase()

    /** How alike two labels are (1 = same). OCR can misread a character or two (模→摸, 增→増), so 0.6 counts as a match. */
    private fun score(a: String, t: String): Double {
        if (a.isEmpty() || t.isEmpty()) return 0.0
        if (a == t) return 1.0
        val d = lev(a, t)
        return 1.0 - d.toDouble() / max(a.length, t.length)
    }

    private fun lev(a: String, b: String): Int {
        val dp = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = dp[0]; dp[0] = i
            for (j in 1..b.length) { val t = dp[j]; dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1); prev = t }
        }
        return dp[b.length]
    }
}
