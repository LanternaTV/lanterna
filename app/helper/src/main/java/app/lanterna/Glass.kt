package app.lanterna

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import java.lang.ref.WeakReference

/**
 * Liquid Glass (Settings → Home → Style). Panels are real frosted glass: each holds a blurred copy of the spotlight
 * artwork lined up exactly with the art behind it (hardware RenderEffect blur, cached in a GPU layer, so it costs
 * nothing until the artwork changes), a light tint, and a rim that is bright where the "light" hits (top-left) and
 * fades round the edge. The focused card gets a glass rim and a one-off light sweep across it.
 */
object Glass {
    private val mirrors = mutableListOf<WeakReference<ImageView>>()

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var lastSrc: android.graphics.Bitmap? = null
    private var lastBlur: android.graphics.Bitmap? = null

    /**
     * Called when the spotlight artwork changes. The art is shrunk to ~1/10 and blurred once on a background thread
     * (a few ms); the panels show that tiny picture stretched, which looks like heavy frosted glass and costs the GPU
     * nothing extra per frame (a live GPU blur of the full screen made scrolling stutter).
     */
    fun art(d: Drawable?) {
        mirrors.removeAll { it.get() == null }
        if (mirrors.isEmpty()) return
        val src = (d as? android.graphics.drawable.BitmapDrawable)?.bitmap ?: return
        if (src === lastSrc) { lastBlur?.let { b -> show(b) }; return }
        lastSrc = src
        worker.execute {
            val b = runCatching { blurSmall(src) }.getOrNull() ?: return@execute
            main.post { if (lastSrc === src) { lastBlur = b; show(b) } }
        }
    }

