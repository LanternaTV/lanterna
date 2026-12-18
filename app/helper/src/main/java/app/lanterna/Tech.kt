package app.lanterna

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.net.TrafficStats
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.TimeUnit

/**
 * Playback info: a small card with the technical details of what's playing — resolution, HDR, codec, frame rate,
 * network speed, audio — next to what the projector does to it (picture mode, motion smoothing, super resolution),
 * with a one-line tip when a setting works against the source (smoothing on a 24 fps film, super resolution on 4K).
 *
 * Shows by itself when you pause (any app), or on demand from the quick panel / a remote button.
 * Where it comes from, all read on the projector:
 *  - the player's video layer (SurfaceFlinger): buffer size, colour space (BT.2020 PQ = HDR10, HLG)
 *  - that layer's frame timestamps: the real frame rate (the last ~127 frames, so it still works when paused)
 *  - the media resource manager: which hardware decoder runs (HEVC, AV1, H.264…)
 *  - the audio route and the active output's format (PCM, Dolby Digital Plus passthrough…)
 *  - network: average download speed over the last couple of minutes while playing (streams buffer in bursts, so
 *    this is the network, not the file's bitrate)
 *  - XGIMI's TV service: picture mode, motion smoothing, original frame rate, super resolution, HDR signal
 * Reading these needs Android's DUMP permission (granted once through ADB, like setup's other grants); without it
 * the on-demand card uses ADB for a moment, and the pause card stays quiet.
 */
object Tech {
    private const val PREF = "tech_on_pause"
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var view: View? = null
    private var pending: Runnable? = null

    fun onPause(c: Context) = Store.prefs(c).getBoolean(PREF, true)
    /** "card" (top-right panel) or "band" (one thin line across the top). */
    const val STYLE = "tech_style"
    val STYLES = listOf("card" to "Card", "band" to "Band")
    fun style(c: Context) = Store.prefs(c).getString(STYLE, "card")!!.takeIf { s -> STYLES.any { it.first == s } } ?: "card"
    fun setStyle(c: Context, v: String) = Store.prefs(c).edit().putString(STYLE, v).apply()
    fun setOnPause(c: Context, v: Boolean) { Store.prefs(c).edit().putBoolean(PREF, v).apply(); if (!v) hide() }

    private fun canDump(c: Context) = c.checkSelfPermission(android.Manifest.permission.DUMP) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /** Gives Lanterna the DUMP permission through ADB, once. Blocking; true when it has it. */
    fun allow(c: Context): Boolean {
        if (canDump(c)) return true
        runCatching {
            val wasOn = LocalAdb.ensureOn(c)
            LocalAdb.exec("pm grant ${c.packageName} android.permission.DUMP")
            if (!wasOn && !Store.prefs(c).getBoolean(Setup.KEEP_ADB, false)) runCatching { AdbState.disable(c) }
        }
        return canDump(c)
    }

    /** Runs a command as Lanterna itself (needs DUMP for dumpsys). */
    private fun sh(cmd: String, timeoutS: Long = 8): String = runCatching {
        val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
        val out = StringBuilder()
        val t = Thread { runCatching { p.inputStream.bufferedReader().forEachLine { out.appendLine(it) } } }.apply { start() }
        if (!p.waitFor(timeoutS, TimeUnit.SECONDS)) p.destroy()
        t.join(1000)
        out.toString()
    }.getOrDefault("")

    // ---- network speed while playing

