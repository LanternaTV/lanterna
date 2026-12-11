package app.lanterna

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.KeyEvent
import android.widget.ImageView
import android.media.AudioManager
import android.media.tv.TvInputManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * English quick panel — the floating frosted sheet.
 * Everything here is a standard Android API (volume, sleep via the accessibility service) or
 * opens XGIMI's own pop-up through the same exported SettingService call XGIMI's home uses —
 * nothing is written into XGIMI's settings by us. Opened from Home (Menu key / tune button) or any
 * app via a remapped key. Translucent over whatever is playing: no blur, static drawables only.
 */
class QuickPanelActivity : Activity() {
    private lateinit var body: LinearLayout
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var am: AudioManager
    private var volText: TextView? = null
    private var volBar: VolumeBar? = null
    private var muteIcon: ImageView? = null

    // Cinema look: near-black sheet, white focus, accent only for "on" states.
    // Liquid Glass style (Settings → Home → Style): smoked glass sheet and see-through glass tiles.
    private val glass by lazy { HomePrefs.glass(this) }
    // Solid sheet (no real background blur on this projector, so see-through only showed clutter): glass comes from
    // the soft gradient, the hairline edge, and the focus halo + shine.
    private val SHEET_BG get() = if (glass) 0xFA101014.toInt() else 0xF50A0A0A.toInt()
    private val TILE get() = if (glass) 0xFF1B1B21.toInt() else 0xFF171717.toInt()
    private val TILE_ON get() = if (glass) 0xFF34343C.toInt() else 0xFF2C2C2C.toInt()
    private val LABEL = 0xFFF2F2F2.toInt()
    private val VALUE = 0xFF8C8C8C.toInt()
    private val HEAD = 0xFF6E6E6E.toInt()
    private val PANEL_W = 440

