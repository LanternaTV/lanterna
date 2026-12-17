package app.lanterna

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.widget.EditText
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.UUID

/**
 * Jellyfin: your own server's Continue watching and Next up on Home, and titles opened in the Jellyfin app.
 *
 * Sign-in is Jellyfin's Quick Connect (a 6-digit code approved from any signed-in Jellyfin app) or a
 * user name and password. Servers on the network are found with Jellyfin's own discovery broadcast (UDP 7359).
 * Rows: /UserItems/Resume and /Shows/NextUp, merged into Lanterna's Continue watching / Up next with Trakt's.
 * Opening: the Jellyfin Android TV app's start screen takes an "ItemId" extra and shows that item
 * (org.jellyfin.androidtv …/ui/startup/StartupActivity.kt); it must be signed in to the same server.
 * Titles from Trakt or TMDB are found on the server by IMDb/TMDB id (a small cached index of the library).
 */
object Jellyfin {
    const val PKG = "org.jellyfin.androidtv"
    private const val URL_ = "jf_url"; private const val USER = "jf_user"; private const val UID = "jf_uid"
    private const val TOKEN = "jf_token"; private const val SERVER = "jf_server"; private const val DEVICE = "jf_device"

    private fun p(c: Context) = Store.prefs(c)
    fun on(c: Context) = p(c).getString(TOKEN, "")!!.isNotEmpty()
    fun server(c: Context) = p(c).getString(URL_, "")!!
    fun serverName(c: Context) = p(c).getString(SERVER, "")!!.ifEmpty { server(c) }
    fun userName(c: Context) = p(c).getString(USER, "")!!
    fun installed(c: Context) = runCatching { c.packageManager.getPackageInfo(PKG, 0); true }.getOrDefault(false)
    fun signOut(c: Context) {
        runCatching { if (on(c)) call(c, "/Sessions/Logout", "POST") }
        p(c).edit().remove(TOKEN).remove(UID).remove(USER).apply(); index = null; mem.clear()
    }

    private fun device(c: Context) = p(c).getString(DEVICE, null) ?: UUID.randomUUID().toString().replace("-", "").also { p(c).edit().putString(DEVICE, it).apply() }
    private fun authHeader(c: Context, token: String? = p(c).getString(TOKEN, null)) =
        "MediaBrowser Client=\"Lanterna\", Device=\"Projector\", DeviceId=\"${device(c)}\", Version=\"${runCatching { c.packageManager.getPackageInfo(c.packageName, 0).versionName }.getOrNull() ?: "1"}\"" +
            (token?.takeIf { it.isNotEmpty() }?.let { ", Token=\"$it\"" } ?: "")

