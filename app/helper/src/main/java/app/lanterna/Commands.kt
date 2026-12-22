package app.lanterna

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import kotlin.math.max
import kotlin.math.min

/**
 * Turns a transcript into an action. Built to forgive accent/recogniser near-misses:
 * keyword rules first (HDMI, volume, sleep, settings pages…), then a fuzzy match against the
 * English names of installed apps plus a few aliases ("YouTube" -> SmartTube).
 */
object Commands {
    class Cmd(val description: String, val run: () -> String?)

    /** Shown in the Voice screen. */
    val EXAMPLES = listOf(
        "open YouTube  ·  open Artemis  ·  open Nuvio  (any app by name)",
        "search YouTube for lofi beats  ·  play cricket highlights on YouTube",
        "search TizenTube for cooking  ·  search the web for weather  ·  open wikipedia dot org",
        "play Dune  ·  watch The Bear  ·  open Interstellar in Nuvio  ·  continue Jailer",
        "pause  ·  play  ·  next episode  ·  previous",
        "HDMI one  ·  HDMI two  ·  input source",
        "volume up  ·  volume down  ·  volume 30  ·  mute  ·  unmute",
        "sleep in 30 minutes  ·  sleep after this episode  ·  cancel sleep timer  ·  sleep now",
        "picture mode  ·  keystone  ·  brightness  ·  iris  ·  zoom  ·  sound output  ·  sound mode",
        "Wi-Fi  ·  Bluetooth  ·  screen mirroring  ·  file manager",
        "go home  ·  go back  ·  quick panel  ·  settings",
    )

    private val ALIASES = mapOf(
        "youtube" to "org.smarttube.stable", "you tube" to "org.smarttube.stable", "smart tube" to "org.smarttube.stable",
        "artemis" to "com.limelight.noir", "moonlight" to "com.limelight.noir", "game streaming" to "com.limelight.noir",
        "pc games" to "com.limelight.noir", "stream games" to "com.limelight.noir",
        "nuvio" to "com.nuvio.tv", "new view" to "com.nuvio.tv", "nu view" to "com.nuvio.tv", "movies" to "com.nuvio.tv", "stremio" to "com.nuvio.tv",
        "tizen tube" to "io.gh.reisxd.tizentube.cobalt", "tizentube" to "io.gh.reisxd.tizentube.cobalt", "youtube tv" to "io.gh.reisxd.tizentube.cobalt",
        "tv bro" to "com.phlox.tvwebbrowser", "browser" to "com.phlox.tvwebbrowser", "web browser" to "com.phlox.tvwebbrowser",
        "local send" to "org.localsend.localsend_app", "send files" to "org.localsend.localsend_app",
        "flicky" to "app.flicky", "app store" to "app.flicky", "obtainium" to "dev.imranr.obtainium", "update apps" to "dev.imranr.obtainium",
    )

    private val NUM = mapOf(
        "zero" to 0, "one" to 1, "won" to 1, "two" to 2, "to" to 2, "too" to 2, "three" to 3, "four" to 4, "five" to 5,
        "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10, "fifteen" to 15, "twenty" to 20,
        "thirty" to 30, "forty" to 40, "fourty" to 40, "fifty" to 50, "sixty" to 60, "seventy" to 70,
        "eighty" to 80, "ninety" to 90, "hundred" to 100, "half" to 30,
    )

