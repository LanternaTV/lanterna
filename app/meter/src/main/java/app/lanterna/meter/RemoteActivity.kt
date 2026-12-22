package app.lanterna.meter

import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.hypot

/**
 * The phone remote as an app: a touchpad (swipe to move, tap for OK) or a D-pad, the
 * remote's buttons, the phone's volume keys, typing into the projector's text boxes and voice. Talks to Lanterna's
 * phone-remote server (the same one the web page uses). Presses go out one at a time in order, on their own thread,
 * with a haptic tick the moment you press, so it feels immediate.
 */
class RemoteActivity : Activity() {
    companion object {
        const val BG = 0xFF0B0B0C.toInt(); const val CARD = 0xFF161618.toInt(); const val CARD2 = 0xFF202024.toInt()
        const val PAPER = 0xFFF1E4D2.toInt(); const val DIM = 0xFF8E8E96.toInt(); const val OK = 0xFF66D38A.toInt(); const val BAD = 0xFFFF6B5E.toInt()
        private const val VOICE = 7
    }

    private lateinit var link: Link
    private val haptics by lazy { Haptics(this) { window?.decorView } }
    private val ui = Handler(Looper.getMainLooper())
    private val keys = Executors.newSingleThreadExecutor()   // presses, in order
    private val poll = Executors.newSingleThreadExecutor()   // status, never in the way of presses
    private val queued = AtomicInteger()
    private val prefs by lazy { getSharedPreferences("remote", MODE_PRIVATE) }
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    private lateinit var dot: View
    private lateinit var statusText: TextView
    private lateinit var nowCard: LinearLayout
    private lateinit var nowApp: TextView
    private lateinit var nowTitle: TextView
    private lateinit var typeBar: LinearLayout
    private lateinit var typeHint: TextView
    private lateinit var field: EditText
    private lateinit var padBox: FrameLayout
    private var typing = false
    private var settingText = false
    private var lastOkAt = 0L
    /** Something is playing or paused on the projector (from the status poll): sideways holds seek. */
    private var playingNow = false

