package app.lanterna

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject

/**
 * The quick panel, re-thought for fewest presses:
 *   1. favourites: 4 tiles, focus starts here. Hold OK on any tile to pin/unpin it; empty slots fill with what you use most.
 *   2. one row of three: volume (OK, then ◀ ▶ change it; hold OK mutes), brightness (OK opens XGIMI's control),
 *      sleep timer (OK picks from a list); plain ◀ ▶ only move along the row, so nothing changes by accident
 * XGIMI pop-ups (Bluetooth, sound output, picture mode…) open with the panel stepping aside; it comes back, on the same
 * tile, when the pop-up closes. Real destinations (HDMI, pages, Home) still close the panel.
 *   3. a tab strip: sound · picture · inputs · connect · system (◀ ▶ switches; remembers the last tab)
 *   4. that tab's tiles (≤ 9)
 * Two looks, picked by Home's layout (Settings → Home → Layout): Metro (flat, square, accent bar) when Home is Metro,
 * the frosted-glass look of the earlier quick panel (rounded, neutral greys) for every other layout.
 * The mini player stays at the very top while something plays. Lanterna never writes picture settings itself:
 * brightness, iris, picture mode and the rest open XGIMI's own control.
 */
class MetroQuick(private val a: Activity, private val material: Boolean = false) {
    private val c = a
    private val handler = Handler(Looper.getMainLooper())
    private val am = a.getSystemService(AudioManager::class.java)
    private val density = a.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density + 0.5f).toInt()
    private val accent = Metro.accent(a)
    private val motion = Metro.motion(a)
    private val PANEL_W = if (material) 460 else 470

    // ---- look
    private fun blend(x: Int, y: Int, t: Float) = Color.rgb(
        (Color.red(x) + (Color.red(y) - Color.red(x)) * t).toInt(),
        (Color.green(x) + (Color.green(y) - Color.green(x)) * t).toInt(),
        (Color.blue(x) + (Color.blue(y) - Color.blue(x)) * t).toInt())
    // Non-Metro layouts: the frosted-glass look of the earlier quick panel (neutral greys; accent only for small "on" marks).
    private val glassOn = HomePrefs.glass(a)
    private val mSurface = if (glassOn) 0xFA101014.toInt() else 0xF50A0A0A.toInt()
    private val mCard = if (glassOn) 0xFF1B1B21.toInt() else 0xFF171717.toInt()
    private val mCardHi = if (glassOn) 0xFF34343C.toInt() else 0xFF2C2C2C.toInt()
    private val mPrimary = accent
    private val mPrimaryC = mCardHi
    private val mOn = 0xFFF2F2F2.toInt()
    private val mOnVar = 0xFF8C8C8C.toInt()
    private val mOutline = 0x33FFFFFF
    private val TILE = if (material) mCard else Metro.TILE
    private val SUB = if (material) mOnVar else Metro.SUB
    private val TXT = if (material) mOn else Color.WHITE

    val root = FrameLayout(a)
    private val scrim = View(a).apply { setBackgroundColor(0x8C000000.toInt()); alpha = 0f }
    private val panel = FrameLayout(a)
    private val host = FrameLayout(a)
    private val body = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(26), dp(26), dp(26), dp(26)); clipChildren = false; clipToPadding = false }
    private var closing = false

    private var volValue: TextView? = null
    private var volBar: Track? = null
    private var briValue: TextView? = null
    private lateinit var grid: LinearLayout
    private lateinit var tabStrip: LinearLayout
    private var tab = Store.prefs(a).getString(TAB, "picture") ?: "picture"

    init {
        root.addView(scrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        scrim.setOnClickListener { close() }
        val scroll = ScrollView(a).apply { isVerticalScrollBarEnabled = false; isVerticalFadingEdgeEnabled = true; setFadingEdgeLength(dp(40)); clipChildren = false }
        host.addView(body, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        if (!material) MetroFrame.follow(host, 1.03f, outDp = 3)
        scroll.addView(host, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        panel.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (material) {
            // The earlier quick panel's sheet: smoked glass gradient + rim (glass style) or a solid sheet with a hairline.
            val sheetBg = if (glassOn) 0xFA101014.toInt() else 0xF50A0A0A.toInt()
            panel.background = if (glassOn) GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFA1C1C22.toInt(), sheetBg, 0xFA08080A.toInt())).apply { cornerRadius = dp(30).toFloat() }
                else GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(sheetBg); setStroke(1, 0x1FFFFFFF) }
            if (glassOn) panel.foreground = Glass.Rim(a, FloatArray(8) { dp(30).toFloat() })
            panel.clipToOutline = true
            root.addView(panel, FrameLayout.LayoutParams(dp(PANEL_W), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END).apply {
                setMargins(0, dp(18), dp(18), dp(18)) })
        } else {
            panel.setBackgroundColor(Metro.PANEL)
            root.addView(panel, FrameLayout.LayoutParams(dp(PANEL_W), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END))
        }
    }

    // ------------------------------------------------------------------ open / close

    fun open() {
        build()
        val last = Store.prefs(c).getString(LAST, "q:fav:0")
        body.post { (body.findViewWithTag<View>(last) ?: body.findViewWithTag("q:fav:0"))?.requestFocus() }
        if (motion) {
            panel.translationX = dp(PANEL_W + 30).toFloat()
            panel.animate().translationX(0f).setDuration(300).setInterpolator(Metro.DIRECT).start()
            scrim.animate().alpha(1f).setDuration(220).start()
        } else scrim.alpha = 1f
        readPicture()
    }

    fun close() {
        if (closing) return
        closing = true
        if (!motion) { a.finish(); return }
        panel.animate().translationX(dp(PANEL_W + 30).toFloat()).setDuration(160).setInterpolator(Metro.OUT).start()
        scrim.animate().alpha(0f).setDuration(160).withEndAction { a.finish(); a.overridePendingTransition(0, 0) }.start()
    }

    fun key(e: KeyEvent): Boolean {
        if (e.keyCode == KeyEvent.KEYCODE_MENU || e.keyCode == KeyEvent.KEYCODE_BACK) {
            if (e.action == KeyEvent.ACTION_UP) close()
            return true
        }
        // Glass look: ▼ from the volume row and ▲ from the first row of tiles go to the current tab, never to the
        // nearest chip (which switched the tab) nor past the strip (Android prefers whatever is straight above).
        if (material && e.action == KeyEvent.ACTION_DOWN && ::gTabs.isInitialized && ::grid.isInitialized) {
            val f = a.currentFocus
            val into = when (e.keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> f != null && f.parent === chipRow
                KeyEvent.KEYCODE_DPAD_UP -> f != null && grid.childCount > 0 && f.parent === grid.getChildAt(0)
                else -> false
            }
            if (into) { gTabs.findViewWithTag<View>("q:tab:$tab")?.requestFocus(); return true }
        }
        return false
    }

    // ------------------------------------------------------------------ items

    private class Q(val id: String, val icon: String, val label: String, val sub: String?, val run: () -> Unit)
    private fun has(id: String) = Shortcuts.find(c, id)?.available(c) == true
    private fun go(cls: Class<*>) = { a.startActivity(Intent(c, cls)); a.finish() }

    private val TABS = listOf("sound", "picture", "inputs", "connect", "system")

    private fun items(t: String): List<Q> = when (t) {
        "sound" -> listOf(
            Q("sound_output", "speaker", "sound output", soundOutput()) { shortcut("sound_output") },
            Q("sound_mode", "graphic_eq", "sound mode", null) { shortcut("sound_effects") },
        )
        "picture" -> listOf(
            Q("picture_mode", "tune", "picture mode", null) { shortcut("picture_mode") },
            Q("iris", "tune", "iris", null) { shortcut("iris") },
            Q("picture_settings", "tune", "picture settings", null) { shortcut("picture_adjust") },
            Q("3d", "tune", "3D", ThreeD.NAMES[ThreeD.last].lowercase()) { pick3d() },
            Q("picture_check", "auto_fix", "picture check", "score and tips", go(PictureCheckActivity::class.java)),
            Q("playback_info", "info", "playback info", "resolution, HDR, fps") { a.finish(); shortcut("playback_info") },
            Q("keystone", "crop_free", "keystone", null) { shortcut("keystone") },
            Q("auto_correct", "auto_fix", "auto-correct", null) { shortcut("auto_keystone") },
            Q("tilt_shift", "zoom", "tilt shift", null) { shortcut("zoom") },
            Q("remove_keystone", "crop_free", "remove keystone", null) { Keystone.confirmRemove(a) },
            Q("test_patterns", "crop_free", "test patterns", "4K, focus") { PatternsActivity.open(c); a.finish() },
        )
        "inputs" -> listOfNotNull(
            Q("hdmi1", "hdmi", "hdmi 1", Inputs.status(c, "hdmi1")?.removePrefix("● ")) { shortcut("hdmi1") }.takeIf { has("hdmi1") },
            Q("hdmi2", "hdmi", "hdmi 2", Inputs.status(c, "hdmi2")?.removePrefix("● ")) { shortcut("hdmi2") }.takeIf { has("hdmi2") },
            Q("mirroring", "cast", "mirroring", null) { shortcut("mirroring") }.takeIf { has("mirroring") },
            Q("all_inputs", "input", "all inputs", null) { shortcut("inputs") }.takeIf { has("inputs") },
            Q("boot_source", "input", "turns on to", BootSource.current(c).lowercase()) { BootSource.change(c); a.finish() },
        )
        "connect" -> listOf(
            Q("bluetooth", "bluetooth", "bluetooth", if (Status.bluetooth()) "on" else "off") { shortcut("bluetooth") },
            Q("wifi", "wifi", "wi-fi", if (Status.online(c)) "connected" else "offline") { shortcut("wifi") },
        )
        else -> listOf(
            Q("settings_en", "settings", "settings", "in English", go(XgimiEnglishActivity::class.java)),
            Q("app_settings", "dashboard", "Lanterna settings", null, go(LauncherSettingsActivity::class.java)),
            Q("movies", "star", "movies & shows", "search, rate") { a.startActivity(Intent(c, TraktSearchActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION)); a.finish() },
            Q("xgimi_quick", "tune", "XGIMI quick menu", null) { shortcut("xgimi_quick") },
            Q("xgimi_settings", "settings", "XGIMI settings", null) { shortcut("xgimi_settings") },
            Q("about", "info", "about projector", null) { shortcut("system_info") },
            Q("sleep_now", "bedtime", "sleep now", null) { a.finish(); SleepTimer.sleepNow(a.applicationContext) },
            Q("go_home", "home", "go home", null) { a.startActivity(Intent(c, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); a.finish() },
        )
    }
    /** Read fresh each time: values such as Bluetooth on/off change while a pop-up is open. */
    private val all: Map<String, Q> get() = TABS.flatMap { items(it) }.associateBy { it.id }

    // ---- favourites: pinned first, then most used
    private fun pins(): MutableList<String> = runCatching {
        val j = JSONArray(Store.prefs(c).getString(PINS, null) ?: return@runCatching DEFAULT_PINS.toMutableList())
        (0 until j.length()).map { j.getString(it) }.toMutableList()
    }.getOrDefault(DEFAULT_PINS.toMutableList())
    private fun savePins(l: List<String>) = Store.prefs(c).edit().putString(PINS, JSONArray(l).toString()).apply()
    private fun uses(): JSONObject = runCatching { JSONObject(Store.prefs(c).getString(USES, "{}")!!) }.getOrDefault(JSONObject())
    private fun used(id: String) { val u = uses(); u.put(id, u.optInt(id) + 1); Store.prefs(c).edit().putString(USES, u.toString()).apply() }
    private fun favourites(): List<Pair<Q, Boolean>> {
        val all = all
        val p = pins().mapNotNull { all[it] }.take(4)
        val u = uses()
        val more = all.values.filter { q -> p.none { it.id == q.id } && u.optInt(q.id) > 0 }.sortedByDescending { u.optInt(it.id) }
        return (p.map { it to true } + more.map { it to false }).take(4)
    }
    private fun togglePin(q: Q) {
        val l = pins()
        if (q.id in l) { l.remove(q.id); toast("Unpinned ${q.label}") }
        else { if (l.size >= 4) l.removeAt(l.size - 1); l.add(0, q.id); toast("Pinned ${q.label}") }
        savePins(l); rebuild(a.currentFocus?.tag as? String ?: "q:fav:0")
    }
    private fun runItem(q: Q) { used(q.id); q.run() }

    // ------------------------------------------------------------------ build

    private fun rebuild(focusTag: String) {
        build(); body.post { body.findViewWithTag<View>(focusTag)?.requestFocus() }
    }

    private fun build() {
        if (material) { buildGlass(); return }
        body.removeAllViews()
        val head = LinearLayout(c).apply { gravity = Gravity.BOTTOM }
        head.addView(text(if (material) "Quick settings" else "quick", if (material) 30f else 44f, TXT, light = !material),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(text(Clock.time(c), 16f, SUB).apply { setPadding(0, 0, dp(4), dp(6)) })
        body.addView(head, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

        player()

        // 1. favourites
        label(if (material) "Favourites · hold OK to pin" else "favourites · hold OK to pin")
        val favs = favourites()
        val fr = StayRow(c).apply { clipChildren = false; clipToPadding = false }
        for (i in 0 until 4) {
            val f = favs.getOrNull(i)
            val v = if (f == null) View(c) else tile("q:fav:$i", f.first, pinned = f.second, big = true)
            fr.addView(v, LinearLayout.LayoutParams(0, dp(92), 1f).apply { if (i < 3) rightMargin = dp(8) })
        }
        body.addView(fr, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(92)).apply { bottomMargin = dp(14) })

        // 2. volume · brightness · sleep
        val sr = StayRow(c).apply { clipChildren = false; clipToPadding = false }
        val vol = chip("q:volume", "volume", "", step = { d ->
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (d < 0) AudioManager.ADJUST_LOWER else AudioManager.ADJUST_RAISE, 0); updateVolume()
        }) { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, 0); updateVolume() }
        volValue = vol.second; volBar = vol.third
        val bri = chip("q:brightness", "brightness", "…", step = null) { shortcut("brightness") }
        briValue = bri.second
        val opts = listOf(0, 30, 60, 90, 120, -1)
        val left = SleepTimer.remainingMinutes(c)
        val cur = opts.indexOf(if (left == null && !SleepAfter.armed()) 0 else Store.prefs(c).getInt("sleep_choice", 0)).coerceAtLeast(0)
        fun name(i: Int) = when (opts[i]) { 0 -> "off"; -1 -> "after this"; else -> "${opts[i]} min" }
        lateinit var sleepVal: TextView
        val sl = chip("q:sleep", "sleep", left?.let { "$it min left" } ?: name(cur), step = null) {
            L.Builder(a).setTitle("Sleep timer")
                .setSingleChoiceItems(opts.indices.map { name(it).replaceFirstChar { ch -> ch.uppercase() } }.toTypedArray(), cur) { d, w ->
                    applySleep(opts[w]); sleepVal.text = name(w); d.dismiss()
                }.setNegativeButton("Cancel", null).show()
        }
        sleepVal = sl.second
        listOf(vol.first, bri.first, sl.first).forEachIndexed { i, v ->
            sr.addView(v, LinearLayout.LayoutParams(0, dp(if (material) 58 else 56), 1f).apply { if (i < 2) rightMargin = dp(8) })
        }
        body.addView(sr, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(16) })
        updateVolume()

        // 3. tabs + 4. grid
        tabStrip = LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL; isFocusable = true; isClickable = true; tag = "q:tabs"
            setPadding(dp(if (material) 6 else 12), dp(8), dp(6), dp(8))
        }
        tabStrip.setOnKeyListener { _, code, e ->
            if (e.action == KeyEvent.ACTION_DOWN && (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                val i = TABS.indexOf(tab) + if (code == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                if (i in TABS.indices) { tab = TABS[i]; Store.prefs(c).edit().putString(TAB, tab).apply(); paintTabs(true); fillGrid() }
                true
            } else false
        }
        tabStrip.setOnFocusChangeListener { _, f -> paintTabs(f); if (f) Store.prefs(c).edit().putString(LAST, "q:tabs").apply() }
        if (!material) MetroFrame.fill(tabStrip)
        body.addView(tabStrip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(if (material) 50 else 48)).apply { bottomMargin = dp(10) })
        paintTabs(false)
        grid = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
        body.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        fillGrid()
        body.addView(View(c), LinearLayout.LayoutParams(1, dp(10)))
    }

    private fun paintTabs(focused: Boolean) {
        tabStrip.removeAllViews()
        TABS.forEach { t ->
            val on = t == tab
            val tv = text(if (material) t.replaceFirstChar { it.uppercase() } else t, if (material) 15f else 19f,
                if (on) TXT else SUB, light = !material)
            tv.gravity = Gravity.CENTER
            if (material) {
                tv.setPadding(dp(12), dp(6), dp(12), dp(6))
                tv.background = GradientDrawable().apply {
                    cornerRadius = dp(999).toFloat()
                    if (on) setColor(if (focused) mPrimaryC else mCardHi) else setStroke(dp(1), mOutline)
                }
                tabStrip.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6) })
            } else {
                tv.setPadding(0, 0, 0, dp(4))
                if (on) tv.background = UnderlineDrawable(if (focused) Color.WHITE else accent, dp(3))
                tabStrip.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(18) })
            }
        }
        if (material) tabStrip.background = if (focused) GradientDrawable().apply { cornerRadius = dp(999).toFloat(); setStroke(dp(2), mOn) } else null
    }

    private fun fillGrid() {
        grid.removeAllViews()
        val list = items(tab)
        val cols = 4; val h = dp(84)
        list.chunked(cols).forEachIndexed { r, chunk ->
            val row = StayRow(c).apply { clipChildren = false; clipToPadding = false }
            for (i in 0 until cols) {
                val q = chunk.getOrNull(i)
                row.addView(if (q == null) View(c) else tile("q:$tab:${r * cols + i}", q, pinned = q.id in pins(), big = false),
                    LinearLayout.LayoutParams(0, h, 1f).apply { if (i < cols - 1) rightMargin = dp(8) })
            }
            grid.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h).apply { bottomMargin = dp(8) })
        }
    }


    // ------------------------------------------------------------------ glass look (non-Metro layouts)
    // Same layout as the Metro build, drawn with the earlier quick panel's pieces (Ui.focusFrame, rounded tiles,
    // grey icons, uppercase section labels, outlined pill chips with the selected one white, the white volume bar).

    private val LABEL = 0xFFF2F2F2.toInt()
    private val VALUE = 0xFF8C8C8C.toInt()
    private val HEAD = 0xFF6E6E6E.toInt()
    private var gVol: VolumeBar? = null
    private lateinit var gTabs: LinearLayout

    /** Sentence case for the glass look, keeping names as written (HDMI, Wi-Fi). */
    private fun gLabel(s: String) = s.replaceFirstChar { it.uppercase() }.replace("Hdmi", "HDMI").replace("Wi-fi", "Wi-Fi")

    private fun gSection(t: String) = body.addView(Ui.text(c, t.uppercase(), 11f, HEAD, medium = true).apply {
        letterSpacing = 0.12f; setPadding(dp(5), dp(18), 0, dp(8)) })

    private fun gTile(tag: String, q: Q, pinned: Boolean, w: Int, h: Int): View {
        val inner = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(10), dp(10), dp(9))
            layoutParams = FrameLayout.LayoutParams(w, h)
        }
        val top = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL }
        top.addView(Ui.icon(c, q.icon, 0xFFBDBDBD.toInt(), 20))
        top.addView(View(c), LinearLayout.LayoutParams(0, 1, 1f))
        if (pinned) top.addView(View(c).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Ui.PRIMARY) } }, LinearLayout.LayoutParams(dp(6), dp(6)))
        inner.addView(top)
        inner.addView(View(c), LinearLayout.LayoutParams(1, 0, 1f))
        inner.addView(Ui.text(c, gLabel(q.label), 13f, LABEL, medium = true).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
        if (!q.sub.isNullOrEmpty()) inner.addView(Ui.text(c, q.sub.replaceFirstChar { it.uppercase() }, 11f, VALUE).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(2), 0, 0) })
        return Ui.focusFrame(c, inner, 14, scale = 1.04f, innerOff = Ui.rounded(c, mCard, 14), innerOn = Ui.rounded(c, mCardHi, 14),
            id = tag, onFocus = { Store.prefs(c).edit().putString(LAST, tag).apply() }, onLong = { togglePin(q) },
            ringColor = Color.WHITE, ringDp = 2) { runItem(q) }
    }

    /** The volume · brightness · sleep row (glass look). */
    private var chipRow: View? = null

    private fun gRow(views: List<View?>, cols: Int): LinearLayout {
        val r = StayRow(c).apply { clipChildren = false; clipToPadding = false } // ◀ ▶ stay in the row
        for (i in 0 until cols) r.addView(views.getOrNull(i) ?: View(c), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        body.addView(r)
        return r
    }

    private fun cellW(cols: Int) = (dp(PANEL_W) - 2 * dp(22)) / cols - dp(10)

    /** Pill chip with a value: label left, value right. [step] (volume only) runs on ◀ ▶. */
    private fun gChip(tag: String, label: String, value: String, w: Int, step: ((Int) -> Unit)?, ok: () -> Unit): Pair<View, TextView> {
        val inner = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(12), 0)
            layoutParams = FrameLayout.LayoutParams(w, dp(50))
        }
        val top = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL }
        top.addView(Ui.text(c, label, 13f, LABEL, medium = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val v = Ui.text(c, value, 12f, VALUE).apply { maxLines = 1 }
        top.addView(v); inner.addView(top)
        if (tag == "q:volume") gVol = VolumeBar(c).also { inner.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(10)).apply { topMargin = dp(5) }) }
        // With a [step] (volume): OK turns on adjust mode, where ◀ ▶ change the value; OK, ▲ or ▼ leave it.
        // Otherwise ◀ ▶ just move along the row. Holding OK runs [ok] (mute for volume).
        var adjusting = false
        lateinit var f: FrameLayout
        fun mode(on: Boolean) {
            adjusting = on
            inner.background = if (on) Ui.pillShape(c, 0xFF3E3E46.toInt(), Ui.PRIMARY) else null
            v.setTextColor(if (on) LABEL else VALUE)
        }
        f = Ui.focusFrame(c, inner, 9999, scale = 1.05f, innerOff = Ui.pillShape(c, mCard), innerOn = Ui.pillShape(c, mCardHi),
            id = tag, onFocus = { Store.prefs(c).edit().putString(LAST, tag).apply() },
            onLong = if (step != null) ({ ok() }) else null, ringColor = Color.WHITE, ringDp = 2) {
            if (step != null) mode(!adjusting) else ok()
        }
        if (step != null) {
            f.setOnKeyListener { _, code, e ->
                if (!adjusting || e.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (code) {
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> { step(if (code == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1); true }
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> { mode(false); false }
                    else -> false
                }
            }
            f.onFocusChangeListener.let { prev -> f.setOnFocusChangeListener { vw, has -> prev?.onFocusChange(vw, has); if (!has && adjusting) mode(false) } }
        }
        return f to v
    }

    /** Tab chips: outlined; the current tab is white with dark text. Moving onto a tab shows it. */
    private fun gTabChip(t: String): View {
        val inner = LinearLayout(c).apply { gravity = Gravity.CENTER; setPadding(dp(12), 0, dp(12), 0); layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)) }
        inner.addView(Ui.text(c, t.replaceFirstChar { it.uppercase() }, 13f, LABEL, medium = true))
        val f = Ui.focusFrame(c, inner, 9999, scale = 1.06f, id = "q:tab:$t",
            onFocus = {
                Store.prefs(c).edit().putString(LAST, "q:tab:$t").apply()
                if (tab != t) { tab = t; Store.prefs(c).edit().putString(TAB, t).apply(); gFillGrid() }
            }, ringColor = Color.WHITE, ringDp = 2, onClick = null)
        // Restyled in place (rebuilding the chips while one had focus sent focus elsewhere and could switch the tab back).
        f.onFocusChangeListener.let { prev -> f.setOnFocusChangeListener { v, has -> prev?.onFocusChange(v, has); gStyleTabs() } }
        return f
    }

    private fun gStyleTabs() {
        fun shape(fill: Int, edge: Boolean) = GradientDrawable().apply { cornerRadius = 9999f; setColor(fill); if (edge) setStroke(1, 0x33FFFFFF) }
        for (i in 0 until gTabs.childCount) {
            val chip = gTabs.getChildAt(i) as? ViewGroup ?: continue
            val sel = chip.tag == "q:tab:$tab"; val foc = chip.hasFocus()
            val inner = chip.getChildAt(0) as? ViewGroup ?: continue
            inner.background = when { sel && foc -> shape(Color.WHITE, false); sel -> shape(0xFFB4B4B4.toInt(), false) // focus must stand out from "selected"
                foc -> shape(mCardHi, true); else -> shape(Color.TRANSPARENT, true) }
            (inner.getChildAt(0) as? TextView)?.setTextColor(if (sel) Color.BLACK else LABEL)
        }
    }

    private fun gFillGrid() {
        grid.removeAllViews()
        val cols = 4; val w = cellW(cols); val h = dp(84)
        items(tab).chunked(cols).forEachIndexed { r, chunk ->
            val row = StayRow(c).apply { clipChildren = false; clipToPadding = false } // ▶ on the last tile used to jump to a tab chip
            for (i in 0 until cols) row.addView(chunk.getOrNull(i)?.let { q -> gTile("q:$tab:${r * cols + i}", q, q.id in pins(), w, h) } ?: View(c),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            grid.addView(row)
        }
    }

    private fun buildGlass() {
        body.removeAllViews()
        body.setPadding(dp(22), dp(24), dp(22), dp(24))
        val head = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(5), 0, dp(5), dp(4)) }
        head.addView(Ui.text(c, "Quick panel", 22f, LABEL, medium = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(Ui.text(c, Clock.time(c), 18f, VALUE))
        body.addView(head)

        gPlayer()

        gSection("Favourites · hold OK to pin")
        val fw = cellW(4)
        gRow(favourites().mapIndexed { i, (q, pinned) -> gTile("q:fav:$i", q, pinned, fw, dp(92)) }, 4)

        gSection("Sound · light · sleep")
        val cw = cellW(3)
        val vol = gChip("q:volume", "Volume", "", cw, step = { d ->
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (d < 0) AudioManager.ADJUST_LOWER else AudioManager.ADJUST_RAISE, 0); updateVolume()
        }) { am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, 0); updateVolume() }
        volValue = vol.second
        val bri = gChip("q:brightness", "Brightness", "…", cw, step = null) { shortcut("brightness") }
        briValue = bri.second
        val opts = listOf(0, 30, 60, 90, 120, -1)
        val left = SleepTimer.remainingMinutes(c)
        val cur = opts.indexOf(if (left == null && !SleepAfter.armed()) 0 else Store.prefs(c).getInt("sleep_choice", 0)).coerceAtLeast(0)
        fun name(i: Int) = when (opts[i]) { 0 -> "Off"; -1 -> "After this"; else -> "${opts[i]} min" }
        lateinit var sv: TextView
        val sl = gChip("q:sleep", "Sleep", left?.let { "$it min left" } ?: name(cur), cw, step = null) {
            L.Builder(a).setTitle("Sleep timer")
                .setSingleChoiceItems(opts.indices.map { name(it) }.toTypedArray(), cur) { d, w -> applySleep(opts[w]); sv.text = name(w); d.dismiss() }
                .setNegativeButton("Cancel", null).show()
        }
        sv = sl.second
        chipRow = gRow(listOf(vol.first, bri.first, sl.first), 3)
        updateVolume()

        gSection("More")
        // Coming from above or below, focus lands on the current tab (the nearest chip would switch the tab).
        gTabs = object : StayRow(c) {
            override fun addFocusables(views: ArrayList<View>, direction: Int, focusableMode: Int) {
                if (findFocus() == null && (direction == View.FOCUS_UP || direction == View.FOCUS_DOWN))
                    findViewWithTag<View>("q:tab:$tab")?.let { views.add(it); return }
                super.addFocusables(views, direction, focusableMode)
            }
        }.apply { clipChildren = false; clipToPadding = false }
        TABS.forEach { gTabs.addView(gTabChip(it)) }
        gStyleTabs()
        body.addView(gTabs)
        grid = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false; setPadding(0, dp(8), 0, 0) }
        body.addView(grid)
        gFillGrid()
        body.addView(View(c), LinearLayout.LayoutParams(1, dp(10)))
    }

    /** Mini player in the earlier panel's style: title, app, round buttons (play/pause filled white). */
    private fun gPlayer() {
        val mc = runCatching { PauseCard.sessions() }.getOrDefault(emptyList()).firstOrNull {
            it.playbackState?.state in listOf(android.media.session.PlaybackState.STATE_PLAYING, android.media.session.PlaybackState.STATE_PAUSED,
                android.media.session.PlaybackState.STATE_BUFFERING)
        }
        if (mc == null && !Media.recentlyPlaying(c)) return
        val pkg = mc?.packageName ?: Media.lastApp
        val app = pkg?.let { p -> runCatching { c.packageManager.getApplicationLabel(c.packageManager.getApplicationInfo(p, 0)).toString() }.getOrNull() }
        val md = mc?.metadata
        val what = md?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() } ?: app ?: "Something"
        fun playing() = mc?.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING || (mc == null && am.isMusicActive)
        gSection("Now playing")
        body.addView(Ui.text(c, what, 15f, LABEL, medium = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(dp(5), 0, dp(5), dp(2)) })
        body.addView(Ui.text(c, listOfNotNull(app, if (playing()) "playing" else "paused").joinToString(" · "), 12f, VALUE).apply { setPadding(dp(5), 0, 0, dp(8)) })
        val tc = mc?.transportControls
        fun btn(tag: String, glyph: String, big: Boolean, run: () -> Unit): View {
            val size = if (big) 54 else 46
            val f = FrameLayout(c).apply { layoutParams = FrameLayout.LayoutParams(dp(size), dp(size)) }
            f.addView(Ui.icon(c, glyph, if (big) Color.BLACK else LABEL, if (big) 26 else 22), FrameLayout.LayoutParams(dp(if (big) 26 else 22), dp(if (big) 26 else 22), Gravity.CENTER))
            return Ui.focusFrame(c, f, 9999, scale = 1.08f, innerOff = Ui.pillShape(c, if (big) 0xFFF2F2F2.toInt() else mCard),
                innerOn = Ui.pillShape(c, if (big) Color.WHITE else mCardHi), id = tag,
                onFocus = { Store.prefs(c).edit().putString(LAST, tag).apply() }, ringColor = Color.WHITE, ringDp = 2, onClick = run)
        }
        val r = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false }
        listOf(
            btn("q:p:prev", "skip_previous", false) { if (tc != null) tc.skipToPrevious() else Media.key(c, 88) },
            btn("q:p:play", "play_pause", true) { if (tc != null) { if (playing()) tc.pause() else tc.play() } else Media.key(c, 85) },
            btn("q:p:next", "skip_next", false) { if (tc != null) tc.skipToNext() else Media.key(c, 87) },
            btn("q:p:full", "open_in_full", false) { Media.fullScreen(c); handler.postDelayed({ a.finish() }, 2500) },
            btn("q:p:close", "close", false) { a.finish(); Media.closePip(c) },
        ).forEach { r.addView(it) }
        body.addView(r)
    }

    /** Mini player at the top while something plays: title, app, and one row of buttons. */
    private fun player() {
        val mc = runCatching { PauseCard.sessions() }.getOrDefault(emptyList()).firstOrNull {
            it.playbackState?.state in listOf(android.media.session.PlaybackState.STATE_PLAYING, android.media.session.PlaybackState.STATE_PAUSED,
                android.media.session.PlaybackState.STATE_BUFFERING)
        }
        if (mc == null && !Media.recentlyPlaying(c)) return
        val pkg = mc?.packageName ?: Media.lastApp
        val app = pkg?.let { p -> runCatching { c.packageManager.getApplicationLabel(c.packageManager.getApplicationInfo(p, 0)).toString() }.getOrNull() }
        val md = mc?.metadata
        val what = md?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
            ?: md?.getString(android.media.MediaMetadata.METADATA_KEY_DISPLAY_TITLE)?.takeIf { it.isNotBlank() } ?: app ?: "something"
        fun playing() = mc?.playbackState?.state == android.media.session.PlaybackState.STATE_PLAYING || (mc == null && am.isMusicActive)
        label(if (material) "Now playing" else "now playing")
        body.addView(text(what, 20f, TXT, light = !material).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(dp(2), 0, 0, dp(2)) })
        val state = text("", 13f, SUB).apply { setPadding(dp(2), 0, 0, dp(8)) }
        fun paint() { state.text = listOfNotNull(app, if (playing()) "playing" else "paused").joinToString(" · ") }
        paint(); body.addView(state)
        val r = LinearLayout(c).apply { clipChildren = false; clipToPadding = false }
        fun btn(tag: String, icon: String, run: () -> Unit): View {
            val t = FrameLayout(c).apply { isFocusable = true; isClickable = true; this.tag = tag }
            surface(t, TILE)
            t.addView(Ui.icon(c, icon, TXT, 24), FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER))
            t.setOnFocusChangeListener { v, f -> if (f) Store.prefs(c).edit().putString(LAST, tag).apply(); focusLook(v, f, TILE) }
            t.setOnClickListener { run() }
            return t
        }
        val tc = mc?.transportControls
        val items = listOf(
            btn("q:p:prev", "skip_previous") { if (tc != null) tc.skipToPrevious() else Media.key(c, 88) },
            btn("q:p:play", "play_pause") { if (tc != null) { if (playing()) tc.pause() else tc.play() } else Media.key(c, 85); handler.postDelayed({ paint() }, 400) },
            btn("q:p:next", "skip_next") { if (tc != null) tc.skipToNext() else Media.key(c, 87) },
            btn("q:p:full", "open_in_full") { Media.fullScreen(c); handler.postDelayed({ a.finish() }, 2500) },
            btn("q:p:close", "close") { a.finish(); Media.closePip(c) },
        )
        items.forEachIndexed { i, v -> r.addView(v, LinearLayout.LayoutParams(0, dp(50), 1f).apply { if (i < items.size - 1) rightMargin = dp(6) }) }
        body.addView(r, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)).apply { bottomMargin = dp(14) })
    }

    // ------------------------------------------------------------------ pieces

    private fun text(t: String, sp: Float, color: Int, light: Boolean = false): TextView =
        if (material) TextView(c).apply {
            text = t; textSize = sp; setTextColor(color); includeFontPadding = false
            typeface = android.graphics.Typeface.create(if (sp >= 20f) "sans-serif" else "sans-serif-medium", android.graphics.Typeface.NORMAL)
        } else Metro.text(c, t, sp, color, light = light)

    private fun label(t: String) = body.addView(text(t, if (material) 12f else 14f, SUB).apply { setPadding(dp(2), dp(4), 0, dp(8)) })

    private fun surface(v: View, color: Int, radius: Int = 16) {
        if (material) v.background = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat(); setStroke(1, 0x14FFFFFF) }
        else v.setBackgroundColor(color)
    }

    /** Material focus: grows a little with a light outline. Metro focus is drawn by MetroFrame (ring / accent bar). */
    private fun focusLook(v: View, f: Boolean, base: Int, radius: Int = 16) {
        if (!material) return
        v.background = GradientDrawable().apply {
            setColor(if (f) mCardHi else base); cornerRadius = dp(radius).toFloat()
            setStroke(if (f) dp(2) else 1, if (f) mOn else 0x14FFFFFF)
        }
        v.animate().scaleX(if (f) 1.05f else 1f).scaleY(if (f) 1.05f else 1f).translationZ(if (f) dp(6).toFloat() else 0f).setDuration(120).start()
    }

    private fun tile(tag: String, q: Q, pinned: Boolean, big: Boolean): View {
        val base = TILE
        val t = FrameLayout(c).apply { isFocusable = true; isClickable = true; isLongClickable = true; this.tag = tag; clipChildren = false }
        surface(t, base)
        val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(10), dp(10), dp(10)) }
        col.addView(Ui.icon(c, q.icon, Color.WHITE, 20))
        col.addView(View(c), LinearLayout.LayoutParams(1, 0, 1f))
        col.addView(text(q.label, if (big) 14f else 13f, TXT).apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
        if (!q.sub.isNullOrEmpty()) col.addView(text(q.sub, 11f, SUB).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(3), 0, 0) })
        t.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        if (pinned) t.addView(View(c).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (material) mPrimary else accent) } },
            FrameLayout.LayoutParams(dp(7), dp(7), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(9), dp(9), 0) })
        t.setOnFocusChangeListener { v, f -> if (f) Store.prefs(c).edit().putString(LAST, tag).apply(); focusLook(v, f, base) }
        t.setOnClickListener { runItem(q) }
        t.setOnLongClickListener { togglePin(q); true }
        return t
    }

    /** A compact control: label over value (+ a bar for volume). ◀ ▶ = [step], OK = [ok]. */
    private fun chip(tag: String, label: String, value: String, step: ((Int) -> Unit)?, ok: () -> Unit): Triple<View, TextView, Track?> {
        val r = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(12), dp(6)); isFocusable = true; isClickable = true; this.tag = tag
        }
        surface(r, TILE, radius = if (material) 999 else 0)
        val top = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL }
        top.addView(text(label, 13f, TXT), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val v = text(value, 13f, if (material) mOnVar else accent).apply { maxLines = 1 }
        top.addView(v)
        r.addView(top)
        var bar: Track? = null
        if (tag == "q:volume") bar = Track(c, if (material) mPrimary else accent, if (material) mCardHi else 0xFF3A3A40.toInt()).also {
            r.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(6)).apply { topMargin = dp(6) })
        }
        r.setOnFocusChangeListener { vw, f ->
            if (!material) v.setTextColor(if (f) Color.WHITE else accent)
            if (f) Store.prefs(c).edit().putString(LAST, tag).apply()
            focusLook(vw, f, TILE, radius = 999)
        }
        // Same rule as the glass look: with a [step], OK toggles adjust mode (◀ ▶ change), hold OK runs [ok].
        var adjusting = false
        if (step != null) {
            r.setOnClickListener { adjusting = !adjusting; v.setTextColor(if (adjusting) Color.WHITE else accent) }
            r.setOnLongClickListener { ok(); true }
            r.setOnKeyListener { _, code, e ->
                if (!adjusting || e.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (code) {
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> { step(if (code == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1); true }
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> { adjusting = false; false }
                    else -> false
                }
            }
        } else r.setOnClickListener { ok() }
        if (!material) MetroFrame.fill(r)
        return Triple(r, v, bar)
    }

    // ------------------------------------------------------------------ values

    private fun updateVolume() {
        val v = am.getStreamVolume(AudioManager.STREAM_MUSIC); val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val muted = am.isStreamMute(AudioManager.STREAM_MUSIC)
        volValue?.text = if (muted) "muted" else "${v * 100 / max}"
        volBar?.set(if (muted) 0f else v.toFloat() / max)
        gVol?.set(if (muted) 0f else v.toFloat() / max)
    }

    /** Live brightness, read the way Picture check does — only when ADB is already on (never turns it on). */
    private fun readPicture() {
        Discover.io.execute {
            val q = if (LocalAdb.portOpen()) runCatching { PictureSettings.quick() }.getOrNull() else null
            handler.post { briValue?.text = q?.second?.let { "$it/10" } ?: "open" }
        }
    }

    private fun applySleep(m: Int) {
        val p = Store.prefs(c).edit()
        when (m) {
            0 -> { SleepTimer.cancel(c); SleepAfter.cancel(); p.putInt("sleep_choice", 0).apply(); toast("Sleep timer off") }
            -1 -> { val (ok, msg) = SleepAfter.arm(c); if (ok) p.putInt("sleep_choice", -1).apply(); toast(if (ok) "Sleeping after $msg" else msg) }
            else -> { SleepTimer.set(c, m); p.putInt("sleep_choice", m).apply(); toast("Sleeping in $m minutes") }
        }
    }

    private fun soundOutput(): String = runCatching {
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
        when {
            outs.any { it == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP } -> "bluetooth"
            outs.any { it == android.media.AudioDeviceInfo.TYPE_HDMI_ARC || it == 29 } -> "ARC"
            else -> "speaker"
        }
    }.getOrDefault("speaker")

    /** 3D mode: read the current one, then Off / Top-bottom / Side-by-side. */
    private fun pick3d() = Thread {
        val cur = ThreeD.read(c) ?: ThreeD.last
        handler.post {
            if (closing) return@post
            L.Builder(a).setTitle("3D")
                .setSingleChoiceItems(ThreeD.NAMES.toTypedArray(), cur) { d, w ->
                    d.dismiss()
                    Thread { val err = ThreeD.set(c, w); handler.post { toast(err ?: "3D: ${ThreeD.NAMES[w]}"); if (err == null) a.finish() } }.start()
                }
                .setNegativeButton("Cancel", null).show()
        }
    }.start()

    private fun toast(m: String) = L.toast(a.applicationContext, m, Toast.LENGTH_SHORT).show()

    /**
     * XGIMI pop-ups: the panel steps aside (so the picture behind is seen as it is) and comes back on the same tile when
     * the pop-up closes. Anything else (HDMI, a page, an app) opens over whatever was playing, so the panel closes first.
     */
    private fun shortcut(id: String) {
        val s = Shortcuts.find(c, id) ?: run { toast("Not available"); return }
        if (s.isPopup(c)) {
            popup = true
            s.launch(a.applicationContext)?.let { popup = false; toast("${s.label}: $it"); return }
            // If XGIMI's window never takes the remote, close as before so the pop-up can be used.
            handler.postDelayed({ if (popup && a.hasWindowFocus()) { popup = false; a.finish(); a.overridePendingTransition(0, 0) } }, 1500)
            return
        }
        a.finish(); a.overridePendingTransition(0, 0)
        handler.postDelayed({ s.launch(a.applicationContext)?.let { L.toast(a.applicationContext, "${s.label}: $it", Toast.LENGTH_LONG).show() } }, 120)
    }

    /** An XGIMI pop-up opened from the panel is (or was) on screen. */
    private var popup = false
    private var aside = false

    /** From the activity: the panel's window lost or got back the remote. */
    fun windowFocus(has: Boolean) {
        if (closing) return
        if (!has && popup) {
            aside = true
            panel.animate().cancel(); scrim.animate().cancel()
            panel.animate().alpha(0f).setDuration(120).start(); scrim.animate().alpha(0f).setDuration(120).start()
        } else if (has && aside) {
            aside = false; popup = false
            panel.animate().alpha(1f).setDuration(160).start(); scrim.animate().alpha(1f).setDuration(160).start()
            // Values may have changed in the pop-up (Bluetooth on/off, sound output, brightness).
            val keep = a.currentFocus?.tag as? String ?: Store.prefs(c).getString(LAST, "q:fav:0")
            rebuild(keep ?: "q:fav:0"); readPicture()
        }
    }

    /** Thin progress bar (volume). */
    class Track(c: Context, private val on: Int, private val off: Int) : View(c) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG); private var f = 0f
        fun set(v: Float) { f = v.coerceIn(0f, 1f); invalidate() }
        override fun onDraw(cv: Canvas) {
            val r = height / 2f
            p.color = off; cv.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, p)
            p.color = on; cv.drawRoundRect(0f, 0f, width * f, height.toFloat(), r, r, p)
        }
    }

    /** Metro tab underline. */
    private class UnderlineDrawable(private val color: Int, private val h: Int) : android.graphics.drawable.Drawable() {
        private val p = Paint().apply { this.color = this@UnderlineDrawable.color }
        override fun draw(cv: Canvas) { cv.drawRect(0f, (bounds.bottom - h).toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat(), p) }
        override fun setAlpha(a: Int) {}
        override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
        @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
    }

    companion object {
        private const val LAST = "quick2_last"
        private const val TAB = "quick2_tab"
        private const val PINS = "quick2_pins"
        private const val USES = "quick2_uses"
        private val DEFAULT_PINS = listOf("bluetooth", "settings_en", "hdmi1", "sound_output")
    }
}