    /**
     * Lower-case, strip punctuation, and fold sound-alikes heard in real recordings (accented English through the
     * remote's mic) onto the words commands look for.
     */
    fun normalize(s: String): String = s
        .replace(Regex("([a-z])([A-Z])"), "$1 $2") // online Whisper can glue words: "OpenSmartTube"
        .lowercase()
        .replace(Regex("^(please)?(open|launch|start|play|watch|show)(?=[a-z])"), "$1$2 ")
        .replace(Regex("[^a-z0-9 ]"), " ")
        .replace(Regex("\\s+"), " ").trim()
        .replace(Regex("\\b(h ?d ?m ?i|h ?d ?mi|hd ?mi|hdm|htmi|hdmy|hdm my|h d am i|edm i|h dmi)\\b"), "hdmi")
        .replace(Regex("\\bhdm ?([12])\\b"), "hdmi $1")
        .replace(Regex("\\b(wi ?fi|why ?fi|wai ?fai|wave thing|way fade|wave fi|wi fight)\\b"), "wifi")
        .replace(Regex("\\b(cancer|cancels|council)\\b"), "cancel")
        .replace(Regex("\\b(banner|panal|pannel|paneled|planner)\\b"), "panel")
        .replace(Regex("\\b(ultimus|artimis|artemus|art miss|altamis|altemis|artamis)\\b"), "artemis")
        .replace(Regex("\\b(blue tooth|bluetoot)\\b"), "bluetooth")
        .replace(Regex("\\s+"), " ").trim()

    /** First number in the text ("thirty five" -> 35, "45" -> 45). */
    private fun number(words: List<String>): Int? {
        words.firstOrNull { it.toIntOrNull() != null }?.let { return it.toInt() }
        var total: Int? = null
        for (w in words) {
            val n = NUM[w] ?: if (total != null) break else continue
            if (w == "to" || w == "too") { if (total == null) continue else break }
            total = (total ?: 0) + n
        }
        return total
    }

    private fun has(t: String, vararg any: String) = any.any { Regex("\\b${Regex.escape(it)}\\b").containsMatchIn(t) }

