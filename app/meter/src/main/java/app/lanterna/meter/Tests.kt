package app.lanterna.meter

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow

/**
 * The measurements. Each step: Lanterna shows it on the projector, the phone waits for the picture to settle, then
 * takes one bracketed reading. Steps must match Lanterna's meter clips (Meter.kt / scripts/patterns/make-meter.py).
 */
class Tests(private val cam: Cam, private val link: Link, private val host: Host) {
    interface Host {
        val stopped: Boolean
        val cal: Double
        fun status(s: String)
        fun live(nits: Double)
        /** [metrics]: headline numbers as (value, label). */
        fun report(title: String, metrics: List<Pair<String, String>>, text: String, chart: Chart.Data?)
        fun progress(done: Int, total: Int)
        /** Shows [prompt] with a button and waits; false if the user stopped. */
        fun ask(prompt: String, button: String): Boolean
        /** Appends to meter.log (app files folder): every reading with its exposures, and each report. */
        fun log(s: String)
    }
    class Stopped : Exception()
    class M(val nits: Double, val floor: Boolean, val ceiling: Boolean, val spread: Double) {
        override fun toString() = (if (floor) "< " else if (ceiling) "> " else "") + fmt(nits)
    }

    companion object {
        /** SDR clip: 0–100 % window greys (steps 0–20), full white (21), full black (22). */
        const val SDR_WHITE_WINDOW = 20; const val SDR_FULL_WHITE = 21; const val SDR_FULL_BLACK = 22
        /** HDR clips: window greys in nits. */
        val HDR = listOf(0.0, 0.1, 0.5, 1.0, 2.0, 5.0, 10.0, 20.0, 50.0, 100.0, 200.0, 400.0, 600.0, 1000.0, 2000.0, 4000.0, 10000.0)
        val DV_QUICK = listOf(4, 6, 8, 9, 10, 11, 13, 15)
        /** Light through the iris at each f-number (XGIMI's steps), as in Lanterna's Picture check. */
        val IRIS_PCT = mapOf(20 to 100, 30 to 80, 40 to 60, 55 to 40, 70 to 20)
        fun irisShare(i: Int) = IRIS_PCT[i] ?: IRIS_PCT.entries.minByOrNull { abs(it.key - i) }!!.value
        fun fmt(n: Double): String = when { n >= 100 -> "%.0f".format(n); n >= 10 -> "%.1f".format(n); n >= 1 -> "%.2f".format(n)
            n >= 0.1 -> "%.3f".format(n); n >= 0.01 -> "%.4f".format(n); else -> "%.5f".format(n.coerceAtLeast(0.00001)) }
        /** "≈ 39.9", or "< 0.0021" / "> 900" when the camera reached its limit. */
        fun approx(m: M) = (if (m.floor) "< " else if (m.ceiling) "> " else "≈ ") + fmt(m.nits)
        fun f(tenths: Int) = "f/%.1f".format(tenths / 10.0)
        const val BLUE = 0xFF5AA9FF.toInt(); const val ORANGE = 0xFFFFA24A.toInt(); const val GREY = 0x99FFFFFF.toInt(); const val GREEN = 0xFF66D38A.toInt()
    }

    /** Previous Dolby Vision quick checks (this session), to compare gain settings. */
    private val dvRuns = ArrayList<Pair<String, List<Pair<Double, Double>>>>()

    private var done = 0; private var total = 1
    private fun begin(n: Int) { done = 0; total = n; host.progress(0, n) }