    private val samples = ArrayDeque<Pair<Long, Long>>()   // (uptime ms, total bytes received)
    private val sampler = object : Runnable {
        override fun run() {
            val now = SystemClock.uptimeMillis()
            synchronized(samples) {
                samples.addLast(now to TrafficStats.getTotalRxBytes())
                while (samples.size > 2 && now - samples.first().first > 150_000) samples.removeFirst()
            }
            main.postDelayed(this, 10_000)
        }
    }
    @Volatile private var sampling = false
    /** Called with every playback state change: sample the network only while something plays. */
    fun playing(on: Boolean) {
        if (on && !sampling) { sampling = true; main.removeCallbacks(sampler); main.post(sampler) }
        if (!on && sampling) { sampling = false; main.removeCallbacks(sampler) }
    }
    private fun netMbps(): Double? = synchronized(samples) {
        if (samples.size < 3) return null
        val (t0, b0) = samples.first(); val (t1, b1) = samples.last()
        if (t1 - t0 < 25_000 || b1 < b0) null else (b1 - b0) * 8.0 / ((t1 - t0) / 1000.0) / 1_000_000
    }

    // ---- reading

    data class Info(
        val app: String, val w: Int, val h: Int, val hdr: String?, val codec: String?, val tenBit: Boolean, val fps: String?,
        val net: Double?, val audio: String?, val pic: PictureSettings.Brief?,
    )

    private fun hdrOf(dataspace: String, signal: Int?): String? = when {
        signal == 2 -> "Dolby Vision"
        signal == 5 -> "HDR10+"
        signal == 6 -> "HDR Vivid"
        dataspace.contains("2084") -> "HDR10"
        dataspace.contains("HLG", true) || dataspace.contains("ARIB", true) -> "HLG"
        else -> null
    }

    private fun codecName(dec: String): String? {
        val d = dec.lowercase()
        return when {
            "dolby" in d || "dvhe" in d || "dvav" in d -> "Dolby Vision"
            "hevc" in d || "h265" in d -> "HEVC"
            "av1" in d -> "AV1"
            "vp9" in d -> "VP9"
            "avc" in d || "h264" in d -> "H.264"
            "mpeg2" in d -> "MPEG-2"
            "vc1" in d -> "VC-1"
            else -> null
        }
    }

    /** Reads everything for the app in front ([pkg]). Blocking (about a second). */
    fun read(c: Context, pkg: String, useAdb: Boolean): Info? {
        val direct = canDump(c)
        if (!direct && !useAdb) return null
        var wasOn = true
        if (!direct) wasOn = runCatching { LocalAdb.ensureOn(c) }.getOrDefault(true)
        val run: (String) -> String = if (direct) { cmd -> sh(cmd) } else { cmd -> runCatching { LocalAdb.exec(cmd) }.getOrDefault("") }
        try {
            // The video layer: the player's biggest SurfaceView buffer that isn't plain RGBA (that one is subtitles/UI).
            val sf = run("dumpsys SurfaceFlinger")
            data class L(val name: String, val w: Int, val h: Int, val fmt: String, val ds: String)
            val layers = ArrayList<L>()
            val head = Regex("^\\+ Layer \\((SurfaceView\\[" + Regex.escape(pkg) + "[^\\n]*?)\\) uid=", RegexOption.MULTILINE)
            for (m in head.findAll(sf)) {
                val block = sf.substring(m.range.last, minOf(sf.length, m.range.last + 2500)).substringBefore("\n+ Layer")
                val buf = Regex("activeBuffer=\\[(\\d+)x(\\d+):\\d+,([^\\]]+)]").find(block) ?: continue
                val ds = Regex("dataspace=([^,]+)").find(block)?.groupValues?.get(1) ?: ""
                layers += L(m.groupValues[1], buf.groupValues[1].toInt(), buf.groupValues[2].toInt(), buf.groupValues[3], ds)
            }
            val v = layers.filter { it.w > 0 && !it.fmt.contains("RGBA") && !it.fmt.contains("RGBX") }.maxByOrNull { it.w * it.h }
                ?: layers.maxByOrNull { it.w * it.h } ?: return null
            // Frame rate from the layer's last frame timestamps (still there while paused).
            val latOut = run("dumpsys SurfaceFlinger --latency '${v.name}'").trim().lines()
            val period = latOut.firstOrNull()?.trim()?.toLongOrNull() ?: 16_666_666L
            val lat = latOut.drop(1)
                .mapNotNull { l -> l.trim().split(Regex("\\s+")).takeIf { it.size == 3 }?.get(1)?.toLongOrNull() }
                .filter { it > 0 && it != Long.MAX_VALUE }.sorted()
            val fps = frameRate(lat.zipWithNext { a, b -> b - a }, period)
            // Hardware decoder in use.
            val rm = run("dumpsys media.resource_manager")
            val codec = Regex("Name:\\s*(\\S+)").findAll(rm).map { it.groupValues[1] }
                .filter { it.contains("decoder") }.firstNotNullOfOrNull { codecName(it) }
            // Picture settings (XGIMI's TV service), through the same runner.
            val old = PictureSettings.shell
            val pic = runCatching { PictureSettings.shell = run; PictureSettings.brief() }.getOrNull()
                ?.takeIf { it.mode != null || it.memc != null }
            PictureSettings.shell = old
            val hdr = hdrOf(v.ds, pic?.signal)
            return Info(Discover.label(c, pkg), v.w, v.h, hdr, codec, hdr != null || v.fmt.contains("0x000036") || v.fmt.contains("P010"),
                fps, netMbps(), audio(c, run), pic)
        } finally {
            if (!direct && !wasOn && !Store.prefs(c).getBoolean(Setup.KEEP_ADB, false)) runCatching { AdbState.disable(c) }
        }
    }

