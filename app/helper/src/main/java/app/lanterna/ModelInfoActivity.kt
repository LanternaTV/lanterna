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

    override fun onResume() { super.onResume(); ModelInfo.changed = { refresh() }; if (ModelInfo.recordingKeys) { ui.removeCallbacks(tick); ui.post(tick) } }
    override fun onPause() { super.onPause(); ui.removeCallbacks(tick); ModelInfo.changed = null }

    override fun build() {
        val c = this
        ModelInfo.load(c)
        title("Help support your model")
        note("Lanterna is built on the RS 30 Ultra Max. To support another XGIMI model, it needs a look inside yours. " +
            "This collects it into one zip you can attach on GitHub. It only reads, nothing is changed. Serial numbers, " +
            "addresses, device and network names are left out, and covered over in the settings pictures.")

        if (ModelInfo.recordingKeys) {
            heading("RECORDING REMOTE BUTTONS")
            note("Press every button once, slowly: up, down, left, right, OK, back, volume up, volume down, mic, then every other " +
                "button, with home and settings/menu last. Hold one of them for 2 seconds. Don't press power: it may turn the projector off.")
            note("Some buttons open the projector's own screen anyway. That's fine, it's noted: press Back once to close it, " +
                "and Lanterna comes back to this page by itself.")
            note("When you're done, hold Back for 3 seconds.")
            val k = ModelInfo.keys.toList()
            note(if (k.isEmpty()) "Waiting for the first press…" else "Got ${k.count { !it.startsWith(" ") }}:  " + k.takeLast(14).joinToString("   "))
            return
        }

        heading("1 · PROJECTOR DETAILS")
        note(detailsResult ?: if (ModelInfo.hasDetails(c)) "✓ Collected." else "Model, firmware, apps, XGIMI's screens, inputs and remote layouts. About 20 seconds.")
        if (busy != null) note(busy!!)
        // The button stays in place while busy (only its label changes): removing it moved focus onto the next one.
        button(if (busy != null) "Working…" else if (ModelInfo.hasDetails(c)) "Collect again" else "Collect details") {
            if (busy != null) return@button
            busy = "Working…"; ui.post(tick)
            Thread {
                val r = runCatching { ModelInfo.collectDetails(c) { p -> busy = p } }.getOrElse { "Didn't finish: ${it.message}" }
                ui.post { busy = null; detailsResult = r; refresh() }
            }.start()
        }

        heading("2 · REMOTE BUTTONS")
        val n = ModelInfo.keys.count { !it.startsWith(" ") }
        note(if (n > 0) "✓ Buttons recorded: $n" else "Press each button once so Lanterna can see what it sends.")
        if (KeyRemapService.instance == null) note("The key service is off, so buttons that leave this page can't be recorded. " +
            "Turn it on in Settings → Setup & undo first for the best result.")
        button(if (n > 0) "Record again" else "Record remote buttons") { ModelInfo.startKeys(c); ui.post(tick) }

        heading("3 · XGIMI SETTINGS PAGES")
        note(if (ModelInfo.pages > 0) "✓ Pages captured: ${ModelInfo.pages}" else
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
                if (busy != null) return@to
                busy = "Saving…"; refresh()
                Thread { val r = runCatching { ModelInfo.save(c) }.getOrElse { listOf("Didn't save: ${it.message}") }; ui.post { busy = null; saved = r; refresh() } }.start()
            }, "Start over" to {
                L.Builder(c).setTitle("Start over?").setMessage("This clears the details, buttons and pages collected so far.")
                    .setPositiveButton("Start over") { _, _ -> ModelInfo.reset(c); saved = emptyList(); detailsResult = null; refresh() }
                    .setNegativeButton("Cancel", null).show()
            })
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
