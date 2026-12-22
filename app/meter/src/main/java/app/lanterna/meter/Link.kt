package app.lanterna.meter

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Lanterna's phone-remote server on the projector (port 8765). Pairs the same way as the phone remote page:
 * Lanterna shows a 6-digit code, the phone sends it back and gets a token.
 */
class Link(ctx: Context) {
    private val prefs = ctx.getSharedPreferences("link", Context.MODE_PRIVATE)
    var host: String get() = prefs.getString("host", "lanterna.local")!!; set(v) { prefs.edit().putString("host", v.trim()).remove("ip").apply() }

    /**
     * The projector's IP, looked up once and remembered. Requests go to the IP, never the name: Android keeps a
     * name lookup for only a couple of seconds, and a .local (mDNS) lookup can take from a tenth of a second to
     * several seconds, which made nearly every remote press lag. Looked up again only if the IP stops answering.
     */
    @Volatile private var ip: String? = prefs.getString("ip", null)
    private fun target(): String {
        if (host.matches(Regex("[0-9.]+|\\[?[0-9a-fA-F:]+\\]?"))) return host
        ip?.let { return it }
        val a = runCatching { java.net.InetAddress.getAllByName(host).firstOrNull { it is java.net.Inet4Address } ?: java.net.InetAddress.getByName(host) }.getOrNull()
            ?: throw Failed("Can't find $host. Type the projector's IP address instead (Lanterna → Settings → Phone remote shows it).")
        return a.hostAddress!!.also { ip = it; prefs.edit().putString("ip", it).apply() }
    }
    /** Looks the projector up now (call when the app opens, off the main thread). */
    fun warm() = runCatching { target() }
    private var token: String? get() = prefs.getString("token", null); set(v) { prefs.edit().putString("token", v).apply() }
    val paired get() = token != null

    class Failed(msg: String, val needsPairing: Boolean = false) : Exception(msg)

    fun post(path: String, body: JSONObject = JSONObject(), timeoutMs: Int = 15_000): JSONObject =
        try { postOnce(path, body, timeoutMs) }
        catch (e: Failed) {
            // The remembered IP may be stale (DHCP gave the projector a new one): look the name up again, once.
            if (e.needsPairing || ip == null || e.message?.startsWith("Can't reach") != true) throw e
            ip = null; prefs.edit().remove("ip").apply(); postOnce(path, body, timeoutMs)
        }

    private fun postOnce(path: String, body: JSONObject, timeoutMs: Int): JSONObject {
        val t = target()
        val c = URL("http://${if (':' in t && !t.startsWith("[")) "[$t]" else t}:8765$path").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.doOutput = true
            c.connectTimeout = 3000; c.readTimeout = timeoutMs; c.useCaches = false
            c.setRequestProperty("Content-Type", "application/json")
            token?.let { c.setRequestProperty("X-Token", it) }
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            val text = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText() ?: "{}"
            val o = runCatching { JSONObject(text) }.getOrDefault(JSONObject())
            if (code == 401 || o.optString("error") == "pair") { token = null; throw Failed("Pair with Lanterna again", needsPairing = true) }
            if (code == 404) throw Failed("This Lanterna is too old for that: update it on the projector")
            if (code >= 400) throw Failed(o.optString("error", "Lanterna answered $code"))
            return o
        } catch (e: Failed) { throw e
        } catch (e: java.net.UnknownHostException) { throw Failed("Can't find $host. Type the projector's IP address instead (Lanterna → Settings → Phone remote shows it).")
        } catch (e: java.io.IOException) { throw Failed("Can't reach Lanterna at $host (${e.javaClass.simpleName}). Same Wi-Fi? Phone remote on?")
        } finally { c.disconnect() }
    }

    /** Asks Lanterna to show a pairing code on the projector. */
    fun pairStart() { post("/api/pair/start").optString("error").takeIf { it.isNotEmpty() }?.let { throw Failed(it) } }
    fun pair(code: String) {
        val o = post("/api/pair", JSONObject().put("code", code))
        token = o.optString("token").ifEmpty { throw Failed(o.optString("error", "Pairing failed")) }
    }
    fun forget() { token = null }

    // ---- remote
    /** A remote button: up/down/left/right/ok/back/home/quick/menu/playpause/ff/rew/volup/voldown/mute. Null = done. */
    fun key(k: String): String? = post("/api/key", JSONObject().put("k", k), 4000).optString("error").ifEmpty { null }
    /** Replaces the text in the projector's focused text box. */
    fun text(t: String): String? = post("/api/text", JSONObject().put("t", t), 4000).optString("error").ifEmpty { null }
    /** Starting to type afresh: [t] is what the box holds now (for boxes Lanterna types into key by key). */
    fun textReset(t: String) { runCatching { post("/api/text", JSONObject().put("t", t).put("reset", true), 4000) } }
    fun enter(): String? = post("/api/enter", timeoutMs = 4000).optString("error").ifEmpty { null }
    /** What Lanterna said it did with a spoken command ("did"), or an error. */
    fun voice(t: String): JSONObject = post("/api/voice", JSONObject().put("t", t), 10_000)
    /** Is a text box focused (text, value, hint) and what's playing (playing: title, sub, app, playing). */
    fun state(): JSONObject = post("/api/state", timeoutMs = 4000)

    fun info() = post("/api/meter/info")
    /** Shows a step; true if Lanterna had to open the clip (HDR / Dolby switches take a moment to settle). */
    fun show(clip: String, step: Int): Boolean {
        val o = post("/api/meter/show", JSONObject().put("clip", clip).put("step", step), 20_000)
        if (o.has("error")) throw Failed(o.getString("error"))
        return o.optBoolean("opened")
    }
    /** Projector light off (room light only) or back on. */
    fun light(on: Boolean) { post("/api/meter/light", JSONObject().put("on", on)).optString("error").takeIf { it.isNotEmpty() }?.let { throw Failed(it) } }
    fun close() = runCatching { post("/api/meter/close") }
    fun save(o: JSONObject) = runCatching { post("/api/meter/save", o) }
}
