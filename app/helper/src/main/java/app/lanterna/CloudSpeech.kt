package app.lanterna

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Online speech-to-text for the voice button: any OpenAI-style
 * `POST {base}/audio/transcriptions` service. Default: Groq's free Whisper large-v3-turbo.
 * Only the short clip recorded while the voice button is held is sent. The API key is typed by
 * the user (Voice settings) or imported once from a file the user puts on the projector.
 * Falls back to the on-projector Canary model if the request fails (if the user keeps that on).
 */
object CloudSpeech {
    private const val ENGINE = "voice_engine"          // "local" | "cloud"
    private const val BASE = "voice_cloud_base"
    private const val MODEL = "voice_cloud_model"
    private const val KEY = "voice_cloud_key"
    private const val FALLBACK = "voice_cloud_fallback"
    const val DEFAULT_BASE = "https://api.groq.com/openai/v1"
    const val DEFAULT_MODEL = "whisper-large-v3" // full model: noticeably better with accented English than turbo
    private const val TURBO = "whisper-large-v3-turbo"
    private const val MODEL_SET = "voice_cloud_model_user_set"
    /** Words the commands use, to steer Whisper toward the right spellings. */
    private const val PROMPT = "Open SmartTube. Open Nuvio. Moonlight. Just Player. HDMI 1. HDMI 2. Volume up. Volume down. " +
        "Mute. Quick panel. Tilt shift. XGIMI menu. Keystone. Picture mode. Brightness. Iris. Sleep in 30 minutes. Go home. " +
        "Search YouTube for cricket highlights. Play Oppenheimer in Nuvio. Continue Jailer."

    /** Command examples + titles currently on Home, so names are spelled the way TMDB has them. */
    private fun prompt(): String {
        val titles = Discover.knownTitles().joinToString(", ")
        return if (titles.isEmpty()) PROMPT else (PROMPT + " Titles: " + titles).take(800)
    }

    private fun p(c: Context) = Store.prefs(c)
    fun on(c: Context) = p(c).getString(ENGINE, "local") == "cloud"
    fun setOn(c: Context, v: Boolean) = p(c).edit().putString(ENGINE, if (v) "cloud" else "local").apply()
    fun base(c: Context) = p(c).getString(BASE, DEFAULT_BASE)!!.takeIf { it.startsWith("https://") } ?: DEFAULT_BASE
    fun model(c: Context): String {
        val m = p(c).getString(MODEL, DEFAULT_MODEL)!!
        // Earlier versions saved turbo as the default; move those to the full model unless the user picked turbo.
        return if (m == TURBO && !p(c).getBoolean(MODEL_SET, false)) DEFAULT_MODEL else m
    }
    fun key(c: Context) = p(c).getString(KEY, "")!!
    fun hasKey(c: Context) = key(c).isNotBlank()
    fun fallback(c: Context) = p(c).getBoolean(FALLBACK, true)
    fun setFallback(c: Context, v: Boolean) = p(c).edit().putBoolean(FALLBACK, v).apply()
    fun setService(c: Context, base: String, model: String) =
        // https only: the API key and your voice go to this address.
        p(c).edit().putString(BASE, base.trim().trimEnd('/').takeIf { it.startsWith("https://") } ?: DEFAULT_BASE).putString(MODEL, model.trim().ifEmpty { DEFAULT_MODEL })
            .putBoolean(MODEL_SET, model.trim().isNotEmpty() && model.trim() != DEFAULT_MODEL).apply()
    fun setKey(c: Context, k: String) = p(c).edit().putString(KEY, k.trim()).apply()

    /** Key file the user can drop from a computer: adb shell 'echo KEY > /sdcard/Android/data/app.lanterna/files/voice_api_key.txt' */
    fun keyFile(c: Context) = File(c.getExternalFilesDir(null), "voice_api_key.txt")

    /** Imports and deletes the key file. Returns true if a key was found. */
    fun importKeyFile(c: Context): Boolean {
        val f = keyFile(c)
        val k = runCatching { f.readText().trim() }.getOrDefault("")
        runCatching { f.delete() }
        if (k.isEmpty()) return false
        setKey(c, k); return true
    }

    fun masked(c: Context) = key(c).let { if (it.length < 8) "not set" else it.take(4) + "…" + it.takeLast(4) }

    private fun wav(samples: FloatArray): ByteArray {
        val o = ByteArrayOutputStream(44 + samples.size * 2)
        fun le32(v: Int) { o.write(v and 0xff); o.write(v shr 8 and 0xff); o.write(v shr 16 and 0xff); o.write(v shr 24 and 0xff) }
        fun le16(v: Int) { o.write(v and 0xff); o.write(v shr 8 and 0xff) }
        val bytes = samples.size * 2
        o.write("RIFF".toByteArray()); le32(36 + bytes); o.write("WAVEfmt ".toByteArray()); le32(16); le16(1); le16(1)
        le32(16_000); le32(32_000); le16(2); le16(16); o.write("data".toByteArray()); le32(bytes)
        for (v in samples) le16((v.coerceIn(-1f, 1f) * 32767).toInt())
        return o.toByteArray()
    }

