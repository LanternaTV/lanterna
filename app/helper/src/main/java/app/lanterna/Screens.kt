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
        title("Projector's system language")
        val tag = Locales.current().toLanguageTags()
        note("Now: " + (if (tag.startsWith("zh")) "Chinese" else "English") + " ($tag). Lanterna already shows each of your apps in English; " +
            "this only changes XGIMI's own menus.")

        heading("XGIMI's hidden language switch")
        note("XGIMI's settings have a Chinese / English switch that is hidden from the menu. Try these in order until one opens a page with 中文 and English, then pick English.")
        button("Open the language switch") { report(XgimiSettings.openNode(this, "com.xgimi.settings.language", "page3"), "Opening…") }
        button("Try another way (2)") { report(XgimiSettings.openNode(this, "language", "page3"), "Opening…") }
        button("Try another way (3)") { report(XgimiSettings.openNode(this, "com.xgimi.settings.language.civ_en_us", "page3"), "Opening…") }
        button("Open XGIMI's General settings") { report(XgimiSettings.openPage(this, "Settings://com.xgimi.settings.general/general"), "Look for 语言 (Language)") }

        // Lanterna's own switch needs a permission this firmware doesn't give; only offered where it works.
        if (Locales.canChange(this)) {
            heading("Or switch it from here")
            listOf("English (US)" to "en-US", "中文 简体 (Chinese)" to "zh-CN").forEach { (label, tag2) ->
                button(label) { report(Locales.set(this, LocaleList.forLanguageTags(tag2)), "Language set to $label"); refresh() }
            }
        }
        if (Locales.original(this) != null) button("Back to the original language") { report(Locales.restore(this), "Original language restored"); refresh() }
    }
}

// ================================================================ Remote buttons

/**
 * What Lanterna knows about each model's remote. Remotes differ between XGIMI models (the RS30 Pro has Shortcut 1/2,
 * Pic mode, Focus, Source…; the RS 30 Ultra Max has two app buttons), so names that describe where a button sits and
 * default button changes are listed per model here. XGIMI's own key codes (Focus, Source…) are named for every model
 * in KeyNames; anything else gets Android's name, and the user can name a button themselves.
 */
object Remotes {
    /** XGIMI's model id (ro.xgimi.modelname), e.g. G0115 = RS 30 Ultra Max, G0171 = RS30 Pro Flagship. Empty elsewhere. */
    val model: String by lazy {
        runCatching { Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, "ro.xgimi.modelname") as String }
            .getOrDefault("")
    }

    class Remote(
        val buttons: Map<Int, String>,
        /** Where the Shortcut button sits, if this remote has one ("next to Menu"). */
        val shortcutWhere: String?,
        /** Default "this button opens that app" changes (code to package and label). */
        val appButtons: List<Pair<Int, Pair<String, String>>>,
    )

    private val KNOWN = mapOf(
        // RS 30 Ultra Max: two app buttons at the bottom, the Shortcut button next to Menu, mic button (F5).
        "G0115" to Remote(
            buttons = mapOf(2119 to "Left app button", 2126 to "Right app button"),
            shortcutWhere = "next to Menu",
            appButtons = listOf(2119 to ("org.smarttube.stable" to "App: SmartTube"), 2126 to ("com.nuvio.tv" to "App: Nuvio")),
        ),
        // RS30 Pro Flagship (from a user's recording, GitHub issue #1): Shortcut 1/2, no app buttons pressed, so no app
        // defaults. Its remote sends no key repeats while held (holds use timers, never repeatCount).
        "G0171" to Remote(buttons = emptyMap(), shortcutWhere = null, appButtons = emptyList()),
    )

    /** This projector's remote, if Lanterna knows it; null = names come from XGIMI / Android or from the user. */
    fun current(): Remote? = KNOWN[model]
}

/** Plain names for remote buttons (no key codes), and plain words for what a button does. */
object KeyNames {
    private const val PREF = "key_name_"

