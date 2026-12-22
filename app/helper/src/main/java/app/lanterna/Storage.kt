package app.lanterna

import android.content.Context
import java.io.File

/**
 * Files the user brought on a USB stick or put in the Download folder (from a phone or computer), for when the
 * projector can't download them itself. Android doesn't let apps read those folders, so the shell user does it
 * through local ADB (switched on only for the moment, as setup does). Only finds and copies: whatever is copied is
 * checked by its caller (voice pack: SHA-256; apps: package name and developer signature) before it's used.
 */
object Storage {
    /** Paths the shell may touch: no quotes, no shell characters. */
    private val SAFE = Regex("^/[A-Za-z0-9 ._()+,@=-]+(/[A-Za-z0-9 ._()+,@=-]+)*$")

    /** Runs [block] with local ADB on (nested calls reuse it), and switches ADB back off afterwards if it was off. */
    fun <T> session(c: Context, block: () -> T): T {
        val wasOn = LocalAdb.ensureOn(c)
        try { return block() } finally {
            if (!wasOn && !Store.prefs(c).getBoolean(Setup.KEEP_ADB, false)) runCatching { AdbState.disable(c) }
        }
    }

    /**
     * Files named [names] (exact names, or "*.apk") in Download and on each USB stick, up to two folders deep.
     * Blocking. Throws if ADB can't start.
     */
    fun find(c: Context, names: List<String>): List<String> = session(c) {
        val pattern = names.filter { Regex("^[A-Za-z0-9._*-]+$").matches(it) }.joinToString(" -o ") { "-name '$it'" }
        if (pattern.isEmpty()) return@session emptyList()
        // /storage/XXXX-XXXX are USB sticks and SD cards; emulated/self are internal storage (covered by Download).
        val out = LocalAdb.exec("for d in /sdcard/Download /storage/*; do case \"\$d\" in /storage/emulated|/storage/self) continue;; esac; " +
            "find \"\$d\" -maxdepth 3 -type f \\( $pattern \\) 2>/dev/null; done", 60_000)
        out.lines().map { it.trim() }.filter { it.startsWith("/") && SAFE.matches(it) && !it.contains("/Android/") }.distinct()
    }

    /** Copies [path] to [dest] (in this app's own folder). True when it arrived. Blocking. */
    fun copy(c: Context, path: String, dest: File): Boolean {
        if (!SAFE.matches(path) || !SAFE.matches(dest.absolutePath)) return false
        dest.parentFile?.mkdirs(); dest.delete()
        return session(c) {
            LocalAdb.exec("cp '$path' '${dest.absolutePath}' && echo copied", 600_000).trim().endsWith("copied")
        } && dest.exists()
    }
}
