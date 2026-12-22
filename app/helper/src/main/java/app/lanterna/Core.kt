package app.lanterna

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.LocaleList
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject

object Store {
    fun prefs(c: Context): SharedPreferences =
        c.applicationContext.getSharedPreferences("lanterna", Context.MODE_PRIVATE)
}

// ---------------------------------------------------------------- actions

/** Something a tile or a remote button can do. type: app | shortcut | global | none */
data class Action(val type: String, val target: String = "", val label: String = "") {
    fun toJson(): JSONObject = JSONObject().put("type", type).put("target", target).put("label", label)

    companion object {
        fun fromJson(o: JSONObject?): Action? =
            o?.let { Action(it.getString("type"), it.optString("target"), it.optString("label")) }

        /** Global actions an accessibility service may perform. */
        val GLOBALS = listOf(
            Action("global", AccessibilityService.GLOBAL_ACTION_BACK.toString(), "Back"),
            Action("global", AccessibilityService.GLOBAL_ACTION_HOME.toString(), "Home"),
            Action("global", AccessibilityService.GLOBAL_ACTION_RECENTS.toString(), "Recent apps"),
            Action("global", AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS.toString(), "Notifications"),
            Action("global", AccessibilityService.GLOBAL_ACTION_POWER_DIALOG.toString(), "Power menu"),
        )
        val NONE = Action("none", "", "Do nothing (block the button)")

        /** Media keys go to whichever app is playing, even in picture-in-picture or the background. */
        val MEDIA = listOf(
            Action("media", "85", "Media: Play / pause"),
            Action("media", "87", "Media: Next"),
            Action("media", "88", "Media: Previous"),
            Action("media", "89", "Media: Rewind"),
            Action("media", "90", "Media: Fast-forward"),
            Action("pip", "", "Picture-in-picture: full screen"),
            Action("pipclose", "", "Picture-in-picture: close"),
        )
    }
}

object Actions {
    /** Runs [a]. Global actions need [svc]. Returns an error message or null. */
    fun run(c: Context, a: Action, svc: AccessibilityService? = null): String? = try {
        when (a.type) {
            "app" -> {
                if (a.target != c.packageName) Recent.mark(c, "app:${a.target}")
                // XGIMI's Settings launcher icon is a debug stub that closes at once; open the real menu instead.
                if (a.target == "com.android.newsettings") Shortcuts.find(c, "xgimi_settings")?.launch(c)
                else {
                    val i = Apps.launchIntent(c, a.target)
                    if (i == null) "App not installed: ${a.target}" else { c.startActivity(i); null }
                }
            }
            "shortcut" -> { val sc = Shortcuts.find(c, a.target); if (sc == null) "Shortcut not available: ${a.target}" else sc.launch(c) }
            "global" -> if (svc?.performGlobalAction(a.target.toInt()) == true) null else "Global action failed"
            "media" -> { Media.key(c, a.target.toInt()); null }
            "pip" -> Media.fullScreen(c)
            "pipclose" -> { Media.closePip(c); null }
            else -> null
        }
    } catch (t: Throwable) {
        t.message ?: t.javaClass.simpleName
    }

    /** Every action available on this device, for pickers. */
    fun all(c: Context): List<Action> =
        listOf(Action.NONE) + Action.GLOBALS + Action.MEDIA +
            Shortcuts.available(c).map { Action("shortcut", it.id, "Shortcut: ${it.label}") } +
            Apps.list(c).map { Action("app", it.first, "App: ${it.second}") }
}

// ---------------------------------------------------------------- media / picture-in-picture

