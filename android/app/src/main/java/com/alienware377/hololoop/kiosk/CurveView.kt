package com.alienware377.hololoop.kiosk

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.MotionEvent
import android.view.View
import com.alienware377.hololoop.fx.FxDefs
import com.alienware377.hololoop.fx.FxMath
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A square curve editor: the curves of the [Source] drawn over each other, and the points of the
 * [channel] being edited, which you drag up and down. Each point stays at its own input. A touch
 * that does not land on a point is left to the page, so it still scrolls. The tone curves of the
 * filters (five points on four curves) and the depth curve (nine points on one) both use it.
 */
@SuppressLint("ViewConstructor")
class CurveView(context: Context, private val source: Source) : View(context) {

    interface Source {
        /** Point values of curve [ch] (0 all, 1 red, 2 green, 3 blue for the tone curves), 0..[top]. */
        fun points(ch: Int): IntArray
        fun setPoint(ch: Int, i: Int, v: Int)

        /** How many curves there are. */
        val channels: Int get() = 4
        /** Where the points sit across the picture, 0..1. */
        val xs: FloatArray get() = FxMath.CURVE_X
        /** The value of the top of the picture. */
        val top: Int get() = 100
        /** False draws the curve greyed out: its points are kept but it does nothing. */
        val enabled: Boolean get() = true
        /** Labels for the left and right ends of the bottom edge, with a ramp from dark to light behind them. */
        val ends: Pair<String, String>? get() = null
        fun name(i: Int): String = FxDefs.CURVE_POINTS[i].second
        fun valueText(v: Int): String = v.toString()
        /** The curve through points of height 0..1 as a function of the input 0..1. */
        fun curve(ys: FloatArray): (Float) -> Float = FxMath.curveTangents(ys).let { m -> { t -> FxMath.curveAt(ys, m, t) } }
        /** Point [i] of curve [ch] dragged to [v]; [start] holds the curve's points as they were when the finger went down. */
        fun drag(ch: Int, i: Int, v: Int, start: IntArray) = setPoint(ch, i, v)
    }

    var channel = 0
        set(v) { field = v; invalidate() }

    private val dp = resources.displayMetrics.density
    private var drag = -1
    /** Where the finger went down, the dragged point's value then, and every point then, so the point moves with the finger instead of jumping to it. */
    private var downY = 0f
    private var downV = 0
    private var downPts = IntArray(0)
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
        source.ends?.let { (far, near) ->
            // dark to light along the bottom: the far tones on the left, the near ones on the right
            val bar = 10 * dp
            fill.shader = LinearGradient(box.left, 0f, box.right, 0f, Color.rgb(8, 9, 14), Color.rgb(235, 238, 245), Shader.TileMode.CLAMP)
            c.drawRoundRect(box.left + 8 * dp, box.bottom - bar - 6 * dp, box.right - 8 * dp, box.bottom - 6 * dp, 4 * dp, 4 * dp, fill)
            fill.shader = null
            label.textSize = 12f * dp; label.color = Color.parseColor("#98A0B3")
            c.drawText(far, box.left + 10 * dp, box.bottom - bar - 12 * dp, label)
            c.drawText(near, box.right - 10 * dp - label.measureText(near), box.bottom - bar - 12 * dp, label)
            label.textSize = 13f * dp; label.color = Color.WHITE
        }
        line.strokeWidth = 1 * dp
        line.color = Color.parseColor("#33394D")
        for (q in 1..3) {
            val t = box.width() * q / 4f
            c.drawLine(box.left + t, box.top, box.left + t, box.bottom, line)
            c.drawLine(box.left, box.top + t, box.right, box.top + t, line)
        }
        c.drawLine(box.left, box.bottom, box.right, box.top, line)

        // the other curves faint and underneath, the one being edited on top
        for (ch in (0 until source.channels).sortedBy { if (it == channel) 1 else 0 }) {
            val f = source.curve(ys(ch))
            path.reset()
            for (i in 0..64) {
                val t = i / 64f
                val px = box.left + t * box.width(); val py = box.bottom - f(t) * box.height()
                if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
            val mine = ch == channel
            line.color = if (source.enabled) COLORS[ch] else GREYED
            line.alpha = if (mine) 255 else 80
            line.strokeWidth = (if (mine) 3f else 2f) * dp
            c.drawPath(path, line)
        }
        line.alpha = 255

        val ys = ys(channel)
        for (i in ys.indices) {
            val (px, py) = pointAt(i, ys[i])
            fill.color = if (source.enabled) COLORS[channel] else GREYED
            c.drawCircle(px, py, (if (i == drag) 10f else 7f) * dp, fill)
            line.color = Color.parseColor("#0A0C16"); line.strokeWidth = 2 * dp
            c.drawCircle(px, py, (if (i == drag) 10f else 7f) * dp, line)
        }
        if (drag >= 0) {
            val t = "${source.name(drag)}: ${source.valueText(source.points(channel)[drag])}"
            c.drawText(t, box.left + 10 * dp, box.top + 20 * dp, label)
        }
    }

    private fun ys(ch: Int) = source.points(ch).let { p -> FloatArray(p.size) { p[it] / source.top.toFloat() } }

    private fun pointAt(i: Int, y: Float) = (box.left + source.xs[i] * box.width()) to (box.bottom - y * box.height())

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        area()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val pts = source.points(channel)
                val reach = 26 * dp
                drag = pts.indices.filter { i ->
                    val (px, py) = pointAt(i, pts[i] / source.top.toFloat())
                    abs(px - e.x) <= reach && abs(py - e.y) <= reach
                }.minByOrNull { i ->
                    val (px, py) = pointAt(i, pts[i] / source.top.toFloat())
                    (px - e.x) * (px - e.x) + (py - e.y) * (py - e.y)
                } ?: -1
                if (drag < 0) return false
                downY = e.y; downV = pts[drag]; downPts = pts.copyOf()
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
        val top = source.top
        val v = (downV + (downY - y) / box.height() * top).roundToInt().coerceIn(0, top)
        if (source.points(channel)[drag] != v) source.drag(channel, drag, v, downPts)
        invalidate()
    }

    companion object {
        /** All, red, green, blue. */
        val COLORS = intArrayOf(Color.WHITE, Color.rgb(255, 96, 96), Color.rgb(96, 220, 120), Color.rgb(110, 160, 255))
        private val GREYED = Color.rgb(120, 128, 160)
    }
}
