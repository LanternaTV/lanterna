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

    /**
     * Downloads the pack from the project's release ([Project.VOICE_PACK_URL] + file name). Blocking; call off the
     * main thread. [progress] gets 0..100. Returns null on success or a short reason.
     */
    fun download(c: Context, progress: (Int) -> Unit): String? {
        if (Project.VOICE_PACK_URL.isEmpty()) return "No download address in this build"
        if (downloading) return "Already downloading"
        downloading = true
        try {
            val d = dir(c).apply { mkdirs() }
            val total = FILES.sumOf { it.size }
            var doneBytes = 0L
            for (f in FILES) {
                val out = File(d, f.name)
                if (out.length() == f.size && sha(out) == f.sha256) { doneBytes += f.size; continue }
                val tmp = File(d, f.name + ".part")
                val conn = (URL(Project.VOICE_PACK_URL + f.name).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000; readTimeout = 30_000; instanceFollowRedirects = true
                }
                if (conn.responseCode !in 200..299) return "Download failed (${conn.responseCode})"
                conn.inputStream.use { inp ->
                    tmp.outputStream().use { o ->
                        val buf = ByteArray(1 shl 16); var n: Int
                        while (inp.read(buf).also { n = it } > 0) {
                            o.write(buf, 0, n); doneBytes += n
                            progress((doneBytes * 100 / total).toInt())
                        }
                    }
                }
                if (sha(tmp) != f.sha256) { tmp.delete(); return "${f.name} didn't match its checksum — try again" }
                tmp.renameTo(out)
            }
            progress(100)
            return null
        } catch (t: Throwable) {
            return t.message ?: t.javaClass.simpleName
        } finally { downloading = false }
    }

    private fun sha(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { i -> val b = ByteArray(1 shl 16); var n: Int; while (i.read(b).also { n = it } > 0) md.update(b, 0, n) }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
