package app.lanterna

/**
 * Project links shown in Settings → About. Fill these in before a public release (empty = the row is hidden).
 */
object Project {
    const val NAME = "Lanterna"
    const val SOURCE_URL = "https://github.com/LanternaTV/lanterna"
    const val DONATE_URL = "https://ko-fi.com/ursonor99"
    const val UPI_ID = ""            // e.g. name@bank (shown as a UPI QR for supporters in India)
    /** Where the optional offline voice pack is downloaded from (file names are appended). */
    const val VOICE_PACK_URL = "https://github.com/LanternaTV/lanterna/releases/download/voice-pack-1/" // release assets

    /** Credits and required notices (also in docs/NOTICE.md). */
    val CREDITS = """
        Lanterna is free and open source (GPL-3.0). It is an independent app for XGIMI projectors; it is not made,
        endorsed or supported by XGIMI.

        This product uses the TMDB API but is not endorsed or certified by TMDB. Movie and show data and images:
        themoviedb.org.

        Built with:
        • sherpa-onnx (Apache License 2.0)
        • NVIDIA Canary 180M Flash speech model (CC-BY-4.0)
        • ONNX Runtime (MIT)
        • Google ML Kit text recognition (ML Kit terms)
        • Weather data by Open-Meteo (CC-BY 4.0)
        • Test photos: NASA (public domain; NASA does not endorse Lanterna): Earthrise (AS08-14-2383),
          astronaut portrait (jsc2026e035015), aurora from the ISS (iss072e820937)

        Optional services you can connect with your own keys: Trakt, Groq, Google (YouTube Data API).
    """.trimIndent()
}
