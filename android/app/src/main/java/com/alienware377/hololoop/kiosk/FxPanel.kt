package com.alienware377.hololoop.kiosk

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.RangeSlider
import com.google.android.material.slider.Slider
import com.alienware377.hololoop.R
import com.alienware377.hololoop.fx.FxDefs
import com.alienware377.hololoop.fx.FxMath
import com.alienware377.hololoop.fx.FxState

/**
 * The video filters on the phone: every filter as a slider, its extras under it once it is on,
 * and the same ready-made looks as the Go's own menu. Built in code, filled into [host].
 */
class FxPanel(private val ctx: Context, private val host: Host) {

    interface Host {
        val fx: FxState
        fun setFx(s: FxState)
        fun closeFx()
    }

    private val dp = ctx.resources.displayMetrics.density
    private fun px(v: Int) = (v * dp).toInt()
    private val refreshers = ArrayList<() -> Unit>()
    private var syncing = false

    private fun label(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(ctx).apply {
        text = t; textSize = size; setTextColor(color); if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    fun build(): View {
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(px(18), px(4), px(18), px(32)) }

        // header
        val head = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(px(22), px(22), px(12), px(6)) }
        val titles = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(label("Video filters", 20f, TEXT, true))
        titles.addView(label("Also on the Go: press its play button twice to open the menu there.", 13f, DIM))
        head.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(MaterialButton(ctx, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = ctx.getString(R.string.loop_close); setOnClickListener { host.closeFx() }
        })

        // master switch, looks, reset
        val bar = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val sw = MaterialSwitch(ctx).apply {
            text = "Filters on"; setTextColor(TEXT)
            setOnCheckedChangeListener { _, b -> if (!syncing) host.setFx(host.fx.withOn(b)) }
        }
        refreshers += { sw.isChecked = host.fx.on }
        bar.addView(sw, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            text = "Looks"
            setOnClickListener { v ->
                PopupMenu(ctx, v).apply {
                    FxDefs.PRESETS.forEachIndexed { i, p -> menu.add(0, i, i, p.name) }
                    setOnMenuItemClickListener { host.setFx(host.fx.withPreset(FxDefs.PRESETS[it.itemId])); true }
                }.show()
            }
        })
        col.addView(bar)

        for (g in FxDefs.Group.values()) {
            col.addView(label(g.title, 15f, ACCENT, true).apply { setPadding(0, px(18), 0, px(2)) })
            val inGroup = FxDefs.FILTERS.filter { it.group == g }
            when {
                g == FxDefs.Group.HSL -> col.addView(mixerBlock(inGroup))
                g == FxDefs.Group.CURVES -> col.addView(curveBlock(inGroup))
                else -> for (f in inGroup) col.addView(if (f.amountless) partsBlock(f, inGroup.size > 1) else filterBlock(f))
            }
        }

