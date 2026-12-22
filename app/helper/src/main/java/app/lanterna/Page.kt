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
        // Same plain black as Settings, so opening a page from Settings doesn't look like switching apps.
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.BLACK))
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
        // Keep the remote on the same button after a refresh. Found by its label (tag), not its position: a button
        // that appears or disappears above it used to shift focus onto a different one (e.g. "Start over").
        val f = currentFocus
        val tag = f?.tag as? String
        val before = buttons(body)
        val was = before.indexOf(f)
        body.removeAllViews()
        build()
        body.post {
            val all = buttons(body)
            val same = if (tag == null) null else all.withIndex().filter { it.value.tag == tag }.minByOrNull { Math.abs(it.index - was) }?.value
            // Not found by name: a relabelled toggle keeps its place; a button that went away hands focus to the one
            // above it, never to the next one (which may be an action the user didn't aim at).
            val near = if (was < 0) null else if (all.size < before.size) all.getOrNull((was - 1).coerceAtLeast(0)) else all.getOrNull(was)
            (same ?: near ?: firstFocusable(body))?.requestFocus()
        }
    }

    /** Every focusable in the page, in order (buttons and focus frames alike). */
    private fun buttons(v: View, out: MutableList<View> = mutableListOf()): List<View> {
        if (v.isFocusable && (v is Button || v.tag is String)) out += v
        if (v is ViewGroup) for (i in 0 until v.childCount) buttons(v.getChildAt(i), out)
        return out
    }

    /** Fill [body]. Called on every resume so state shown is always current. */
    abstract fun build()

    fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    fun title(text: String) = text(text, 32f, Ui.TEXT, top = 0)
    fun heading(text: String) = text(text.uppercase(), 12f, 0xFF8C8C8C.toInt(), top = 24).apply { typeface = Ui.MEDIUM; letterSpacing = 0.12f }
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
        tag = text // focus comes back to it by name after a refresh
        isAllCaps = false
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = Ui.MEDIUM
        setTextColor(Ui.TEXT)
        stateListAnimator = null
        setPadding(dp(20), dp(10), dp(20), dp(10))
        val off = Ui.glass(this@Page, 12)
        val on = Ui.glass(this@Page, 12, Ui.GLASS_FOCUS, Color.WHITE).apply { setStroke(dp(2), Color.WHITE) }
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

    fun toast(msg: String) = L.toast(this, msg, Toast.LENGTH_LONG).show()

    /** Show an error dialog if [error] is non-null, else a short confirmation. */
    fun report(error: String?, ok: String) {
        if (error == null) toast(ok)
        else L.Builder(this).setTitle("Didn't work").setMessage(error).setPositiveButton("OK", null).show()
    }

    private fun firstFocusable(v: View): View? {
        if (v.isFocusable && v is Button) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) firstFocusable(v.getChildAt(i))?.let { return it }
        return null
    }
}
