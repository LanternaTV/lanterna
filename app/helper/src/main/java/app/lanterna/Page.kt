package app.lanterna

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Base for all screens: a vertical, remote-friendly list built in code (no layouts, no libraries). */
abstract class Page : Activity() {
    protected lateinit var body: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(64), dp(43), dp(64), dp(32))
        }
        window.setBackgroundDrawable(Ui.background(this))
        setContentView(ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(body)
        })
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    fun refresh() {
        body.removeAllViews()
        build()
        // Put focus on the first button so the remote works straight away.
        body.post { firstFocusable(body)?.requestFocus() }
    }

    /** Fill [body]. Called on every resume so state shown is always current. */
    abstract fun build()

    fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    fun title(text: String) = text(text, 32f, Ui.TEXT, top = 0)
    fun heading(text: String) = text(text, 15f, Ui.PRIMARY, top = 24).apply { typeface = Ui.MEDIUM; letterSpacing = 0.04f }
    fun note(text: String) = text(text, 14f, Ui.SUBTLE, top = 6)

    private fun text(text: String, size: Float, color: Int, top: Int) = TextView(this).apply {
        this.text = text
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setPadding(0, dp(top), 0, dp(4))
        body.addView(this)
    }

    fun makeButton(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = Ui.MEDIUM
        setTextColor(Ui.TEXT)
        stateListAnimator = null
        setPadding(dp(20), dp(10), dp(20), dp(10))
        val off = Ui.glass(this@Page, 12)
        val on = Ui.glass(this@Page, 12, Ui.GLASS_FOCUS, Ui.PRIMARY).apply { setStroke(dp(3), Ui.PRIMARY) }
        background = off
        setOnFocusChangeListener { v, f -> v.background = if (f) on else off }
        setOnClickListener { onClick() }
    }

    fun button(text: String, onClick: () -> Unit) = makeButton(text, onClick).also {
        body.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
    }

    fun row(vararg buttons: Pair<String, () -> Unit>) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        buttons.forEach { (t, f) -> addView(makeButton(t, f), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(10); topMargin = dp(6) }) }
        body.addView(this)
    }

    fun grid(columns: Int, items: List<Pair<String, () -> Unit>>) = GridLayout(this).apply {
        columnCount = columns
        items.forEach { (t, f) ->
            addView(makeButton(t, f), GridLayout.LayoutParams().apply {
                width = dp(220); setMargins(dp(4), dp(4), dp(4), dp(4))
            })
        }
        body.addView(this)
    }

    fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    /** Show an error dialog if [error] is non-null, else a short confirmation. */
    fun report(error: String?, ok: String) {
        if (error == null) toast(ok)
        else AlertDialog.Builder(this).setTitle("Didn't work").setMessage(error).setPositiveButton("OK", null).show()
    }

    private fun firstFocusable(v: View): View? {
        if (v.isFocusable && v is Button) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) firstFocusable(v.getChildAt(i))?.let { return it }
        return null
    }
}