    private fun m(clip: String, step: Int, what: String): M {
        if (host.stopped) throw Stopped()
        host.progress(done, total)
        host.status("$what: showing it on the projector…")
        val opened = link.show(clip, step)
        host.status("$what: measuring…")
        Thread.sleep(if (opened) 3500 else 1000)   // HDR / Dolby switches need a moment
        if (host.stopped) throw Stopped()
        val waited = cam.settle()                  // and the dynamic laser / iris until the light holds still
        if (waited > 3) host.log("$clip/$step settled in %.1f s".format(waited))
        if (host.stopped) throw Stopped()
        val r = cam.read { host.live(cam.nits(it, host.cal)) }
        return M(cam.nits(r.rel, host.cal), r.floor, r.ceiling, r.spread).also { log("$clip/$step $what", it, r); host.progress(++done, total) }
    }

    private fun log(what: String, m: M, r: Cam.Reading) = host.log("$what: $m nits  " + "spread ×%.2f%s%s  shots: %s".format(r.spread,
        if (r.floor) " FLOOR" else "", if (r.ceiling) " CEILING" else "",
        r.shots.joinToString(" | ") { "t=1/%.0f iso=%.0f y=%.3f clip=%.3f n=%d".format(1 / it.t, it.iso, it.y, it.clip, it.n) }))

    private val caveat = "Nits are approximate (a phone isn't a calibrated meter, about ±30 %); comparisons between readings are much more exact."

    /**
     * Learns the camera's curve (phones keep their own tone curve even when asked for a straight one): exposure
     * sweeps over the white, 50 %, 25 % and 10 % grey boxes, joined into one curve. About a minute; done once.
     */
    fun learnCamera() {
        val targets = listOf(20 to "white", 10 to "50 % grey", 5 to "25 % grey", 2 to "10 % grey")
        begin(targets.size)
        val sweeps = targets.map { (step, name) ->
            if (host.stopped) throw Stopped()
            host.status("Learning this camera's curve: $name box, many exposures…")
            val opened = link.show("sdr", step)
            Thread.sleep(if (opened) 3000 else 1000)
            cam.settle(15_000)
            cam.sweep().also { sw ->
                host.log("sweep sdr/$step: " + sw.joinToString(" ") { "%.2f:%.3f".format(it.first, it.second) })
                host.progress(++done, total)
            }
        }
        link.show("sdr", SDR_WHITE_WINDOW)
        if (!cam.learn(sweeps)) throw IllegalStateException("Couldn't learn the camera's curve: keep the marker inside the white box and try again")
        host.log("curve: " + cam.response!!.joinToString(" ") { "%.3f:%.4f".format(it.first, it.second) })
    }

    fun aim() {
        link.show("sdr", SDR_WHITE_WINDOW)
        host.status("The projector shows a white box. Put the marker well inside it and rest the phone where it can't move.")
    }

