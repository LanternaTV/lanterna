package app.lanterna

import android.content.Context
import android.net.wifi.WifiManager
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface

/**
 * Makes the projector answer to "lanterna.local" on the home network, so the phone remote lives at
 * http://lanterna.local:8765 instead of an IP address that changes. Plain multicast DNS (what phones and computers
 * use for .local names): answers only "lanterna.local → this projector's address" on the local network. Nothing
 * goes to the internet. Shares port 5353 with Android's own mDNS service.
 */
object Mdns {
    const val HOST = "lanterna.local"
    private val LABELS = listOf("lanterna", "local")
    private const val PORT = 5353
    private val GROUP: InetAddress by lazy { InetAddress.getByName("224.0.0.251") }

    @Volatile private var sock: MulticastSocket? = null
    private var lock: WifiManager.MulticastLock? = null
    @Volatile private var lastIp: Inet4Address? = null

    fun start(c: Context) {
        if (sock != null) return
        val app = c.applicationContext
        Thread({ runCatching { run(app) } }, "mdns").start()
    }

    fun stop() {
        runCatching { sock?.close() }; sock = null
        runCatching { lock?.release() }; lock = null
    }

    /** The projector's home-network IPv4 address and its interface (Wi-Fi or Ethernet). */
    private fun local(): Pair<NetworkInterface, Inet4Address>? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && it.supportsMulticast() && !it.name.startsWith("tun") && !it.name.startsWith("p2p") }
            .flatMap { ni -> ni.inetAddresses.toList().filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }.map { ni to it } }
            .sortedBy { (ni, _) -> if (ni.name.startsWith("wlan")) 0 else 1 }
            .firstOrNull()
    }.getOrNull()

    private fun run(c: Context) {
        lock = (c.getSystemService(Context.WIFI_SERVICE) as WifiManager).createMulticastLock("lanterna-mdns").apply { setReferenceCounted(false); acquire() }
        val s = MulticastSocket(null).apply { reuseAddress = true; bind(InetSocketAddress(PORT)); timeToLive = 255 }
        sock = s
        // Keeps the group membership and the announced address current when the network changes.
        Thread({
            var joinedOn: String? = null
            while (!s.isClosed) {
                val l = local()
                if (l != null && (l.first.name != joinedOn || l.second != lastIp)) {
                    runCatching { s.joinGroup(InetSocketAddress(GROUP, PORT), l.first) }
                    joinedOn = l.first.name; lastIp = l.second
                    repeat(2) { runCatching { send(s, answer(l.second, 0, null, cacheFlush = true, ttl = 120), InetSocketAddress(GROUP, PORT), l.first) }; Thread.sleep(1000) }
                }
                Thread.sleep(15_000)
            }
        }, "mdns-watch").start()
        val buf = ByteArray(9000)
        while (!s.isClosed) {
            val p = DatagramPacket(buf, buf.size)
            runCatching { s.receive(p) }.onFailure { if (s.isClosed) return }
            runCatching { reply(s, p) }
        }
    }

    private fun reply(s: MulticastSocket, p: DatagramPacket) {
        val d = p.data; val n = p.length
        if (n < 12) return
        val id = u16(d, 0); val flags = u16(d, 2); val qd = u16(d, 4)
        if (flags and 0x8000 != 0) return // a response, not a question
        var off = 12
        var want = false; var unicast = false; var question: ByteArray? = null
        repeat(qd) {
            val start = off
            val (name, end) = readName(d, off, n) ?: return
            if (end + 4 > n) return
            val type = u16(d, end); val cls = u16(d, end + 2)
            off = end + 4
            if (name.equals(HOST, ignoreCase = true) && (type == 1 || type == 255)) {
                want = true
                if (cls and 0x8000 != 0) unicast = true
                question = encName() + byteArrayOf(0, 1, 0, 1)
            }
            if (start == off) return
        }
        if (!want) return
        val (ni, ip) = local() ?: return
        val legacy = p.port != PORT // a plain DNS client asking directly: answer it like normal DNS
        val msg = answer(ip, if (legacy) id else 0, if (legacy) question else null, cacheFlush = !legacy, ttl = if (legacy) 10 else 120)
        val to = when { legacy -> InetSocketAddress(p.address, p.port); unicast -> InetSocketAddress(p.address, PORT); else -> InetSocketAddress(GROUP, PORT) }
        send(s, msg, to, ni)
    }

    private fun send(s: MulticastSocket, msg: ByteArray, to: InetSocketAddress, ni: NetworkInterface) {
        if (to.address.isMulticastAddress) runCatching { s.networkInterface = ni }
        s.send(DatagramPacket(msg, msg.size, to))
    }

    private fun answer(ip: Inet4Address, id: Int, question: ByteArray?, cacheFlush: Boolean, ttl: Int): ByteArray {
        val o = ByteArrayOutputStream()
        fun w16(v: Int) { o.write(v shr 8 and 0xFF); o.write(v and 0xFF) }
        w16(id); w16(0x8400); w16(if (question != null) 1 else 0); w16(1); w16(0); w16(0)
        question?.let { o.write(it) }
        o.write(encName()); w16(1); w16(if (cacheFlush) 0x8001 else 0x0001)
        w16(ttl shr 16); w16(ttl and 0xFFFF); w16(4); o.write(ip.address)
        return o.toByteArray()
    }

    private fun encName(): ByteArray {
        val o = ByteArrayOutputStream()
        LABELS.forEach { l -> val b = l.toByteArray(); o.write(b.size); o.write(b) }
        o.write(0)
        return o.toByteArray()
    }

    private fun u16(d: ByteArray, i: Int) = (d[i].toInt() and 0xFF shl 8) or (d[i + 1].toInt() and 0xFF)

    /** Reads a (possibly compressed) DNS name; returns it and the offset just after it in the message. */
    private fun readName(d: ByteArray, start: Int, n: Int): Pair<String, Int>? {
        val parts = mutableListOf<String>()
        var i = start; var end = -1; var jumps = 0
        while (true) {
            if (i >= n) return null
            val len = d[i].toInt() and 0xFF
            when {
                len == 0 -> { if (end < 0) end = i + 1; break }
                len and 0xC0 == 0xC0 -> {
                    if (i + 1 >= n || ++jumps > 10) return null
                    if (end < 0) end = i + 2
                    i = ((len and 0x3F) shl 8) or (d[i + 1].toInt() and 0xFF)
                }
                else -> {
                    if (i + 1 + len > n) return null
                    parts += String(d, i + 1, len, Charsets.UTF_8); i += 1 + len
                }
            }
        }
        return parts.joinToString(".") to end
    }
}
