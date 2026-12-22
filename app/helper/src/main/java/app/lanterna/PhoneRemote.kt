package app.lanterna

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Phone remote: a small web page served by Lanterna on the home network (port 8765).
 * Open http://<projector-ip>:8765 on a phone → pair once with a 6-digit code shown on the projector →
 * D-pad / Back / Home / volume / media buttons, and typing straight into the focused text box.
 *
 * Runs inside the key service (always on). Buttons use the service's own actions (Android 13+ D-pad global
 * actions, media keys, volume); typing uses ACTION_SET_TEXT on the focused text field. Only Menu uses local ADB.
 * Every request except the page itself needs a token handed out after pairing. Turn off in Settings → Phone remote.
 */
object PhoneRemote {
    const val PORT = 8765
    private const val ON = "phone_remote_on"
    private const val TOKENS = "phone_remote_tokens"

    @Volatile private var server: ServerSocket? = null
    // Bounded: a flood of connections is turned away instead of piling up until the process runs out of sockets.
    private val pool = ThreadPoolExecutor(3, 3, 30, TimeUnit.SECONDS, ArrayBlockingQueue(16))
    private val rnd = SecureRandom()
    @Volatile private var code: String? = null
    @Volatile private var codeUntil = 0L
    @Volatile private var codeTries = 0
    @Volatile private var lastCodeAt = 0L
    // Brute-force guard: after 3 codes with wrong guesses, pairing pauses for 15 minutes.
    @Volatile private var badCodes = 0
    @Volatile private var lockedUntil = 0L
    private val pairLock = Any()

    fun on(c: Context) = Store.prefs(c).getBoolean(ON, true)
    fun set(c: Context, v: Boolean) {
        Store.prefs(c).edit().putBoolean(ON, v).apply()
        KeyRemapService.instance?.let { if (v) start(it) else stop() }
    }
    fun phones(c: Context) = Store.prefs(c).getStringSet(TOKENS, emptySet())!!.size
    fun forgetPhones(c: Context) = Store.prefs(c).edit().remove(TOKENS).apply()

