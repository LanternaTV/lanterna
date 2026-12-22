package app.lanterna

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

/**
 * Test patterns (quick panel → Picture → Test patterns, or from Picture check), played as video so they reach the
 * panel through the projector's 4K video path pixel for pixel (Android's own screens are only drawn at 1920 × 1080 here).
 *  - Lanterna's own 4K patterns (assets/patterns, made by scripts/patterns/make-patterns.swift): alignment, focus,
 *    pixel detail, sharpness, overscan.
 *  - Any videos copied to Android/data/app.lanterna/files/patterns/ (e.g. the AVS HD 709 calibration set), in folder order.
 * Nothing in XGIMI's settings is touched. ◀ ▶ change pattern, OK hides/shows the caption, Back closes.
 */
class PatternsActivity : Activity() {
    data class Pattern(val name: String, val tip: String, val asset: String? = null, val file: File? = null, val group: String = "Lanterna 4K")

    companion object {
        const val EXTRA = "pattern"
        private val OWN = listOf(
            Triple("01-alignment", "Alignment grid",
                "Remove keystone first, then move or turn the projector (and use Tilt shift) until the white border sits on your screen's edges, " +
                    "the squares look square and the circles round."),
            Triple("02-focus", "Focus",
                "Look at the smallest text and the 1-px line groups in the centre and corners from your seat. Run Auto-correct (or adjust focus) until the " +
                    "centre is crisp; corners slightly softer than the centre is normal."),
            Triple("03-pixel-detail", "Pixel detail (4K)",
                "1-pixel lines and checkerboards at full 3840 × 2160. They should look like an even fine texture. Wavy bands (moiré) mean digital keystone " +
                    "or zoom is resampling the picture."),
            Triple("04-sharpness", "Sharpness",
                "Look beside the black and white lines on grey: bright or dark outlines (halos) mean Sharpness is too high. Lower it until they just disappear."),
            Triple("05-overscan", "Overscan",
                "You should see the 0% frame on all four sides. If it's cut off, the picture is zoomed or cropped somewhere (digital zoom, keystone or the screen)."),
            // Screen and colour tests: good for comparing screen samples side by side (hold them up in the picture).
            Triple("06-white", "Full white",
                "Brightness evenness and colour across the whole screen: look for a brighter centre (hot spot), darker corners or a colour tint. " +
                    "Hold screen samples up side by side to compare."),
            Triple("07-black", "Full black",
                "The projector's black on your screen. In a dark room, compare how grey the black looks on each screen sample, and how much room light lifts it."),
            Triple("08-grey-50", "50% grey",
                "Uniformity: blotches, colour shifts or a hot spot show up best on mid grey. High-gain screens often brighten towards the centre."),
            Triple("09-red", "Full red", "Colour purity and evenness: the red should look the same everywhere, with no orange or pink patches."),
            Triple("10-green", "Full green", "Colour purity and evenness: the green should look the same everywhere, with no yellow or cyan patches."),
            Triple("11-blue", "Full blue", "Colour purity and evenness: the blue should look the same everywhere, with no purple patches."),
            Triple("12-grey-steps", "Grey steps and ramps",
                "Every step should be distinct and evenly brighter, with no colour tint. Ramps should be smooth: visible bands come from processing " +
                    "(dynamic contrast, noise reduction) or a low bit-depth path."),
            Triple("13-colour-bars", "Colour bars and skin tones",
                "Top 75 % colours, then 100 %, then skin tones from light to dark and neutral greys. Colours should look clean, skin tones natural, greys with no tint."),
            Triple("14-contrast-checker", "Contrast checkerboard",
                "White and black squares together (ANSI-style). On a good screen in a dark room the black squares stay deep next to the white; " +
                    "room light and white walls lift them. Ambient-light-rejecting screens do best here."),
            Triple("15-shadow-highlight", "Shadow and highlight detail",
                "Left: Brightness is right when you can just see the 1–2 % squares. Right: Contrast is right when 98–99 % still show against white."),
            // Real photos (NASA, public domain): judge how a screen renders natural images.
            Triple("16-photo-earthrise", "Photo: Earthrise",
                "Apollo 8, 1968 (NASA). Space should be truly black with Earth bright and detailed; the moon's surface should keep its fine grey texture. " +
                    "Shows how a screen handles black next to a bright object."),
            Triple("17-photo-portrait", "Photo: portrait",
                "Astronaut Jessica Watkins (NASA). Skin should look natural, not orange or grey, and the white backdrop neutral. " +
                    "A quick check of colour temperature and screen tint."),
            Triple("18-photo-aurora", "Photo: aurora from the space station",
                "Aurora over the Gulf of Alaska (NASA, ISS). Dark blues and greens with fine cloud detail: looks for crushed shadows, " +
                    "banding in the dark gradients and how bright the screen keeps a night scene."),
            // HDR: the same frame as HDR10 (XGIMI's tone mapping) and as Dolby Vision 8.1 (Dolby's), to compare.
            Triple("19-hdr10-test", "HDR10 test",
                "Grey steps from 0.05 to 10,000 nits, a 100-nit field, BT.709 and BT.2020 colours, and a highlight ramp, as HDR10. " +
                    "Shows where XGIMI's tone mapping crushes shadows and where highlights clip. Compare with the Dolby Vision version next."),
            Triple("20-dolby-vision-test", "Dolby Vision test",
                "The same frame as Dolby Vision (profile 8.1), so Dolby's tone mapping is used. Compare the steps and the ramp with HDR10. " +
                    "Iris test: change the iris and watch the 100-nit field; if it stays about as bright, Dolby accounts for the iris. " +
                    "Picture check → Dolby Vision setup works out the screen size and gain."),
            Triple("pan-24p", "Motion: 24p pan",
                "A steady pan at film's 24 frames a second. Even steps = shown at its native rate. A regular long-short hitch = 3:2 judder from the " +
                    "60 Hz output. Compare Motion smoothing Off, Original frame rate and Weak on this."),
            Triple("pan-60p", "Motion: 60p pan (reference)",
                "The same pan at 60 frames a second: what smooth motion looks like on this projector, to compare with the 24p one."),
        )
        /**
         * How to read the AVS HD 709 patterns by eye (from its manual, v2c). AVS uses video levels: 16 = black, 235 = white.
         * Its patterns are 1080p, so on this projector they're scaled 2× to the 4K panel.
         */
        private val AVS_TIPS = mapOf(
            "black clipping" to "Sets Brightness (Picture settings). Turn it down as far as you can while bar 17 still flashes; bars 16 and below " +
                "should blend into black. Best judged in a dark room from your seat.",
            "apl clipping" to "Black level in a normal scene, in your usual room light: you should just barely see 19 flash, with 17–18 hard to see. " +
                "If this disagrees with Black Clipping, go with this one. The bright side checks white like White Clipping.",
            "white clipping" to "Sets Contrast. Bars up to 234 should flash separately; if the highest bars below 235 stop flashing, lower Contrast " +
                "until they come back.",
            "flashing color bars" to "Sets Colour and Tint, but needs a blue filter (e.g. THX glasses or Lee #71/#106/#139) — the projector has no " +
                "blue-only mode. Through the filter, match grey/blue (Colour) and cyan/magenta (Tint) until the boxes stop flashing.",
            "sharpness & overscan" to "Raise Sharpness until white outlines (halos) appear around the black shapes, then lower it until they just go. " +
                "Also: the edge arrows should all be visible (no overscan).",
            "grayscale ramp" to "Should go smoothly from black to white with no colour tint and no visible bands.",
            "grayscale steps" to "Every step from 16 to 235 should be distinct, each a similar jump brighter. Bars below black should blend into black.",
            "color steps" to "Each colour step from 16 to 235 should be distinct and rise evenly, like the grey steps beside it.",
            "color clipping" to "Red, green and blue bars up to 233 should all flash. If some stop early, lower Contrast.",
            "dynamic brightness" to "Watch the grey bars in the lower right while the background changes: they should stay about the same. If they " +
                "pump, Dynamic black / dynamic contrast is changing brightness with the scene.",
            "flashing primary colors" to "Full red, green, blue flashes: check colours look clean and even across the screen.",
            "flashing color decoder" to "Like the colour bars: a blue filter helps judge Colour and Tint.",
            "backlight comparison" to "Shows how the black level changes between dark and bright scenes.",
            "star chart" to "Look for jagged diagonals or moiré: those come from sharpening or detail enhancement — lower Sharpness or turn " +
                "Super resolution off if you see them.",
            "front projection" to "Made for projectors: squares should be square, circles round and lines straight. The aqua lines mark 2.35:1 " +
                "and 2.4:1 scope edges.",
            "crosshatch with circles" to "Lines should be straight and white. Coloured fringes on the lines would mean red/green/blue don't line up (convergence).",
            "small 1080p crosshatch" to "1-pixel grid (1080p, scaled 2× here): lines should be straight and even everywhere on the screen.",
            "checkerboard pattern" to "1080p single-pixel checkerboard, scaled 2× on this 4K projector: it should look like an even grey with no bands.",
            "single black pixels" to "1080p single pixels, scaled 2× here: should look even across the screen.",
        )
        private fun avsTip(name: String): String? {
            val n = name.lowercase().replace(Regex("^[0-9a-z]?[0-9]+[- ]*"), "").trim()
            AVS_TIPS[n]?.let { return it }
            if (n.contains("resolution")) return "1080p line patterns, scaled 2× on this 4K projector: lines should look even and steady, not wavy (moiré)."
            return null
        }
        fun dir(c: Context) = File(c.getExternalFilesDir(null), "patterns")
        /** Test helper: what Android's file reader sees in every video in the patterns folder, to patterns.log. */
        fun probeAll(c: Context) = Thread {
            val out = StringBuilder()
            dir(c).listFiles()?.sortedBy { it.name }?.forEach { f ->
                val ex = android.media.MediaExtractor()
                out.append(f.name).append(": ")
                runCatching { ex.setDataSource(f.path); out.append(ex.getTrackFormat(0).getString(android.media.MediaFormat.KEY_MIME))
                    out.append(" · decoder ").append(android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).findDecoderForFormat(ex.getTrackFormat(0))) }
                    .onFailure { out.append("FAILED ").append(it) }
                out.append("\n"); ex.release()
            }
            runCatching { File(c.getExternalFilesDir(null), "patterns.log").appendText(out.toString()) }
        }.start()
        fun open(c: Context, start: String = "01-alignment") = c.startActivity(Intent(c, PatternsActivity::class.java).putExtra(EXTRA, start)
            .addFlags(if (c is Activity) 0 else Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private lateinit var list: List<Pattern>
    private var index = 0
    private var player: MediaPlayer? = null
    private var holder: SurfaceHolder? = null
    private lateinit var caption: LinearLayout
    private lateinit var name: TextView
    private lateinit var tip: TextView
    private val h = Handler(Looper.getMainLooper())
    @Volatile private var keystone: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val c = this
        val own = OWN.map { (a, n, t) -> Pattern(n, t, asset = "patterns/$a.mp4") }
        val extra = dir(c).walkTopDown().filter { it.isFile && it.extension.lowercase() in setOf("mp4", "m4v", "mkv", "ts", "mov") }
            .sortedBy { it.path.lowercase() }
            .map { f ->
                val group = f.parentFile?.let { if (it == dir(c)) "Your patterns" else it.relativeTo(dir(c)).path.replace(File.separator, " · ") } ?: ""
                val n = f.nameWithoutExtension.replace('_', ' ').trim()
                Pattern(n.replace(Regex("^[0-9]+-"), ""), avsTip(n) ?: "From $group. See the pattern set's manual for how to read it.", file = f, group = group)
            }.toList()
        list = own + extra
        index = list.indexOfFirst { it.asset?.contains(intent.getStringExtra(EXTRA) ?: "") == true }.coerceAtLeast(0)

        val surface = SurfaceView(c)
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(sh: SurfaceHolder) { holder = sh; play() }
            override fun surfaceChanged(sh: SurfaceHolder, f: Int, w: Int, hh: Int) {}
            override fun surfaceDestroyed(sh: SurfaceHolder) { holder = null; release() }
        })
        name = Ui.text(c, "", 20f, Color.WHITE, medium = true)
        tip = Ui.text(c, "", 14f, 0xFFD0D0D0.toInt()).apply { setPadding(0, Ui.dp(c, 4), 0, 0); setLineSpacing(0f, 1.15f) }
        val groups = list.map { it.group }.distinct().size
        val keys = Ui.text(c, "◀ ▶  pattern   ·   " + (if (groups > 1) "▲ ▼  set   ·   " else "") + "OK  hide text   ·   Back  close", 12f, 0xFF8C8C8C.toInt()).apply { setPadding(0, Ui.dp(c, 8), 0, 0) }
        caption = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL; setPadding(Ui.dp(c, 22), Ui.dp(c, 16), Ui.dp(c, 22), Ui.dp(c, 16))
            background = GradientDrawable().apply { cornerRadius = Ui.dp(c, 18).toFloat(); setColor(0xE6101010.toInt()); setStroke(1, 0x26FFFFFF) }
            addView(name); addView(tip); addView(keys)
        }
        val root = FrameLayout(c).apply {
            setBackgroundColor(Color.BLACK)
            addView(surface, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(caption, FrameLayout.LayoutParams(Ui.dp(c, 640), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                .apply { bottomMargin = Ui.dp(c, 70) })
        }
        setContentView(root)
        window.insetsController?.apply { hide(WindowInsets.Type.systemBars()); systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE }
        label()
        // Current keystone for the alignment caption (read-only, local ADB).
        val app = applicationContext
        Thread {
            val wasOn = runCatching { LocalAdb.ensureOn(app) }.getOrNull() ?: return@Thread
            try {
                val cs = Keystone.parseCorners(LocalAdb.exec("service call xgimi.hardware.gmpf.IDisplayManager/default 14"))
                keystone = if (cs == null) null else if (Keystone.maxOffset(cs) <= 2) "Keystone: none — the picture is the whole panel."
                    else "Keystone now: corners moved up to ${Keystone.maxOffset(cs)} px. Remove it (quick panel → Remove keystone) before aligning."
            } finally { if (!wasOn && !Store.prefs(app).getBoolean(Setup.KEEP_ADB, false)) runCatching { AdbState.disable(app) } }
            h.post { if (!isFinishing) label() }
        }.start()
    }

    private fun label() {
        val p = list[index]
        name.text = "${index + 1}/${list.size}  ·  ${p.name}" + if (p.group != "Lanterna 4K") "  ·  ${p.group}" else ""
        tip.text = p.tip + if (p.asset?.contains("alignment") == true && keystone != null) "\n$keystone" else ""
    }

    private fun play() {
        val sh = holder ?: return
        release()
        val p = list[index]
        val mp = MediaPlayer()
        try {
            if (p.asset != null) assets.openFd(p.asset).use { mp.setDataSource(it.fileDescriptor, it.startOffset, it.length) }
            else mp.setDataSource(p.file!!.path)
            mp.setDisplay(sh); mp.isLooping = true; mp.setVolume(0f, 0f)
            mp.setOnPreparedListener { it.start() }
            mp.setOnErrorListener { _, what, extra -> Ui.toast(this, "Can't play ${p.name} ($what/$extra)"); probe(p); true }
            mp.prepareAsync()
            player = mp
        } catch (t: Throwable) { mp.release(); Ui.toast(this, "Can't open ${p.name}: ${t.message}") }
    }

    /** When a pattern won't play: what Android's file reader sees in it, to Android/data/app.lanterna/files/patterns.log. */
    private fun probe(p: Pattern) = Thread {
        val ex = android.media.MediaExtractor()
        val out = StringBuilder("${java.util.Date()} ${p.name}\n")
        runCatching {
            if (p.asset != null) assets.openFd(p.asset).use { ex.setDataSource(it.fileDescriptor, it.startOffset, it.length) } else ex.setDataSource(p.file!!.path)
            for (i in 0 until ex.trackCount) out.append("  track $i: ${ex.getTrackFormat(i)}\n")
            val f = ex.getTrackFormat(0)
            val mime = f.getString(android.media.MediaFormat.KEY_MIME) ?: ""
            val list = android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS)
            out.append("  decoder for format: ${list.findDecoderForFormat(f)}\n")
            out.append("  decoders for $mime: " + list.codecInfos.filter { c -> !c.isEncoder && c.supportedTypes.any { it.equals(mime, true) } }.joinToString { it.name } + "\n")
        }.onFailure { out.append("  extractor failed: $it\n") }
        ex.release()
        runCatching { java.io.File(getExternalFilesDir(null), "patterns.log").appendText(out.toString()) }
    }.start()

    private fun release() { player?.runCatching { stop(); release() }; player = null }

    /** The label changes at once; the video starts only once you stop on a pattern (holding ◀ ▶ used to restart the
     *  player on every repeat, on the main thread, which made the remote lag). */
    private val startPlay = Runnable { play() }
    private fun go(d: Int) {
        index = (index + d + list.size) % list.size; label()
        h.removeCallbacks(startPlay); h.postDelayed(startPlay, 250)
        peek()
    }

    /** ▲ ▼: the first pattern of the next / previous set (yours, an AVS set…), when there is more than one set. */
    private fun jumpGroup(d: Int) {
        val groups = list.map { it.group }.distinct()
        if (groups.size < 2) { go(d); return }
        val g = (groups.indexOf(list[index].group) + d + groups.size) % groups.size
        go(list.indexOfFirst { it.group == groups[g] } - index)
    }

    /** Text hidden with OK: show the new pattern's name for a moment, then hide it again. */
    private var textHidden = false
    private val hideAgain = Runnable { if (textHidden) caption.animate().alpha(0f).setDuration(160).start() }
    private fun peek() {
        if (!textHidden) return
        caption.animate().cancel(); caption.alpha = 1f
        h.removeCallbacks(hideAgain); h.postDelayed(hideAgain, 1500)
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(e)
        when (e.keyCode) {
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> { go(1); return true }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { go(-1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { if (e.repeatCount == 0) jumpGroup(1); return true }
            KeyEvent.KEYCODE_DPAD_UP -> { if (e.repeatCount == 0) jumpGroup(-1); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                if (e.repeatCount > 0) return true // holding OK used to flicker the text
                textHidden = !textHidden; h.removeCallbacks(hideAgain)
                caption.animate().alpha(if (textHidden) 0f else 1f).setDuration(160).start(); return true
            }
        }
        return super.dispatchKeyEvent(e)
    }

    override fun onPause() { super.onPause(); if (isFinishing) release() }
    override fun onDestroy() { h.removeCallbacks(startPlay); h.removeCallbacks(hideAgain); release(); super.onDestroy() }
}
