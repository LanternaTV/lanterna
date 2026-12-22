package app.lanterna

import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import org.json.JSONObject

/** Plain-English reasons for failed downloads, with what to try. The raw Java text ("Unable to resolve host…") helps nobody. */
object Net {
    /** A failure the user can act on: [title] is one line, [advice] says what to try. */
    class Problem(val title: String, val advice: String) {
        override fun toString() = "$title\n\n$advice"
    }

    private fun cause(t: Throwable): Throwable {
        var x: Throwable = t
        repeat(5) { if (x is UnknownHostException || x is SSLException || x is SocketTimeoutException || x is ConnectException) return x; x = x.cause ?: return x }
        return x
    }

    fun explain(t: Throwable, host: String = "github.com"): Problem = when (val e = cause(t)) {
        is UnknownHostException -> Problem("The projector couldn't find $host.",
            "Its network didn't answer the name lookup (DNS), so nothing could be downloaded. Try:\n" +
                "• check the projector is online: open any streaming app;\n" +
                "• set your router's DNS, or the projector's in XGIMI's network settings, to 1.1.1.1 or 8.8.8.8;\n" +
                "• or connect the projector to another network, such as a phone hotspot, just for the download.")
        is SocketTimeoutException, is ConnectException, is NoRouteToHostException -> Problem("$host didn't answer.",
            "The network may be slow, or it blocks $host. Try again in a minute, or use another network such as a phone hotspot.")
        is SSLException -> Problem("The secure connection to $host failed.",
            "Check the projector's date and time (a wrong clock breaks secure connections), then try again. " +
                "Some networks also intercept secure connections; another network such as a phone hotspot may work.")
        else -> Problem("The download didn't work.", e.message ?: e.javaClass.simpleName)
    }

    /** HTTP status codes from GitHub. */
    fun http(code: Int, host: String = "github.com"): Problem = when (code) {
        403, 429 -> Problem("$host is limiting this network right now.", "GitHub allows a few lookups an hour per network. Try again in an hour.")
        404 -> Problem("The file isn't on $host any more.", "A newer Lanterna may have a new address for it.")
        in 500..599 -> Problem("$host had a problem ($code).", "Try again in a few minutes.")
        else -> Problem("The download didn't work ($code).", "Try again in a few minutes.")
    }

    // ------------------------------------------------------------ downloads with a DNS fallback

    /** An open HTTP response. Close [stream] (or call [close]) when done. [length] is -1 when unknown. */
    class Resp(val code: Int, val length: Long, val stream: InputStream, val url: URL, val viaDoh: Boolean, val close: () -> Unit)

    /**
     * GET over HTTPS. Uses the system's name lookup first; when that fails (the network's DNS doesn't know or blocks the
     * host, as on the first RS30 Pro report), looks the host up with DNS over HTTPS at 1.1.1.1 / 8.8.8.8 and connects to
     * that address with the real host name, so the certificate is checked exactly as usual. Follows redirects.
     * Throws IOExceptions; [explain] turns them into words. Blocking.
     */
    fun get(url: String, headers: Map<String, String> = emptyMap(), connectMs: Int = 15_000, readMs: Int = 30_000): Resp {
        val first = runCatching { system(url, headers, connectMs, readMs) }
        first.getOrNull()?.let { return it }
        val e = first.exceptionOrNull()!!
        if (cause(e) !is UnknownHostException) throw e
        return try { viaDoh(URL(url), headers, connectMs, readMs, 6) } catch (t: Throwable) {
            // Keep the original "couldn't find the host" when the fallback couldn't find it either.
            if (t is UnknownHostException) throw e else throw t
        }
    }

    /** For the self-check: always the DNS-over-HTTPS path, as if the network's DNS had failed. */
    fun getViaDoh(url: String): Resp = viaDoh(URL(url), emptyMap(), 15_000, 30_000, 6)

    private fun system(url: String, headers: Map<String, String>, connectMs: Int, readMs: Int): Resp {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = connectMs; readTimeout = readMs; instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Lanterna"); headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        val code = try { conn.responseCode } catch (t: Throwable) { conn.disconnect(); throw t }
        if (!conn.url.protocol.equals("https", true)) { conn.disconnect(); throw SSLException("redirected to an insecure address") }
        val body = if (code in 200..299) conn.inputStream else (conn.errorStream ?: java.io.ByteArrayInputStream(ByteArray(0)))
        return Resp(code, conn.contentLengthLong, body, conn.url, false) { conn.disconnect() }
    }

    private val dohCache = HashMap<String, Pair<Long, List<InetAddress>>>()