    fun brightness() {
        begin(4)
        val info = runCatching { link.info() }.getOrNull()
        val w = m("sdr", SDR_WHITE_WINDOW, "White window")
        val fw = m("sdr", SDR_FULL_WHITE, "Full white")
        val bk = m("sdr", SDR_FULL_BLACK, "Full black")
        val room = roomLight()
        link.show("sdr", SDR_WHITE_WINDOW)
        val sb = StringBuilder()
        sb.append("White (40 % window): ${approx(w)} nits (${fmt(w.nits / 3.426)} fL)\n")
        sb.append("Full white: ${approx(fw)} nits\n")
        sb.append("Black: ${approx(bk)} nits\n")
        sb.append("On/off contrast as you see it: ${if (bk.floor) "at least " else "≈ "}${"%,.0f".format(fw.nits / bk.nits.coerceAtLeast(1e-4))} : 1\n")
        if (room != null) {
            sb.append("Room light alone (projector light off): ${approx(room)} nits\n")
            val own = bk.nits - room.nits
            if (!room.floor && own > bk.nits * 0.1) {
                sb.append("Projector's own black: ≈ ${fmt(own)} nits → its native contrast ≈ ${"%,.0f".format((fw.nits - room.nits) / own)} : 1\n")
                sb.append(if (room.nits > own) "Room light is brighter than the projector's black: darkening the room (or an ambient-light-rejecting screen) would deepen blacks more than any setting.\n"
                    else "Most of the black comes from the projector itself: the room is dark enough.\n")
            } else if (!room.floor) sb.append("Nearly all of the black you see is room light: a darker room would deepen blacks.\n")
            else sb.append("The room is darker than the camera can read: black is all the projector's own.\n")
        }
        if (fw.nits > w.nits * 1.1) sb.append("\nFull-screen white reads brighter than the window: light bouncing off the walls and ceiling comes back onto " +
            "the screen. Darker surroundings would keep bright scenes punchier.\n")
        if (fw.nits < w.nits * 0.85) sb.append("\nFull-screen white is ${"%.0f".format((1 - fw.nits / w.nits) * 100)} % dimmer than the window: " +
            "the projector lowers the laser for bright full-screen pictures (dynamic laser / dimming).\n")
        val sw = info?.optDouble("screenW", 0.0) ?: 0.0; val shh = info?.optDouble("screenH", 0.0) ?: 0.0
        val gain = (info?.optInt("surfaceGain", 0) ?: 0) / 10.0
        if (sw > 0 && shh > 0 && gain > 0) {
            val area = sw * 0.0254 * shh * 0.0254
            sb.append("\nLight on the screen: ≈ ${"%,.0f".format(fw.nits * area * Math.PI / gain)} lumens " +
                "(${"%.0f".format(sw)}×${"%.0f".format(shh)} in, surface gain ${"%.1f".format(gain)} from Dolby Vision setup; rough).\n")
        }
        info?.let { i ->
            val parts = listOfNotNull(i.optInt("laser", -1).takeIf { it >= 0 }?.let { "laser $it" }, i.optInt("iris", -1).takeIf { it > 0 }?.let { "iris ${f(it)}" })
            if (parts.isNotEmpty()) sb.append("\nMeasured at ${parts.joinToString(", ")}.\n")
        }
        sb.append("\n").append(caveat)
        link.save(JSONObject().put("report", JSONObject().put("white", w.nits).put("fullWhite", fw.nits).put("black", bk.nits).put("room", room?.nits ?: -1.0).put("at", System.currentTimeMillis())))
        val cr = fw.nits / bk.nits.coerceAtLeast(1e-4)
        host.report("Brightness & contrast", listOfNotNull(
            approx(w) to "nits white", "${if (bk.floor) "> " else ""}${"%,.0f".format(cr)}:1" to "on/off contrast",
            approx(bk) to "nits black", room?.let { approx(it) to "nits room light" }),
            sb.toString(), null)
    }

    /** The screen with the projector's light off: room light alone. Always turns the light back on. */
    private fun roomLight(): M? {
        if (host.stopped) throw Stopped()
        host.status("Room light: switching the projector light off for a moment…")
        val off = runCatching { link.light(false) }
        if (off.isFailure) { host.status("Room light skipped: ${off.exceptionOrNull()?.message}"); return null }
        try {
            Thread.sleep(2500)
            host.status("Room light: measuring with the projector light off…")
            val r = cam.read { host.live(cam.nits(it, host.cal)) }
            return M(cam.nits(r.rel, host.cal), r.floor, r.ceiling, r.spread).also { log("room light", it, r); host.progress(++done, total) }
        } finally { runCatching { link.light(true) }; Thread.sleep(1500) }
    }

