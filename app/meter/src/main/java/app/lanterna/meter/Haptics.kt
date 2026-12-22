package app.lanterna.meter

import android.content.Context
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.VibrationEffect.Composition.PRIMITIVE_CLICK
import android.os.VibrationEffect.Composition.PRIMITIVE_LOW_TICK
import android.os.VibrationEffect.Composition.PRIMITIVE_QUICK_FALL
import android.os.VibrationEffect.Composition.PRIMITIVE_QUICK_RISE
import android.os.VibrationEffect.Composition.PRIMITIVE_SLOW_RISE
import android.os.VibrationEffect.Composition.PRIMITIVE_SPIN
import android.os.VibrationEffect.Composition.PRIMITIVE_THUD
import android.os.VibrationEffect.Composition.PRIMITIVE_TICK
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.View

/**
 * A distinct feel for each kind of press, built from the vibrator's composition primitives (Android 11+: click,
 * tick, low tick, thud, spin, quick/slow rise, quick fall) where the phone has them, else its predefined effects,
 * else the view's standard haptic feedback. Played as touch feedback, so the phone's own touch-vibration setting
 * (off / intensity) still applies.
 */
class Haptics(c: Context, private val fallbackView: () -> View?) {
    private val vib: Vibrator? = if (Build.VERSION.SDK_INT >= 31) c.getSystemService(VibratorManager::class.java)?.defaultVibrator
        else @Suppress("DEPRECATION") c.getSystemService(Vibrator::class.java)
    private val all = intArrayOf(PRIMITIVE_CLICK, PRIMITIVE_TICK, PRIMITIVE_LOW_TICK, PRIMITIVE_THUD, PRIMITIVE_SPIN, PRIMITIVE_QUICK_RISE, PRIMITIVE_SLOW_RISE, PRIMITIVE_QUICK_FALL)
    private val has: Set<Int> = runCatching {
        if (Build.VERSION.SDK_INT >= 30 && vib?.hasVibrator() == true) all.filterIndexed { i, _ -> vib.arePrimitivesSupported(*all)[i] }.toSet() else emptySet()
    }.getOrDefault(emptySet())
    private val attrs = if (Build.VERSION.SDK_INT >= 33) VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH) else null

    /** (primitive, scale 0–1, delay ms before it) … ; falls back to [fallback] (a HapticFeedbackConstants value). */
    private fun play(fallback: Int, vararg p: Triple<Int, Float, Int>) {
        val v = vib
        if (v != null && Build.VERSION.SDK_INT >= 30 && p.all { it.first in has }) {
            val comp = VibrationEffect.startComposition()
            p.forEach { (prim, scale, delay) -> comp.addPrimitive(prim, scale.coerceIn(0f, 1f), delay) }
            runCatching { if (attrs != null) v.vibrate(comp.compose(), attrs) else @Suppress("DEPRECATION") v.vibrate(comp.compose()) }.onSuccess { return }
        }
        fallbackView()?.performHapticFeedback(fallback)
    }
    private fun t(prim: Int, scale: Float, delay: Int = 0) = Triple(prim, scale, delay)

    /** An arrow: a crisp, light tick. */
    fun step() = play(HapticFeedbackConstants.CLOCK_TICK, t(PRIMITIVE_TICK, 0.75f))
    /** An arrow repeating while held: lighter, so a long run doesn't buzz. */
    fun repeat() = play(HapticFeedbackConstants.CLOCK_TICK, t(PRIMITIVE_LOW_TICK, 0.55f))
    /** Halfway to the next swipe step: a faint notch you can feel coming. */
    fun detent() = play(HapticFeedbackConstants.CLOCK_TICK, t(PRIMITIVE_LOW_TICK, 0.22f))
    /** Finger lands on OK (the button going down)… */
    fun pressIn() = play(HapticFeedbackConstants.VIRTUAL_KEY, t(PRIMITIVE_LOW_TICK, 0.35f))
    /** …and OK fires (the button coming back up): a firm click. */
    fun ok() = play(HapticFeedbackConstants.CONFIRM, t(PRIMITIVE_CLICK, 1f))
    /** Back: a short falling sweep ending in a tick, so it feels like stepping back. */
    fun back() = play(HapticFeedbackConstants.VIRTUAL_KEY, t(PRIMITIVE_QUICK_FALL, 0.55f), t(PRIMITIVE_TICK, 0.5f, 10))
    /** Home: a rise into a full click. */
    fun home() = play(HapticFeedbackConstants.LONG_PRESS, t(PRIMITIVE_QUICK_RISE, 0.45f), t(PRIMITIVE_CLICK, 0.9f, 10))
    /** Play / pause: a double click. */
    fun playPause() = play(HapticFeedbackConstants.CONFIRM, t(PRIMITIVE_CLICK, 0.8f), t(PRIMITIVE_CLICK, 0.5f, 70))
    /** Seek: a quick triple tick (several seconds at once). */
    fun seek() = play(HapticFeedbackConstants.CLOCK_TICK, t(PRIMITIVE_TICK, 0.6f), t(PRIMITIVE_TICK, 0.45f, 35), t(PRIMITIVE_TICK, 0.3f, 35))
    /** Volume: a brighter tick going up, a deeper one going down. */
    fun volume(up: Boolean) = play(HapticFeedbackConstants.CLOCK_TICK, if (up) t(PRIMITIVE_TICK, 0.55f) else t(PRIMITIVE_LOW_TICK, 0.8f))
    /** Mute: a soft thud. */
    fun mute() = play(HapticFeedbackConstants.LONG_PRESS, t(PRIMITIVE_THUD, 0.5f))
    /** A held press that just turned into Back (swipe surface): building up, then the back sweep. */
    fun longPress() = play(HapticFeedbackConstants.LONG_PRESS, t(PRIMITIVE_QUICK_RISE, 0.5f), t(PRIMITIVE_QUICK_FALL, 0.6f, 20))
    /** An ordinary button (quick panel, keyboard, menu). */
    fun button() = play(HapticFeedbackConstants.VIRTUAL_KEY, t(PRIMITIVE_CLICK, 0.6f))
    /** Something appeared that wants you (the projector's text box): a gentle rise. */
    fun attention() = play(HapticFeedbackConstants.CONFIRM, t(PRIMITIVE_QUICK_RISE, 0.4f), t(PRIMITIVE_TICK, 0.6f, 40))
    /** Voice starts listening: a slow swell. */
    fun listen() = play(HapticFeedbackConstants.LONG_PRESS, t(PRIMITIVE_SLOW_RISE, 0.5f))
    /** Switching clickpad / swipe surface: a spin. */
    fun swap() = play(HapticFeedbackConstants.CONFIRM, t(PRIMITIVE_SPIN, 0.5f))
    /** Done (text sent with Go, a command understood). */
    fun done() = play(HapticFeedbackConstants.CONFIRM, t(PRIMITIVE_TICK, 0.5f), t(PRIMITIVE_CLICK, 0.8f, 60))
    /** The projector didn't take it (unreachable, or an error): two low thuds. */
    fun error() = play(HapticFeedbackConstants.REJECT, t(PRIMITIVE_THUD, 0.45f), t(PRIMITIVE_THUD, 0.35f, 60))

    /** The feel for a remote key. */
    fun forKey(k: String, repeat: Boolean = false) = when (k) {
        "up", "down", "left", "right" -> if (repeat) repeat() else step()
        "ok", "enter" -> ok()
        "back" -> back()
        "home" -> home()
        "playpause" -> playPause()
        "rew", "ff", "prev", "next" -> seek()
        "volup" -> volume(true)
        "voldown" -> volume(false)
        "mute" -> mute()
        else -> button()
    }
}
