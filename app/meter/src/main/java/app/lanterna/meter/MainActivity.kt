package app.lanterna.meter

import android.Manifest
import android.animation.ObjectAnimator
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import java.util.concurrent.CountDownLatch

/**
 * Lanterna Meter, landscape: the camera with its aim marker on the left, tests and results on the right.
 * Point the phone at the middle of the projected picture from your seat; Lanterna shows each measurement step and
 * the phone reads it with fixed, bracketed exposures.
 */
class MainActivity : Activity(), Tests.Host {
    private lateinit var cam: Cam
    private lateinit var link: Link
    private lateinit var tests: Tests
    private lateinit var tex: TextureView
    private lateinit var camBox: FrameLayout
    private lateinit var liveValue: TextView
    private lateinit var liveUnit: TextView
    private lateinit var chip: TextView
    private lateinit var panel: LinearLayout
    private var camError: String? = null
    @Volatile private var running = false
    @Volatile private var stop = false
    @Volatile private var gate: CountDownLatch? = null
    private var current = ""
    private var pairing = false
    private val prefs by lazy { getSharedPreferences("meter", Context.MODE_PRIVATE) }

    // running-state views (rebuilt with the panel)
    private var stepText: TextView? = null
    private var bar: ProgressBar? = null
    private var countText: TextView? = null
    private var askBtn: TextView? = null
    // last result
    private var result: Result? = null
    private class Result(val title: String, val metrics: List<Pair<String, String>>, val text: String, val chart: Chart.Data?)
    private var details = false

    override val stopped get() = stop
    override val cal get() = prefs.getFloat("cal", 1f).toDouble()

    companion object {
        const val BG = 0xFF0B0B0C.toInt(); const val CARD = 0xFF161618.toInt(); const val CARD2 = 0xFF1E1E21.toInt()
        const val TEXT = 0xFFECECEC.toInt(); const val DIM = 0xFF9B9B9F.toInt(); const val FAINT = 0xFF6A6A70.toInt()
        const val PAPER = 0xFFF1E4D2.toInt(); const val OK = 0xFF66D38A.toInt()
        val TESTS = listOf(
            Triple("brightness", "Brightness, contrast & room light", "White, black and the room alone · about 40 s"),
            Triple("gamma", "SDR gamma", "11 grey steps against 2.2 and 2.4 · about 40 s"),
            Triple("hdr", "HDR10 vs Dolby Vision", "Both tone curves, 34 steps · about 3 min"),
            Triple("dv", "Dolby Vision quick check", "8 steps · run after each gain change to compare"),
            Triple("iris", "Dolby Vision iris test", "Does Dolby make up for the iris? · about 1 min"),
            Triple("dble", "Dynamic black (DBLE) on vs off", "What it does to blacks and shadows · about 2 min"),
        )
    }