    fun match(c: Context, raw: String): Cmd? {
        val t = nuvioWords(normalize(raw))
        val w = t.split(' ')
        val svc = KeyRemapService.instance
        fun shortcut(id: String, desc: String) = Shortcuts.find(c, id)?.let { s -> Cmd(desc) { s.launch(c) } }

        // --- playback (exact phrases only, so "play dune" still means a title)
        when (t.removePrefix("please ")) {
            "pause", "pause it", "pause the video", "stop" -> return Cmd("Pause") { Media.key(c, 127); null }
            "play", "resume", "play it", "continue", "unpause" -> return Cmd("Play") { Media.key(c, 126); null }
            "next", "next episode", "skip", "next video", "next one" -> return Cmd("Next") { Media.key(c, 87); null }
            "previous", "previous episode", "go back one", "last one" -> return Cmd("Previous") { Media.key(c, 88); null }
        }

        // --- "pick something for me", "suggest a funny movie under two hours", "what should we watch tonight"
        run {
            val r = Regex("^(?:please |can you |could you )?(?:(?:pick|choose|suggest|recommend)(?: me| us| for me| for us)?(?: something| anything| a movie| a film| a show| a series| some movies| some shows)?|what should (?:i|we) watch|surprise me|i(?: am|'m) in the mood for)(?: (.*))?$")
            val m = r.find(t) ?: return@run
            val rest = (m.groupValues.getOrNull(1) ?: "").removePrefix("for me").removePrefix("for us").trim()
            // "suggest" alone or "recommend lofi on youtube" are other things.
            if (Regex("\\b(?:on|in) (?:youtube|smarttube|tizentube)\\b").containsMatchIn(t)) return@run
            val kind = Regex("\\b(movie|film|show|series)s?\\b").find(t)?.value ?: ""
            val req = listOf(kind.takeIf { it.isNotEmpty() && !rest.contains(it) }, rest).filterNotNull().joinToString(" ").trim()
            return Cmd("Picking " + (req.ifBlank { "something" }) + "…") { Picker.open(c, req); null }
        }

        // --- inside apps: YouTube search (SmartTube) and movies/shows (Nuvio). Before the keyword rules,
        // so "play HDMI tutorial on YouTube" searches instead of switching input.
        web(c, t)?.let { return it }
        appSearch(c, t)?.let { return it } // "search X on <any app>" before the YouTube default for plain "search X"
        searchFront(c, t)?.let { return it }
        youtube(c, t)?.let { return it }
        nuvio(c, t, explicitOnly = true)?.let { return it }

        // --- inputs
        if (has(t, "hdmi", "input", "source")) {
            val after = if (has(t, "hdmi")) t.substringAfter("hdmi").trim().split(' ') else w
            return when (after.firstOrNull()?.let { NUM[it] ?: it.toIntOrNull() }) {
                1 -> shortcut("hdmi1", "Switching to HDMI 1")
                2 -> shortcut("hdmi2", "Switching to HDMI 2")
                else -> shortcut("inputs", "Opening input sources")
            }
        }

        // --- volume
        val am = c.getSystemService(AudioManager::class.java)
        val music = AudioManager.STREAM_MUSIC
        if (has(t, "unmute", "un mute", "sound on")) return Cmd("Unmuting") { am.adjustStreamVolume(music, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI); null }
        if (has(t, "mute", "silence", "sound off")) return Cmd("Muting") { am.adjustStreamVolume(music, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI); null }
        if (has(t, "volume", "louder", "quieter", "softer")) {
            val n = number(w)
            val maxV = am.getStreamMaxVolume(music)
            return when {
                n != null && !has(t, "up", "down") -> {
                    val pct = n.coerceIn(0, 100)
                    Cmd("Volume $pct") { am.setStreamVolume(music, pct * maxV / 100, AudioManager.FLAG_SHOW_UI); null }
                }
                has(t, "down", "lower", "decrease", "reduce", "quieter", "softer", "less") ->
                    Cmd("Volume down") { repeat(max(1, (n ?: 5) * maxV / 100)) { am.adjustStreamVolume(music, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI) }; null }
                else ->
                    Cmd("Volume up") { repeat(max(1, (n ?: 5) * maxV / 100)) { am.adjustStreamVolume(music, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI) }; null }
            }
        }

        // --- sleep
        if (has(t, "sleep", "sleeping", "timer", "turn off", "switch off") && Regex("\\bafter (?:this|the|it)\\b|\\bwhen (?:this|it) (?:ends|finishes|is over)\\b").containsMatchIn(t))
            return Cmd("Sleep after this") { val (ok, msg) = SleepAfter.arm(c); if (ok) "Sleeping after $msg" else msg }
        if (has(t, "sleep", "sleeping", "timer")) {
            if (has(t, "cancel", "stop", "off", "remove", "clear") && !has(t, "now")) return Cmd("Sleep timer off") { SleepTimer.cancel(c); SleepAfter.cancel(); null }
            val n = number(w)
            if (n != null) {
                val mins = if (has(t, "hour", "hours")) n * 60 else n
                if (mins in 1..600) return Cmd("Sleeping in $mins minutes") { SleepTimer.set(c, mins); null }
            }
            if (has(t, "now", "go to sleep")) return Cmd("Going to sleep") { SleepTimer.sleepNow(c); null }
            return shortcut("quick_panel", "Opening the quick panel (sleep timer)")
        }
        if (has(t, "turn off", "switch off", "power off", "shut down", "shutdown")) return Cmd("Going to sleep") { SleepTimer.sleepNow(c); null }

        // --- navigation
        if (has(t, "go home", "home screen") || t == "home") return Cmd("Going home") {
            c.startActivity(Intent(c, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); null
        }
        if (has(t, "go back") || t == "back") return Cmd("Going back") {
            if (svc?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) == true) null else "Back failed"
        }
        if (has(t, "quick panel", "control panel", "quick settings", "panel")) return shortcut("quick_panel", "Opening the quick panel")

        // --- XGIMI pages (only explicit words; auto-correct moves the picture, so it needs "auto")
        if (has(t, "auto keystone", "auto correct", "autocorrect", "auto correction", "correct the picture", "fix the picture"))
            return shortcut("auto_keystone", "Auto-correcting the picture")
        if (has(t, "picture mode", "image mode", "picture", "movie mode", "game mode")) return shortcut("picture_mode", "Opening picture mode")
        if (has(t, "keystone", "key stone", "corners", "corner")) return shortcut("keystone", "Opening keystone")
        if (has(t, "iris", "aperture")) return shortcut("iris", "Opening iris")
        if (has(t, "brightness", "bright", "brighter", "darker")) return shortcut("brightness", "Opening brightness")
        if (has(t, "tilt shift", "lens shift", "zoom", "screen size", "bigger", "smaller")) return shortcut("zoom", "Opening tilt shift")
        if (has(t, "xgimi menu", "quick menu", "xgimi quick")) return shortcut("xgimi_quick", "Opening XGIMI quick menu")
        if (has(t, "sound output", "speaker", "speakers", "audio output", "arc")) return shortcut("sound_output", "Opening sound output")
        if (has(t, "sound mode", "sound effect", "sound effects", "audio mode")) return shortcut("sound_effects", "Opening sound modes")
        if (has(t, "wifi", "network", "internet")) return shortcut("wifi", "Opening Wi-Fi")
        if (has(t, "bluetooth", "blue tooth", "headphones", "pair")) return shortcut("bluetooth", "Opening Bluetooth")
        if (has(t, "mirror", "mirroring", "cast", "casting", "screen share")) return shortcut("mirroring", "Opening screen mirroring")
        if (has(t, "file manager", "files", "usb", "pen drive")) return shortcut("files", "Opening File Manager")
        if (has(t, "about", "system info")) return shortcut("system_info", "Opening About")
        if (has(t, "settings", "setting", "menu")) return shortcut("xgimi_settings", "Opening settings")

        // --- apps
        val query = t.replace(Regex("^(please )?(open|launch|start|play|run|go to|show|switch to|watch)( the)?( app)? "), "").trim()
        // Not an app → treat "play/watch/open/continue X" as a movie or show.
        return appCmd(c, query) ?: bareSearch(c, t) ?: nuvio(c, t, explicitOnly = false)
    }

