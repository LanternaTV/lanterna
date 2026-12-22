package app.lanterna.meter

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View

/** Small line icons drawn with paths (no icon fonts or image assets), in a 24-unit box. */
class Icon(c: Context, private val kind: String, private var color: Int) : View(c) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val f = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    fun tint(c: Int) { color = c; invalidate() }

    override fun onDraw(cv: Canvas) {
        val s = minOf(width, height) / 24f
        cv.save(); cv.translate((width - 24 * s) / 2, (height - 24 * s) / 2); cv.scale(s, s)
        p.color = color; f.color = color; p.strokeWidth = 2f
        val path = Path()
        when (kind) {
            "back" -> { path.moveTo(10f, 6f); path.lineTo(4f, 12f); path.lineTo(10f, 18f); path.moveTo(4f, 12f); path.lineTo(20f, 12f); cv.drawPath(path, p) }
            "home" -> { path.moveTo(4f, 11f); path.lineTo(12f, 4f); path.lineTo(20f, 11f); path.moveTo(6f, 9.5f); path.lineTo(6f, 20f); path.lineTo(18f, 20f); path.lineTo(18f, 9.5f)
                path.moveTo(10f, 20f); path.lineTo(10f, 14f); path.lineTo(14f, 14f); path.lineTo(14f, 20f); cv.drawPath(path, p) }
            "quick" -> { for ((y, x) in listOf(7f to 15f, 12f to 8f, 17f to 13f)) { cv.drawLine(4f, y, 20f, y, p); cv.drawCircle(x, y, 2.2f, f) } }
            "keyboard" -> { cv.drawRoundRect(RectF(3f, 6f, 21f, 18f), 2.5f, 2.5f, p)
                for (x in listOf(7f, 10f, 13f, 16f)) { cv.drawCircle(x, 10f, 0.9f, f) }; cv.drawLine(8f, 14.5f, 16f, 14.5f, p) }
            "mic" -> { cv.drawRoundRect(RectF(9f, 3f, 15f, 14f), 3f, 3f, p); path.moveTo(6f, 11f); path.cubicTo(6f, 18f, 18f, 18f, 18f, 11f)
                path.moveTo(12f, 17f); path.lineTo(12f, 21f); cv.drawPath(path, p) }
            "play" -> { path.moveTo(5f, 5f); path.lineTo(13f, 12f); path.lineTo(5f, 19f); path.close(); cv.drawPath(path, f)
                cv.drawRect(15f, 5f, 17.2f, 19f, f); cv.drawRect(19f, 5f, 21.2f, 19f, f) }
            "rew" -> { path.moveTo(12f, 6f); path.lineTo(4f, 12f); path.lineTo(12f, 18f); path.close(); path.moveTo(20f, 6f); path.lineTo(12f, 12f); path.lineTo(20f, 18f); path.close(); cv.drawPath(path, f) }
            "ff" -> { path.moveTo(12f, 6f); path.lineTo(20f, 12f); path.lineTo(12f, 18f); path.close(); path.moveTo(4f, 6f); path.lineTo(12f, 12f); path.lineTo(4f, 18f); path.close(); cv.drawPath(path, f) }
            "voldown", "volup", "mute" -> {
                path.moveTo(3f, 9.5f); path.lineTo(7f, 9.5f); path.lineTo(11.5f, 5.5f); path.lineTo(11.5f, 18.5f); path.lineTo(7f, 14.5f); path.lineTo(3f, 14.5f); path.close(); cv.drawPath(path, f)
                when (kind) {
                    "voldown" -> cv.drawLine(15f, 12f, 20f, 12f, p)
                    "volup" -> { cv.drawLine(15f, 12f, 21f, 12f, p); cv.drawLine(18f, 9f, 18f, 15f, p) }
                    else -> { cv.drawLine(15f, 9f, 21f, 15f, p); cv.drawLine(21f, 9f, 15f, 15f, p) }
                }
            }
            "dots" -> { for (x in listOf(5f, 12f, 19f)) cv.drawCircle(x, 12f, 1.8f, f) }
            "pad" -> { cv.drawRoundRect(RectF(4f, 4f, 20f, 20f), 4f, 4f, p); cv.drawCircle(12f, 12f, 2f, f) }
            "dpad" -> { path.moveTo(12f, 3f); path.lineTo(15f, 7f); path.lineTo(9f, 7f); path.close(); path.moveTo(12f, 21f); path.lineTo(15f, 17f); path.lineTo(9f, 17f); path.close()
                path.moveTo(3f, 12f); path.lineTo(7f, 9f); path.lineTo(7f, 15f); path.close(); path.moveTo(21f, 12f); path.lineTo(17f, 9f); path.lineTo(17f, 15f); path.close(); cv.drawPath(path, f)
                cv.drawCircle(12f, 12f, 2.4f, p) }
            "up", "down", "left", "right" -> {
                cv.save(); cv.rotate(when (kind) { "up" -> 0f; "right" -> 90f; "down" -> 180f; else -> 270f }, 12f, 12f)
                path.moveTo(6f, 15f); path.lineTo(12f, 9f); path.lineTo(18f, 15f); cv.drawPath(path, p); cv.restore() }
            "meter" -> { cv.drawRoundRect(RectF(3f, 7f, 21f, 19f), 3f, 3f, p); cv.drawCircle(12f, 13f, 3.5f, p); cv.drawLine(8f, 7f, 10f, 4.5f, p); cv.drawLine(10f, 4.5f, 14f, 4.5f, p); cv.drawLine(14f, 4.5f, 16f, 7f, p) }
        }
        cv.restore()
    }
}