    /** The user's own name for a button (any remote). */
    fun setName(c: android.content.Context, code: Int, name: String?) =
        Store.prefs(c).edit().apply { if (name.isNullOrBlank()) remove(PREF + code) else putString(PREF + code, name.trim()) }.apply()

    fun userName(c: android.content.Context, code: Int): String? = Store.prefs(c).getString(PREF + code, null)

    /** The user's name, else this model's name, else XGIMI's / Android's name for the key, else "Button N". */
    fun name(c: android.content.Context, code: Int): String {
        userName(c, code)?.let { return it }
        val remote = Remotes.current()
        remote?.buttons?.get(code)?.let { return it }
        if (code > 0 && code == Rules.shortcutKeyCode()) return "Shortcut button" + (remote?.shortcutWhere?.let { " ($it)" } ?: "")
        return when (code) {
            // XGIMI's own key codes (the same numbers on every XGIMI model that has the button).
            2099 -> "Focus button"             // scan 87, FOCUS_AUTO
            2100 -> "Power button"             // scan 113, KPPOWER
            2115 -> "Source button"            // scan 430, SHORTCUT_SOURCE
            2310 -> "Picture mode button"      // scan 172, PICTURE_MODE
            2320 -> "Shortcut 1 button"        // scan 135, SHORTCUT_1
            2321 -> "Shortcut 2 button"        // scan 136, SHORTCUT_2
            2324 -> "Brightness button"        // scan 234, BRIGHTNESS
            KeyEvent.KEYCODE_F5, KeyEvent.KEYCODE_F3 -> "Mic button"
            KeyEvent.KEYCODE_MENU -> "Menu button"
            KeyEvent.KEYCODE_BACK -> "Back button"
            KeyEvent.KEYCODE_HOME -> "Home button"
            KeyEvent.KEYCODE_SETTINGS -> "Settings button"
            KeyEvent.KEYCODE_VOLUME_UP -> "Volume up"
            KeyEvent.KEYCODE_VOLUME_DOWN -> "Volume down"
            KeyEvent.KEYCODE_VOLUME_MUTE -> "Mute button"
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "Play / pause button"
            KeyEvent.KEYCODE_TV_INPUT -> "Input button"
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> "OK"
            KeyEvent.KEYCODE_DPAD_UP -> "Up"; KeyEvent.KEYCODE_DPAD_DOWN -> "Down"
            KeyEvent.KEYCODE_DPAD_LEFT -> "Left"; KeyEvent.KEYCODE_DPAD_RIGHT -> "Right"
            else -> {
                val raw = KeyEvent.keyCodeToString(code).removePrefix("KEYCODE_")
                if (raw.toIntOrNull() != null) "Button $code"
                else raw.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() } + " button"
            }
        }
    }

    /** True when the name is only a number: worth asking the user to name it. */
    fun unnamed(c: android.content.Context, code: Int) = name(c, code) == "Button $code"

    /** "opens SmartTube", "opens the Quick panel", "play / pause"… */
    fun does(a: Action?): String = when (a?.type) {
        null -> "its normal job"
        "none" -> "nothing (blocked)"
        "app" -> "opens " + a.label.removePrefix("App: ")
        "shortcut" -> "opens " + a.label.removePrefix("Shortcut: ")
        "media" -> a.label.removePrefix("Media: ").lowercase()
        "global" -> "goes " + a.label.lowercase().let { if (it == "back" || it == "home") it else "to $it" }
        else -> a.label.lowercase()
    }
}

/**
 * Remote buttons, for anyone: press the button you want to change, pick what it should do, done.
 * Shows what every changed button does; one-step undo and a reset back to Lanterna's defaults.
 */