    fun gamma() {
        begin(11)
        val v = (0..10).map { it / 10.0 }
        val ms = v.mapIndexed { i, x -> m("sdr", i * 2, "Grey ${(x * 100).toInt()} %") }
        link.show("sdr", SDR_WHITE_WINDOW)
        val lb = ms.first().nits; val lw = ms.last().nits
        val sb = StringBuilder()
        val gs = ArrayList<Double>()
        v.forEachIndexed { i, x ->
            val g = if (x in 0.05..0.95) ln(((ms[i].nits - lb) / (lw - lb)).coerceAtLeast(1e-6)) / ln(x) else Double.NaN
            if (x in 0.15..0.85 && !g.isNaN()) gs.add(g)
            sb.append("${(x * 100).toInt().toString().padStart(3)} %   ${ms[i].toString().padStart(8)} nits" + (if (g.isNaN()) "" else "   γ %.2f".format(g)) + "\n")
        }
        val g = gs.sorted().let { if (it.isEmpty()) Double.NaN else it[it.size / 2] }
        sb.insert(0, "Gamma ≈ %.2f (20–80 %% grey)\n\n".format(g))
        sb.append("\n2.2 suits a room with some light; 2.4 a dark room. Every step should rise smoothly: a γ much higher at 10–20 % " +
            "means crushed shadows, lower means lifted (greyish) shadows. Change Gamma in XGIMI's picture settings and run this again to compare.\n\n$caveat")
        val pts = v.drop(1).mapIndexed { i, x -> x * 100 to ms[i + 1].nits }
        fun ref(gm: Double) = (1..10).map { it * 10.0 to lb + (lw - lb) * (it / 10.0).pow(gm) }
        host.report("SDR gamma", listOf("%.2f".format(g) to "gamma (20–80 %)", "≈ ${fmt(lw)}" to "nits white", "≈ ${fmt(lb)}" to "nits black"), sb.toString(), Chart.Data("signal %", "nits", listOf(
            Chart.Series("2.2", ref(2.2), GREY, dashed = true, dots = false), Chart.Series("2.4", ref(2.4), 0x66FFFFFF, dashed = true, dots = false),
            Chart.Series("measured", pts, GREEN)), xFmt = { "${it.toInt()}%" }))
    }

    private fun curve(clip: String, steps: List<Int>, name: String) = steps.map { HDR[it] to m(clip, it, "$name ${fmt(HDR[it])} nits") }

    private fun describe(name: String, c: List<Pair<Double, M>>): String {
        val peak = c.maxOf { it.second.nits }
        val black = c.firstOrNull { it.first == 0.0 }?.second
        val at = { n: Double -> c.firstOrNull { it.first == n }?.second }
        val roll = c.firstOrNull { it.first > 0 && it.second.nits >= peak * 0.95 }?.first
        // log–log slope over 1–50 nits: 1.0 = follows the source; < 1 = lifted shadows / flattened; > 1 = crushed
        val mid = c.filter { it.first in 1.0..50.0 && !it.second.floor }
        val slope = if (mid.size >= 3) {
            val xs = mid.map { ln(it.first) }; val ys = mid.map { ln(it.second.nits) }
            val mx = xs.average(); val my = ys.average()
            xs.indices.sumOf { (xs[it] - mx) * (ys[it] - my) } / xs.indices.sumOf { (xs[it] - mx).pow(2) }
        } else Double.NaN
        return "$name: black ${black ?: "–"} · 10-nit step ${at(10.0) ?: "–"} · 100-nit step ${at(100.0) ?: "–"} · peak ≈ ${fmt(peak)} nits" +
            (roll?.let { ", reached from about ${fmt(it)}-nit source" } ?: "") +
            (if (!slope.isNaN()) " · shadow-to-mid tracking %.2f (1.00 = follows the source)".format(slope) else "") + "\n"
    }

