package app.lanterna

import android.content.Context

/**
 * XGIMI's 3D mode, set the way its own menu does (PictureManager.set3dMode → IDisplayManager.enable3D):
 * 22 = enable3D(format), 24 = current format (1 off, 2 side-by-side, 3 top-bottom).
 * XGIMI only accepts it while video is playing (10 = isVideoPlaying), and not for HDR, game mode or 120 Hz.
 * It changes how the frame is unpacked, never the picture's position or focus.
 */
object ThreeD {
    private const val SVC = "xgimi.hardware.gmpf.IDisplayManager/default"
    val NAMES = listOf("Off", "Top-bottom", "Side-by-side")
    private val CODES = listOf(1, 3, 2)
    @Volatile var last: Int = 0; private set   // index into NAMES

    private fun int(out: String) = Regex("Parcel\\(\\s*[0-9a-f]{8} ([0-9a-f]{8})").find(out)?.groupValues?.get(1)?.toLong(16)?.toInt()

    /** Current mode (index into NAMES), or null if it couldn't be read. Blocking: call off the main thread. */
    fun read(c: Context): Int? = runCatching {
        LocalAdb.ensureOn(c)
        CODES.indexOf(int(LocalAdb.exec("service call $SVC 24")) ?: return null).takeIf { it >= 0 }?.also { last = it }
    }.getOrNull()

    /** Sets the mode; returns null when it took, otherwise why not. Blocking. */
    fun set(c: Context, i: Int): String? = runCatching {
        LocalAdb.ensureOn(c)
        if (i != 0 && int(LocalAdb.exec("service call $SVC 10")) != 1) return "Start the video playing first"
        LocalAdb.exec("service call $SVC 22 i32 ${CODES[i]}")
        Thread.sleep(400)
        if (read(c) == i) null else "The projector didn't accept it (HDR, game mode and 120 Hz don't allow 3D)"
    }.getOrElse { "Couldn't change it: ${it.message}" }
}