class KeysActivity : Page() {
    override fun build() {
        title("Remote buttons")
        val enabled = A11y.isEnabled(this)
        val paused = Store.prefs(this).getBoolean(KeyRemapService.PAUSED, false)
        when {
            !enabled -> {
                note("Button changes are OFF: every button does its normal job. (Lanterna's key service is switched off.)")
                button("Turn button changes on") { report(A11y.setEnabled(this, true), "Button changes on"); refresh() }
            }
            paused -> {
                note("Paused: every button does its normal job for now.")
                button("Resume button changes") { Store.prefs(this).edit().putBoolean(KeyRemapService.PAUSED, false).apply(); refresh() }
            }
        }
        note("1 · Choose “Change a button”, then press that button on your remote.\n2 · Pick what a press should do.\n3 · If you like, also pick what holding it does.")
        if (Remotes.current() == null) note("Remotes differ between projector models, and Lanterna doesn't know every button of this one. " +
            "If a button shows a number instead of a name, open it and choose “Name this button”.")

        heading("Your buttons")
        val rules = Rules.load(this).values.sortedBy { KeyNames.name(this, it.keyCode) }
        if (rules.isEmpty()) note("No buttons changed — every button does its normal job.")
        rules.forEach { r ->
            button("${KeyNames.name(this, r.keyCode)}   ·   press: ${KeyNames.does(r.short)}" + (r.long?.let { "   ·   hold: ${KeyNames.does(it)}" } ?: "")) { options(r) }
        }
        button("+ Change a button") { capture() }

        heading("Undo & reset")
        if (Rules.canUndo(this)) button("Undo last change") { Rules.undo(this); toast("Undone"); refresh() }
        button("Back to Lanterna's defaults") {
            val defs = Rules.defaults(this)
            L.Builder(this).setTitle("Back to Lanterna's defaults?")
                .setMessage((if (defs.isEmpty()) "Lanterna has no default button changes for this remote, so every button goes back to its normal job."
                    else defs.joinToString("\n") { d -> "• ${KeyNames.name(this, d.keyCode)}: press ${KeyNames.does(d.short)}" + (d.long?.let { ", hold ${KeyNames.does(it)}" } ?: "") } +
                        "\n\nOther changed buttons go back to their normal job.") + " You can undo this.")
                .setPositiveButton("Reset") { _, _ -> Rules.remember(this); Rules.resetToDefaults(this); toast("Back to the defaults"); refresh() }
                .setNegativeButton("Cancel", null).show().focusCancel()
        }
        if (rules.isNotEmpty()) button("Every button back to its normal job") {
            L.Builder(this).setTitle("Undo every button change?").setMessage("All ${rules.size} changed buttons go back to their normal job. You can undo this.")
                .setPositiveButton("Undo all") { _, _ -> Rules.remember(this); Rules.save(this, emptyList()); toast("Every button does its normal job"); refresh() }
                .setNegativeButton("Cancel", null).show().focusCancel()
        }
        if (enabled && !paused) button("Pause button changes") { Store.prefs(this).edit().putBoolean(KeyRemapService.PAUSED, true).apply(); refresh() }
        note("Holding means keeping the button down for about half a second. Arrows, OK, Home and Power can't be changed.")
    }

    private fun options(r: KeyRule) {
        val name = KeyNames.name(this, r.keyCode)
        L.Builder(this).setTitle(name)
            .setItems(arrayOf("Change what a press does (now: ${KeyNames.does(r.short)})",
                "Change what holding does (now: ${r.long?.let { KeyNames.does(it) } ?: "nothing extra"})",
                "Name this button",
                "Back to its normal job")) { _, w ->
                when (w) {
                    0 -> choose("$name — a press should…", hold = false) { a -> if (a != null) save(KeyRule(r.keyCode, a, r.long), name) }
                    1 -> choose("$name — holding it should…", hold = true) { a -> save(KeyRule(r.keyCode, r.short, a), name) }
                    2 -> askName(r.keyCode) { refresh() }
                    else -> { Rules.remember(this); Rules.remove(this, r.keyCode); toast("$name does its normal job again"); refresh() }
                }
            }.setNegativeButton("Cancel", null).show()
    }