object Media {
    /** Sends a media key to the active media session (works for background / PiP players). */
    fun key(c: Context, code: Int) {
        val am = c.getSystemService(android.media.AudioManager::class.java)
        val t = android.os.SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_DOWN, code, 0))
        am.dispatchMediaKeyEvent(android.view.KeyEvent(t, t, android.view.KeyEvent.ACTION_UP, code, 0))
    }

    /** Last time sound was playing (sampled every 15 s by the key service). */
    @Volatile var lastPlayingAt = 0L
    /** Something is playing now, or played in the last 10 minutes (paused, or in picture-in-picture). */
    fun recentlyPlaying(c: Context): Boolean {
        if (c.getSystemService(android.media.AudioManager::class.java).isMusicActive) { lastPlayingAt = android.os.SystemClock.elapsedRealtime(); return true }
        return lastPlayingAt != 0L && android.os.SystemClock.elapsedRealtime() - lastPlayingAt < 10 * 60_000L
    }

    /** Last full-screen app (tracked by the key service) — usually the one now in picture-in-picture. */
    @Volatile var lastApp: String? = null
    private val NOT_APPS = setOf("com.android.newsettings", "com.xgimi.systemui", "com.android.systemui", "com.xgimi.home",
        "com.xgimi.xgimiframeworkui", "com.xgimi.atmosphere", "com.xgimi.screensaver", "android")

    fun track(c: Context, pkg: CharSequence?) {
        val p = pkg?.toString() ?: return
        if (p == c.packageName || p in NOT_APPS || Keyboards.isIme(c, p)) return
        if (c.packageManager.getLaunchIntentForPackage(p) == null && c.packageManager.getLeanbackLaunchIntentForPackage(p) == null) return
        lastApp = p
    }

    /** Package of the app in picture-in-picture, asked from Android via local ADB (apps can't see other tasks). Blocking. */
    private fun pinnedPackage(c: Context): String? {
        val wasOn = LocalAdb.ensureOn(c)
        try {
            val out = LocalAdb.exec("dumpsys activity activities | grep -m1 'mode=pinned'")
            return Regex("A=\\d+:([A-Za-z0-9_.]+)").find(out)?.groupValues?.get(1)
        } finally {
            if (!wasOn && !Store.prefs(c).getBoolean(Setup.KEEP_ADB, false)) AdbState.disable(c)
        }
    }

    private fun bg(c: Context, work: (Context) -> String?) {
        val app = c.applicationContext
        Thread {
            val msg = runCatching { work(app) }.getOrElse { "Failed: ${it.message}" }
            if (msg != null) android.os.Handler(android.os.Looper.getMainLooper()).post { Ui.toast(app, msg) }
        }.start()
    }

    /** Ends picture-in-picture by stopping that app (same as closing it). */
    fun closePip(c: Context) = bg(c) { app ->
        val p = pinnedPackage(app) ?: return@bg "Nothing is in picture-in-picture"
        val wasOn = LocalAdb.ensureOn(app); LocalAdb.exec("am force-stop $p")
        if (!wasOn && !Store.prefs(app).getBoolean(Setup.KEEP_ADB, false)) AdbState.disable(app)
        null
    }

    /** Re-opens the picture-in-picture app, which brings its video back to full screen. */
    fun fullScreen(c: Context): String? { bg(c) { app ->
        val p = pinnedPackage(app) ?: lastApp ?: return@bg "Nothing is in picture-in-picture"
        val i = Apps.launchIntent(app, p) ?: return@bg "Can't open $p"
        app.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); null
    }; return null }
}

// ---------------------------------------------------------------- remote key rules

data class KeyRule(val keyCode: Int, val short: Action, val long: Action?) {
    fun toJson(): JSONObject = JSONObject().put("key", keyCode).put("short", short.toJson())
        .apply { long?.let { put("long", it.toJson()) } }
}

object Rules {
    private const val KEY = "key_rules"

    fun load(c: Context): Map<Int, KeyRule> {
        val arr = JSONArray(Store.prefs(c).getString(KEY, "[]"))
        return (0 until arr.length()).map { arr.getJSONObject(it) }.associate { o ->
            val code = o.getInt("key")
            code to KeyRule(code, Action.fromJson(o.getJSONObject("short"))!!, Action.fromJson(o.optJSONObject("long")))
        }
    }

    fun save(c: Context, rules: Collection<KeyRule>) {
        val arr = JSONArray().apply { rules.sortedBy { it.keyCode }.forEach { put(it.toJson()) } }
        Store.prefs(c).edit().putString(KEY, arr.toString()).apply()
        KeyRemapService.instance?.reload()
    }

    fun put(c: Context, rule: KeyRule) = save(c, load(c).values.filter { it.keyCode != rule.keyCode } + rule)

    /**
     * One-time defaults: the remote's two app buttons.
     * Left app button = scan 230 / keycode 2119 -> SmartTube; right = scan 134 / keycode 2126 -> Nuvio.
     * Added once; after that they are ordinary mappings the user can change or delete.
     */
    fun seedDefaults(c: Context) {
        val p = Store.prefs(c)
        if (p.getBoolean("rules_seed_app_keys", false)) return
        val have = load(c)
        // Only on a remote Lanterna knows: on another model these codes may be other buttons, or not exist.
        val add = (Remotes.current()?.appButtons ?: emptyList())
            .filter { (code, _) -> code !in have }
            .map { (code, app) -> KeyRule(code, Action("app", app.first, app.second), null) }
        if (add.isNotEmpty()) save(c, have.values + add)
        p.edit().putBoolean("rules_seed_app_keys", true).apply()
    }

