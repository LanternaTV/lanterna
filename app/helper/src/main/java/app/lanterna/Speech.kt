package app.lanterna

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.ComposeShader
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineCanaryModelConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import kotlin.math.abs
import kotlin.math.max

/**
 * Offline English speech-to-text: sherpa-onnx v2.0.1 + NVIDIA Canary 180M Flash (int8, CC-BY-4.0).
 * Chosen 2026-11-18 by running real remote-mic recordings through six models
 * (Canary 9/10 vs Moonshine Base 5/10). Runs on-device (the model is the optional voice pack).
 */
object Speech {
    private const val TAG = "LanternaVoice"
    @Volatile private var recognizer: OfflineRecognizer? = null
    @Volatile private var loading = false
    private val lock = Object()

    fun isReady() = recognizer != null
    const val NO_PACK = "Offline voice needs the voice pack: Settings → Voice → Offline voice pack"

    // Memory policy: the model is ~290 MB. Unless "Keep voice ready" is on, it is freed 3 minutes
    // after the last use (and whenever Android signals memory pressure), so 4K playback keeps the RAM.
    private const val KEEP = "voice_keep_loaded"
    private const val IDLE_MS = 3 * 60_000L
    private val idle = android.os.Handler(Looper.getMainLooper())
    private val unload = Runnable { release() }

    fun keepLoaded(c: Context) = Store.prefs(c).getBoolean(KEEP, false)
    fun setKeepLoaded(c: Context, on: Boolean) {
        Store.prefs(c).edit().putBoolean(KEEP, on).apply()
        if (on) { idle.removeCallbacks(unload); warm(c) } else scheduleUnload(c)
    }

    fun scheduleUnload(c: Context) {
        idle.removeCallbacks(unload)
        if (!keepLoaded(c)) idle.postDelayed(unload, IDLE_MS)
    }

    /** Frees the model (it reloads on the next voice-button press). */
    fun release() = synchronized(lock) {
        recognizer?.let { runCatching { it.release() }; recognizer = null; Log.i(TAG, "model released") }
    }

    /** Loads the model in the background (takes a few seconds the first time). */
    fun warm(c: Context) {
        if (recognizer != null || loading) return
        loading = true
        Thread { runCatching { get(c) }.onFailure { Log.e(TAG, "load failed", it) }; loading = false }.start()
    }

    private fun get(c: Context): OfflineRecognizer = synchronized(lock) {
        recognizer ?: run {
            val t0 = SystemClock.elapsedRealtime()
            // The model is the optional voice pack (VoicePack.kt); development builds may still carry it in assets.
            val fromAssets = VoicePack.inAssets(c)
            if (!fromAssets && !VoicePack.installed(c)) throw IllegalStateException(NO_PACK)
            fun path(n: String) = if (fromAssets) "canary/$n" else VoicePack.file(c, n).absolutePath
            val cfg = OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = 16_000, featureDim = 128),
                modelConfig = OfflineModelConfig(
                    canary = OfflineCanaryModelConfig(
                        encoder = path("encoder.int8.onnx"),
                        decoder = path("decoder.int8.onnx"),
                        srcLang = "en", tgtLang = "en", usePnc = true,
                    ),
                    tokens = path("tokens.txt"),
                    numThreads = 4,
                ),
            )
            OfflineRecognizer(if (fromAssets) c.applicationContext.assets else null, cfg).also {
                recognizer = it
                Log.i(TAG, "model loaded in ${SystemClock.elapsedRealtime() - t0} ms")
            }
        }
    }

    /** Trims leading/trailing near-silence and normalises the level (remote mics are quiet). */
    fun prepare(raw: FloatArray): FloatArray {
        if (raw.isEmpty()) return raw
        var peak = 0f
        for (v in raw) peak = max(peak, abs(v))
        if (peak < 1e-4f) return raw
        val gate = peak * 0.06f
        val win = 1600 // 100 ms
        var start = 0
        while (start + win < raw.size && (start until start + win).maxOf { abs(raw[it]) } < gate) start += win / 2
        var end = raw.size
        while (end - win > start && (end - win until end).maxOf { abs(raw[it]) } < gate) end -= win / 2
        start = max(0, start - 3200); end = minOf(raw.size, end + 3200) // keep 200 ms margins
        val gain = minOf(0.9f / peak, 30f)
        return FloatArray(end - start) { raw[start + it] * gain }
    }

    /** Saves a recording + what was heard, for tuning (last 20 kept). Pull with adb from Android/data/app.lanterna/files/voice. */
    fun keep(c: Context, samples: FloatArray, heard: String, peak: Int) = if (!Diagnostics.on) {
        // Privacy: recordings are only kept with Settings → Diagnostics on. Remove any left from older versions.
        runCatching { java.io.File(c.getExternalFilesDir(null), "voice").deleteRecursively() }; Unit
    } else runCatching {
        val dir = java.io.File(c.getExternalFilesDir(null), "voice").apply { mkdirs() }
        val name = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
        val f = java.io.File(dir, "$name.wav")
        java.io.DataOutputStream(java.io.BufferedOutputStream(java.io.FileOutputStream(f))).use { o ->
            fun le32(v: Int) { o.write(v and 0xff); o.write(v shr 8 and 0xff); o.write(v shr 16 and 0xff); o.write(v shr 24 and 0xff) }
            fun le16(v: Int) { o.write(v and 0xff); o.write(v shr 8 and 0xff) }
            val bytes = samples.size * 2
            o.writeBytes("RIFF"); le32(36 + bytes); o.writeBytes("WAVEfmt "); le32(16); le16(1); le16(1)
            le32(16_000); le32(32_000); le16(2); le16(16); o.writeBytes("data"); le32(bytes)
            for (v in samples) le16((v.coerceIn(-1f, 1f) * 32767).toInt())
        }
        java.io.File(dir, "log.tsv").appendText("$name.wav\t$peak\t$heard\n")
        dir.listFiles { x -> x.name.endsWith(".wav") }?.sortedBy { it.name }?.dropLast(20)?.forEach { it.delete() }
    }

    /** Which engine produced the last result: "online" or "on projector". */
    @Volatile var lastEngine = "on projector"

    /** 16 kHz mono float samples -> text, online if chosen (with optional fallback). Blocking. */
    fun transcribe(c: Context, samples: FloatArray): String {
        if (CloudSpeech.on(c) && CloudSpeech.hasKey(c)) {
            try { return CloudSpeech.transcribe(c, samples).also { lastEngine = "online" } }
            catch (t: Throwable) { if (!CloudSpeech.fallback(c)) throw t }
        }
        lastEngine = "on projector"
        return transcribeLocal(c, samples)
    }

    fun transcribeLocal(c: Context, samples: FloatArray): String {
        val r = get(c)
        val s = r.createStream()
        try {
            s.acceptWaveform(samples, 16_000)
            r.decode(s)
            return r.getResult(s).text.trim()
        } finally {
            s.release()
        }
    }
}