    /** A, then AAAA records for [host] from Cloudflare (1.1.1.1), else Google (8.8.8.8). Both are reached by address. */
    fun resolve(host: String): List<InetAddress> {
        synchronized(dohCache) { dohCache[host]?.let { (at, a) -> if (System.currentTimeMillis() - at < 600_000) return a } }
        val servers = listOf("https://1.1.1.1/dns-query?name=%s&type=%s", "https://8.8.8.8/resolve?name=%s&type=%s")
        for (srv in servers) {
            val out = mutableListOf<InetAddress>()
            for (type in listOf("A", "AAAA")) runCatching {
                val c = (URL(srv.format(host, type)).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6_000; readTimeout = 6_000; setRequestProperty("Accept", "application/dns-json")
                }
                try {
                    if (c.responseCode == 200) {
                        val ans = JSONObject(c.inputStream.bufferedReader().readText()).optJSONArray("Answer")
                        if (ans != null) for (i in 0 until ans.length()) ans.getJSONObject(i).let { a ->
                            val t = a.optInt("type"); val d = a.optString("data")
                            if ((t == 1 && Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(d)) || (t == 28 && Regex("^[0-9a-fA-F:]+$").matches(d)))
                                out += InetAddress.getByName(d)   // a literal address: no lookup happens
                        }
                    }
                } finally { c.disconnect() }
            }
            if (out.isNotEmpty()) { synchronized(dohCache) { dohCache[host] = System.currentTimeMillis() to out }; return out }
        }
        throw UnknownHostException(host)
    }

    private fun viaDoh(url: URL, headers: Map<String, String>, connectMs: Int, readMs: Int, redirects: Int): Resp {
        if (!url.protocol.equals("https", true)) throw SSLException("refusing an insecure address")
        val host = url.host; val port = if (url.port > 0) url.port else 443
        var last: Throwable = UnknownHostException(host)
        for (ip in resolve(host)) {
            val plain = Socket()
            try {
                plain.connect(InetSocketAddress(ip, port), connectMs); plain.soTimeout = readMs
                // Passing the host name sets SNI; the certificate must then match that name, as a normal connection would.
                val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(plain, host, port, true) as SSLSocket
                ssl.startHandshake()
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)) { ssl.close(); throw SSLPeerUnverifiedException("certificate isn't for $host") }
                val path = (url.path.ifEmpty { "/" }) + (url.query?.let { "?$it" } ?: "")
                val req = StringBuilder("GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: Lanterna\r\nAccept-Encoding: identity\r\nConnection: close\r\n")
                headers.forEach { (k, v) -> if (!k.contains('\n') && !v.contains('\n')) req.append(k).append(": ").append(v).append("\r\n") }
                req.append("\r\n")
                ssl.outputStream.apply { write(req.toString().toByteArray(Charsets.ISO_8859_1)); flush() }
                val inp = BufferedInputStream(ssl.inputStream, 64 * 1024)
                val status = line(inp); val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: throw java.io.IOException("bad answer from $host")
                val h = HashMap<String, String>()
                while (true) { val l = line(inp); if (l.isEmpty()) break; val k = l.substringBefore(':').trim().lowercase(); h[k] = l.substringAfter(':').trim() }
                if (code in 300..399 && h["location"] != null) {
                    ssl.close()
                    if (redirects <= 0) throw java.io.IOException("too many redirects")
                    return viaDoh(URL(url, h["location"]), headers, connectMs, readMs, redirects - 1)
                }
                val len = h["content-length"]?.toLongOrNull() ?: -1L
                val body: InputStream = when {
                    h["transfer-encoding"]?.contains("chunked", true) == true -> Chunked(inp)
                    len >= 0 -> Limited(inp, len)
                    else -> inp
                }
                val closing = object : FilterInputStream(body) { override fun close() { runCatching { ssl.close() } } }
                return Resp(code, len, closing, url, true) { runCatching { ssl.close() } }
            } catch (t: Throwable) { runCatching { plain.close() }; last = t; if (t is SSLException) throw t }
        }
        throw last
    }

    private fun line(i: InputStream): String {
        val sb = StringBuilder()
        while (true) {
            val b = i.read(); if (b < 0) { if (sb.isEmpty()) throw java.io.EOFException("connection closed") else break }
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 16_384) throw java.io.IOException("header too long")
        }
        return sb.toString()
    }

    private class Limited(i: InputStream, private var left: Long) : FilterInputStream(i) {
        override fun read(): Int = if (left <= 0) -1 else super.read().also { if (it >= 0) left-- }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = super.read(b, off, minOf(len.toLong(), left).toInt()); if (n > 0) left -= n; return n
        }
    }

    private class Chunked(private val i: InputStream) : InputStream() {
        private var left = 0L; private var done = false
        private fun next(): Boolean {
            if (done) return false
            if (left == 0L) {
                var l = line(i); if (l.isEmpty()) l = line(i)   // CRLF after the previous chunk
                left = l.substringBefore(';').trim().toLong(16)
                if (left == 0L) { done = true; return false }
            }
            return true
        }
        override fun read(): Int { if (!next()) return -1; val b = i.read(); if (b >= 0) left--; return b }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (!next()) return -1
            val n = i.read(b, off, minOf(len.toLong(), left).toInt()); if (n > 0) left -= n; return n
        }
    }
}