    fun hdr() {
        val info = runCatching { link.info() }.getOrNull()
        begin(HDR.size * 2)
        val all = HDR.indices.toList()
        val h10 = curve("hdr10", all, "HDR10")
        val dv = curve("dv", all, "Dolby Vision")
        link.show("sdr", SDR_WHITE_WINDOW)
        val sb = StringBuilder()
        sb.append(describe("HDR10", h10)).append(describe("Dolby Vision", dv))
        val r10 = dv[6].second.nits / h10[6].second.nits; val r100 = dv[9].second.nits / h10[9].second.nits
        sb.append("\nDolby Vision vs HDR10: ×%.2f at 10 nits, ×%.2f at 100 nits.\n".format(r10, r100))
        sb.append(advice(dv[9].second.nits, dv.maxOf { it.second.nits }, r100, info))
        sb.append("\n").append(caveat)
        link.save(JSONObject().put("report", JSONObject().put("dv100", dv[9].second.nits).put("hdr100", h10[9].second.nits).put("at", System.currentTimeMillis())))
        val ref = HDR.drop(1).map { it to it }
        host.report("HDR10 vs Dolby Vision", listOf("≈ ${fmt(dv[9].second.nits)}" to "nits · Dolby at 100", "≈ ${fmt(h10[9].second.nits)}" to "nits · HDR10 at 100",
            "≈ ${fmt(dv.maxOf { it.second.nits })}" to "nits · Dolby peak", "≈ ${fmt(h10.maxOf { it.second.nits })}" to "nits · HDR10 peak"), sb.toString(), Chart.Data("source nits", "measured nits", listOf(
            Chart.Series("source", ref, GREY, dashed = true, dots = false),
            Chart.Series("HDR10", h10.map { it.first to it.second.nits }, BLUE),
            Chart.Series("Dolby Vision", dv.map { it.first to it.second.nits }, ORANGE))))
    }

    /** What to change in XGIMI's Dolby Vision settings, from the 100-nit step and the HDR10 comparison. */
    private fun advice(dv100: Double, dvPeak: Double, vsHdr: Double, info: JSONObject?): String {
        val gain = info?.optInt("dvGain", 0)?.takeIf { it > 0 }?.let { "%.1f".format(it / 10.0) }
        val g = gain?.let { " (now $it)" } ?: ""
        return when {
            dv100 < 60 && dvPeak > 120 || vsHdr < 0.7 ->
                "\nDolby Vision's mid-tones are darker than they should be: Dolby expects more light than the screen gives. " +
                    "Lower Screen gain in XGIMI's Dolby Vision settings$g, then run the Dolby Vision quick check to compare.\n"
            dv100 > 140 || vsHdr > 1.4 ->
                "\nDolby Vision's mid-tones are brighter than the source: Dolby expects less light than you have. Raise Screen gain$g a step " +
                    "and run the quick check again; highlights should get more room.\n"
            else -> "\nDolby Vision's 100-nit step is close to 100 nits: the screen size and gain look right$g.\n"
        }
    }

    fun dvQuick() {
        val info = runCatching { link.info() }.getOrNull()
        val label = listOfNotNull(info?.optInt("dvGain", 0)?.takeIf { it > 0 }?.let { "gain %.1f".format(it / 10.0) },
            info?.optInt("iris", 0)?.takeIf { it > 0 }?.let { f(it) }).joinToString(" ").ifEmpty { "run ${dvRuns.size + 1}" }
        begin(DV_QUICK.size)
        val c = curve("dv", DV_QUICK, "Dolby Vision")
        link.show("sdr", SDR_WHITE_WINDOW)
        dvRuns.add(label to c.map { it.first to it.second.nits })
        val sb = StringBuilder(describe("Dolby Vision ($label)", c))
        sb.append(advice(c.first { it.first == 100.0 }.second.nits, c.maxOf { it.second.nits }, 1.0, info))
        if (dvRuns.size > 1) {
            sb.append("\nEarlier runs (100-nit step):\n")
            dvRuns.dropLast(1).forEach { (l, p) -> sb.append("  $l: ${fmt(p.first { it.first == 100.0 }.second)} nits\n") }
        }
        sb.append("\n").append(caveat)
        val colours = listOf(0x66FFA24A, 0x99FFA24A.toInt(), ORANGE)
        val series = mutableListOf(Chart.Series("source", HDR.drop(1).map { it to it }, GREY, dashed = true, dots = false))
        dvRuns.takeLast(3).forEachIndexed { i, (l, p) -> series.add(Chart.Series(l, p, colours[colours.size - minOf(3, dvRuns.size) + i])) }
        host.report("Dolby Vision quick check", listOf("≈ ${fmt(c.first { it.first == 100.0 }.second.nits)}" to "nits at 100 (target 100)",
            "≈ ${fmt(c.maxOf { it.second.nits })}" to "nits peak", label to "settings"), sb.toString(), Chart.Data("source nits", "measured nits", series))
    }

