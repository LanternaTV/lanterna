package app.lanterna

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.EditText

/**
 * Dolby Vision setup (Picture check → Dolby Vision setup). Dolby tone-maps for the brightness it expects from the
 * screen size and gain entered in XGIMI's Dolby Vision settings. This works out the values that match the real
 * picture — the wall or screen's reflectivity × the light the iris lets through × the laser level — and walks
 * through checking them on the Dolby Vision test pattern. Nothing is changed here: the values are entered in
 * XGIMI's menu (Picture mode → Dolby Vision settings).
 *
 * Assumptions, stated in the guide: the laser level scales light linearly (level 10 = full), and Dolby doesn't
 * know about the iris — the guide's iris test (pattern 20, 100-nit field) checks that and the answer is kept.
 */
class DolbyGuideActivity : Page() {
    private val h = Handler(Looper.getMainLooper())
    private var laser: Int? = null; private var iris: Int? = null; private var dvSize: Int? = null; private var dvGain: Int? = null
    private var loaded = false

    companion object {
        const val W = "dv_screen_w"; const val H = "dv_screen_h"; const val SURFACE = "dv_surface_gain"; const val IRIS_AWARE = "dv_iris_aware"
        /** XGIMI's screen size choices (inches). */
        val SIZES = listOf(88) + (90..180 step 10)
        val SURFACES = listOf(10 to "White matte screen or white wall", 8 to "Off-white, cream or light grey wall", 0 to "A screen with a rated gain (enter it)")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = applicationContext
        Thread {
            Tech.allow(app)
            val run: (String) -> String = { cmd -> runCatching {
                val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start(); val t = p.inputStream.bufferedReader().readText(); p.waitFor(); t
            }.getOrDefault("") }
            val old = PictureSettings.shell
            PictureSettings.shell = run
            val v = runCatching { PictureSettings.dolby() }.getOrNull()
            PictureSettings.shell = old
            h.post { v?.let { laser = it[0]; iris = it[1]; dvSize = it[2]; dvGain = it[3] }; loaded = true; if (!isFinishing) refresh() }
        }.start()
    }

    private fun p() = Store.prefs(this)
    private fun f1(tenths: Int) = "%.1f".format(java.util.Locale.US, tenths / 10.0)

    override fun build() {
        title("Dolby Vision setup")
        note("Dolby tone-maps for the brightness it expects from the screen size and gain in XGIMI's Dolby Vision settings. " +
            "If they don't match your real picture, Dolby Vision looks dull or flat. This works out the right values; you enter them in XGIMI's menu.")
        if (!loaded) { note("Reading the projector…"); return }
        val now = listOfNotNull(dvSize?.let { "screen $it\"" }, dvGain?.let { "gain ${f1(it)}" }, laser?.let { "laser $it" },
            iris?.let { "iris f/${f1(it)}" }).joinToString("  ·  ")
        if (now.isNotEmpty()) note("Now: $now")

        // 1. Screen size
        heading("1 · SCREEN SIZE")
        val w = p().getFloat(W, 0f); val hh = p().getFloat(H, 0f)
        val diag = if (w > 0 && hh > 0) Math.sqrt((w * w + hh * hh).toDouble()) else 0.0
        val pick = if (diag > 0) SIZES.minByOrNull { Math.abs(it - diag) }!! else null
        note(if (diag > 0) "Picture ${fmt(w)} × ${fmt(hh)} in, diagonal ${diag.toInt()}\" → choose $pick\"" else "Measure the lit picture (not the wall), width and height in inches.")
        button(if (w > 0 && hh > 0) "Change picture size…" else "Enter picture size…") { askSize() }

        // 2. Surface
        heading("2 · WHAT YOU PROJECT ONTO")
        val sg = p().getInt(SURFACE, 0)
        note(SURFACES.firstOrNull { it.first == sg && sg != 0 }?.let { "${it.second} · gain ${f1(it.first)}" }
            ?: if (sg > 0) "Screen gain ${f1(sg)}" else "Not chosen yet")
        // "● " marks your current answer (the same mark as elsewhere in Lanterna).
        val custom = sg > 0 && SURFACES.none { it.first == sg && it.first != 0 }
        row(*SURFACES.map { (g, name) -> ((if ((g != 0 && g == sg) || (g == 0 && custom)) "● " else "") + name) to { if (g == 0) ask("Screen's rated gain (e.g. 1.1)", SURFACE) else { p().edit().putInt(SURFACE, g).apply(); refresh() } } }.toTypedArray())

        // 3. Iris
        heading("3 · DOES DOLBY KNOW ABOUT THE IRIS?")
        val aware = p().getString(IRIS_AWARE, "unknown")!!
        note("Open the Dolby Vision test pattern, then switch the iris between f/2.0 and f/4.0 and watch the 100-nit grey field. " +
            "If it clearly gets darker, Dolby doesn't know; if it stays about as bright, it does.")
        button("Open the Dolby Vision test pattern") { PatternsActivity.open(this, "20-dolby-vision-test") }
        row((if (aware == "no") "● " else "") + "It gets darker" to { p().edit().putString(IRIS_AWARE, "no").apply(); refresh() },
            (if (aware == "yes") "● " else "") + "It stays as bright" to { p().edit().putString(IRIS_AWARE, "yes").apply(); refresh() })
        note(when (aware) { "yes" -> "Answer: Dolby accounts for the iris."; "no" -> "Answer: Dolby doesn't know about the iris."; else -> "Not tested yet: the result assumes it doesn't." })

        // Result
        heading("SET IN XGIMI · PICTURE MODE → DOLBY VISION SETTINGS")
        if (pick == null || sg <= 0) { note("Fill in steps 1 and 2 first."); return }
        val irisShare = if (aware == "yes") 100 else PictureSettings.irisShare(iris)
        val laserShare = ((laser ?: 10).coerceIn(1, 10)) * 10
        val gain = (sg * irisShare / 100.0 * laserShare / 100.0).let { Math.round(it).toInt() }.coerceAtLeast(5)
        body.addView(Ui.text(this, "Screen size $pick\"   ·   Screen gain ${f1(gain)}", 26f, Ui.TEXT, medium = true).apply { setPadding(0, dp(10), 0, dp(4)) })
        note("Gain: ${f1(sg)} surface × $irisShare% light through the iris" + (if (aware == "yes") " (Dolby handles the iris)" else " (f/${f1(iris ?: 20)})") +
            " × $laserShare% laser (level ${laser ?: 10}) = ${f1(gain)}. If XGIMI doesn't offer it, pick the nearest.")
        if (dvSize == pick && dvGain == gain) note("✓ That's what's set now.")
        button("Open XGIMI picture settings") {
            val s = Shortcuts.find(this, "picture_adjust")
            (if (s == null) "Not available on this projector" else s.launch(this))?.let { toast(it) }
        }

        // 4. Check
        heading("4 · CHECK ON THE DOLBY VISION TEST PATTERN")
        note("• The 100-nit field should look like a clear mid grey, not murky.")
        note("• Shadows: in a dark room the 0.5 and 1 nit steps should just show. If not, raise Lightness in the Dolby Vision picture settings a step.")
        note("• Highlights: the ramp should keep a smooth gradient before it turns white. If the whole picture still looks dull, lower the gain one step; " +
            "if highlights look washed out and the ramp turns white very early, raise it one step.")
        note("• Mode: Dolby Vision Soft for a dark room (Dolby's reference), Bright for a lit room.")
        note("Compare with the HDR10 test (the pattern before it): HDR10 uses XGIMI's own tone mapping, usually punchier and less accurate.")
    }

