package app.lanterna

import android.graphics.Bitmap
import android.graphics.Color

/**
 * Minimal QR Code encoder (byte mode, error correction M, versions 1–6 = up to 106 bytes), enough for the
 * phone-remote link. Follows ISO/IEC 18004 the same way Project Nayuki's reference encoder does.
 */
object QrCode {
    // Per version 1..6, error correction level M.
    private val ECC_PER_BLOCK = intArrayOf(10, 16, 26, 18, 24, 16)
    private val NUM_BLOCKS = intArrayOf(1, 1, 1, 2, 2, 4)
    private val RAW_CODEWORDS = intArrayOf(26, 44, 70, 100, 134, 172)
    private val ALIGN = arrayOf(intArrayOf(), intArrayOf(6, 18), intArrayOf(6, 22), intArrayOf(6, 26), intArrayOf(6, 30), intArrayOf(6, 34))

    /** Square bitmap with a 4-module quiet zone; [px] = size of one module in pixels. */
    fun bitmap(text: String, px: Int = 10): Bitmap {
        val m = encode(text.toByteArray(Charsets.UTF_8))
        val n = m.size; val q = 4; val side = (n + 2 * q) * px
        val bmp = Bitmap.createBitmap(side, side, Bitmap.Config.RGB_565)
        bmp.eraseColor(Color.WHITE)
        val row = IntArray(px * n)
        for (y in 0 until n) {
            for (x in 0 until n) { val c = if (m[y][x]) Color.BLACK else Color.WHITE; for (k in 0 until px) row[x * px + k] = c }
            for (k in 0 until px) bmp.setPixels(row, 0, row.size, q * px, (q + y) * px + k, row.size, 1)
        }
        return bmp
    }