/** Which microphone voice uses. Default: the first remote-control mic (the one that worked in the mic test). */
object VoiceMic {
    private const val KEY = "voice_mic"

    fun remoteMics(c: Context): List<AudioDeviceInfo> =
        c.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC && it.address.isNotEmpty() && it.address != "bottom" }

    fun builtIn(c: Context): AudioDeviceInfo? =
        c.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC && it.address == "bottom" }

    fun chosen(c: Context): String = Store.prefs(c).getString(KEY, "auto")!!
    fun choose(c: Context, address: String) = Store.prefs(c).edit().putString(KEY, address).apply()

    fun device(c: Context): AudioDeviceInfo? = when (val a = chosen(c)) {
        "auto" -> remoteMics(c).firstOrNull()
        "bottom" -> builtIn(c)
        else -> remoteMics(c).firstOrNull { it.address == a } ?: remoteMics(c).firstOrNull()
    }
}

/** Push-to-talk recorder: start on button down, stop on button up. Max 12 s. */
class PushToTalk(private val c: Context, private val onLevel: (Int) -> Unit) {
    private val rate = 16_000
    private val chunks = ArrayList<ShortArray>()
    @Volatile private var running = false
    private var thread: Thread? = null
    var error: String? = null; private set
    var peak = 0; private set

    @SuppressLint("MissingPermission")
    fun start() {
        running = true
        thread = Thread {
            try {
                val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(min, rate))
                VoiceMic.device(c)?.let { rec.setPreferredDevice(it) }
                if (rec.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("microphone busy or not allowed")
                rec.startRecording()
                val end = SystemClock.elapsedRealtime() + 12_000
                while (running && SystemClock.elapsedRealtime() < end) {
                    val buf = ShortArray(rate / 10)
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    var p = 0
                    for (i in 0 until n) { val a = abs(buf[i].toInt()); if (a > p) p = a }
                    peak = max(peak, p)
                    onLevel(p)
                    chunks += if (n == buf.size) buf else buf.copyOf(n)
                }
                rec.stop(); rec.release()
            } catch (t: Throwable) {
                error = t.message ?: t.javaClass.simpleName
            }
        }.also { it.start() }
    }

    /** Stops and returns the recording as floats in [-1, 1]. */
    fun stop(): FloatArray {
        running = false
        thread?.join(1500)
        val total = chunks.sumOf { it.size }
        val out = FloatArray(total)
        var i = 0
        chunks.forEach { ch -> ch.forEach { out[i++] = it / 32768f } }
        return out
    }
}

/**
 * Hold-to-talk flow driven by the voice button (via KeyRemapService), plus the small English card
 * that shows what was heard and what is being done. The card is an accessibility overlay, so it
 * appears over any app and needs no extra permission.
 */
object Voice {
    const val KEY_F3 = 133
    const val KEY_F5 = 135 // the RS 30 remote's voice button (scancode KEY_F5)
    private const val ENABLED = "voice_enabled"

    private val main = Handler(Looper.getMainLooper())
    private var ptt: PushToTalk? = null
    private var card: Card? = null

    fun enabled(c: Context) = Store.prefs(c).getBoolean(ENABLED, true)
    fun setEnabled(c: Context, on: Boolean) = Store.prefs(c).edit().putBoolean(ENABLED, on).apply()

    fun isVoiceKey(code: Int) = code == KEY_F5 || code == KEY_F3

