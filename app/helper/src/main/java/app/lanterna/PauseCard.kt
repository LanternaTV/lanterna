package app.lanterna

import android.content.ComponentName
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Only here so Android lets Lanterna see which media is playing (media sessions). It reads no notifications.
 * Enabled automatically by the pause card (Lanterna holds WRITE_SECURE_SETTINGS).
 */
class MediaListener : NotificationListenerService()

/**
 * Pause card: a couple of seconds after you pause a movie or show, a small card in the corner shows what it is —
 * year, rating, genres, a short summary, the cast and when it would end if you carried on. It goes away when you
 * press play or any button. Only for titles found on TMDB (not YouTube videos). Top-right; off per app (Nuvio by default).
 */
object PauseCard {
    private const val PREF = "pause_card"
    private val main = Handler(Looper.getMainLooper())
    private var msm: MediaSessionManager? = null
    private val callbacks = HashMap<MediaController, MediaController.Callback>()
    private var view: View? = null
    private var pending: Runnable? = null
    private var shownFor: String? = null

    fun on(c: Context) = Store.prefs(c).getBoolean(PREF, true)

    /** Apps where the card stays off. Nuvio has its own (better) pause screen, so it's off there by default. */
    private const val OFF = "pause_card_off"
    private const val SEEN = "pause_card_seen"
    private val DEFAULT_OFF = setOf("com.nuvio.tv")
    fun offApps(c: Context): Set<String> = Store.prefs(c).getStringSet(OFF, null)?.toSet() ?: DEFAULT_OFF
    fun setOffApps(c: Context, s: Set<String>) { Store.prefs(c).edit().putStringSet(OFF, s.toSet()).apply(); hide() }
    /** Media apps seen so far (plus the usual players that are installed), for the per-app list in Settings. */
    fun apps(c: Context): List<String> {
        val pm = c.packageManager
        val known = listOf("com.nuvio.tv", "com.stremio.one", "com.liskovsoft.smarttubetv.beta", "com.liskovsoft.smarttubetv", "com.netflix.ninja",
            "com.amazon.amazonvideo.livingroom", "in.startv.hotstar", "com.jio.media.ondemand", "org.videolan.vlc", "is.xyz.mpv", "org.xbmc.kodi")
            .filter { p -> runCatching { pm.getPackageInfo(p, 0) }.isSuccess }
        return (known + (Store.prefs(c).getStringSet(SEEN, emptySet()) ?: emptySet()) + offApps(c)).distinct()
            .filter { p -> runCatching { pm.getPackageInfo(p, 0) }.isSuccess }
    }

    fun set(c: Context, v: Boolean) { Store.prefs(c).edit().putBoolean(PREF, v).apply(); KeyRemapService.instance?.let { if (v) start(it) else hide() } }

    /** The media sessions being watched right now (for "sleep after this"). */
    fun sessions(): List<MediaController> = callbacks.keys.toList()

    private fun listener(c: Context) = ComponentName(c, MediaListener::class.java)

