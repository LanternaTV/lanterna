package app.lanterna

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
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
import android.view.WindowManager
import android.widget.FrameLayout
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Lanterna Meter (the phone app) measures the picture with the phone's camera. It pairs like the phone remote and
 * calls /api/meter/... on Lanterna's phone-remote server; Lanterna shows the measurement steps full screen.
 *
 * Clips (assets/meter, made by scripts/patterns/make-meter.sh) hold each step for 1 s: a centred 40 % window on black.
 *  - sdr:   window 0–100 % in 5 % steps (steps 0–20), full white (21), full black (22)
 *  - hdr10 / dv: the same window steps in nits (PQ): 0, 0.1, 0.5, 1, 2, 5, 10, 20, 50, 100, 200, 400, 600, 1000, 2000, 4000, 10000
 * Lanterna jumps to the middle of a step and pauses there. Nothing in XGIMI's settings is changed; the projector's
 * picture settings are only read (for the phone's report and the Dolby Vision iris test).
 */
object Meter {
    val CLIPS = mapOf("sdr" to "meter/meter-sdr.mp4", "hdr10" to "meter/meter-hdr10.mp4", "dv" to "meter/meter-dv.mp4")
    @Volatile var act: MeterActivity? = null
    @Volatile private var pending: Pair<String, Int>? = null
    @Volatile private var ready: CountDownLatch? = null

    /** The projector's picture state, read in-process (needs the DUMP permission Lanterna grants itself). */
    fun info(c: Context): JSONObject {
        Tech.allow(c)
        val run: (String) -> String = { cmd -> runCatching {
            val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start(); val t = p.inputStream.bufferedReader().readText(); p.waitFor(); t
        }.getOrDefault("") }
        val (d, b) = synchronized(PictureSettings) {
            val old = PictureSettings.shell
            PictureSettings.shell = run
            try { runCatching { PictureSettings.dolby() }.getOrNull() to runCatching { PictureSettings.brief() }.getOrNull() }
            finally { PictureSettings.shell = old }
        }
        val o = JSONObject()
        // Dynamic black enhancement (DBLE, XGIMI menu 动态黑位增强): read-only, for the A/B test's labels.
        Regex("\\b([0-9a-f]{8})\\b").findAll(run("service call xgimi.hardware.gmpf.IDisplayManager/default 174").substringAfter("Parcel("))
            .map { it.value.toLong(16).toInt() }.toList().let { w -> if (w.size >= 2 && w[0] == 0) o.put("dynamicBlack", w[1]) }
        d?.let { o.putOpt("laser", it[0]).putOpt("iris", it[1]).putOpt("dvSize", it[2]).putOpt("dvGain", it[3]) }
        d?.get(1)?.let { o.put("irisShare", PictureSettings.irisShare(it)) }
        b?.let { o.putOpt("signal", it.signal).putOpt("mode", it.mode) }
        val pr = Store.prefs(c)
        o.put("irisAware", pr.getString(DolbyGuideActivity.IRIS_AWARE, ""))
        // Picture size (inches) and surface gain (× 10) from Dolby Vision setup, for the phone's rough lumens estimate.
        pr.getFloat(DolbyGuideActivity.W, 0f).let { if (it > 0) o.put("screenW", it.toDouble()) }
        pr.getFloat(DolbyGuideActivity.H, 0f).let { if (it > 0) o.put("screenH", it.toDouble()) }
        pr.getInt(DolbyGuideActivity.SURFACE, 0).let { if (it > 0) o.put("surfaceGain", it) }
        o.put("model", android.os.Build.MODEL)
        return o
    }

    /** Shows [step] of [clip] and returns once it's on screen (or after 12 s). "opened" = the clip was (re)started. */
    fun show(c: Context, clip: String, step: Int): JSONObject {
        if (clip !in CLIPS) return JSONObject().put("error", "unknown clip")
        // The phone drives this, not the remote: keep the idle light-off from firing mid-test, and undo it if it did.
        LightSaver.touch(); if (LightSaver.isOff) { LightSaver.wake(c); Thread.sleep(1500) }
        val l = CountDownLatch(1); ready = l
        val a = act
        val opened = a == null || a.clip != clip || a.isFinishing
        if (opened) {
            pending = clip to step
            c.startActivity(Intent(c, MeterActivity::class.java).putExtra("clip", clip).putExtra("step", step)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        } else a!!.runOnUiThread { a.seek(step) }
        val ok = l.await(12, TimeUnit.SECONDS)
        return JSONObject().put("ok", ok).put("opened", opened).apply { if (!ok) put("error", "The projector didn't show the step") }
    }

    fun close() { act?.let { a -> a.runOnUiThread { a.finish() } } }

    /** Picture off (room light only) or back on. Off lasts at most 60 s; any remote press also brings it back. */
    fun light(c: Context, on: Boolean): JSONObject =
        if (on) { LightSaver.wake(c); JSONObject().put("ok", true) }
        else if (LightSaver.offForMeter(c)) JSONObject().put("ok", true)
        else JSONObject().put("error", "Couldn't switch the light off (needs ADB access on the projector)")

    /** Results the phone hands back: whether Dolby Vision follows the iris (used by Dolby Vision setup). */
    fun save(c: Context, body: JSONObject): JSONObject {
        if (body.has("irisAware")) Store.prefs(c).edit().putString(DolbyGuideActivity.IRIS_AWARE, if (body.optBoolean("irisAware")) "yes" else "no").apply()
        if (body.has("report")) Store.prefs(c).edit().putString("meter_report", body.optJSONObject("report")?.toString()).apply()
        return JSONObject().put("ok", true)
    }

    internal fun shown() { ready?.countDown() }
}

class MeterActivity : Activity() {
    var clip = ""
    private var step = 0
    private var player: MediaPlayer? = null
    private var holder: SurfaceHolder? = null
    private var prepared = false
    private val h = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Meter.act = this
        take(intent)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val surface = SurfaceView(this)
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(sh: SurfaceHolder) { holder = sh; play() }
            override fun surfaceChanged(sh: SurfaceHolder, f: Int, w: Int, hh: Int) {}
            override fun surfaceDestroyed(sh: SurfaceHolder) { holder = null; release() }
        })
        val hint = Ui.text(this, "Lanterna Meter · measuring from your phone · Back stops", 14f, 0xFF8C8C8C.toInt())
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(surface, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(hint, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = Ui.dp(this@MeterActivity, 24) })
        })
        // The hint goes before the phone's first reading (it waits ~2.5 s after a clip opens): no stray light.
        h.postDelayed({ hint.animate().alpha(0f).setDuration(300).start() }, 1200)
        window.insetsController?.apply { hide(WindowInsets.Type.systemBars()); systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE }
    }

    override fun onNewIntent(i: Intent) {
        super.onNewIntent(i)
        val old = clip
        take(i)
        if (clip != old) play() else seek(step)
    }

    private fun take(i: Intent) { clip = i.getStringExtra("clip") ?: "sdr"; step = i.getIntExtra("step", 0) }

    private fun play() {
        val sh = holder ?: return
        release()
        prepared = false
        val mp = MediaPlayer()
        try {
            assets.openFd(Meter.CLIPS[clip]!!).use { mp.setDataSource(it.fileDescriptor, it.startOffset, it.length) }
            mp.setDisplay(sh); mp.setVolume(0f, 0f)
            mp.setOnPreparedListener { prepared = true; seek(step) }
            mp.setOnErrorListener { _, what, extra -> Ui.toast(this, "Can't play the meter clip ($what/$extra)"); true }
            mp.prepareAsync()
            player = mp
        } catch (t: Throwable) { mp.release(); Ui.toast(this, "Can't open the meter clip: ${t.message}") }
    }

    /** Middle of the step, play briefly so the frame is surely drawn, then hold it. */
    fun seek(s: Int) {
        step = s
        val mp = player ?: return
        if (!prepared) return
        h.removeCallbacksAndMessages(TAG)
        mp.setOnSeekCompleteListener {
            runCatching { it.start() }
            h.postAtTime({ runCatching { mp.pause() }; Meter.shown() }, TAG, android.os.SystemClock.uptimeMillis() + 300)
        }
        mp.seekTo(s * 1000L + 450, MediaPlayer.SEEK_CLOSEST)
    }

    private fun release() { player?.runCatching { stop(); release() }; player = null }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_DOWN && e.keyCode == KeyEvent.KEYCODE_BACK) { finish(); return true }
        return super.dispatchKeyEvent(e)
    }

    override fun onDestroy() { if (Meter.act === this) Meter.act = null; h.removeCallbacksAndMessages(null); release(); super.onDestroy() }

    private companion object { val TAG = Any() }
}
