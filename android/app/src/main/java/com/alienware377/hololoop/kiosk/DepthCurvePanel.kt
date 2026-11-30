package com.alienware377.hololoop.kiosk

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.alienware377.hololoop.R
import com.alienware377.hololoop.model.DepthCurve
import com.alienware377.hololoop.model.Look
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The depth curve in the phone's 3D look section: a switch with a chevron beside it, which folds the nine-dot
 * graph to drag, the ready-made curves and the reset away (folded to begin with). [look] reads the settings in use, [change] changes them (as this phone's own).
 */
class DepthCurvePanel(
    private val ctx: Context, private val look: () -> Look, private val change: ((Look) -> Look) -> Unit,
    /** Whether the options are unfolded, and a way to remember it. */
    private val open: () -> Boolean = { true }, private val setOpen: (Boolean) -> Unit = {},
) {

    private val dp = ctx.resources.displayMetrics.density
    private fun px(v: Int) = (v * dp).toInt()
    private var syncing = false
    private lateinit var switch: MaterialSwitch
    private lateinit var graph: CurveView
    private var chips: List<Chip> = emptyList()

    private fun edit(e: (Look) -> Look) { change(e); refresh() }

    private fun label(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(ctx).apply {
        text = t; textSize = size; setTextColor(color); if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private val source = object : CurveView.Source {
        override val channels get() = 1
        override val xs = FloatArray(DepthCurve.N) { it / (DepthCurve.N - 1f) }
        override val top get() = DepthCurve.TOP
        override val enabled get() = look().depthCurveOn
        override val ends get() = "far" to "near"
        override fun points(ch: Int) = look().depthCurve.toIntArray()
        override fun setPoint(ch: Int, i: Int, v: Int) = drag(ch, i, v, points(ch))
        override fun name(i: Int) = DepthCurve.NAMES[i]
        override fun valueText(v: Int) = percent(v)
        override fun curve(ys: FloatArray): (Float) -> Float {
            val f = DepthCurve.function(ys.map { (it * DepthCurve.TOP).roundToInt() })
            return { t -> f(t.toDouble()).toFloat() }
        }
        override fun drag(ch: Int, i: Int, v: Int, start: IntArray) {
            // near the straight line a dot snaps onto it, so the flat curve is easy to get back
            val flat = DepthCurve.IDENTITY[i]
            val to = if (abs(v - flat) <= SNAP) flat else v
            val pts = DepthCurve.withPoint(start.toList(), i, to)
            val now = look()
            if (pts != now.depthCurve || !now.depthCurveOn) edit { it.copy(depthCurve = pts, depthCurveOn = true) }
        }
    }

    fun build(): View {
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(0, px(12), 0, 0) }
        switch = MaterialSwitch(ctx).apply {
            text = "Depth curve"; setTextColor(TEXT)
            setOnCheckedChangeListener { _, on -> if (!syncing) edit { it.copy(depthCurveOn = on) } }
        }
        // the switch stays where it is; the chevron beside it folds everything below
        val head = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(switch, LinearLayout.LayoutParams(0, -2, 1f))
        val chevron = TextView(ctx, null, 0, R.style.LoopChevron).apply {
            setPadding(px(14), px(8), px(6), px(8))
            contentDescription = "Show or hide the depth curve options"
            rotation = if (open()) 90f else 0f
        }
        head.addView(chevron, LinearLayout.LayoutParams(-2, -2))
        col.addView(head)
        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; visibility = if (open()) View.VISIBLE else View.GONE }
        col.addView(body)
        chevron.setOnClickListener {
            val now = body.visibility != View.VISIBLE
            body.visibility = if (now) View.VISIBLE else View.GONE
            chevron.animate().rotation(if (now) 90f else 0f).setDuration(150).start()
            setOpen(now)
        }
        body.addView(label(HELP, 13f, DIM))
        graph = CurveView(ctx, source)
        body.addView(graph, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(6) })

        body.addView(label("Ready-made curves", 13f, DIM).apply { setPadding(0, px(8), 0, 0) })
        val group = ChipGroup(ctx).apply { isSingleSelection = true }
        chips = DepthCurve.PRESETS.map { p ->
            Chip(ctx, null, com.google.android.material.R.attr.chipStyle).apply {
                text = p.name; isCheckable = true; id = View.generateViewId()
                setOnClickListener { if (!syncing) edit { it.copy(depthCurve = p.points, depthCurveOn = true) } }
            }.also { group.addView(it) }
        }
        body.addView(group)
        body.addView(MaterialButton(ctx, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = "Reset depth curve"; setOnClickListener { edit { it.copy(depthCurve = DepthCurve.IDENTITY) } }
        })
        refresh()
        return col
    }

    /** Show the settings as they are now (after a change here, on the Go, or from the PC). */
    fun refresh() {
        if (!::switch.isInitialized) return
        syncing = true
        try {
            val l = look()
            if (switch.isChecked != l.depthCurveOn) switch.isChecked = l.depthCurveOn
            graph.invalidate()
            DepthCurve.PRESETS.forEachIndexed { i, p -> chips[i].isChecked = p.points == l.depthCurve }
        } finally { syncing = false }
    }

    companion object {
        private val TEXT = Color.parseColor("#E9ECF3")
        private val DIM = Color.parseColor("#98A0B3")
        /** How close to the flat line a dragged dot snaps onto it, in per mille. */
        private const val SNAP = 8
        const val HELP = "Left dots move far things, right dots move near things. Up brings them closer, down pushes them back."

        /** 0..1000 as a percent of depth, one decimal only when there is one (12.5%). */
        fun percent(v: Int) = if (v % 10 == 0) "${v / 10}%" else "${v / 10}.${v % 10}%"
    }
}
