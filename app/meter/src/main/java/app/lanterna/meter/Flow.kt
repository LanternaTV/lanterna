package app.lanterna.meter

import android.content.Context
import android.view.ViewGroup

/** Lays children out left to right, wrapping onto new lines (chips). */
class Flow(c: Context) : ViewGroup(c) {
    private val gap = (8 * c.resources.displayMetrics.density).toInt()
    override fun onMeasure(ws: Int, hs: Int) {
        val maxW = MeasureSpec.getSize(ws)
        var x = 0; var y = 0; var line = 0
        for (i in 0 until childCount) {
            val v = getChildAt(i); measureChild(v, MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST), MeasureSpec.UNSPECIFIED)
            if (x > 0 && x + v.measuredWidth > maxW) { x = 0; y += line + gap; line = 0 }
            x += v.measuredWidth + gap; line = maxOf(line, v.measuredHeight)
        }
        setMeasuredDimension(maxW, y + line)
    }
    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val maxW = r - l
        var x = 0; var y = 0; var line = 0
        for (i in 0 until childCount) {
            val v = getChildAt(i)
            if (x > 0 && x + v.measuredWidth > maxW) { x = 0; y += line + gap; line = 0 }
            v.layout(x, y, x + v.measuredWidth, y + v.measuredHeight)
            x += v.measuredWidth + gap; line = maxOf(line, v.measuredHeight)
        }
    }
}