    /** Metro theme: the re-thought quick panel (MetroQuick.kt). */
    private var metroQ: MetroQuick? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        am = getSystemService(AudioManager::class.java)
        // One quick menu layout for every Home layout; Metro draws it flat, the rest in the glass panel style.
        metroQ = MetroQuick(this, material = !Metro.on(this)).also { setContentView(it.root); it.open() }; return
        Motion.screenIn(this)
        val scrim = FrameLayout(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.RIGHT_LEFT,
                intArrayOf(0x99000000.toInt(), 0x33000000, 0x00000000))
            setOnClickListener { finish() }
        }
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(26), dp(26), dp(26), dp(26))
            clipChildren = false; clipToPadding = false
        }
        val sheet = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false; clipChildren = false; clipToPadding = false
            isVerticalFadingEdgeEnabled = true; setFadingEdgeLength(dp(28))
            background = if (glass) GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFA1C1C22.toInt(), SHEET_BG, 0xFA08080A.toInt())).apply { cornerRadius = dp(30).toFloat() }
                else GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(SHEET_BG); setStroke(1, 0x1FFFFFFF) }
            addView(body)
        }
        // The glass rim sits on a frame that doesn't scroll (as the ScrollView's foreground it scrolled with the content).
        val frame = FrameLayout(this).apply { if (glass) foreground = Glass.Rim(this@QuickPanelActivity, FloatArray(8) { dp(30).toFloat() }); addView(sheet) }
        scrim.addView(frame, FrameLayout.LayoutParams(dp(PANEL_W), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END).apply {
            topMargin = dp(18); bottomMargin = dp(18); rightMargin = dp(18)
        })
        setContentView(scrim)
    }

    override fun onResume() {
        super.onResume()
        if (metroQ != null) return
        build()
        body.post { body.findViewWithTag<View>("q:volume")?.requestFocus() }
    }

    private fun dp(v: Int) = Ui.dp(this, v)

    private fun build() {
        val c = this
        body.removeAllViews()
        val head = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(5), 0, dp(5), dp(4)) }
        head.addView(Ui.text(c, "Quick panel", 22f, LABEL, medium = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        head.addView(Ui.text(c, Clock.time(c), 18f, VALUE))
        body.addView(head)

        // ---- Volume
        section("Sound")
        val vrow = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; clipChildren = false; clipToPadding = false }
        val mi = FrameLayout(c).apply { layoutParams = FrameLayout.LayoutParams(dp(42), dp(42)) }
        muteIcon = Ui.icon(c, "volume", LABEL, 20)
        mi.addView(muteIcon, FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER))
        vrow.addView(Ui.focusFrame(c, mi, 9999, scale = 1.06f, innerOff = Ui.pillShape(c, TILE), innerOn = Ui.pillShape(c, TILE_ON),
            id = "q:mute", ringColor = Color.WHITE, ringDp = 2) {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, 0); updateVolume()
        })
        val bar = VolumeBar(c).apply { layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(24)) }
        volBar = bar
        val barFrame = Ui.focusFrame(c, bar, 9, scale = 1f, id = "q:volume", ringColor = Color.WHITE, ringDp = 2, onClick = null)
        barFrame.setOnKeyListener { _, code, e ->
            if (e.action == KeyEvent.ACTION_DOWN && (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT)) {
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                    if (code == KeyEvent.KEYCODE_DPAD_LEFT) AudioManager.ADJUST_LOWER else AudioManager.ADJUST_RAISE, 0)
                updateVolume(); true
            } else false
        }
        vrow.addView(barFrame, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(6); rightMargin = dp(4) })
        volText = Ui.text(c, "", 16f, LABEL, medium = true).apply { gravity = Gravity.END }
        vrow.addView(volText, LinearLayout.LayoutParams(dp(36), ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(5) })
        body.addView(vrow)
        updateVolume()
        spacer(6)
        grid(listOf(
            T("speaker", "Sound output", soundOutput()) { shortcut("sound_output") },
            T("graphic_eq", "Sound mode", null) { shortcut("sound_effects") },
        ))

        // ---- Now playing: only when something played recently (playing, paused or in picture-in-picture)
        if (Media.recentlyPlaying(c)) {
            section("Now playing")
            val mrow = LinearLayout(c).apply { clipChildren = false; clipToPadding = false; gravity = Gravity.CENTER_VERTICAL }
            mrow.addView(roundBtn("skip_previous", "Previous") { Media.key(c, 88) })
            mrow.addView(roundBtn("play_pause", "Play / pause", big = true) { Media.key(c, 85) })
            mrow.addView(roundBtn("skip_next", "Next") { Media.key(c, 87) })
            mrow.addView(View(c), LinearLayout.LayoutParams(0, 1, 1f))
            // Keep the panel up while the app is reopened: a visible window lets us start it from the background.
            mrow.addView(roundBtn("open_in_full", "Full screen") { Media.fullScreen(c); handler.postDelayed({ finish() }, 2500) })
            mrow.addView(roundBtn("close", "Close player") { finish(); Media.closePip(c) })
            body.addView(mrow)
        }

        // ---- Picture
        section("Picture")
        grid(listOf(
            T("tune", "Picture mode", null) { shortcut("picture_mode") },
            T("tune", "Picture settings", null) { shortcut("picture_adjust") },
            T("brightness", "Brightness", null) { shortcut("brightness") },
            T("iris", "Iris", null) { shortcut("iris") },
            T("crop_free", "Keystone", null) { shortcut("keystone") },
            T("auto_fix", "Auto-correct", null) { shortcut("auto_keystone") },
            T("zoom", "Tilt shift", null) { shortcut("zoom") },
            T("crop_free", "Remove keystone", null) { Keystone.confirmRemove(this) },
            T("auto_fix", "Picture check", "Score and tips") { startActivity(Intent(this, PictureCheckActivity::class.java)); finish() },
            T("crop_free", "Test patterns", "4K alignment, focus…") { PatternsActivity.open(this); finish() },
        ))

        // ---- Inputs
        section("Inputs")
        grid(listOf(
            T("hdmi", "HDMI 1", hdmiSub("hdmi1")) { shortcut("hdmi1") },
            T("hdmi", "HDMI 2", hdmiSub("hdmi2")) { shortcut("hdmi2") },
            T("input", "All inputs", null) { shortcut("inputs") },
            T("cast", "Mirroring", null) { shortcut("mirroring") },
            T("input", "Turns on to", BootSource.current(c)) { BootSource.change(c); finish() },
        ))

        // ---- Connections
        section("Connections")
        grid(listOf(
            T("wifi", "Wi-Fi", if (Status.online(c)) "Connected" else "Offline", on = Status.online(c)) { shortcut("wifi") },
            T("bluetooth", "Bluetooth", if (Status.bluetooth()) "On" else "Off", on = Status.bluetooth()) { shortcut("bluetooth") },
        ))

        // ---- Sleep timer
        section("Sleep timer")
        val left = SleepTimer.remainingMinutes(c)
        val choice = if (left == null) 0 else Store.prefs(c).getInt("sleep_choice", 0)
        val srow = LinearLayout(c).apply { clipChildren = false; clipToPadding = false }
        srow.addView(chip("Off", choice == 0, square = true) { SleepTimer.cancel(c); SleepAfter.cancel(); Store.prefs(c).edit().putInt("sleep_choice", 0).apply(); rebuildKeep("chip:Off") })
        listOf(30, 60, 90, 120).forEach { m ->
            srow.addView(chip("$m", choice == m, square = true) {
                SleepTimer.set(c, m); Store.prefs(c).edit().putInt("sleep_choice", m).apply()
                Ui.toast(c, "Sleeping in $m minutes"); rebuildKeep("chip:$m")
            })
        }
        srow.addView(chip("After this", choice == -1 && SleepAfter.armed(), square = true) {
            val (ok, msg) = SleepAfter.arm(c)
            Ui.toast(c, if (ok) "Sleeping after $msg" else msg); if (ok) rebuildKeep("chip:After this")
        })
        srow.addView(chip("Now", false, square = true, glyph = "bedtime") { finish(); SleepTimer.sleepNow(applicationContext) })
        body.addView(srow)
        if (SleepAfter.armed() && choice == -1) hint("Sleeping after ${SleepAfter.armedTitle()} ends")
        else if (left != null) hint("Sleeping in about $left min")

        // ---- System
        section("More")
        grid(listOf(
            T("star", "Movies & shows", "Search, rate, watchlist") { startActivity(Intent(c, TraktSearchActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION)); finish() },
            T("tune", "XGIMI quick menu", null) { shortcut("xgimi_quick") },
            T("settings", "Settings in English", null) { startActivity(Intent(c, XgimiEnglishActivity::class.java)); finish() },
            T("settings", "XGIMI settings", null) { shortcut("xgimi_settings") },
            T("info", "About projector", null) { shortcut("system_info") },
            T("dashboard", "Home settings", null) { startActivity(Intent(c, LauncherSettingsActivity::class.java)); finish() },
            T("home", "Go home", null) { startActivity(Intent(c, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); finish() },
        ))
        spacer(4)
    }

    /** Where sound goes now: Bluetooth / ARC / speaker, from Android's output device list. */
    private fun soundOutput(): String = runCatching {
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
        when {
            outs.any { it == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP } -> "Bluetooth"
            outs.any { it == android.media.AudioDeviceInfo.TYPE_HDMI_ARC || it == 29 /* TYPE_HDMI_EARC */ } -> "ARC"
            else -> "Speaker"
        }
    }.getOrDefault("Speaker")

    private fun hdmiSub(id: String) = Inputs.status(this, id)?.removePrefix("● ")?.replaceFirstChar { it.uppercase() }

    private class T(val glyph: String, val label: String, val value: String?, val on: Boolean = false, val run: () -> Unit)

    private fun section(text: String) = body.addView(Ui.text(this, text.uppercase(), 11f, HEAD, medium = true).apply {
        letterSpacing = 0.12f; setPadding(dp(5), dp(22), 0, dp(8))
    })

    private fun spacer(h: Int) = body.addView(View(this), LinearLayout.LayoutParams(1, dp(h)))

    private fun hint(text: String) = body.addView(Ui.text(this, text, 12f, VALUE).apply {
        setPadding(dp(5), dp(6), dp(5), 0); setLineSpacing(0f, 1.15f)
    })

    /** 2-column grid of tiles: icon + label, and the current value underneath when there is one. */
    private fun grid(items: List<T>) {
        val c = this
        val cellW = (dp(PANEL_W) - 2 * dp(26)) / 2 - dp(10)
        val g = GridLayout(c).apply { columnCount = 2; clipChildren = false; clipToPadding = false }
        items.forEach { t ->
            val inner = LinearLayout(c).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(14), 0, dp(12), 0)
                layoutParams = FrameLayout.LayoutParams(cellW, dp(if (t.value != null) 60 else 52))
            }
            inner.addView(Ui.icon(c, t.glyph, if (t.on) Ui.PRIMARY else 0xFFBDBDBD.toInt(), 20).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(12) })
            val tx = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
            tx.addView(Ui.text(c, t.label, 14f, LABEL, medium = true).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
            if (t.value != null) tx.addView(Ui.text(c, t.value, 12f, VALUE).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(2), 0, 0) })
            inner.addView(tx)
            g.addView(Ui.focusFrame(c, inner, 14, scale = 1.04f, innerOff = Ui.rounded(c, TILE, 14), innerOn = Ui.rounded(c, TILE_ON, 14),
                id = "q:${t.label}", ringColor = Color.WHITE, ringDp = 2, onClick = t.run),
                GridLayout.LayoutParams().apply { setMargins(0, 0, dp(2), dp(2)) })
        }
        body.addView(g)
    }

    /** Round icon button (media controls). */
    private fun roundBtn(glyph: String, desc: String, big: Boolean = false, run: () -> Unit): View {
        val c = this
        val size = if (big) 54 else 46
        val f = FrameLayout(c).apply { layoutParams = FrameLayout.LayoutParams(dp(size), dp(size)); contentDescription = desc }
        f.addView(Ui.icon(c, glyph, if (big) Color.BLACK else LABEL, if (big) 26 else 22),
            FrameLayout.LayoutParams(dp(if (big) 26 else 22), dp(if (big) 26 else 22), Gravity.CENTER))
        return Ui.focusFrame(c, f, 9999, scale = 1.08f,
            innerOff = Ui.pillShape(c, if (big) 0xFFF2F2F2.toInt() else TILE), innerOn = Ui.pillShape(c, if (big) Color.WHITE else TILE_ON),
            id = "media:$glyph", ringColor = Color.WHITE, ringDp = 2, onClick = run)
    }

    /** Chip: outlined; selected = white with dark text. [square] = rounded-rect (sleep chips). */
    private fun chip(label: String, selected: Boolean, square: Boolean = false, glyph: String? = null, run: () -> Unit): View {
        val c = this
        val r = if (square) 12 else 9999
        val inner = LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(13), 0, dp(13), 0)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40))
        }
        val fg = if (selected) Color.BLACK else LABEL
        if (glyph != null) inner.addView(Ui.icon(c, glyph, fg, 15).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = dp(5) })
        inner.addView(Ui.text(c, label, 14f, fg, medium = true))
        fun shape(fill: Int, edge: Boolean) = GradientDrawable().apply {
            cornerRadius = if (square) dp(12).toFloat() else 9999f; setColor(fill); if (edge) setStroke(1, 0x33FFFFFF)
        }
        val off = if (selected) shape(0xFFF2F2F2.toInt(), false) else shape(Color.TRANSPARENT, true)
        val on = if (selected) shape(Color.WHITE, false) else shape(TILE_ON, true)
        return Ui.focusFrame(c, inner, r, scale = 1.06f, innerOff = off, innerOn = on, id = "chip:$label", ringColor = Color.WHITE, ringDp = 2, onClick = run)
    }

    private fun rebuildKeep(tag: String) { build(); body.post { body.findViewWithTag<View>(tag)?.requestFocus() } }

    private fun updateVolume() {
        val v = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val muted = am.isStreamMute(AudioManager.STREAM_MUSIC)
        volText?.text = if (muted) "—" else (v * 100 / max.coerceAtLeast(1)).toString()
        volBar?.set(if (muted) 0f else v.toFloat() / max.coerceAtLeast(1))
        muteIcon?.setImageDrawable(getDrawable(if (muted) R.drawable.ic_volume_off else R.drawable.ic_volume)!!.mutate().apply { setTint(Ui.TEXT) })
    }

    private fun shortcut(id: String) {
        val s = Shortcuts.find(this, id)
        if (s == null) { Ui.toast(this, "Not available"); return }
        // Close first so XGIMI's pop-up opens over whatever was playing, not over this panel.
        finish()
        handler.postDelayed({ s.launch(applicationContext)?.let { Toast.makeText(applicationContext, "${s.label}: $it", Toast.LENGTH_LONG).show() } }, 120)
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        metroQ?.let { if (it.key(e)) return true; return super.dispatchKeyEvent(e) }
        if (e.action == KeyEvent.ACTION_UP && e.keyCode == KeyEvent.KEYCODE_MENU) { finish(); return true }
        return super.dispatchKeyEvent(e)
    }
}