    /** The projector's address(es) on the home network, e.g. "http://<projector-ip>:8765". */
    fun addresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>()
            .map { "http://${it.hostAddress}:$PORT" }
    }.getOrDefault(emptyList())

    fun start(svc: KeyRemapService) {
        if (server != null || !on(svc)) return
        val s = runCatching { ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(PORT)) } }.getOrNull() ?: return
        server = s
        runCatching { Mdns.start(svc) }
        Thread({
            while (!s.isClosed) {
                val sock = runCatching { s.accept() }.getOrNull() ?: if (s.isClosed) break else continue
                try { pool.execute { runCatching { sock.use { handle(svc, it) } } } }
                catch (_: java.util.concurrent.RejectedExecutionException) { runCatching { sock.close() } }
            }
        }, "phone-remote").start()
    }

    fun stop() { runCatching { server?.close() }; server = null; runCatching { Mdns.stop() } }

    // ------------------------------------------------------------ HTTP

    private class Req(val method: String, val path: String, val token: String?, val body: String,
        val host: String?, val origin: String?, val json: Boolean)

    private fun read(sock: Socket): Req? {
        sock.soTimeout = 5000
        val deadline = System.currentTimeMillis() + 10_000 // whole request, so a client dribbling bytes can't hold a thread
        val inp = BufferedInputStream(sock.getInputStream())
        fun line(): String? {
            val sb = StringBuilder()
            while (true) {
                if (System.currentTimeMillis() > deadline) return null
                val b = inp.read(); if (b < 0) return if (sb.isEmpty()) null else sb.toString()
                if (b == '\n'.code) return sb.toString().trimEnd('\r')
                sb.append(b.toChar()); if (sb.length > 4096) return null
            }
        }
        val first = line()?.split(' ') ?: return null
        if (first.size < 2) return null
        var len = 0; var token: String? = null; var host: String? = null; var origin: String? = null; var json = false
        var headers = 0
        while (true) {
            val h = line() ?: return null
            if (h.isEmpty()) break
            if (++headers > 60) return null
            val i = h.indexOf(':'); if (i < 0) continue
            val k = h.substring(0, i).trim().lowercase(); val v = h.substring(i + 1).trim()
            if (k == "content-length") len = v.toIntOrNull()?.coerceIn(0, 64_000) ?: 0
            if (k == "x-token") token = v
            if (k == "host") host = v.lowercase()
            if (k == "origin") origin = v.lowercase()
            if (k == "content-type") json = v.lowercase().startsWith("application/json")
        }
        val buf = ByteArray(len); var got = 0
        while (got < len) { if (System.currentTimeMillis() > deadline) return null; val r = inp.read(buf, got, len - got); if (r < 0) break; got += r }
        return Req(first[0], first[1].substringBefore('?'), token, String(buf, 0, got, Charsets.UTF_8), host, origin, json)
    }

    private fun send(out: OutputStream, code: Int, type: String, body: ByteArray) {
        val status = when (code) { 200 -> "OK"; 401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"; 429 -> "Too Many Requests"; else -> "Error" }
        out.write(("HTTP/1.1 $code $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
        out.write(body); out.flush()
    }
    private fun json(out: OutputStream, o: JSONObject, code: Int = 200) = send(out, code, "application/json", o.toString().toByteArray())

    /** Names this server answers to. Anything else (e.g. a website that re-pointed its own domain here) is refused. */
    private fun hostOk(h: String?): Boolean {
        if (h == null) return false
        val name = h.substringBeforeLast(':').trim('[', ']')
        if (name == Mdns.HOST || name == "localhost" || name == "127.0.0.1") return true
        return addresses().any { it.removePrefix("http://").substringBefore(':') == name }
    }

    private fun handle(svc: KeyRemapService, sock: Socket) {
        val r = read(sock) ?: return
        val out = sock.getOutputStream()
        // DNS rebinding / other websites: only our own names, and only our own page may call the API.
        if (!hostOk(r.host)) return send(out, 403, "text/plain", "Forbidden".toByteArray())
        if (r.path.startsWith("/api/")) {
            if (r.origin != null && !hostOk(r.origin.removePrefix("http://").removePrefix("https://"))) return json(out, JSONObject().put("error", "origin"), 403)
            if (r.method != "POST" || !r.json) return json(out, JSONObject().put("error", "bad request"), 403)
        }
        if (r.method == "GET" && (r.path == "/" || r.path == "/index.html")) {
            val html = svc.assets.open("remote.html").use { it.readBytes() }
            return send(out, 200, "text/html; charset=utf-8", L.page(svc, String(html)).toByteArray())
        }
        if (r.method == "GET") when (r.path) {
            "/manifest.json" -> return send(out, 200, "application/manifest+json", MANIFEST.toByteArray())
            "/sw.js" -> return send(out, 200, "text/javascript", SW.toByteArray())
            "/icon-192.png" -> return send(out, 200, "image/png", icon(192))
            "/icon-512.png" -> return send(out, 200, "image/png", icon(512))
        }
        val body = runCatching { JSONObject(r.body.ifEmpty { "{}" }) }.getOrDefault(JSONObject())
        when (r.path) {
            "/api/pair/start" -> return json(out, pairStart(svc))
            "/api/pair" -> return json(out, pair(svc, body.optString("code")))
        }
        if (r.token == null || r.token !in Store.prefs(svc).getStringSet(TOKENS, emptySet())!!) return json(out, JSONObject().put("error", "pair"), 401)
        if (r.path == "/api/forget") { // "Forget this phone": the token stops working here too
            synchronized(pairLock) { val p = Store.prefs(svc); p.edit().putStringSet(TOKENS, p.getStringSet(TOKENS, emptySet())!! - r.token).apply() }
            return json(out, JSONObject().put("ok", true))
        }
        val res = JSONObject()
        when (r.path) {
            "/api/state" -> {
                val n = focusedText(svc)
                // Never read a password field back to the phone.
                res.put("text", n != null).put("value", if (n == null || n.isPassword) "" else n.text?.toString() ?: "")
                    .put("hint", n?.hintText?.toString() ?: "")
                n?.recycle()
                NowPlaying.get(svc)?.let { res.put("playing", it) }
            }
            "/api/key" -> key(svc, body.optString("k"))?.let { res.put("error", it) }
            "/api/text" -> if (body.optBoolean("reset")) typed = body.optString("t") // the phone started typing afresh
                else setText(svc, body.optString("t"))?.let { res.put("error", it) }
            "/api/enter" -> enter(svc)?.let { res.put("error", it) }
            "/api/voice" -> voice(svc, body.optString("t"), res)
            "/api/voice/listen" -> if (body.optBoolean("stop")) Voice.hide() else Voice.phoneListening(svc, body.optString("t"))
            "/api/backup" -> return json(out, Backup.export(svc, secrets = false)) // keys and sign-ins stay on the projector
            "/api/modelinfo" -> { // the zip from "Help support your model" (already stripped of identifying details)
                val f = ModelInfo.latest(svc) ?: return json(out, JSONObject().put("error", "none"), 404)
                return send(out, 200, "application/zip", f.readBytes())
            }
            // Lanterna Meter (phone camera app): show measurement steps, read picture settings, save results.
            "/api/meter/info" -> return json(out, Meter.info(svc))
            "/api/meter/show" -> return json(out, Meter.show(svc, body.optString("clip"), body.optInt("step")))
            "/api/meter/close" -> Meter.close()
            "/api/meter/light" -> return json(out, Meter.light(svc, body.optBoolean("on", true)))
            "/api/meter/save" -> return json(out, Meter.save(svc, body))
            "/api/restore" -> runCatching { res.put("restored", Backup.restore(svc, body.getJSONObject("backup"))) }
                .onFailure { res.put("error", "Not a Lanterna backup") }
            else -> return json(out, JSONObject().put("error", "not found"), 404)
        }
        json(out, res.put("ok", !res.has("error")))
    }

    /** A command said (or typed) on the phone: same matcher as the remote's voice button, shown on the projector. */
    private fun voice(svc: KeyRemapService, text: String, res: JSONObject) {
        val t = text.trim()
        if (t.isEmpty()) { res.put("error", "Didn't catch that"); return }
        Voice.dictation?.let { typing ->
            val words = Voice.forSearch(t)
            Voice.say(svc, words.replaceFirstChar { it.uppercase() }, "Searching", hideMs = 1800)
            res.put("did", "Searching for “$words”")
            svc.mainExecutor.execute { runCatching { typing(words) } }
            return
        }
        var used = t
        var cmd = runCatching { Commands.match(svc, t) }.getOrNull()
        if (cmd == null && CloudSpeech.smartReady(svc)) CloudSpeech.fixCommand(svc, t)?.let { f ->
            runCatching { Commands.match(svc, f) }.getOrNull()?.let { cmd = it; used = f }
        }
        val said = used.replaceFirstChar { it.uppercase() }
        val c = cmd
        if (c == null) {
            Voice.say(svc, said, "Not sure what to do with that", ok = false)
            res.put("error", "Not sure what to do with “$t”"); res.put("smart", if (!CloudSpeech.smartReady(svc)) "off (online voice ${if (CloudSpeech.on(svc)) "on" else "off"})" else CloudSpeech.lastSmartError ?: "no fix"); return
        }
        Voice.say(svc, said, c.description, hideMs = 2500)
        res.put("did", c.description)
        svc.mainExecutor.execute { c.run()?.let { err -> Voice.say(svc, c.description, err, ok = false) } }
    }

    // ------------------------------------------------------------ "install as app" (manifest, worker, icon)

    private const val MANIFEST = """{"name":"Lanterna Remote","short_name":"Lanterna","start_url":"/","scope":"/","display":"standalone",
"background_color":"#000000","theme_color":"#000000","orientation":"portrait",
"icons":[{"src":"/icon-192.png","sizes":"192x192","type":"image/png","purpose":"any maskable"},
{"src":"/icon-512.png","sizes":"512x512","type":"image/png","purpose":"any maskable"}]}"""
    /** Network-only worker: present so browsers treat the page as an app; it never caches anything. */
    private const val SW = "self.addEventListener('fetch', e => e.respondWith(fetch(e.request)));"

    private val icons = HashMap<Int, ByteArray>()
    /** Black tile with a green D-pad ring, drawn once per size. */
    private fun icon(px: Int): ByteArray = synchronized(icons) {
        icons.getOrPut(px) {
            val b = android.graphics.Bitmap.createBitmap(px, px, android.graphics.Bitmap.Config.ARGB_8888)
            val cv = android.graphics.Canvas(b); cv.drawColor(android.graphics.Color.BLACK)
            val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            val c = px / 2f
            p.style = android.graphics.Paint.Style.STROKE; p.strokeWidth = px * 0.07f; p.color = Ui.PRIMARY
            cv.drawCircle(c, c, px * 0.27f, p)
            p.style = android.graphics.Paint.Style.FILL; p.color = android.graphics.Color.WHITE
            cv.drawCircle(c, c, px * 0.11f, p)
            java.io.ByteArrayOutputStream().also { b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        }
    }

    // ------------------------------------------------------------ pairing

    /** A fresh 6-digit code valid for [ms]; [announce] shows it on the projector (the phone page asked for it). */
    fun newCode(c: Context, announce: Boolean, ms: Long = 90_000): String = synchronized(pairLock) {
        if (codeTries > 0) badCodes++ // the previous code had wrong guesses and was never used
        val k = "%06d".format(rnd.nextInt(1_000_000))
        code = k; codeUntil = System.currentTimeMillis() + ms; codeTries = 0; lastCodeAt = System.currentTimeMillis()
        if (announce) Voice.say(c, "Phone remote code: $k", "Type it on your phone · expires in ${ms / 1000} s", ok = true, hideMs = ms)
        k
    }

    private fun pairStart(c: Context): JSONObject = synchronized(pairLock) {
        val now = System.currentTimeMillis()
        if (now < lockedUntil) return JSONObject().put("error", "Too many wrong codes. Try again in ${(lockedUntil - now) / 60_000 + 1} min")
        if (badCodes >= 3) {
            badCodes = 0; code = null; lockedUntil = now + 15 * 60_000
            Voice.say(c, "Phone pairing paused", "Too many wrong codes · try again in 15 minutes", ok = false)
            return JSONObject().put("error", "Too many wrong codes. Try again in 15 min")
        }
        if (now - lastCodeAt < 5_000 && code != null) return JSONObject().put("ok", true)
        newCode(c, announce = true)
        return JSONObject().put("ok", true)
    }

    private fun pair(c: Context, entered: String): JSONObject = synchronized(pairLock) {
        val cur = code
        if (cur == null || System.currentTimeMillis() > codeUntil) return JSONObject().put("error", "Code expired, ask for a new one")
        if (++codeTries > 5) { code = null; badCodes++; return JSONObject().put("error", "Too many tries, ask for a new code") }
        if (entered.trim() != cur) return JSONObject().put("error", "Wrong code")
        code = null; codeTries = 0; badCodes = 0
        val token = ByteArray(16).also { rnd.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val p = Store.prefs(c)
        p.edit().putStringSet(TOKENS, p.getStringSet(TOKENS, emptySet())!! + token).apply()
        Voice.say(c, "Phone connected", "You can use it as a remote now")
        return JSONObject().put("ok", true).put("token", token)
    }

    // ------------------------------------------------------------ actions

    private fun key(svc: KeyRemapService, k: String): String? {
        if (LightSaver.wake(svc)) return null // picture was off: this press only turns it back on
        val am = svc.getSystemService(AudioManager::class.java)
        val music = AudioManager.STREAM_MUSIC
        fun g(a: Int) = if (svc.performGlobalAction(a)) null else "Not available"
        return when (k) {
            "up" -> g(AccessibilityService.GLOBAL_ACTION_DPAD_UP)
            "down" -> g(AccessibilityService.GLOBAL_ACTION_DPAD_DOWN)
            "left" -> g(AccessibilityService.GLOBAL_ACTION_DPAD_LEFT)
            "right" -> g(AccessibilityService.GLOBAL_ACTION_DPAD_RIGHT)
            "ok" -> g(AccessibilityService.GLOBAL_ACTION_DPAD_CENTER)
            "back" -> g(AccessibilityService.GLOBAL_ACTION_BACK)
            "home" -> g(AccessibilityService.GLOBAL_ACTION_HOME)
            "volup" -> { am.adjustStreamVolume(music, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI); null }
            "voldown" -> { am.adjustStreamVolume(music, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI); null }
            "mute" -> { am.adjustStreamVolume(music, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI); null }
            "playpause" -> { Media.key(svc, 85); null }
            "next" -> { Media.key(svc, 87); null }
            "ff" -> { Media.key(svc, 90); null }   // seek forward in the playing video (media session)
            "rew" -> { Media.key(svc, 89); null }  // seek back
            "prev" -> { Media.key(svc, 88); null }
            "brightness", "iris", "picture" -> { val id = if (k == "picture") "picture_mode" else k
                val s = Shortcuts.find(svc, id); if (s == null) "Not found on this projector" else { svc.mainExecutor.execute { s.launch(svc) }; null } }
            "quick" -> { val s = Shortcuts.find(svc, "quick_panel"); if (s == null) "Quick panel not found" else { svc.mainExecutor.execute { s.launch(svc) }; null } }
            // Only if ADB is already on: a phone must never be able to switch on unauthenticated ADB for the network.
            "menu" -> if (!LocalAdb.portOpen()) "Menu works only while ADB is on (Settings → Device & ADB)" else runCatching {
                LocalAdb.exec("input keyevent 82"); null
            }.getOrElse { "Couldn't press Menu" }
            else -> "Unknown button"
        }
    }

    /**
     * The text box to type into. Classic views report input focus; Jetpack Compose apps (Nuvio) often don't while
     * the on-screen keyboard has focus, so we also search the app windows (not the keyboard's) for an editable
     * field, preferring a focused one.
     */
    private fun focusedText(svc: KeyRemapService): AccessibilityNodeInfo? {
        runCatching { svc.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()?.let { if (it.isEditable) return it }
        val roots = runCatching {
            svc.windows.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                .sortedByDescending { it.isActive || it.isFocused }.mapNotNull { it.root }
        }.getOrNull().orEmpty().ifEmpty { listOfNotNull(svc.rootInActiveWindow) }
        var first: AccessibilityNodeInfo? = null
        for (root in roots) {
            val q = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
            var seen = 0
            while (q.isNotEmpty() && seen < 3000) {
                val n = q.removeFirst(); seen++
                if (n.isEditable && n.isVisibleToUser) {
                    if (n.isFocused) return n
                    if (first == null) first = n
                }
                for (i in 0 until n.childCount) n.getChild(i)?.let { q.add(it) }
            }
            if (first != null) return first
        }
        return null
    }

    /** What the key fallback has typed so far in the current box (so each change sends only the difference). */
    @Volatile private var typed = ""

    private fun setText(svc: KeyRemapService, t: String): String? {
        LightSaver.wake(svc)
        val n = focusedText(svc) ?: return typeKeys(t)
        try {
            val ok = n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, t) })
            n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, t.length)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, t.length)
            })
            return if (ok) null else "That text box didn't accept typing"
        } finally { n.recycle() }
    }

    /**
     * For text boxes that aren't Android views (TizenTube / Cobalt, games, web views): types the change as real key
     * presses through local ADB — Backspace for what was removed, `input text` for what was added. Only while ADB is
     * already on (the phone must never be able to switch it on). Plain ASCII only: `input text` can't do more.
     */
    private fun typeKeys(t: String): String? {
        if (!LocalAdb.portOpen()) return "Select a text box on the projector first (this app's box needs ADB on: Settings → Device & ADB)"
        val keep = typed.commonPrefixWith(t).length
        val del = typed.length - keep
        val add = t.substring(keep)
        if (add.any { it.code !in 32..126 }) return "Only plain letters and digits can be typed into this app"
        val cmds = ArrayList<String>()
        if (del > 0) cmds += "input keyevent " + List(del) { "67" }.joinToString(" ")
        if (add.isNotEmpty()) cmds += "input text '" + add.replace("'", "'\\''").replace(" ", "%s") + "'"
        if (cmds.isEmpty()) return null
        return runCatching { LocalAdb.exec(cmds.joinToString("; ")); typed = t; null }.getOrElse { "Couldn't type on the projector" }
    }

    private fun enter(svc: KeyRemapService): String? {
        val n = focusedText(svc)
        val ok = n?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) == true
        n?.recycle()
        if (ok) return null
        // No editor action: an Enter key would go to the on-screen keyboard (it would press its highlighted key),
        // so only send one when no keyboard is showing.
        val imeShown = runCatching { svc.windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD } }.getOrDefault(false)
        if (imeShown) return "This app's search starts by itself — or press Done on the projector keyboard"
        if (!LocalAdb.portOpen()) return "Press OK on the projector to search"
        return runCatching { LocalAdb.exec("input keyevent 66"); null }.getOrElse { "Couldn't press Enter" }
    }
}

