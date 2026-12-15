package app.lanterna

import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.widget.ImageView
import android.widget.LinearLayout

/** Settings → Device & ADB → Help support your model. See [ModelInfo]. */
class ModelInfoActivity : Page() {
    private val ui = Handler(Looper.getMainLooper())
    private var busy: String? = null
    private var saved: List<String> = emptyList()
    private var detailsResult: String? = null
    private val tick = object : Runnable {
        override fun run() { if (ModelInfo.recordingKeys || busy != null) { refresh(); ui.postDelayed(this, 700) } else refresh() }
    }

    override fun onResume() { super.onResume(); ModelInfo.changed = { refresh() } }
    override fun onPause() { super.onPause(); ui.removeCallbacks(tick); ModelInfo.changed = null }

    override fun build() {
        val c = this
        ModelInfo.load(c)
        title("Help support your model")
        note("Lanterna is built on the RS 30 Ultra Max. To support another XGIMI model, it needs a look inside yours. " +
            "This collects it into one zip you can attach on GitHub. It only reads, nothing is changed. Serial numbers, " +
            "network names and addresses are left out.")

        if (ModelInfo.recordingKeys) {
            heading("RECORDING REMOTE BUTTONS")
            note("Press every button once, slowly: power, up, down, left, right, OK, back, home, settings/menu, volume up, " +
                "volume down, mic, then every other button. Hold one of them for 2 seconds.")
            note("When you're done, hold Back for 3 seconds.")
            val k = ModelInfo.keys.toList()
            note(if (k.isEmpty()) "Waiting for the first press…" else "Got ${k.count { !it.startsWith(" ") }}:  " + k.takeLast(14).joinToString("   "))
            return
        }

        heading("1 · PROJECTOR DETAILS")
        note(detailsResult ?: if (ModelInfo.hasDetails(c)) "✓ Collected." else "Model, firmware, apps, XGIMI's screens, inputs and remote layouts. About 20 seconds.")
        if (busy != null) note(busy!!)
        else button(if (ModelInfo.hasDetails(c)) "Collect again" else "Collect details") {
            busy = "Working…"; ui.post(tick)
            Thread {
                val r = runCatching { ModelInfo.collectDetails(c) { p -> busy = p } }.getOrElse { "Didn't finish: ${it.message}" }
                ui.post { busy = null; detailsResult = r; refresh() }
            }.start()
        }

        heading("2 · REMOTE BUTTONS")
        val n = ModelInfo.keys.count { !it.startsWith(" ") }
        note(if (n > 0) "✓ $n button${if (n == 1) "" else "s"} recorded." else "Press each button once so Lanterna can see what it sends.")
        button(if (n > 0) "Record again" else "Record remote buttons") { ModelInfo.startKeys(c); ui.post(tick) }

        heading("3 · XGIMI SETTINGS PAGES")
        note(if (ModelInfo.pages > 0) "✓ ${ModelInfo.pages} page${if (ModelInfo.pages == 1) "" else "s"} captured." else
            "Opens XGIMI's settings. Move around the pages you use (picture, sound, projection, input, system) and Lanterna " +
                "saves the text and a picture of each one. Skip Wi-Fi and account pages. Press Home when you're done.")
        button(if (ModelInfo.pages > 0) "Capture more pages" else "Capture settings pages") {
            if (KeyRemapService.instance == null) { toast("Turn on Lanterna's key service first (Setup & repair)."); return@button }
            ModelInfo.startPages(c)?.let { toast(it) }
        }

        heading("4 · SAVE")
        if (saved.isEmpty()) {
            note("Makes the zip and saves it to internal storage (Download) and to a USB stick if one is plugged in.")
            row("Save zip" to {
                busy = "Saving…"; refresh()
                Thread { val r = runCatching { ModelInfo.save(c) }.getOrElse { listOf("Didn't save: ${it.message}") }; ui.post { busy = null; saved = r; refresh() } }.start()
            }, "Start over" to { ModelInfo.reset(c); saved = emptyList(); detailsResult = null; refresh() })
        } else {
            saved.forEach { note("✓ $it") }
            note("Easiest: on your phone, open the phone remote (Settings → Phone remote), tap ☰ → Download model info, then " +
                "open a New model issue on GitHub and attach it, with a photo of your remote. Scan to open the issue form:")
            val url = Project.SOURCE_URL + "/issues/new?template=new-model.yml"
            body.addView(ImageView(c).apply { setImageBitmap(QrCode.bitmap(url, 8)); adjustViewBounds = true },
                LinearLayout.LayoutParams(dp(170), dp(170)).apply { topMargin = dp(8) })
            row("Save again" to { saved = emptyList(); refresh() }, "Start over" to { ModelInfo.reset(c); saved = emptyList(); detailsResult = null; refresh() })
        }
    }

    // If the key service is off, record the keys that reach this page instead (Home and a few others won't).
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (KeyRemapService.instance == null && ModelInfo.onKey(this, e)) { if (!ModelInfo.recordingKeys) refresh(); return true }
        return super.dispatchKeyEvent(e)
    }
}