    private const val YT = "(?:youtube|you tube|smart tube|smarttube|youtub)"
    private const val NV = "(?:nuvio|nuvo|novio|new view|nu view|no view|noview|stremio)"
    private const val VERB = "(?:search(?: for)?|find|look up|look for|play|watch|show me|show|put on|open|resume|continue(?: watching)?)"

    private fun youtube(c: Context, t: String): Cmd? {
        val q = (Regex("^(?:please )?(?:$VERB )?(?:on |in )?$YT(?: for| search)? (.+)$").find(t)
            ?: Regex("^(?:please )?$VERB (.+?) (?:on|in|from|with|using|via) $YT$").find(t)
            ?: Regex("^(?:please )?search(?: for)? (.+)$").find(t).takeUnless { NV.toRegex().containsMatchIn(t) })
            ?.groupValues?.get(1)?.trim()?.removeSuffix(" videos")?.removeSuffix(" video")
            ?.takeUnless { it.isBlank() || it == "app" } ?: return null
        // The YouTube app on screen wins (TizenTube open → search there, not in the default SmartTube).
        val pkg = frontApp(c)?.takeIf { it in AppActions.youtubeApps(c) } ?: AppActions.youtubeApp(c) ?: return null
        return Cmd("Searching ${AppActions.label(c, pkg)} for “$q”") { AppActions.search(c, pkg, q) }
    }

    /** "search the web for X", "google X", "open wikipedia dot org": the browser chosen in Settings → App actions. */
    private fun web(c: Context, t: String): Cmd? {
        Regex("^(?:please )?(?:search the web for|search the internet for|google|search google for|web search(?: for)?) (.+)$").find(t)?.let { m ->
            val q = m.groupValues[1].trim()
            if (AppActions.browser(c) == null) return null
            return Cmd("Searching the web for “$q”") { AppActions.webSearch(c, q) }
        }
        Regex("^(?:please )?(?:open|go to|visit) (?:the )?(?:website )?([a-z0-9-]+(?: [a-z0-9-]+)?) (?:dot )?(com|org|in|net|io|co|tv|app|dev|edu|gov)(?: (in|uk))?$").find(t)?.let { m ->
            val host = m.groupValues[1].replace(" ", "") + "." + m.groupValues[2] + (m.groupValues[3].ifEmpty { null }?.let { ".$it" } ?: "")
            if (AppActions.browser(c) == null) return null
            return Cmd("Opening $host") { AppActions.openSite(c, host) }
        }
        return null
    }