    /** 16 kHz mono samples -> text via the online service. Blocking; throws on any failure. */
    fun transcribe(c: Context, samples: FloatArray): String = try {
        post(c, samples, model(c))
    } catch (e: IllegalStateException) {
        // Model not offered (any more)? Try turbo once before giving up to the on-projector engine.
        if (model(c) != TURBO && e.message?.startsWith("HTTP 4") == true) post(c, samples, TURBO) else throw e
    }

    private fun post(c: Context, samples: FloatArray, model: String): String {
        val boundary = "----lanterna" + System.nanoTime()
        val body = ByteArrayOutputStream()
        fun field(name: String, value: String) {
            body.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
        }
        field("model", model); field("language", "en"); field("response_format", "json"); field("temperature", "0"); field("prompt", prompt())
        body.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"voice.wav\"\r\nContent-Type: audio/wav\r\n\r\n".toByteArray())
        body.write(wav(samples)); body.write("\r\n--$boundary--\r\n".toByteArray())
        val conn = (URL(base(c) + "/audio/transcriptions").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 4000; readTimeout = 8000
            setRequestProperty("Authorization", "Bearer " + key(c))
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText() ?: ""
            if (code !in 200..299) throw IllegalStateException("HTTP $code ${text.take(160)}")
            return JSONObject(text).optString("text").trim().trimEnd('.', '!', '?', ',').trim()
        } finally { conn.disconnect() }
    }

    // ------------------------------------------------------------ smarter understanding (text model)

    private const val SMART = "voice_smart"
    private const val CHAT_MODEL = "llama-3.1-8b-instant"
    fun smart(c: Context) = p(c).getBoolean(SMART, true)
    fun setSmart(c: Context, v: Boolean) = p(c).edit().putBoolean(SMART, v).apply()
    fun smartReady(c: Context) = on(c) && hasKey(c) && smart(c)

    @Volatile var lastSmartError: String? = null
    @Volatile private var chatModel: String? = null

    @Volatile private var modelIds: List<String>? = null
    /** Text models the service offers right now (Groq retires models without notice). Cached until a request fails. */
    private fun models(c: Context): List<String> = modelIds ?: runCatching {
        val conn = (URL(base(c) + "/models").openConnection() as HttpURLConnection).apply {
            connectTimeout = 3000; readTimeout = 4000; setRequestProperty("Authorization", "Bearer " + key(c))
        }
        val arr = JSONObject(conn.inputStream.bufferedReader().readText()).getJSONArray("data")
        (0 until arr.length()).map { arr.getJSONObject(it).getString("id") }
    }.getOrDefault(emptyList()).also { if (it.isNotEmpty()) modelIds = it }

    private fun usable(id: String) = listOf("whisper", "guard", "tts", "playai", "orpheus", "distil", "compound").none { id.contains(it, true) }

    /** A big model for recommendations (knows films better), from what's offered now. */
    private fun bigModel(c: Context): String? {
        val ids = models(c)
        return listOf("openai/gpt-oss-120b", "llama-3.3-70b-versatile", "meta-llama/llama-4-maverick-17b-128e-instruct", "moonshotai/kimi-k2-instruct",
            "qwen/qwen3-32b", "openai/gpt-oss-20b").firstOrNull { it in ids }
    }

    /** Picks a text model the service actually offers (Groq retires models), preferring small fast ones. */
    private fun model4chat(c: Context): String {
        chatModel?.let { return it }
        val prefer = listOf(CHAT_MODEL, "openai/gpt-oss-20b", "llama-3.3-70b-versatile", "openai/gpt-oss-120b", "gemma2-9b-it")
        val ids = models(c)
        val pick = prefer.firstOrNull { it in ids }
            ?: ids.firstOrNull { id -> usable(id) }
            ?: CHAT_MODEL
        chatModel = pick
        return pick
    }

    private fun chat(c: Context, system: String, user: String): String? {
        val r = chatOnce(c, system, user, model4chat(c))
        if (r == null && lastSmartError?.startsWith("HTTP 4") == true) { chatModel = null; return chatOnce(c, system, user, model4chat(c)) }
        return r
    }

    private fun chatOnce(c: Context, system: String, user: String, model: String): String? {
        lastSmartError = null
        val body = JSONObject().put("model", model).put("temperature", 0).put("max_tokens", 300)
            .put("messages", org.json.JSONArray()
                .put(JSONObject().put("role", "system").put("content", system))
                .put(JSONObject().put("role", "user").put("content", user)))
        val conn = (URL(base(c) + "/chat/completions").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 3000; readTimeout = 5000
            setRequestProperty("Authorization", "Bearer " + key(c)); setRequestProperty("Content-Type", "application/json")
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            if (conn.responseCode !in 200..299) {
                lastSmartError = "HTTP ${conn.responseCode} ($model) " + (conn.errorStream?.bufferedReader()?.readText()?.take(120) ?: ""); return null
            }
            val text = conn.inputStream.bufferedReader().readText()
            val out = JSONObject(text).getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content").trim()
                .trim('"', '\'', '.', ' ').lineSequence().first().trim()
            return out.takeUnless { it.isEmpty() || it.equals("NONE", true) }
        } finally { conn.disconnect() }
    }

    /** A longer free-form answer from the text model (several lines). Blocking; null on failure or with no key. */
    fun ask(c: Context, system: String, user: String, maxTokens: Int = 500, temperature: Double = 0.8): String? {
        if (!hasKey(c)) return null
        fun once(model: String): String? {
            val body = JSONObject().put("model", model).put("temperature", temperature).put("max_tokens", maxTokens)
                .put("messages", org.json.JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", user)))
            val conn = (URL(base(c) + "/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"; doOutput = true; connectTimeout = 4000; readTimeout = 15000
                setRequestProperty("Authorization", "Bearer " + key(c)); setRequestProperty("Content-Type", "application/json")
            }
            try {
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
                if (conn.responseCode !in 200..299) {
                    lastSmartError = "HTTP ${conn.responseCode} ($model) " + (conn.errorStream?.bufferedReader()?.readText()?.take(160) ?: ""); return null }
                return JSONObject(conn.inputStream.bufferedReader().readText()).getJSONArray("choices").getJSONObject(0)
                    .getJSONObject("message").optString("content").trim().ifEmpty { null }
            } finally { conn.disconnect() }
        }
        // A bigger model knows films better; fall back to the everyday one. Each failure is kept in lastSmartError.
        fun tryOnce(m: String?) = m?.let { runCatching { once(it) }.onFailure { e -> lastSmartError = "$m: ${e.message}" }.getOrNull() }
        tryOnce(bigModel(c))?.let { return it }
        tryOnce(model4chat(c))?.let { return it }
        chatModel = null; modelIds = null // the list may be stale: fetch it again once
        return tryOnce(bigModel(c)) ?: tryOnce(model4chat(c))
    }

    /**
     * Rewrites a misheard command ("open j love 1 in new view") into one Lanterna understands ("play jailer in nuvio").
     * Blocking; null when it can't tell. Uses Groq's free text model with the same key.
     */
    fun fixCommand(c: Context, heard: String): String? = runCatching {
        val apps = Apps.list(c).joinToString(", ") { it.second }
        val titles = Discover.knownTitles().take(30).joinToString(", ")
        chat(c, """You correct misheard voice commands for a TV projector used by an English speaker in ${Region.gl(c).let { Region.name(it) }}.
Reply with ONLY the corrected command in lowercase plain words, or NONE if it is not a command.
Commands: open <app>; play <movie or show title>; pick something <mood/genre/length> (for recommendations, e.g. "pick something funny under two hours"); continue <title>; search youtube for <words>; hdmi 1; hdmi 2; volume up; volume down; volume <number>; mute; unmute; pause; play; next; previous; sleep in <n> minutes; cancel sleep timer; picture mode; brightness; iris; keystone; quick panel; go home; go back; settings; wifi; bluetooth.
Installed apps: $apps. (Nuvio is often misheard as new view, no view, nowyo, nubio; SmartTube as smart up.)
Titles on the home screen: $titles.
App open on screen now: ${Commands.frontApp(c)?.let { Discover.label(c, it) } ?: "none (home screen)"}.
If the request names an app, keep that app in the corrected command (e.g. "4k 60fps in tizentube" → "search tizentube for 4k 60fps"); if it names none, don't add one.
Fix words that sound like an app, a title or a command. Keep the meaning; never invent a different request.""", heard)
    }.onFailure { lastSmartError = it.message }.getOrNull()

    /** Best guess at the movie/show title meant by [spoken] (sound-alikes, partial names). Blocking; null if unsure. */
    fun fixTitle(c: Context, spoken: String): String? = runCatching {
        val titles = Discover.knownTitles().take(30).joinToString(", ")
        chat(c, """A viewer in ${Region.name(Region.gl(c))} asked a TV to play a movie or show; speech recognition heard the title below.
Reply with ONLY the real title they most likely meant (use these if one fits: $titles), or NONE if you can't tell.""", spoken)
    }.getOrNull()
}