    /** Short diagnostic log at Android/data/app.lanterna/files/pausecard.log (logcat is off on this projector). */
    fun log(c: Context, msg: String) = runCatching {
        if (!Diagnostics.on) return@runCatching // viewing history: only kept when you turn Diagnostics on
        val f = java.io.File(c.getExternalFilesDir(null), "pausecard.log")
        if (f.length() > 64_000) f.writeText(f.readLines().takeLast(200).joinToString("\n") + "\n")
        f.appendText(java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date()) + "  " + msg + "\n")
    }

    private fun granted(c: Context) = runCatching {
        c.getSystemService(android.app.NotificationManager::class.java).isNotificationListenerAccessGranted(listener(c))
    }.getOrDefault(false)

    /**
     * Makes sure Android lets us read media sessions. Android 14 ignores the old enabled_notification_listeners
     * setting, so this asks the local ADB shell: cmd notification allow_listener. Blocking.
     */
    private fun allow(c: Context): Boolean {
        if (granted(c)) return true
        val me = listener(c).flattenToString()
        runCatching {
            val wasOn = LocalAdb.ensureOn(c)
            log(c, "allow_listener: " + LocalAdb.exec("cmd notification allow_listener $me").trim().ifEmpty { "ok" })
            if (!wasOn && !Store.prefs(c).getBoolean(Setup.KEEP_ADB, false)) runCatching { AdbState.disable(c) }
        }.onFailure { log(c, "allow_listener failed: ${it.message}") }
        return granted(c)
    }

    private var tries = 0
    fun start(svc: KeyRemapService) {
        if (msm != null) return // runs even with the card off: "sleep after this" uses the same watcher
        Thread {
            val ok = allow(svc)
            main.postDelayed({
                if (msm != null) return@postDelayed
                runCatching {
                    val m = svc.getSystemService(MediaSessionManager::class.java)
                    m.addOnActiveSessionsChangedListener({ list -> watch(svc, list ?: emptyList()) }, listener(svc), main)
                    msm = m; tries = 0
                    val list = m.getActiveSessions(listener(svc))
                    log(svc, "watching media sessions: " + list.joinToString { it.packageName })
                    watch(svc, list)
                }.onFailure {
                    log(svc, "no media access (granted=$ok): ${it.message}")
                    if (++tries < 5) main.postDelayed({ start(svc) }, 15_000)
                }
            }, if (ok) 1500 else 0) // Android needs a moment after enabling the listener
        }.start()
    }

    private fun watch(c: Context, list: List<MediaController>) {
        callbacks.keys.filter { k -> list.none { it.sessionToken == k.sessionToken } }.forEach { k ->
            SleepAfter.gone(c, k.packageName); Finished.gone(c, k.packageName)
            runCatching { k.unregisterCallback(callbacks.remove(k)!!) } }
        list.filter { mc -> callbacks.keys.none { it.sessionToken == mc.sessionToken } }.forEach { mc ->
            val cb = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(s: PlaybackState?) { SleepAfter.state(c, mc, s); Finished.state(c, mc, s); changed(c, mc, s) }
                override fun onMetadataChanged(m: MediaMetadata?) { SleepAfter.meta(c, mc, m); Finished.meta(c, mc, m) }
                override fun onSessionDestroyed() { SleepAfter.gone(c, mc.packageName); Finished.gone(c, mc.packageName) }
            }
            mc.registerCallback(cb, main); callbacks[mc] = cb
        }
    }

    private fun changed(c: Context, mc: MediaController, s: PlaybackState?) {
        // Playback info: network speed is sampled while playing; the card shows on pause (every app, Nuvio too).
        runCatching { Tech.playing(s?.state == PlaybackState.STATE_PLAYING) }
        if (s?.state == PlaybackState.STATE_PAUSED) runCatching { Tech.paused(c, mc) }
        else if (s?.state != PlaybackState.STATE_BUFFERING && s?.state != PlaybackState.STATE_CONNECTING) runCatching { Tech.hide() }
        if (s?.state == PlaybackState.STATE_PAUSED) {
            log(c, "paused: ${mc.packageName} " + (mc.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: "(no title)"))
            val seen = Store.prefs(c).getStringSet(SEEN, emptySet())!!
            if (mc.packageName !in seen) Store.prefs(c).edit().putStringSet(SEEN, seen + mc.packageName).apply()
            if (mc.packageName in offApps(c)) return
        }
        when (s?.state) {
            PlaybackState.STATE_PAUSED -> {
                pausedAt = android.os.SystemClock.uptimeMillis()
                pending?.let { main.removeCallbacks(it) }
                pending = Runnable { if (mc.playbackState?.state == PlaybackState.STATE_PAUSED) prepare(c, mc) }.also { main.postDelayed(it, 2500) }
            }
            PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING -> {}
            else -> { pending?.let { main.removeCallbacks(it) }; hide() }
        }
    }

    @Volatile private var pausedAt = 0L
    @Volatile private var keyAt = 0L
    /** A press after the pause (not the pause press itself, whose release comes a moment later). */
    private fun movedOn() = keyAt > pausedAt + 700

    /** Any remote button hides it, and one pressed after pausing (e.g. into the player's menu) stops a card on its way. */
    fun onKey() {
        keyAt = android.os.SystemClock.uptimeMillis()
        if (view != null) hide() else if (movedOn()) { pending?.let { main.removeCallbacks(it) }; pending = null }
    }

    fun hide() {
        pending?.let { main.removeCallbacks(it) }; pending = null
        val v = view ?: return
        view = null
        v.animate().alpha(0f).setDuration(180).withEndAction { runCatching { v.context.getSystemService(WindowManager::class.java).removeView(v) } }.start()
    }

    private fun prepare(c: Context, mc: MediaController) {
        if (!on(c)) return
        val md = mc.metadata ?: return
        val title = md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: md.getString(MediaMetadata.METADATA_KEY_TITLE) ?: return
        val sub = md.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE) ?: md.getString(MediaMetadata.METADATA_KEY_ARTIST) ?: md.getString(MediaMetadata.METADATA_KEY_ALBUM)
        log(c, "metadata: title=$title sub=$sub desc=${md.getString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION)}")
        val dur = md.getLong(MediaMetadata.METADATA_KEY_DURATION)
        val pos = mc.playbackState?.position ?: 0L
        val key = "$title|$sub"
        if (key == shownFor && view != null) return
        Discover.io.execute {
            // Shows often report "S1 E3 · Episode name" as the title and the show as the subtitle: try both.
            val clean = { s: String -> s.replace(Regex("(?i)\\bS\\d+\\s*[:·.-]?\\s*E\\d+\\b.*$"), "").replace(Regex("\\s*\\(\\d{4}\\)$"), "").trim() }
            val names = listOfNotNull(title, sub).map(clean).filter { it.length >= 2 }.distinct()
            val hit = names.firstNotNullOfOrNull { n -> runCatching { Discover.search(c, n, null, null) }.getOrNull() }
            log(c, "lookup $names -> ${hit?.let { "${it.title} (${it.year})" } ?: "no match"}")
            if (hit == null) return@execute
            val it = runCatching { Discover.withPosters(c, listOf(hit)).first() }.getOrDefault(hit)
            val meta = runCatching { Discover.meta(c, it) }.getOrNull()
            val cast = runCatching { Discover.cast(c, it, 4) }.getOrDefault(emptyList())
            main.post {
                if (mc.playbackState?.state != PlaybackState.STATE_PAUSED || movedOn()) return@post
                shownFor = key
                show(c, it, meta, cast, if (title != it.title && !names.first().equals(it.title, true)) title else null, dur, pos)
            }
        }
    }

    private fun show(c0: Context, it: Discover.Item, meta: org.json.JSONObject?, cast: List<String>, episode: String?, dur: Long, pos: Long) {
        val c: Context = KeyRemapService.instance ?: return
        hide()
        val u = minOf(c.resources.displayMetrics.widthPixels, c.resources.displayMetrics.heightPixels) / 720f
        fun px(v: Float) = (v * u).toInt()
        fun tv(s: String, sp: Float, color: Int, bold: Boolean = false, lines: Int = 1) = TextView(c).apply {
            text = s; setTextColor(color); setTextSize(TypedValue.COMPLEX_UNIT_PX, sp * u); maxLines = lines; ellipsize = TextUtils.TruncateAt.END
            typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
        }
        val box = LinearLayout(c).apply {
            setPadding(px(16f), px(16f), px(20f), px(16f))
            background = GradientDrawable().apply { cornerRadius = px(16f).toFloat(); setColor(0xE6101010.toInt()); setStroke(1, 0x26FFFFFF) }
        }
        val img = ImageView(c).apply { scaleType = ImageView.ScaleType.CENTER_CROP; clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() { override fun getOutline(v: View, o: android.graphics.Outline) { o.setRoundRect(0, 0, v.width, v.height, px(8f).toFloat()) } } }
        box.addView(img, LinearLayout.LayoutParams(px(96f), px(144f)).apply { rightMargin = px(16f) })
        Discover.poster(c, it.poster, img, "w185")
        val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        col.addView(tv(it.title + (it.year.takeIf { y -> y.isNotBlank() }?.let { y -> "  ($y)" } ?: ""), 20f, Color.WHITE, bold = true))
        episode?.let { e -> col.addView(tv(e, 13f, 0xB3FFFFFF.toInt())) }
        val genres = meta?.optJSONArray("genres")?.let { a -> (0 until minOf(3, a.length())).map { a.getJSONObject(it).optString("name") } } ?: emptyList()
        val runtime = meta?.optInt("runtime")?.takeIf { r -> r > 0 }?.let { r -> "${r / 60}h ${r % 60}m".removePrefix("0h ") }
        val facts = listOfNotNull(it.rating.takeIf { r -> r > 0 }?.let { r -> "★ %.1f".format(r) }, genres.joinToString(", ").ifBlank { null }, runtime).joinToString("  ·  ")
        if (facts.isNotBlank()) col.addView(tv(facts, 13f, 0xFF9FD356.toInt()).apply { setPadding(0, px(4f), 0, 0) })
        val about = meta?.optString("tagline")?.takeIf { t -> t.isNotBlank() } ?: it.overview
        if (about.isNotBlank()) col.addView(tv(about, 13f, 0xD9FFFFFF.toInt(), lines = 3).apply { setPadding(0, px(8f), 0, 0) })
        if (cast.isNotEmpty()) col.addView(tv("With " + cast.joinToString(", "), 12f, 0x99FFFFFF.toInt(), lines = 2).apply { setPadding(0, px(8f), 0, 0) })
        if (dur > 60_000 && pos in 1 until dur) {
            val left = dur - pos
            val ends = java.text.SimpleDateFormat(if (android.text.format.DateFormat.is24HourFormat(c)) "HH:mm" else "h:mm a", java.util.Locale.ENGLISH)
                .format(java.util.Date(System.currentTimeMillis() + left))
            col.addView(tv("${left / 60_000} min left  ·  ends at $ends", 12f, 0x99FFFFFF.toInt()).apply { setPadding(0, px(8f), 0, 0) })
        }
        box.addView(col, LinearLayout.LayoutParams(px(380f), ViewGroup.LayoutParams.WRAP_CONTENT))
        val root = FrameLayout(c).apply { addView(box); alpha = 0f; setPadding(0, px(40f), px(40f), 0) }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.END }
        runCatching { c.getSystemService(WindowManager::class.java).addView(root, lp); L.hook(root); view = root }
        root.translationY = -px(16f).toFloat()
        root.animate().alpha(1f).translationY(0f).setDuration(260).start()
    }
}