/** Volume slider from the design: track, green fill, tall thumb. Draws only when the value changes. */
class VolumeBar(c: Context) : View(c) {
    private var frac = 0f
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF2C2C2C.toInt() }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF2F2F2.toInt() }
    private val r = RectF()

    fun set(f: Float) { if (f != frac) { frac = f.coerceIn(0f, 1f); invalidate() } }

    override fun onDraw(cv: Canvas) {
        val h = height.toFloat(); val w = width.toFloat()
        val th = h * 0.4f; val thumbW = h * 0.3f
        val y0 = (h - th) / 2
        r.set(0f, y0, w, y0 + th); cv.drawRoundRect(r, th / 2, th / 2, track)
        val x = thumbW / 2 + (w - thumbW) * frac
        r.set(0f, y0, x, y0 + th); cv.drawRoundRect(r, th / 2, th / 2, fill)
        r.set(x - thumbW / 2, 0f, x + thumbW / 2, h); cv.drawRoundRect(r, thumbW / 2, thumbW / 2, fill)
    }
}

/** HDMI inputs, read from Android's TV input framework (no permission needed). */
object Inputs {
    private fun inputId(c: Context, n: Int): String? = runCatching {
        c.getSystemService(TvInputManager::class.java).tvInputList
            .firstOrNull { it.parentId.isNullOrEmpty() && it.id.contains("Hdmi${n}TvInputService") }?.id
    }.getOrNull()