    /**
     * Search inside ANY installed app that supports it (Settings → App actions):
     * "search tizentube for cooking", "cricket highlights on tizentube", "find jazz in vlc".
     */
    /** The app on screen right now (not Lanterna itself), from the key service. */
    /** SelfTest only: pretend this app is in front ("" = Home). */
    @Volatile var fakeFront: String? = null

    fun frontApp(c: Context): String? {
        fakeFront?.let { return it.ifEmpty { null } }
        // The windows on screen now, top first: the first app window that isn't a keyboard, the system bars or one of
        // ours. Lanterna's Home on top means no app is in front. The last window event is only the fallback: keyboards,
        // XGIMI menus and our own overlays raise those too, which left "search" going to TV Bro or YouTube by mistake.
        val svc = KeyRemapService.instance
        val live = runCatching {
            svc?.windows?.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                ?.mapNotNull { w -> runCatching { w.root?.packageName?.toString() }.getOrNull() }
                ?.let { pkgs ->
                    // Only our own windows (Home is full-screen, so nothing below it is listed): no app in front.
                    if (pkgs.isNotEmpty() && pkgs.all { it == c.packageName }) return null
                    pkgs.firstOrNull { it != c.packageName && it !in setOf("com.android.systemui", "com.xgimi.systemui", "com.android.newsettings") && !Keyboards.isIme(c, it) }
                }
        }.getOrNull()
        return (live ?: LightSaver.front)?.takeIf { it != c.packageName && !Keyboards.isIme(c, it) && Apps.launchIntent(c, it) != null }
    }

    /**
     * No verb heard (the start of "search …" often gets clipped while the remote's mic switches on): in Nuvio or a
     * YouTube app, a bare phrase is something to find there.
     */
    private fun bareSearch(c: Context, t: String): Cmd? {
        if (Regex("^(?:please )?(?:open|launch|start|play|run|go to|show|switch to|watch|continue|resume)\\b").containsMatchIn(t)) return null
        val front = frontApp(c) ?: return null
        if (front == "com.nuvio.tv") return nuvio(c, "search $t in nuvio", explicitOnly = true)
        if (front in AppActions.youtubeApps(c)) return Cmd("Searching ${AppActions.label(c, front)} for “$t”") { AppActions.search(c, front, t) }
        return null
    }

    /** "search X" with no app named: search inside the app on screen, if it supports search. */
    private fun searchFront(c: Context, t: String): Cmd? {
        val q = Regex("^(?:please )?(?:search|find|look up|look for)(?: for)? (.+)$").find(t)?.groupValues?.get(1)?.trim() ?: return null
        if (NV.toRegex().containsMatchIn(t)) return null // "… in nuvio": the Nuvio rule, whatever is on screen
        val front = frontApp(c)
        if (front == "com.nuvio.tv") return nuvio(c, "search $q in nuvio", explicitOnly = true) // Nuvio on screen: find the title there
        val pkg = front?.takeIf { AppActions.canSearch(c, it) } ?: return null
        return Cmd("Searching ${AppActions.label(c, pkg)} for “$q”") { AppActions.search(c, pkg, q) }
    }

    /**
     * How Whisper hears "in Nuvio" (voice log 2026-11-26: "with NoView", "in New York", "in No View", "Inuvio"):
     * rewritten to "in nuvio" before any rule runs, so a plain-"search" rule can't send it to YouTube.
     */
    private fun nuvioWords(t0: String): String =
        t0.replace(Regex("^(?:socho|sorch|sarch|serch|surch|sach|sotch) "), "search ")   // "Socho, Monkey Man" (voice log 12-22)
            .replace(Regex("\\b(?:i ?n ?nuvio|inuvio|innuvio|inovio|in novio)\\b"), "in nuvio")
            .replace(Regex(" (?:on|in|from|with|using|via) (?:no ?view|new ?york|new ?view|nu ?view|nubio|novio|nowyo|new ?you|nu ?you|new ?yo)$"), " in nuvio")
            .let(::fuzzyNuvio)