    private fun dp(v: Number) = (v.toFloat() * resources.displayMetrics.density).toInt()
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private fun text(s: CharSequence, size: Float, color: Int = TEXT, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); if (bold) typeface = medium; setLineSpacing(0f, 1.18f)
    }
    private fun rounded(color: Int, r: Number = 18, stroke: Int = 0) = GradientDrawable().apply {
        cornerRadius = dp(r).toFloat(); setColor(color); if (stroke != 0) setStroke(dp(1), stroke)
    }
    private fun ripple(r: Number = 18) = android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, rounded(Color.WHITE, r))
    private fun pill(s: String, primary: Boolean, onClick: () -> Unit) = text(s, 15f, if (primary) Color.BLACK else TEXT, bold = true).apply {
        gravity = Gravity.CENTER; setPadding(dp(18), dp(13), dp(18), dp(13))
        background = rounded(if (primary) PAPER else CARD2, 26, if (primary) 0 else 0x22FFFFFF)
        isClickable = true; foreground = ripple(26); setOnClickListener { onClick() }
    }
    private fun LinearLayout.add(v: View, top: Number = 10, w: Int = ViewGroup.LayoutParams.MATCH_PARENT) =
        addView(v, LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(top) })

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = BG; window.navigationBarColor = BG
        cam = Cam(this); link = Link(this); tests = Tests(cam, link, this)
        camError = runCatching { cam.pick() }.getOrElse { it.message }

        // Left: the camera, as large as fits, 4:3.
        tex = TextureView(this).apply { addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> transform() } }
        liveValue = text("", 40f, Color.WHITE, bold = true).apply { setShadowLayer(12f, 0f, 0f, 0xAA000000.toInt()); includeFontPadding = false }
        liveUnit = text("", 13f, 0xDDFFFFFF.toInt()).apply { setShadowLayer(8f, 0f, 0f, 0xAA000000.toInt()) }
        chip = text("", 12.5f, TEXT, bold = true).apply {
            setPadding(dp(12), dp(6), dp(14), dp(6)); background = rounded(0xB3000000.toInt(), 14)
            setOnClickListener { settings() }
        }
        val live = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(liveValue); addView(liveUnit) }
        camBox = object : FrameLayout(this) {
            override fun onMeasure(w: Int, h: Int) {
                val mw = MeasureSpec.getSize(w); val mh = MeasureSpec.getSize(h)
                val width = minOf(mw, mh * 4 / 3); val height = width * 3 / 4
                super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
            }
        }.apply {
            background = rounded(0xFF111113.toInt(), 22); clipToOutline = true
            addView(tex)
            addView(Aim(this@MainActivity, cam.box))
            addView(chip, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(14), dp(14), 0, 0) })
            addView(live, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(18), 0, 0, dp(14)) })
        }
        val left = FrameLayout(this).apply { setPadding(dp(16), dp(16), dp(8), dp(16)); addView(camBox, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER)) }

        // Right: tests, progress, results.
        panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(20), dp(22), dp(28)) }
        val scroll = ScrollView(this).apply { addView(panel); isVerticalScrollBarEnabled = false }

        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setBackgroundColor(BG)
            addView(left, LinearLayout.LayoutParams(0, -1, 1.15f))
            addView(scroll, LinearLayout.LayoutParams(0, -1, 1f))
        })
        // Full screen (after setContentView: the window has no decor before it).
        window.insetsController?.apply { hide(WindowInsets.Type.systemBars()); systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE }
        render()
    }

    // ------------------------------------------------------------ panel

    private fun render() {
        panel.removeAllViews()
        stepText = null; bar = null; countText = null; askBtn = null
        chip.text = if (link.paired) "●  ${link.host}" else "●  Not connected"
        chip.setTextColor(if (link.paired) OK else 0xFFFF8A80.toInt())

        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(text("Lanterna Meter", 24f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(text("⋯", 22f, DIM).apply { setPadding(dp(12), 0, dp(4), 0); setOnClickListener { settings() } })
        panel.add(head, 0)

        when {
            camError != null -> panel.add(card(text(camError!!, 15f, TEXT)), 16)
            !link.paired -> pairCard()
            running -> runCard()
            else -> {
                result?.let { resultCard(it) }
                aimCard()
                panel.add(text("TESTS", 12f, FAINT, bold = true).apply { letterSpacing = 0.12f }, 22)
                TESTS.forEach { (id, name, sub) -> panel.add(tile(name, sub) { start(id, name) }, 8) }
                panel.add(text("Readings in nits are approximate (about ±30 %); comparisons between readings are much more exact. " +
                    "Camera ${cam.id}: ${cam.summary}.", 12f, FAINT), 18)
            }
        }
    }

    private fun card(vararg vs: View) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL; background = rounded(CARD, 20, 0x14FFFFFF); setPadding(dp(18), dp(16), dp(18), dp(18))
        vs.forEachIndexed { i, v -> add(v, if (i == 0) 0 else 10) }
    }

    private fun tile(name: String, sub: String, onClick: () -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        background = rounded(CARD, 18, 0x14FFFFFF); setPadding(dp(18), dp(14), dp(14), dp(14))
        isClickable = true; foreground = ripple(); setOnClickListener { onClick() }
        val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text(name, 16f, TEXT, bold = true))
        col.addView(text(sub, 13f, DIM).apply { setPadding(0, dp(2), 0, 0) })
        addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        addView(text("›", 24f, FAINT).apply { setPadding(dp(10), 0, dp(2), 0) })
    }

    private fun aimCard() {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val t = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        t.addView(text("Aim first", 16f, TEXT, bold = true))
        t.addView(text("Sit where you watch, room dark. Put the marker inside the white box and rest the phone so it can't move.", 13f, DIM)
            .apply { setPadding(0, dp(3), dp(12), 0) })
        row.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(pill("Show box", primary = true) { start("aim", "Aim") })
        panel.add(card(row), 16)
    }

    private fun pairCard() {
        val host = EditText(this).apply {
            setText(link.host); setTextColor(TEXT); textSize = 16f; isSingleLine = true; inputType = InputType.TYPE_TEXT_VARIATION_URI
            background = rounded(CARD2, 14); setPadding(dp(14), dp(12), dp(14), dp(12))
            visibility = if (pairing) View.GONE else View.VISIBLE
        }
        val code = EditText(this).apply {
            hint = "6-digit code"; setHintTextColor(FAINT); setTextColor(TEXT); textSize = 22f; letterSpacing = 0.2f; isSingleLine = true
            inputType = InputType.TYPE_CLASS_NUMBER; background = rounded(CARD2, 14); setPadding(dp(14), dp(10), dp(14), dp(10))
            visibility = if (pairing) View.VISIBLE else View.GONE
        }
        val msg = text(if (pairing) "Type the code shown on the projector." else
            "Same Wi-Fi as the projector. Keep the address, or type the projector's IP (Lanterna → Settings → Phone remote).", 13.5f, DIM)
        lateinit var go: TextView
        go = pill(if (pairing) "Pair" else "Show a code on the projector", primary = true) {
            go.isEnabled = false
            if (!pairing) {
                link.host = host.text.toString().ifBlank { "lanterna.local" }
                Thread {
                    val e = runCatching { link.pairStart() }.exceptionOrNull()
                    runOnUiThread { if (e != null) { msg.text = e.message; go.isEnabled = true } else { pairing = true; render() } }
                }.start()
            } else {
                val c = code.text.toString().trim()
                Thread {
                    val e = runCatching { link.pair(c) }.exceptionOrNull()
                    runOnUiThread { if (e != null) { msg.text = e.message; go.isEnabled = true } else { pairing = false; render() } }
                }.start()
            }
        }
        panel.add(card(text("Connect to Lanterna", 17f, TEXT, bold = true), msg, host, code, go), 16)
        if (pairing) code.requestFocus()
    }

    private fun runCard() {
        val title = text(current, 18f, TEXT, bold = true)
        stepText = text("Starting…", 14.5f, PAPER)
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000; progress = 0; progressTintList = ColorStateList.valueOf(PAPER); progressBackgroundTintList = ColorStateList.valueOf(0xFF2A2A2E.toInt())
            if (current == "Aim") visibility = View.GONE
        }
        countText = text("", 12.5f, FAINT)
        askBtn = pill("Continue", primary = true) { gate?.countDown() }.apply { visibility = View.GONE }
        val stopBtn = pill(if (current == "Aim") "Done" else "Stop", primary = false) { stop = true; gate?.countDown(); stepText?.text = "Stopping…" }
        panel.add(card(title, stepText!!, bar!!, countText!!, askBtn!!, stopBtn), 16)
        if (current != "Aim") panel.add(text("Keep the phone still. The projector shows each step by itself.", 12.5f, FAINT), 12)
    }

    private fun resultCard(r: Result) {
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(text(r.title, 18f, TEXT, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(text("✕", 16f, FAINT).apply { setPadding(dp(12), dp(4), dp(2), dp(4)); setOnClickListener { result = null; render() } })
        val views = mutableListOf<View>(head)
        if (r.metrics.isNotEmpty()) {
            val grid = GridLayout(this).apply { columnCount = 2 }
            r.metrics.forEach { (v, l) ->
                val cell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(6), dp(10), dp(6)) }
                cell.addView(text(v, 26f, PAPER, bold = true).apply { includeFontPadding = false })
                cell.addView(text(l, 12.5f, DIM))
                grid.addView(cell, GridLayout.LayoutParams(GridLayout.spec(GridLayout.UNDEFINED), GridLayout.spec(GridLayout.UNDEFINED, 1f)).apply { width = 0 })
            }
            views.add(grid)
        }
        r.chart?.let { views.add(Chart(this).apply { data = it }) }
        // The first paragraph is the summary; the rest folds away.
        val paras = r.text.trim().split("\n\n")
        views.add(text(if (details) r.text.trim() else paras.first(), 13.5f, 0xFFD2D2D6.toInt()).apply { setTextIsSelectable(true) })
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        if (paras.size > 1) actions.addView(pill(if (details) "Less" else "Details", false) { details = !details; render() },
            LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(8) })
        actions.addView(pill("Copy", false) {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Lanterna Meter",
                r.title + "\n\n" + r.metrics.joinToString("\n") { "${it.first} ${it.second}" } + "\n\n" + r.text))
            toast("Copied")
        }, LinearLayout.LayoutParams(0, -2, 1f))
        views.add(actions)
        panel.add(card(*views.toTypedArray()), 16)
    }

    private fun settings() {
        val f = EditText(this).apply { setText("%.2f".format(cal)); inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert).setTitle("Brightness correction")
            .setMessage("Multiplies every nits reading. Leave at 1.00 unless you've compared this phone with a real light meter.")
            .setView(FrameLayout(this).apply { setPadding(dp(20), 0, dp(20), 0); addView(f) })
            .setPositiveButton("Save") { _, _ -> f.text.toString().replace(',', '.').toFloatOrNull()?.takeIf { it in 0.1f..10f }?.let { prefs.edit().putFloat("cal", it).apply() }; render() }
            .setNeutralButton("More…") { _, _ -> more() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun more() {
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setItems(arrayOf("Learn the camera's curve again", "Forget the projector")) { _, w ->
                if (w == 0) { cam.forgetCurve(); start("learn", "Learning the camera") } else { link.forget(); pairing = false; render() }
            }.show()
    }

    // ------------------------------------------------------------ tests

    private fun start(id: String, name: String) {
        if (running) return
        if (!cam.ready) { toast("The camera isn't ready yet"); return }
        running = true; stop = false; current = name; details = false
        render()
        Thread {
            val err = runCatching {
                if (id != "aim" && !cam.learned) { current = "Learning the camera"; runOnUiThread { render() }; tests.learnCamera(); current = name; runOnUiThread { render() } }
                when (id) {
                    "aim" -> { tests.aim(); if (!stop) { val l = CountDownLatch(1); gate = l; l.await() } }  // stays until Done
                    "brightness" -> tests.brightness(); "gamma" -> tests.gamma(); "hdr" -> tests.hdr()
                    "dv" -> tests.dvQuick(); "iris" -> tests.iris(); "dble" -> tests.dble()
                }
            }.exceptionOrNull()
            if (err != null && err !is Tests.Stopped) log("error in $name: $err")
            runOnUiThread {
                running = false; liveValue.text = ""; liveUnit.text = ""
                if (err != null && err !is Tests.Stopped) toast(err.message ?: err.toString())
                if (err is Link.Failed && err.needsPairing) pairing = false
                render()
            }
        }.start()
    }

    private fun toast(s: String) = android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_LONG).show()

    override fun status(s: String) = runOnUiThread { stepText?.text = s }
    override fun progress(done: Int, total: Int) = runOnUiThread {
        bar?.let { ObjectAnimator.ofInt(it, "progress", it.progress, done * 1000 / total.coerceAtLeast(1)).apply { duration = 400; interpolator = DecelerateInterpolator() }.start() }
        countText?.text = if (done >= total) "Finishing…" else "Step ${done + 1} of $total"
    }
    override fun live(nits: Double) = runOnUiThread { liveValue.text = Tests.fmt(nits); liveUnit.text = "nits · measuring" }
    override fun log(s: String) {
        runCatching { java.io.File(getExternalFilesDir(null), "meter.log").appendText("${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())} $s\n") }
    }
    override fun report(title: String, metrics: List<Pair<String, String>>, text: String, chart: Chart.Data?) {
        log("== $title ==\n${metrics.joinToString("\n") { "${it.first} ${it.second}" }}\n$text")
        runOnUiThread { result = Result(title, metrics, text, chart) }
    }
    override fun ask(prompt: String, button: String): Boolean {
        val l = CountDownLatch(1); gate = l
        runOnUiThread { stepText?.text = prompt; askBtn?.text = button; askBtn?.visibility = View.VISIBLE }
        l.await()
        runOnUiThread { askBtn?.visibility = View.GONE }
        return !stop
    }

    // ------------------------------------------------------------ camera

    override fun onResume() {
        super.onResume()
        if (camError != null) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1); return
        }
        if (tex.isAvailable) openCam(tex.surfaceTexture!!)
        else tex.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) = openCam(st)
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = transform()
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    private fun openCam(st: SurfaceTexture) {
        if (cam.ready) return
        transform()
        cam.open(st) { e -> runOnUiThread { if (e != null) toast(e) } }
    }

    /** Camera image upright in landscape (the camera delivers it in the sensor's orientation). */
    private fun transform() {
        val w = tex.width.toFloat(); val h = tex.height.toFloat(); if (w == 0f || h == 0f) return
        val rot = display?.rotation ?: Surface.ROTATION_90
        val m = Matrix()
        val view = RectF(0f, 0f, w, h)
        val ps = cam.previewSize
        val buf = RectF(0f, 0f, ps.height.toFloat(), ps.width.toFloat())
        val cx = view.centerX(); val cy = view.centerY()
        if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
            buf.offset(cx - buf.centerX(), cy - buf.centerY())
            m.setRectToRect(view, buf, Matrix.ScaleToFit.FILL)
            val s = maxOf(h / ps.height, w / ps.width)
            m.postScale(s, s, cx, cy)
            m.postRotate(90f * (rot - 2), cx, cy)
        } else if (rot == Surface.ROTATION_180) m.postRotate(180f, cx, cy)
        tex.setTransform(m)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        if (res.firstOrNull() == PackageManager.PERMISSION_GRANTED) onResume()
        else { camError = "Lanterna Meter needs the camera to measure the picture."; render() }
    }

    override fun onPause() {
        // Leaving the app stops a running test (the camera is released).
        if (running) { stop = true; gate?.countDown() }
        cam.close()
        super.onPause()
    }

    override fun onDestroy() { cam.quit(); super.onDestroy() }

    /** The aim marker: corner brackets around the measured square, with a centre dot. */
    private class Aim(c: Context, private val share: Double) : View(c) {
        private val d = c.resources.displayMetrics.density
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3 * d; strokeCap = Paint.Cap.ROUND; color = PAPER }
        private val shade = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 6 * d; strokeCap = Paint.Cap.ROUND; color = 0x66000000 }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = PAPER }
        override fun onDraw(cv: Canvas) {
            val s = (maxOf(width, height) * share / 2).toFloat()
            val cx = width / 2f; val cy = height / 2f; val k = s * 0.45f
            for (paint in listOf(shade, p)) for ((sx, sy) in listOf(-1 to -1, 1 to -1, -1 to 1, 1 to 1)) {
                val x = cx + sx * s; val y = cy + sy * s
                cv.drawLine(x, y, x - sx * k, y, paint); cv.drawLine(x, y, x, y - sy * k, paint)
            }
            cv.drawCircle(cx, cy, 2.5f * d, dot)
        }
    }
}
