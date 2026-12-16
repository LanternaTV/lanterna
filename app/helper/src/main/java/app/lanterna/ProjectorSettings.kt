package app.lanterna

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import org.json.JSONArray
import org.json.JSONObject

/**
 * Keystone: read the four corners and remove keystone, using the same XGIMI display-service calls
 * XGIMI's own Settings uses (`xgimi.hardware.gmpf.IDisplayManager`):
 *   14 = getCorrectKeystonePiont (corners), 38 = correctKeystoneReset(byte), 84 = getCurrentKeystoneMode,
 *   85 = switchKeystoneMode(int,int).
 * Remove = XGIMI's V3DisplayManager.setIChipReset(): correctKeystoneReset(0), and if 4-point mode (6)
 * is on, switchKeystoneMode(0,0). Digital only — it does NOT move the lens-shift or zoom motors
 * (XGIMI's "Restore default picture" also does those; we deliberately don't).
 * Runs through local ADB (shell user), so it's slow-ish (ADB on/off) and blocking — call off the main thread.
 */
object Keystone {
    private const val SVC = "xgimi.hardware.gmpf.IDisplayManager/default"
    const val W = 3840
    const val H = 2160

    /** Corners TL, TR, BL, BR as (x, y) in panel pixels, or null if unreadable. */
    fun parseCorners(out: String): List<Pair<Int, Int>>? {
        val words = Regex("\\b([0-9a-f]{8})\\b").findAll(out.substringAfter("Parcel(")).map { it.value.toLong(16).toInt() }.toList()
        // [exception, non-null, size, then 4 × (non-null, 0xc, x, y)]
        if (words.size < 19 || words[0] != 0) return null
        return (0 until 4).map { i -> words[5 + i * 4] to words[6 + i * 4] }
    }

    /** Largest distance (px) of any corner from the panel corner — 0 means no keystone. */
    fun maxOffset(cs: List<Pair<Int, Int>>): Int {
        val ideal = listOf(0 to 0, W to 0, 0 to H, W to H)
        return cs.zip(ideal).maxOf { (p, q) -> maxOf(kotlin.math.abs(p.first - q.first), kotlin.math.abs(p.second - q.second)) }
    }

    fun describe(cs: List<Pair<Int, Int>>?): String = when {
        cs == null -> "unknown"
        maxOffset(cs) <= 2 -> "none"
        else -> "corners moved up to ${maxOffset(cs)} px (${"%.1f".format(maxOffset(cs) * 100f / H)}%)"
    }

    private fun corners(): List<Pair<Int, Int>>? = parseCorners(LocalAdb.exec("service call $SVC 14"))

    /** Reads the current state; returns a sentence. */
    fun status(c: Context): String = withAdb(c) { "Keystone now: ${describe(corners())}." }

    /** Removes keystone (digital). Returns a sentence with before/after. */
    fun remove(c: Context): String = withAdb(c) {
        val before = corners()
        val out = LocalAdb.exec("service call $SVC 38 i32 0")
        if (!out.contains("Result: Parcel")) return@withAdb "XGIMI's display service didn't accept the reset: ${out.trim().take(120)}"
        val mode = Regex("Parcel\\(\\s*00000000 ([0-9a-f]{8})").find(LocalAdb.exec("service call $SVC 84"))?.groupValues?.get(1)?.toLong(16)?.toInt()
        if (mode == 6) LocalAdb.exec("service call $SVC 85 i32 0 i32 0")
        Thread.sleep(400)
        val after = corners()
        "Keystone removed. Before: ${describe(before)}. Now: ${describe(after)}."
    }

    private fun withAdb(c: Context, body: () -> String): String {
        val wasOn = try { LocalAdb.ensureOn(c) } catch (t: Throwable) { return t.message ?: "ADB failed" }
        return try { body() } catch (t: Throwable) { "Failed: ${t.message ?: t.javaClass.simpleName}" } finally {
            if (!wasOn && !Store.prefs(c).getBoolean(Setup.KEEP_ADB, false)) AdbState.disable(c)
        }
    }