    /**
     * Frame rate from frame-to-frame gaps (ns). Frames are shown on the 60 Hz refresh, so a 24 fps film comes out as
     * 2 and 3 refreshes in turn (and the odd dropped frame around a pause). Average 10-gap stretches with no drop,
     * take the middle of those, and snap to the standard rates: on a 60 Hz panel 23.976 and 24 can't be told apart,
     * so they're "24p". Null when there's too little to go on.
     */
    fun frameRate(gapsNs: List<Long>, periodNs: Long): String? {
        val vs = periodNs / 1e6
        // Each gap in refreshes (1 = 16.7 ms at 60 Hz). A clean stretch uses at most two neighbouring counts
        // (24p: 2 and 3; 50p: 1 and 2; 30p: 2); a dropped frame adds a third and the stretch is skipped.
        val n = gapsNs.map { Math.round(it / 1e6 / vs).toInt() }.filter { it in 1..12 }
        if (n.size < 12) return null
        val windows = n.windowed(10).filter { w -> val d = w.distinct(); d.size <= 2 && (d.size == 1 || Math.abs(d[0] - d[1]) == 1) }
        if (windows.isEmpty()) return null
        val rate = windows.map { 1000.0 / (it.average() * vs) }.sorted().let { it[it.size / 2] }
        val std = listOf(24.0 to "24p", 25.0 to "25p", 30.0 to "30p", 48.0 to "48p", 50.0 to "50p", 60.0 to "60p", 120.0 to "120p")
        val near = std.minByOrNull { Math.abs(it.first - rate) }!!
        return if (Math.abs(near.first - rate) / near.first < 0.03) near.second else "%.1f fps".format(java.util.Locale.US, rate)
    }

