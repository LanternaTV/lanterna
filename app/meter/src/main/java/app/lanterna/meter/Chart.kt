package app.lanterna.meter

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/** A small log–log chart: measured curves against reference lines. */
class Chart(c: Context) : View(c) {
    class Series(val name: String, val pts: List<Pair<Double, Double>>, val color: Int, val dashed: Boolean = false, val dots: Boolean = true)
    class Data(val xLabel: String, val yLabel: String, val series: List<Series>, val xFmt: (Double) -> String = ::num)

    var data: Data? = null; set(v) { field = v; visibility = if (v == null) GONE else VISIBLE; invalidate() }
    private val d = resources.displayMetrics.density
    private val axis = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x33FFFFFF; strokeWidth = d }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF9A9A9A.toInt(); textSize = 11 * d }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.2f * d; strokeJoin = Paint.Join.ROUND }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onMeasure(w: Int, h: Int) {
        val width = MeasureSpec.getSize(w)
        setMeasuredDimension(width, (width * 0.72).toInt())
    }

    override fun onDraw(cv: Canvas) {
        val dt = data ?: return
        val all = dt.series.flatMap { it.pts }.filter { it.first > 0 && it.second > 0 }
        if (all.isEmpty()) return
        val x0 = floor(log10(all.minOf { it.first })); val x1 = ceil(log10(all.maxOf { it.first })).coerceAtLeast(x0 + 1)
        val y0 = floor(log10(all.minOf { it.second })); val y1 = ceil(log10(all.maxOf { it.second })).coerceAtLeast(y0 + 1)
        val l = 44 * d; val r = width - 10 * d; val t = 26 * d; val b = height - 30 * d
        fun px(x: Double) = (l + (log10(x) - x0) / (x1 - x0) * (r - l)).toFloat()
        fun py(y: Double) = (b - (log10(y) - y0) / (y1 - y0) * (b - t)).toFloat()
        // grid: 1, 2, 5 per decade
        for (e in x0.toInt()..x1.toInt()) for (m in listOf(1, 2, 5)) {
            val v = m * 10.0.pow(e); if (log10(v) > x1 + 1e-9) continue
            cv.drawLine(px(v), t, px(v), b, axis)
            if (m != 2 || x1 - x0 <= 2) cv.drawText(dt.xFmt(v), px(v) - label.measureText(dt.xFmt(v)) / 2, b + 16 * d, label)
        }
        for (e in y0.toInt()..y1.toInt()) for (m in listOf(1, 2, 5)) {
            val v = m * 10.0.pow(e); if (log10(v) > y1 + 1e-9) continue
            cv.drawLine(l, py(v), r, py(v), axis)
            if (m != 2 || y1 - y0 <= 2) cv.drawText(num(v), l - label.measureText(num(v)) - 6 * d, py(v) + 4 * d, label)
        }
        cv.drawText(dt.yLabel, l, 14 * d, label)
        cv.drawText(dt.xLabel, r - label.measureText(dt.xLabel), height - 4f * d, label)
        // series + legend
        var lx = l + label.measureText(dt.yLabel) + 18 * d
        for (s in dt.series) {
            val pts = s.pts.filter { it.first > 0 && it.second > 0 }
            line.color = s.color; line.pathEffect = if (s.dashed) DashPathEffect(floatArrayOf(6 * d, 5 * d), 0f) else null
            line.strokeWidth = if (s.dashed) 1.4f * d else 2.2f * d
            val p = Path()
            pts.forEachIndexed { i, (x, y) -> if (i == 0) p.moveTo(px(x), py(y)) else p.lineTo(px(x), py(y)) }
            cv.save(); cv.clipRect(l, t, r, b); cv.drawPath(p, line)
            if (s.dots) { dot.color = s.color; pts.forEach { (x, y) -> cv.drawCircle(px(x), py(y), 2.8f * d, dot) } }
            cv.restore()
            if (s.name.isNotEmpty()) {
                dot.color = s.color; cv.drawRect(lx, 7 * d, lx + 10 * d, 15 * d, dot)
                label.color = 0xFFD0D0D0.toInt(); cv.drawText(s.name, lx + 14 * d, 15 * d, label); label.color = 0xFF9A9A9A.toInt()
                lx += label.measureText(s.name) + 26 * d
            }
        }
    }

    companion object {
        fun num(v: Double): String = when {
            v >= 1000 -> "${(v / 1000).let { if (it % 1.0 == 0.0) it.toInt().toString() else "%.1f".format(it) }}k"
            v >= 1 -> if (v % 1.0 == 0.0) v.toInt().toString() else "%.1f".format(v)
            v >= 0.01 -> "%.2f".format(v).trimEnd('0').trimEnd('.')
            else -> "%.3f".format(v)
        }
    }
}