    /**
     * Set by a screen with a search box (Movies & shows): what you say is typed into it instead of being run as a
     * command. Called on the main thread with the cleaned-up words. Null = normal voice commands.
     */
    @Volatile var dictation: ((String) -> Unit)? = null

    /** "Search for Dune." → "Dune". */
    fun forSearch(t: String) = t.trim().trimEnd('.', '!', '?')
        .replace(Regex("(?i)^(please\\s+)?(search|find|look\\s+up|look\\s+for|show\\s+me)(\\s+(for|me))?\\s+"), "").trim()

    /** Shows a short message in the voice card (any thread). Used by commands that finish in the background. */
    fun say(ctx: Context, t: String, s: String = "", ok: Boolean = true, hideMs: Long = 3500) = main.post {
        cardFor(ctx).show(t, s, if (ok) Card.DONE else Card.ERR, hideAfter = hideMs)
    }

    fun hide() = main.post { if (ptt == null) card?.remove() }

    /**
     * The overlay must be drawn through the key service that is running NOW. If Android restarted the service,
     * a card made with the old one silently fails to appear, so make a fresh card for the current service.
     */
    private fun cardFor(ctx: Context): Card {
        val svc: Context = KeyRemapService.instance ?: ctx
        val c = card
        if (c != null && c.ctx === svc) return c
        runCatching { c?.remove() }
        return Card(svc).also { card = it }
    }

    /** The phone remote's mic: show "Listening…" / the words so far on the projector while the phone listens. */
    fun phoneListening(ctx: Context, partial: String) = main.post {
        cardFor(ctx).show(partial.ifBlank { "Listening…" }, "", Card.LISTEN, hideAfter = 15_000)
    }

    private var pttAt = 0L
    private var autoEnd: Runnable? = null

    fun begin(ctx: Context) {
        // A press whose release never arrived would leave us "listening" forever and ignore every later press.
        if (ptt != null) {
            if (SystemClock.elapsedRealtime() - pttAt < 13_000) return
            runCatching { ptt?.stop() }; ptt = null
        }
        pttAt = SystemClock.elapsedRealtime()
        autoEnd?.let { main.removeCallbacks(it) }
        autoEnd = Runnable { if (ptt != null) end(ctx) }.also { main.postDelayed(it, 12_500) } // recording stops at 12 s anyway
        val online = CloudSpeech.on(ctx) && CloudSpeech.hasKey(ctx)
        if (!online && !VoicePack.available(ctx)) {
            cardFor(ctx).show("Voice isn't set up", "Download the offline voice pack, or add an online key: Settings → Voice", Card.ERR, hideAfter = 5000)
            return
        }
        if (!online) Speech.warm(ctx) // online: don't load the 200 MB model at all
        val cd = cardFor(ctx)
        cd.show("Listening", if (online || Speech.isReady()) "" else "Loading the voice model…", Card.LISTEN)
        ptt = PushToTalk(ctx) { lvl -> main.post { cd.level(lvl) } }.also { it.start() }
        KeyCatcher.on(ctx)
    }