    private fun http(url: String, method: String, body: String?, auth: String): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method; conn.connectTimeout = 6000; conn.readTimeout = 15000
            conn.setRequestProperty("Authorization", auth)
            conn.setRequestProperty("X-Emby-Authorization", auth)   // servers older than 10.10 only read this one
            conn.setRequestProperty("Accept", "application/json")
            if (body != null) {
                conn.doOutput = true; conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText() ?: ""
            return code to text
        } finally { conn.disconnect() }
    }

    private fun call(c: Context, path: String, method: String = "GET", body: String? = null, base: String = server(c)): String? {
        val (code, text) = http(base.trimEnd('/') + path, method, body, authHeader(c))
        if (code == 401 && on(c)) { p(c).edit().remove(TOKEN).apply(); return null }   // signed out on the server
        return if (code in 200..299) text else null
    }

    // ---- finding the server

    /**
     * Addresses to try for what was typed: as typed when it has a scheme; else https (domains behind a proxy),
     * then http on Jellyfin's port 8096 (a server at home), then plain http.
     */
    fun candidates(raw: String): List<String> {
        val s = raw.trim().trimEnd('/')
        if (s.startsWith("http://") || s.startsWith("https://")) return listOf(s)
        val host = s.substringBefore('/'); val path = s.removePrefix(host)
        val withPort = if (host.contains(':')) s else "$host:8096$path"
        val ip = host.substringBefore(':').all { it.isDigit() || it == '.' }
        return (if (ip) listOf("http://$withPort", "http://$s", "https://$s") else listOf("https://$s", "http://$withPort", "http://$s")).distinct()
    }

    /** Server name at [url], or null if no Jellyfin answers there. Blocking. */
    fun check(url: String): String? = runCatching {
        val (code, text) = http("$url/System/Info/Public", "GET", null, "MediaBrowser Client=\"Lanterna\"")
        if (code !in 200..299) null else JSONObject(text).let { o -> o.optString("ServerName").ifEmpty { "Jellyfin" }.takeIf { o.has("Id") } }
    }.getOrNull()

    /** Jellyfin servers that answer the discovery broadcast within ~2 s: (name, address). Blocking. */
    fun discover(): List<Pair<String, String>> = runCatching {
        DatagramSocket().use { s ->
            s.broadcast = true; s.soTimeout = 2000
            val q = "who is JellyfinServer?".toByteArray()
            s.send(DatagramPacket(q, q.size, InetAddress.getByName("255.255.255.255"), 7359))
            val out = ArrayList<Pair<String, String>>()
            val buf = ByteArray(4096)
            val end = System.currentTimeMillis() + 2000
            while (System.currentTimeMillis() < end) {
                val pk = DatagramPacket(buf, buf.size)
                runCatching { s.receive(pk) }.getOrNull() ?: break
                runCatching { JSONObject(String(pk.data, 0, pk.length)) }.getOrNull()?.let { o ->
                    val addr = o.optString("Address").ifEmpty { "http://${pk.address.hostAddress}:8096" }
                    out += o.optString("Name", "Jellyfin") to addr.trimEnd('/')
                }
            }
            out.distinctBy { it.second }
        }
    }.getOrDefault(emptyList())

    // ---- signing in

    private fun saveLogin(c: Context, url: String, o: JSONObject) {
        val u = o.getJSONObject("User")
        p(c).edit().putString(URL_, url).putString(TOKEN, o.getString("AccessToken")).putString(UID, u.getString("Id"))
            .putString(USER, u.optString("Name")).apply()
        check(url)?.let { p(c).edit().putString(SERVER, it).apply() }
        index = null; mem.clear()
    }

    /** User name + password. Blocking; returns an error or null. */
    fun login(c: Context, url: String, user: String, pw: String): String? = runCatching {
        val (code, text) = http("$url/Users/AuthenticateByName", "POST",
            JSONObject().put("Username", user).put("Pw", pw).toString(), authHeader(c, null))
        when (code) {
            in 200..299 -> { saveLogin(c, url, JSONObject(text)); null }
            401 -> "Wrong user name or password"
            else -> "The server said $code"
        }
    }.getOrElse { "Couldn't reach $url" }

    /** Starts Quick Connect: (code to show, secret to poll with), or null when the server has it turned off. */
    fun quickStart(c: Context, url: String): Pair<String, String>? = runCatching {
        val (code, text) = http("$url/QuickConnect/Initiate", "POST", null, authHeader(c, null))
        if (code !in 200..299) null else JSONObject(text).let { it.getString("Code") to it.getString("Secret") }
    }.getOrNull()

    /** True once the code was approved (and we're signed in). Blocking. */
    fun quickPoll(c: Context, url: String, secret: String): Boolean = runCatching {
        val (code, text) = http("$url/QuickConnect/Connect?secret=$secret", "GET", null, authHeader(c, null))
        if (code !in 200..299 || !JSONObject(text).optBoolean("Authenticated")) return false
        val (c2, t2) = http("$url/Users/AuthenticateWithQuickConnect", "POST", JSONObject().put("Secret", secret).toString(), authHeader(c, null))
        if (c2 !in 200..299) return false
        saveLogin(c, url, JSONObject(t2)); true
    }.getOrDefault(false)

    // ---- rows

    /** Short memory cache, so Home doesn't ask the server on every return. */
    private val mem = HashMap<String, Pair<Long, List<Discover.Item>>>()
    private fun remembered(key: String, ms: Long, load: () -> List<Discover.Item>): List<Discover.Item> {
        mem[key]?.let { (t, v) -> if (System.currentTimeMillis() - t < ms) return v }
        return load().also { mem[key] = System.currentTimeMillis() to it }
    }

    private fun uid(c: Context) = p(c).getString(UID, "")!!

    /** What you started on Jellyfin and didn't finish (movies and episodes). Blocking. */
    fun resume(c: Context): List<Discover.Item> = if (!on(c)) emptyList() else remembered("resume", 60_000L) {
        val json = runCatching { call(c, "/UserItems/Resume?userId=${uid(c)}&limit=20&includeItemTypes=Movie,Episode&fields=ProviderIds&enableImages=false") }.getOrNull()
            ?: runCatching { call(c, "/Users/${uid(c)}/Items/Resume?limit=20&includeItemTypes=Movie,Episode&fields=ProviderIds&enableImages=false") }.getOrNull()
            ?: return@remembered emptyList()
        items(c, json, resume = true)
    }

    /** The next unwatched episode of shows you're watching on Jellyfin. Blocking. */
    fun nextUp(c: Context): List<Discover.Item> = if (!on(c)) emptyList() else remembered("next", 10 * 60_000L) {
        val json = runCatching { call(c, "/Shows/NextUp?userId=${uid(c)}&limit=12&fields=ProviderIds&enableImages=false") }.getOrNull()
            ?: return@remembered emptyList()
        items(c, json, resume = false)
    }

    private fun date(s: String) = runCatching { java.time.OffsetDateTime.parse(s).toInstant().toEpochMilli() }
        .recoverCatching { java.time.Instant.parse(s).toEpochMilli() }.getOrDefault(0L)

    private fun items(c: Context, json: String, resume: Boolean): List<Discover.Item> {
        val arr = JSONObject(json).optJSONArray("Items") ?: return emptyList()
        return (0 until arr.length()).map { arr.getJSONObject(it) }.mapNotNull { o ->
            val ud = o.optJSONObject("UserData") ?: JSONObject()
            val pct = ud.optDouble("PlayedPercentage", 0.0).toInt()
            val at = date(ud.optString("LastPlayedDate"))
            when (o.optString("Type")) {
                "Movie" -> {
                    val ids = o.optJSONObject("ProviderIds") ?: JSONObject()
                    Discover.Item(o.optString("Name"), if (resume) "${pct}% watched" else "", "movie", ids.optString("Imdb").ifEmpty { null },
                        ids.optString("Tmdb").toIntOrNull(), art(c, o.optString("Id"), ids.optString("Tmdb")), if (resume) pct else -1, year = o.optInt("ProductionYear").takeIf { it > 0 }?.toString() ?: "",
                        jf = o.optString("Id"), at = at)
                }
                "Episode" -> {
                    val ids = seriesIds(c, o.optString("SeriesId"))
                    val s = o.optInt("ParentIndexNumber"); val e = o.optInt("IndexNumber")
                    Discover.Item(o.optString("SeriesName"), if (resume) "S${s}E${e} · ${pct}%" else "Next: S${s}E${e}", "series",
                        ids?.optString("Imdb")?.ifEmpty { null }, ids?.optString("Tmdb")?.toIntOrNull(), art(c, o.optString("Id"), ids?.optString("Tmdb")), if (resume) pct else -1,
                        season = s, episode = e, jf = o.optString("Id"), at = at)
                }
                else -> null
            }
        }
    }

    /** Home videos and titles TMDB doesn't know: the server's own thumbnail. TMDB art is used when there is an id. */
    private fun art(c: Context, id: String, tmdb: String?) = if (!tmdb.isNullOrEmpty()) null
        else "${server(c)}/Items/$id/Images/Primary?maxWidth=480&quality=85"

    private val seriesCache = HashMap<String, JSONObject?>()
    private fun seriesIds(c: Context, id: String): JSONObject? = if (id.isEmpty()) null else seriesCache.getOrPut(id) {
        runCatching { call(c, "/Items/$id?userId=${uid(c)}&fields=ProviderIds")?.let { JSONObject(it).optJSONObject("ProviderIds") } }.getOrNull()
    }

    // ---- finding a Trakt / TMDB title on the server

    /** "imdb:tt123" / "tmdb:movie:603" → Jellyfin id, for every movie and show in the library. */
    @Volatile private var index: Pair<Long, Map<String, String>>? = null
    private fun library(c: Context): Map<String, String> {
        index?.let { (t, m) -> if (System.currentTimeMillis() - t < 6 * 3600_000L) return m }
        val json = call(c, "/Items?userId=${uid(c)}&recursive=true&includeItemTypes=Movie,Series&fields=ProviderIds&enableImages=false&enableUserData=false")
            ?: return index?.second ?: emptyMap()
        val arr = JSONObject(json).optJSONArray("Items") ?: JSONArray()
        val m = HashMap<String, String>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i); val ids = o.optJSONObject("ProviderIds") ?: continue
            val kind = if (o.optString("Type") == "Movie") "movie" else "series"
            ids.optString("Imdb").takeIf { it.isNotEmpty() }?.let { m["imdb:$it"] = o.getString("Id") }
            ids.optString("Tmdb").takeIf { it.isNotEmpty() }?.let { m["tmdb:$kind:$it"] = o.getString("Id") }
        }
        index = System.currentTimeMillis() to m
        return m
    }

    /** The title's Jellyfin id (the episode's, for a show with season/episode), or null if the server doesn't have it. Blocking. */
    fun find(c: Context, it: Discover.Item): String? {
        it.jf?.let { id -> return id }
        if (!on(c)) return null
        val kind = if (it.type == "movie") "movie" else "series"
        val lib = library(c)
        val id = it.imdb?.let { im -> lib["imdb:$im"] } ?: it.tmdb?.takeIf { t -> t > 0 }?.let { t -> lib["tmdb:$kind:$t"] } ?: return null
        if (kind == "movie" || it.season <= 0 || it.episode <= 0) return id
        // A show: open the exact episode when the server has it.
        val eps = runCatching { call(c, "/Shows/$id/Episodes?userId=${uid(c)}&season=${it.season}&enableImages=false") }.getOrNull() ?: return id
        val arr = JSONObject(eps).optJSONArray("Items") ?: return id
        return (0 until arr.length()).map { arr.getJSONObject(it) }.firstOrNull { e -> e.optInt("IndexNumber") == it.episode }?.optString("Id") ?: id
    }

    /** Opens the item in the Jellyfin app. Returns an error or null. */
    fun open(c: Context, id: String): String? {
        if (!installed(c)) return "The Jellyfin app isn't installed"
        // The start screen (exported; the ".startup.StartupActivity" alias isn't) shows the item for an "ItemId" extra.
        val i = Intent().setClassName(PKG, "$PKG.ui.startup.StartupActivity").putExtra("ItemId", id)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return runCatching { c.startActivity(i); null }.getOrElse {
            runCatching { c.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(id)).setPackage(PKG).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); null }
                .getOrElse { "Jellyfin didn't open" }
        }
    }
}

