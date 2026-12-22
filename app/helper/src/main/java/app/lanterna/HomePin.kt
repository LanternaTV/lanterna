package app.lanterna

import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ResolveInfo

/**
 * Runs as the shell user (app_process over the projector's own ADB), never inside the app:
 *   CLASSPATH=<this APK> app_process / app.lanterna.HomePin <package/activity>
 *
 * `cmd package set-home-activity` makes an app the Android 14 Home role holder, but XGIMI's own "Open with" (打开方式)
 * pop-up still appears on the next Home press. Its 始终 (Always) button saves a preferred activity for MAIN+HOME over
 * the full set of Home apps; this saves exactly that (the shell holds SET_PREFERRED_APPLICATIONS), so the pop-up
 * doesn't come. Hidden API, so reflection; it is fine from app_process.
 */
object HomePin {
    @JvmStatic fun main(args: Array<String>) {
        val target = ComponentName.unflattenFromString(args.firstOrNull() ?: "") ?: run { println("usage: HomePin pkg/activity"); return }
        val pm = Class.forName("android.app.ActivityThread").getMethod("getPackageManager").invoke(null)
        val ipm = Class.forName("android.content.pm.IPackageManager")
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val slice = ipm.getMethod("queryIntentActivities", Intent::class.java, String::class.java, Long::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(pm, home, null, 0L, 0)
        @Suppress("UNCHECKED_CAST")
        val list = slice.javaClass.getMethod("getList").invoke(slice) as List<ResolveInfo>
        val set = list.map { ComponentName(it.activityInfo.packageName, it.activityInfo.name) }.toTypedArray()
        val f = IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_HOME); addCategory(Intent.CATEGORY_DEFAULT) }
        ipm.getMethod("addPreferredActivity", IntentFilter::class.java, Int::class.javaPrimitiveType, Array<ComponentName>::class.java,
            ComponentName::class.java, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
            .invoke(pm, f, IntentFilter.MATCH_CATEGORY_EMPTY, set, target, 0, true)
        println("pinned ${target.flattenToShortString()} over ${set.size} home apps")
    }
}