    private fun appSearch(c: Context, t: String): Cmd? {
        val pairs = listOfNotNull(
            Regex("^(?:please )?(?:search|find|look up|look for)(?: for)? (.+?) (?:on|in|with|using) (.+)$").find(t)?.let { it.groupValues[1] to it.groupValues[2] },
            Regex("^(?:please )?(?:search|find)(?: on| in)? (.+?) for (.+)$").find(t)?.let { it.groupValues[2] to it.groupValues[1] },
            Regex("^(?:please )?(?:play|watch|show me|put on) (.+?) (?:on|in|with|using) (.+)$").find(t)?.let { it.groupValues[1] to it.groupValues[2] },
            Regex("^(.+?) (?:on|in) (.+)$").find(t)?.let { it.groupValues[1] to it.groupValues[2] }, // "4k 60fps in tizentube"
        )
        for ((q, appName) in pairs) {
            val pkg = resolveApp(c, appName.trim()) ?: continue
            if (pkg == "com.nuvio.tv" || q.isBlank()) continue // Nuvio: title lookup handles it
            if (!AppActions.canSearch(c, pkg)) continue
            return Cmd("Searching ${AppActions.label(c, pkg)} for “${q.trim()}”") { AppActions.search(c, pkg, q.trim()) }
        }
        return null
    }

    /** Installed app whose name (or alias) closely matches [name], or null. */
    private fun resolveApp(c: Context, name: String): String? {
        // "YouTube" means whichever YouTube app is on screen (TizenTube open → TizenTube), else the default (SmartTube).
        if (Regex("^(?:youtube|you tube|youtub)$").matches(name.trim())) {
            frontApp(c)?.takeIf { it in AppActions.youtubeApps(c) }?.let { return it }
            AppActions.youtubeApp(c)?.let { return it }
        }
        val apps = Apps.list(c).toMap()
        val cands = mutableListOf<Pair<String, String>>()
        ALIASES.forEach { (k, pkg) -> if (pkg in apps) cands += k to pkg }
        AppActions.youtubeApp(c)?.let { yt -> listOf("youtube", "you tube").forEach { cands += it to yt } }
        apps.forEach { (pkg, label) -> cands += normalize(label) to pkg }
        val (pkg, score) = cands.map { (n, pkg) -> pkg to ratio(name.replace(" ", ""), n.replace(" ", "")) }.maxByOrNull { it.second } ?: return null
        return pkg.takeIf { score >= 0.72 }
    }

    /**
     * Whisper rarely spells Nuvio right ("Nowyo", "No View", "Nubio", "Noview"). After "in/with/on…", a last
     * word or two that starts with n and sounds close to "nuvio" (≥0.4; netflix/news/now score ≤0.3) becomes "in nuvio".
     */
    private fun fuzzyNuvio(t: String): String {
        val m = Regex("^(.+) (?:on|in|from|with|using|via) (\\S+(?: \\S+)?)$").find(t) ?: return t
        val w = m.groupValues[2].replace(" ", "")
        if (!w.startsWith("n") || w.length < 4 || w.length > 8) return t
        val score = 1.0 - lev(w, "nuvio").toDouble() / max(w.length, 5)
        return if (score >= 0.4) m.groupValues[1] + " in nuvio" else t
    }