    fun iris() {
        begin(4)
        val i1 = link.info().optInt("iris", 0)
        if (i1 <= 0) { host.report("Dolby Vision iris test", emptyList(), "Lanterna couldn't read the iris setting on this projector.", null); return }
        val a = m("dv", 9, "Dolby Vision 100 nits at ${f(i1)}")
        val a2 = m("dv", 12, "Dolby Vision 600 nits at ${f(i1)}")
        val target = if (i1 <= 30) 40 else 20
        var i2 = i1
        for (tries in 0 until 3) {
            if (!host.ask("Now change the iris in XGIMI's picture settings (for example from ${f(i1)} to ${f(target)}), close the menu " +
                    "without moving the phone, then tap Continue.", "Continue")) throw Stopped()
            i2 = link.info().optInt("iris", 0)
            if (i2 > 0 && i2 != i1) break
        }
        if (i2 == i1) { host.report("Dolby Vision iris test", emptyList(), "The iris still reads ${f(i1)}, so there's nothing to compare.", null); return }
        val b = m("dv", 9, "Dolby Vision 100 nits at ${f(i2)}")
        val b2 = m("dv", 12, "Dolby Vision 600 nits at ${f(i2)}")
        link.show("sdr", SDR_WHITE_WINDOW)
        val expected = irisShare(i2).toDouble() / irisShare(i1)
        val got = Math.sqrt((b.nits / a.nits) * (b2.nits / a2.nits))
        val e = ln(expected); val g = ln(got)
        val sb = StringBuilder()
        sb.append("Iris ${f(i1)} → ${f(i2)}: the picture changed ×%.2f (100 nits ×%.2f, 600 nits ×%.2f).\n".format(got, b.nits / a.nits, b2.nits / a2.nits))
        sb.append("If Dolby Vision ignored the iris it would change ×%.2f; if it made up for it, about ×1.00.\n\n".format(expected))
        val aware: Boolean? = when {
            abs(g) < 0.35 * abs(e) -> true
            abs(g - e) < 0.35 * abs(e) -> false
            else -> null
        }
        when (aware) {
            true -> sb.append("Dolby Vision makes up for the iris: set its Screen gain for the iris fully open. Lanterna's Dolby Vision setup now does that.")
            false -> sb.append("Dolby Vision does NOT account for the iris: a closed iris has to be included in its Screen gain. Lanterna's Dolby Vision setup now does that.")
            null -> sb.append("The result is in between, so it isn't clear. Keep the phone completely still, darken the room and run it again.")
        }
        if (aware != null) link.save(JSONObject().put("irisAware", aware))
        sb.append("\n\nRemember to set the iris back to ${f(i1)} if you want it as before.")
        host.report("Dolby Vision iris test", listOf("×%.2f".format(got) to "measured change", "×%.2f".format(expected) to "if Dolby ignored the iris",
            (when (aware) { true -> "Follows"; false -> "Ignores"; null -> "Unclear" }) to "Dolby and the iris"), sb.toString(), null)
    }