    /** What was heard, the app in front and what we did: for fixing voice from real use (≤100 KB). */
    fun voiceLog(c: Context, m: String) = if (!Diagnostics.on) Unit else runCatching {
        val f = java.io.File(c.getExternalFilesDir(null), "voice.log"); if (f.length() > 100_000) f.delete()
        f.appendText(java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date()) + " " + m + "\n")
    }

    fun end(ctx: Context) {
        KeyCatcher.off()
        val p = ptt ?: return
        ptt = null
        autoEnd?.let { main.removeCallbacks(it) }
        val cd = cardFor(ctx)
        cd.show("Thinking", "", Card.THINK)
        Thread {
            val raw = p.stop()
            val t0 = SystemClock.elapsedRealtime()
            val samples = Speech.prepare(raw)
            val heard = when {
                p.error != null -> null
                samples.size < 16_000 / 3 -> ""
                else -> runCatching { Speech.transcribe(ctx, samples) }.getOrElse { "" }
            }
            // Not understood? Ask the text model what was meant (online voice only), then use that instead.
            var fixed: String? = null
            val typing = dictation
            if (typing == null && !heard.isNullOrBlank() && p.error == null && CloudSpeech.smartReady(ctx) && runCatching { Commands.match(ctx, heard) }.getOrNull() == null)
                fixed = CloudSpeech.fixCommand(ctx, heard)?.takeIf { f -> runCatching { Commands.match(ctx, f) }.getOrNull() != null }
            val ms = SystemClock.elapsedRealtime() - t0
            if (p.error == null) Speech.keep(ctx, raw, "${heard ?: ""}\t${ms}ms", p.peak)
            Speech.scheduleUnload(ctx)
            main.post {
                when {
                    p.error != null -> cd.show("Mic problem", p.error!!, Card.ERR, hideAfter = 4500)
                    heard.isNullOrBlank() -> cd.show("Didn't catch that",
                        if (p.peak < 600) "Hold the voice button while you speak" else "", Card.ERR, hideAfter = 3000)
                    typing != null -> {
                        val words = forSearch(heard)
                        cd.show(words.replaceFirstChar { it.uppercase() }, "Searching", Card.DONE, hideAfter = 1800)
                        runCatching { typing(words) }
                    }
                    else -> {
                        val said = (fixed ?: heard).trim().trimEnd('.', '!', '?').replaceFirstChar { it.uppercase() }
                        val cmd = Commands.match(ctx, fixed ?: heard)
                        voiceLog(ctx, "heard “$heard”" + (fixed?.let { " → “$it”" } ?: "") + " · front ${Commands.frontApp(ctx) ?: "home"} · ${cmd?.description ?: "no match"}")
                        if (cmd == null) cd.show(said, "Not sure what to do with that", Card.ERR, hideAfter = 3500)
                        else {
                            cd.show(said, cmd.description, Card.DONE, hideAfter = 2500)
                            main.postDelayed({ cmd.run()?.let { err -> cd.show(cmd.description, err, Card.ERR, hideAfter = 4000) } }, 250)
                        }
                    }
                }
            }
        }.start()
    }

    /**
     * Top glow (azure sand, see Glow): soft flowing colour along the top edge that deepens with your voice,
     * with one compact line of text under it whose colour shimmers while listening/thinking.
     * Small, never takes focus or touches.
     */
    private class Card(val ctx: Context) {
        companion object { const val LISTEN = 0; const val THINK = 1; const val DONE = 2; const val ERR = 3 }
        private val wm = ctx.getSystemService(WindowManager::class.java)
        private var view: FrameLayout? = null
        private lateinit var title: TextView
        private lateinit var sub: TextView
        private lateinit var glow: Glow
        private val hide = Runnable { remove() }
        private var addedAt = 0L
        private val u = unitOf(ctx)
        private val tm = Matrix()
        private var shimmer: LinearGradient? = null
        private var shimmerW = 1f

        private fun dp(v: Int) = Ui.dp(ctx, v)

        /** Pale blue/lilac highlight sliding through the title's white (one cycle = the text's width). */
        private fun setShimmer(on: Boolean) {
            if (!on) { shimmer = null; title.paint.shader = null; title.invalidate(); return }
            shimmerW = maxOf(1f, title.paint.measureText(title.text.toString()))
            shimmer = LinearGradient(0f, 0f, shimmerW, 0f,
                intArrayOf(Color.WHITE, 0xFFD9E6FF.toInt(), 0xFFE6DEFA.toInt(), Color.WHITE), floatArrayOf(0f, 0.32f, 0.64f, 1f), Shader.TileMode.REPEAT)
            moveShimmer(0f)
        }

        private fun moveShimmer(p: Float) {
            val s = shimmer ?: return
            tm.setTranslate(-p * shimmerW, 0f); s.setLocalMatrix(tm)
            title.paint.shader = s; title.invalidate()
        }

        // ---- Metro: a flat panel that slides up from the bottom edge
        private val metro = Metro.on(ctx)
        private var kick: TextView? = null
        private var bars: VoiceBars? = null

        /**
         * Metro voice: a compact flat card at the bottom-left (about 64 dp tall): an accent edge, three level bars,
         * a small accent line (listening / thinking / the hint) and one line of what was heard. Sized to its text.
         */
        private fun ensureMetro() {
            if (view != null && !view!!.isAttachedToWindow && SystemClock.uptimeMillis() - addedAt > 1500) view = null
            if (view != null) return
            val acc = Metro.accent(ctx)
            val root = FrameLayout(ctx).apply { setBackgroundColor(Metro.PANEL) }
            val row = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, dp(22), 0) }
            row.addView(View(ctx).apply { setBackgroundColor(acc) }, LinearLayout.LayoutParams(dp(4), ViewGroup.LayoutParams.MATCH_PARENT))
            bars = VoiceBars(ctx, acc).also { row.addView(it, LinearLayout.LayoutParams(dp(22), dp(16)).apply { leftMargin = dp(16); rightMargin = dp(14) }) }
            val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(11), 0, dp(12)) }
            kick = Metro.text(ctx, "listening", 12f, acc).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; maxWidth = dp(560) }
            title = Metro.text(ctx, "", 21f, Color.WHITE, light = true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; maxWidth = dp(560); setPadding(0, dp(4), 0, 0) }
            sub = Metro.text(ctx, "", 12f, Metro.SUB).apply { visibility = View.GONE }
            col.addView(kick); col.addView(title)
            row.addView(col)
            root.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply { gravity = Gravity.BOTTOM or Gravity.START; x = dp(64); y = dp(40) }
            // A fade on the root (runs in this overlay window) and the text easing up a little.
            root.alpha = 0f
            runCatching { wm.addView(root, lp); L.hook(root); view = root; addedAt = SystemClock.uptimeMillis() }
            root.animate().alpha(1f).setDuration(180).start()
            col.translationY = dp(8).toFloat()
            col.animate().translationY(0f).setDuration(260).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        }

        private fun ensure() {
            if (metro) { ensureMetro(); return }
            // Window dropped by the system (not just "not attached yet" right after adding)?
            if (view != null && !view!!.isAttachedToWindow && SystemClock.uptimeMillis() - addedAt > 1500) view = null
            if (view != null) return
            val root = FrameLayout(ctx)
            glow = Glow(ctx)
            glow.onFrame = { p -> if (shimmer != null) moveShimmer(p) }
            root.addView(glow, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(120), (26f * u).toInt(), dp(120), 0) }
            title = TextView(ctx).apply {
                setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_PX, 28f * u); gravity = Gravity.CENTER
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                setShadowLayer(dp(8).toFloat(), 0f, 0f, 0x8C000000.toInt())
            }
            sub = TextView(ctx).apply {
                setTextColor(0x9EFFFFFF.toInt()); setTextSize(TypedValue.COMPLEX_UNIT_PX, 16f * u); gravity = Gravity.CENTER
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, (4f * u).toInt(), 0, 0)
                setShadowLayer(dp(8).toFloat(), 0f, 0f, 0x8C000000.toInt())
            }
            col.addView(title); col.addView(sub)
            root.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, (205f * u).toInt(),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply { gravity = Gravity.TOP }
            root.alpha = 0f
            runCatching { wm.addView(root, lp); L.hook(root); view = root; addedAt = SystemClock.uptimeMillis() }
            root.animate().alpha(1f).setDuration(220).start()
            col.translationY = -dp(10).toFloat()
            col.animate().translationY(0f).setDuration(260).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        }

        fun show(t: String, s: String, mode: Int, hideAfter: Long = 0) {
            main.removeCallbacks(hide)
            ensure()
            val v = view ?: return
            v.animate().cancel(); v.alpha = 1f
            val same = s.trim('“', '”', ' ').equals(t.trim('“', '”', ' '), ignoreCase = true)
            title.text = t; sub.text = s; sub.visibility = if (s.isEmpty() || same) View.GONE else View.VISIBLE
            title.setTextColor(if (mode == ERR) 0xFFD6D6D6.toInt() else Color.WHITE)
            if (metro) {
                // One small accent line: the hint when there is one, else what the mic is doing.
                sub.visibility = View.GONE
                kick?.text = if (s.isNotEmpty() && !same) s else when (mode) { LISTEN -> "listening"; THINK -> "thinking"; DONE -> "voice"; else -> "voice · didn't work" }
                bars?.mode = mode
            } else {
            setShimmer(mode == LISTEN || mode == THINK)
            glow.mode = mode
            }
            if (hideAfter > 0) main.postDelayed(hide, hideAfter)
        }

        fun level(peak: Int) { if (view != null) { if (metro) bars?.level = minOf(1f, peak / 11000f) else glow.level = minOf(1f, peak / 11000f) } }

        fun remove() {
            val v = view ?: return
            view = null
            v.animate().alpha(0f).setDuration(260).withEndAction { runCatching { wm.removeView(v) } }.start()
        }
    }

    /** Metro voice level: three flat accent bars that follow your voice (and bob while it thinks). ~30 fps, only while shown. */
    private class VoiceBars(c: Context, color: Int) : View(c) {
        var mode = Card.LISTEN
            set(v) { field = v; invalidate() }
        var level = 0f
        private val p = Paint().apply { this.color = color }
        private val shown = FloatArray(3)
        override fun onDraw(cv: Canvas) {
            val t = SystemClock.uptimeMillis() / 1000f
            val bw = 5 * resources.displayMetrics.density; val gap = (width - 3 * bw) / 2
            for (i in 0 until 3) {
                val target = when (mode) {
                    Card.LISTEN -> 0.18f + level * (0.7f + 0.3f * Math.sin((t * 9 + i * 2.1)).toFloat())
                    Card.THINK -> 0.35f + 0.45f * (0.5f + 0.5f * Math.sin((t * 6 - i * 1.2)).toFloat())
                    else -> 0.18f
                }.coerceIn(0.12f, 1f)
                shown[i] += (target - shown[i]) * 0.35f
                val bh = height * shown[i]; val x = i * (bw + gap)
                cv.drawRect(x, (height - bh) / 2, x + bw, (height + bh) / 2, p)
            }
            if (isAttachedToWindow && (mode == Card.LISTEN || mode == Card.THINK)) postInvalidateDelayed(33)
        }
        init { setWillNotDraw(false) }
        override fun onAttachedToWindow() { super.onAttachedToWindow(); invalidate() }
    }

    /** One design unit = 1/720 of the short screen side (the design was drawn on a 1280x720 stage). */
    private fun unitOf(c: Context): Float {
        val dm = c.resources.displayMetrics
        return minOf(dm.widthPixels, dm.heightPixels) / 720f
    }

    /**
     * Fine sand noise, built once on a background thread and shared by every glow: four small tiles
     * (bright grain, bright flecks, two sets of dark specks) cut from one smoothed, rank-equalised noise field so
     * "cover" is the exact fraction of pixels that get a speck. Until it is ready the glow just draws without grain.
     */
    private object Grain {
        private const val N = 256
        @Volatile var tiles: List<Bitmap>? = null
        private var started = false

        @Synchronized fun start() {
            if (tiles != null || started) return
            started = true
            Thread {
                val rnd = java.util.Random(0x5A4D)
                val raw = FloatArray(N * N) { rnd.nextFloat() }
                val sm = FloatArray(N * N)
                for (y in 0 until N) for (x in 0 until N) {
                    val l = (x + N - 1) % N; val r = (x + 1) % N; val t = (y + N - 1) % N; val b = (y + 1) % N
                    sm[y * N + x] = (raw[y * N + x] * 4f + raw[y * N + l] + raw[y * N + r] + raw[t * N + x] + raw[b * N + x]) / 8f
                }
                val keys = LongArray(N * N) { (java.lang.Float.floatToIntBits(sm[it]).toLong() shl 32) or it.toLong() }
                keys.sort()
                val rank = FloatArray(N * N)
                for (i in keys.indices) rank[(keys[i] and 0xFFFFFFFFL).toInt()] = i / (N * N - 1f)
                fun tile(cover: Float, sx: Int, sy: Int, rgb: Int): Bitmap {
                    val px = IntArray(N * N)
                    for (y in 0 until N) for (x in 0 until N) {
                        val r = rank[((y + sy) % N) * N + (x + sx) % N]
                        val a = ((r - (1f - cover)) * 40f).coerceIn(0f, 1f)
                        px[y * N + x] = ((a * 255f).toInt() shl 24) or rgb
                    }
                    return Bitmap.createBitmap(px, N, N, Bitmap.Config.ARGB_8888)
                }
                tiles = listOf(
                    tile(0.28f, 0, 0, 0xEBF5FF),     // 0 bright grain
                    tile(0.06f, 97, 41, 0xD9EBFF),   // 1 bright flecks
                    tile(0.09f, 53, 171, 0x000000),  // 2 dark specks, mid
                    tile(0.15f, 181, 23, 0x000000),  // 3 dark specks, thin edge
                )
            }.start()
        }
    }

    /**
     * Azure sand glow: one smooth colour field (blue -> violet, looping) slowly flowing sideways under a soft
     * top-centre ellipse, a brighter core, a thin rim line, and fine sand grain with black specks showing through
     * where the glow thins. No blobs, no blur, no pulsing: the colour itself is the shimmer.
     *
     * Cheap on purpose (the projector is 32-bit): every shader is built once and only its matrix moves; the grain is
     * cached bitmap tiles; it redraws at 30 fps while you speak/think and slower after; and if frames run slow it
     * drops the grain layers by itself. Specks are DST_OUT holes, so the black you see is whatever is behind it.
     */
    private class Glow(c: Context) : View(c) {
        var mode = Card.LISTEN; set(v) { field = v; invalidate() }
        var level = 0f
        /** Called on the main thread at each step with the loop phase (0..1) for the title shimmer. */
        var onFrame: ((Float) -> Unit)? = null

        private val u = unitOf(c)
        private var energy = 0.3f
        private var phase = 0f
        private var tphase = 0f
        private var sandX = 0f
        private var fleckX = 0f
        private var lastStep = SystemClock.uptimeMillis()
        private var pending = false
        private var tier = 2          // 2 = full grain, 1 = grain + dark specks (mid), 0 = colour only
        private var slow = 0
        private val m = Matrix()
        private val tick = Runnable { pending = false; step(); invalidate() }

        private val azure = intArrayOf(0xFF4F8BFF.toInt(), 0xFF6F6BFF.toInt(), 0xFF9A6BF5.toInt(), 0xFF5FB0FF.toInt(), 0xFF7D8DFF.toInt())
        private val grey = intArrayOf(0xFF6C6C6C.toInt(), 0xFF8A8A8A.toInt(), 0xFFA0A0A0.toInt(), 0xFF8A8A8A.toInt(), 0xFF777777.toInt())

        private val fill = Paint()
        private val maskPaint = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) }
        private val atop = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP) }
        private val punch = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_OUT) }
        private fun bright(k: Float) = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(
            k, 0f, 0f, 0f, 0f, 0f, k, 0f, 0f, 0f, 0f, 0f, k, 0f, 0f, 0f, 0f, 0f, 1f, 0f)))
        private val coreFilter = bright(1.25f)
        private val rimFilter = bright(1.4f)

        // Built in onSizeChanged (index 0 = azure, 1 = grey).
        private var bloomCol = arrayOfNulls<LinearGradient>(2)
        private var bloomSh = arrayOfNulls<ComposeShader>(2)
        private var coreCol = arrayOfNulls<LinearGradient>(2)
        private var coreSh = arrayOfNulls<ComposeShader>(2)
        private var rimCol = arrayOfNulls<LinearGradient>(2)
        private var rimSh = arrayOfNulls<ComposeShader>(2)
        private var sideMask: LinearGradient? = null
        private var bloomX0 = 0f; private var bloomW = 0f
        private var coreX0 = 0f; private var coreW = 0f
        private var rimX0 = 0f; private var rimW = 0f
        private var texH = 0f
        // Grain layers (built once the tiles exist): bright grain, bright flecks, dark mid, dark edge.
        private var grain: Array<ComposeShader>? = null

        init { setLayerType(LAYER_TYPE_HARDWARE, null); Grain.start() }

        private fun a(alpha: Float) = ((alpha.coerceIn(0f, 1f) * 255f).toInt() shl 24)

        private fun makeField(x0: Float, fw: Float, mask: Shader, pal: IntArray, col: Array<LinearGradient?>, sh: Array<ComposeShader?>, i: Int) {
            val lg = LinearGradient(x0, 0f, x0 + fw, 0f, IntArray(6) { pal[it % 5] }, null, Shader.TileMode.REPEAT)
            col[i] = lg
            sh[i] = ComposeShader(lg, mask, PorterDuff.Mode.DST_IN)
        }

        private fun radial(cx: Float, cy: Float, rx: Float, ry: Float, alphas: IntArray, pos: FloatArray): Shader {
            val g = RadialGradient(0f, 0f, 1f, alphas, pos, Shader.TileMode.CLAMP)
            g.setLocalMatrix(Matrix().apply { setScale(rx, ry); postTranslate(cx, cy) })
            return g
        }

        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            val fw = w.toFloat(); val ux = fw / 1280f
            bloomW = 1080f * ux; bloomX0 = (fw - bloomW) / 2f
            coreW = 480f * ux; coreX0 = (fw - coreW) / 2f
            rimW = 920f * ux; rimX0 = (fw - rimW) / 2f
            texH = 200f * u
            val refB = 170f * u
            val bloomMask = radial(fw / 2f, 0.22f * refB, bloomW / 2f, 0.78f * refB,
                intArrayOf(0xFF000000.toInt(), 0x99000000.toInt(), 0x33000000, 0), floatArrayOf(0f, 0.36f, 0.68f, 1f))
            val refC = 90f * u
            val coreMask = radial(fw / 2f, 0.25f * refC, coreW / 2f, 0.8f * refC,
                intArrayOf(0xFF000000.toInt(), 0x80000000.toInt(), 0), floatArrayOf(0f, 0.5f, 1f))
            val rimMask = LinearGradient(rimX0, 0f, rimX0 + rimW, 0f,
                intArrayOf(0, 0xFF000000.toInt(), 0xFF000000.toInt(), 0), floatArrayOf(0f, 0.22f, 0.78f, 1f), Shader.TileMode.CLAMP)
            for ((i, pal) in listOf(azure, grey).withIndex()) {
                makeField(bloomX0, bloomW, bloomMask, pal, bloomCol, bloomSh, i)
                makeField(coreX0, coreW, coreMask, pal, coreCol, coreSh, i)
                makeField(rimX0, rimW, rimMask, pal, rimCol, rimSh, i)
            }
            sideMask = LinearGradient(0f, 0f, fw, 0f,
                intArrayOf(0, 0, 0xFF000000.toInt(), 0xFF000000.toInt(), 0, 0), floatArrayOf(0f, 0.04f, 0.24f, 0.76f, 0.96f, 1f), Shader.TileMode.CLAMP)
            grain = null
        }

        private fun buildGrain() {
            val t = Grain.tiles ?: return
            fun vmask(a: IntArray, p: FloatArray) = LinearGradient(0f, 0f, 0f, texH, a, p, Shader.TileMode.CLAMP)
            val full = 0xFF000000.toInt()
            val masks = arrayOf(
                vmask(intArrayOf(full, full, 0x59000000, 0), floatArrayOf(0f, 0.38f, 0.72f, 1f)),
                vmask(intArrayOf(full, 0x8C000000.toInt(), 0, 0), floatArrayOf(0f, 0.30f, 0.60f, 1f)),
                vmask(intArrayOf(0, full, 0, 0), floatArrayOf(0f, 0.55f, 1f, 1f)),
                vmask(intArrayOf(0, 0, full, 0), floatArrayOf(0f, 0.40f, 0.85f, 1f)),
            )
            grain = Array(4) { i ->
                ComposeShader(BitmapShader(t[i], Shader.TileMode.REPEAT, Shader.TileMode.REPEAT), masks[i], PorterDuff.Mode.DST_IN)
            }
        }

        /** Advance time (not in onDraw, so the title can be updated safely). */
        private fun step() {
            val now = SystemClock.uptimeMillis()
            val ms = (now - lastStep).coerceIn(1L, 100L)
            lastStep = now
            val dt = ms / 1000f
            val live = mode == Card.LISTEN || mode == Card.THINK
            // Frames arriving much later than the 33 ms we ask for: shed grain layers, never the colour flow.
            if (live && ms > 70) slow++ else slow = maxOf(0, slow - 2)
            if (slow > 25 && tier > 0) { tier--; slow = 0 }
            val target = when (mode) {
                Card.LISTEN -> 0.35f + level * 0.65f
                Card.THINK -> 0.7f
                Card.DONE -> 0.45f
                else -> 0.3f
            }
            energy += (target - energy) * 0.2f
            val flow = when (mode) { Card.LISTEN -> 10f; Card.THINK -> 4.5f; Card.DONE -> 16f; else -> 40f }
            phase = (phase + dt / flow) % 1f
            tphase = (tphase + dt / (if (mode == Card.THINK) 2.6f else 6f)) % 1f
            val ux = width / 1280f
            sandX = (sandX + dt * 1.7f * ux) % 256f
            fleckX = (fleckX - dt * 4.7f * ux) % 256f
            onFrame?.invoke(tphase)
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            if (w <= 0f || height <= 0) return
            val e = energy
            val pal = if (mode == Card.ERR) 1 else 0
            val op = minOf(1f, 0.62f + 0.36f * e)
            val alpha = (op * 255f).toInt()

            // Bloom: the colour field under a soft ellipse; depth grows with energy.
            m.setTranslate(-phase * bloomW, 0f); bloomCol[pal]?.setLocalMatrix(m)
            canvas.save()
            canvas.translate(0f, -44f * u); canvas.scale(1f, (110f + 60f * e) / 170f)
            fill.shader = bloomSh[pal]; fill.alpha = alpha; fill.colorFilter = null
            canvas.drawRect(bloomX0, 0f, bloomX0 + bloomW, 170f * u, fill)
            canvas.restore()
            // Core: smaller and brighter.
            m.setTranslate(-phase * coreW, 0f); coreCol[pal]?.setLocalMatrix(m)
            canvas.save()
            canvas.translate(0f, -30f * u); canvas.scale(1f, (56f + 34f * e) / 90f)
            fill.shader = coreSh[pal]; fill.alpha = alpha; fill.colorFilter = coreFilter
            canvas.drawRect(coreX0, 0f, coreX0 + coreW, 90f * u, fill)
            canvas.restore()

            // Sand: bright grain and flecks add light only where the glow is; dark specks punch holes in it.
            if (tier > 0) {
                if (grain == null && Grain.tiles != null) buildGrain()
                val g = grain
                if (g != null) {
                    val to = (0.55f + 0.45f * e) * 1.2f
                    atop.shader = g[0]; atop.alpha = (minOf(1f, 0.38f * to) * 255f).toInt()
                    m.setTranslate(sandX, 0f); g[0].setLocalMatrix(m)
                    canvas.drawRect(0f, 0f, w, texH, atop)
                    if (tier > 1) {
                        atop.shader = g[1]; atop.alpha = (minOf(1f, 0.45f * to) * 255f).toInt()
                        m.setTranslate(fleckX, 0f); g[1].setLocalMatrix(m)
                        canvas.drawRect(0f, 0f, w, texH * 0.62f, atop)
                    }
                    punch.alpha = (minOf(1f, 0.85f * to) * 255f).toInt()
                    punch.shader = g[2]; canvas.drawRect(0f, texH * 0.1f, w, texH, punch)
                    if (tier > 1) { punch.shader = g[3]; canvas.drawRect(0f, texH * 0.4f, w, texH, punch) }
                }
            }
            // Fade the whole thing out toward the left/right edges.
            maskPaint.shader = sideMask
            canvas.drawRect(0f, 0f, w, texH, maskPaint)
            // Rim: a thin bright line on the very top edge, kept clean of grain.
            m.setTranslate(-phase * rimW, 0f); rimCol[pal]?.setLocalMatrix(m)
            fill.shader = rimSh[pal]; fill.alpha = alpha; fill.colorFilter = rimFilter
            canvas.drawRect(rimX0, 0f, rimX0 + rimW, maxOf(2f, 2f * u), fill)

            if (isAttachedToWindow && !pending) {
                pending = true
                postDelayed(tick, when (mode) { Card.LISTEN, Card.THINK -> 33L; Card.DONE -> 50L; else -> 100L })
            }
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(tick); pending = false
            super.onDetachedFromWindow()
        }
    }
}


