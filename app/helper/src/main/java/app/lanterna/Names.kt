package app.lanterna

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * English names for XGIMI's Chinese-labelled apps. Package names and the Chinese labels come from
 * `aapt2 dump badging` of the APKs pulled from this projector (2026-11-18). Where XGIMI ships an
 * English label of its own we use theirs.
 */
object Names {
    private val ENGLISH = mapOf(
        "com.android.newsettings" to "System Settings",        // 系统设置
        "com.xgimi.atmosphere" to "Ambient Screen",            // 任意门 (XGIMI's own EN label: Atmosphere)
        "com.xgimi.doubanfm" to "KuGou Music",                 // 酷狗音乐极米定制版
        "com.xgimi.filemanager" to "File Manager",             // 资源管理器
        "com.xgimi.instruction30" to "Tips & Guide",           // 玩机攻略
        "com.xgimi.manager" to "Projector Manager",            // 投影管家 (cleaner / optimiser)
        "com.xgimi.newappmarket" to "App Center",              // 应用中心 (Chinese app store)
        "com.xgimi.upgrade" to "System Update",                // 系统升级
        "com.xgimi.user" to "XGIMI Account",                   // 极米服务
        "com.xgimi.vcontrol" to "XGIMI Assistant",             // 极米助手 (phone-remote helper)
        "com.xgimi.wirelessscreen" to "Screen Mirroring",      // 极米投屏
        "com.xgimi.xhplayer" to "HDMI Input",
        "com.xgimi.home" to "XGIMI Home",
        "com.limelight.noir" to "Artemis",
    )

    /** User rename > our English name > the app's own label. */
    fun display(c: Context, pkg: String, label: String): String =
        Layout.renamed(c)[pkg] ?: ENGLISH[pkg] ?: label
}

/**
 * The home-screen layout the user controls: favourites (apps + shortcuts, in order), hidden apps,
 * renamed apps, and the order of the All-apps row. Ids are "app:<package>" or "sc:<shortcut id>".
 * Everything lives in our own SharedPreferences; "Reset layout" clears it.
 */
object Layout {
    private const val FAVS = "layout_favs"
    private const val HIDDEN = "layout_hidden"
    private const val RENAMED = "layout_renamed"
    private const val APP_ORDER = "layout_app_order"
    private const val LAST_FOCUS = "layout_last_focus"

    val DEFAULT_FAVS = listOf(
        "app:com.limelight.noir", "app:com.nuvio.tv", "app:org.smarttube.stable", "app:com.brouken.player",
        "sc:hdmi1", "sc:hdmi2", "sc:quick_panel", "sc:xgimi_quick", "sc:xgimi_settings",
    )

    /** One-time additions to an existing favourites list (new default tiles). */
    fun migrate(c: Context) {
        val p = Store.prefs(c)
        if (p.getBoolean("favs_add_xgimi_quick", false)) return
        list(c, FAVS)?.let { f ->
            if ("sc:xgimi_quick" !in f) {
                val i = f.indexOf("sc:quick_panel").takeIf { it >= 0 }?.plus(1) ?: f.size
                putList(c, FAVS, f.toMutableList().apply { add(i, "sc:xgimi_quick") })
            }
        }
        p.edit().putBoolean("favs_add_xgimi_quick", true).apply()
    }

    private fun p(c: Context) = Store.prefs(c)
    private fun list(c: Context, key: String): List<String>? = p(c).getString(key, null)?.let { s ->
        runCatching { JSONArray(s).let { a -> (0 until a.length()).map { a.getString(it) } } }.getOrNull() // never crash Home on bad data
    }
    private fun putList(c: Context, key: String, v: List<String>) =
        p(c).edit().putString(key, JSONArray(v).toString()).apply()

    fun favs(c: Context): List<String> = list(c, FAVS) ?: DEFAULT_FAVS

    private const val KNOWN = "layout_known_apps"