    /** The user's own name for a button: remotes differ between models, so Lanterna can't know every button. */
    private fun askName(code: Int, then: () -> Unit) {
        val input = android.widget.EditText(this).apply {
            setSingleLine(); hint = "e.g. Red button, Netflix button"
            setText(KeyNames.userName(this@KeysActivity, code) ?: "")
        }
        L.Builder(this).setTitle("Name this button")
            .setMessage("What does it say or show on your remote? Leave empty to use Lanterna's name.")
            .setView(android.widget.FrameLayout(this).apply { setPadding(dp(24), 0, dp(24), 0); addView(input) })
            .setPositiveButton("Save") { _, _ -> KeyNames.setName(this, code, input.text.toString()); then() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun save(rule: KeyRule, name: String) {
        if (KeyNames.unnamed(this, rule.keyCode)) toast("Tip: open it and choose “Name this button” so it's easy to find")
        Rules.remember(this); Rules.put(this, rule)
        toast("$name: press ${KeyNames.does(rule.short)}" + (rule.long?.let { ", hold ${KeyNames.does(it)}" } ?: ""))
        if (!A11y.isEnabled(this)) toast("Saved. Turn button changes on to use it.")
        refresh()
    }

    /** Waits for the button to change. Back cancels (it is never captured by accident). */
    private fun capture() {
        KeyRemapService.passThrough = true
        val dialog = L.Builder(this)
            .setTitle("Press the button you want to change")
            .setMessage("Press it once on your remote now.\n\nBack cancels. Arrows and OK can't be changed — you need them to move around.")
            .setNegativeButton("Cancel", null)
            .setOnDismissListener { KeyRemapService.passThrough = false; KeyRemapService.capture = null }
            .create()
        // Through the key service, so the pressed button is only read, not also run (Home or Settings would leave
        // this screen). Back, arrows and OK still reach the dialog. Without the service the listener below reads it.
        KeyRemapService.capture = { ev ->
            if (ev.keyCode == KeyEvent.KEYCODE_BACK || ev.keyCode in NAV_KEYS || !dialog.isShowing) false
            else {
                if (ev.action == KeyEvent.ACTION_UP) { dialog.dismiss(); picked(ev.keyCode) }
                true
            }
        }
        dialog.setOnKeyListener { d, code, ev ->
            if (code == KeyEvent.KEYCODE_BACK || code in NAV_KEYS) return@setOnKeyListener false
            if (ev.action != KeyEvent.ACTION_UP) return@setOnKeyListener true
            d.dismiss()
            picked(code)
            true
        }
        dialog.show()
    }

    private fun picked(code: Int) {
        val name = KeyNames.name(this, code)
        if (Voice.isVoiceKey(code) && Voice.enabled(this)) {
            L.Builder(this).setTitle(name)
                .setMessage("This is the mic button: while the voice button is on (Settings → Voice), holding it is for talking. Turn the voice button off there first to give it another job.")
                .setPositiveButton("OK", null).show()
            return
        }
        val existing = Rules.load(this)[code]
        if (existing != null) { options(existing); return }
        choose("$name — a press should…", hold = false) { picked ->
            val short = picked ?: return@choose
            Rules.remember(this); Rules.put(this, KeyRule(code, short, null))
            refresh()
            L.Builder(this).setTitle("$name: press ${KeyNames.does(short)}")
                .setItems(arrayOf("Done", "Also choose what holding it does")) { _, w ->
                    if (w == 1) choose("$name — holding it should…", hold = true) { long -> save(KeyRule(code, short, long), name) }
                }.show()
            if (!A11y.isEnabled(this)) toast("Saved. Turn button changes on to use it.")
        }
    }

    /** Short menu first (most-used choices), with apps / shortcuts / playback / system one step further. */
    private fun choose(title: String, hold: Boolean, done: (Action?) -> Unit) {
        val c = this
        val shortcuts = Shortcuts.available(c).filter { it.id !in setOf("keys") }
        val quick = shortcuts.firstOrNull { it.id == "quick_panel" }
        val top = mutableListOf<Pair<String, () -> Unit>>()
        if (hold) top += "Nothing extra (same as a press)" to { done(null) }
        top += "Open an app…" to { sub(title, Apps.list(c).map { Action("app", it.first, "App: ${it.second}") }, done) }
        if (quick != null) top += "Open the Quick panel" to { done(Action("shortcut", quick.id, "Shortcut: ${quick.label}")) }
        top += "Open a projector setting…" to { sub(title, shortcuts.filter { it.id != "quick_panel" }.map { Action("shortcut", it.id, "Shortcut: ${it.label}") }, done) }
        top += "Play / pause and other playback…" to { sub(title, Action.MEDIA, done) }
        top += "Back, Home and other system…" to { sub(title, Action.GLOBALS, done) }
        top += "Do nothing (block the button)" to { done(Action.NONE) }
        L.Builder(c).setTitle(title)
            .setItems(top.map { it.first }.toTypedArray()) { _, w -> top[w].second() }
            .setNegativeButton("Cancel", null).show()
    }

    private fun sub(title: String, list: List<Action>, done: (Action?) -> Unit) {
        if (list.isEmpty()) { toast("Nothing to choose here"); return }
        L.Builder(this).setTitle(title)
            .setItems(list.map { a -> a.label.substringAfter(": ") }.toTypedArray()) { _, i -> done(list[i]) }
            .setNegativeButton("Cancel", null).show()
    }

    companion object {
        val NAV_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
        )

    }
}

// ================================================================ Button tester

/** "Try your buttons": press any button, see its name and what it does now. Press Back twice quickly to leave. */
class KeyTestActivity : Page() {
    private val log = ArrayDeque<String>()
    private lateinit var out: TextView
    private lateinit var big: TextView
    private var lastBack = 0L
    private var lastLine = "Press any button on your remote…"