    private fun show(b: android.graphics.Bitmap) = mirrors.forEach { ref -> ref.get()?.let { m ->
        if (m.drawable == null || (m.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap !== b) m.setImageBitmap(b)
        m.animate().alpha(1f).setDuration(300).start() } }

    /** The spotlight art went away (an app is focused): the glass turns to plain smoked glass with it. */
    fun hide() = mirrors.forEach { ref -> ref.get()?.animate()?.alpha(0f)?.setDuration(220)?.start() }

    /** ~192 px wide copy with three box-blur passes (≈ a gaussian). */
    private fun blurSmall(src: android.graphics.Bitmap): android.graphics.Bitmap {
        val w = 192; val h = maxOf(1, src.height * w / src.width)
        val small = android.graphics.Bitmap.createScaledBitmap(src.copy(android.graphics.Bitmap.Config.ARGB_8888, false), w, h, true)
        val px = IntArray(w * h); small.getPixels(px, 0, w, 0, 0, w, h)
        val tmp = IntArray(w * h)
        repeat(3) { box(px, tmp, w, h, 5, true); box(tmp, px, w, h, 5, false) }
        small.setPixels(px, 0, w, 0, 0, w, h)
        return small
    }

    private fun box(a: IntArray, out: IntArray, w: Int, h: Int, r: Int, horiz: Boolean) {
        val n = if (horiz) w else h; val lines = if (horiz) h else w
        for (l in 0 until lines) {
            var rs = 0; var gs = 0; var bs = 0
            fun at(i: Int) = a[if (horiz) l * w + i.coerceIn(0, n - 1) else i.coerceIn(0, n - 1) * w + l]
            for (i in -r..r) { val p = at(i); rs += (p shr 16) and 255; gs += (p shr 8) and 255; bs += p and 255 }
            val k = 2 * r + 1
            for (i in 0 until n) {
                out[if (horiz) l * w + i else i * w + l] = (0xFF shl 24) or ((rs / k) shl 16) or ((gs / k) shl 8) or (bs / k)
                val p0 = at(i - r); val p1 = at(i + r + 1)
                rs += ((p1 shr 16) and 255) - ((p0 shr 16) and 255); gs += ((p1 shr 8) and 255) - ((p0 shr 8) and 255); bs += (p1 and 255) - (p0 and 255)
            }
        }
    }

    fun clear() = mirrors.clear()

    /**
     * Wraps [content] in a glass panel. [radiusDp] corner radius; [topOnly] rounds only the top corners.
     * The art behind is assumed to fill the screen from (0,0), as it does in the glass layouts.
     */
    fun panel(c: Context, content: View, radiusDp: Int, topOnly: Boolean = false, tint: Int = 0x7A0E0E12, blurDp: Int = 28): FrameLayout {
        val W = c.resources.displayMetrics.widthPixels; val H = c.resources.displayMetrics.heightPixels
        val r = Ui.dp(c, radiusDp).toFloat()
        val radii = if (topOnly) floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) else FloatArray(8) { r }
        // Sized by its content only (the blurred copy inside is screen-sized and must not stretch the panel).
        val box = object : FrameLayout(c) {
            override fun onMeasure(ws: Int, hs: Int) {
                val content = getChildAt(childCount - 1)
                measureChild(content, ws, hs)
                val w = resolveSize(content.measuredWidth, ws); val h = resolveSize(content.measuredHeight, hs)
                setMeasuredDimension(w, h)
                val ex = MeasureSpec.EXACTLY
                for (i in 0 until childCount - 1) { val ch = getChildAt(i)
                    if (ch is ImageView) ch.measure(MeasureSpec.makeMeasureSpec(W, ex), MeasureSpec.makeMeasureSpec(H, ex))
                    else ch.measure(MeasureSpec.makeMeasureSpec(w, ex), MeasureSpec.makeMeasureSpec(h, ex)) }
                content.measure(MeasureSpec.makeMeasureSpec(w, ex), MeasureSpec.makeMeasureSpec(h, ex))
            }
        }.apply {
            background = GradientDrawable().apply { cornerRadii = radii; setColor(0x01000000) }
            clipToOutline = true; clipChildren = true
        }
        val mirror = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP; lastBlur?.let { setImageBitmap(it) } }
        mirrors += WeakReference(mirror)
        box.addView(mirror, FrameLayout.LayoutParams(W, H))
        // Line the blurred copy up with the real art behind this panel.
        box.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val loc = IntArray(2); v.getLocationOnScreen(loc)
            mirror.translationX = -loc[0].toFloat(); mirror.translationY = -loc[1].toFloat()
        }
        box.addView(View(c).apply { setBackgroundColor(tint) },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        box.addView(content, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        box.foreground = Rim(c, radii)
        return box
    }

    /**
     * Frosted lower screen: the same artwork, blurred and darkened, fading in from about a third of the way down,
     * so the sharp picture melts into frosted glass where the rows sit — no box, no edge.
     */
    fun frost(c: Context): View = FrostView(c).also { mirrors += WeakReference(it); lastBlur?.let { b -> it.setImageBitmap(b) } }

    private class FrostView(c: Context) : ImageView(c) {
        private val mask = Paint().apply { xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN) }
        private val tint = Paint().apply { color = 0xA608080C.toInt() }
        init { scaleType = ScaleType.CENTER_CROP }
        override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
            mask.shader = LinearGradient(0f, h * 0.38f, 0f, h * 0.52f, intArrayOf(0x00000000, 0xFF000000.toInt()), null, Shader.TileMode.CLAMP)
        }
        override fun onDraw(canvas: Canvas) {
            val n = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
            super.onDraw(canvas)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), tint)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), mask)
            canvas.restoreToCount(n)
        }
    }

    /** Translucent glass fill for small tiles sitting on a glass panel (no extra blur: glass on glass). */
    fun tile(c: Context, radiusDp: Int, focused: Boolean): Drawable = GradientDrawable().apply {
        cornerRadius = Ui.dp(c, radiusDp).toFloat()
        colors = if (focused) intArrayOf(0x4DFFFFFF, 0x26FFFFFF) else intArrayOf(0x24FFFFFF, 0x0DFFFFFF)
        orientation = GradientDrawable.Orientation.TL_BR
        setStroke(1, if (focused) 0x66FFFFFF else 0x29FFFFFF)
    }

    /**
     * Glass edge: a hairline that is barely there all round and a touch brighter along the top, where light would
     * catch it (no hard bright corner, no extra lines).
     */
    class Rim(c: Context, private val radii: FloatArray) : Drawable() {
        private val d = c.resources.displayMetrics.density
        private val base = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * d; color = 0x1AFFFFFF }
        private val top = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * d }
        private val rect = RectF()
        private val path = android.graphics.Path()
        override fun onBoundsChange(b: android.graphics.Rect) {
            top.shader = LinearGradient(0f, b.top.toFloat(), 0f, b.top + b.height() * 0.35f,
                intArrayOf(0x33FFFFFF, 0x00FFFFFF), null, Shader.TileMode.CLAMP)
        }
        override fun draw(canvas: Canvas) {
            val h = base.strokeWidth / 2
            rect.set(bounds.left + h, bounds.top + h, bounds.right - h, bounds.bottom - h)
            path.reset(); path.addRoundRect(rect, radii, android.graphics.Path.Direction.CW)
            canvas.drawPath(path, base); canvas.drawPath(path, top)
        }
        override fun setAlpha(a: Int) {}
        override fun setColorFilter(cf: ColorFilter?) {}
        @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    /** Focus in glass style: a soft white halo hugging the card's own rounded corners, with a fine light edge. */
    fun focusRim(c: Context, radiusDp: Int): Drawable =
        GlowDrawable(0xFFFFFFFF.toInt(), Ui.dp(c, 5), Ui.dp(c, radiusDp).toFloat(), Ui.dp(c, 12).toFloat(), glowAlpha = 70, rimAlpha = 150)

    /**
     * One soft sweep of light across the focused card: a wide, feathered diagonal band, clipped to the card's own
     * rounded shape ([inset] = the focus frame's padding, [radius] = the card's corner radius).
     */
    fun sweep(v: View, radius: Float, inset: Int) {
        val sh = Sheen(radius, inset)
        v.foreground = sh
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 900; interpolator = android.view.animation.PathInterpolator(0.4f, 0f, 0.2f, 1f)
            addUpdateListener { sh.p = it.animatedValue as Float; sh.invalidateSelf() }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: android.animation.Animator) { if (v.foreground === sh) v.foreground = null }
            })
            start()
        }
    }

    private class Sheen(private val radius: Float, private val inset: Int) : Drawable() {
        var p = 0f
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()
        private val clip = android.graphics.Path()
        override fun draw(canvas: Canvas) {
            rect.set(bounds); rect.inset(inset.toFloat(), inset.toFloat())
            val w = rect.width(); val band = w * 0.8f
            val x = rect.left - band + p * (w + band * 1.6f)
            // Feathered band, fading in and out as it crosses so it never "switches on" at an edge.
            val a = (Math.sin(p * Math.PI)).toFloat()
            fun col(al: Int) = (((al * a).toInt().coerceIn(0, 255)) shl 24) or 0xFFFFFF
            paint.shader = LinearGradient(x, rect.top, x + band, rect.bottom,
                intArrayOf(col(0), col(18), col(46), col(18), col(0)), floatArrayOf(0f, 0.3f, 0.5f, 0.7f, 1f), Shader.TileMode.CLAMP)
            clip.reset(); clip.addRoundRect(rect, radius, radius, android.graphics.Path.Direction.CW)
            canvas.save(); canvas.clipPath(clip); canvas.drawRect(rect, paint); canvas.restore()
        }
        override fun setAlpha(a: Int) {}
        override fun setColorFilter(cf: ColorFilter?) {}
        @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}

/** The spotlight image: tells the glass panels whenever its picture changes. */
class HeroImageView(c: Context) : ImageView(c) {
    override fun setImageDrawable(d: Drawable?) { super.setImageDrawable(d); Glass.art(d) }
}
