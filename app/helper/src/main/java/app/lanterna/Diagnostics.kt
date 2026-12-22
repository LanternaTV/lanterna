package app.lanterna

import android.content.Context

/**
 * Off by default. When on, Lanterna keeps small trace files for bug reports (row locator, English overlay, Trakt,
 * pause card, picker, voice recordings). Switching it off deletes them: they can show what you watched or said.
 */
object Diagnostics {
    @Volatile var on = false
    private val FILES = listOf("live.log", "live-missing.log", "voice.log", "home.log", "locate.log", "locate_last.png", "trakt.log", "pausecard.log", "picker.log", "keylag.log")
    fun load(c: Context) { on = Store.prefs(c).getBoolean("diagnostics", false); if (!on) clear(c) }
    fun set(c: Context, v: Boolean) { on = v; Store.prefs(c).edit().putBoolean("diagnostics", v).apply(); if (!v) clear(c) }
    private fun clear(c: Context) = runCatching {
        val dir = c.getExternalFilesDir(null) ?: return@runCatching
        FILES.forEach { java.io.File(dir, it).delete() }
        java.io.File(dir, "voice").deleteRecursively()
    }
}