    override fun build() {
        title("Try your buttons")
        note("Press any button: you'll see its name and what it does now. Nothing happens while this page is open. Press Back twice quickly to leave.")
        big = text2(lastLine)
        heading("Details (for troubleshooting)")
        out = note(log.joinToString("\n").ifEmpty { "—" })
        note("A button that never shows up here is handled by the projector itself and can't be changed.")
    }

    private fun text2(t: String) = TextView(this).apply {
        text = t; setTextColor(Ui.TEXT); setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f); typeface = Ui.MEDIUM
        setPadding(0, dp(18), 0, dp(6)); body.addView(this)
    }

    override fun onResume() {
        KeyRemapService.passThrough = true
        // Every button comes here through the key service and stops here, so Home, Settings, Source… don't leave the page.
        KeyRemapService.capture = { ev -> show(ev); true }
        super.onResume()
    }

    override fun onPause() {
        KeyRemapService.passThrough = false
        KeyRemapService.capture = null
        super.onPause()
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean = show(e)

    private fun show(e: KeyEvent): Boolean {
        if (isFinishing || isDestroyed) return false
        if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) {
            val r = Rules.load(this)[e.keyCode]
            val voice = Voice.isVoiceKey(e.keyCode) && Voice.enabled(this)
            lastLine = KeyNames.name(this, e.keyCode) + "  →  " + when {
                voice -> "hold to talk (voice button)"
                r != null -> "press: ${KeyNames.does(r.short)}" + (r.long?.let { " · hold: ${KeyNames.does(it)}" } ?: "") + "  (changed by you)"
                else -> "its normal job"
            }
            big.text = lastLine
        }
        val line = "${if (e.action == KeyEvent.ACTION_DOWN) "down" else "up  "}  ${KeyNames.name(this, e.keyCode)}  code=${e.keyCode}" +
            "  scan=${e.scanCode}  repeat=${e.repeatCount}"
        log.addFirst(line)
        while (log.size > 8) log.removeLast()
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

/** Put the highlight on Cancel, so one stray OK on a reset or turn-off question changes nothing. */
internal fun AlertDialog.focusCancel(): AlertDialog = apply { getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus() }
