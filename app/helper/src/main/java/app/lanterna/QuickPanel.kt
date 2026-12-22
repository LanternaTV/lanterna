package app.lanterna

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.KeyEvent
import android.widget.ImageView
import android.media.AudioManager
import android.media.tv.TvInputManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * English quick panel — the floating frosted sheet.
 * Everything here is a standard Android API (volume, sleep via the accessibility service) or
 * opens XGIMI's own pop-up through the same exported SettingService call XGIMI's home uses —
 * nothing is written into XGIMI's settings by us. Opened from Home (Menu key / tune button) or any
 * app via a remapped key. Translucent over whatever is playing: no blur, static drawables only.
 */
class QuickPanelActivity : Activity() {
    /** The panel itself (MetroQuick.kt): flat in the Metro layout, the glass look in every other layout. */
    private lateinit var panel: MetroQuick

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        panel = MetroQuick(this, material = !Metro.on(this)).also { setContentView(it.root); it.open() }
    }

    /** An XGIMI pop-up opened from the panel takes the remote; the panel comes back when it closes. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        panel.windowFocus(hasFocus)
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean = panel.key(e) || super.dispatchKeyEvent(e)
}

/** Volume slider from the design: track, green fill, tall thumb. Draws only when the value changes. */
class VolumeBar(c: Context) : View(c) {
    private var frac = 0f
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2C2C2C.toInt() }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF2F2F2.toInt() }
    private val r = RectF()

    fun set(f: Float) { if (f != frac) { frac = f.coerceIn(0f, 1f); invalidate() } }

    override fun onDraw(cv: Canvas) {
        val h = height.toFloat(); val w = width.toFloat()
        val th = h * 0.4f; val thumbW = h * 0.3f
        val y0 = (h - th) / 2
        r.set(0f, y0, w, y0 + th); cv.drawRoundRect(r, th / 2, th / 2, track)
        val x = thumbW / 2 + (w - thumbW) * frac
        r.set(0f, y0, x, y0 + th); cv.drawRoundRect(r, th / 2, th / 2, fill)
        r.set(x - thumbW / 2, 0f, x + thumbW / 2, h); cv.drawRoundRect(r, thumbW / 2, thumbW / 2, fill)
    }
}

/** HDMI inputs, read from Android's TV input framework (no permission needed). */
object Inputs {
    private fun inputId(c: Context, n: Int): String? = runCatching {
        c.getSystemService(TvInputManager::class.java).tvInputList
            .firstOrNull { it.parentId.isNullOrEmpty() && it.id.contains("Hdmi${n}TvInputService") }?.id
    }.getOrNull()

    /** Status line for an HDMI shortcut tile, or null for other shortcuts. */
    fun status(c: Context, shortcutId: String): String? {
        val n = when (shortcutId) { "hdmi1" -> 1; "hdmi2" -> 2; else -> return null }
        val id = inputId(c, n) ?: return null
        return when (runCatching { c.getSystemService(TvInputManager::class.java).getInputState(id) }.getOrNull()) {
            TvInputManager.INPUT_STATE_CONNECTED -> "● connected"
            TvInputManager.INPUT_STATE_CONNECTED_STANDBY -> "no signal"
            TvInputManager.INPUT_STATE_DISCONNECTED -> "nothing plugged in"
            else -> null
        }
    }
}

/**
 * Sleep timer. "Sleep" = the accessibility global action LOCK_SCREEN, which asks the power
 * manager to go to sleep (on this projector: standby, same as a short press of Power).
 * Uses our key-remapper accessibility service; turns it on if needed (we hold WRITE_SECURE_SETTINGS).
 */
object SleepTimer {
    private const val ACTION = "app.lanterna.SLEEP"
    private const val AT = "sleep_at"

    private fun pending(c: Context) = PendingIntent.getBroadcast(
        c, 1, Intent(ACTION).setClass(c, SleepReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun set(c: Context, minutes: Int) {
        val at = System.currentTimeMillis() + minutes * 60_000L
        // Inexact window (exact alarms need a special permission); a minute either way is fine for a sleep timer.
        c.getSystemService(AlarmManager::class.java).setWindow(AlarmManager.RTC_WAKEUP, at, 60_000L, pending(c))
        Store.prefs(c).edit().putLong(AT, at).apply()
    }

    fun cancel(c: Context) {
        c.getSystemService(AlarmManager::class.java).cancel(pending(c))
        Store.prefs(c).edit().remove(AT).apply()
    }

    fun remainingMinutes(c: Context): Long? {
        val at = Store.prefs(c).getLong(AT, 0L)
        val left = at - System.currentTimeMillis()
        return if (at == 0L || left <= 0) null else (left + 59_999) / 60_000
    }

    fun sleepNow(c: Context, attempt: Int = 0) {
        val svc = KeyRemapService.instance
        if (svc != null) {
            if (!svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN))
                L.toast(c, "Sleep failed — press Power on the remote", Toast.LENGTH_LONG).show()
            return
        }
        if (attempt == 0) A11y.setEnabled(c, true)
        if (attempt < 6) Handler(Looper.getMainLooper()).postDelayed({ sleepNow(c, attempt + 1) }, 500)
        else L.toast(c, "Sleep needs the key remapper service; turn it on in Home settings → Remote buttons", Toast.LENGTH_LONG).show()
    }
}

class SleepReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Store.prefs(c).edit().remove("sleep_at").apply()
        val done = goAsync()
        SleepTimer.sleepNow(c.applicationContext)
        Handler(Looper.getMainLooper()).postDelayed({ done.finish() }, 4_000)
    }
}