    private fun audio(c: Context, run: (String) -> String): String? {
        val am = c.getSystemService(AudioManager::class.java)
        // The route for media (system-only on some builds), else the connected outputs in the order Android prefers them.
        val dev = runCatching {
            am.getAudioDevicesForAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build()).firstOrNull()
        }.getOrNull() ?: runCatching {
            val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()
            val order = listOf(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_SPEAKER, AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_HDMI_EARC, AudioDeviceInfo.TYPE_HDMI_ARC,
                AudioDeviceInfo.TYPE_LINE_DIGITAL, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
            order.firstNotNullOfOrNull { t -> outs.firstOrNull { it.type == t } }
        }.getOrNull()
        val where = when (dev?.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth"
            AudioDeviceInfo.TYPE_HDMI_ARC -> "HDMI ARC"
            AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI eARC"
            AudioDeviceInfo.TYPE_HDMI -> "HDMI"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB audio"
            AudioDeviceInfo.TYPE_LINE_DIGITAL -> "Optical"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "projector speakers"
            null -> null
            else -> dev.productName?.toString()?.takeIf { it.isNotBlank() }
        }
        // Format of the output that's playing: passthrough (Dolby, DTS) shows up as a direct output with that format.
        val af = run("dumpsys media.audio_flinger")
        val threads = af.split(Regex("(?=Output thread )")).filter { it.startsWith("Output thread") }
        // Only an output that's running says what's being played (paused: everything is in standby).
        val active = threads.firstOrNull { t -> Regex("Standby:\\s*no", RegexOption.IGNORE_CASE).containsMatchIn(t) }
        val fmt = active?.let { Regex("HAL format:\\s*0x[0-9a-f]+ \\(AUDIO_FORMAT_(\\w+)\\)").find(it)?.groupValues?.get(1) } ?: ""
        val ch = active?.let { Regex("Channel count:\\s*(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() }
        val rate = active?.let { Regex("Sample rate:\\s*(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() }
        val what = when {
            fmt.startsWith("E_AC3_JOC") -> "Dolby Atmos (DD+)"
            fmt.startsWith("E_AC3") -> "Dolby Digital Plus"
            fmt.startsWith("AC3") -> "Dolby Digital"
            fmt.startsWith("MAT") || fmt.startsWith("DOLBY_TRUEHD") -> "Dolby TrueHD"
            fmt.startsWith("DTS_HD") -> "DTS-HD"
            fmt.startsWith("DTS") -> "DTS"
            fmt.startsWith("PCM") -> "PCM" + (ch?.let { n -> " " + when (n) { 1 -> "1.0"; 2 -> "2.0"; 6 -> "5.1"; 8 -> "7.1"; else -> "$n ch" } } ?: "") +
                (rate?.let { r -> " · ${r / 1000} kHz" } ?: "")
            else -> null
        }
        return listOfNotNull(what, where?.let { "→ $it" }).joinToString(" ").ifBlank { null }
    }

    // ---- the card

    /** On pause (from the pause watcher): read and show for that app, if it's a video. */
    fun paused(c: Context, mc: MediaController) {
        if (!onPause(c)) return
        pending?.let { main.removeCallbacks(it) }
        pending = Runnable {
            if (mc.playbackState?.state != PlaybackState.STATE_PAUSED) return@Runnable
            Thread {
                val info = runCatching { read(c, mc.packageName, useAdb = false) }.getOrNull() ?: return@Thread
                main.post { if (mc.playbackState?.state == PlaybackState.STATE_PAUSED) show(info, autoClose = false) }
            }.start()
        }.also { main.postDelayed(it, 1200) }
    }

    /** From the quick panel or a remote button: whatever is playing now. Returns an error or null. Blocking. */
    fun now(c: Context): String? {
        val mc = PauseCard.sessions().firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: PauseCard.sessions().firstOrNull { it.playbackState?.state == PlaybackState.STATE_PAUSED }
        val pkg = mc?.packageName ?: LightSaver.front ?: return "Nothing is playing"
        allow(c)
        val info = read(c, pkg, useAdb = true) ?: return "No video is playing"
        main.post { show(info, autoClose = true) }
        return null
    }

    fun hide() {
        pending?.let { main.removeCallbacks(it) }; pending = null
        main.removeCallbacks(closer)
        val v = view ?: return
        view = null
        v.animate().alpha(0f).setDuration(180).withEndAction { runCatching { v.context.getSystemService(WindowManager::class.java).removeView(v) } }.start()
    }
    private val closer = Runnable { hide() }

    private fun resLabel(w: Int, h: Int): String {
        val k = when { w >= 3800 || h >= 2100 -> "4K"; w >= 2500 -> "1440p"; w >= 1900 || h >= 1060 -> "1080p"; w >= 1260 || h >= 700 -> "720p"; else -> "SD" }
        val r = w.toDouble() / h
        val shape = listOf(2.39 to "2.39:1", 2.2 to "2.20:1", 2.0 to "2:1", 1.85 to "1.85:1", 1.78 to "16:9", 1.33 to "4:3").minByOrNull { Math.abs(it.first - r) }!!.second
        return "$k · $shape"
    }

    /** What the projector does vs. what's playing: (label, value, verdict -1 warn / 0 plain / 1 good), and the tip. */
    private fun verdicts(i: Info): Pair<List<Triple<String, String, Int>>, String?> {
        val out = ArrayList<Triple<String, String, Int>>()
        var tip: String? = null
        val film = i.fps == "24p" || i.fps == "25p"
        val p = i.pic ?: return out to null
        p.mode?.let { m -> out += Triple("Picture mode", PictureSettings.MODES[m] ?: "Mode $m", 0) }
        val smooth = p.memc != null && p.memc > 0 && p.originalFps != 1
        when {
            p.originalFps == 1 -> out += Triple("Motion smoothing", "Original frame rate", 1)
            !smooth -> out += Triple("Motion smoothing", "Off", if (film) 1 else 0)
            else -> {
                out += Triple("Motion smoothing", PictureSettings.LEVEL.getOrElse(p.memc!!) { "${p.memc}" }, if (film) -1 else 0)
                if (film) tip = "Motion smoothing makes this film look like video. For films, set it to Off or Original frame rate."
            }
        }
        p.superRes?.let { sr ->
            val big = i.w >= 3800 || i.h >= 2100
            when {
                sr != 0 && big -> { out += Triple("Super resolution", "On", -1); if (tip == null) tip = "Super resolution adds artificial edges to a 4K picture. Off looks cleaner." }
                sr != 0 -> out += Triple("Super resolution", "On · helps this stream", 1)
                big -> out += Triple("Super resolution", "Off · right for 4K", 1)
                else -> out += Triple("Super resolution", "Off", 0)
            }
        }
        return out to tip
    }

    private fun fpsLabel(i: Info) = i.fps
    private fun codecLabel(i: Info) = i.codec?.let { it + if (i.tenBit && it != "Dolby Vision") " 10-bit" else "" }

    /** Band: one thin line across the top, everything at a glance. */
    private fun showBand(c: Context, i: Info, autoClose: Boolean) {
        val u = minOf(c.resources.displayMetrics.widthPixels, c.resources.displayMetrics.heightPixels) / 720f
        fun px(v: Float) = (v * u).toInt()
        val TEXT = 0xFFE9E6E1.toInt(); val DIM = 0xFF9A948D.toInt(); val OK = 0xFF8FD694.toInt(); val WARN = 0xFFFFB25B.toInt(); val HDR = 0xFFFFD58A.toInt()
        val sb = android.text.SpannableStringBuilder()
        fun add(s: String, color: Int, bold: Boolean = false) {
            val start = sb.length; sb.append(L.t(s))
            sb.setSpan(android.text.style.ForegroundColorSpan(color), start, sb.length, 0)
            if (bold) sb.setSpan(android.text.style.TypefaceSpan("sans-serif-medium"), start, sb.length, 0)
        }
        fun sep() = add("   ·   ", 0x55E9E6E1)
        add(i.app, DIM, bold = true); sep()
        add("${i.w} × ${i.h}", TEXT, bold = true); add("  " + resLabel(i.w, i.h), DIM); sep()
        add(i.hdr ?: "SDR", if (i.hdr != null) HDR else TEXT, bold = i.hdr != null)
        codecLabel(i)?.let { sep(); add(it, TEXT) }
        fpsLabel(i)?.let { sep(); add(it, TEXT, bold = true) }
        i.net?.takeIf { it >= 0.5 }?.let { sep(); add("≈ %.0f Mb/s".format(java.util.Locale.US, it), TEXT) }
        i.audio?.let { sep(); add(it, TEXT) }
        val (rows, tip) = verdicts(i)
        rows.forEach { (k, v, ok) ->
            sep(); add(when (k) { "Motion smoothing" -> "Smoothing"; "Super resolution" -> "Super res."; else -> "" }.let { if (it.isEmpty()) "" else L.t(it) + " " }, DIM)
            add(v, when (ok) { 1 -> OK; -1 -> WARN; else -> TEXT })
        }
        val col = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(px(18f), px(7f), px(18f), px(7f))
            background = GradientDrawable().apply { cornerRadius = px(14f).toFloat(); setColor(0xD9101012.toInt()); setStroke(1, 0x1AE3E3DB) }
        }
        col.addView(TextView(c).apply {
            text = sb; setTextSize(TypedValue.COMPLEX_UNIT_PX, 12.5f * u); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            typeface = Typeface.create("sans-serif", Typeface.NORMAL); setTextColor(TEXT)
        })
        tip?.let { t -> col.addView(TextView(c).apply {
            text = L.t(t); setTextSize(TypedValue.COMPLEX_UNIT_PX, 11.5f * u); setTextColor(WARN); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            setPadding(0, px(3f), 0, 0)
        }) }
        val root = FrameLayout(c).apply { addView(col, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL)); alpha = 0f; setPadding(px(24f), px(14f), px(24f), 0) }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP }
        runCatching { c.getSystemService(WindowManager::class.java).addView(root, lp); view = root }
        root.translationY = -px(10f).toFloat()
        root.animate().alpha(1f).translationY(0f).setDuration(220).start()
        if (autoClose) main.postDelayed(closer, 10_000)
    }

    private fun show(i: Info, autoClose: Boolean) {
        val c: Context = KeyRemapService.instance ?: return
        hide()
        if (style(c) == "band") { showBand(c, i, autoClose); return }
        val u = minOf(c.resources.displayMetrics.widthPixels, c.resources.displayMetrics.heightPixels) / 720f
        fun px(v: Float) = (v * u).toInt()
        fun tv(s: String, size: Float, color: Int, medium: Boolean = false, lines: Int = 1) = TextView(c).apply {
            text = L.t(s); setTextColor(color); setTextSize(TypedValue.COMPLEX_UNIT_PX, size * u); maxLines = lines; ellipsize = TextUtils.TruncateAt.END
            typeface = Typeface.create(if (medium) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
        }
        val TEXT = 0xFFE9E6E1.toInt(); val DIM = 0xFFA9A39C.toInt(); val OK = 0xFF8FD694.toInt(); val WARN = 0xFFFFB25B.toInt()
        val box = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(19f), px(17f), px(21f), px(15f))
            background = GradientDrawable().apply { cornerRadius = px(18f).toFloat(); setColor(0xE6121214.toInt()); setStroke(1, 0x1FE3E3DB) }
        }
        // Header: red dot + app
        box.addView(LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(View(c).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Ui.PRIMARY) } }, LinearLayout.LayoutParams(px(7f), px(7f)).apply { rightMargin = px(9f) })
            addView(tv(L.t("Now playing").uppercase(L.locale()) + "  ·  " + i.app, 12.5f, 0xFFC9C0B8.toInt(), medium = true).apply { letterSpacing = 0.12f })
        })
        // Big resolution line
        box.addView(LinearLayout(c).apply {
            gravity = Gravity.BOTTOM; setPadding(0, px(10f), 0, 0)
            addView(tv("${i.w} × ${i.h}", 27f, TEXT, medium = true))
            addView(tv(resLabel(i.w, i.h), 15.5f, 0xFFC9C0B8.toInt()).apply { setPadding(px(8f), 0, 0, px(3f)) })
        })
        // Chips
        val chips = LinearLayout(c).apply { setPadding(0, px(9f), 0, px(11f)) }
        fun chip(s: String, hdr: Boolean = false) = chips.addView(tv(s, 12.5f, if (hdr) 0xFFFFE7B3.toInt() else TEXT).apply {
            setPadding(px(9f), px(4f), px(9f), px(4f))
            background = GradientDrawable().apply { cornerRadius = px(20f).toFloat(); setColor(if (hdr) 0x47FFA63C else 0x1AE3E3DB) }
        }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = px(6f) })
        chip(i.hdr ?: "SDR", hdr = i.hdr != null)
        i.codec?.let { chip(it + if (i.tenBit && it != "Dolby Vision") " 10-bit" else "") }
        i.fps?.let { chip(it) }
        i.net?.takeIf { it >= 0.5 }?.let { chip("≈ %.0f Mb/s".format(java.util.Locale.US, it)) }
        box.addView(chips)
        fun row(k: String, v: String, color: Int = TEXT) = box.addView(LinearLayout(c).apply {
            setPadding(0, px(6f), 0, px(6f))
            addView(tv(k, 14f, DIM), LinearLayout.LayoutParams(0, -2, 1f))
            addView(tv(v, 14f, color).apply { gravity = Gravity.END })
        }, LinearLayout.LayoutParams(-1, -2))
        i.audio?.let { row("Audio", it) }
        var tip: String? = null
        val film = i.fps == "24p" || i.fps == "25p"
        i.pic?.let { p ->
            p.mode?.let { m -> row("Picture mode", PictureSettings.MODES[m] ?: "Mode $m") }
            val smooth = p.memc != null && p.memc > 0 && p.originalFps != 1
            when {
                p.originalFps == 1 -> row("Motion smoothing", "Original frame rate", OK)
                !smooth -> row("Motion smoothing", "Off", if (film) OK else TEXT)
                else -> {
                    row("Motion smoothing", PictureSettings.LEVEL.getOrElse(p.memc!!) { "${p.memc}" }, if (film) WARN else TEXT)
                    if (film) tip = "Motion smoothing makes this film look like video. For films, set it to Off or Original frame rate."
                }
            }
            p.superRes?.let { sr ->
                val on = sr != 0
                val big = i.w >= 3800 || i.h >= 2100
                when {
                    on && big -> { row("Super resolution", "On", WARN); if (tip == null) tip = "Super resolution adds artificial edges to a 4K picture. Off looks cleaner." }
                    on -> row("Super resolution", "On · helps this stream", OK)
                    big -> row("Super resolution", "Off · right for 4K", OK)
                    else -> row("Super resolution", "Off")
                }
            }
        }
        tip?.let { t ->
            box.addView(tv(t, 12.5f, 0xFFFFD9A8.toInt(), lines = 3).apply {
                setPadding(px(11f), px(8f), px(11f), px(8f)); setLineSpacing(0f, 1.15f)
                background = GradientDrawable().apply { cornerRadius = px(11f).toFloat(); setColor(0x1FFFA03C) }
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(9f) })
        }
        if (i.net != null && i.net >= 0.5) box.addView(tv("Mb/s: average download over the last 2 min (streams buffer ahead)", 11f, 0xFF8A847E.toInt(), lines = 2)
            .apply { setPadding(0, px(9f), 0, 0) })
        val root = FrameLayout(c).apply { addView(box, FrameLayout.LayoutParams(px(372f), -2)); alpha = 0f; setPadding(0, px(37f), px(37f), 0) }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.END }
        runCatching { c.getSystemService(WindowManager::class.java).addView(root, lp); L.hook(root); view = root }
        root.translationY = -px(14f).toFloat()
        root.animate().alpha(1f).translationY(0f).setDuration(240).start()
        if (autoClose) main.postDelayed(closer, 10_000)
    }

    /** Any remote button hides it (like the pause card). */
    fun onKey() { if (view != null) hide() }
}

/** Opens Playback info from a shortcut (quick panel tile, remote button): no window of its own. */
class PlaybackInfoActivity : android.app.Activity() {
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        val app = applicationContext
        Thread { Tech.now(app)?.let { e -> Handler(Looper.getMainLooper()).post { Ui.toast(app, e) } } }.start()
        finish(); overridePendingTransition(0, 0)
    }
}