/** Settings → Movies & shows → Jellyfin: find the server, then Quick Connect (or user name and password). */
class JellyfinLoginActivity : Page() {
    private val h = Handler(Looper.getMainLooper())
    @Volatile private var stop = false
    private var step = "find"          // find → code
    private var found: List<Pair<String, String>>? = null
    private var url = ""
    private var code: String? = null
    private var status = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Thread { val f = Jellyfin.discover(); h.post { found = f; if (!isFinishing) refresh() } }.start()
    }

    override fun build() {
        title("Connect Jellyfin")
        when (step) {
            "find" -> {
                note("Your Jellyfin server's Continue watching and Next up join the rows on Home, and titles open in the Jellyfin app.")
                heading("SERVER")
                val f = found
                when {
                    f == null -> note("Looking for Jellyfin servers on your network…")
                    f.isEmpty() -> note("None found on this network. Type its address instead.")
                    else -> f.forEach { (name, addr) -> button("$name  ·  $addr") { use(addr) } }
                }
                button("Type the address…") { typeAddress() }
                if (status.isNotEmpty()) note(status)
            }
            "code" -> {
                val k = code
                if (k != null) {
                    note("In the Jellyfin app on your phone or computer (signed in as you), open")
                    note("Settings → Quick Connect, and enter this code:")
                    body.addView(Ui.text(this, k.chunked(3).joinToString(" "), 54f, Ui.TEXT, medium = true).apply { setPadding(0, dp(18), 0, dp(18)); letterSpacing = 0.12f })
                    note("This page closes by itself when you're signed in.")
                } else note("Quick Connect is off on this server.")
                button("Use user name and password instead") { password() }
                if (status.isNotEmpty()) note(status)
            }
        }
    }

    private fun use(addr: String) {
        status = "Checking $addr…"; refresh()
        // Its own thread: the code is polled for up to 10 minutes and must not hold up Home's rows.
        Thread {
            val ok = Jellyfin.candidates(addr).firstOrNull { Jellyfin.check(it) != null }
            if (ok == null) { h.post { status = "No Jellyfin server answered at $addr"; refresh() }; return@Thread }
            url = ok
            val q = Jellyfin.quickStart(this, url)
            h.post { step = "code"; code = q?.first; status = ""; refresh() }
            if (q == null) return@Thread
            val end = System.currentTimeMillis() + 10 * 60_000L
            while (!stop && System.currentTimeMillis() < end) {
                Thread.sleep(3000)
                if (Jellyfin.quickPoll(this, url, q.second)) { h.post { Ui.toast(this, "Connected to Jellyfin"); finish() }; return@Thread }
            }
            if (!stop) h.post { status = "The code expired. Go back and try again."; refresh() }
        }.start()
    }

    private fun typeAddress() {
        val input = EditText(this).apply { setSingleLine(); hint = "192.168.1.10:8096"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI }
        L.Builder(this).setTitle("Jellyfin server address").setView(input)
            .setPositiveButton("Connect") { _, _ -> input.text.toString().takeIf { it.isNotBlank() }?.let { use(it) } }
            .setNegativeButton("Cancel", null).show()
    }

    private fun password() {
        val box = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL; setPadding(dp(20), 0, dp(20), 0) }
        val user = EditText(this).apply { setSingleLine(); hint = "User name" }
        val pw = EditText(this).apply { setSingleLine(); hint = "Password"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        box.addView(user); box.addView(pw)
        L.Builder(this).setTitle("Sign in to Jellyfin").setView(box)
            .setPositiveButton("Sign in") { _, _ ->
                val u = user.text.toString().trim(); val p = pw.text.toString()
                status = "Signing in…"; refresh()
                Thread {
                    val err = Jellyfin.login(this, url, u, p)
                    h.post { if (err == null) { Ui.toast(this, "Connected to Jellyfin"); finish() } else { status = err; refresh() } }
                }.start()
            }.setNegativeButton("Cancel", null).show()
    }

    override fun onDestroy() { stop = true; super.onDestroy() }
}
