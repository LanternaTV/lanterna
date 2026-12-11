package app.lanterna

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Step 1 of the English voice assistant: find out which microphone reaches a normal app.
 * The firmware has no speech recogniser at all (no RecognitionService), so the assistant will
 * run an offline English engine inside this app. That only works if we can hear the user —
 * the projector lists a built-in mic and two remote-control mics ("Back Mic": seneasy_mic, dusun_mic).
 */
class VoiceActivity : Page() {
    private val ui = Handler(Looper.getMainLooper())
    @Volatile private var running = false
    private var level: TextView? = null
    private val results = linkedMapOf<String, String>()

    override fun build() {
        title("Voice (English)")
        note("Hold the remote's voice button, speak, then let go. Works offline — speech never leaves the projector.")
        val on = Voice.enabled(this)
        val svc = A11y.isRunning()
        note("Voice button: ${if (on) "ON" else "off"}   ·   Key service: ${if (svc) "running" else "not running"}   ·   Model: ${if (Speech.isReady()) "loaded" else "loads on first use"}")
        row(
            (if (on) "Turn voice button off" else "Turn voice button on") to { Voice.setEnabled(this, !on); refresh() },
            "Load model now" to { Speech.warm(this); toast("Loading the English model…") },
        )
        if (!svc) button("Start key service (needed for the voice button)") { report(A11y.setEnabled(this, true), "Key service on"); refresh() }

        heading("Microphone")
        val chosen = VoiceMic.chosen(this)
        val opts = listOf("auto" to "Auto (remote mic)") + VoiceMic.remoteMics(this).map { it.address to "Remote mic \"${it.address}\"" } +
            (VoiceMic.builtIn(this)?.let { listOf("bottom" to "Projector mic") } ?: emptyList())
        row(*opts.map { (k, label) -> (if (k == chosen) "● $label" else label) to { VoiceMic.choose(this, k); refresh() } }.toTypedArray())

        heading("Things you can say")
        Commands.EXAMPLES.forEach { note("• $it") }
        note("Picture-moving commands only run when you say them explicitly (e.g. \"auto correct the picture\").")

        heading("Microphone test")
        note("Pick a test, then speak for 5 seconds.")

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            heading("Microphone permission")
            note("Not granted yet.")
            button("Allow microphone") { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1) }
            return
        }

        heading("Inputs the system reports")
        inputs().forEach { d -> note("• ${typeName(d.type)}  \"${d.productName}\"  ${d.address.takeIf { it.isNotEmpty() } ?: ""}") }

        heading("Tests")
        // AUDIO_DEVICE_IN_BACK_MIC shows up in Java as TYPE_BUILTIN_MIC with the remote's name as address.
        val builtIn = inputs().firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC && it.address == "bottom" }
        button("1 · Projector mic — speak normally") { test("Projector mic", MediaRecorder.AudioSource.VOICE_RECOGNITION, builtIn) }
        inputs().filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC && it.address.isNotEmpty() && it.address != "bottom" }
            .forEachIndexed { i, d ->
                button("${i + 2} · Remote mic \"${d.address}\" — HOLD the remote's mic button and speak") {
                    test("Remote mic ${d.address}", MediaRecorder.AudioSource.VOICE_RECOGNITION, d)
                }
            }
        button("Plain MIC source (fallback)") { test("MIC source", MediaRecorder.AudioSource.MIC, null) }

        level = TextView(this).apply { textSize = 22f; setTextColor(android.graphics.Color.WHITE); setPadding(0, dp(16), 0, 0) }
        body.addView(level)
        if (results.isNotEmpty()) {
            heading("Results")
            results.forEach { (k, v) -> note("$k:  $v") }
            note("Anything above ~2000 peak while you spoke means that mic works. Tell Claude which ones worked.")
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        refresh()
    }

    private fun inputs(): List<AudioDeviceInfo> =
        getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_INPUTS).toList()

    @SuppressLint("MissingPermission")
    private fun test(name: String, source: Int, device: AudioDeviceInfo?) {
        if (running) return
        running = true
        Thread {
            var peak = 0; var sumSq = 0.0; var n = 0L
            val err = try {
                val rate = 16_000
                val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val rec = AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(min, rate))
                if (device != null) rec.setPreferredDevice(device)
                if (rec.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("recorder did not initialise")
                rec.startRecording()
                val buf = ShortArray(rate / 4)
                val end = System.currentTimeMillis() + 5_000
                while (System.currentTimeMillis() < end) {
                    val r = rec.read(buf, 0, buf.size)
                    if (r <= 0) continue
                    var p = 0
                    for (i in 0 until r) { val a = abs(buf[i].toInt()); if (a > p) p = a; sumSq += a.toDouble() * a; n++ }
                    peak = max(peak, p)
                    val left = (end - System.currentTimeMillis()) / 1000 + 1
                    ui.post { level?.text = "🎙 $name — ${left}s   level ${"█".repeat(p * 30 / 32768)}" }
                }
                val routed = rec.routedDevice?.let { "${typeName(it.type)} ${it.address}" } ?: "?"
                rec.stop(); rec.release()
                "peak $peak, avg ${if (n > 0) sqrt(sumSq / n).toInt() else 0}  (routed: $routed)"
            } catch (t: Throwable) {
                "error: ${t.message ?: t.javaClass.simpleName}"
            }
            ui.post { results[name] = err; running = false; refresh() }
        }.start()
    }

    private fun typeName(t: Int) = when (t) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Built-in mic"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "BLE headset"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth SCO"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "USB"
        AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "Remote submix"
        AudioDeviceInfo.TYPE_TV_TUNER -> "TV tuner"
        AudioDeviceInfo.TYPE_LINE_ANALOG -> "Line in"
        else -> "type $t"
    }
}