/**
 * While the voice button is held, XGIMI's firmware keeps sending key repeats to the app on screen below the level an
 * accessibility service can block (TizenTube walked its rows "next, next, next"). This invisible 1×1 window takes
 * input focus during the hold — and half a second after, for trailing repeats — so those keys land here and are
 * dropped instead of moving the app. Logged to files/voice/keylag.log so we can see what they were.
 */
object KeyCatcher {
    private val main = Handler(Looper.getMainLooper())
    private var view: View? = null
    private var wm: android.view.WindowManager? = null
    private var appCtx: Context? = null
    private val remove = Runnable { view?.let { v -> runCatching { wm?.removeView(v) } }; view = null }

    fun on(ctx: Context) {
        main.removeCallbacks(remove)
        if (view != null) return
        val svc = KeyRemapService.instance ?: return // accessibility overlays need the service's context
        appCtx = ctx.applicationContext
        val w = svc.getSystemService(android.view.WindowManager::class.java)
        val v = View(svc).apply {
            isFocusable = true; isFocusableInTouchMode = true
            setOnKeyListener { _, code, e ->
                if (Diagnostics.on) runCatching { java.io.File(appCtx!!.getExternalFilesDir(null), "voice/keylag.log").appendText(
                    "${java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())} CAUGHT ${android.view.KeyEvent.keyCodeToString(code)} " +
                        "action=${e.action} repeat=${e.repeatCount} device=${e.deviceId} flags=0x${Integer.toHexString(e.flags)}\n") }
                true
            }
        }
        val lp = android.view.WindowManager.LayoutParams(1, 1, android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL, PixelFormat.TRANSPARENT).apply { gravity = Gravity.TOP or Gravity.START }
        runCatching { w.addView(v, lp); v.requestFocus(); view = v; wm = w }
        // Safety: if the voice key's release never arrives, this invisible window would swallow every key on the
        // remote. Recording stops at 12 s anyway, so after 15 s it always goes.
        main.postDelayed(remove, 15_000)
    }

    /** Keep catching a moment after release (trailing repeats), then give focus back to the app. */
    fun off() { main.removeCallbacks(remove); main.postDelayed(remove, 500) }
}
