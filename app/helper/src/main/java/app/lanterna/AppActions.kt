package app.lanterna

import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * Generic "do something inside an app" support for ANY installed app, so voice can say
 * "search TizenTube for cooking", "lofi beats on SmartTube", "search the web for weather", "open wikipedia.org".
 *
 * Each app gets a search method, picked automatically from what the app tells Android it accepts, or set by hand
 * in Settings → App actions:
 *  - link:<template>  open a web/deep link with {q} replaced (e.g. YouTube results, a Google search)
 *  - media            Android TV's standard "search and play" request (MEDIA_PLAY_FROM_SEARCH)
 *  - search           Android's standard in-app search (ACTION_SEARCH)
 *  - off              just open the app
 * Built-in knowledge covers apps whose best method isn't advertised (SmartTube/TizenTube take YouTube result links).
 */
object AppActions {
    private const val PREF = "app_action_"
    private const val YT_APP = "youtube_app"
    private const val BROWSER = "browser_app"
    const val YT_LINK = "link:https://www.youtube.com/results?search_query={q}"
    const val WEB_LINK = "link:https://www.google.com/search?q={q}"

    /** Known good methods (verified on this projector where noted). */
    private val KNOWN = mapOf(
        "org.smarttube.stable" to YT_LINK,             // verified 2026-11-20
        "io.gh.reisxd.tizentube.cobalt" to YT_LINK,
        "com.phlox.tvwebbrowser" to WEB_LINK,
        "org.mozilla.tv.firefox" to WEB_LINK,
    )

    private fun p(c: Context) = Store.prefs(c)

    private fun handles(c: Context, i: Intent) = c.packageManager.queryIntentActivities(i, 0).isNotEmpty()

    /** What the app advertises, best first. */
    fun detect(c: Context, pkg: String): String {
        KNOWN[pkg]?.let { return it }
        if (handles(c, Intent(android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).setPackage(pkg))) return "media"
        if (handles(c, Intent(Intent.ACTION_SEARCH).setPackage(pkg))) return "search"
        if (handles(c, Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=x")).setPackage(pkg))) return YT_LINK
        return "off"
    }

    /** The method in use: the user's choice, else the detected one. */
    fun method(c: Context, pkg: String): String = p(c).getString(PREF + pkg, null)?.takeIf { it != "auto" } ?: detect(c, pkg)
    fun isAuto(c: Context, pkg: String) = p(c).getString(PREF + pkg, null).let { it == null || it == "auto" }
    fun setMethod(c: Context, pkg: String, m: String) = p(c).edit().putString(PREF + pkg, m).apply()

    fun describe(m: String): String = when {
        m == "media" -> "Android TV search"
        m == "search" -> "In-app search"
        m == YT_LINK -> "YouTube search"
        m == WEB_LINK -> "Web search (Google)"
        m.startsWith("link:") -> "Custom link: " + m.removePrefix("link:")
        else -> "No search, opens the app"
    }

    fun canSearch(c: Context, pkg: String) = method(c, pkg) != "off"

    /** Opens [pkg] with [q]. Returns an error, or null when it opened. */
    fun search(c: Context, pkg: String, q: String): String? {
        val m = method(c, pkg)
        val i = when {
            m == "media" -> Intent(android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).putExtra(SearchManager.QUERY, q)
            m == "search" -> Intent(Intent.ACTION_SEARCH).putExtra(SearchManager.QUERY, q)
            m.startsWith("link:") -> Intent(Intent.ACTION_VIEW, Uri.parse(m.removePrefix("link:").replace("{q}", Uri.encode(q))))
            else -> Apps.launchIntent(c, pkg) ?: return "Can't open ${label(c, pkg)}"
        }.setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            c.startActivity(i)
            // TizenTube (YouTube's TV web app) drops a link it receives while starting up and shows its home page.
            // Send it again once it has loaded, if it's still the app in front.
            if (pkg in COLD_START_DROPS) android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                if (LightSaver.front == pkg) runCatching { c.startActivity(Intent(i)) }
            }, 7000)
            null
        }.getOrElse { "${label(c, pkg)} didn't accept the search" }
    }

    private val COLD_START_DROPS = setOf("io.gh.reisxd.tizentube.cobalt")

    fun label(c: Context, pkg: String) = Discover.label(c, pkg)

    private fun installed(c: Context, pkg: String) = runCatching { c.packageManager.getApplicationInfo(pkg, 0); true }.getOrDefault(false)

    /** Apps that can play YouTube links; the one "YouTube" means in voice commands (SmartTube by default). */
    fun youtubeApps(c: Context): List<String> = Apps.list(c).map { it.first }.filter { pkg ->
        handles(c, Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=x")).setPackage(pkg))
    }
    fun youtubeApp(c: Context): String? = p(c).getString(YT_APP, null)?.takeIf { installed(c, it) }
        ?: listOf("org.smarttube.stable", "io.gh.reisxd.tizentube.cobalt").firstOrNull { installed(c, it) }
        ?: youtubeApps(c).firstOrNull()
    fun setYoutubeApp(c: Context, pkg: String) = p(c).edit().putString(YT_APP, pkg).apply()

    /** Apps that open web pages; the one used for "search the web" and "open example.com" (TV Bro by default). */
    fun browsers(c: Context): List<String> = c.packageManager.queryIntentActivities(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")), 0)
        .map { it.activityInfo.packageName }.distinct().filter { it != c.packageName && Apps.launchIntent(c, it) != null }
    fun browser(c: Context): String? = p(c).getString(BROWSER, null)?.takeIf { installed(c, it) }
        ?: browsers(c).let { b -> b.firstOrNull { it == "com.phlox.tvwebbrowser" } ?: b.firstOrNull() }
    fun setBrowser(c: Context, pkg: String) = p(c).edit().putString(BROWSER, pkg).apply()

    fun openSite(c: Context, site: String): String? {
        val pkg = browser(c) ?: return "No web browser installed"
        val url = if (site.startsWith("http")) site else "https://$site"
        return runCatching { c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); null }
            .getOrElse { "${label(c, pkg)} didn't open it" }
    }

    fun webSearch(c: Context, q: String): String? {
        val pkg = browser(c) ?: return "No web browser installed"
        return runCatching {
            c.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(q))).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); null
        }.getOrElse { "${label(c, pkg)} didn't open it" }
    }
}
