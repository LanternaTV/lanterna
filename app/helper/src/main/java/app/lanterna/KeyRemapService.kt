package app.lanterna

import android.accessibilityservice.AccessibilityService
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

/**
 * Remote-button remapper. canRetrieveWindowContent is on only so the phone remote can type into the focused text box.
 * A remapped button is consumed: its short press runs rule.short, holding it for LONG_MS runs rule.long.
 * Buttons without a rule pass through untouched. POWER (and anything the firmware eats first) never arrives here.
 */
class KeyRemapService : AccessibilityService() {
    companion object {
        @Volatile var instance: KeyRemapService? = null
        /** Set while our own key-capture screens are open, so they see the raw buttons. */
        @Volatile var passThrough = false
        /**
         * Set while a key-capture screen is open (Change a button, Try your buttons). Gets every key first; true =
         * taken, so the button doesn't also do its normal job (Home, Settings, Source… would leave the screen).
         * Called on the main thread.
         */
        @Volatile var capture: ((KeyEvent) -> Boolean)? = null
        const val LONG_MS = 600L
        const val PAUSED = "remap_paused"
    }

    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var voiceKeysUntil = 0L
    private var rules: Map<Int, KeyRule> = emptyMap()
    private val pendingLong = HashMap<Int, Runnable>()
    private val longFired = HashSet<Int>()

