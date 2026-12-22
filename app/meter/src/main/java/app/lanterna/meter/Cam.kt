package app.lanterna.meter

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.TonemapCurve
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * The phone camera as a (rough) light meter.
 *
 * Auto exposure, white balance and focus are off; the camera's tone curve is set to a straight line so the image's
 * brightness is proportional to the light (or, on phones that can't, the standard sRGB curve is undone). The centre
 * of the picture (the aim box) is averaged over several frames.
 *
 * A reading is bracketed: it finds an exposure that puts the box mid-range, then shoots one darker and one brighter
 * exposure (±1.3 stops) and combines the ones that are neither clipped nor lost in noise, as light per unit of
 * exposure. So the same setup reads deep black and bright HDR highlights. Exposure times of 1/30 s or longer are
 * preferred so each frame spans whole projector frames (no flicker from colour-sequential or PWM light).
 *
 * Absolute brightness uses the reflected-light meter equation (K = 12.5, mid grey = 18 %): only approximate
 * (about ±30 %), since phones aren't calibrated meters. Ratios between readings are much better than that.
 */
class Cam(private val ctx: Context) {
    /** [y]: light in the box (linear, from the learned camera curve); [raw]: the camera's own pixel level 0…1. */
    data class Shot(val y: Double, val clip: Double, val t: Double, val iso: Double, val n: Int, val raw: Double = y) {
        val p get() = t * iso / 100.0            // exposure: seconds at ISO 100
        val rel get() = y / p
    }
    data class Reading(val rel: Double, val shots: List<Shot>, val spread: Double, val floor: Boolean, val ceiling: Boolean)

    private val mgr = ctx.getSystemService(CameraManager::class.java)
    private val thread = HandlerThread("meter-cam").apply { start() }
    private val h = Handler(thread.looper)
    var id = ""; private set
    var aperture = 1.8; private set
    private var isoMin = 50; private var isoMax = 3200
    private var tMin = 1e-5; private var tMax = 0.5
    /** How the camera is made linear: "curve" (straight tone curve), "gamma" (gamma 1.0) or "srgb" (undone in software). */
    var linear = "curve"; private set
    var ready = false; private set
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var preview: Surface? = null
    var previewSize = Size(1440, 1080); private set
    private val lut = DoubleArray(256)
    private val results = ConcurrentHashMap<Long, DoubleArray>()   // sensor timestamp → [exposure s, iso]
    private val frames = LinkedBlockingQueue<Pair<Long, DoubleArray>>() // timestamp → [mean (linear 0…1), clipped share]
    @Volatile private var collecting = false
    /** Share of the picture's width that is averaged (the aim box). */
    val box = 0.10
    private var lastP = 0.01

    /** Picks the main back camera (needs manual exposure). Returns an error text, or null. */
    fun pick(): String? {
        for (cid in mgr.cameraIdList) {
            val ch = mgr.getCameraCharacteristics(cid)
            if (ch.get(CameraCharacteristics.LENS_FACING) != CameraMetadata.LENS_FACING_BACK) continue
            val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: continue
            if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR !in caps) continue
            id = cid
            aperture = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()?.toDouble() ?: 1.8
            ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { isoMin = it.lower; isoMax = min(it.upper, 3200) }
            ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { tMin = it.lower / 1e9; tMax = min(it.upper / 1e9, 0.5) }
            val tm = ch.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: intArrayOf()
            linear = when {
                CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE in tm -> "curve"
                CameraMetadata.TONEMAP_MODE_GAMMA_VALUE in tm -> "gamma"
                else -> "srgb"
            }
            response = prefs.getString("curve2_$id", null)?.let { t -> runCatching {
                t.split(";").map { val (a, b) = it.split(","); a.toDouble() to b.toDouble() } }.getOrNull() }
            buildLut()
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            fun fourThree(s: Size) = abs(s.width * 3 - s.height * 4) < 8
            previewSize = map.getOutputSizes(SurfaceTexture::class.java).filter { fourThree(it) && it.width <= 1600 }
                .maxByOrNull { it.width } ?: Size(1440, 1080)
            val ys = map.getOutputSizes(ImageFormat.YUV_420_888).filter { fourThree(it) && it.width <= 800 }.maxByOrNull { it.width }
                ?: Size(640, 480)
            reader = ImageReader.newInstance(ys.width, ys.height, ImageFormat.YUV_420_888, 4).apply {
                setOnImageAvailableListener({ r -> stats(r) }, h)
            }
            return null
        }
        return "This phone's camera doesn't allow manual exposure, so it can't be used as a meter."
    }

    val summary get() = "f/${"%.1f".format(aperture)} · ISO $isoMin–$isoMax · " +
        if (learned) "camera curve learned" else "camera curve not learned yet"

    @SuppressLint("MissingPermission")
    fun open(tex: SurfaceTexture, done: (String?) -> Unit) {
        tex.setDefaultBufferSize(previewSize.width, previewSize.height)
        preview = Surface(tex)
        mgr.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                device = d
                @Suppress("DEPRECATION")
                d.createCaptureSession(listOf(preview!!, reader!!.surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) { session = s; ready = true; aim(); done(null) }
                    override fun onConfigureFailed(s: CameraCaptureSession) { done("The camera couldn't start") }
                }, h)
            }
            override fun onDisconnected(d: CameraDevice) { d.close(); device = null; ready = false }
            override fun onError(d: CameraDevice, e: Int) { d.close(); device = null; ready = false; done("Camera error $e") }
        }, h)
    }

    fun close() {
        ready = false
        runCatching { session?.close() }; session = null
        runCatching { device?.close() }; device = null
        runCatching { preview?.release() }; preview = null
    }

    /** Normal auto-exposure preview, for pointing the phone. */
    fun aim() {
        val d = device ?: return; val s = session ?: return
        val r = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(preview!!)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        }
        runCatching { s.setRepeatingRequest(r.build(), null, h) }
    }

    private fun manual(t: Double, iso: Int) {
        val d = device ?: return; val s = session ?: return
        val r = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(preview!!); addTarget(reader!!.surface)
            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CaptureRequest.CONTROL_AE_ANTIBANDING_MODE_OFF)
            set(CaptureRequest.SENSOR_EXPOSURE_TIME, (t * 1e9).toLong())
            set(CaptureRequest.SENSOR_SENSITIVITY, iso)
            set(CaptureRequest.SENSOR_FRAME_DURATION, (max(t, 1.0 / 30) * 1e9).toLong() + 1_000_000)
            set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, 100)
            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT) // fixed, so colour gains never drift
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            set(CaptureRequest.LENS_FOCUS_DISTANCE, 0.3f)   // ~3 m; slight blur only helps the average
            set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)
            set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
            set(CaptureRequest.SHADING_MODE, CaptureRequest.SHADING_MODE_FAST)
            when (linear) {
                "curve" -> {
                    set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
                    val c = floatArrayOf(0f, 0f, 1f, 1f)
                    set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(c, c, c))
                }
                "gamma" -> { set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_GAMMA_VALUE); set(CaptureRequest.TONEMAP_GAMMA, 1.0f) }
            }
        }
        s.setRepeatingRequest(r.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, q: CaptureRequest, res: TotalCaptureResult) {
                val ts = res.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                val et = res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
                val sv = res.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
                val boost = res.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100
                results[ts] = doubleArrayOf(et / 1e9, sv * boost / 100.0)
                if (results.size > 64) results.keys.sorted().take(32).forEach { results.remove(it) }
            }
        }, h)
    }

    /** Centre box of the luma plane: mean light (linear) and the share of clipped pixels. */
    private fun stats(r: ImageReader) {
        val img = runCatching { r.acquireNextImage() }.getOrNull() ?: return
        try {
            if (!collecting) return
            val pl = img.planes[0]; val buf = pl.buffer
            val w = img.width; val hh = img.height
            val side = (w * box).toInt().coerceAtLeast(8)
            val x0 = (w - side) / 2; val y0 = (hh - side) / 2
            var sum = 0.0; var raw = 0.0; var clip = 0; var n = 0
            for (y in y0 until y0 + side step 2) {
                val row = y * pl.rowStride
                for (x in x0 until x0 + side step 2) {
                    val v = buf.get(row + x * pl.pixelStride).toInt() and 0xFF
                    sum += lut[v]; raw += v; if (v >= 250) clip++; n++
                }
            }
            frames.offer(img.timestamp to doubleArrayOf(sum / n, clip.toDouble() / n, raw / n / 255.0))
        } finally { img.close() }
    }

    /** Exposure [p] (seconds at ISO 100) as time and ISO: 1/30 s where possible, longer before raising ISO past 800. */
    private fun split(p: Double): Pair<Double, Int> {
        var t = 1.0 / 30
        var iso = p * 100 / t
        if (iso < isoMin) { iso = isoMin.toDouble(); t = p * 100 / iso }
        else if (iso > 800) { t = min(tMax, p * 100 / 800); iso = min(isoMax.toDouble(), p * 100 / t) }
        return t.coerceIn(tMin, tMax) to iso.toInt().coerceIn(isoMin, isoMax)
    }
    private val pMin get() = tMin * isoMin / 100
    private val pMax get() = tMax * isoMax / 100

    /** [n] frames at exposure [p], using only frames the camera reports as shot with (about) the asked settings. */
    fun shoot(p: Double, n: Int): Shot {
        val (t, iso) = split(p)
        frames.clear()
        collecting = true
        manual(t, iso)
        val got = ArrayList<DoubleArray>()   // [y, clip, t, iso, raw]
        var seen = 0
        val deadline = System.currentTimeMillis() + 2500 + ((max(t, 1.0 / 30) + 0.02) * (n + 8) * 1000).toLong()
        try {
            while (got.size < n && System.currentTimeMillis() < deadline) {
                val (ts, f) = frames.poll(300, TimeUnit.MILLISECONDS) ?: continue
                var res = results[ts]
                var wait = 0
                while (res == null && wait < 20) { Thread.sleep(10); res = results[ts]; wait++ }
                res ?: continue
                seen++
                // Frames still in flight with the previous settings are skipped; if the camera rounds the settings
                // a lot (never matches), take what it reports after a few frames.
                val match = abs(res[0] / t - 1) < 0.06 && abs(res[1] / iso - 1) < 0.06
                if (match || seen > 8) got.add(doubleArrayOf(f[0], f[1], res[0], res[1], f[2]))
            }
        } finally { collecting = false }
        if (got.isEmpty()) return Shot(0.0, 0.0, t, iso.toDouble(), 0)
        return Shot(got.map { it[0] }.average(), got.map { it[1] }.average(), got.map { it[2] }.average(), got.map { it[3] }.average(), got.size,
            got.map { it[4] }.average())
    }

    /**
     * Waits until the box's light stops changing: the projector's dynamic laser and iris take several seconds to
     * settle after a big change in picture level (e.g. from a dark grey box to white). Returns the seconds waited.
     */
    fun settle(maxMs: Long = 12_000): Double {
        val t0 = System.currentTimeMillis()
        val (p, _) = find()
        var prev = -1.0; var steady = 0
        while (System.currentTimeMillis() - t0 < maxMs) {
            val s = shoot(p, 2)
            if (s.n == 0) break
            if (s.clip > 0.02 || s.raw < 0.03) break          // out of range: nothing to compare with, read anyway
            if (prev > 0 && abs(s.rel / prev - 1) < 0.03) { if (++steady >= 2) break } else steady = 0
            prev = s.rel
            Thread.sleep(500)
        }
        return (System.currentTimeMillis() - t0) / 1000.0
    }

    /** One bracketed reading of the aim box. [live] gets the latest light value while it works. */
    fun read(live: ((Double) -> Unit)? = null): Reading {
        val (p0, edge) = find(live)
        val p = p0
        val floor = edge < 0; val ceiling = edge > 0
        val k = 2.5 // ±1.3 stops
        val shots = listOf(p / k, p, p * k).filter { it in pMin * 0.99..pMax * 1.01 }.map { shoot(it, 4) }.filter { it.n > 0 }
        val good = shots.filter { it.clip < 0.005 && it.raw in 0.04..0.93 }
        val use = good.ifEmpty { shots.sortedBy { abs(it.raw - 0.45) }.take(1) }
        // Mid-range frames count most (least noise, furthest from clipping).
        var sw = 0.0; var sv = 0.0
        for (s in use) { val w = s.raw * (1 - s.raw) * s.n; sw += w; sv += w * s.rel }
        var rel = if (sw > 0) sv / sw else use.firstOrNull()?.rel ?: 0.0
        val rs = use.map { it.rel }.filter { it > 0 }
        val spread = if (rs.size > 1) rs.max() / rs.min() else 1.0
        // Too dark for the longest exposure only if even that frame is down in the noise; a dim but readable frame
        // still gives a real value. A true floor is reported as the least light the camera can see.
        val dark = (floor && shots.maxOfOrNull { it.raw }.let { it == null || it < 0.05 }) || (good.isEmpty() && (use.firstOrNull()?.raw ?: 0.0) < 0.04)
        if (dark) rel = max(rel, lut[10] / pMax)
        live?.invoke(rel)
        aim()
        return Reading(rel, shots, spread, dark, ceiling)
    }

    /** Finds an exposure that puts the box at a mid pixel level. Returns it, and -1 / +1 if the box is too dark / too bright to get there. */
    private fun find(live: ((Double) -> Unit)? = null, aimRaw: Double = 0.45): Pair<Double, Int> {
        var p = lastP.coerceIn(pMin, pMax)
        var edge = 0
        for (i in 0 until 10) {
            val s = shoot(p, 2)
            if (s.n > 0 && s.y > 0) live?.invoke(s.rel)
            if (s.clip > 0.02 || s.raw > 0.85) {
                if (p <= pMin * 1.01) { edge = 1; break }
                p = max(pMin, p / if (s.clip > 0.5) 8 else 3); continue
            }
            if (s.raw < 0.15) {
                if (p >= pMax * 0.99) { edge = -1; break }
                p = min(pMax, p * (aimRaw / max(s.raw, 0.003)).pow(1.6).coerceIn(2.0, 16.0)); continue
            }
            break
        }
        lastP = p
        return p to edge
    }

    // ------------------------------------------------------------ the camera's curve

    /**
     * Sweeps exposure over a steady target in half stops (1/30 s or longer, so no projector flicker), from clipped
     * to near black: pairs of (ln exposure, pixel level). The light is constant, so this traces the camera's curve.
     */
    fun sweep(progress: (() -> Unit)? = null): List<Pair<Double, Double>> {
        val (p0, _) = find()
        val out = ArrayList<Pair<Double, Double>>()
        val pLow = max(pMin, isoMin / 100.0 / 30)
        val step = Math.sqrt(2.0)
        var p = p0
        var last = -1.0
        // More exposure must never give a darker picture (and less never a brighter one): if it does, the projector's
        // picture changed mid-sweep (light turned off, another screen came up, the phone moved).
        fun changed(raw: Double, up: Boolean) = last >= 0.02 && if (up) raw < last * 0.85 else raw > last * 1.15
        while (p <= pMax) { val s = shoot(p, 3); progress?.invoke(); if (s.n == 0) break
            if (s.clip > 0.3) break
            if (changed(s.raw, true)) throw PictureChanged()
            last = s.raw; if (s.clip < 0.01) out.add(ln(s.p) to s.raw); p *= step }
        p = p0 / step; last = out.filter { it.first < ln(p0) + 0.01 }.maxByOrNull { it.first }?.second ?: -1.0
        while (p >= pLow) { val s = shoot(p, 3); progress?.invoke(); if (s.n == 0) break
            if (changed(s.raw, false)) throw PictureChanged()
            last = s.raw; if (s.clip < 0.01) out.add(ln(s.p) to s.raw); if (s.raw < 0.01) break; p /= step }
        aim()
        return out
    }

    /**
     * Joins sweeps of several targets (brightest first) into one curve: each later sweep is shifted onto the curve so
     * far where their pixel levels overlap. Saved, and used for every reading from now on.
     */
    class PictureChanged : Exception("The projector's picture changed during the test (did its light turn off, or the phone move?). Try again.")

    fun learn(sweeps: List<List<Pair<Double, Double>>>): Boolean {
        val merged = ArrayList<Pair<Double, Double>>()   // (ln light, raw)
        fun lpAt(y: Double): Double? {
            val m = merged.sortedBy { it.second }
            val i = m.indexOfFirst { it.second >= y }
            if (i <= 0) return if (i == 0 && m[0].second == y) m[0].first else null
            val a = m[i - 1]; val b = m[i]
            return a.first + (b.first - a.first) * (y - a.second) / max(b.second - a.second, 1e-9)
        }
        for ((j, sw) in sweeps.withIndex()) {
            if (sw.isEmpty()) continue
            if (j == 0 || merged.isEmpty()) { merged.addAll(sw); continue }
            val d = sw.filter { it.second in 0.03..0.92 }.mapNotNull { (lp, y) -> lpAt(y)?.minus(lp) }.sorted()
            if (d.isEmpty()) continue
            val off = d[d.size / 2]
            merged.addAll(sw.map { it.first + off to it.second })
        }
        if (merged.size < 8) return false
        // Bin by pixel level, keep it rising, then scale so a 46 % pixel (the camera's mid grey) means 18 % light.
        merged.retainAll { it.second in 0.01..0.95 }   // too dark to tell from noise, or nearly clipped
        val bins = merged.groupBy { (it.second * 50).toInt() }.toSortedMap().map { (_, v) -> v.map { it.second }.average() to v.map { it.first }.average() }
        val mono = ArrayList<Pair<Double, Double>>()
        for (b in bins) if (mono.isEmpty() || b.second > mono.last().second) mono.add(b)
        if (mono.size < 5) return false
        val curve = mono.map { it.first to Math.exp(it.second) }
        val mid = interp(curve, 0.46)
        response = curve.map { it.first to it.second * 0.18 / mid }
        prefs.edit().putString("curve2_$id", response!!.joinToString(";") { "${it.first},${it.second}" }).apply()
        buildLut()
        return true
    }

    private val prefs = ctx.getSharedPreferences("cam", Context.MODE_PRIVATE)
    /** Learned camera curve: (pixel level 0…1, relative light), rising. Null until learned. */
    var response: List<Pair<Double, Double>>? = null; private set
    val learned get() = response != null
    fun forgetCurve() { response = null; prefs.edit().remove("curve2_$id").apply(); buildLut() }

    private fun interp(c: List<Pair<Double, Double>>, y: Double): Double {
        if (y <= c.first().first) return c.first().second * max(y, 0.0) / c.first().first   // proportional to black
        if (y >= c.last().first) {                                                      // extend the last slope (log–log)
            val a = c[c.size - 2]; val b = c.last()
            val k = ln(b.second / a.second) / ln(b.first / a.first)
            return b.second * (y / b.first).pow(k)
        }
        val i = c.indexOfFirst { it.first >= y }
        val a = c[i - 1]; val b = c[i]
        // between points: straight line in log light
        val t = (y - a.first) / (b.first - a.first)
        return Math.exp(ln(a.second) + t * (ln(b.second) - ln(a.second)))
    }

    private fun buildLut() {
        val r = response
        for (i in 0..255) {
            val v = i / 255.0
            lut[i] = if (r != null) interp(r, v) else if (linear == "srgb") (if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)) else v
        }
    }

    /** Light value → approximate nits (reflected-light meter equation, K = 12.5, mid grey 18 %), times [cal]. */
    fun nits(rel: Double, cal: Double) = rel * 12.5 / 0.18 * aperture * aperture / 100.0 * cal

    fun quit() { close(); thread.quitSafely() }
}