    /**
     * Apps you install yourself appear in Your apps automatically (once each, next to the other apps).
     * Removing one from favourites keeps it out: an app is only auto-added the first time Lanterna sees it.
     * XGIMI's built-in apps are left out (they stay in All apps).
     */
    fun autoAdd(c: Context, pkgs: Collection<String>) {
        val known = p(c).getStringSet(KNOWN, null)?.toSet() ?: emptySet()
        val new = pkgs.filter { it !in known && Uninstall.allowed(c, it) }
        if (new.isNotEmpty()) {
            val f = favs(c).toMutableList()
            new.forEach { pkg ->
                val id = "app:$pkg"
                if (id in f || pkg in hidden(c)) return@forEach
                val at = f.indexOfLast { it.startsWith("app:") }.let { if (it < 0) f.size else it + 1 }
                f.add(at, id)
            }
            putList(c, FAVS, f)
        }
        if (pkgs.any { it !in known }) p(c).edit().putStringSet(KNOWN, known + pkgs).apply()
    }
    fun isFav(c: Context, id: String) = id in favs(c)
    fun toggleFav(c: Context, id: String) =
        putList(c, FAVS, favs(c).let { if (id in it) it - id else it + id })

    fun hidden(c: Context): Set<String> = list(c, HIDDEN)?.toSet() ?: emptySet()
    fun setHidden(c: Context, pkg: String, hide: Boolean) =
        putList(c, HIDDEN, (hidden(c).let { if (hide) it + pkg else it - pkg }).toList())

    fun renamed(c: Context): Map<String, String> = p(c).getString(RENAMED, null)?.let { s ->
        runCatching { JSONObject(s).let { o -> o.keys().asSequence().associateWith { o.getString(it) } } }.getOrNull()
    } ?: emptyMap()
    fun rename(c: Context, pkg: String, name: String?) {
        val m = renamed(c).toMutableMap()
        if (name.isNullOrBlank()) m.remove(pkg) else m[pkg] = name.trim()
        p(c).edit().putString(RENAMED, JSONObject(m as Map<*, *>).toString()).apply()
    }

    /** Apps (package, label) in the user's order; anything new goes to the end, alphabetically. */
    fun orderedApps(c: Context, apps: List<Pair<String, String>>): List<Pair<String, String>> {
        val order = list(c, APP_ORDER) ?: emptyList()
        val byPkg = apps.associateBy { it.first }
        return order.mapNotNull { byPkg[it] } + apps.filter { it.first !in order }
    }

    /** Moves an app by [delta] places in the All-apps order ([current] = the order on screen). */
    fun moveApp(c: Context, pkg: String, delta: Int, current: List<String>) =
        putList(c, APP_ORDER, shifted(current, pkg, delta))

    /** Moves [id] by [delta] within favourites (if it is one) or within the All-apps order. */
    fun move(c: Context, id: String, delta: Int, currentApps: List<String>) {
        if (isFav(c, id)) {
            putList(c, FAVS, shifted(favs(c), id, delta))
        } else {
            val pkg = id.removePrefix("app:")
            putList(c, APP_ORDER, shifted(currentApps, pkg, delta))
        }
    }

    private fun shifted(l: List<String>, item: String, delta: Int): List<String> {
        val m = l.toMutableList()
        val i = m.indexOf(item).takeIf { it >= 0 } ?: return l
        val j = (i + delta).coerceIn(0, m.lastIndex)
        m.removeAt(i); m.add(j, item)
        return m
    }

    fun saveFocus(c: Context, id: String) = p(c).edit().putString(LAST_FOCUS, id).putLong(LAST_FOCUS + "_at", System.currentTimeMillis()).apply()
    fun savedFocus(c: Context): String? = p(c).getString(LAST_FOCUS, null)
    /** Home was on a tile in the last [minutes]: a Home rebuilt by Android (memory) goes back there, not to the top. */
    fun focusRecent(c: Context, minutes: Int = 30) =
        System.currentTimeMillis() - p(c).getLong(LAST_FOCUS + "_at", 0L) < minutes * 60_000L

    fun reset(c: Context) =
        p(c).edit().remove(FAVS).remove(HIDDEN).remove(RENAMED).remove(APP_ORDER).remove(LAST_FOCUS).apply()
}

/** Per-app look for the design (tone colours, Material glyph for known apps). */
object Looks {
    class Tone(val bg: Int, val fg: Int)
    val GREEN = Tone(0xFF76B900.toInt(), 0xFF000000.toInt())
    val TEAL = Tone(0xFF1F4E4B.toInt(), 0xFFBCECE7.toInt())
    val RED = Tone(0xFF93000A.toInt(), 0xFFFFDAD6.toInt())
    val OLIVE = Tone(0xFF404A33.toInt(), 0xFFDCE7C7.toInt())
    val GREY = Tone(0x24E3E3DB, 0xFFE3E3DB.toInt())