    /**
     * XGIMI's shortcut key (next to Menu; scan 184, layout label SHORTCUT) -> Lanterna quick panel.
     * Its numeric code is a vendor addition, so look it up by name. Added once; editable like any mapping.
     */
    fun shortcutKeyCode(): Int = listOf("KEYCODE_SHORTCUT", "SHORTCUT").map { android.view.KeyEvent.keyCodeFromString(it) }.firstOrNull { it > 0 } ?: 0

    fun seedShortcutKey(c: Context) {
        val p = Store.prefs(c)
        if (p.getBoolean("rules_seed_shortcut_key", false)) return
        val code = shortcutKeyCode()
        if (code <= 0) return // unknown on this firmware; try again next start
        if (code !in load(c)) put(c, KeyRule(code, Action("shortcut", "quick_panel", "Shortcut: Quick panel"), null))
        p.edit().putBoolean("rules_seed_shortcut_key", true).putInt("shortcut_key_code", code).apply()
    }
    /** Long-press of the quick-menu button = Brightness or Iris. Once; keeps any long-press already set. */
    fun seedPictureLongPress(c: Context) {
        val p = Store.prefs(c)
        if (p.getBoolean("rules_seed_picture_long", false)) return
        val code = p.getInt("shortcut_key_code", 0).takeIf { it > 0 } ?: shortcutKeyCode()
        if (code <= 0) return
        val r = load(c)[code] ?: KeyRule(code, Action("shortcut", "quick_panel", "Shortcut: Quick panel"), null)
        if (r.long == null) put(c, KeyRule(code, r.short, Action("shortcut", "brightness_iris", "Shortcut: Brightness or Iris")))
        p.edit().putBoolean("rules_seed_picture_long", true).apply()
    }
    fun remove(c: Context, keyCode: Int) = save(c, load(c).values.filter { it.keyCode != keyCode })

    // One-step undo for the Remote buttons screen: call remember() just before a change.
    private const val UNDO = "key_rules_undo"
    fun remember(c: Context) { Store.prefs(c).edit().putString(UNDO, Store.prefs(c).getString(KEY, "[]")).apply() }
    fun canUndo(c: Context) = Store.prefs(c).contains(UNDO)
    fun undo(c: Context) {
        val prev = Store.prefs(c).getString(UNDO, null) ?: return
        Store.prefs(c).edit().putString(KEY, prev).remove(UNDO).apply()
        KeyRemapService.instance?.reload()
    }

    /**
     * Lanterna's out-of-the-box button changes for this projector's remote: its app buttons (known remotes only) and
     * the Shortcut button → Quick panel, hold → Brightness or Iris (if the remote has a Shortcut button).
     */
    fun defaults(c: Context): List<KeyRule> {
        val apps = (Remotes.current()?.appButtons ?: emptyList()).map { (code, app) -> KeyRule(code, Action("app", app.first, app.second), null) }
        val sc = shortcutKeyCode().takeIf { it > 0 }?.let {
            listOf(KeyRule(it, Action("shortcut", "quick_panel", "Shortcut: Quick panel"), Action("shortcut", "brightness_iris", "Shortcut: Brightness or Iris")))
        } ?: emptyList()
        return apps + sc
    }

    fun resetToDefaults(c: Context) {
        save(c, defaults(c))
        Store.prefs(c).edit().putBoolean("rules_seed_app_keys", true).putBoolean("rules_seed_shortcut_key", true).putBoolean("rules_seed_picture_long", true).apply()
    }
}

// ---------------------------------------------------------------- installed apps

object Apps {
    fun launchIntent(c: Context, pkg: String): Intent? {
        val pm = c.packageManager
        return (pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg))
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** (package, label) of every launchable app except this one, sorted by label. */
    fun list(c: Context): List<Pair<String, String>> {
        val pm = c.packageManager
        return listOf(Intent.CATEGORY_LAUNCHER, Intent.CATEGORY_LEANBACK_LAUNCHER)
            .flatMap { pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(it), 0) }
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .filter { it.first != c.packageName }
            .map { (pkg, label) -> pkg to Names.display(c, pkg, label) }
            .distinctBy { it.first }
            .sortedBy { it.second.lowercase() }
    }
}