    fun encode(data: ByteArray): Array<BooleanArray> {
        val v = (1..6).firstOrNull { 12 + 8 * data.size <= dataCodewords(it) * 8 } ?: throw IllegalArgumentException("Text too long for QR")
        // ---- data bits
        val bits = ArrayList<Boolean>()
        fun put(value: Int, len: Int) { for (i in len - 1 downTo 0) bits += (value ushr i) and 1 != 0 }
        put(0b0100, 4); put(data.size, 8); data.forEach { put(it.toInt() and 0xFF, 8) }
        val cap = dataCodewords(v) * 8
        put(0, minOf(4, cap - bits.size))
        while (bits.size % 8 != 0) bits += false
        var pad = 0xEC
        while (bits.size < cap) { put(pad, 8); pad = pad xor 0xEC xor 0x11 }
        val bytes = IntArray(bits.size / 8) { i -> (0 until 8).fold(0) { a, k -> (a shl 1) or if (bits[i * 8 + k]) 1 else 0 } }
        val all = addEcc(bytes, v)

        val size = v * 4 + 17
        val mod = Array(size) { BooleanArray(size) }
        val fn = Array(size) { BooleanArray(size) }
        fun set(x: Int, y: Int, dark: Boolean) { mod[y][x] = dark; fn[y][x] = true }
        // timing
        for (i in 0 until size) { set(6, i, i % 2 == 0); set(i, 6, i % 2 == 0) }
        // finders
        for ((cx, cy) in listOf(3 to 3, size - 4 to 3, 3 to size - 4))
            for (dy in -4..4) for (dx in -4..4) {
                val x = cx + dx; val y = cy + dy
                if (x in 0 until size && y in 0 until size) { val d = maxOf(Math.abs(dx), Math.abs(dy)); set(x, y, d != 2 && d != 4) }
            }
        // alignment
        val al = ALIGN[v - 1]; val last = al.size - 1
        for (i in al.indices) for (j in al.indices) {
            if ((i == 0 && j == 0) || (i == 0 && j == last) || (i == last && j == 0)) continue
            for (dy in -2..2) for (dx in -2..2) set(al[i] + dx, al[j] + dy, maxOf(Math.abs(dx), Math.abs(dy)) != 1)
        }
        drawFormat(0, size, ::set) // reserve
        // codewords (zigzag)
        var i = 0
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (vert in 0 until size) for (j in 0..1) {
                val x = right - j
                val up = ((right + 1) and 2) == 0
                val y = if (up) size - 1 - vert else vert
                if (!fn[y][x] && i < all.size * 8) { mod[y][x] = (all[i ushr 3] ushr (7 - (i and 7))) and 1 != 0; i++ }
            }
            right -= 2
        }
        // best mask
        var best = 0; var bestScore = Int.MAX_VALUE
        for (mask in 0..7) {
            applyMask(mod, fn, mask); drawFormat(mask, size, ::set)
            val s = penalty(mod); if (s < bestScore) { bestScore = s; best = mask }
            applyMask(mod, fn, mask)
        }
        applyMask(mod, fn, best); drawFormat(best, size, ::set)
        return mod
    }

    private fun dataCodewords(v: Int) = RAW_CODEWORDS[v - 1] - ECC_PER_BLOCK[v - 1] * NUM_BLOCKS[v - 1]

    private fun drawFormat(mask: Int, size: Int, set: (Int, Int, Boolean) -> Unit) {
        val data = (0 shl 3) or mask // level M = 00
        var rem = data
        repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
        val b = ((data shl 10) or rem) xor 0x5412
        fun bit(i: Int) = (b ushr i) and 1 != 0
        for (i in 0..5) set(8, i, bit(i))
        set(8, 7, bit(6)); set(8, 8, bit(7)); set(7, 8, bit(8))
        for (i in 9 until 15) set(14 - i, 8, bit(i))
        for (i in 0 until 8) set(size - 1 - i, 8, bit(i))
        for (i in 8 until 15) set(8, size - 15 + i, bit(i))
        set(8, size - 8, true)
    }

    private fun applyMask(m: Array<BooleanArray>, fn: Array<BooleanArray>, mask: Int) {
        for (y in m.indices) for (x in m.indices) {
            val inv = when (mask) {
                0 -> (x + y) % 2 == 0
                1 -> y % 2 == 0
                2 -> x % 3 == 0
                3 -> (x + y) % 3 == 0
                4 -> (x / 3 + y / 2) % 2 == 0
                5 -> x * y % 2 + x * y % 3 == 0
                6 -> (x * y % 2 + x * y % 3) % 2 == 0
                else -> ((x + y) % 2 + x * y % 3) % 2 == 0
            }
            if (inv && !fn[y][x]) m[y][x] = !m[y][x]
        }
    }

    /** Rules 1, 2 and 4 of the standard's mask penalty (enough to avoid bad-looking masks). */
    private fun penalty(m: Array<BooleanArray>): Int {
        val n = m.size; var s = 0
        for (y in 0 until n) { var run = 1; for (x in 1 until n) { if (m[y][x] == m[y][x - 1]) { run++; if (run == 5) s += 3 else if (run > 5) s++ } else run = 1 } }
        for (x in 0 until n) { var run = 1; for (y in 1 until n) { if (m[y][x] == m[y - 1][x]) { run++; if (run == 5) s += 3 else if (run > 5) s++ } else run = 1 } }
        for (y in 0 until n - 1) for (x in 0 until n - 1) { val c = m[y][x]; if (c == m[y][x + 1] && c == m[y + 1][x] && c == m[y + 1][x + 1]) s += 3 }
        val dark = m.sumOf { r -> r.count { it } }
        val total = n * n
        s += ((Math.abs(dark * 20 - total * 10) + total - 1) / total - 1) * 10
        return s
    }

    // ---- Reed–Solomon over GF(256), polynomial 0x11D
    private fun mul(x: Int, y: Int): Int {
        var z = 0
        for (i in 7 downTo 0) { z = (z shl 1) xor ((z ushr 7) * 0x11D); z = z xor (((y ushr i) and 1) * x) }
        return z
    }

    private fun divisor(deg: Int): IntArray {
        val r = IntArray(deg); r[deg - 1] = 1
        var root = 1
        for (i in 0 until deg) {
            for (j in 0 until deg) { r[j] = mul(r[j], root); if (j + 1 < deg) r[j] = r[j] xor r[j + 1] }
            root = mul(root, 0x02)
        }
        return r
    }

    private fun remainder(data: IntArray, div: IntArray): IntArray {
        val r = IntArray(div.size)
        for (b in data) {
            val f = b xor r[0]
            System.arraycopy(r, 1, r, 0, r.size - 1); r[r.size - 1] = 0
            for (i in r.indices) r[i] = r[i] xor mul(div[i], f)
        }
        return r
    }

    private fun addEcc(data: IntArray, v: Int): IntArray {
        val nb = NUM_BLOCKS[v - 1]; val ecc = ECC_PER_BLOCK[v - 1]; val raw = RAW_CODEWORDS[v - 1]
        val numShort = nb - raw % nb
        val shortLen = raw / nb
        val div = divisor(ecc)
        val blocks = ArrayList<IntArray>(); val eccs = ArrayList<IntArray>()
        var k = 0
        for (i in 0 until nb) {
            val len = shortLen - ecc + if (i < numShort) 0 else 1
            val d = data.copyOfRange(k, k + len); k += len
            blocks += d; eccs += remainder(d, div)
        }
        val out = ArrayList<Int>()
        val maxLen = blocks.maxOf { it.size }
        for (i in 0 until maxLen) for (b in blocks) if (i < b.size) out += b[i]
        for (i in 0 until ecc) for (e in eccs) out += e[i]
        return out.toIntArray()
    }
}