        val scroll = ScrollView(ctx).apply { addView(col); isFillViewport = true }
        val page = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        page.addView(head)
        page.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        refresh()
        return page
    }

    private fun filterBlock(f: FxDefs.Filter): View {
        val box = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(0, px(6), 0, px(2)) }
        val top = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val name = label(f.name, 15f, TEXT, true)
        val value = label("", 14f, DIM)
        val help = label(f.help, 13f, DIM).apply { visibility = View.GONE }
        name.setOnClickListener { help.visibility = if (help.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        top.addView(name, LinearLayout.LayoutParams(0, -2, 1f)); top.addView(value)
        box.addView(top); box.addView(help)

        val slider = Slider(ctx).apply {
            valueFrom = f.amount.min.toFloat(); valueTo = f.amount.max.toFloat(); stepSize = 1f; isTickVisible = false
            // a slider around 0 would look half full at rest, so its track stays one colour
            if (f.bipolar) trackActiveTintList = trackInactiveTintList
            addOnChangeListener { _, v, user -> if (user && !syncing) host.setFx(host.fx.with(f.key, v.toInt())) }
        }
        box.addView(slider)

        val extras = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(px(14), 0, 0, px(4)) }
        val fields = f.fields.drop(1)
        var i = 0
        while (i < fields.size) {
            val fl = fields[i]
            val pair = fields.getOrNull(i + 1)
            if (fl.id.endsWith("_lo") && pair != null && pair.id.endsWith("_hi")) { extras.addView(rangeRow(fl, pair)); i += 2; continue }
            extras.addView(if (fl.isChoice) choiceRow(fl) else sliderRow(fl)); i++
        }
        box.addView(extras)

        refreshers += {
            val a = host.fx[f.key]
            if (slider.value.toInt() != a) slider.value = a.toFloat()
            value.text = if (a == 0) "Off" else f.amount.text(a)
            extras.visibility = if (a != 0 && fields.isNotEmpty()) View.VISIBLE else View.GONE
        }
        return box
    }

    /** A filter without a single amount (calibration, toning): all its settings, always shown. */
    private fun partsBlock(f: FxDefs.Filter, showName: Boolean): View {
        val box = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(0, px(2), 0, px(2)) }
        if (showName) box.addView(label(f.name, 15f, TEXT, true))
        box.addView(label(f.help, 13f, DIM).apply { setPadding(0, 0, 0, px(4)) })
        for (fl in f.fields) box.addView(if (fl.hue) hueRow(fl) else sliderRow(fl))
        box.addView(resetButton("Reset ${f.name.lowercase()}") { host.setFx(host.fx.reset(f)) })
        return box
    }

    private fun resetButton(t: String, act: () -> Unit) =
        MaterialButton(ctx, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = t; setOnClickListener { act() }
        }

    private fun dot(color: Int, size: Int, ring: Boolean = false) = View(ctx).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL; setColor(color)
            if (ring) setStroke(px(2), Color.parseColor("#0A0C16"))
        }
        layoutParams = LinearLayout.LayoutParams(px(size), px(size)).apply { marginEnd = px(8) }
    }

    private fun setDot(v: View, color: Int) { (v.background as GradientDrawable).setColor(color) }

    private fun sliderRow(fl: FxDefs.Field): View {
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val top = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        fl.dot?.let { top.addView(dot(it, 12)) }
        val t = label("", 13f, DIM)
        top.addView(t)
        val s = Slider(ctx).apply {
            valueFrom = fl.min.toFloat(); valueTo = fl.max.toFloat(); stepSize = 1f; isTickVisible = false
            if (fl.min < 0) trackActiveTintList = trackInactiveTintList
            addOnChangeListener { _, v, user -> if (user && !syncing) host.setFx(host.fx.with(fl.id, v.toInt())) }
        }
        row.addView(top); row.addView(s)
        refreshers += {
            val v = host.fx[fl.id]
            if (s.value.toInt() != v) s.value = v.toFloat()
            t.text = "${fl.label}: ${fl.text(v)}"
        }
        return row
    }

    /** A colour-wheel angle: eight quick colours, then a slider for any hue in between. */
    private fun hueRow(fl: FxDefs.Field): View {
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(0, px(4), 0, 0) }
        val top = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val now = dot(Color.WHITE, 14, ring = true)
        val t = label("", 13f, DIM)
        top.addView(now); top.addView(t)
        row.addView(top)
        val picks = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, px(6), 0, 0) }
        // picking a colour while its strength is 0 would show nothing, so it gets a little
        val satId = fl.id.removeSuffix("_hue") + "_sat"
        for ((name, deg) in FxDefs.BANDS) {
            val cell = FrameLayout(ctx).apply {
                contentDescription = name
                setOnClickListener {
                    var s = host.fx.with(fl.id, deg.toInt())
                    if (FxDefs.field(satId) != null && s[satId] == 0) s = s.with(satId, 25)
                    host.setFx(s)
                }
            }
            cell.addView(View(ctx).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(FxMath.hueColor(deg)) }
            }, FrameLayout.LayoutParams(px(26), px(26), Gravity.CENTER))
            picks.addView(cell, LinearLayout.LayoutParams(0, px(36), 1f))
        }
        row.addView(picks)
        val s = Slider(ctx).apply {
            valueFrom = fl.min.toFloat(); valueTo = fl.max.toFloat(); stepSize = 1f; isTickVisible = false
            trackActiveTintList = trackInactiveTintList
            addOnChangeListener { _, v, user -> if (user && !syncing) host.setFx(host.fx.with(fl.id, v.toInt())) }
        }
        row.addView(s)
        refreshers += {
            val v = host.fx[fl.id]
            if (s.value.toInt() != v) s.value = v.toFloat()
            t.text = "${fl.label}: ${fl.text(v)}"
            setDot(now, FxMath.hueColor(v.toFloat()))
            s.thumbTintList = ColorStateList.valueOf(FxMath.hueColor(v.toFloat()))
        }
        return row
    }

    /** The colour mixer: pick a colour band, then set its hue, saturation and luminance. */
    private fun mixerBlock(bands: List<FxDefs.Filter>): View {
        val box = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        box.addView(label("Changes one colour at a time: pick a colour, then move its hue, strength and lightness. Greys are left alone.", 13f, DIM))
        var band = 0
        val picks = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, px(8), 0, px(2)) }
        val rings = ArrayList<View>()
        val marks = ArrayList<View>()
        val name = label("", 14f, TEXT, true)
        val sliders = ArrayList<Pair<Slider, TextView>>()
        lateinit var update: () -> Unit
        bands.forEachIndexed { i, f ->
            val cell = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
                contentDescription = f.name
                setOnClickListener { band = i; update() }
            }
            val ring = View(ctx).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(f.dot ?: Color.GRAY) }
            }
            cell.addView(ring, LinearLayout.LayoutParams(px(28), px(28)))
            // a small mark under a colour that has been changed
            val mark = View(ctx).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(DIM) }
            }
            cell.addView(mark, LinearLayout.LayoutParams(px(5), px(5)).apply { topMargin = px(4) })
            rings += ring; marks += mark
            picks.addView(cell, LinearLayout.LayoutParams(0, -2, 1f))
        }
        box.addView(picks)
        box.addView(name)
        for (k in 0 until 3) {
            val t = label("", 13f, DIM)
            val s = Slider(ctx).apply {
                valueFrom = -100f; valueTo = 100f; stepSize = 1f; isTickVisible = false
                trackActiveTintList = trackInactiveTintList
                addOnChangeListener { _, v, user ->
                    if (user && !syncing) host.setFx(host.fx.with(bands[band].fields[k].id, v.toInt()))
                }
            }
            box.addView(t); box.addView(s)
            sliders += s to t
        }
        val buttons = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(resetButton("Reset this colour") { host.setFx(host.fx.reset(bands[band])) })
        buttons.addView(resetButton("Reset all colours") { host.setFx(bands.fold(host.fx) { s, f -> s.reset(f) }) })
        box.addView(buttons)

        update = {
            val was = syncing
            syncing = true
            try {
                val f = bands[band]
                name.text = f.name
                rings.forEachIndexed { i, v ->
                    (v.background as GradientDrawable).setStroke(px(if (i == band) 3 else 0), Color.WHITE)
                    marks[i].visibility = if (bands[i].isSet(host.fx)) View.VISIBLE else View.INVISIBLE
                }
                sliders.forEachIndexed { k, (s, t) ->
                    val fl = f.fields[k]
                    val v = host.fx[fl.id]
                    if (s.value.toInt() != v) s.value = v.toFloat()
                    t.text = "${fl.label}: ${fl.text(v)}"
                }
            } finally { syncing = was }
        }
        refreshers += { update() }
        return box
    }

    /** The tone curves: a channel to edit, the curve editor, and ready-made curves. */
    private fun curveBlock(curves: List<FxDefs.Filter>): View {
        val box = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        box.addView(label("Drag a point up to brighten that tone or down to darken it. All changes every colour; " +
            "red, green and blue change one channel each.", 13f, DIM))
        val view = CurveView(ctx, object : CurveView.Source {
            override fun points(ch: Int) = FxDefs.curvePoints(host.fx, curves[ch].key)
            override fun setPoint(ch: Int, i: Int, v: Int) { host.setFx(host.fx.with(curves[ch].fields[i].id, v)) }
        })
        val channels = ChipGroup(ctx).apply { isSingleSelection = true; isSelectionRequired = true; setPadding(0, px(6), 0, 0) }
        curves.forEachIndexed { i, f ->
            Chip(ctx, null, com.google.android.material.R.attr.chipStyle).apply {
                text = f.name; isCheckable = true; id = View.generateViewId(); isChecked = i == 0
                if (i > 0) { chipIcon = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(CurveView.COLORS[i]); setSize(px(12), px(12)) }; isChipIconVisible = true }
                setOnClickListener { view.channel = i }
            }.also { channels.addView(it) }
        }
        box.addView(channels)
        box.addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(6) })

        box.addView(label("Ready-made curves", 13f, DIM).apply { setPadding(0, px(8), 0, 0) })
        val presets = ChipGroup(ctx).apply { isSingleSelection = true }
        val presetChips = FxDefs.CURVE_PRESETS.mapIndexed { i, p ->
            Chip(ctx, null, com.google.android.material.R.attr.chipStyle).apply {
                text = p.name; isCheckable = true; id = View.generateViewId()
                setOnClickListener {
                    if (!syncing) host.setFx(host.fx.withAll(p.values))
                    // a second tap would uncheck it although the curves still match
                    isChecked = FxDefs.curvePresetOf(host.fx) == i
                }
            }.also { presets.addView(it) }
        }
        box.addView(presets)
        box.addView(resetButton("Reset this curve") { host.setFx(host.fx.reset(curves[view.channel])) })
        refreshers += {
            view.invalidate()
            val m = FxDefs.curvePresetOf(host.fx)
            presetChips.forEachIndexed { i, c -> c.isChecked = i == m }
        }
        return box
    }

    private fun rangeRow(lo: FxDefs.Field, hi: FxDefs.Field): View {
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val t = label("", 13f, DIM)
        val s = RangeSlider(ctx).apply {
            valueFrom = 0f; valueTo = 100f; stepSize = 1f; isTickVisible = false; values = listOf(0f, 100f)
            addOnChangeListener { sl, _, user ->
                if (user && !syncing) host.setFx(host.fx.with(lo.id, sl.values[0].toInt()).with(hi.id, sl.values[1].toInt()))
            }
        }
        row.addView(t); row.addView(s)
        refreshers += {
            val a = host.fx[lo.id]; val b = host.fx[hi.id]
            if (s.values[0].toInt() != a || s.values[1].toInt() != b) s.values = listOf(a.toFloat(), b.toFloat())
            t.text = if (a == 0 && b == 100) "Tones: all" else "Tones: $a to $b (shadows 0, highlights 100)"
        }
        return row
    }

    private fun choiceRow(fl: FxDefs.Field): View {
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        row.addView(label(fl.label, 13f, DIM))
        val group = ChipGroup(ctx).apply { isSingleSelection = true; isSelectionRequired = true }
        val chips = fl.choices!!.mapIndexed { i, name ->
            Chip(ctx, null, com.google.android.material.R.attr.chipStyle).apply {
                text = name; isCheckable = true; id = View.generateViewId()
                setOnClickListener { if (!syncing) host.setFx(host.fx.with(fl.id, i)) }
            }.also { group.addView(it) }
        }
        row.addView(group)
        refreshers += {
            val v = host.fx[fl.id]
            chips.getOrNull(v)?.let { if (!it.isChecked) group.check(it.id) }
        }
        return row
    }

    /** Show the settings as they are now (after a change here, on the Go, or a look). */
    fun refresh() {
        syncing = true
        try { for (r in refreshers) r() } finally { syncing = false }
    }

    private companion object {
        val TEXT = Color.parseColor("#E9ECF3")
        val DIM = Color.parseColor("#98A0B3")
        val ACCENT = Color.parseColor("#8A6BFF")
    }
}
