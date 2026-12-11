package app.lanterna

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import kotlin.math.max
import kotlin.math.min

/**
 * Opening animation, about 2.9 s, drawn on its own layer above Home:
 * a paper lantern drops on its string, swings and lights up, the name slides in, the camera dives into the
 * lantern, its paper pleats spread across the screen with a drifting sheen, then peel away one by one from
 * the middle to show Home. Once per power-on; any key skips it; off with reduced motion or in Settings.
 */
object Intro {
    private const val ON = "intro_on"
    private const val SHOWN_BOOT = "intro_boot"

    fun enabled(c: Context) = Store.prefs(c).getBoolean(ON, true)
    fun setEnabled(c: Context, on: Boolean) = Store.prefs(c).edit().putBoolean(ON, on).apply()

    private fun bootCount(c: Context) = runCatching { Settings.Global.getInt(c.contentResolver, Settings.Global.BOOT_COUNT) }.getOrDefault(-1)
    private fun reducedMotion(c: Context) =
        runCatching { Settings.Global.getFloat(c.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE) }.getOrDefault(1f) == 0f

    /** Shows the intro if it hasn't played since this power-on. Returns the view (null if not shown). */
    fun maybeShow(a: Activity, force: Boolean = false): IntroView? {
        val boot = bootCount(a)
        val p = Store.prefs(a)
        if (!force) {
            if (!enabled(a) || reducedMotion(a)) return null
            if (boot != -1 && p.getInt(SHOWN_BOOT, -2) == boot) return null
        }
        p.edit().putInt(SHOWN_BOOT, boot).apply()
        val v = IntroView(a)
        (a.window.decorView as ViewGroup).addView(v, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        return v
    }
}

class IntroView(c: Context) : View(c) {
    // Timeline in ms (same as the HTML prototype).
    private val total = 2850L
    private var start = 0L
    private var done = false

    // Colours
    private val bg = 0xFF0B0A0A.toInt()
    private val dim = 0xFF4A1418.toInt()
    private val red = 0xFFE63946.toInt()
    private val cream = 0xFFF1E4D2.toInt()
    private val stringC = 0xFF8A7F74.toInt()
    private val pleatColors = intArrayOf(0xFFC8384D.toInt(), 0xFFD0603F.toInt(), 0xFFC4466E.toInt(), 0xFFB85A9C.toInt(),
        0xFF7458B8.toInt(), 0xFF3F8FBF.toInt(), 0xFFC8384D.toInt())
    private val pleatStops = floatArrayOf(0f, .18f, .34f, .52f, .68f, .84f, 1f)

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pleatPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint().apply { color = 0x59000000 }
    private val hiPaint = Paint().apply { color = 0x2EFFFFFF }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFF4E6.toInt(); typeface = Typeface.create("sans-serif-light", Typeface.NORMAL); letterSpacing = 0.02f
    }
    private val ellipse = RectF()
    private val clip = Path()
    private val m = Matrix()
    private var sheen: LinearGradient? = null
    private var glow: RadialGradient? = null

