package app.lanterna

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * The offline voice model (NVIDIA Canary 180M Flash, int8, CC-BY-4.0) is an optional ~200 MB download, not part of
 * the app. Files live in Android/data/<pkg>/files/canary (a computer can also `adb push` them there). Each file is
 * checked against its SHA-256 before use. Online voice (Groq) works without it.
 */
object VoicePack {
    class F(val name: String, val size: Long, val sha256: String)
    val FILES = listOf(
        F("encoder.int8.onnx", 132_678_643, "7a75b4e2a5857a6dcc0819503bbe3fad66943db4a3ccf21d3f27c633667d303f"),
        F("decoder.int8.onnx", 74_437_848, "e41a2ab9c0c2fe81a1e8ade5a45fb02a74bc4db7d1f91b89a54a25e2cf79cba2"),
        F("tokens.txt", 53_555, "2dae6fc7815f9640645e0c765522b278ee0cef49b482d91f6913e334628d3e77"),
    )
    const val SIZE_MB = 199

    fun dir(c: Context) = File(c.getExternalFilesDir(null), "canary")
    fun file(c: Context, name: String) = File(dir(c), name)

    /** All files present with the right sizes (the hash is checked once, after download). */
    fun installed(c: Context) = FILES.all { file(c, it.name).length() == it.size }

    /** Development builds may still carry the model inside the app. */
    fun inAssets(c: Context) = runCatching { c.assets.list("canary")?.contains("encoder.int8.onnx") == true }.getOrDefault(false)

    fun available(c: Context) = inAssets(c) || installed(c)

    fun remove(c: Context) { dir(c).deleteRecursively() }

    @Volatile var downloading = false

    /** Where the files come from, in order. The same files (same SHA-256) are published by the sherpa-onnx project on
     *  Hugging Face; hf-mirror.com mirrors Hugging Face for networks that can't reach it. Every file is checked against
     *  its SHA-256 whichever server sent it, so a mirror can't change it. */
    private const val HF_REPO = "csukuangfj/sherpa-onnx-nemo-canary-180m-flash-en-es-de-fr-int8"
    fun sources(): List<Pair<String, String>> = listOfNotNull(
        Project.VOICE_PACK_URL.takeIf { it.isNotEmpty() }?.let { "GitHub" to it },
        "Hugging Face" to "https://huggingface.co/$HF_REPO/resolve/main/",
        "hf-mirror.com" to "https://hf-mirror.com/$HF_REPO/resolve/main/",
    )

    /** Which server the last download used, for the message. */
    @Volatile var lastSource: String? = null

    /**
     * Downloads the pack, file by file, from the first server in [sources] that delivers it intact. Blocking; call off
     * the main thread. [progress] gets 0..100. Returns null on success, else what went wrong and what to try (see [Net]).
     */
    fun download(c: Context, progress: (Int) -> Unit): String? {
        if (downloading) return "Already downloading"
        downloading = true
        try {
            val d = dir(c).apply { mkdirs() }
            val total = FILES.sumOf { it.size }
            var doneBytes = 0L
            var firstProblem: String? = null
            val used = LinkedHashSet<String>()
            for (f in FILES) {
                val out = File(d, f.name)
                if (out.length() == f.size && sha(out) == f.sha256) { doneBytes += f.size; continue }
                var ok = false
                for ((name, base) in sources()) {
                    val tmp = File(d, f.name + ".part"); tmp.delete()
                    var got = 0L
                    val err: String? = try {
                        val r = Net.get(base + f.name, connectMs = 15_000, readMs = 30_000)
                        try {
                            if (r.code !in 200..299) Net.http(r.code, name).toString()
                            else {
                                r.stream.use { inp -> tmp.outputStream().use { o ->
                                    val buf = ByteArray(1 shl 16); var n: Int
                                    while (inp.read(buf).also { n = it } > 0) {
                                        o.write(buf, 0, n); got += n
                                        if (got > f.size) break
                                        progress(((doneBytes + got) * 100 / total).toInt())
                                    }
                                } }
                                if (tmp.length() != f.size || sha(tmp) != f.sha256) "${f.name} from $name didn't match its checksum" else null
                            }
                        } finally { r.close() }
                    } catch (t: Throwable) { Net.explain(t, java.net.URL(base).host).toString() }
                    if (err == null) { tmp.renameTo(out); doneBytes += f.size; used += name; ok = true; break }
                    tmp.delete(); if (firstProblem == null) firstProblem = err
                }
                if (!ok) return (firstProblem ?: "Download failed") + "\n\n(Tried ${sources().joinToString(", ") { it.first }}.)"
            }
            lastSource = used.joinToString(" + ").ifEmpty { null }
            progress(100)
            return null
        } catch (t: Throwable) {
            return Net.explain(t).toString()
        } finally { downloading = false }
    }

    /**
     * Copies the three files from a USB stick or the Download folder (found and copied by the shell through local ADB,
     * which can read them), then checks each one. Returns null when the pack is installed, else what's missing.
     * Blocking. Looks in Download, the top of each USB stick, and up to two folders deep.
     */
    fun fromStorage(c: Context): String? = Storage.session(c) { fromStorageIn(c) }

    private fun fromStorageIn(c: Context): String? {
        val d = dir(c).apply { mkdirs() }
        val found = Storage.find(c, FILES.map { it.name })
        if (found.isEmpty()) return "No voice pack files found. Put ${FILES.joinToString(", ") { it.name }} in the Download folder or on a USB stick (any folder up to two deep), then try again."
        val missing = mutableListOf<String>()
        for (f in FILES) {
            val out = File(d, f.name)
            if (out.length() == f.size && sha(out) == f.sha256) continue
            val src = found.filter { it.substringAfterLast('/') == f.name }
            val okFile = src.any { path ->
                val tmp = File(d, f.name + ".part"); tmp.delete()
                Storage.copy(c, path, tmp) && tmp.length() == f.size && sha(tmp) == f.sha256 && tmp.renameTo(out)
            }
            File(d, f.name + ".part").delete()
            if (!okFile) missing += f.name
        }
        return if (missing.isEmpty()) null else "Not found or not the right file: ${missing.joinToString(", ")}. Use the files from the voice pack download (they're checked byte for byte)."
    }

    private fun sha(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i -> val b = ByteArray(1 shl 16); var n: Int; while (i.read(b).also { n = it } > 0) md.update(b, 0, n) }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