    private fun dp(v: Number) = (v.toFloat() * resources.displayMetrics.density).toInt()
    private fun rounded(color: Int, r: Int, stroke: Int = 0) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(r).toFloat(); if (stroke != 0) setStroke(dp(1), stroke)
    }
    private fun text(s: String, size: Float, color: Int = PAPER, bold: Boolean = false) = TextView(this).apply {
        this.text = s; textSize = size; setTextColor(color); if (bold) typeface = medium
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        link = Link(this)
        poll.execute { link.warm() }   // look the projector's address up now, not on the first press
        if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 9)
        window.statusBarColor = BG; window.navigationBarColor = BG
        // Cover screen: portrait only. Fold's inner screen (or a tablet): any way round, with the extra panel.
        if (!wide) requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        render()
    }

    /** The Fold's inner screen (or any tablet-sized window): remote on the left, the Lanterna panel on the right. */
    private val wide get() = resources.configuration.smallestScreenWidthDp >= 600

    private fun render() {
        if (!link.paired) { setContentView(pairView()); return }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(BG); setPadding(dp(18), dp(10), dp(18), dp(18)) }

        // ---- top bar: name, connection, menu
        root.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(text("Lanterna", 19f, bold = true))
            dot = View(this@RemoteActivity).apply { background = rounded(DIM, 4) }
            addView(dot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { leftMargin = dp(12); rightMargin = dp(6) })
            statusText = text("", 13f, DIM).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
            addView(statusText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(iconButton(if (mode == "click") "pad" else "dpad", 40, 0x00000000, DIM) { mode = if (mode == "click") "swipe" else "click"; haptics.swap(); render() })
            addView(iconButton("dots", 40, 0x00000000, DIM) { menu(it) })
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)))

        // ---- now playing (only while something plays)
        nowCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
            if (wide) { background = rounded(CARD, 16); setPadding(dp(16), dp(10), dp(16), dp(12)) } else setPadding(dp(2), dp(6), dp(2), 0)
            nowApp = text("", 12f, DIM); addView(nowApp)
            nowTitle = text("", 15f, bold = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }; addView(nowTitle)
        }
        // A fixed slot, so the pad below never moves when this appears or goes.
        if (!wide) root.addView(FrameLayout(this).apply { addView(nowCard) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(50)))

        // ---- typing (opens by itself when the projector's text box is focused)
        typeBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = rounded(0xFF1E1E22.toInt(), 16, 0x33F1E4D2); setPadding(dp(14), dp(10), dp(10), dp(10)); visibility = View.GONE; elevation = dp(6).toFloat()
            typeHint = text("Typing on the projector", 12f, DIM); addView(typeHint)
            addView(LinearLayout(this@RemoteActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                field = EditText(this@RemoteActivity).apply {
                    setTextColor(PAPER); setHintTextColor(0x66F1E4D2); textSize = 17f; background = null; setSingleLine()
                    inputType = InputType.TYPE_CLASS_TEXT
                    imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    setOnEditorActionListener { _, a, _ -> if (a == EditorInfo.IME_ACTION_GO) { flushText(); send("enter"); true } else false }
                    addTextChangedListener(object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                        override fun afterTextChanged(s: Editable?) { if (!settingText) { ui.removeCallbacks(textTask); ui.postDelayed(textTask, 180) } }
                    })
                }
                addView(field, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(pill("Go", primary = true) { flushText(); send("enter") })
                addView(pill("Done") { closeTyping() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6) })
            })
        }


        // ---- clickpad or swipe surface
        padBox = FrameLayout(this)
        // The typing bar floats over the top of the pad instead of pushing it down.
        root.addView(FrameLayout(this).apply {
            addView(padBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            if (!wide) addView(typeBar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(6); bottomMargin = dp(18) })
        showPad()

        // ---- below the pad (Back and Home live in the pad's own corners, next to the thumb)
        root.addView(row(
            iconButton("play", 58, down = "playpause"),
            iconButton("mic", 64, PAPER, BG) { listen() },
            iconButton("keyboard", 58) { openTyping(null) },
        ))
        root.addView(row(
            seekButton("rew"), seekButton("ff"), ghost("quick", "quick"),
            rocker(),
        ), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
        if (!wide) { setContentView(root); return }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; setBackgroundColor(BG)
            addView(root, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            addView(View(this@RemoteActivity).apply { setBackgroundColor(0x14FFFFFF) }, LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT).apply { topMargin = dp(24); bottomMargin = dp(24) })
            addView(sidePanel(), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.15f))
        })
    }

    // ------------------------------------------------------------ inner screen: the Lanterna panel

    private fun section(title: String) = text(title.uppercase(), 11f, DIM).apply { letterSpacing = 0.1f; setPadding(0, dp(18), 0, dp(8)) }

    private fun chip(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label; textSize = 14f; setTextColor(PAPER); gravity = Gravity.CENTER
        background = rounded(CARD2, 18, 0x10FFFFFF); setPadding(dp(14), dp(9), dp(14), dp(9))
        setOnClickListener { haptics.button(); onClick() }
    }

    private fun flow(vararg v: View) = Flow(this).apply { v.forEach { addView(it) } }

    private lateinit var recentBox: Flow

    private fun sidePanel(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(14), dp(22), dp(24)) }
        // What's playing, bigger, with its own transport.
        nowTitle.textSize = 20f; nowTitle.maxLines = 2
        col.addView(nowCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(46) })
        col.addView(typeBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })

        // Ask Lanterna: anything the voice button understands, typed.
        col.addView(section("Ask Lanterna"))
        val ask = EditText(this).apply {
            hint = "open Nuvio · play Dune · HDMI 1 · sleep in 30 minutes"; setHintTextColor(0x55F1E4D2); setTextColor(PAPER); textSize = 16f
            background = rounded(CARD, 16, 0x14FFFFFF); setPadding(dp(16), dp(12), dp(16), dp(12)); setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT; imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        }
        fun go() { val t = ask.text.toString().trim(); if (t.isNotEmpty()) { command(t); ask.setText("") } }
        ask.setOnEditorActionListener { _, a, _ -> if (a == EditorInfo.IME_ACTION_SEND) { go(); true } else false }
        col.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ask, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(pill("Send", primary = true) { go() }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) })
        })

        // Volume as a slider ("volume 35"), not twenty presses.
        col.addView(section("Volume"))
        val volLabel = text("", 13f, DIM)
        col.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(Icon(this@RemoteActivity, "voldown", DIM), LinearLayout.LayoutParams(dp(22), dp(22)))
            addView(android.widget.SeekBar(this@RemoteActivity).apply {
                max = 100; progress = prefs.getInt("vol", 30)
                progressTintList = android.content.res.ColorStateList.valueOf(PAPER); thumbTintList = progressTintList
                setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: android.widget.SeekBar, v: Int, user: Boolean) { if (user) volLabel.text = "$v" }
                    override fun onStartTrackingTouch(sb: android.widget.SeekBar) {}
                    override fun onStopTrackingTouch(sb: android.widget.SeekBar) { prefs.edit().putInt("vol", sb.progress).apply(); command("volume ${sb.progress}", remember = false) }
                })
            }, LinearLayout.LayoutParams(0, dp(40), 1f))
            addView(volLabel, LinearLayout.LayoutParams(dp(34), ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(iconButton("mute", 40, CARD, DIM) { send("mute") })
        })

        col.addView(section("Open"))
        col.addView(flow(*apps().map { a -> chip(a) { command("open $a") }.apply { setOnLongClickListener { removeApp(a); true } } }.toTypedArray(),
            chip("+ App") { ask.setText("open "); ask.setSelection(ask.text.length); ask.requestFocus()
                getSystemService(InputMethodManager::class.java).showSoftInput(ask, 0) }))

        col.addView(section("Inputs"))
        col.addView(flow(chip("HDMI 1") { command("HDMI one") }, chip("HDMI 2") { command("HDMI two") }, chip("Screen mirroring") { command("screen mirroring") }))

        col.addView(section("Picture and sound"))
        col.addView(flow(chip("Picture mode") { send("picture") }, chip("Brightness") { send("brightness") }, chip("Iris") { send("iris") },
            chip("Sound output") { command("sound output") }, chip("Sound mode") { command("sound mode") }, chip("Menu") { send("menu") }))

        col.addView(section("Sleep"))
        col.addView(flow(chip("In 30 min") { command("sleep in 30 minutes") }, chip("In 1 hour") { command("sleep in 60 minutes") },
            chip("After this episode") { command("sleep after this episode") }, chip("Cancel") { command("cancel sleep timer") }))

        col.addView(section("Recent"))
        recentBox = Flow(this); col.addView(recentBox); showRecent()

        return android.widget.ScrollView(this).apply { isVerticalScrollBarEnabled = false; addView(col) }
    }

    /** Sends a typed or tapped command to Lanterna (the same words the voice button understands). */
    private fun command(t: String, remember: Boolean = true) {
        status("“$t”", true)
        if (remember) {
            val r = (listOf(t) + recent().filter { !it.equals(t, true) }).take(10)
            prefs.edit().putString("recent", r.joinToString("\n")).apply(); if (wide) showRecent()
            if (t.startsWith("open ", true)) addApp(t.substring(5).trim())
        }
        keys.execute {
            val r = runCatching { link.voice(t) }
            ui.post { r.fold({ o -> o.optString("error").ifEmpty { null }?.let { status(it, false) } ?: run { online(); status(o.optString("did", "“$t”"), true) } }, { failed(it) }) }
        }
    }

    private fun recent() = prefs.getString("recent", "")!!.split("\n").filter { it.isNotBlank() }
    private fun showRecent() {
        if (!::recentBox.isInitialized) return
        recentBox.removeAllViews()
        val r = recent()
        if (r.isEmpty()) recentBox.addView(text("Commands you send show up here.", 13f, DIM))
        r.forEach { t -> recentBox.addView(chip(t) { command(t) }) }
    }

    private fun apps() = prefs.getString("apps", "YouTube\nNuvio\nArtemis")!!.split("\n").filter { it.isNotBlank() }
    private fun addApp(a: String) {
        if (a.isBlank() || apps().any { it.equals(a, true) }) return
        prefs.edit().putString("apps", (apps() + a.replaceFirstChar { it.uppercase() }).take(12).joinToString("\n")).apply()
        if (wide) render()
    }
    private fun removeApp(a: String) { prefs.edit().putString("apps", apps().filter { it != a }.joinToString("\n")).apply(); status("Removed $a (send “open …” to add it back)", true); render() }

    /** Buttons spread evenly; a wider one (the volume rocker) gets a slot in proportion to its width. */
    private fun row(vararg v: View) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL
        v.forEach { b -> addView(FrameLayout(this@RemoteActivity).apply { addView(b, FrameLayout.LayoutParams(b.layoutParams.width, b.layoutParams.height, Gravity.CENTER)) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, maxOf(1f, b.layoutParams.width / dp(60).toFloat()))) }
    }

    /** Round button. [down]: a remote key, sent the instant the finger lifts (no click delay); else [onClick]. */
    private fun iconButton(kind: String, size: Int, bg: Int = CARD2, fg: Int = PAPER, down: String? = null, onClick: ((View) -> Unit)? = null): FrameLayout = FrameLayout(this).apply {
        background = rounded(bg, size / 2); layoutParams = ViewGroup.LayoutParams(dp(size), dp(size))
        addView(Icon(this@RemoteActivity, kind, fg), FrameLayout.LayoutParams(dp(size * 0.4), dp(size * 0.4), Gravity.CENTER))
        onClick?.let { f -> setOnClickListener { if (kind != "mic") haptics.button(); f(it) } }
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(60).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                    if (e.actionMasked == MotionEvent.ACTION_UP && e.x in 0f..v.width.toFloat() && e.y in 0f..v.height.toFloat()) down?.let { press(v, it) }
                }
            }
            down != null   // key buttons handle everything on touch down
        }
    }

    /**
     * Repeats a key while held, starting slow and speeding up (≈3 presses a second to ≈20 over about two seconds),
     * for seeking through a film or running down a long list. [boost] (0–1) makes it faster still.
     */
    private inner class Ramp(private val host: View, private val key: () -> String?) : Runnable {
        private var gap = 320.0
        var boost = 0f
        fun start(firstDelay: Long = 380) { gap = 320.0; host.removeCallbacks(this); host.postDelayed(this, firstDelay) }
        fun stop() = host.removeCallbacks(this)
        override fun run() {
            val k = key() ?: return
            press(host, k, repeat = true)
            gap = maxOf(45.0, gap * 0.82)
            host.postDelayed(this, (gap * (1 - 0.6 * boost.coerceIn(0f, 1f))).toLong().coerceAtLeast(30))
        }
    }

    /** Rewind / fast-forward: one press on touch, and holding speeds up the longer you hold. */
    private fun seekButton(k: String) = iconButton(k, 44, 0x00000000, 0xB3F1E4D2.toInt()).apply {
        val ramp = Ramp(this) { k }
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { v.animate().scaleX(0.9f).scaleY(0.9f).setDuration(60).start(); press(v, k); ramp.start() }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { ramp.stop(); v.animate().scaleX(1f).scaleY(1f).setDuration(120).start() }
            }
            true
        }
    }

    /** Volume: acts on touch and repeats while held (like the remote's volume key). */
    private fun vol(k: String) = iconButton(k, 44, 0x00000000, 0xB3F1E4D2.toInt()).apply {
        var held = 0
        val rep = object : Runnable { override fun run() {
            held++
            press(this@apply, k, repeat = true); postDelayed(this, 140)
        } }
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { held = 0; v.animate().scaleX(0.9f).scaleY(0.9f).setDuration(60).start(); press(v, k); v.postDelayed(rep, 420) }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.removeCallbacks(rep); v.animate().scaleX(1f).scaleY(1f).setDuration(120).start() }
            }
            true
        }
    }

    /** Volume as one rocker, like a remote's: − and + side by side in one pill. */
    private fun rocker() = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL; background = rounded(CARD2, 22)
        layoutParams = ViewGroup.LayoutParams(dp(90), dp(44))
        addView(vol("voldown"), LinearLayout.LayoutParams(dp(45), dp(44)))
        addView(View(this@RemoteActivity).apply { setBackgroundColor(0x22FFFFFF) }, LinearLayout.LayoutParams(dp(1), dp(20)))
        addView(vol("volup"), LinearLayout.LayoutParams(dp(44), dp(44)))
    }

    /** Small borderless button for the second row. */
    private fun ghost(kind: String, down: String? = null, onClick: ((View) -> Unit)? = null) = iconButton(kind, 44, 0x00000000, 0xB3F1E4D2.toInt(), down, onClick)

    private fun pill(label: String, primary: Boolean = false, onClick: () -> Unit) = TextView(this).apply {
        text = label; textSize = 14f; typeface = medium; gravity = Gravity.CENTER
        setTextColor(if (primary) BG else PAPER); background = rounded(if (primary) PAPER else CARD2, 18)
        setPadding(dp(16), dp(9), dp(16), dp(9)); setOnClickListener { onClick() }
    }

    // ------------------------------------------------------------ pads

    /** "click" (a ring of four arrows round OK) or "swipe" (one calm surface). */
    private var mode: String
        get() = prefs.getString("mode", "click")!!
        set(v) { prefs.edit().putString("mode", v).apply() }

    private fun showPad() {
        padBox.removeAllViews()
        padBox.addView(if (mode == "click") ClickPad(this) else SwipePad(this))
        // Back and Home in the pad's bottom corners: one short thumb move from the arrows / the swipe area.
        val inset = dp(if (mode == "click") 2 else 12)
        padBox.addView(iconButton("back", 56, CARD2, down = "back"), FrameLayout.LayoutParams(dp(56), dp(56), Gravity.BOTTOM or Gravity.START).apply { leftMargin = inset; bottomMargin = inset })
        padBox.addView(iconButton("home", 56, CARD2, down = "home"), FrameLayout.LayoutParams(dp(56), dp(56), Gravity.BOTTOM or Gravity.END).apply { rightMargin = inset; bottomMargin = inset })
    }

    private val DIRS = setOf("up", "down", "left", "right")

    /** Sends a key with its own feel ([repeat]: a held key repeating, lighter). */
    @Suppress("UNUSED_PARAMETER")
    private fun press(v: View, k: String, repeat: Boolean = false) { haptics.forKey(k, repeat); send(k, haptic = false) }

    /**
     * A round clickpad like a real remote: the ring's four quarters are the arrows, the middle is OK. Fires on touch
     * down; holding an arrow repeats after a short pause, like a remote's key.
     */
    private inner class ClickPad(c: Context) : View(c) {
        private var lit: String? = null
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF19191C.toInt() }
        private val hi = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2A2A2F.toInt() }
        private val mid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF242428.toInt() }
        private val midHi = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF34343A.toInt() }
        private val chev = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(2.5).toFloat(); strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        private val okText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99F1E4D2.toInt(); textAlign = Paint.Align.CENTER; textSize = dp(15).toFloat(); typeface = medium }
        private val ramp = Ramp(this) { lit?.takeIf { it in DIRS } }   // holding an arrow speeds up (seeking, long lists)
        private fun geo(): Triple<Float, Float, Float> { val r = minOf(width, height) / 2f - dp(6); return Triple(width / 2f, height / 2f, r) }

        override fun onDraw(cv: Canvas) {
            val (cx, cy, r) = geo()
            cv.drawCircle(cx, cy, r, ring)
            lit?.takeIf { it in DIRS }?.let { k ->
                val start = when (k) { "right" -> -45f; "down" -> 45f; "left" -> 135f; else -> 225f }
                cv.drawArc(RectF(cx - r, cy - r, cx + r, cy + r), start, 90f, true, hi)
            }
            cv.drawCircle(cx, cy, r * 0.46f, if (lit == "ok") midHi else mid)
            cv.drawText("OK", cx, cy + dp(5), okText)
            for (k in listOf("up", "right", "down", "left")) {
                chev.color = if (lit == k) PAPER else 0x80F1E4D2.toInt()
                cv.save(); cv.rotate(when (k) { "up" -> 0f; "right" -> 90f; "down" -> 180f; else -> 270f }, cx, cy)
                val y = cy - r * 0.76f; val w = dp(9).toFloat()
                val p = Path(); p.moveTo(cx - w, y + w * 0.55f); p.lineTo(cx, y - w * 0.45f); p.lineTo(cx + w, y + w * 0.55f); cv.drawPath(p, chev)
                cv.restore()
            }
        }

        private fun zone(x: Float, y: Float): String? {
            val (cx, cy, r) = geo(); val dx = x - cx; val dy = y - cy; val d = hypot(dx, dy)
            if (d > r * 1.08f) return null
            if (d < r * 0.46f) return "ok"
            return if (abs(dx) > abs(dy)) (if (dx > 0) "right" else "left") else (if (dy > 0) "down" else "up")
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                // Arrows act the moment they're touched (and repeat when held, like a remote); OK acts on release.
                MotionEvent.ACTION_DOWN -> { val k = zone(e.x, e.y) ?: return false; lit = k; invalidate(); if (k in DIRS) { press(this, k); ramp.start() } else haptics.pressIn() }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    ramp.stop()
                    if (e.actionMasked == MotionEvent.ACTION_UP && lit == "ok" && zone(e.x, e.y) == "ok") press(this, "ok")
                    lit = null; invalidate()
                }
            }
            return true
        }
    }

    /**
     * One large surface: a swipe is one step, sent the instant the finger has travelled far enough (not when it
     * lifts). A long drag adds a step per finger-length. A tap is OK. Nothing repeats on its own.
     */
    private inner class SwipePad(c: Context) : View(c) {
        private val first = dp(28).toFloat(); private val next = dp(64).toFloat()
        private var sx = 0f; private var sy = 0f; private var ox = 0f; private var oy = 0f; private var downAt = 0L; private var steps = 0
        private var fx = -1f; private var fy = -1f; private var down = false
        private var two = false; private var twoY = 0f; private var twoSteps = 0; private var twoAt = 0L
        private var longDone = false
        private var notched = false   // the halfway notch for the next step has been felt
        // While something plays: swipe sideways and keep the finger down to keep seeking, speeding up over time and
        // the further the finger is from where it started. Back toward the start (or lifting) stops it.
        private var scrubDir: String? = null
        private val scrub = Ramp(this) { scrubDir?.also { show(it) } }
        private val longPress = Runnable { if (down && steps == 0 && !two && hypot(fx - sx, fy - sy) < dp(14)) { longDone = true; show("back"); haptics.longPress(); send("back", haptic = false) } }
        private fun avgY(e: MotionEvent) = (0 until e.pointerCount).map { e.getY(it) }.average().toFloat()
        private var flashDir: String? = null; private var flash = 0f; private var anim: ValueAnimator? = null
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF18181B.toInt() }
        private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x1FF1E4D2 }
        private val ringP = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(1).toFloat(); color = 0x40F1E4D2 }
        private val chev = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(3).toFloat(); strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        private val hint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66F1E4D2; textSize = dp(13).toFloat(); textAlign = Paint.Align.CENTER }

        override fun onDraw(cv: Canvas) {
            val r = dp(26).toFloat()
            cv.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), r, r, bg)
            if (!down) { cv.drawCircle(width / 2f, height / 2f, dp(23).toFloat(), ringP); cv.drawText("Swipe to move, tap for OK", width / 2f, height / 2f + dp(52), hint)
                cv.drawText("Hold for Back  ·  two fingers slide for volume", width / 2f, height / 2f + dp(74), hint) }
            else cv.drawCircle(fx, fy, dp(40).toFloat(), dot)
            val d = flashDir
            if (d != null && flash > 0f) {
                chev.color = Color.argb((flash * 220).toInt(), 0xF1, 0xE4, 0xD2)
                val cx = width / 2f; val cy = height / 2f; val a = dp(24).toFloat()
                if (d == "ok") cv.drawCircle(cx, cy, a * (1.25f - 0.25f * flash), chev)
                else { cv.save(); cv.rotate(when (d) { "up" -> 0f; "right" -> 90f; "down" -> 180f; else -> 270f }, cx, cy)   // "back" shows as ‹
                    val o = (1 - flash) * a; val p = Path(); p.moveTo(cx - a, cy + a * 0.3f - o); p.lineTo(cx, cy - a * 0.7f - o); p.lineTo(cx + a, cy + a * 0.3f - o); cv.drawPath(p, chev); cv.restore() }
            }
        }

        private fun show(d: String) { flashDir = d; anim?.cancel(); anim = ValueAnimator.ofFloat(1f, 0f).apply { duration = 220; addUpdateListener { flash = it.animatedValue as Float; invalidate() }; start() } }
        private fun step(d: String) { steps++; show(d); press(this, d) }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            // Two fingers: a tap is Back, sliding up or down changes the volume (a step per ~48 dp).
            if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN && e.pointerCount == 2) { removeCallbacks(longPress); two = true; twoY = avgY(e); twoSteps = 0; twoAt = SystemClock.uptimeMillis(); return true }
            if (two) {
                when (e.actionMasked) {
                    MotionEvent.ACTION_MOVE -> if (e.pointerCount >= 2) { val dy = avgY(e) - twoY
                        if (abs(dy) >= dp(48)) { val up = dy < 0; twoSteps++; twoY = avgY(e); show(if (up) "up" else "down"); press(this, if (up) "volup" else "voldown") } }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (e.actionMasked == MotionEvent.ACTION_UP && twoSteps == 0 && SystemClock.uptimeMillis() - twoAt < 450) { show("back"); press(this, "back") }
                        two = false; down = false; invalidate()
                    }
                }
                return true
            }
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { down = true; longDone = false; sx = e.x; sy = e.y; ox = e.x; oy = e.y; fx = e.x; fy = e.y; steps = 0; downAt = SystemClock.uptimeMillis(); postDelayed(longPress, 550); invalidate() }
                MotionEvent.ACTION_MOVE -> {
                    fx = e.x; fy = e.y
                    val dx = e.x - ox; val dy = e.y - oy; val need = if (steps == 0) first else next
                    val sd = scrubDir
                    if (sd != null) {
                        val off = e.x - sx
                        if ((sd == "right" && off < first) || (sd == "left" && off > -first)) { scrubDir = null; scrub.stop() }
                        else { scrub.boost = ((abs(off) - first) / dp(200)).coerceIn(0f, 1f); invalidate(); return true }
                    }
                    if (steps > 0 && !notched && maxOf(abs(dx), abs(dy)) >= need / 2) { notched = true; haptics.detent() }
                    if (abs(dx) >= need || abs(dy) >= need) {
                        notched = false
                        val horiz = abs(dx) > abs(dy)
                        val d = if (horiz) (if (dx > 0) "right" else "left") else (if (dy > 0) "down" else "up")
                        step(d)
                        ox = e.x; oy = e.y
                        if (horiz && playingNow && scrubDir == null) { scrubDir = d; scrub.boost = 0f; scrub.start(350) }
                    }
                    invalidate()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    down = false; removeCallbacks(longPress); scrubDir = null; scrub.stop()
                    if (e.actionMasked == MotionEvent.ACTION_UP && !longDone && steps == 0 && hypot(e.x - sx, e.y - sy) < dp(14) && SystemClock.uptimeMillis() - downAt < 500) { show("ok"); press(this, "ok") }
                    invalidate()
                }
            }
            return true
        }
    }

    // ------------------------------------------------------------ sending

    /** Sends a button. Moves are dropped when several are already waiting (a slow network shouldn't make it run on). */
    private fun send(k: String, haptic: Boolean = true) {
        if (haptic) haptics.forKey(k)
        val isMove = k in setOf("up", "down", "left", "right")
        if (isMove && queued.get() > 4) return
        queued.incrementAndGet()
        val t0 = SystemClock.uptimeMillis()
        keys.execute {
            val t1 = SystemClock.uptimeMillis()
            val r = runCatching { when (k) { "enter" -> link.enter(); else -> link.key(k) } }
            queued.decrementAndGet()
            timing(k, t1 - t0, SystemClock.uptimeMillis() - t1)
            ui.post { r.fold({ err -> if (err == null) online() else { haptics.error(); status(err, false) } }, { haptics.error(); failed(it) }) }
        }
    }

    /** Per-press timing in remote.log (waited in the queue, then the round trip), to find lag. */
    private fun timing(k: String, waited: Long, rtt: Long) = runCatching {
        java.io.File(getExternalFilesDir(null), "remote.log").appendText(
            java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.ENGLISH).format(java.util.Date()) + " $k queue=${waited}ms rtt=${rtt}ms\n")
    }

    private fun online() { lastOkAt = SystemClock.uptimeMillis(); dot.background = rounded(OK, 4); if (statusText.currentTextColor == BAD) statusText.text = "" }
    private fun status(s: String, good: Boolean) { statusText.text = s; statusText.setTextColor(if (good) DIM else BAD) }
    private fun failed(t: Throwable) {
        dot.background = rounded(BAD, 4); status(t.message ?: "Not reachable", false)
        if (t is Link.Failed && t.needsPairing) render()
    }

    // ------------------------------------------------------------ typing

    private val textTask = Runnable { flushText() }
    private fun flushText() {
        ui.removeCallbacks(textTask)
        if (!typing) return
        val t = field.text.toString()
        keys.execute { val t0 = SystemClock.uptimeMillis(); val r = runCatching { link.text(t) }; timing("text(${t.length}) " + (r.exceptionOrNull()?.message ?: r.getOrNull() ?: "ok"), 0, SystemClock.uptimeMillis() - t0); ui.post { r.exceptionOrNull()?.let { failed(it) } ?: r.getOrNull()?.let { status(it, false) } } }
    }

    private fun openTyping(value: String?) {
        typing = true; typeBar.visibility = View.VISIBLE
        settingText = true; field.setText(value ?: ""); field.setSelection(field.text.length); settingText = false
        val start = value ?: ""; keys.execute { link.textReset(start) }
        field.requestFocus()
        getSystemService(InputMethodManager::class.java).showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun closeTyping() {
        typing = false; typeBar.visibility = View.GONE
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(field.windowToken, 0)
    }

    // ------------------------------------------------------------ status: text box focused, what's playing

    private var wasText = false
    private val pollTask = object : Runnable { override fun run() {
        poll.execute {
            val r = runCatching { link.state() }
            ui.post {
                r.onFailure { if (SystemClock.uptimeMillis() - lastOkAt > 5000) failed(it) }
                r.onSuccess { s ->
                    online()
                    val p = s.optJSONObject("playing")
                    playingNow = p != null
                    if (p != null) {
                        nowCard.visibility = View.VISIBLE
                        nowApp.text = (if (p.optBoolean("playing")) "Playing in " else "Paused in ") + p.optString("app")
                        nowTitle.text = listOf(p.optString("title"), p.optString("sub")).filter { it.isNotBlank() }.joinToString(" · ")
                    } else nowCard.visibility = View.GONE
                    val isText = s.optBoolean("text")
                    if (isText && !wasText && !typing) { haptics.attention(); openTyping(s.optString("value")); typeHint.text = s.optString("hint").ifBlank { "Typing on the projector" } }
                    if (!isText && wasText && typing && field.text.isEmpty()) closeTyping()
                    wasText = isText
                }
            }
        }
        ui.postDelayed(this, 1500)
    } }

    override fun onResume() { super.onResume(); if (link.paired) ui.post(pollTask) }
    override fun onPause() { super.onPause(); ui.removeCallbacks(pollTask) }
    // Controls in the notification shade and on the lock screen while the app is in the background.
    override fun onStart() { super.onStart(); Controls.hide(this) }
    override fun onStop() { super.onStop(); if (link.paired) Controls.show(this, if (::nowTitle.isInitialized && nowCard.visibility == View.VISIBLE) nowTitle.text.toString() else null) }

    // ------------------------------------------------------------ phone keys, voice, menu

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (link.paired && (e.keyCode == KeyEvent.KEYCODE_VOLUME_UP || e.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (e.action == KeyEvent.ACTION_DOWN) send(if (e.keyCode == KeyEvent.KEYCODE_VOLUME_UP) "volup" else "voldown", haptic = false)
            return true   // the phone's own volume stays as it is
        }
        return super.dispatchKeyEvent(e)
    }

    private fun listen() {
        haptics.listen()
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Say a command or what to search")
        runCatching { startActivityForResult(i, VOICE) }.onFailure { status("No speech recognition on this phone", false) }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req != VOICE || res != RESULT_OK) return
        val said = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull() ?: return
        status("“$said”", true)
        keys.execute {
            val r = runCatching { link.voice(said) }
            ui.post { r.fold({ o -> o.optString("error").ifEmpty { null }?.let { status(it, false) } ?: run { haptics.done(); status(o.optString("did", "“$said”"), true) } }, { haptics.error(); failed(it) }) }
        }
    }

    private fun menu(anchor: View) = PopupMenu(this, anchor).apply {
        menu.add(0, 1, 0, "Camera meter (calibrate the picture)")
        menu.add(0, 2, 1, if (mode == "click") "Use the swipe surface" else "Use the clickpad")
        menu.add(0, 4, 2, "Mute / unmute")
        menu.add(0, 3, 3, "Forget this projector")
        setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> startActivity(Intent(this@RemoteActivity, MainActivity::class.java))
                2 -> { mode = if (mode == "click") "swipe" else "click"; haptics.swap(); render() }
                3 -> { link.forget(); render() }
                4 -> send("mute")
            }
            true
        }
        show()
    }

    // ------------------------------------------------------------ pairing

    private fun pairView(): View {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(BG); setPadding(dp(24), dp(48), dp(24), dp(24)) }
        col.addView(text("Lanterna", 26f, bold = true))
        col.addView(text("Connect to your projector. Phone and projector need the same Wi-Fi.", 15f, DIM).apply { setPadding(0, dp(8), 0, dp(24)) })
        val host = EditText(this).apply {
            setText(link.host); setTextColor(PAPER); textSize = 16f; background = rounded(CARD2, 14); setPadding(dp(14), dp(12), dp(14), dp(12)); setSingleLine()
        }
        col.addView(text("Projector", 12f, DIM)); col.addView(host, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6); bottomMargin = dp(16) })
        val msg = text("", 14f, DIM).apply { setPadding(0, dp(12), 0, 0) }
        val code = EditText(this).apply {
            hint = "6-digit code"; setHintTextColor(0x66F1E4D2); setTextColor(PAPER); textSize = 22f; inputType = InputType.TYPE_CLASS_NUMBER
            background = rounded(CARD2, 14); setPadding(dp(14), dp(10), dp(14), dp(10)); visibility = View.GONE; letterSpacing = 0.2f
        }
        val pair = pill("Pair", primary = true) {
            val c = code.text.toString().trim()
            Thread { val e = runCatching { link.pair(c) }.exceptionOrNull(); ui.post { if (e == null) render() else msg.text = e.message } }.start()
        }.apply { visibility = View.GONE }
        col.addView(pill("Show a code on the projector", primary = true) {
            link.host = host.text.toString(); msg.text = "Asking Lanterna…"
            Thread { val e = runCatching { link.pairStart() }.exceptionOrNull()
                ui.post { if (e == null) { msg.text = "Type the code the projector shows."; code.visibility = View.VISIBLE; pair.visibility = View.VISIBLE; code.requestFocus() } else msg.text = e.message } }.start()
        })
        col.addView(code, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })
        col.addView(pair, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
        col.addView(msg)
        return col
    }
}
