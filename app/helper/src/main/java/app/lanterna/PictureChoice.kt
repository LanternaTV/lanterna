package app.lanterna

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast

/**
 * Long-press of the quick-menu button: a small two-choice card, Brightness or Iris. Focus starts on Brightness;
 * ◀ ▶ to switch, OK to open XGIMI's own adjuster. Back or a moment of no input closes it.
 */
class PictureChoiceActivity : Activity() {
    private val h = Handler(Looper.getMainLooper())
    private val idle = Runnable { finish() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val c = this
        // A slim pill bar at the very bottom: two small choices side by side.
        val card = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            setPadding(Ui.dp(c, 6), Ui.dp(c, 6), Ui.dp(c, 6), Ui.dp(c, 6))
            background = Ui.pillShape(c, 0xE6101010.toInt(), 0x1FFFFFFF); clipChildren = false; clipToPadding = false
        }
        fun choice(id: String, icon: String, label: String): View {
            val inner = LinearLayout(c).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(Ui.dp(c, 16), 0, Ui.dp(c, 20), 0)
                addView(Ui.icon(c, icon, Color.WHITE, 20))
                addView(Ui.text(c, label, 15f, Color.WHITE, medium = true).apply { setPadding(Ui.dp(c, 8), 0, 0, 0) })
            }
            return Ui.focusFrame(c, inner, 9999, scale = 1f, innerOff = null,
                innerOn = Ui.pillShape(c, 0x33FFFFFF), ringColor = 0x00000000, ringDp = 0) { open(id) }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Ui.dp(c, 44) + Ui.dp(c, 10))
            }
        }
        val b = choice("brightness", "brightness", "Brightness")
        card.addView(b); card.addView(choice("iris", "iris", "Iris"))
        val root = FrameLayout(c).apply { clipChildren = false
            addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                .apply { bottomMargin = Ui.dp(c, 140) }) // clear of XGIMI's own bottom toast
        }
        setContentView(root)
        card.alpha = 0f; card.translationY = Ui.dp(c, 12).toFloat()
        card.animate().alpha(1f).translationY(0f).setDuration(180).setInterpolator(Motion.EMPHASIZED).start()
        b.requestFocus()
        h.postDelayed(idle, 8000)
    }

    private fun open(id: String) {
        val s = Shortcuts.find(this, id) ?: run { Ui.toast(this, "Not available"); return }
        val app = applicationContext
        finish()
        // XGIMI's pop-up opens over whatever was playing, once this card is gone.
        h.postDelayed({ s.launch(app)?.let { Toast.makeText(app, "${s.label}: $it", Toast.LENGTH_LONG).show() } }, 120)
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        h.removeCallbacks(idle); h.postDelayed(idle, 8000)
        return super.dispatchKeyEvent(e)
    }

    override fun finish() { h.removeCallbacks(idle); super.finish(); overridePendingTransition(0, android.R.anim.fade_out) }
}
