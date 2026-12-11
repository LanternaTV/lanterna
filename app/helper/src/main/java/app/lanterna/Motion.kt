package app.lanterna

import android.app.Activity
import android.content.Context
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.view.View
import android.view.animation.Interpolator
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import org.json.JSONObject

/**
 * How Home moves (Settings → Look). "classic" is exactly how Lanterna looked and moved before these options existed.
 *  - classic: 200 ms focus zoom, plain fades (the original look)
 *  - smooth: Material "emphasized" easing, longer softer fades, the spotlight text glides in, rows rise in when you come back
 *  - cinematic: smooth + the spotlight artwork settles in with a slow push, and the focused card swings in from the side you moved
 *  - off: no animation at all (fastest)
 * Everything is a one-shot animation on a key press: nothing runs while Home sits idle (keeps the GPU cool).
 */
object Motion {
    const val KEY = "ui_motion"
    const val FOCUS = "ui_focus_style"
    val STYLES = linkedMapOf("classic" to "Classic (original)", "smooth" to "Smooth", "cinematic" to "Cinematic", "off" to "Off (fastest)")
    val FOCUS_STYLES = linkedMapOf("ring" to "Ring (original)", "glow" to "Soft green glow", "lift" to "Lift (bigger, no outline)")

    fun style(c: Context): String = Store.prefs(c).getString(KEY, "classic") ?: "classic"
    fun focusStyle(c: Context): String = Store.prefs(c).getString(FOCUS, "ring") ?: "ring"
    fun set(c: Context, key: String, v: String) = Store.prefs(c).edit().putString(key, v).apply()

    /** Material 3 easing: emphasized-decelerate for things arriving, standard for the original look. */
    val EMPHASIZED: Interpolator = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)
    private val SWING = OvershootInterpolator(0.8f)

    fun focusMs(c: Context) = when (style(c)) { "off" -> 0L; "smooth" -> 260L; "cinematic" -> 300L; else -> 200L }
    fun easing(c: Context): Interpolator = if (style(c) == "classic") Ui.EASE else EMPHASIZED
    fun fadeMs(c: Context) = when (style(c)) { "off" -> 0L; "smooth" -> 420L; "cinematic" -> 560L; else -> 260L }
    fun fancy(c: Context) = style(c) == "smooth" || style(c) == "cinematic"

    /** Last horizontal move on Home: -1 left, 1 right (for the cinematic swing). */
    @Volatile var lastDx = 0

    /** The focus outline for a card, per focus style (null = no outline). */
    fun focusDrawable(c: Context, radiusDp: Int, ringColor: Int, ringDp: Int): Drawable? = if (HomePrefs.glass(c) && focusStyle(c) == "ring" && HomePrefs.cinema(c)) Glass.focusRim(c, radiusDp) else when (focusStyle(c)) {
        "lift" -> null
        "glow" -> GlowDrawable(Ui.PRIMARY, Ui.dp(c, 5), Ui.dp(c, radiusDp).toFloat(), Ui.dp(c, 14).toFloat())
        else -> GradientDrawable().apply { cornerRadius = Ui.dp(c, radiusDp + 5).toFloat(); setStroke(Ui.dp(c, ringDp), ringColor) }
    }

    fun focusScale(c: Context, base: Float) = if (base != 1f && focusStyle(c) == "lift") base + 0.05f else base

    /** A hardware layer would clip the glow (it spills outside the card) while animating. */
    private fun spills(c: Context) = focusStyle(c) == "glow" || (focusStyle(c) == "ring" && HomePrefs.glass(c) && HomePrefs.cinema(c))
    private fun layerOk(c: Context) = !spills(c)

    /** Focus change on a card. */
    fun focus(v: View, on: Boolean, scale: Float, radiusDp: Int = 12) {
        val c = v.context
        val s = if (on) focusScale(c, scale) else 1f
        val ms = focusMs(c)
        v.animate().cancel()
        if (ms == 0L) { v.scaleX = s; v.scaleY = s; v.rotationY = 0f; return }
        if (on && style(c) == "cinematic" && lastDx != 0 && spills(c)) {
            // Glow spills outside the card, and a 3D tilt would draw the card in a clipped layer (cutting the glow off):
            // slide in from the side instead.
            v.translationX = -lastDx * 18f * c.resources.displayMetrics.density
            v.animate().scaleX(s).scaleY(s).translationX(0f).rotationY(0f).setDuration(ms + 120).setInterpolator(SWING).start()
        } else if (on && style(c) == "cinematic" && lastDx != 0) {
            val cd = v.cameraDistance
            v.cameraDistance = 9000 * c.resources.displayMetrics.density
            v.rotationY = -lastDx * 7f
            v.animate().scaleX(s).scaleY(s).rotationY(0f).setDuration(ms + 120).setInterpolator(SWING).also { if (layerOk(c)) it.withLayer() }
                .withEndAction { v.cameraDistance = cd }.start()
        } else {
            v.animate().scaleX(s).scaleY(s).rotationY(0f).translationX(0f).setDuration(ms).setInterpolator(easing(c)).also { if (layerOk(c)) it.withLayer() }.start()
        }
    }

    /** Spotlight text glides up into place, one line after another. */
    fun reveal(c: Context, vararg views: View) {
        if (!fancy(c)) return
        val d = Ui.dp(c, 14).toFloat()
        views.forEachIndexed { i, v ->
            v.animate().cancel(); v.alpha = 0f; v.translationY = d
            v.animate().alpha(1f).translationY(0f).setStartDelay(i * 45L).setDuration(380).setInterpolator(EMPHASIZED).start()
        }
    }

    /** Coming back to Home: the rows rise in, staggered. */
    fun enter(c: Context, views: List<View>) {
        if (!fancy(c)) return
        val d = Ui.dp(c, 28).toFloat()
        views.forEachIndexed { i, v ->
            val to = v.alpha.takeIf { it > 0f } ?: 1f // keep a dimmed row dimmed
            v.animate().cancel(); v.alpha = 0f; v.translationY = d
            v.animate().alpha(to).translationY(0f).setStartDelay(60L + i * 60L).setDuration(460).setInterpolator(EMPHASIZED).start()
        }
    }

    /** Artwork arriving: [settle] > 1 starts slightly zoomed and pushes back (cinematic). */
    fun artIn(c: Context, v: View) {
        val ms = fadeMs(c)
        v.animate().cancel()
        if (ms == 0L) { v.alpha = 1f; return }
        if (style(c) == "cinematic" && v.width > c.resources.displayMetrics.widthPixels / 2) {
            // Grow from the bottom-left corner: the zoom spills off the top and right of the screen, never past the
            // black fades on the left and bottom (which showed as a hard vertical edge beside the title).
            v.pivotX = 0f; v.pivotY = v.height.toFloat()
            v.scaleX = 1.07f; v.scaleY = 1.07f
            v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(1400).setInterpolator(EMPHASIZED).start() }
        else v.animate().alpha(1f).setDuration(ms).setInterpolator(easing(c)).start()
    }

    /** Lanterna's own screens (Settings, quick panel, picker) open with a soft fade-and-zoom instead of a cut. */
    fun screenIn(a: Activity) {
        if (!fancy(a) || android.os.Build.VERSION.SDK_INT < 34) return
        runCatching {
            a.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_OPEN, R.anim.rs_enter, R.anim.rs_hold)
            a.overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, R.anim.rs_hold, R.anim.rs_exit)
        }
    }
}

