package app.lanterna

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.LocaleList
import android.os.SystemClock
import android.util.TypedValue
import android.view.KeyEvent
import android.widget.TextView

// (HomeActivity now lives in Launcher.kt — the polished Lanterna launcher.)

// ================================================================ Language

class LanguageActivity : Page() {
    override fun build() {
        title("Language")
        note("Current system language: ${Locales.current().toLanguageTags()}")

        heading("Open XGIMI's hidden language page  (no adb needed)")
        note("Your firmware has a Chinese/English switch inside XGIMI's settings, just hidden from the menu. Try these in order — one should land on a page with 中文 / English. Pick English (英语).")
        button("Try A — language (single page)") { report(XgimiSettings.openNode(this, "com.xgimi.settings.language", "page3"), "Trying A…") }
        button("Try B — language short (single page)") { report(XgimiSettings.openNode(this, "language", "page3"), "Trying B…") }
        button("Try C — language node 'civ' page") { report(XgimiSettings.openNode(this, "com.xgimi.settings.language.civ_en_us", "page3"), "Trying C…") }
        button("Try D — general then language") { report(XgimiSettings.openPage(this, "Settings://com.xgimi.settings.general/general"), "Opened general — look for 语言") }

        heading("Fallback: our own switch  (needs the adb permission, which this firmware blocks)")
        note("Saved original (for undo): ${Locales.original(this) ?: "nothing changed yet"}")
        if (!Locales.canChange(this)) note("⚠ CHANGE_CONFIGURATION not granted — use XGIMI's page above instead.")
        listOf("English (US)" to "en-US", "中文 简体 (Chinese)" to "zh-CN").forEach { (label, tag) ->
            button(label) { report(Locales.set(this, LocaleList.forLanguageTags(tag)), "Language set to $label"); refresh() }
        }
        button("Restore original language") { report(Locales.restore(this), "Original language restored"); refresh() }
    }
}

// ================================================================ Remote buttons

class KeysActivity : Page() {
    override fun build() {
        title("Remote buttons")
        val enabled = A11y.isEnabled(this)
        note("Key remapper: " + when {
            A11y.isRunning() -> "ON"
            enabled -> "enabled, starting…"
            else -> "OFF"
        })
        val paused = Store.prefs(this).getBoolean(KeyRemapService.PAUSED, false)
        if (paused) note("Paused: all buttons work as normal.")
        row(
            (if (enabled) "Turn remapper off" else "Turn remapper on") to {
                report(A11y.setEnabled(this, !enabled), if (enabled) "Remapper off" else "Remapper on"); refresh()
            },
            (if (paused) "Resume" else "Pause") to {
                Store.prefs(this).edit().putBoolean(KeyRemapService.PAUSED, !paused).apply(); refresh()
            },
        )
        note("Hold time for long press: ${KeyRemapService.LONG_MS} ms. Arrow keys and OK can't be remapped (you need them to move around).")

        heading("Mappings")
        val rules = Rules.load(this).values.sortedBy { it.keyCode }
        if (rules.isEmpty()) note("None yet.")
        rules.forEach { r ->
            val text = "${keyName(r.keyCode)}  →  ${r.short.label}" + (r.long?.let { "   |  hold → ${it.label}" } ?: "")
            button(text) {
                AlertDialog.Builder(this).setTitle(keyName(r.keyCode))
                    .setItems(arrayOf("Change", "Delete")) { _, which ->
                        if (which == 0) pickActions(r.keyCode) else { Rules.remove(this, r.keyCode); refresh() }
                    }.show()
            }
        }
        button("+ Add mapping") { captureKey() }
    }

    private fun captureKey() {
        KeyRemapService.passThrough = true
        val dialog = AlertDialog.Builder(this)
            .setTitle("Press the remote button to remap")
            .setMessage("Arrows and OK keep working for moving around. Use the Cancel button to stop.")
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { KeyRemapService.passThrough = false }
            .create()
        dialog.setOnKeyListener { d, code, ev ->
            if (ev.action != KeyEvent.ACTION_UP || code in NAV_KEYS) return@setOnKeyListener false
            d.dismiss()
            pickActions(code)
            true
        }
        dialog.show()
    }