// ---------------------------------------------------------------- shortcuts (assets/shortcuts.json)

class Shortcut(val id: String, val label: String, val icon: String, private val candidates: List<JSONObject>) {
    private fun intentFor(c: Context, o: JSONObject): Intent? {
        val pkg = o.optString("package")
        val cls = o.optString("class")
        val action = o.optString("action")
        val i = when {
            cls.isNotEmpty() -> Intent().setComponent(ComponentName(pkg, cls))
            action.isNotEmpty() -> Intent(action).apply { if (pkg.isNotEmpty()) setPackage(pkg) }
            pkg.isNotEmpty() -> Apps.launchIntent(c, pkg)
            else -> null
        } ?: return null
        o.optJSONObject("extras")?.let { ex -> ex.keys().forEach { k -> i.putExtra(k, ex.getString(k)) } }
        if (kind(o) == "service") {
            // Same extras XGIMI's own home sends to SettingService (no "data" = the main settings menu).
            o.optString("data").takeIf { it.isNotEmpty() }?.let { i.putExtra("data", it) }
            i.putExtra("packageName", c.packageName)
        }
        return i
    }

    private fun kind(o: JSONObject) = o.optString("kind", "activity")

    /** First candidate that resolves on this device. */
    private fun resolve(c: Context): Pair<JSONObject, Intent>? {
        val pm = c.packageManager
        for (o in candidates) {
            val i = intentFor(c, o) ?: continue
            val ok = when (kind(o)) {
                "broadcast" -> pm.queryBroadcastReceivers(i, 0).isNotEmpty()
                "service" -> pm.queryIntentServices(i, 0).isNotEmpty()
                else -> pm.resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY) != null || pm.resolveActivity(i, 0) != null
            }
            if (ok) return o to i
        }
        return null
    }

    fun available(c: Context) = resolve(c) != null

    /** Opens one of XGIMI's pop-up windows (SettingService) over the screen, rather than an app or page of its own. */
    fun isPopup(c: Context) = resolve(c)?.first?.let { kind(it) == "service" } == true

    /** Returns an error message or null. */
    fun launch(c: Context): String? {
        val (o, i) = resolve(c) ?: return "Not available on this device"
        when (kind(o)) {
            "broadcast" -> c.sendBroadcast(i)
            "service" -> c.startService(i)
            // Our own pop-ups (quick panel, Brightness/Iris bar) sit over the app on screen: NO_USER_ACTION stops
            // Android telling that app the user is leaving (onUserLeaveHint), which made SmartTube jump to its miniplayer.
            else -> c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .apply { if (i.component?.packageName == c.packageName) addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION) })
        }
        return null
    }
}

object Shortcuts {
    @Volatile private var cache: List<Shortcut>? = null

    fun all(c: Context): List<Shortcut> = cache ?: load(c).also { cache = it }

    private fun load(c: Context): List<Shortcut> {
        val json = c.assets.open("shortcuts.json").bufferedReader().use { it.readText() }
        val arr = JSONObject(json).getJSONArray("shortcuts")
        return (0 until arr.length()).map { arr.getJSONObject(it) }.map { o ->
            val cands = o.getJSONArray("candidates")
            Shortcut(o.getString("id"), o.getString("label"), o.optString("icon"), (0 until cands.length()).map { cands.getJSONObject(it) })
        }
    }

    fun available(c: Context) = all(c).filter { it.available(c) }
    fun find(c: Context, id: String) = all(c).firstOrNull { it.id == id }
}

// ---------------------------------------------------------------- system language

object Locales {
    private const val ORIGINAL = "original_locales"

    fun current(): LocaleList = LocaleList.getAdjustedDefault()
    fun original(c: Context): String? = Store.prefs(c).getString(ORIGINAL, null)
    fun canChange(c: Context) =
        c.checkSelfPermission(android.Manifest.permission.CHANGE_CONFIGURATION) == PackageManager.PERMISSION_GRANTED