    /** "play Dune", "watch the bear series", "open interstellar in nuvio" → that title's page in Nuvio. */
    private fun nuvio(c: Context, t0: String, explicitOnly: Boolean): Cmd? {
        // Whisper glues "in Nuvio" ("Inuvio") and adds filler ("… and play it").
        val t = t0.replace(Regex("\\b(?:i ?n ?nuvio|inuvio|innuvio|inovio|in novio)\\b"), "in nuvio")
            .replace(Regex(" and (?:play|open|watch) it\\b"), "")
            .replace(Regex("^(?:pleo|plea|pley|plei|pray|played|plays|playing)\\b"), "play") // misheard "play"
            .replace(Regex("\\s+"), " ").trim()
            .let(::fuzzyNuvio)
        var q = (Regex("^(?:please )?(?:$VERB )?(?:on |in )?$NV(?: for)? (.+)$").find(t)
            ?: Regex("^(?:please )?(?:$VERB )?(.+?) (?:(?:on|in|from|with|using|via) )?$NV$").find(t)
            ?: if (explicitOnly) null else Regex("^(?:please )?$VERB (.+)$").find(t))
            ?.groupValues?.get(1)?.trim()?.removePrefix("the movie ")?.removePrefix("the show ") ?: return null
        if (q.isBlank() || q == "app" || Regex("^$VERB$").matches(q)) return null // "open nuvio" = the app
        if (Discover.tmdbKey(c).isEmpty() || Discover.player(c) == null) return null
        val kind = when {
            Regex(" (movie|film)$").containsMatchIn(q) -> "movie"
            Regex(" (show|series|tv show|season)$").containsMatchIn(q) -> "series"
            else -> null
        }
        q = q.replace(Regex(" (movie|film|tv show|show|series|season)$"), "").trim()
        if (q.isBlank()) return null
        return Cmd("Finding “$q”") {
            Thread {
                val item = runCatching { Discover.findTitle(c, q, kind) }.getOrNull()
                    ?: if (CloudSpeech.smartReady(c)) CloudSpeech.fixTitle(c, q)?.let { t -> runCatching { Discover.findTitle(c, t, kind) }.getOrNull() } else null
                if (item == null) Voice.say(c, "Couldn't find “$q”", "Try saying it a different way", ok = false)
                else {
                    val err = Discover.openTitle(c, item)
                    if (err != null) Voice.say(c, item.title, err, ok = false)
                    else Voice.say(c, item.title, "Opening in ${Discover.playerName(c)}" + (item.sub.takeIf { it.length == 4 }?.let { " · $it" } ?: ""))
                }
            }.start(); null
        }
    }

    private fun appCmd(c: Context, q: String): Cmd? {
        if (q.isEmpty()) return null
        val apps = Apps.list(c).toMap() // pkg -> English display name
        val candidates = mutableListOf<Pair<String, String>>() // (spoken form, pkg)
        ALIASES.forEach { (k, pkg) -> if (pkg in apps && k !in setOf("youtube", "you tube")) candidates += k to pkg }
        AppActions.youtubeApp(c)?.let { yt -> listOf("youtube", "you tube").forEach { candidates += it to yt } }
        apps.forEach { (pkg, label) -> candidates += normalize(label) to pkg }
        var best: Pair<String, Double>? = null
        for ((name, pkg) in candidates) {
            val score = similarity(q, name)
            if (best == null || score > best.second) best = pkg to score
        }
        val (pkg, score) = best ?: return null
        if (score < 0.6) return null
        val label = apps[pkg] ?: pkg
        return Cmd("Opening $label") { Actions.run(c, Action("app", pkg)) }
    }

    /** Best of: whole-string similarity, and best window of the query the same length as the name. */
    private fun similarity(q: String, name: String): Double {
        val a = q.replace(" ", ""); val b = name.replace(" ", "")
        if (a.isEmpty() || b.isEmpty()) return 0.0
        var best = ratio(a, b)
        val qw = q.split(' '); val nw = name.split(' ').size
        for (i in 0..max(0, qw.size - nw)) {
            val win = qw.subList(i, min(qw.size, i + nw)).joinToString("")
            best = max(best, ratio(win, b))
        }
        return best
    }

    private fun ratio(a: String, b: String): Double = 1.0 - lev(a, b).toDouble() / max(a.length, b.length)

    private fun lev(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1); cur[0] = i
            for (j in 1..b.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            prev = cur
        }
        return prev[b.length]
    }
}