/**
 * What's playing, from Android's media sessions (title + app + playing/paused), for the phone remote.
 * Read through local ADB (`dumpsys media_session`), only while a phone is looking and only if ADB is already on;
 * refreshed in the background every few seconds so requests never wait on it.
 */
object NowPlaying {
    @Volatile private var cached: JSONObject? = null
    @Volatile private var askedAt = 0L
    @Volatile private var running = false

    fun get(c: Context): JSONObject? {
        askedAt = System.currentTimeMillis()
        if (!running) { running = true; Thread({ loop(c.applicationContext) }, "now-playing").start() }
        return cached
    }

    private fun loop(c: Context) {
        try {
            while (System.currentTimeMillis() - askedAt < 15_000) {
                cached = if (AdbState.enabled(c)) runCatching { parse(c, LocalAdb.exec("dumpsys media_session", 4000)) }.getOrNull() else null
                Thread.sleep(4000)
            }
        } finally { running = false; cached = null }
    }

    private fun parse(c: Context, out: String): JSONObject? {
        var pkg = ""; var state = 0
        var best: JSONObject? = null
        for (raw in out.lineSequence()) {
            val l = raw.trim()
            when {
                l.startsWith("package=") -> { pkg = l.removePrefix("package="); state = 0 }
                l.startsWith("state=PlaybackState") -> state = Regex("state=\\w+\\((\\d+)\\)").find(l)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                l.startsWith("metadata:") && (state == 3 || state == 2) -> {
                    val d = l.substringAfter("description=", "").split(",").map { it.trim() }.filter { it.isNotEmpty() && it != "null" }
                    if (d.isEmpty()) continue
                    val o = JSONObject().put("title", d[0]).put("sub", d.drop(1).firstOrNull() ?: "")
                        .put("app", Discover.label(c, pkg)).put("playing", state == 3)
                    if (state == 3) return o
                    if (best == null) best = o
                }
            }
        }
        return best
    }
}