/**
 * "Sleep after this": the projector goes to standby when the movie / episode / video playing now ends — when the
 * player stops, closes, reaches the end, or moves on to the next title (autoplay). A plain pause mid-way doesn't count.
 * Backed by a timer for the time left + 5 min, in case the player doesn't say it ended.
 */
object SleepAfter {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var pkg: String? = null
    @Volatile private var title: String? = null

    fun armed() = pkg != null
    fun armedTitle() = title

    private fun titleOf(m: MediaMetadata?) = m?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE) ?: m?.getString(MediaMetadata.METADATA_KEY_TITLE)

    /** Returns what it will sleep after, or an error. */
    fun arm(c: Context): Pair<Boolean, String> {
        val mc = PauseCard.sessions().firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: PauseCard.sessions().firstOrNull { it.playbackState?.state == PlaybackState.STATE_PAUSED && it.metadata != null }
            ?: return false to "Nothing is playing"
        pkg = mc.packageName; title = titleOf(mc.metadata) ?: Discover.label(c, mc.packageName) ?: "this"
        val dur = mc.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val pos = mc.playbackState?.position ?: 0L
        val left = if (dur > 60_000 && pos in 0 until dur) (dur - pos) / 60_000 else -1
        // Safety net: sleep anyway a little after it should have ended (or in 3 h if the length is unknown).
        SleepTimer.set(c, if (left >= 0) (left + 5).toInt() else 180)
        Store.prefs(c).edit().putInt("sleep_choice", -1).apply()
        PauseCard.log(c, "sleep after: $pkg '$title' left=${left}m")
        return true to (title!! + if (left >= 0) " (about $left min left)" else "")
    }

    fun cancel() { pkg = null; title = null }

    private fun fire(c: Context, why: String) {
        if (pkg == null) return
        PauseCard.log(c, "sleep after: $why")
        cancel(); SleepTimer.cancel(c)
        main.postDelayed({ SleepTimer.sleepNow(c.applicationContext) }, 1500)
    }

    fun state(c: Context, mc: MediaController, s: PlaybackState?) {
        if (mc.packageName != pkg) return
        when (s?.state) {
            PlaybackState.STATE_STOPPED, PlaybackState.STATE_NONE, PlaybackState.STATE_ERROR,
            PlaybackState.STATE_SKIPPING_TO_NEXT -> fire(c, "player stopped (${s.state})")
            PlaybackState.STATE_PAUSED -> {
                val dur = mc.metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
                if (dur > 60_000 && s.position >= dur - 20_000) fire(c, "paused at the end")
            }
            else -> {}
        }
    }

    fun meta(c: Context, mc: MediaController, m: MediaMetadata?) {
        if (mc.packageName != pkg) return
        val t = titleOf(m) ?: return
        if (title != null && t != title) fire(c, "next title started: $t")
    }

    fun gone(c: Context, p: String) { if (p == pkg) fire(c, "player closed") }
}
