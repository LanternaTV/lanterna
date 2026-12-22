package app.lanterna

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import org.json.JSONObject

/**
 * "Help support your model" saves pictures of XGIMI's settings pages, and those can show the serial number, MAC
 * addresses, the projector's and paired phones' names, Wi-Fi networks and the owner's region. Before a picture is
 * saved it is read on the projector (OCR) and private text is painted over:
 *  - the value next to a private label (serial, MAC, CMIIT, IP, device/Bluetooth name, account…), same row and the line below;
 *  - anything shaped like a MAC/IP address, a serial number or an e-mail, and quoted names (“我的RS30 Pro”);
 *  - on Bluetooth, Wi-Fi and account pages: every line that isn't a known settings phrase (device and network names).
 * The location picker is never saved. If the picture can't be read, it isn't saved: fail closed.
 */
object PageMask {
    private val ocr by lazy { TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build()) }
    @Volatile private var known: Set<String>? = null

    private val PRIVATE_LABEL = Regex("序列号|串号|SN\\b|S/N|MAC|CMIIT|核准|IP地址|IP\\b|设备名称|蓝牙名称|本机名称|名称|账号|帐号|账户|手机号|邮箱|IMEI|所在地|地区",
        RegexOption.IGNORE_CASE)
    private val PRIVATE_VALUE = listOf(
        Regex("([0-9A-Fa-f]{2}[:-]){3,}[0-9A-Fa-f]{2}"),                 // MAC (also partly read)
        Regex("(?<![0-9.])\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}(?![0-9.])"),  // IP
        Regex("\\b(?=[A-Z0-9]*\\d)(?=[A-Z0-9]*[A-Z])[A-Z0-9]{9,}\\b"),       // serial / CMIIT ID (letters and digits, no separators)
        Regex("[\\w.+-]+@[\\w-]+\\.[\\w.]+"),                             // e-mail
        Regex("[“\"「『].+?[”\"」』]|[“\"「『].*$|^.*[”\"」』]"),               // quoted names, also when wrapped over lines
    )
    /** Pages that list other people's or the owner's devices, networks or accounts. */
    private val SENSITIVE_PAGE = Regex("蓝牙|WLAN|Wi-?Fi|无线网络|我的设备|可用设备|已配对|账号|帐号|登录|热点", RegexOption.IGNORE_CASE)
    /** Never saved: the owner's region. */
    private val LOCATION_PAGE = Regex("LocationSelector|location", RegexOption.IGNORE_CASE)

    private fun norm(s: String) = s.replace(Regex("[\\s\\p{Punct}“”‘’，。：；、（）【】《》〈〉〉>›…·]"), "")

    private fun known(c: Context): Set<String> = known ?: runCatching {
        val j = JSONObject(c.assets.open("xgimi_zh_en.json").bufferedReader().readText())
        j.keys().asSequence().map { norm(it) }.filter { it.isNotEmpty() }.toHashSet()
    }.getOrDefault(hashSetOf()).also { known = it }

    class Result(val picture: Bitmap?, val covered: Int, val note: String)

    /** Reads and covers [bmp] (not recycled). Calls [done] on the main thread. */
    fun cover(c: Context, bmp: Bitmap, window: String, done: (Result) -> Unit) {
        if (LOCATION_PAGE.containsMatchIn(window)) return done(Result(null, 0, "location page: picture not saved"))
        runCatching {
            ocr.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener { t -> done(runCatching { apply(c, bmp, t) }.getOrElse { Result(null, 0, "picture not saved: ${it.javaClass.simpleName}") }) }
                .addOnFailureListener { done(Result(null, 0, "picture not saved: couldn't check it for private details")) }
        }.onFailure { done(Result(null, 0, "picture not saved: couldn't check it for private details")) }
    }

    /** Same, blocking (off the main thread). For the self-check. */
    fun coverBlocking(c: Context, bmp: Bitmap, window: String): Result {
        if (LOCATION_PAGE.containsMatchIn(window)) return Result(null, 0, "location page: picture not saved")
        var r = Result(null, 0, "picture not saved: timed out")
        // Tasks.await refuses the main thread (dumpsys calls come in there): wait on a worker.
        val t = Thread {
            r = runCatching { apply(c, bmp, Tasks.await(ocr.process(InputImage.fromBitmap(bmp, 0)), 30, java.util.concurrent.TimeUnit.SECONDS)) }
                .getOrElse { Result(null, 0, "picture not saved: ${it.javaClass.simpleName}") }
        }
        t.start(); t.join(35_000)
        return r
    }

    private fun apply(c: Context, bmp: Bitmap, t: Text): Result {
        val lines = t.textBlocks.flatMap { b -> b.lines.mapNotNull { l -> l.boundingBox?.let { Triple(l.text, Rect(it), b) } } }
        val all = lines.joinToString("\n") { it.first }
        // A picker of provinces/cities that the window name didn't give away.
        if (Regex("省.*市|市.*(区|县)").containsMatchIn(all) && Regex("选择|地区|位置|所在").containsMatchIn(all))
            return Result(null, 0, "location page: picture not saved")
        val sensitive = SENSITIVE_PAGE.containsMatchIn(all)
        val kn = known(c)
        val hide = HashSet<Rect>()
        val hideBlocks = HashSet<Text.TextBlock>()
        for ((text, box, block) in lines) {
            if (PRIVATE_VALUE.any { it.containsMatchIn(text) }) {
                hide += box
                if (Regex("[“\"「『”」』]").containsMatchIn(text)) hideBlocks += block   // a quoted name may wrap
            }
            if (sensitive && norm(text).let { it.isNotEmpty() && it !in kn }) hide += box
            if (PRIVATE_LABEL.containsMatchIn(text)) {
                // The label's value: to its right on the same row, or right under it (two-line rows).
                val h = box.height().coerceAtLeast(20)
                lines.forEach { (_, o, _) ->
                    val sameRow = kotlin.math.abs(o.centerY() - box.centerY()) < h * 0.7 && o.left >= box.left && o != box
                    val below = o.top >= box.bottom - 4 && o.top - box.bottom < h * 1.6 && o.left < box.right + h * 4 && o.right > box.left - h
                    if (sameRow || below) hide += o
                }
                // The label itself may carry the value ("SN: HMEB…").
                if (Regex("[:：]\\s*\\S").containsMatchIn(text) || text.length > 14) hide += box
            }
        }
        hideBlocks.forEach { b -> b.lines.forEach { l -> l.boundingBox?.let { hide += Rect(it) } } }
        if (hide.isEmpty()) return Result(bmp, 0, "nothing private found")
        val out = bmp.copy(Bitmap.Config.ARGB_8888, true)
        val cv = Canvas(out)
        val p = Paint().apply { color = Color.rgb(40, 40, 40) }
        val pad = 6
        hide.forEach { r -> cv.drawRect((r.left - pad).toFloat(), (r.top - pad).toFloat(), (r.right + pad).toFloat(), (r.bottom + pad).toFloat(), p) }
        return Result(out, hide.size, "covered ${hide.size} private line(s)" + if (sensitive) " (device/network page: unknown names covered)" else "")
    }
}