    private fun pickActions(code: Int) {
        val all = Actions.all(this)
        pick("${keyName(code)}: short press does…", all) { short ->
            pick("${keyName(code)}: hold does…", listOf(Action("none", "", "Same as short press")) + all.drop(1)) { long ->
                Rules.put(this, KeyRule(code, short, long.takeIf { it.type != "none" }))
                if (!A11y.isEnabled(this)) toast("Saved. Turn the remapper on to use it.")
                refresh()
            }
        }
    }

    private fun pick(title: String, actions: List<Action>, done: (Action) -> Unit) {
        AlertDialog.Builder(this).setTitle(title)
            .setItems(actions.map { it.label }.toTypedArray()) { _, i -> done(actions[i]) }
            .setNegativeButton("Cancel", null).show()
    }

    companion object {
        val NAV_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
        )

        fun keyName(code: Int) = KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_") + " ($code)"
    }
}

// ================================================================ Button tester

/** Shows what every remote button sends, so we know what can be remapped. Press Back twice quickly to leave. */
class KeyTestActivity : Page() {
    private val log = ArrayDeque<String>()
    private lateinit var out: TextView
    private var lastBack = 0L

    override fun build() {
        title("Button tester")
        note("Press each remote button. Buttons that never show up here are handled by the firmware first and can't be remapped. Press Back twice quickly to leave.")
        out = note(log.joinToString("\n").ifEmpty { "Waiting for a button…" })
    }

    override fun onResume() {
        KeyRemapService.passThrough = true
        super.onResume()
    }

    override fun onPause() {
        KeyRemapService.passThrough = false
        super.onPause()
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        val line = "${if (e.action == KeyEvent.ACTION_DOWN) "down" else "up  "}  ${KeysActivity.keyName(e.keyCode)}" +
            "  scan=${e.scanCode}  repeat=${e.repeatCount}  device=${e.device?.name ?: e.deviceId}"
        log.addFirst(line)
        while (log.size > 20) log.removeLast()
        out.text = log.joinToString("\n")
        if (e.keyCode == KeyEvent.KEYCODE_BACK && e.action == KeyEvent.ACTION_UP) {
            val now = SystemClock.uptimeMillis()
            if (now - lastBack < 800) finish()
            lastBack = now
        }
        return true
    }
}

// ================================================================ Undo & safety

class UndoActivity : Page() {
    override fun build() {
        title("Undo & safety")
        note("Everything this app changed, with a way back. Undo here before uninstalling: uninstalling alone doesn't restore the language.")

        heading("System language")
        note("Now: ${Locales.current().toLanguageTags()}   Original: ${Locales.original(this) ?: "not changed by this app"}")
        if (Locales.original(this) != null) button("Restore original language") {
            report(Locales.restore(this), "Original language restored"); refresh()
        }

        heading("Home button")
        note("Home opens: ${HomeRole.currentHome(this)}.  Our home option: ${if (HomeRole.aliasOn(this)) "offered" else "off"}")
        if (HomeRole.aliasOn(this)) {
            button("Give Home back to XGIMI") {
                HomeRole.setAlias(this, false)
                toast("Done. If Android asks which app to use for Home, pick XGIMI and 'Always'.")
                HomeRole.showChooser(this)
            }
        } else {
            button("Use this app as Home") {
                HomeRole.setAlias(this, true)
                toast("Pick Lanterna and 'Always' (始终) in the next window.")
                HomeRole.showChooser(this)
            }
        }

        heading("Remote buttons")
        val n = Rules.load(this).size
        note("Remapper: ${if (A11y.isEnabled(this)) "on" else "off"}, $n mapping(s)")
        if (A11y.isEnabled(this)) button("Turn remapper off") { report(A11y.setEnabled(this, false), "Remapper off"); refresh() }
        if (n > 0) button("Delete all mappings") { Rules.save(this, emptyList()); refresh() }

        heading("Permissions")
        note("Change language: ${if (Locales.canChange(this)) "granted" else "not granted"}")
        note("Turn remapper on/off: ${if (A11y.canToggle(this)) "granted" else "not granted"}")
        note("Lanterna only connects to the services you set up (TMDB, Trakt, Groq, Google, Open-Meteo, picture sources). It turns on local ADB only for the steps that need it.")
    }
}
