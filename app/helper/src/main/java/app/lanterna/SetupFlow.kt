package app.lanterna

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Guided first-run setup: one decision per screen, OK on the focused button is always the recommended choice.
 *
 *   Welcome → Essentials (permissions, key service, Home, English apps; one press, live checklist)
 *           → Time zone (guessed from the Wi-Fi country) → Home look → Extras (keyboard, offline voice, keys) → Done
 *
 * Progress is saved after every screen, so leaving (Home, power off) resumes where it stopped. Back goes one
 * screen back. Every step is the same one Settings → Projector setup shows, with its undo there.
 */
class SetupFlowActivity : Activity() {
    companion object {
        const val PAGE = "setup_flow_page"
        const val DONE = "setup_flow_done"
        private const val GUESS = "setup_flow_zone_guess"
        private val PAGES = listOf("welcome", "essentials", "time", "look", "extras", "done")
        private val ESSENTIALS = listOf("perms", "keys", "home", "english")

        fun start(c: Context, fromStart: Boolean = false) {
            if (fromStart) Store.prefs(c).edit().putInt(PAGE, 0).apply()
            c.startActivity(Intent(c, SetupFlowActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }

        /** Should Home open the guided setup? Until it was finished or skipped once. */
        fun pending(c: Context) = !Store.prefs(c).getBoolean(DONE, false)
    }

    private lateinit var col: LinearLayout
    private lateinit var dots: LinearLayout
    private var page = 0
    private var busy = false
    private val accent get() = Metro.accent(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(0xFF0D0C0C.toInt()))
        val root = FrameLayout(this)
        col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        root.addView(col, FrameLayout.LayoutParams(dp(820), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        dots = LinearLayout(this).apply { gravity = Gravity.CENTER }
        root.addView(dots, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(36) })
        setContentView(root)
        page = Store.prefs(this).getInt(PAGE, 0).coerceIn(0, PAGES.size - 1)
        // Essentials already done (e.g. set up by an earlier version): don't make them run again.
        if (page == 1 && ESSENTIALS.all { id -> Setup.STEPS.first { it.id == id }.done(this) }) page = 2
        show()
    }

    /** Where you were when another screen opened (Useful apps, Settings, All time zones): focus goes back there. */
    private var resumeIndex = -1
    private var zoneAtPause: String? = null

    override fun onPause() {
        super.onPause()
        resumeIndex = focusables(col).indexOf(currentFocus)
        zoneAtPause = Clock.zoneId(this)
    }

    override fun onResume() {
        super.onResume()
        if (busy) return
        // A zone picked in "All time zones…" answers this step: move on, as picking one of the pills does.
        val zoneChanged = zoneAtPause != null && zoneAtPause != Clock.zoneId(this)
        zoneAtPause = null
        if (zoneChanged && PAGES[page] == "time") { resumeIndex = -1; go(3); return }
        val keep = resumeIndex; resumeIndex = -1
        show(animate = keep < 0)
        if (keep >= 0) col.post { focusables(col).getOrNull(keep)?.requestFocus() }
    }

    private fun focusables(v: View, out: MutableList<View> = mutableListOf()): List<View> {
        if (v.isFocusable && v.visibility == View.VISIBLE) out += v
        if (v is ViewGroup) for (i in 0 until v.childCount) focusables(v.getChildAt(i), out)
        return out
    }

    /** "Run guided setup again" while this screen is still open: start from the page that was asked for. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!busy) { page = Store.prefs(this).getInt(PAGE, 0).coerceIn(0, PAGES.size - 1); show() }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (busy) return true
            if (page == 0 || page == PAGES.size - 1) finish() else go(page - 1)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun go(p: Int) {
        page = p.coerceIn(0, PAGES.size - 1)
        Store.prefs(this).edit().putInt(PAGE, page).apply()
        show()
    }

    private fun show(animate: Boolean = true) {
        col.removeAllViews()
        when (PAGES[page]) {
            "welcome" -> welcome()
            "essentials" -> essentials()
            "time" -> time()
            "look" -> look()
            "extras" -> extras()
            "done" -> done()
        }
        dots.removeAllViews()
        if (page in 1 until PAGES.size - 1) for (i in 1 until PAGES.size - 1) dots.addView(View(this).apply {
            background = GradientDrawable().apply { cornerRadius = dp(4).toFloat(); setColor(if (i == page) accent else 0x33FFFFFF) }
        }, LinearLayout.LayoutParams(dp(if (i == page) 22 else 8), dp(8)).apply { marginStart = dp(4); marginEnd = dp(4) })
        if (animate) {
            col.alpha = 0f; col.translationY = dp(12).toFloat()
            col.animate().alpha(1f).translationY(0f).setDuration(260).start()
        }
    }

    // ------------------------------------------------------------------ pages

    private fun welcome() {
        col.addView(ImageView(this).apply { setImageResource(R.drawable.ic_launcher) }, LinearLayout.LayoutParams(dp(88), dp(88)))
        title("Welcome to ${Project.NAME}")
        sub("An English home for this projector. Setup takes about a minute, needs nothing but the remote, " +
            "and every change can be undone in Settings → Projector setup.")
        buttons(
            "Start" to { go(1) },
            "Skip for now" to { skipAll() },
            // In its own name, so someone who doesn't read English finds it.
            "🌐  " + L.name(this) to { pickLanguage() },
        )
    }

    private fun pickLanguage() {
        val langs = L.LANGS
        L.Builder(this).setTitle("Language")
            .setSingleChoiceItems(langs.map { it.second }.toTypedArray(), langs.indexOfFirst { it.first == L.current(this) }.coerceAtLeast(0)) { d, w ->
                d.dismiss(); if (langs[w].first != L.current(this)) { L.set(this, langs[w].first); recreate() }
            }.show()
    }

    private fun essentials() {
        title("The essentials")
        sub("Press Set up and Lanterna does these four things itself, through the projector's own ADB.")
        val rows = ESSENTIALS.associateWith { id ->
            val s = Setup.STEPS.first { it.id == id }
            checkRow(s.title, s.what, if (s.done(this)) "✓" else "○")
        }
        // Plain-language note on the two powerful things setup switches on.
        col.addView(Ui.text(this, "How this works: Lanterna switches on the projector's own debugging connection (ADB) for a few seconds to give itself these permissions, then switches it off. On this projector ADB has no password, so Lanterna never leaves it on unless you ask it to.\n" +
            "The key service is an accessibility service: it can see what's on screen and press buttons, which remapping, voice and the English overlay need. What it sees stays on the projector.", 12.5f, Ui.SUBTLE).apply {
            setPadding(dp(4), dp(14), dp(4), 0); setLineSpacing(0f, 1.2f)
        }, LinearLayout.LayoutParams(dp(600), ViewGroup.LayoutParams.WRAP_CONTENT))
        val status = sub("")
        val btns = buttons(
            "Set up" to { },
            "Skip" to { go(2) },
        )
        val go = btns.getChildAt(0)
        go.setOnClickListener {
            if (busy) return@setOnClickListener
            busy = true; status.text = "Starting ADB inside the projector…"
            val steps = ESSENTIALS.map { id -> Setup.STEPS.first { it.id == id } }
            Thread {
                val failed = mutableListOf<String>()
                val err = Setup.runEach(this, steps, extra = { sh ->
                    val out = sh("cmd wifi get-country-code")
                    Setup.zoneForCountry(out.substringAfterLast(':').trim())?.let { Store.prefs(this).edit().putString(GUESS, it).apply() }
                }) { s, result ->
                    runOnUiThread {
                        val r = rows[s.id] ?: return@runOnUiThread
                        when {
                            result == null -> { mark(r, "…", Ui.TEXT); status.text = s.title + "…" }
                            result.isEmpty() -> mark(r, "✓", accent)
                            else -> { mark(r, "✕", 0xFFFF6B6B.toInt()); failed += "${s.title}: $result" }
                        }
                    }
                }
                runOnUiThread {
                    busy = false
                    when {
                        err != null -> {
                            status.text = "Couldn't reach the projector's ADB ($err).\n" +
                                "Turn on Network debugging in XGIMI Settings → General → Developer options (or run " +
                                "\"adb shell pm grant $packageName android.permission.WRITE_SECURE_SETTINGS\" from a computer), then Try again."
                            (go as ViewGroup).findLabel()?.text = "Try again"; go.requestFocus()
                        }
                        failed.isNotEmpty() -> {
                            status.text = failed.joinToString("\n") + "\nYou can carry on and retry later in Settings → Projector setup."
                            (go as ViewGroup).findLabel()?.text = "Try again"
                            btns.getChildAt(1).let { b -> (b as ViewGroup).findLabel()?.text = "Continue"; b.requestFocus() }
                        }
                        else -> { status.text = "All done."; col.postDelayed({ if (page == 1) go(2) }, 700) }
                    }
                }
            }.start()
        }
        if (ESSENTIALS.all { id -> Setup.STEPS.first { it.id == id }.done(this) }) {
            status.text = "Already set up."
            (btns.getChildAt(1) as ViewGroup).findLabel()?.text = "Continue"
            btns.getChildAt(1).post { btns.getChildAt(1).requestFocus() }
        }
    }

    private fun time() {
        title("Your time zone")
        val now = Clock.zoneId(this)
        val guess = Store.prefs(this).getString(GUESS, null)
        sub(if (now != "Asia/Shanghai") "Set to ${Clock.label(now)}. Keep it, or pick another."
            else "XGIMI ships set to China time." + (guess?.let { " Your Wi-Fi says ${Clock.label(it).substringBefore(" ·")}." } ?: ""))
        val pick = linkedSetOf<String>()
        if (now != "Asia/Shanghai") pick += now
        guess?.let { pick += it }
        pick += listOf("Asia/Kolkata", "Asia/Dubai", "Asia/Singapore", "Europe/London", "Europe/Berlin", "America/New_York", "America/Los_Angeles", "Australia/Sydney")
        val grid = android.widget.GridLayout(this).apply { columnCount = 3 }
        pick.take(9).forEach { id ->
            grid.addView(Ui.pill(this, (if (id == now) "✓  " else "") + Clock.label(id), null) {
                if (id != now) Clock.setZone(this, id)?.let { Ui.toast(this, it) }
                go(3)
            })
        }
        col.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(20) })
        if (!Region.chosen(this)) sub("Trending lists and YouTube follow the country of your time zone. Change it in Settings → Movies & shows.")
        val more = buttons("All time zones…" to { startActivity(Intent(this, TimeActivity::class.java)) }, "Skip" to { go(3) }, primary = false)
        // Still on China time with no guess from Wi-Fi: the first pill would be an unrelated zone that one OK sets.
        // Start on "All time zones…" instead.
        if (now == "Asia/Shanghai" && guess == null) more.post { more.getChildAt(0)?.requestFocus() }
        else grid.post { grid.getChildAt(0)?.requestFocus() }
    }

    private fun look() {
        title("Pick a home look")
        sub("You can change it any time in Settings → Home, along with the accent colour and the Liquid Glass style.")
        val opts = listOf(
            Triple("minimal", "Minimal", "Just a big clock, the weather, your apps and what you're watching. No artwork."),
            Triple("cinema", "Cinema", "Spotlight artwork and rows of movies, shows and YouTube when you add keys."),
            Triple("metro", "Metro", "Giant type, full-screen artwork behind the focused title."),
            Triple("posters", "Posters", "Tall poster cards in every row."),
        )
        val cur = HomePrefs.layout(this)
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        opts.forEach { (key, name, what) ->
            val inner = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(12))
                addView(Ui.text(this@SetupFlowActivity, (if (key == cur) "✓  " else "") + name, 16f, Ui.TEXT, medium = true))
                addView(Ui.text(this@SetupFlowActivity, what, 13f, Ui.SUBTLE))
            }
            list.addView(Ui.focusFrame(this, inner, 14, scale = 1.02f, ringColor = accent,
                innerOff = Ui.rounded(this, 0x14FFFFFF, 14), innerOn = Ui.rounded(this, 0x26FFFFFF, 14)) {
                HomePrefs.setLayout(this, key); go(4)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        }
        col.addView(list, LinearLayout.LayoutParams(dp(620), ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })
        list.post { (opts.indexOfFirst { it.first == cur }.takeIf { it >= 0 } ?: 0).let { list.getChildAt(it).requestFocus() } }
    }

    private fun extras() {
        title("Optional extras")
        sub("All of these can wait. Lanterna works without them.")
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun item(name: String, what: String, action: String?, run: (() -> Unit)?) {
            val inner = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(12))
                val t = LinearLayout(this@SetupFlowActivity).apply { orientation = LinearLayout.VERTICAL }
                t.addView(Ui.text(this@SetupFlowActivity, name, 16f, Ui.TEXT, medium = true))
                t.addView(Ui.text(this@SetupFlowActivity, what, 13f, Ui.SUBTLE))
                addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                if (action != null) addView(Ui.text(this@SetupFlowActivity, action, 14f, if (run != null) accent else Ui.SUBTLE, medium = true))
            }
            list.addView(if (run == null) inner.apply { background = Ui.rounded(this@SetupFlowActivity, 0x0DFFFFFF, 14) }
                else Ui.focusFrame(this, inner, 14, scale = 1.02f, ringColor = accent,
                    innerOff = Ui.rounded(this, 0x14FFFFFF, 14), innerOn = Ui.rounded(this, 0x26FFFFFF, 14), onClick = run),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        }
        val lean = Setup.installed(this, Setup.LEANKEY_PKG)
        val kb = Setup.currentKeyboard(this) == Setup.LEANKEY
        item("English keyboard",
            when { kb -> "LeanKeyboard is on"; lean -> "Switch from Sogou (Chinese) to LeanKeyboard"; else -> "Install LeanKeyboard from a computer, then switch here or in Settings" },
            when { kb -> "✓"; lean -> "Switch"; else -> null },
            if (lean && !kb) ({ shellThen(listOf("ime enable ${Setup.LEANKEY}", "ime set ${Setup.LEANKEY}")) }) else null)
        val pack = VoicePack.available(this)
        val canDl = Project.VOICE_PACK_URL.isNotEmpty()
        item("Offline voice",
            when { pack -> "Installed: voice works without internet"; canDl -> "${VoicePack.SIZE_MB} MB download. Or add a free Groq key for online voice"; else -> "Add a Groq key in Settings → Voice for online voice" },
            when { pack -> "✓"; canDl -> "Download"; else -> null },
            if (!pack && canDl) ({ downloadPack() }) else null)
        item("Useful apps", "SmartTube, TizenTube, Nuvio, game streaming, a remote-friendly keyboard and more, from their official releases",
            "Open", { LauncherSettingsActivity.openStore(this) })
        item("Movies, shows and YouTube",
            "Add TMDB, Trakt or Google keys in Settings, or drop a keys.txt in Android/data/$packageName/files",
            "Open", {
                startActivity(Intent(this, LauncherSettingsActivity::class.java).putExtra(LauncherSettingsActivity.EXTRA_SECTION, "discover"))
            })
        col.addView(list, LinearLayout.LayoutParams(dp(680), ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })
        val b = buttons("Finish" to { go(5) })
        b.post { b.getChildAt(0).requestFocus() }
    }

    private fun done() {
        Store.prefs(this).edit().putBoolean(DONE, true).putBoolean(Setup.SEEN, true).apply()
        col.addView(ImageView(this).apply { setImageResource(R.drawable.ic_launcher) }, LinearLayout.LayoutParams(dp(72), dp(72)))
        title("You're set")
        val home = Setup.isHome(this)
        sub((if (home) "The Home button now opens Lanterna. " else "") +
            "Hold the mic button and speak English. Remap any button in Settings → Remote buttons. " +
            "Run this again any time from Settings → Projector setup.")
        buttons("Go to Home" to {
            finish()
            startActivity(Intent(this, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        })
    }

    private fun skipAll() {
        Store.prefs(this).edit().putBoolean(DONE, true).putBoolean(Setup.SEEN, true).apply()
        Ui.toast(this, "Setup is in Settings → Projector setup whenever you want it")
        finish()
    }

    // ------------------------------------------------------------------ actions

    private fun shellThen(cmds: List<String>) {
        if (busy) return
        busy = true; Ui.toast(this, "Working…")
        Thread {
            val errs = Setup.shell(this, cmds) { }
            runOnUiThread { busy = false; if (errs.isNotEmpty()) Ui.toast(this, errs.first()); show() }
        }.start()
    }

    private fun downloadPack() {
        if (busy) return
        busy = true; Ui.toast(this, "Downloading the voice pack (${VoicePack.SIZE_MB} MB)… you can finish setup meanwhile")
        val app = applicationContext
        Thread {
            var last = -1
            val err = VoicePack.download(app) { p -> if (p / 25 != last / 25) { last = p; runOnUiThread { Ui.toast(app, "Voice pack $p%") } } }
            runOnUiThread {
                busy = false
                if (err != null && !isFinishing && !isDestroyed) L.Builder(this).setTitle("Voice pack not downloaded").setMessage(err + "\n\nYou can finish setup without it and download it later in Settings → Voice.").setPositiveButton("OK", null).show()
                else Ui.toast(app, err?.substringBefore('\n') ?: "Offline voice is ready")
                if (!isFinishing && page == 4) show()
            }
        }.start()
    }

    // ------------------------------------------------------------------ views

    private fun title(s: String) = col.addView(Ui.text(this, s, 30f, Ui.TEXT).apply {
        gravity = Gravity.CENTER; setPadding(0, dp(18), 0, 0)
    })

    private fun sub(s: String): TextView = Ui.text(this, s, 15f, Ui.SUBTLE).apply {
        gravity = Gravity.CENTER; setPadding(dp(20), dp(10), dp(20), 0); setLineSpacing(0f, 1.15f)
    }.also { col.addView(it) }

    private fun checkRow(name: String, what: String, state: String): TextView {
        val mark = Ui.text(this, state, 18f, if (state == "✓") accent else Ui.SUBTLE, medium = true).apply { gravity = Gravity.CENTER }
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(18), dp(10), dp(18), dp(10))
            background = Ui.rounded(this@SetupFlowActivity, 0x0FFFFFFF, 12)
            addView(mark, LinearLayout.LayoutParams(dp(32), ViewGroup.LayoutParams.WRAP_CONTENT))
            val t = LinearLayout(this@SetupFlowActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10), 0, 0, 0) }
            t.addView(Ui.text(this@SetupFlowActivity, name, 15f, Ui.TEXT, medium = true))
            t.addView(Ui.text(this@SetupFlowActivity, what, 13f, Ui.SUBTLE))
            addView(t)
        }
        col.addView(row, LinearLayout.LayoutParams(dp(600), ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        return mark
    }

    private fun mark(v: TextView, s: String, color: Int) { v.text = s; v.setTextColor(color) }

    /** A row of buttons; the first is the filled, recommended one unless [primary] is false. Focus goes to it. */
    private fun buttons(vararg b: Pair<String, () -> Unit>, primary: Boolean = true): LinearLayout {
        val row = LinearLayout(this).apply { gravity = Gravity.CENTER }
        b.forEachIndexed { i, (label, run) ->
            val filled = primary && i == 0
            val t = Ui.text(this, label, 15f, if (filled) Color.WHITE else Ui.TEXT, medium = true).apply {
                gravity = Gravity.CENTER; setPadding(dp(26), 0, dp(26), 0); tag = "label"
                layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(44))
            }
            row.addView(Ui.focusFrame(this, t, 9999, scale = 1.05f, ringColor = if (filled) Color.WHITE else accent,
                innerOff = Ui.pillShape(this, if (filled) accent else 0x1FFFFFFF),
                innerOn = Ui.pillShape(this, if (filled) accent else 0x33FFFFFF)) { run() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6); marginEnd = dp(6) })
        }
        col.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(26) })
        if (primary) row.post { row.getChildAt(0)?.requestFocus() }
        return row
    }

    private fun ViewGroup.findLabel(): TextView? = findViewWithTag("label")

    private fun dp(v: Int) = Ui.dp(this, v)
}
