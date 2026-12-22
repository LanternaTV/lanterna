package app.lanterna

import android.content.Context
import android.content.Intent
import java.io.PrintWriter

/**
 * Checks run on the projector after every install (scripts/selftest.sh), without touching the screen:
 *   adb shell dumpsys activity service app.lanterna/.KeyRemapService selftest
 * Only the shell can call dumpsys (it needs the DUMP permission), so nothing else can start these.
 * Voice phrases come from real use (voice.log); each runs through the command rules with a pretend app in front,
 * and only the chosen action is checked: nothing is executed.
 */
object SelfTest {
    private class Case(val front: String?, val said: String, val expect: Regex, val why: String)

    private const val NUVIO = "com.nuvio.tv"
    private const val SMART = "org.smarttube.stable"
    private const val TIZEN = "io.gh.reisxd.tizentube.cobalt"
    private const val TVBRO = "com.phlox.tvwebbrowser"
    private const val KEYBOARD = "org.liskovsoft.androidtv.rukeyboard"

    private fun voiceCases(c: Context): List<Case> {
        val yt = Regex("^Searching (SmartTube|TizenTube)")
        return listOfNotNull(
            // From Home: Nuvio by name, as Whisper hears it
            Case(null, "Search Monkey Man in Nuvio", Regex("^Finding “monkey man”$"), "named app"),
            Case(null, "Search Monkey Man in New You", Regex("^Finding “monkey man”$"), "voice log 12-22: Nuvio heard as New You"),
            Case(null, "Socho, Monkey Man in New York", Regex("^Finding “monkey man”$"), "voice log 12-22: Search heard as Socho"),
            Case(null, "Search Avatar the Way of Water in NuView", Regex("^Finding “avatar the way of water”$"), "voice log 12-22"),
            Case(null, "play dune in no view", Regex("^Finding “dune”$"), "voice log 11-26"),
            // Inside Nuvio: searches stay in Nuvio, never YouTube
            Case(NUVIO, "Search Monkey Man", Regex("^Finding “monkey man”$"), "search in the app on screen"),
            Case(NUVIO, "Dune", Regex("^Finding “dune”$"), "search word clipped"),
            Case(NUVIO, "search succession", Regex("^Finding “succession”$"), "second search in Nuvio"),
            // Inside a YouTube app: that app
            Case(TIZEN, "search cooking", Regex("^Searching TizenTube for “cooking”$"), "TizenTube on screen"),
            Case(TIZEN, "cricket highlights", Regex("^Searching TizenTube for “cricket highlights”$"), "search word clipped in TizenTube"),
            Case(SMART, "search lofi beats", Regex("^Searching SmartTube for “lofi beats”$"), "SmartTube on screen"),
            // From Home, plain search: YouTube by default, never TV Bro
            Case(null, "search weather", yt, "Home: no stale browser"),
            Case(TVBRO, "search weather", Regex("^Searching TV Bro for “weather”$"), "TV Bro on screen"),
            Case(null, "play cricket highlights on youtube", yt, "YouTube by name"),
            // Commands keep working everywhere
            Case(NUVIO, "pause", Regex("^Pause$"), "playback"),
            Case(NUVIO, "volume 20", Regex("^Volume 20$"), "volume"),
            Case(TIZEN, "go home", Regex("^Going home$"), "navigation"),
            Case(null, "hdmi 1", Regex("^Switching to HDMI 1$"), "input"),
            Case(null, "sleep in 30 minutes", Regex("^Sleeping in 30 minutes$"), "sleep"),
            Case(NUVIO, "open smarttube", Regex("^Opening SmartTube$"), "open app from inside another"),
        ).filter { k -> k.front == null || Apps.launchIntent(c, k.front) != null }
    }

    private val words = listOf(
        "白平衡" to "White balance", "白平衝" to "White balance", "降嗓" to "Noise reduction", "内置扬声器" to "Built-in speaker",
"墙面颜色适配" to "Wall colour matching", "抗彩虹效应" to "Rainbow effect reduction", "检测更新" to "Check for updates", "快捷键1" to "Shortcut key 1",
        "HDMI2設置" to "HDMI 2 settings", "已達接" to "Connected", "图橡楼式" to "Picture mode", "更多网络設置" to "More network settings",
        "焦与移轴" to "Focus & lens shift", "光学变焦" to "Optical zoom", "蓝牙" to "Bluetooth", "已连接〉" to "Connected", "清除配对" to "Clear pairing",
    )