    /** Sets the system locales. Saves the pre-change list once, for undo. Returns an error or null. */
    fun set(c: Context, list: LocaleList): String? {
        if (!canChange(c)) return "Permission CHANGE_CONFIGURATION not granted. Run the guided setup (Settings → Setup & repair)."
        val p = Store.prefs(c)
        if (!p.contains(ORIGINAL)) p.edit().putString(ORIGINAL, current().toLanguageTags()).commit()
        val errors = mutableListOf<String>()
        // 1) What the AOSP language picker itself calls.
        try {
            Class.forName("com.android.internal.app.LocalePicker")
                .getMethod("updateLocales", LocaleList::class.java).invoke(null, list)
            return null
        } catch (t: Throwable) {
            errors += "LocalePicker: ${rootMessage(t)}"
        }
        // 2) Same thing one level lower.
        try {
            val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)!!
            val cfg = Configuration(am.javaClass.getMethod("getConfiguration").invoke(am) as Configuration)
            cfg.setLocales(list)
            runCatching { Configuration::class.java.getField("userSetLocale").setBoolean(cfg, true) }
            am.javaClass.getMethod("updatePersistentConfiguration", Configuration::class.java).invoke(am, cfg)
            return null
        } catch (t: Throwable) {
            errors += "ActivityManager: ${rootMessage(t)}"
        }
        return errors.joinToString("\n")
    }

    fun restore(c: Context): String? {
        val tags = original(c) ?: return "No original language saved (nothing was changed by this app)."
        return set(c, LocaleList.forLanguageTags(tags)).also {
            if (it == null) Store.prefs(c).edit().remove(ORIGINAL).apply()
        }
    }

    private fun rootMessage(t: Throwable): String {
        var e = t
        while (e.cause != null) e = e.cause!!
        return "${e.javaClass.simpleName}: ${e.message}"
    }
}

// ---------------------------------------------------------------- key remapper on/off

object A11y {
    private fun ours(c: Context) = ComponentName(c, KeyRemapService::class.java)

    private fun enabledList(c: Context): List<String> =
        Settings.Secure.getString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?.split(':')?.filter { it.isNotBlank() } ?: emptyList()

    fun isEnabled(c: Context) = enabledList(c).any { ComponentName.unflattenFromString(it) == ours(c) }
    fun isRunning() = KeyRemapService.instance != null
    fun canToggle(c: Context) =
        c.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /** Adds/removes only our own entry; other services are left as they are. Returns an error or null. */
    fun setEnabled(c: Context, on: Boolean): String? {
        if (!on) KeyRemapService.instance?.disableSelf()
        if (!canToggle(c)) {
            return if (on) "Permission WRITE_SECURE_SETTINGS not granted. Run the guided setup (Settings → Setup & repair)." else null
        }
        val others = enabledList(c).filter { ComponentName.unflattenFromString(it) != ours(c) }
        val list = if (on) others + ours(c).flattenToString() else others
        Settings.Secure.putString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, list.joinToString(":"))
        if (on) Settings.Secure.putInt(c.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        return null
    }

    @Volatile private var lastHeal = 0L
    /**
     * After an app update Android sometimes keeps the key service listed as on but never starts it: remote
     * mappings, the voice button and the quick panel button all stop with no sign why. If it's switched on but
     * still not running well after Lanterna started, switch it off and on again (needs no ADB, only the
     * WRITE_SECURE_SETTINGS permission setup granted). At most once every 10 minutes. Blocking; true if it acted.
     */
    fun heal(c: Context): Boolean {
        if (!isEnabled(c) || isRunning() || !canToggle(c)) return false
        // The service may simply still be starting with the app.
        if (android.os.SystemClock.uptimeMillis() - android.os.Process.getStartUptimeMillis() < 8_000) return false
        if (android.os.SystemClock.uptimeMillis() - lastHeal < 10 * 60_000L && lastHeal > 0) return false
        lastHeal = android.os.SystemClock.uptimeMillis()
        setEnabled(c, false)
        Thread.sleep(1500)
        setEnabled(c, true)
        Store.prefs(c).edit().putString("a11y_healed", java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.ENGLISH).format(java.util.Date())).apply()
        return true
    }
}

// ---------------------------------------------------------------- Home button

// ---------------------------------------------------------------- open XGIMI's own settings pages

object XgimiSettings {
    private const val SETTINGS_PKG = "com.android.newsettings"
    private const val SETTINGS_ACTION = "com.xgimi.settings.SETTINGS"

    /**
     * Opens one of XGIMI's own settings pages by its internal path, via the settings app's
     * exported, unprotected SettingService. This is how XGIMI's own UI opens pages, so it needs no
     * permission and no adb. Used to reach the hidden Chinese/English language page.
     * Returns an error message or null.
     */
    fun openPage(c: Context, path: String): String? = start(c, path, null)
    /** XGIMI Settings' main menu, opened the normal way (pages reached from here can open their sub-pages). */
    fun openMain(c: Context): String? = try {
        c.startService(android.content.Intent(SETTINGS_ACTION).setPackage(SETTINGS_PKG)); null
    } catch (t: Throwable) { t.message ?: t.javaClass.simpleName }

