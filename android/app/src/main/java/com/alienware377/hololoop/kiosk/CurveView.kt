package com.alienware377.hololoop.kiosk

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import com.alienware377.hololoop.fx.FxDefs
import com.alienware377.hololoop.fx.FxMath
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A square tone-curve editor: the four curves drawn over each other, and the five points of the
 * [channel] being edited, which you drag up and down. Each point stays at its own input. A touch
 * that does not land on a point is left to the page, so it still scrolls.
 */
@SuppressLint("ViewConstructor")
class CurveView(context: Context, private val source: Source) : View(context) {

    interface Source {
        /** Point outputs 0..100 of curve [ch] (0 all, 1 red, 2 green, 3 blue). */
        fun points(ch: Int): IntArray
        fun setPoint(ch: Int, i: Int, v: Int)
    }

    var channel = 0
        set(v) { field = v; invalidate() }

    private val dp = resources.displayMetrics.density
    private var drag = -1
    /** Where the finger went down and the dragged point's value then, so the point moves with the finger instead of jumping to it. */
    private var downY = 0f
    private var downV = 0
    private val box = RectF()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 13f * dp }
    private val path = Path()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val side = minOf(w, (340 * dp).toInt())
        setMeasuredDimension(w, side)
    }

    private fun area() {
        val side = minOf(width, height).toFloat() - 16 * dp
        val x = (width - side) / 2f
        box.set(x, 8 * dp, x + side, 8 * dp + side)
    }

    override fun onDraw(c: Canvas) {
        area()
        fill.color = Color.parseColor("#1A1E2C")
        c.drawRoundRect(box, 10 * dp, 10 * dp, fill)
        line.strokeWidth = 1 * dp
        line.color = Color.parseColor("#33394D")
        for (q in 1..3) {
            val t = box.width() * q / 4f
            c.drawLine(box.left + t, box.top, box.left + t, box.bottom, line)
            c.drawLine(box.left, box.top + t, box.right, box.top + t, line)
        }
        c.drawLine(box.left, box.bottom, box.right, box.top, line)

        // the other curves faint and underneath, the one being edited on top
        for (ch in (0..3).sortedBy { if (it == channel) 1 else 0 }) {
            val ys = ys(ch)
            val m = FxMath.curveTangents(ys)
            path.reset()
            for (i in 0..64) {
                val t = i / 64f
                val px = box.left + t * box.width(); val py = box.bottom - FxMath.curveAt(ys, m, t) * box.height()
                if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
            val mine = ch == channel
            line.color = COLORS[ch]
            line.alpha = if (mine) 255 else 80
            line.strokeWidth = (if (mine) 3f else 2f) * dp
            c.drawPath(path, line)
        }
        line.alpha = 255

        val ys = ys(channel)
        for (i in ys.indices) {
            val (px, py) = pointAt(i, ys[i])
            fill.color = COLORS[channel]
            c.drawCircle(px, py, (if (i == drag) 10f else 7f) * dp, fill)
            line.color = Color.parseColor("#0A0C16"); line.strokeWidth = 2 * dp
            c.drawCircle(px, py, (if (i == drag) 10f else 7f) * dp, line)
        }
        if (drag >= 0) {
            val t = "${FxDefs.CURVE_POINTS[drag].second}: ${(ys[drag] * 100).roundToInt()}"
            c.drawText(t, box.left + 10 * dp, box.top + 20 * dp, label)
        }
    }

    private fun ys(ch: Int) = source.points(ch).let { p -> FloatArray(p.size) { p[it] / 100f } }

    private fun pointAt(i: Int, y: Float) = (box.left + FxMath.CURVE_X[i] * box.width()) to (box.bottom - y * box.height())

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        area()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val pts = source.points(channel)
                val reach = 26 * dp
                drag = pts.indices.filter { i ->
                    val (px, py) = pointAt(i, pts[i] / 100f)
                    abs(px - e.x) <= reach && abs(py - e.y) <= reach
                }.minByOrNull { i ->
                    val (px, py) = pointAt(i, pts[i] / 100f)
                    (px - e.x) * (px - e.x) + (py - e.y) * (py - e.y)
                } ?: -1
                if (drag < 0) return false
                downY = e.y; downV = pts[drag]
                parent?.requestDisallowInterceptTouchEvent(true)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> if (drag >= 0) moveTo(e.y)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                drag = -1
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
            }
        }
        return true
    }

    private fun moveTo(y: Float) {
        val v = (downV + (downY - y) / box.height() * 100f).roundToInt().coerceIn(0, 100)
        if (source.points(channel)[drag] != v) source.setPoint(channel, drag, v)
        invalidate()
    }

    companion object {
        /** All, red, green, blue. */
        val COLORS = intArrayOf(Color.WHITE, Color.rgb(255, 96, 96), Color.rgb(96, 220, 120), Color.rgb(110, 160, 255))
    }
}
