package app.lanterna

import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import java.io.File

/**
 * Saves a read-only device report. GMUI has no system file-picker, so we DON'T rely on one.
 * An app may always write into its own app-specific folder on every mounted volume (internal + USB/SD)
 * with NO permission. We write the report to all of them; the USB copy lands at:
 *   <USB>/Android/data/app.lanterna/files/lanterna-report-*.txt
 * Nothing on the projector is changed. A "Try system picker" button remains as a bonus for firmware that has one.
 */
class ReportActivity : Page() {
    private val PICK = 1
    private var report: String? = null
    private var results: List<String> = emptyList()
    /** Collecting runs in the background (it reads every app and decoder): the remote stays responsive. */
    private var working = false

    override fun build() {
        title("Save device report")
        note("Collects read-only info (model, firmware, apps, decoders, remote) and writes it to the USB stick. It changes nothing on the projector.")

        heading("Save the report")
        note("Plug in the USB stick, then press this. No file picker needed.")
        button(if (working) "Working…" else "Generate and save to USB + internal") {
            if (working) return@button
            working = true; refresh()
            val app = applicationContext
            Discover.io.execute {
                val text = runCatching { DeviceReport.build(app) }.getOrElse { "Report failed: $it" }
                val saved = runCatching { saveEverywhere(text) }.getOrElse { listOf("✗ $it") }
                runOnUiThread {
                    working = false; report = text; results = saved
                    if (!isFinishing) { toast("Report generated (${text.length} chars)"); refresh() }
                }
            }
        }

        if (results.isNotEmpty()) {
            heading("Saved to")
            results.forEach { note(it) }
            note("On a computer: open the USB stick → Android → data → app.lanterna → files, and attach that .txt file to a bug report.")
        }

        heading("If no USB copy appeared")
        note("Some firmware won't expose the USB folder to apps. Then we pull the internal copy later over adb, or you copy it with XGIMI's File Manager.")
        button("Try system folder picker (optional)") {
            if (report == null) report = DeviceReport.build(this)
            try {
                startActivityForResult(
                    Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                        .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION),
                    PICK,
                )
            } catch (t: Throwable) {
                report("This firmware has no folder picker (that's expected here). Use the button above instead.", "")
            }
        }
    }

    /** Writes [text] into this app's folder on every mounted volume. Returns one status line per attempt. */
    private fun saveEverywhere(text: String): List<String> {
        val out = mutableListOf<String>()
        val dirs = externalFilesDirsCompat()
        if (dirs.isEmpty()) out += "⚠ No writable storage found."
        dirs.forEach { dir ->
            val mounted = runCatching { Environment.getExternalStorageState(dir) }.getOrNull() == Environment.MEDIA_MOUNTED
            val removable = runCatching { Environment.isExternalStorageRemovable(dir) }.getOrDefault(false)
            val tag = if (removable) "USB/SD" else "internal"
            if (!mounted) { out += "· $tag: not mounted (${dir.path})"; return@forEach }
            val f = File(dir, DeviceReport.fileName())
            runCatching { f.writeText(text) }
                .onSuccess { out += "✓ $tag: ${f.absolutePath}" }
                .onFailure { out += "✗ $tag: ${it.message}" }
        }
        return out
    }

    private fun externalFilesDirsCompat(): List<File> =
        getExternalFilesDirs(null).filterNotNull()

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK || resultCode != RESULT_OK) return
        val tree: Uri = data?.data ?: return
        val text = report ?: DeviceReport.build(this)
        val err = runCatching {
            val dirUri = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val fileUri = DocumentsContract.createDocument(contentResolver, dirUri, "text/plain", DeviceReport.fileName())
                ?: error("Could not create the file there")
            contentResolver.openOutputStream(fileUri).use { it!!.write(text.toByteArray()) }
            fileUri.toString()
        }
        report(err.exceptionOrNull()?.message, "Saved: ${err.getOrNull()}")
    }
}