    /**
     * A/B test of XGIMI's Dynamic black enhancement (DBLE): black and a few grey boxes, then the user switches it in
     * XGIMI's picture settings (Lanterna never changes it), then the same again. Shows what it does to blacks and shadows.
     */
    fun dble() {
        val steps = listOf(SDR_FULL_BLACK to 0.0, 1 to 5.0, 2 to 10.0, 5 to 25.0, 10 to 50.0, SDR_WHITE_WINDOW to 100.0)
        begin(steps.size * 2)
        fun state(v: Int?) = when (v) { null -> "?"; 0 -> "off"; else -> "on" }
        val d1 = runCatching { link.info() }.getOrNull()?.takeIf { it.has("dynamicBlack") }?.optInt("dynamicBlack")
        fun run(label: String) = steps.map { (st, x) -> m("sdr", st, (if (x == 0.0) "Black" else "Grey ${x.toInt()} %") + " · DBLE $label") }
        val a = run(state(d1))
        var d2: Int? = d1
        for (tries in 0 until 3) {
            if (!host.ask("Now switch Dynamic black enhancement ${if (d1 == null) "on or off" else if (d1 == 0) "ON" else "OFF"} in XGIMI's picture " +
                    "settings, close the menu without moving the phone, then tap Continue.", "Continue")) throw Stopped()
            d2 = runCatching { link.info() }.getOrNull()?.takeIf { it.has("dynamicBlack") }?.optInt("dynamicBlack")
            if (d1 == null || d2 == null || d2 != d1) break
        }
        if (d1 != null && d2 == d1) { host.report("Dynamic black (DBLE)", emptyList(), "Dynamic black enhancement still reads ${state(d1)}, so there's nothing to compare.", null); return }
        val b = run(state(d2))
        link.show("sdr", SDR_WHITE_WINDOW)
        val (off, on) = if (d1 == null || d1 == 0) a to b else b to a
        val sb = StringBuilder("Signal        DBLE off      DBLE on     change\n")
        steps.forEachIndexed { i, (_, x) ->
            val r = on[i].nits / off[i].nits
            sb.append((if (x == 0.0) "Black" else "${x.toInt()} %").padEnd(8) + off[i].toString().padStart(12) + on[i].toString().padStart(13) +
                "     ×%.2f".format(r) + (if (off[i].floor || on[i].floor) " (camera limit)" else "") + "\n")
        }
        val rb = on[0].nits / off[0].nits
        val rs = Math.sqrt(on[1].nits / off[1].nits * (on[2].nits / off[2].nits))
        val rw = on[5].nits / off[5].nits
        sb.append("\n")
        sb.append(when {
            abs(ln(rb)) < 0.1 && abs(ln(rs)) < 0.1 && abs(ln(rw)) < 0.1 -> "DBLE made no measurable difference to these test pictures."
            rb < 0.9 && rs < 0.9 -> "DBLE darkens black ×%.2f, but also the darkest greys ×%.2f: deeper blacks, at the cost of some shadow detail.".format(rb, rs)
            rb < 0.9 -> "DBLE darkens black ×%.2f while keeping the darkest greys: a real gain in contrast.".format(rb)
            else -> "DBLE changes the picture (black ×%.2f, dark greys ×%.2f, white ×%.2f) without making black darker.".format(rb, rs, rw)
        })
        if (d1 == null) sb.append("\n\nLanterna couldn't read the setting, so it assumes the first run was with DBLE off.")
        sb.append("\n\nThe test boxes sit on black, so they count as dark scenes; in films the effect depends on the scene. " +
            "Set it back the way you like it afterwards.\n\n$caveat")
        val xs = steps.drop(1)
        host.report("Dynamic black (DBLE)", listOf("×%.2f".format(rb) to "black with DBLE", "×%.2f".format(rs) to "dark greys with DBLE", "×%.2f".format(rw) to "white with DBLE"),
            sb.toString(), Chart.Data("signal %", "nits", listOf(
                Chart.Series("DBLE off", xs.mapIndexed { i, (_, x) -> x to off[i + 1].nits }, GREY),
                Chart.Series("DBLE on", xs.mapIndexed { i, (_, x) -> x to on[i + 1].nits }, GREEN)), xFmt = { "${it.toInt()}%" }))
    }
}