    /**
     * Opens a sub-page (second-level) by node id, using the settings app's generic
     * "page2_custom" opener: data = PAGE_2_CUSTOM, node id in the XGimiSettingParams extra.
     * kind: "page2" | "float" | "page3".
     */
    fun openNode(c: Context, nodeId: String, kind: String = "page2"): String? {
        val data = when (kind) {
            "float" -> "Settings://com.xgimi.settings/page_float_custom"
            "page3" -> "Settings://com.xgimi.settings/page3_custom"
            else -> "Settings://com.xgimi.settings/page2_custom"
        }
        return start(c, data, nodeId)
    }

    private fun start(c: Context, data: String, params: String?): String? = try {
        val i = Intent(SETTINGS_ACTION).setPackage(SETTINGS_PKG).putExtra("data", data)
        if (params != null) i.putExtra("XGimiSettingParams", params)
        c.startService(i)
        null
    } catch (t: Throwable) {
        t.message ?: t.javaClass.simpleName
    }
}

object HomeRole {
    private fun alias(c: Context) = ComponentName(c, "app.lanterna.HomeAlias")

    /** The alias is enabled in the manifest, so DEFAULT counts as on; only an explicit DISABLED is off. */
    fun aliasOn(c: Context) = when (c.packageManager.getComponentEnabledSetting(alias(c))) {
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER -> false
        else -> true
    }


    /** Best-effort answer to "who opens on Home" (diagnostics only; resolveActivity can report XGIMI's framework UI). */
    fun currentHome(c: Context): String {
        val r = c.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY)
        return r?.activityInfo?.packageName?.takeIf { it != "android" } ?: "chooser (none set)"
    }

    fun setAlias(c: Context, on: Boolean) {
        c.packageManager.setComponentEnabledSetting(
            alias(c),
            if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP,
        )
    }

    /** Home apps offered in the picker. XGIMI's adservice also declares HOME (it is the boot logo/licence hand-off) — never offer it. */
    private val NEVER_HOME = setOf("com.xgimi.adservice", "com.android.settings", "com.android.tv.settings", "android")

    fun candidates(c: Context): List<Pair<ComponentName, String>> {
        val pm = c.packageManager
        val out = linkedMapOf<String, Pair<ComponentName, String>>()
        out[c.packageName] = alias(c) to "Lanterna"
        pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0).forEach { r ->
            val pkg = r.activityInfo.packageName
            if (pkg in NEVER_HOME || pkg in out) return@forEach
            val name = when (pkg) {
                "com.xgimi.home" -> "XGIMI home (GMUI)"
                "com.xgimi.xgimiframeworkui" -> "XGIMI framework home (fallback)"
                else -> r.loadLabel(pm).toString()
            }
            out[pkg] = ComponentName(pkg, r.activityInfo.name) to name
        }
        return out.values.toList()
    }

    /** Shell command that makes [cn] the default Home (run through local ADB). */
    /**
     * Makes [cn] the Home app: the Android role (set-home-activity), then the same "always" choice XGIMI's 打开方式
     * pop-up saves (HomePin), without which that pop-up still asks on the next Home press. Output starts "Success".
     */
    fun setHomeCmd(cn: ComponentName) = "cmd package set-home-activity ${cn.flattenToString()}; " +
        "CLASSPATH=\$(pm path app.lanterna | head -n1 | cut -d: -f2) app_process / app.lanterna.HomePin ${cn.flattenToString()} 2>&1 | tail -n1"

    /** Shell command that clears the default so Android asks on the next Home press. */
    const val ASK_CMD = "cmd role clear-role-holders --user 0 android.app.role.HOME"

    /** Presses Home so Android shows its "Open with" chooser. */
    fun showChooser(c: Context) = c.startActivity(
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    )
}

/** Keyboard apps (LeanKeyboard…): their window pops over the app you're using, so it never counts as "the app in front". */
object Keyboards {
    @Volatile private var cache: Set<String>? = null
    fun isIme(c: Context, pkg: String): Boolean = pkg in (cache ?: runCatching {
        c.getSystemService(android.view.inputmethod.InputMethodManager::class.java).inputMethodList.map { it.packageName }.toSet()
    }.getOrDefault(emptySet()).also { cache = it })
}