    override fun onServiceConnected() {
        runCatching { Diagnostics.load(this) }
        instance = this
        Thread { runCatching { LocalAdb.cleanUp(this) } }.start() // ADB left on by a crashed run → off
        runCatching { StartOnHome.maybeStart(this) } // start-up hand-off, if the boot task didn't get to it
        runCatching { Rules.seedDefaults(this); Rules.seedShortcutKey(this); Rules.seedPictureLongPress(this) }
        runCatching { reload() }
        // Load the English voice model early so the first press is quick.
        if (Voice.enabled(this) && Speech.keepLoaded(this) && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED)
            Speech.warm(this)
        registerReceiver(wake, android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_ON))
        runCatching { PhoneRemote.start(this) }
        runCatching { LightSaver.start(this) }
        runCatching { PauseCard.start(this) }
    }

    /** "Open last app on power-on" (Home settings): skip home after standby. */
    private val wake = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: android.content.Context, i: android.content.Intent) {
            LightSaver.wake(c)
            if (!HomePrefs.openLastOnWake(c)) return
            val pkg = Recent.lastApp(c) ?: return
            handler.postDelayed({ Actions.run(c, Action("app", pkg)) }, 1500)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Give the voice model's RAM back when the system is short (e.g. heavy 4K playback).
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && !Speech.keepLoaded(this)) Speech.release()
        // Home is in the background (or RAM is tight): drop decoded artwork; it reloads from disk in a moment.
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND || level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) Discover.trimImages()
    }

    fun reload() {
        rules = Rules.load(this)
    }

    /** Never let a bug here crash Lanterna (and with it Home): on any error the key simply passes through. */
    override fun onKeyEvent(e: KeyEvent): Boolean = try { handleKey(e) } catch (t: Throwable) {
        android.util.Log.e("Lanterna", "key handling failed", t); false
    }

    private var swallowUp = -1
    @Volatile private var artemisStream = false
    private val ARTEMIS = "com.limelight.noir"

    private fun handleKey(e: KeyEvent): Boolean {
        // "Help support your model": while it records the remote, every key is recorded and goes nowhere else.
        if (runCatching { ModelInfo.onKey(this, e) }.getOrDefault(false)) return true
        if (e.action == KeyEvent.ACTION_UP) runCatching { ModelInfo.onKeyMoved(this) }
        runCatching { LiveEnglish.onKey(this, e) }   // English over XGIMI Settings: hide while the page moves
        // Picture off (idle timer): the first press only turns the light back on.
        if (e.action == KeyEvent.ACTION_DOWN && LightSaver.isOff) { LightSaver.wake(this); swallowUp = e.keyCode; return true }
        if (e.action == KeyEvent.ACTION_UP && e.keyCode == swallowUp) { swallowUp = -1; return true }
        LightSaver.touch()
        if (e.action == KeyEvent.ACTION_DOWN) { PauseCard.onKey(); Tech.onKey() }
        capture?.let { cb -> if (runCatching { cb(e) }.getOrDefault(false)) return true }
        if (passThrough || Store.prefs(this).getBoolean(PAUSED, false)) return false
        // Voice button: hold to talk (handled before user rules; can be turned off in Voice settings).
        // Diagnostic: every key for 20 s after the voice button (finds who presses keys while you talk).
        if (Voice.isVoiceKey(e.keyCode) && e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) voiceKeysUntil = android.os.SystemClock.uptimeMillis() + 20_000
        if (android.os.SystemClock.uptimeMillis() < voiceKeysUntil) if (Diagnostics.on) runCatching { java.io.File(getExternalFilesDir(null), "voice/keylag.log").appendText(
            "${java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())} KEY ${KeyEvent.keyCodeToString(e.keyCode)} " +
                "action=${e.action} repeat=${e.repeatCount} device=${e.deviceId} source=0x${Integer.toHexString(e.source)} flags=0x${Integer.toHexString(e.flags)} " +
                "front=${LightSaver.front}\n") }
        if (Voice.isVoiceKey(e.keyCode) && Voice.enabled(this)) {
            // Diagnostic: how late this key reached us (Android gives it to the app if we answer after ~0.5 s).
            val lag = android.os.SystemClock.uptimeMillis() - e.eventTime
            if (lag > 150) if (Diagnostics.on) runCatching { java.io.File(getExternalFilesDir(null), "voice/keylag.log").appendText(
                "${java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())} code=${e.keyCode} action=${e.action} repeat=${e.repeatCount} lag=${lag}ms\n") }
            when (e.action) {
                // Posted, not run here: Android gives a key to the app on screen if an accessibility service takes
                // over ~0.5 s to answer, and starting the mic + overlay can take that long. Held-key repeats then
                // leaked into apps (TizenTube moved focus "next, next, next"). Answer at once; start/stop just after.
                KeyEvent.ACTION_DOWN -> if (e.repeatCount == 0) handler.post { Voice.begin(this) }
                KeyEvent.ACTION_UP -> handler.post { Voice.end(this) }
            }
            return true
        }
        // Artemis (game streaming) treats the XGIMI remote as a game controller, so Back went to the PC as the
        // controller's Back button and its own menu never opened. Swap it for a system Back, which Artemis
        // reads as "open the menu". Only while a stream is on screen; deviceId > 0 skips our own injected Back.
        if (e.keyCode == KeyEvent.KEYCODE_BACK && e.deviceId > 0 && artemisStream && LightSaver.front == ARTEMIS) {
            if (e.action == KeyEvent.ACTION_UP && !e.isCanceled) performGlobalAction(GLOBAL_ACTION_BACK)
            return true
        }
        val rule = rules[e.keyCode] ?: return false
        val code = e.keyCode
        when (e.action) {
            KeyEvent.ACTION_DOWN -> if (e.repeatCount == 0) {
                longFired.remove(code)
                rule.long?.let { action ->
                    val r = Runnable { longFired.add(code); Actions.run(this, action, this) }
                    pendingLong[code] = r
                    handler.postDelayed(r, LONG_MS)
                }
            }
            KeyEvent.ACTION_UP -> {
                pendingLong.remove(code)?.let { handler.removeCallbacks(it) }
                if (!longFired.remove(code)) Actions.run(this, rule.short, this)
            }
        }
        return true
    }

    /** `adb shell dumpsys activity service app.lanterna/.KeyRemapService selftest [voice|nuvio|english|home]` */
    override fun dump(fd: java.io.FileDescriptor?, pw: java.io.PrintWriter, args: Array<out String>?) {
        if (args?.firstOrNull() == "selftest") runCatching { SelfTest.run(this, pw, args.drop(1)) }.onFailure { pw.println("FAIL selftest crashed: $it") }
        // `… nettest`: DNS-over-HTTPS lookup + download, voice-pack mirrors (tokens.txt only), USB/Download find+copy.
        else if (args?.firstOrNull() == "nettest") {
            // Runs longer than dumpsys waits: writes to files/nettest.log instead.
            val logFile = java.io.File(getExternalFilesDir(null), "nettest.log").apply { writeText("") }
            val pw = java.io.PrintWriter(java.io.FileWriter(logFile, true), true)
            Thread {
                fun sha(f: java.io.File) = java.security.MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
                val want = VoicePack.FILES.first { it.name == "tokens.txt" }
                runCatching { pw.println("doh github.com -> " + Net.resolve("github.com").joinToString { it.hostAddress ?: "?" }) }.onFailure { pw.println("FAIL doh resolve: $it") }
                runCatching { val r = Net.getViaDoh("https://api.github.com/repos/yuliskov/LeanKeyboard/releases/latest"); val n = r.stream.readBytes().size; r.close(); pw.println("doh api.github.com: HTTP ${r.code}, $n bytes") }.onFailure { pw.println("FAIL doh api: $it") }
                for ((name, base) in VoicePack.sources()) for (doh in listOf(false, true)) runCatching {
                    val r = if (doh) Net.getViaDoh(base + "tokens.txt") else Net.get(base + "tokens.txt")
                    val f = java.io.File(cacheDir, "nettest.txt"); r.stream.use { i -> f.outputStream().use { o -> i.copyTo(o) } }; r.close()
                    pw.println("${if (sha(f) == want.sha256) "PASS" else "FAIL"} $name tokens.txt ${if (doh) "via DoH" else "normal"}: HTTP ${r.code}, ${f.length()} bytes, final host ${r.url.host}"); f.delete()
                }.onFailure { pw.println("FAIL $name ${if (doh) "via DoH" else "normal"}: ${Net.explain(it).title} ($it)") }
                runCatching {
                    val found = Storage.find(this, listOf("tokens.txt", "*.apk"))
                    pw.println("storage found: " + found.joinToString())
                    found.firstOrNull { it.endsWith("/tokens.txt") }?.let { path ->
                        val f = java.io.File(getExternalFilesDir(null), "nettest/tokens.txt")
                        pw.println("${if (Storage.copy(this, path, f) && sha(f) == want.sha256) "PASS" else "FAIL"} copy from storage: ${f.length()} bytes"); f.parentFile?.deleteRecursively()
                    }
                    if (found.any { it.endsWith(".apk") }) pw.println("apps found: " + AppStore.fromStorage(this).joinToString { it.first.name })
                }.onFailure { pw.println("FAIL storage: $it") }
                pw.println("DONE"); pw.close()
            }.start()
            pw.println("nettest started: files/nettest.log")
        }
        // `… maskpage <name.jpg> [window]`: covers private text in files/maskpage/<name.jpg> → files/maskpage/masked-<name.jpg>.
        else if (args?.firstOrNull() == "maskpage" && args.size >= 2) runCatching {
            val d = java.io.File(getExternalFilesDir(null), "maskpage")
            val name = args[1].substringAfterLast('/')
            val bmp = android.graphics.BitmapFactory.decodeFile(java.io.File(d, name).path) ?: return pw.println("FAIL can't read $name")
            val r = PageMask.coverBlocking(this, bmp, args.getOrElse(2) { "" })
            r.picture?.let { pic -> java.io.File(d, "masked-$name").outputStream().use { pic.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, it) } }
            pw.println("$name: ${r.note}" + if (r.picture == null) " (no picture written)" else "")
        }.onFailure { pw.println("FAIL maskpage: $it") }
        else super.dump(fd, pw, args)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED || event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
            runCatching { LiveEnglish.onWindow(this) }
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED || event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
            runCatching { ModelInfo.onWindow(this, if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) event.packageName?.toString() else null, event.className?.toString()) }
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            Media.track(this, event.packageName)
            // App on screen (for "search X" in the current app). Our own voice overlay and quick panel also raise
            // window events; they sit on top of the app, so they must not count as "the app in front".
            val pkg = event.packageName?.toString()
            val cls = event.className?.toString() ?: ""
            val ownOverlay = pkg == packageName && (!(cls.endsWith("Activity") || cls.endsWith("HomeAlias")) || cls.endsWith("QuickPanelActivity"))
            if (pkg != null && !ownOverlay && pkg !in setOf("com.android.systemui", "com.xgimi.systemui") && !Keyboards.isIme(this, pkg)) LightSaver.front = pkg
            // Artemis screens are com.limelight.*; its menu is a plain dialog, which must not end the stream state.
            if (pkg == ARTEMIS && cls.startsWith("com.limelight.")) artemisStream = cls == "com.limelight.Game"
            if (pkg != null && !ownOverlay && pkg != LightSaver.lastEnglishCheck) { LightSaver.lastEnglishCheck = pkg; runCatching { AutoEnglish.onFront(this, pkg) } }
        }
    }
    override fun onInterrupt() {}

    override fun onDestroy() {
        runCatching { unregisterReceiver(wake) }
        runCatching { PhoneRemote.stop() }
        runCatching { LightSaver.stop() }
        instance = null
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