/**
 * "Default setup": a saved copy of how Home looks and is arranged (layout, theme, app rows, favourites, remote buttons,
 * motion). The first start of this version saves the current setup as the default, so it can always be brought back.
 */
object DefaultSetup {
    private const val SNAP = "setup_default_snapshot"
    private val KEYS = listOf("home_cinema", "theme", "theme_v2", "layout_favs", "layout_known_apps", "favs_add_xgimi_quick",
        "show_hints", "show_inputs", "open_last_on_wake", "key_rules", "layout_hidden", "layout_renamed", "layout_app_order", "home_layout", "ui_style", Motion.KEY, Motion.FOCUS)

    fun ensure(c: Context) { if (!Store.prefs(c).contains(SNAP)) save(c) }

    fun save(c: Context) {
        val p = Store.prefs(c).all
        val o = JSONObject().put("saved", System.currentTimeMillis())
        val v = JSONObject()
        KEYS.forEach { k -> p[k]?.let { x -> v.put(k, JSONObject().put("t", typeOf(x)).put("v", if (x is Set<*>) org.json.JSONArray(x.toList()) else x)) } }
        o.put("prefs", v)
        Store.prefs(c).edit().putString(SNAP, o.toString()).apply()
    }

    fun savedAt(c: Context): Long = runCatching { JSONObject(Store.prefs(c).getString(SNAP, "")!!).optLong("saved") }.getOrDefault(0L)

    /** Puts the saved setup back. Settings not in it go back to their built-in defaults. */
    fun restore(c: Context): Boolean {
        val o = runCatching { JSONObject(Store.prefs(c).getString(SNAP, "")!!).getJSONObject("prefs") }.getOrNull() ?: return false
        val e = Store.prefs(c).edit()
        KEYS.forEach { k ->
            val x = o.optJSONObject(k)
            if (x == null) e.remove(k) else when (x.optString("t")) {
                "b" -> e.putBoolean(k, x.getBoolean("v")); "i" -> e.putInt(k, x.getInt("v")); "l" -> e.putLong(k, x.getLong("v"))
                "f" -> e.putFloat(k, x.getDouble("v").toFloat())
                "set" -> e.putStringSet(k, x.getJSONArray("v").let { a -> (0 until a.length()).map { a.getString(it) }.toSet() })
                else -> e.putString(k, x.getString("v"))
            }
        }
        e.apply()
        runCatching { KeyRemapService.instance?.reload() }
        return true
    }

    private fun typeOf(x: Any) = when (x) { is Boolean -> "b"; is Int -> "i"; is Long -> "l"; is Float -> "f"; is Set<*> -> "set"; else -> "s" }
}

/**
 * Soft coloured light around the focused card (no hard outline). [inset] = the focus frame's padding, so the glow
 * hugs the card itself; it spills outside the frame (parents don't clip). Hardware-blurred (API 28+), drawn only on focus.
 */
class GlowDrawable(color: Int, private val inset: Int, private val corner: Float, blur: Float, private val glowAlpha: Int = 200, rimAlpha: Int = 160) : Drawable() {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color; alpha = glowAlpha; maskFilter = android.graphics.BlurMaskFilter(blur, android.graphics.BlurMaskFilter.Blur.OUTER)
    }
    private val rim = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE; strokeWidth = 1.5f; this.color = color; alpha = rimAlpha
    }
    private val r = android.graphics.RectF()
    override fun draw(canvas: android.graphics.Canvas) {
        r.set(bounds); r.inset(inset.toFloat(), inset.toFloat())
        canvas.drawRoundRect(r, corner, corner, paint)
        canvas.drawRoundRect(r, corner, corner, rim)
    }
    override fun setAlpha(a: Int) { paint.alpha = a * glowAlpha / 255 }
    override fun setColorFilter(cf: android.graphics.ColorFilter?) { paint.colorFilter = cf }
    @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