    fun run(c: Context, out: PrintWriter, only: List<String>) {
        var pass = 0; var fail = 0
        fun check(name: String, ok: Boolean, detail: String) {
            if (ok) pass++ else fail++
            out.println((if (ok) "PASS " else "FAIL ") + name + (if (ok) "" else "  →  $detail")); out.flush()
        }
        val all = only.isEmpty()

        if (all || "voice" in only) {
            out.println("== voice"); out.flush()
            for (k in voiceCases(c)) {
                Commands.fakeFront = k.front ?: ""
                val got = runCatching { Commands.match(c, k.said)?.description }.getOrElse { "crash: $it" }
                check("[${k.front?.substringAfterLast('.') ?: "home"}] “${k.said}” (${k.why})", got != null && k.expect.containsMatchIn(got), "got: $got")
            }
            Commands.fakeFront = null
            check("keyboard never counts as the app in front", Keyboards.isIme(c, KEYBOARD) || Apps.launchIntent(c, KEYBOARD) == null, "LeanKeyboard not seen as a keyboard")
        }

        if (all || "nuvio" in only) {
            out.println("== nuvio"); out.flush()
            val i = runCatching { Discover.titleIntentForTest(c) }.getOrNull()
            check("a new title replaces the open one in Nuvio", i == null || i.`package` != NUVIO || (i.flags and Intent.FLAG_ACTIVITY_CLEAR_TASK) != 0,
                "flags ${i?.flags}")
        }

        if (all || "english" in only) {
            out.println("== english"); out.flush()
            for ((zh, en) in words) { val got = LiveEnglish.testLookup(c, zh); check("$zh → $en", got == en, "got: $got") }
        }

        if (all || "english" in only) {
            // Badge glued to a label: only the Chinese is translated (the badge stays visible).
            check("“光圈调节 ORS” keeps the badge", LiveEnglish.testBadge("光圈调节 ORS"), "badge text would be drawn over")
            check("“光圈调节 @R” keeps the badge", LiveEnglish.testBadge("光圈调节 @R"), "badge text would be drawn over")
        }

        if (all || "nav" in only) {
            out.println("== nav"); out.flush()
            // ◀ ▶ never leave a row (Home's app row used to jump into Continue watching); ▲ ▼ still move between rows.
            // dumpsys calls us on the main thread already (views need it): run right here, no waiting on ourselves.
            val res = arrayOfNulls<String>(1)
            val latch = java.util.concurrent.CountDownLatch(1)
            val work = Runnable {
                res[0] = runCatching {
                    val screen = android.widget.LinearLayout(c).apply { orientation = android.widget.LinearLayout.VERTICAL }
                    val row = StayRow(c); val other = StayRow(c)
                    val a = android.view.View(c); val b = android.view.View(c); val x = android.view.View(c)
                    row.addView(a); row.addView(b); other.addView(x); screen.addView(row); screen.addView(other)
                    val fails = listOfNotNull(
                        "right from the last tile left the row".takeIf { FixedRow.stay(row, b, android.view.View.FOCUS_RIGHT, x) !== b },
                        "left from the first tile left the row".takeIf { FixedRow.stay(row, a, android.view.View.FOCUS_LEFT, x) !== a },
                        "right inside the row was blocked".takeIf { FixedRow.stay(row, a, android.view.View.FOCUS_RIGHT, b) !== b },
                        "down to the next row was blocked".takeIf { FixedRow.stay(row, b, android.view.View.FOCUS_DOWN, x) !== x },
                    )
                    fails.joinToString("; ")
                }.getOrElse { "crash: $it" }
                latch.countDown()
            }
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) work.run()
            else { android.os.Handler(android.os.Looper.getMainLooper()).post(work); latch.await(5, java.util.concurrent.TimeUnit.SECONDS) }
            check("rows keep ◀ ▶ inside, ▲ ▼ still leave", res[0] == "", res[0] ?: "timed out")
            // Metro: ◀ ▶ only to tiles on the same line
            check("Metro: same line counts as the same band", sameBand(100f, 80, 110f, 80), "100 vs 110 not same band")
            check("Metro: the next line down isn't the same band", !sameBand(100f, 80, 190f, 80), "100 vs 190 counted as same band")
            // Tiles that open an XGIMI pop-up (the quick panel must stay open behind them) vs pages
            for ((id, popup) in listOf("bluetooth" to true, "wifi" to true, "sound_output" to true, "xgimi_quick" to true, "hdmi1" to false, "mirroring" to false)) {
                val s = Shortcuts.find(c, id) ?: continue
                if (!s.available(c)) continue
                check("“$id” ${if (popup) "is" else "isn't"} an XGIMI pop-up", s.isPopup(c) == popup, "isPopup = ${s.isPopup(c)}")
            }
        }

        if (all || "home" in only) {
            out.println("== home"); out.flush()
            fun timed(name: String, needed: Boolean, f: () -> List<*>) {
                val t0 = System.currentTimeMillis()
                val fut = Discover.homeIo.submit(java.util.concurrent.Callable { runCatching(f).getOrElse { emptyList<Any>() } })
                val r = runCatching { fut.get(30, java.util.concurrent.TimeUnit.SECONDS) }.getOrNull()
                val ms = System.currentTimeMillis() - t0
                check("$name loads in under 30 s${if (needed) " and isn't empty" else ""}", r != null && (!needed || r.isNotEmpty()),
                    if (r == null) "timed out" else "${r.size} items in $ms ms")
            }
            val trakt = Discover.traktSignedIn(c)
            timed("Continue watching", trakt) { Discover.continueWatching(c) }
            timed("Trending movies", Discover.tmdbKey(c).isNotEmpty()) { Discover.trending(c, "movie") }
            timed("YouTube rows", false) { YouTube.rows(c) }
            if (trakt) {
                val cw = runCatching { Discover.continueWatching(c) }.getOrDefault(emptyList())
                check("Continue watching is newest first", cw.zipWithNext().all { (a, b) -> a.at >= b.at || b.at == 0L }, cw.take(5).joinToString { "${it.title}@${it.at}" })
            }
        }
        out.println("== ${if (fail == 0) "ALL PASSED" else "$fail FAILED"} ($pass passed)"); out.flush()
    }
}