    init {
        isFocusable = false
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    /** Ends the intro now (any key). */
    fun skip() { if (!done) finish() }
    val showing get() = !done

    private fun finish() {
        done = true
        (parent as? ViewGroup)?.removeView(this)
    }

    private var attachedAt = 0L

    // The clock only starts once the animation can actually be seen: our window has focus and Android's boot
    // animation has finished. Straight after a restart the projector also needs a moment, so wait a little longer.
    // Never waits more than 10 s.
    override fun onAttachedToWindow() { super.onAttachedToWindow(); attachedAt = SystemClock.uptimeMillis(); start = 0L }

    private fun prop(k: String) = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, k) as String
    }.getOrDefault("")

    private fun canBeSeen(): Boolean {
        val waited = SystemClock.uptimeMillis() - attachedAt
        val freshBoot = SystemClock.elapsedRealtime() < 180_000
        // After a restart, wait until start-up has handed over to Lanterna (XGIMI shows its own screens first).
        if (freshBoot && StartOnHome.on(context) && !StartOnHome.settled && waited < 60_000) return false
        if (waited > 10_000 && !freshBoot) return true
        return hasWindowFocus() && prop("service.bootanim.exit") != "0" && prop("sys.boot_completed") == "1"
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val s = w / 1920f
        sheen = LinearGradient(0f, 0f, w * 2.2f, h * 0.45f, pleatColors, pleatStops, Shader.TileMode.MIRROR)
        glow = RadialGradient(760 * s, 540 * s, 300 * s, intArrayOf(0x6BFF7A59, 0x00FF7A59), null, Shader.TileMode.CLAMP)
        textPaint.textSize = 104 * s
    }

    // ---- easing helpers
    private fun p(t: Long, from: Long, dur: Long) = ((t - from).toFloat() / dur).coerceIn(0f, 1f)
    private fun outCubic(x: Float) = 1 - (1 - x) * (1 - x) * (1 - x)
    private fun inQuad(x: Float) = x * x
    private fun outBack(x: Float): Float { val c1 = 1.2f; val c3 = c1 + 1; return 1 + c3 * (x - 1) * (x - 1) * (x - 1) + c1 * (x - 1) * (x - 1) }
    private fun lerp(a: Float, b: Float, x: Float) = a + (b - a) * x
    private fun mix(c1: Int, c2: Int, x: Float) = Color.rgb(
        lerp(Color.red(c1).toFloat(), Color.red(c2).toFloat(), x).toInt(),
        lerp(Color.green(c1).toFloat(), Color.green(c2).toFloat(), x).toInt(),
        lerp(Color.blue(c1).toFloat(), Color.blue(c2).toFloat(), x).toInt())

    private fun sway(t: Long): Float {
        val x = p(t, 350, 1300)
        val keys = floatArrayOf(-5f, 3f, -1.2f, 0f); val at = floatArrayOf(0f, .45f, .75f, 1f)
        for (i in 1 until at.size) if (x <= at[i]) {
            val k = (x - at[i - 1]) / (at[i] - at[i - 1]); val e = k * k * (3 - 2 * k)
            return lerp(keys[i - 1], keys[i], e)
        }
        return 0f
    }

    override fun onDraw(cv: Canvas) {
        if (done) return
        if (start == 0L && canBeSeen()) start = SystemClock.uptimeMillis() + if (SystemClock.elapsedRealtime() < 150_000) 1_500 else 150
        val t = if (start == 0L) 0L else (SystemClock.uptimeMillis() - start).coerceAtLeast(0L)
        if (t >= total) { post { finish() }; return }
        val w = width.toFloat(); val h = height.toFloat(); val s = w / 1920f
        val cx = 760 * s; val cy = 540 * s

        // Background under the camera fades out with the scene so the pleats sit on dark, then Home shows through.
        val camAlpha = 1f - p(t, 1950, 220)
        val pleatsGone = t > 2300
        if (!pleatsGone) cv.drawColor(bg)

        if (camAlpha > 0f) {
            cv.save()
            val z = 1f + 17f * inQuad(p(t, 1450, 650))
            cv.scale(z, z, cx, cy)
            val sceneAlpha = (camAlpha * 255).toInt()

            // glow
            val g = outCubic(p(t, 400, 700))
            if (g > 0f) {
                glowPaint.shader = glow; glowPaint.alpha = (g * sceneAlpha).toInt()
                cv.save(); cv.scale(0.6f + 0.4f * g, 0.6f + 0.4f * g, cx, cy); cv.drawCircle(cx, cy, 300 * s, glowPaint); cv.restore()
            }
            // string (grows from the top)
            val sl = outCubic(p(t, 0, 450))
            paint.color = stringC; paint.alpha = sceneAlpha
            cv.drawRect(757 * s, 0f, 763 * s, 392 * s * sl, paint)

            // lantern: drop, then sway around the top of the string
            val dy = lerp(-140f, 0f, outBack(p(t, 0, 550))) * s
            cv.save()
            cv.translate(0f, dy)
            cv.rotate(sway(t), cx, 300 * s)
            paint.color = cream; paint.alpha = sceneAlpha
            cv.drawRoundRect(712 * s, 392 * s, 808 * s, 414 * s, 7 * s, 7 * s, paint)
            ellipse.set(cx - 132 * s, cy - 114 * s, cx + 132 * s, cy + 114 * s)
            paint.color = mix(dim, red, outCubic(p(t, 350, 600))); paint.alpha = sceneAlpha
            cv.drawOval(ellipse, paint)
            val bandA = 1f - p(t, 1450, 200)
            if (bandA > 0f) {
                clip.reset(); clip.addOval(ellipse, Path.Direction.CW)
                cv.save(); cv.clipPath(clip)
                paint.color = bg; paint.alpha = (bandA * sceneAlpha).toInt()
                cv.drawRect(620 * s, 490 * s, 900 * s, 502 * s, paint)
                cv.drawRect(620 * s, 578 * s, 900 * s, 590 * s, paint)
                cv.restore()
            }
            paint.color = cream; paint.alpha = sceneAlpha
            cv.drawRoundRect(712 * s, 666 * s, 808 * s, 688 * s, 7 * s, 7 * s, paint)
            paint.color = stringC; paint.alpha = sceneAlpha
            cv.drawRect(757 * s, 688 * s, 763 * s, 728 * s, paint)
            cv.restore()

            // name: slides in, fades out before the dive
            val wIn = outCubic(p(t, 850, 500)); val wOut = p(t, 1350, 250)
            val wa = wIn * (1 - wOut)
            if (wa > 0f) {
                textPaint.alpha = (wa * sceneAlpha).toInt()
                cv.drawText("lanterna", 960 * s + lerp(-24f, 0f, wIn) * s, 574 * s, textPaint)
            }
            cv.restore()
        }

        // Pleats: 6 above and 6 below the centre line; spread in, sheen drifts, then each leaves (inner ones first).
        if (t >= 1860) {
            val ph = h / 12f
            m.setTranslate(-w * 1.2f * p(t, 1860, 1100), 0f); sheen?.setLocalMatrix(m)
            pleatPaint.shader = sheen
            for (i in 0 until 6) {
                val tin = 1860L + i * 45; val tout = 2280L + i * 60
                val a = outCubic(p(t, tin, 320)); if (a <= 0f) continue
                val leave = p(t, tout, 420); val le = leave * leave * (3 - 2 * leave) * leave   // ease-in ramp
                if (leave >= 1f) continue
                val far = (140 + i * 60) * s * le
                val sy = a * (1 - 0.4f * le)
                val alpha = ((1 - le) * 255).toInt()
                for (dir in intArrayOf(-1, 1)) {
                    val centre = h / 2 + dir * (i + 0.5f) * ph + dir * far
                    val top = centre - ph / 2 * sy; val bot = centre + ph / 2 * sy
                    pleatPaint.alpha = alpha
                    cv.drawRect(0f, top, w, bot, pleatPaint)
                    linePaint.alpha = (alpha * 0.35f).toInt(); hiPaint.alpha = (alpha * 0.18f).toInt()
                    cv.drawRect(0f, bot - 3 * s, w, bot, linePaint)
                    cv.drawRect(0f, top, w, top + 3 * s, hiPaint)
                }
            }
        }
        postInvalidateOnAnimation()
    }
}