    private val APPS = mapOf(
        "com.limelight.noir" to Triple(GREEN, "gamepad", "Game streaming"),
        "com.nuvio.tv" to Triple(TEAL, "movie", "Movies & series"),
        "org.smarttube.stable" to Triple(RED, "smart_display", "YouTube"),
        "com.brouken.player" to Triple(OLIVE, "play_circle", "HDR passthrough"),
        "com.xgimi.wirelessscreen" to Triple(GREY, "cast", "From your phone"),
        "com.xgimi.newappmarket" to Triple(GREY, null, "XGIMI apps"),
        "com.xgimi.filemanager" to Triple(GREY, "folder", "USB & storage"),
        "com.android.newsettings" to Triple(GREY, "settings", "XGIMI main menu"),
        "com.xgimi.manager" to Triple(GREY, null, "Clean & optimise"),
        "com.xgimi.atmosphere" to Triple(GREY, null, "Screensaver"),
        "com.xgimi.upgrade" to Triple(GREY, null, "Firmware updates"),
        "com.xgimi.vcontrol" to Triple(GREY, null, "Phone remote"),
        "com.xgimi.user" to Triple(GREY, null, "Account & support"),
        "com.xgimi.instruction30" to Triple(GREY, null, "Tips"),
        "com.xgimi.doubanfm" to Triple(GREY, null, "Music"),
    )

    fun tone(pkg: String) = APPS[pkg]?.first ?: GREY
    /** Glyph drawable name, or null to show the app's own icon. */
    fun glyph(pkg: String) = APPS[pkg]?.second
    fun describe(pkg: String) = APPS[pkg]?.third ?: "App"

    private val SHORTCUT_TONE = mapOf("hdmi1" to OLIVE, "hdmi2" to OLIVE, "quick_panel" to OLIVE, "xgimi_quick" to OLIVE, "voice" to OLIVE)
    fun shortcutTone(id: String) = SHORTCUT_TONE[id] ?: GREY

    fun shortcutDescribe(c: android.content.Context, id: String): String = when (id) {
        "hdmi1", "hdmi2" -> Inputs.status(c, id)?.removePrefix("● ")?.replaceFirstChar { it.uppercase() } ?: "HDMI input"
        "quick_panel" -> "Volume, picture, sleep"
        "trakt_search" -> "Search, rate, watchlist"
        "xgimi_quick" -> "XGIMI shortcut menu"
        "xgimi_settings" -> "XGIMI main menu"
        "settings_en" -> "XGIMI menu in English"
        "wifi" -> "Network"
        "bluetooth" -> "Remote & audio"
        "voice" -> "Hold the mic button"
        "mirroring" -> "From your phone"
        "files" -> "USB & storage"
        "picture_mode" -> "Movie, Sport, Game…"
        "keystone" -> "Manual corners"
        "iris" -> "Aperture: contrast vs brightness"
        else -> "Shortcut"
    }
}

/** When each home item ("app:pkg" / "sc:id") was last opened — drives the "Jump back in" banner. */
object Recent {
    private const val KEY = "recent_used"

    fun all(c: android.content.Context): Map<String, Long> = Store.prefs(c).getString(KEY, null)?.let { s ->
        org.json.JSONObject(s).let { o -> o.keys().asSequence().associateWith { o.getLong(it) } }
    } ?: emptyMap()

    fun mark(c: android.content.Context, id: String) {
        val m = all(c).toMutableMap(); m[id] = System.currentTimeMillis()
        Store.prefs(c).edit().putString(KEY, org.json.JSONObject(m as Map<*, *>).toString()).apply()
    }

    /** Most recently opened app (package), for "Open last app on power-on". */
    fun lastApp(c: android.content.Context): String? =
        all(c).filterKeys { it.startsWith("app:") }.maxByOrNull { it.value }?.key?.removePrefix("app:")

    fun ago(ts: Long): String {
        val m = (System.currentTimeMillis() - ts) / 60_000
        return when {
            m < 1 -> "just now"
            m < 60 -> "$m min ago"
            m < 120 -> "1 hour ago"
            m < 60 * 24 -> "${m / 60} hours ago"
            m < 60 * 48 -> "yesterday"
            else -> "${m / 1440} days ago"
        }
    }
}