    /** Status line for an HDMI shortcut tile, or null for other shortcuts. */
    fun status(c: Context, shortcutId: String): String? {
        val n = when (shortcutId) { "hdmi1" -> 1; "hdmi2" -> 2; else -> return null }
        val id = inputId(c, n) ?: return null
        return when (runCatching { c.getSystemService(TvInputManager::class.java).getInputState(id) }.getOrNull()) {
            TvInputManager.INPUT_STATE_CONNECTED -> "● connected"
            TvInputManager.INPUT_STATE_CONNECTED_STANDBY -> "no signal"
            TvInputManager.INPUT_STATE_DISCONNECTED -> "nothing plugged in"
            else -> null
        }
    }
}

/**
 * Sleep timer. "Sleep" = the accessibility global action LOCK_SCREEN, which asks the power
 * manager to go to sleep (on this projector: standby, same as a short press of Power).
 * Uses our key-remapper accessibility service; turns it on if needed (we hold WRITE_SECURE_SETTINGS).
 */
object SleepTimer {
    private const val ACTION = "app.lanterna.SLEEP"
    private const val AT = "sleep_at"

    private fun pending(c: Context) = PendingIntent.getBroadcast(
        c, 1, Intent(ACTION).setClass(c, SleepReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    fun set(c: Context, minutes: Int) {
        val at = System.currentTimeMillis() + minutes * 60_000L
        // Inexact window (exact alarms need a special permission); a minute either way is fine for a sleep timer.
        c.getSystemService(AlarmManager::class.java).setWindow(AlarmManager.RTC_WAKEUP, at, 60_000L, pending(c))
        Store.prefs(c).edit().putLong(AT, at).apply()
    }

    fun cancel(c: Context) {
        c.getSystemService(AlarmManager::class.java).cancel(pending(c))
        Store.prefs(c).edit().remove(AT).apply()
    }

    fun remainingMinutes(c: Context): Long? {
        val at = Store.prefs(c).getLong(AT, 0L)
        val left = at - System.currentTimeMillis()
        return if (at == 0L || left <= 0) null else (left + 59_999) / 60_000
    }

    fun sleepNow(c: Context, attempt: Int = 0) {
        val svc = KeyRemapService.instance
        if (svc != null) {
            if (!svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN))
                Toast.makeText(c, "Sleep failed — press Power on the remote", Toast.LENGTH_LONG).show()
            return
        }
        if (attempt == 0) A11y.setEnabled(c, true)
        if (attempt < 6) Handler(Looper.getMainLooper()).postDelayed({ sleepNow(c, attempt + 1) }, 500)
        else Toast.makeText(c, "Sleep needs the key remapper service; turn it on in Home settings → Remote buttons", Toast.LENGTH_LONG).show()
    }
}

class SleepReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Store.prefs(c).edit().remove("sleep_at").apply()
        val done = goAsync()
        SleepTimer.sleepNow(c.applicationContext)
        Handler(Looper.getMainLooper()).postDelayed({ done.finish() }, 4_000)
    }
}