    /** Confirm, run in the background, toast the result. */
    fun confirmRemove(a: Activity, after: (() -> Unit)? = null) {
        L.Builder(a)
            .setTitle("Remove keystone?")
            .setMessage("Puts the picture back to a plain rectangle (digital keystone only).\n\n" +
                "The lens, zoom and focus motors are not touched. To bring keystone back, run XGIMI's correction again " +
                "(Picture → Auto-correct) or adjust it under Keystone.")
            .setPositiveButton("Remove") { _, _ ->
                val app = a.applicationContext
                Ui.toast(app, "Removing keystone…")
                Thread {
                    val msg = Keystone.remove(app)
                    Handler(Looper.getMainLooper()).post { Ui.toast(app, msg); after?.invoke() }
                }.start()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}

/**
 * Power-on source (开机源). Read-only here: XGIMI's own page does the change (it also sets
 * persist.sys.bootanim.alwayswait), so we never write it ourselves.
 * persist.sys.hdmi.bootsource: 0 = Default (home screen), 1 = HDMI 1, 2 = HDMI 2, 100 = an app (Settings.System BootSourcePkgName).
 */
object BootSource {
    fun current(c: Context): String {
        val v = runCatching {
            ProcessBuilder("getprop", "persist.sys.hdmi.bootsource").start().inputStream.bufferedReader().readText().trim()
        }.getOrDefault("")
        return when (v) {
            "", "0" -> "Home screen"
            "1" -> "HDMI 1"
            "2" -> "HDMI 2"
            "3" -> "HDMI 3"
            "100" -> android.provider.Settings.System.getString(c.contentResolver, "BootSourcePkgName")?.let { pkg ->
                runCatching { c.packageManager.getApplicationLabel(c.packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
            } ?: "An app"
            else -> "Source $v"
        }
    }

    fun change(c: Context) {
        val err = XgimiSettings.openNode(c, "signal_boot_source_info")
        Ui.toast(c, err?.let { "Couldn't open: $it" } ?: "默认 = Home screen · HDMI 1 · HDMI 2. Select one with OK.")
    }
}

/**
 * XGIMI's whole Settings menu, in English. Nothing is changed from here: each row opens the real
 * (Chinese) XGIMI page that contains it, and a toast names the Chinese label to look for.
 * Data: assets/settings_en.json, generated by scripts/gen_settings_en_asset.py from
 * the English settings tree (assets/settings_en.json).
 */
class XgimiEnglishActivity : Activity() {
    private lateinit var nav: LinearLayout
    private lateinit var main: LinearLayout
    private lateinit var scroll: ScrollView
    private var cats: JSONArray = JSONArray()
    private var cat = 0          // -2 = Search, -1 = Pinned, 0.. = XGIMI category
    private var query = ""
    private val PINS = "en_settings_pins"

    private fun pins(): MutableList<String> = Store.prefs(this).getString(PINS, null)
        ?.let { s -> JSONArray(s).let { a -> (0 until a.length()).map { a.getString(it) } } }?.toMutableList() ?: mutableListOf()
    private fun savePins(l: List<String>) = Store.prefs(this).edit().putString(PINS, JSONArray(l).toString()).apply()
    private fun pinKey(r: JSONObject) = r.optString("open") + "|" + r.getString("en")

    /** Every row with its category, for search and pins. */
    private fun allRows(): List<Pair<JSONObject, JSONObject>> = (0 until cats.length()).flatMap { i ->
        val c = cats.getJSONObject(i); val rows = c.getJSONArray("rows")
        (0 until rows.length()).map { c to rows.getJSONObject(it) }.filter { it.second.optInt("t") != 1 }
    }

    private val glyphs = mapOf(
        "projection_screen" to "crop_free", "image" to "brightness", "network" to "wifi", "signal" to "hdmi",
        "bluetooth" to "bluetooth", "sound" to "speaker", "general_v2" to "settings",
        "search" to "search", "pinned" to "star",
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.BLACK))
        cats = runCatching { JSONArray(assets.open("settings_en.json").bufferedReader().readText()) }.getOrDefault(JSONArray())
        val row = LinearLayout(this).apply { setPadding(dp(64) - dp(5), dp(43), dp(64) - dp(5), dp(32)); clipChildren = false; clipToPadding = false }
        nav = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
        main = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false; setPadding(0, 0, dp(5), dp(20)) }
        scroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false; clipChildren = false; clipToPadding = false
            isVerticalFadingEdgeEnabled = true; setFadingEdgeLength(dp(40)); addView(main) }
        row.addView(nav, LinearLayout.LayoutParams(dp(293), ViewGroup.LayoutParams.MATCH_PARENT))
        row.addView(scroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { leftMargin = dp(37) })
        info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(28), dp(96), dp(8), 0) }
        row.addView(info, LinearLayout.LayoutParams(dp(330), ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(row)
        if (pins().isEmpty()) cat = 0 else cat = -1
        buildNav(); buildMain()
        nav.post { nav.findViewWithTag<View>("cat:$cat")?.requestFocus(); navReady = true }
    }

    /** Android focuses the first menu item by itself on open; ignore that so we stay on the chosen category. */
    private var navReady = false
    private lateinit var info: LinearLayout
    /** Card the next rows go into (one per section). */
    private var group: LinearLayout? = null
    private val LABEL = 0xFFF0F0F0.toInt()
    private val MUTED = 0xFF8C8C8C.toInt()

    private fun isIn(v: View?, parent: View): Boolean {
        var p: View? = v
        while (p != null) { if (p === parent) return true; p = p.parent as? View }
        return false
    }

    /** Right from the menu → first item; Left (nothing further left) or Back on a page → the menu. */
    override fun dispatchKeyEvent(e: android.view.KeyEvent): Boolean {
        if (e.action == android.view.KeyEvent.ACTION_DOWN) {
            val f = currentFocus
            when (e.keyCode) {
                android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> if (isIn(f, nav)) {
                    main.post { (focusables(main).firstOrNull { it.tag != "open:page" && it !is android.widget.EditText } ?: firstFocusable(main))?.requestFocus() }; return true
                }
                android.view.KeyEvent.KEYCODE_DPAD_LEFT -> if (isIn(f, main) && android.view.FocusFinder.getInstance().findNextFocus(main, f, View.FOCUS_LEFT) == null) {
                    nav.findViewWithTag<View>("cat:$cat")?.requestFocus(); return true
                }
                android.view.KeyEvent.KEYCODE_BACK -> if (isIn(f, main) && f !is android.widget.EditText) { nav.findViewWithTag<View>("cat:$cat")?.requestFocus(); return true }
            }
        }
        return super.dispatchKeyEvent(e)
    }

    private fun dp(v: Int) = Ui.dp(this, v)

    private fun buildNav() {
        val c = this
        nav.removeAllViews()
        nav.addView(Ui.text(c, "Projector settings", 28f, LABEL, medium = true).apply { setPadding(dp(5), 0, 0, dp(4)) })
        nav.addView(Ui.text(c, "Hold OK to pin", 12f, 0xFF5E5E5E.toInt()).apply { setPadding(dp(5), 0, 0, dp(17)) })
        for (i in -2 until cats.length()) {
            val o = when (i) {
                -2 -> JSONObject().put("id", "search").put("en", "Search")
                -1 -> JSONObject().put("id", "pinned").put("en", "Pinned (${pins().size})")
                else -> cats.getJSONObject(i)
            }
            val sel = i == cat
            val inner = LinearLayout(c).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), 0, dp(16), 0)
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48))
                addView(Ui.icon(c, glyphs[o.getString("id")] ?: "settings", if (sel) LABEL else MUTED, 20).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(13) })
                addView(Ui.text(c, o.getString("en"), 15f, if (sel) LABEL else MUTED, medium = true))
            }
            nav.addView(Ui.focusFrame(c, inner, 9999, scale = 1f, innerOff = if (sel) Ui.pillShape(c, 0xFF262626.toInt()) else null,
                innerOn = Ui.pillShape(c, 0xFF333333.toInt()), id = "cat:$i", ringColor = android.graphics.Color.WHITE, ringDp = 2,
                onFocus = { if (navReady && cat != i) { cat = i; buildNav(); buildMain(); scroll.scrollTo(0, 0); nav.findViewWithTag<View>("cat:$i")?.requestFocus() } }) {
                main.post { firstFocusable(main)?.requestFocus() }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    private fun firstFocusable(v: View): View? {
        if (v.isFocusable && v.visibility == View.VISIBLE) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) firstFocusable(v.getChildAt(i))?.let { return it }
        return null
    }

    private fun newGroup(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(4), dp(4), dp(4), dp(4))
        background = Ui.rounded(this@XgimiEnglishActivity, 0xFF121212.toInt(), 16)
        clipChildren = false; clipToPadding = false
        main.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
        group = this
    }

    private fun sectionTitle(text: String) = main.addView(Ui.text(this, text.uppercase(), 11f, 0xFF6E6E6E.toInt(), medium = true).apply {
        letterSpacing = 0.12f; setPadding(dp(8), dp(18), 0, dp(8))
    })

    private fun buildMain() {
        val c = this
        main.removeAllViews(); group = null
        showInfo(null)
        if (cat == -2) { searchPage(); return }
        if (cat == -1) { pinnedPage(); return }
        val o = cats.optJSONObject(cat) ?: return
        val head = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(5), dp(8), 0, dp(10)) }
        head.addView(Ui.text(c, o.getString("en"), 26f, LABEL, medium = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val pageOpen = o.getString("id")
        head.addView(Ui.pill(c, "Open in XGIMI", "settings", heightDp = 40, fill = 0xFF1C1C1C.toInt(), id = "open:page") { open(pageOpen, null, null) })
        main.addView(head)
        if (o.getString("id") == "projection_screen") {
            newGroup()
            row(JSONObject().put("en", "Remove keystone").put("zh", "")
                .put("tip", "Back to a plain rectangle. Digital only: lens and zoom motors don't move. Asks first."), 0, glyph = "crop_free") {
                Keystone.confirmRemove(this)
            }
        }
        val rows = o.getJSONArray("rows")
        for (i in 0 until rows.length()) {
            val r = rows.getJSONObject(i)
            val d = r.optInt("d")
            if (r.optInt("t") == 1) { sectionTitle(r.getString("en")); newGroup(); continue }
            if (group == null) newGroup()
            val target = r.optString("open").ifEmpty { null }
            row(r, d) { if (target != null) open(target, r.optString("on").ifEmpty { null }, r) else Ui.toast(c, "XGIMI doesn't open this one directly. Use Open in XGIMI.") }
        }
    }

    /** Right-hand info pane: what the focused setting is, the Chinese label to look for, and what it does. */
    private fun showInfo(r: JSONObject?) {
        if (!::info.isInitialized) return
        info.removeAllViews()
        if (r == null) {
            info.addView(Ui.text(this, "Select a setting to see what it does and the Chinese label to look for.", 14f, MUTED).apply { setLineSpacing(0f, 1.2f) })
            return
        }
        info.addView(Ui.text(this, r.getString("en"), 22f, LABEL, medium = true))
        val zh = r.optString("zh")
        if (zh.isNotEmpty() && zh != r.getString("en")) {
            info.addView(Ui.text(this, "ON THE XGIMI PAGE", 11f, 0xFF6E6E6E.toInt(), medium = true).apply { letterSpacing = 0.12f; setPadding(0, dp(20), 0, dp(4)) })
            info.addView(Ui.text(this, zh, 22f, LABEL))
            r.optString("on").ifEmpty { null }?.let { info.addView(Ui.text(this, "inside “$it”", 13f, MUTED).apply { setPadding(0, dp(2), 0, 0) }) }
        }
        r.optString("tip").ifEmpty { null }?.let {
            info.addView(Ui.text(this, it, 15f, 0xFFC4C4C4.toInt()).apply { setPadding(0, dp(18), 0, 0); setLineSpacing(0f, 1.2f) })
        }
        r.optString("opts").ifEmpty { null }?.let {
            info.addView(Ui.text(this, "OPTIONS", 11f, 0xFF6E6E6E.toInt(), medium = true).apply { letterSpacing = 0.12f; setPadding(0, dp(18), 0, dp(4)) })
            info.addView(Ui.text(this, it, 14f, 0xFFC4C4C4.toInt()).apply { setLineSpacing(0f, 1.2f) })
        }
        if (r.optInt("geo") == 1) info.addView(Ui.text(this, "Moves the picture (lens, focus or keystone)", 13f, 0xFFE0A040.toInt()).apply { setPadding(0, dp(18), 0, 0) })
        if (r.has("open")) info.addView(Ui.text(this, if (pinKey(r) in pins()) "OK opens it  ·  hold OK to unpin" else "OK opens it  ·  hold OK to pin", 12f, 0xFF5E5E5E.toInt()).apply { setPadding(0, dp(22), 0, 0) })
    }

    private fun header(title: String, sub: String) {
        val head = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(5), dp(8), dp(5), dp(14)) }
        head.addView(Ui.text(this, title, 26f, LABEL, medium = true))
        head.addView(Ui.text(this, sub, 13f, MUTED).apply { setPadding(0, dp(4), 0, 0) })
        main.addView(head)
    }

    private fun rowFor(r: JSONObject, catName: String?) {
        if (group == null) newGroup()
        val target = r.optString("open").ifEmpty { null }
        val shown = if (catName != null) JSONObject(r.toString()).put("on", r.optString("on").ifEmpty { catName }) else r
        row(shown, 0) { if (target != null) open(target, r.optString("on").ifEmpty { null }, r) else Ui.toast(this, "XGIMI doesn't expose this page directly.") }
    }

    private fun searchPage() {
        val c = this
        header("Search", "Type part of a name (English or Chinese), e.g. motion, HDMI, 声音")
        val box = android.widget.EditText(c).apply {
            setText(query); setSingleLine(); hint = "Search XGIMI settings"
            setTextColor(Ui.TEXT); setHintTextColor(Ui.OUTLINE); textSize = 17f
            background = Ui.rounded(c, 0xFF161616.toInt(), 14); setPadding(dp(16), dp(12), dp(16), dp(12))
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { v, _, _ -> query = v.text.toString().trim(); buildMain(); main.post { firstResult()?.requestFocus() }; true }
        }
        main.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12); leftMargin = dp(5); rightMargin = dp(5) })
        val q = query.lowercase()
        if (q.isEmpty()) return
        val hits = allRows().filter { (_, r) ->
            listOf("en", "zh", "tip", "opts").any { r.optString(it).lowercase().contains(q) }
        }.distinctBy { pinKey(it.second) }
        main.addView(Ui.text(c, "${hits.size} found", 13f, MUTED).apply { setPadding(dp(5), 0, 0, dp(6)) })
        group = null
        hits.take(60).forEach { (cat, r) -> rowFor(r, cat.getString("en")) }
    }

    private fun firstResult(): View? = (0 until main.childCount).map { main.getChildAt(it) }.firstOrNull { it.isFocusable && it !is android.widget.EditText }

    private fun pinnedPage() {
        val keys = pins()
        header("Pinned", if (keys.isEmpty()) "Hold OK on any setting to pin it here." else "Hold OK on a pinned setting to unpin it.")
        val all = allRows()
        keys.forEach { k -> all.firstOrNull { pinKey(it.second) == k }?.let { (cat, r) -> rowFor(r, cat.getString("en")) } }
    }

    private fun togglePin(r: JSONObject) {
        val k = pinKey(r); val l = pins()
        val now = if (k in l) { l.remove(k); false } else { l.add(k); true }
        savePins(l)
        Ui.toast(this, if (now) "Pinned: ${r.getString("en")}" else "Unpinned: ${r.getString("en")}")
        val idx = focusables(main).indexOf(currentFocus); val y = scroll.scrollY
        buildNav(); buildMain()
        scroll.scrollTo(0, y); main.post { scroll.scrollTo(0, y); focusables(main).getOrNull(idx)?.requestFocus() }
    }

    private fun focusables(v: View, out: MutableList<View> = mutableListOf()): List<View> {
        if (v.isFocusable) out += v
        if (v is ViewGroup) for (i in 0 until v.childCount) focusables(v.getChildAt(i), out)
        return out
    }

    /**
     * How to walk to [r] from XGIMI's main menu: [menu name, parent rows…, the row] (all Chinese, as on screen), and
     * whether to press OK on the row at the end (it is itself a page). Null when the catalog can't say (then the old
     * direct link is used). Never OK at the end for rows that move the picture.
     */
    private fun pathFor(r: JSONObject): Pair<List<String>, Boolean>? {
        val cat = (0 until cats.length()).map { cats.getJSONObject(it) }.firstOrNull { c ->
            val rows = c.getJSONArray("rows"); (0 until rows.length()).any { rows.getJSONObject(it) === r || pinKey(rows.getJSONObject(it)) == pinKey(r) }
        } ?: return null
        val rows = cat.getJSONArray("rows").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
        val path = ArrayList<String>(); path += r.optString("zh").ifEmpty { return null }
        var on = r.optString("on")
        if (on.isEmpty() && r.optInt("d") > 0) return null           // a nested page the catalog doesn't place
        var guard = 0
        while (on.isNotEmpty() && on != cat.getString("en")) {
            val parent = rows.firstOrNull { it.getString("en") == on && it.optInt("t") == 0 && it !== r } ?: return null
            path.add(0, parent.optString("zh").ifEmpty { return null })
            on = parent.optString("on"); if (++guard > 4) return null
        }
        path.add(0, cat.getString("zh"))
        return path to (!r.has("on") && r.optInt("geo") == 0)
    }

    private fun open(nodeId: String, pageName: String?, r: JSONObject?) {
        // Walk there from XGIMI's main menu (keeps sub-pages working), except the advanced-picture rows (own panel).
        if (r != null && r.optString("row").isEmpty() && KeyRemapService.instance != null) {
            val p = pathFor(r)
            if (p != null) {
                val app = applicationContext; val zh = r.optString("zh"); val en = r.getString("en")
                XgimiLocate.openPath(app, p.first, p.second) { err -> if (err != null) Ui.toast(app, "Look for $zh ($en) · $err") }
                return
            }
        }
        val err = XgimiSettings.openNode(this, nodeId)
        if (err != null) { Ui.toast(this, "Couldn't open: $err"); return }
        // Advanced-picture rows: open XGIMI's own side panel for that row, which puts the cursor on it (the same as
        // pressing OK on the row in XGIMI's list; nothing changes until ◀ ▶). Wait for XGIMI's own focus steps
        // (+400/+800 ms). If XGIMI refused the page (game running, some picture modes) skip it: the panel would be empty.
        val focus = r?.optString("row")?.ifEmpty { null }
        if (focus != null && nodeId == "image_mode_setting") {
            val app = applicationContext
            Handler(Looper.getMainLooper()).postDelayed({
                if (xgimiSettingsShowing()) XgimiSettings.openNode(app, focus, "float")
                else Ui.toast(app, "XGIMI didn't open this page now. Look for ${r.optString("zh")} (${r.getString("en")}).")
            }, 1200)
            return
        }
        if (r != null && pageName != null) {
            val zh = r.optString("zh"); val en = r.getString("en"); val app = applicationContext
            // Every other row: wait for XGIMI's page, then move its cursor onto the row by reading the screen (Locate.kt).
            if (zh.isNotEmpty() && KeyRemapService.instance != null) {
                Handler(Looper.getMainLooper()).postDelayed({
                    XgimiLocate.focusRow(app, zh) { err -> if (err != null) Ui.toast(app, "Look for $zh ($en) · $err") }
                }, 1300)
            } else Ui.toast(app, "Opened “$pageName”. Look for $zh ($en).")
        }
    }

    /** Whether an XGIMI Settings window is on screen (seen by the key service; true if we can't tell). */
    private fun xgimiSettingsShowing(): Boolean {
        val svc = KeyRemapService.instance ?: return true
        val ws = runCatching { svc.windows }.getOrNull() ?: return true
        return ws.any { w -> runCatching { w.root?.packageName?.toString() }.getOrNull() == "com.android.newsettings" }
    }

    /** One compact row: English name (+ pin star / picture warning); details show in the info pane on focus. */
    private fun row(r: JSONObject, depth: Int, glyph: String? = null, onClick: () -> Unit) {
        val c = this
        val inner = LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16 + depth * 18), dp(12), dp(14), dp(12))
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            minimumHeight = dp(50)
        }
        val pinned = r.has("open") && pinKey(r) in pins()
        if (glyph != null) inner.addView(Ui.icon(c, glyph, LABEL, 19).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(12) })
        else if (pinned) inner.addView(Ui.icon(c, "star", Ui.PRIMARY, 16).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(10) })
        inner.addView(Ui.text(c, r.getString("en"), if (depth > 0) 15f else 16f, if (depth > 0) 0xFFD0D0D0.toInt() else LABEL, medium = depth == 0).apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (r.optInt("geo") == 1) inner.addView(View(c).apply { background = Ui.pillShape(c, 0xFFE0A040.toInt()) },
            LinearLayout.LayoutParams(dp(7), dp(7)).apply { rightMargin = dp(12) })
        inner.addView(Ui.icon(c, "chevron", 0xFF5E5E5E.toInt(), 18))
        val f = Ui.focusFrame(c, inner, 10, scale = 1f, innerOn = Ui.rounded(c, 0xFF262626.toInt(), 10), innerOff = null,
            ringColor = android.graphics.Color.WHITE, ringDp = 2, onFocus = { showInfo(r) },
            onLong = if (r.has("open")) ({ togglePin(r) }) else null, onClick = onClick)
        (group ?: main).addView(f, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }
}