    private fun fmt(v: Float) = if (v == v.toInt().toFloat()) v.toInt().toString() else "%.1f".format(java.util.Locale.US, v)

    private fun number(hint: String, value: Float, last: Boolean) = EditText(this).apply {
        setSingleLine(); inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        this.hint = hint; if (value > 0) setText(fmt(value))
        imeOptions = if (last) android.view.inputmethod.EditorInfo.IME_ACTION_DONE else android.view.inputmethod.EditorInfo.IME_ACTION_NEXT
    }
    private fun num(e: EditText) = e.text.toString().replace(',', '.').toFloatOrNull()?.takeIf { it > 0 }

    /** The keyboard's Done key saves straight away (it used to need ▼ ▶ OK after closing the keyboard). */
    private fun saveOnDone(last: EditText, d: android.app.AlertDialog) = last.setOnEditorActionListener { _, a, _ ->
        if (a == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) { d.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.performClick(); true } else false
    }

    /** Width and height in one dialog (two dialogs in a row before). */
    private fun askSize() {
        val wIn = number("Width (inches)", p().getFloat(W, 0f), last = false)
        val hIn = number("Height (inches)", p().getFloat(H, 0f), last = true)
        val box = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0); addView(wIn); addView(hIn) }
        val d = L.Builder(this).setTitle("Lit picture size (inches)").setView(box).setPositiveButton("Save", null).setNegativeButton("Cancel", null).show()
        d.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val w = num(wIn); val h = num(hIn)
            if (w == null || h == null) { toast("Enter both numbers, e.g. 100 and 56"); return@setOnClickListener }
            p().edit().putFloat(W, w).putFloat(H, h).apply(); d.dismiss(); refresh()
        }
        saveOnDone(hIn, d)
    }

    private fun ask(t: String, key: String) {
        val input = number("", if (key == SURFACE) p().getInt(SURFACE, 0) / 10f else p().getFloat(key, 0f), last = true)
        val d = L.Builder(this).setTitle(t).setView(input).setPositiveButton("Save", null).setNegativeButton("Cancel", null).show()
        d.getButton(android.app.AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val v = num(input) ?: run { toast("Enter a number, e.g. 1.1"); return@setOnClickListener }
            if (key == SURFACE) p().edit().putInt(SURFACE, Math.round(v * 10)).apply() else p().edit().putFloat(key, v).apply()
            d.dismiss(); refresh()
        }
        saveOnDone(input, d)
    }
}
