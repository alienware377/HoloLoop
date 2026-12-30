package com.alienware377.hololoop.kiosk

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import com.alienware377.hololoop.fx.FxDefs
import com.alienware377.hololoop.fx.FxMath
import com.alienware377.hololoop.fx.FxState
import com.alienware377.hololoop.model.DepthCurve
import com.alienware377.hololoop.model.Look
import com.alienware377.hololoop.model.Turns

/**
 * The menu on the Go itself (3D settings and video filters), run from its three buttons
 * like a monitor's menu: back and next move (or change a value while one is picked), a
 * press on play picks; every page ends in Back and Close rows. It is drawn flat on the glass, so it reads the same from
 * every angle; that also makes it soft, hence the big type.
 */
class GoMenu(context: Context, private val host: Host) : View(context) {

    interface Host {
        val fx: FxState
        fun setFx(s: FxState)
        val look: Look
        fun editLook(edit: (Look) -> Look)
        /** True when the phone uses its own 3D settings, false when it follows the PC's. */
        val ownLook: Boolean
        fun setOwnLook(on: Boolean)
        /** Lens correction (this phone only): alignment -100..100, 3D boost 100..400 %, reversed views. */
        var lensAlign: Int
        var lensBoost: Int
        var lensFlip: Boolean
        /** Cool mode: on or off, and the most video frames a second it shows (12..45). */
        var coolMode: Boolean
        var coolFps: Int
        /** Keep the phone cool: hold back downloads and slow the Go while the phone is warm. */
        var keepCool: Boolean
        /** One short line about the phone's heat while it asks for something, null while all is fine. */
        val heatLine: String?
        /** The rate the Go is really drawn at while the phone cools (null while it is the one you set). */
        val coolingFps: Int?
        /** The phone's temperature as text, null when unknown. */
        val phoneTemp: String?
        var shuffle: Boolean
        var soundOn: Boolean
        /** 0..100 */
        var volume: Int
        /** How much of the 3D shows through this menu's background, 0..90 %. */
        var menuSeeThrough: Int
        /** The name of the video playing now, null when nothing is. */
        val nowPlaying: String?
        /** The playing video's framing (one of [FRAMES]), null when nothing that can be framed plays. */
        val frameNow: String?
        /** The framing the PC has for the playing video. */
        val framePc: String?
        /** True when this phone picked the playing video's framing. */
        val frameOwn: Boolean
        /** null: as on the PC. */
        fun setFrameNow(mode: String?)
        /** How often the playing video turns on this phone (0 Normal, 1 More, 2 Most), -1: as for all videos. */
        val turnOwn: Int
        fun setTurnOwn(v: Int)
        /** How often all videos turn on this phone, -1: as on the PC. */
        var turnAll: Int
        /** How often the PC turns the playing video. */
        val turnPc: Int
        /** Puts the Go to sleep until any button is pressed. */
        fun sleepNow()
        /** Some input reached the menu (to restart its close timer). */
        fun touched()
        fun closed()
    }

    private abstract inner class Row {
        abstract val label: String
        open fun value(): String? = null
        /** Picking it opens another page. */
        open val opens = false
        /** A value you change with back and next once it is picked. */
        open val adjust: Adjust? = null
        open val help: String? = null
        /** A colour to show as a dot before the label. */
        open fun dot(): Int? = null
        open fun pick() {}
    }

    private inner class ActionRow(override val label: String, val v: () -> String? = { null }, val act: () -> Unit) : Row() {
        override fun value() = v()
        override fun pick() = act()
    }

    private inner class PageRow(override val label: String, val v: () -> String?, override val help: String?,
                                val color: Int? = null, val page: () -> Page) : Row() {
        private var liveColor: (() -> Int)? = null
        /** The dot follows a setting (a hue) instead of a fixed colour. */
        fun withDot(c: () -> Int) = apply { liveColor = c }
        override val opens = true
        override fun value() = v()
        override fun dot() = liveColor?.invoke() ?: color
        override fun pick() { stack += Spot(page()); editing = false }
    }

    /**
     * A number or a list of choices: [get] and [set] it, [text] shows it. [step] 0 picks one from
     * the range; [wrap] goes round from the end back to the start (an angle).
     * A number is changed with back and next once picked; a choice goes to its next option each time it is picked.
     */
    private class Adjust(val min: Int, val max: Int, val isChoice: Boolean, val get: () -> Int, val set: (Int) -> Unit, val text: (Int) -> String,
                         val step: Int = 0, val wrap: Boolean = false)

    private inner class ValueRow(override val label: String, override val help: String?, override val adjust: Adjust,
                                 val color: () -> Int? = { null }) : Row() {
        override fun value() = adjust.text(adjust.get())
        override fun dot() = color()
        override fun pick() { if (adjust.isChoice) cycle(adjust) else editing = !editing }
    }

    private fun fieldRow(f: FxDefs.Field, label: String, help: String?, color: Int? = f.dot) = ValueRow(label, f.help ?: help,
        Adjust(f.min, f.max, f.isChoice, { host.fx[f.id] }, { host.setFx(withValue(f, it)) }, f::text, step = f.step, wrap = f.hue),
        if (f.hue) { { FxMath.hueColor(host.fx[f.id].toFloat()) } } else { { color } })

    /** [f] set to [v]; a colour picked while its strength is 0 would show nothing, so it gets a little (as on the phone). */
    private fun withValue(f: FxDefs.Field, v: Int): FxState {
        var s = host.fx.with(f.id, v)
        if (f.hue) {
            val satId = f.id.removeSuffix("_hue") + "_sat"
            if (FxDefs.field(satId) != null && s[satId] == 0) s = s.with(satId, 25)
        }
        return s
    }

    private fun choiceRow(label: String, help: String?, names: List<String>, get: () -> Int, set: (Int) -> Unit) =
        ValueRow(label, help, Adjust(0, names.size - 1, true, { get().coerceIn(0, names.size - 1) }, set, { names[it] }))

    /**
     * A small tone-curve picture under a page's rows: the curves [channels] (indexes into
     * [FxDefs.CURVE_KEYS]); with one channel, the row at [firstPoint] + n is point n. [depth]: the
     * depth curve's nine points instead, with far and near marked.
     */
    private class Graph(val channels: List<Int>, val firstPoint: Int = -1, val depth: Boolean = false)

    private class Page(val title: String, val graph: Graph? = null, val rows: () -> List<Row>)
    /** [helpRoom] is the tallest help on a page with a graph, so the graph keeps its size from row to row. */
    private class Spot(val page: Page, var index: Int = 0, var top: Int = 0, var helpRoom: Float = -1f, var helpRoomW: Int = 0)

    private val stack = ArrayList<Spot>()
    private var editing = false
    val isOpen get() = stack.isNotEmpty()

    // ------------------------------------------------------------------ pages

    /** The rows every page below the first ends with. */
    private fun endRows() = listOf(ActionRow("Back") { back() }, ActionRow("Close menu") { close() })

    private fun mainPage() = Page("Menu") {
        listOf(PageRow("3D settings", { if (host.ownLook) "this phone's" else "from the PC" }, null) { lookPage() },
            PageRow("Filters", { if (host.fx.on) "On" else "Off" }, null) { filtersPage() },
            PageRow("Cool mode", { host.coolingFps?.let { "$it fps (cooling)" } ?: if (host.coolMode) "${host.coolFps} fps" else "Off" }, "Shows fewer video frames a second, so the phone runs cooler.") { coolPage() },
            PageRow("Playback", { if (host.shuffle) "Shuffle" else "In order" }, null) { playbackPage() },
            PageRow("This video", { host.frameNow?.let(::frameName) }, "How the video playing now fits the screen, and how often it turns.") { videoPage() },
            PageRow("Lens", { if (host.lensAlign == 0 && host.lensBoost == 100 && !host.lensFlip) "Off" else "On" }, "For a magnifying lens in front of the Go.") { lensPage() },
            ValueRow("Menu see-through", "How much of the 3D shows through behind this menu.",
                Adjust(0, 90, false, { host.menuSeeThrough }, { host.menuSeeThrough = it }, { "$it%" }, step = 5)),
            ActionRow("Sleep now") { host.sleepNow() },
            ActionRow("Close menu") { close() })
    }

    private fun coolPage() = Page("Cool mode") {
        listOf<Row>(
            choiceRow("Cool mode", "Shows fewer video frames a second, so the phone runs cooler. Only videos faster than this skip frames.",
                listOf("Off", "On"), { if (host.coolMode) 1 else 0 }, { host.coolMode = it == 1 }),
            ValueRow("Frames a second", (host.coolingFps?.let { "Drawing $it for now, while the phone cools. " } ?: "") +
                "Lower runs cooler, higher moves smoother. Off shows every frame of the video.",
                Adjust(12, 45, false, { host.coolFps }, { host.coolFps = it; host.coolMode = true }, { "$it fps" }, step = 1)),
            choiceRow("Keep the phone cool", "Holds back downloads when the phone is warm, and slows the Go down when it is hot. Your cool mode stays as you set it. Phone now: ${host.phoneTemp ?: "unknown"}.",
                listOf("Off", "On"), { if (host.keepCool) 1 else 0 }, { host.keepCool = it == 1 }),
        ) + endRows()
    }

    private fun playbackPage() = Page("Playback") {
        listOf<Row>(
            choiceRow("Order", null, listOf("In order", "Shuffle"), { if (host.shuffle) 1 else 0 }, { host.shuffle = it == 1 }),
            choiceRow("Sound", null, listOf("Off", "On"), { if (host.soundOn) 1 else 0 }, { host.soundOn = it == 1 }),
            ValueRow("Volume", null, Adjust(0, 100, false, { host.volume }, { host.volume = it }, { "$it%" }, step = 5)),
        ) + endRows()
    }

    private fun frameName(f: String?) = FRAMES.firstOrNull { it.first == f }?.second ?: "Follow"

    /** The playing video's framing and turning, kept on this phone; the PC's choice is the first one. */
    private fun videoPage() = Page("This video") {
        if (host.frameNow == null) return@Page listOf<Row>(ActionRow("Nothing playing that can be framed") {}) + endRows()
        val all = if (host.turnAll >= 0) Turns.NAMES[host.turnAll] else Turns.NAMES[host.turnPc.coerceIn(0, 2)]
        listOf<Row>(
            ValueRow("Framing", "PC: ${frameName(host.framePc)}. $FRAME_HELP", Adjust(0, FRAMES.size, true,
                { if (!host.frameOwn) 0 else FRAMES.indexOfFirst { it.first == host.frameNow } + 1 },
                { v -> host.setFrameNow(if (v == 0) null else FRAMES[v - 1].first) },
                { v -> if (v == 0) "From the PC" else FRAMES[v - 1].second })),
            ValueRow("Turning", "As for all is $all now. $TURN_HELP", Adjust(0, 3, true, { host.turnOwn + 1 }, { v -> host.setTurnOwn(v - 1) },
                { v -> if (v == 0) "As for all" else Turns.NAMES[v - 1] })),
            ValueRow("All videos", "How often every video turns on this phone. $TURN_HELP", Adjust(0, 3, true, { host.turnAll + 1 }, { v -> host.turnAll = v - 1 },
                { v -> if (v == 0) "From the PC" else Turns.NAMES[v - 1] })),
        ) + endRows()
    }

    private fun lensPage() = Page("Lens") {
        listOf<Row>(
            ValueRow("Lens alignment", "Show the view-number test, look with one eye, and change it until the number is the same across the screen.",
                Adjust(-100, 100, false, { host.lensAlign }, { host.lensAlign = it }, { if (it == 0) "0" else "%+d".format(it) })),
            ValueRow("Lens 3D boost", "A lens leaves fewer views between your eyes, so the 3D looks flatter. This makes up for it.",
                Adjust(10, 40, false, { host.lensBoost / 10 }, { host.lensBoost = it * 10 }, { "${it * 10}%" })),
            choiceRow("Lens reverses views", "Turn on if the 3D looks inside-out through the lens (your eyes are past its focal point).",
                listOf("Off", "On"), { if (host.lensFlip) 1 else 0 }, { host.lensFlip = it == 1 }),
        ) + endRows()
    }

    private fun lookPage() = Page("3D settings") {
        fun edit(e: (Look) -> Look) = host.editLook(e)
        listOf<Row>(
            choiceRow("Settings from", "Follow the PC's 3D look page, or use this phone's own. Changing anything below makes them this phone's own.",
                listOf("the PC", "this phone"), { if (host.ownLook) 1 else 0 }, { host.setOwnLook(it == 1) }),
            ValueRow("3D strength", "How deep things look.",
                Adjust(0, 100, false, { (host.look.depthiness / 0.8f * 100f).toInt() }, { v -> edit { it.copy(depthiness = v / 100f * 0.8f) } }, { "$it%" })),
            ValueRow("Glass focus", "What sits on the glass. Low: far things. High: near things.",
                Adjust(0, 100, false, { (host.look.focus * 100f).toInt() }, { v -> edit { it.copy(focus = v / 100f) } }, { v -> when { v < 40 -> "far $v"; v > 60 -> "near $v"; else -> "middle $v" } })),
            choiceRow("Focus on the person", "Keeps the main person on the glass, where the Go is sharpest. Glass focus then moves them: 50 on the glass, lower in front, higher behind.",
                Look.FOLLOW_MODES.map { it.second }, { Look.FOLLOW_MODES.indexOfLast { it.first <= host.look.followPerson }.coerceAtLeast(0) },
                { v -> edit { it.copy(followPerson = Look.FOLLOW_MODES[v].first) } }),
            PageRow("Depth curve", { if (DepthCurve.active(host.look.depthCurveOn, host.look.depthCurve)) "On" else "Off" }, DEPTH_HELP) { depthPage() },
            choiceRow("Picture", null, listOf("Show it all", "Fill the screen"), { if (host.look.fill) 1 else 0 }, { v -> edit { it.copy(fill = v == 1) } }),
            ValueRow("Zoom", null,
                Adjust(100, 200, false, { (host.look.zoom * 100f).toInt() }, { v -> edit { it.copy(zoom = v / 100f) } }, { "%.2fx".format(it / 100f) })),
            choiceRow("3D edges", "Cleans up rainbow edges and fills the gaps beside people.", Look.EDGE_MODES, { host.look.edgeFix }, { v -> edit { it.copy(edgeFix = v) } }),
            choiceRow("Thicker outlines", "Moves the 3D edge just outside people, so their outline moves with them instead of smearing onto the background.",
                Look.OUTLINE_MODES.map { it.second }, { Look.OUTLINE_MODES.indexOfLast { it.first <= host.look.outline }.coerceAtLeast(0) },
                { v -> edit { it.copy(outline = Look.OUTLINE_MODES[v].first) } }),
            choiceRow("Smoother surfaces", "A finer last step when finding depth, so slanted surfaces lose their tiny stair steps. Needs a 3D edges mode other than Off or Best.",
                listOf("Off", "On"), { if (host.look.smoothSurfaces) 1 else 0 }, { v -> edit { it.copy(smoothSurfaces = v == 1) } }),
            choiceRow("Steady edges", "Smooths the depth between frames, so edges stop shaking.", Look.STEADY_MODES, { host.look.steady }, { v -> edit { it.copy(steady = v) } }),
            choiceRow("Steady moving", "Also smooths the edge where something moves against the background. Strong is calmer, but fast moves can leave a short trail.",
                Look.MOVE_MODES, { host.look.steadyMove }, { v -> edit { it.copy(steadyMove = v) } }),
            choiceRow("Smoothness", null, Look.SMOOTHNESS.map { it.second },
                { Look.SMOOTHNESS.indexOfFirst { it.first >= host.look.iterations }.let { if (it < 0) Look.SMOOTHNESS.size - 1 else it } },
                { v -> edit { it.copy(iterations = Look.SMOOTHNESS[v].first) } }),
            choiceRow("Flip depth", "If faces look pushed in instead of popping out.", listOf("Off", "On"), { if (host.look.depthInvert) 1 else 0 }, { v -> edit { it.copy(depthInvert = v == 1) } }),
        ) + endRows()
    }

    /** Depth curve: the on switch, ready-made curves, then the nine points from the farthest to the nearest. */
    private fun depthPage() = Page("Depth curve", Graph(listOf(0), 2, depth = true)) {
        fun edit(e: (Look) -> Look) = host.editLook(e)
        val names = DepthCurve.PRESETS.map { it.name }
        val pts = host.look.depthCurve
        listOf<Row>(
            choiceRow("Depth curve", "Off keeps your dots and shows the depth as it is. $DEPTH_HELP", listOf("Off", "On"),
                { if (host.look.depthCurveOn) 1 else 0 }, { v -> edit { it.copy(depthCurveOn = v == 1) } }),
            ValueRow("Preset", "A ready-made curve. It replaces all nine points.",
                Adjust(0, names.size - 1, true, { DepthCurve.PRESETS.indexOfFirst { it.points == host.look.depthCurve }.coerceAtLeast(0) },
                    { v -> edit { it.copy(depthCurve = DepthCurve.PRESETS[v].points, depthCurveOn = true) } },
                    { v -> if (DepthCurve.PRESETS.none { it.points == host.look.depthCurve }) "Custom" else names[v] })),
        ) + pts.indices.map { i ->
            ValueRow(DepthCurve.NAMES[i], DEPTH_HELP,
                Adjust(0, DepthCurve.TOP, false, { host.look.depthCurve[i] },
                    { v -> edit { it.copy(depthCurve = DepthCurve.withPoint(it.depthCurve, i, v), depthCurveOn = true) } },
                    { v -> depthText(v) }, step = 5))
        } + ActionRow("Reset depth curve") { edit { it.copy(depthCurve = DepthCurve.IDENTITY) } } + endRows()
    }

    private fun filtersPage() = Page("Filters") {
        listOf<Row>(ActionRow("Filters", { if (host.fx.on) "On" else "Off" }) { host.setFx(host.fx.withOn(!host.fx.on)) },
            PageRow("Ready-made looks", { null }, "Pick a look to start from. It replaces what is set now.") { looksPage() }) +
            FxDefs.Group.values().map { g ->
                val inGroup = FxDefs.FILTERS.filter { it.group == g }
                PageRow(g.title, { inGroup.count { it.isSet(host.fx) }.let { if (it == 0) null else if (inGroup.size == 1) "On" else "$it on" } }, null) {
                    when (g) {
                        FxDefs.Group.HSL -> mixerPage()
                        FxDefs.Group.CURVES -> curvesPage()
                        FxDefs.Group.CALIBRATION -> calibPage()
                        FxDefs.Group.TONING -> tonePage()
                        else -> groupPage(g)
                    }
                }
            } + endRows()
    }

    private fun looksPage() = Page("Ready-made looks") {
        FxDefs.PRESETS.map { p -> ActionRow(p.name) { host.setFx(host.fx.withPreset(p)); back() } } + endRows()
    }

    private fun resetRow(label: String, filters: List<FxDefs.Filter>) =
        ActionRow(label) { host.setFx(filters.fold(host.fx) { s, f -> s.reset(f) }) }

    private fun groupPage(g: FxDefs.Group) = Page(g.title) {
        val inGroup = FxDefs.FILTERS.filter { it.group == g }
        // a group that is one filter with several settings (calibration, toning) shows them straight away
        val only = inGroup.singleOrNull()?.takeIf { it.amountless }
        if (only != null) only.fields.map { fl -> fieldRow(fl, fl.label, only.help) } +
            resetRow("Reset ${g.title.lowercase()}", inGroup) + endRows()
        else inGroup.map { f ->
            if (f.fields.size == 1) fieldRow(f.amount, f.name, f.help)
            else PageRow(f.name, { f.amount.text(host.fx[f.key]).takeIf { host.fx[f.key] != 0 } }, f.help) { filterPage(f) }
        } + endRows()
    }

    private fun filterPage(f: FxDefs.Filter) = Page(f.name) {
        f.fields.map { fl -> fieldRow(fl, if (fl === f.amount) "Amount" else fl.label, f.help) } + endRows()
    }

    /** The colour mixer: one row per colour band, each opening its hue, saturation and luminance. */
    private fun mixerPage() = Page(FxDefs.Group.HSL.title) {
        val bands = FxDefs.FILTERS.filter { it.group == FxDefs.Group.HSL }
        bands.map { f ->
            PageRow(f.name, { bandSummary(f) }, f.help, f.dot) {
                Page(f.name) { f.fields.map { fl -> fieldRow(fl, fl.label, f.help, f.dot) } + resetRow("Reset ${f.name.lowercase()}", listOf(f)) + endRows() }
            }
        } + resetRow("Reset all colours", bands) + endRows()
    }

    /** Kept short: the band's name is what you find your way by on this page. */
    private fun bandSummary(f: FxDefs.Filter): String? = if (f.isSet(host.fx)) "Changed" else null

    private fun field(id: String) = FxDefs.field(id)!!

    /** Calibration: the balance, then a page per primary with its hue and saturation. */
    private fun calibPage() = Page(FxDefs.Group.CALIBRATION.title) {
        val f = FxDefs.FILTERS.first { it.group == FxDefs.Group.CALIBRATION }
        val bal = field("calib_balance")
        listOf<Row>(fieldRow(bal, bal.label, null)) +
            listOf("red" to "Red", "green" to "Green", "blue" to "Blue").map { (id, name) ->
                val hue = field("calib_${id}_hue"); val sat = field("calib_${id}_sat")
                PageRow(name, { if (host.fx[hue.id] != 0 || host.fx[sat.id] != 0) "Changed" else null },
                    "Leans the $id primary towards its neighbours and makes it stronger or weaker.", hue.dot) {
                    Page("$name primary") { listOf<Row>(fieldRow(hue, "Hue", null), fieldRow(sat, "Saturation", null)) + endRows() }
                }
            } + resetRow("Reset calibration", listOf(f)) + endRows()
    }

    /** Toning: a page each for the shadow and the highlight colour, then the balance between them. */
    private fun tonePage() = Page(FxDefs.Group.TONING.title) {
        val f = FxDefs.FILTERS.first { it.group == FxDefs.Group.TONING }
        val bal = field("tone_balance")
        listOf("sh" to "Shadows", "hi" to "Highlights").map { (id, name) ->
            val hue = field("tone_${id}_hue"); val sat = field("tone_${id}_sat")
            PageRow(name, { host.fx[sat.id].takeIf { it > 0 }?.let { "${hue.text(host.fx[hue.id])} $it" } },
                "The colour of the ${name.lowercase()} and how strong it is.", null) {
                Page(name) { listOf<Row>(fieldRow(hue, "Hue", null), fieldRow(sat, "Saturation", null)) + endRows() }
            }.withDot { FxMath.hueColor(host.fx[hue.id].toFloat()) }
        } + fieldRow(bal, bal.label, null) + resetRow("Reset toning", listOf(f)) + endRows()
    }

    private val curveFilters get() = FxDefs.FILTERS.filter { it.group == FxDefs.Group.CURVES }

    private fun curvesPage() = Page(FxDefs.Group.CURVES.title, Graph(listOf(0, 1, 2, 3))) {
        val names = FxDefs.CURVE_PRESETS.map { it.name }
        listOf<Row>(ValueRow("Look", "A ready-made set of curves. It replaces all four curves.",
            Adjust(0, names.size - 1, true, { FxDefs.curvePresetOf(host.fx).coerceAtLeast(0) },
                { host.setFx(host.fx.withAll(FxDefs.CURVE_PRESETS[it].values)) },
                { v -> if (FxDefs.curvePresetOf(host.fx) < 0) "Custom" else names[v] }))) +
            curveFilters.mapIndexed { c, f ->
                PageRow(f.name, { if (f.isSet(host.fx)) "Changed" else null }, if (c == 0) "Changes all colours together." else "Changes only the ${f.name.lowercase()} channel.",
                    CURVE_COLORS[c]) { curvePage(c) }
            } + endRows()
    }

    private fun curvePage(c: Int) = Page(curveFilters[c].name + " curve", Graph(listOf(c), 0)) {
        val f = curveFilters[c]
        f.fields.mapIndexed { i, fl ->
            fieldRow(fl, fl.label, "How bright the ${POINT_WORDS[i]} come out (the tones at ${FxDefs.CURVE_IN[i]}%).", CURVE_COLORS[c])
        } + resetRow("Reset this curve", listOf(f)) + endRows()
    }

    // ------------------------------------------------------------------ buttons

    fun open() {
        stack.clear(); stack += Spot(mainPage()); editing = false
        visibility = VISIBLE; invalidate(); host.touched()
    }

    fun close() {
        if (stack.isEmpty()) return
        stack.clear(); editing = false
        visibility = if (bannerText != null) VISIBLE else GONE; host.closed()
    }

    private var bannerText: String? = null

    /** A plain message drawn in the middle while the menu is shut (null takes it away). */
    fun banner(text: String?) {
        if (text == bannerText) return
        bannerText = text
        if (stack.isEmpty()) { visibility = if (text != null) VISIBLE else GONE; invalidate() }
    }

    /** Back (-1) or next (+1). [repeat] counts the key's auto-repeats while held. */
    fun move(dir: Int, repeat: Int) {
        val s = stack.lastOrNull() ?: return
        host.touched()
        val rows = s.page.rows()
        val row = rows.getOrNull(s.index)
        val f = row?.adjust
        if (editing && f != null) {
            val cur = f.get()
            val step = when {
                f.step > 0 -> if (repeat > 12) f.step * 5 else f.step
                f.max - f.min <= 10 -> 1
                repeat > 12 -> 10
                else -> 5
            }
            val n = f.max - f.min + 1
            val next = if (f.wrap) f.min + ((cur - f.min + dir * step) % n + n) % n else (cur + dir * step).coerceIn(f.min, f.max)
            if (next != cur) f.set(next)
            invalidate(); return
        }
        if (repeat > 0 && repeat % 3 != 0) return
        s.index = ((s.index + dir) % rows.size + rows.size) % rows.size
        invalidate()
    }

    /** The choice [f] goes to its next option, from the last back to the first. */
    private fun cycle(f: Adjust) {
        val n = f.max - f.min + 1
        if (n > 1) f.set(f.min + (f.get() - f.min + 1) % n)
    }

    /** A short press on play: pick the row, or finish changing a value. */
    fun ok() {
        val s = stack.lastOrNull() ?: return
        host.touched()
        s.page.rows().getOrNull(s.index)?.pick()
        invalidate()
    }

    /** One step back: stop changing a value, else one page back, else close. */
    fun back() {
        host.touched()
        when {
            editing -> editing = false
            stack.size > 1 -> stack.removeAt(stack.size - 1)
            else -> { close(); return }
        }
        invalidate()
    }

    /** Settings changed somewhere else (the phone). */
    fun refresh() { if (isOpen) invalidate() }

    // ------------------------------------------------------------------ drawing

    private val panel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(225, 10, 12, 22) }
    private val hiFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(91, 140, 255) }
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(60, 68, 100) }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; typeface = Typeface.DEFAULT_BOLD }
    private val dim = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(190, 198, 220); typeface = Typeface.DEFAULT_BOLD }
    /** Help text has its own paint: its layout is drawn after the rows, which resize [dim]. */
    private val helpPaint = TextPaint(dim)
    private val r = RectF()
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.WHITE }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val curvePath = Path()

    private val bannerBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(235, 10, 12, 22) }
    private val bannerPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; typeface = Typeface.DEFAULT_BOLD }

    private fun drawBanner(c: Canvas, t: String) {
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val unit = minOf(w, h * 0.6f)
        val pad = unit * 0.05f
        bannerPaint.textSize = unit * 0.064f
        val textW = (w - pad * 6).toInt().coerceAtLeast(1)
        val layout = StaticLayout.Builder.obtain(t, 0, t.length, bannerPaint, textW).setAlignment(Layout.Alignment.ALIGN_CENTER).build()
        val boxH = layout.height + pad * 2
        r.set(pad * 2, (h - boxH) / 2f, w - pad * 2, (h + boxH) / 2f)
        c.drawRoundRect(r, pad, pad, bannerBg)
        c.save(); c.translate(pad * 3, (h - layout.height) / 2f); layout.draw(c); c.restore()
    }

    override fun onDraw(c: Canvas) {
        val s = stack.lastOrNull() ?: run { bannerText?.let { drawBanner(c, it) }; return }
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val unit = minOf(w, h * 0.6f)
        val pad = unit * 0.05f
        val rowH = unit * 0.105f
        val big = unit * 0.064f
        val small = unit * 0.046f
        val rows = s.page.rows()
        if (s.index >= rows.size) s.index = rows.size - 1
        val visible = 8
        if (s.index < s.top) s.top = s.index
        if (s.index >= s.top + visible) s.top = s.index - visible + 1
        s.top = s.top.coerceIn(0, (rows.size - visible).coerceAtLeast(0))
        val shown = rows.size.coerceAtMost(visible)

        val cur = rows.getOrNull(s.index)
        val helpText = if (editing) EDIT_HELP else cur?.help
        helpPaint.textSize = small
        val textW = (w - pad * 4).toInt().coerceAtLeast(1)
        val helpLayout = helpText?.let { StaticLayout.Builder.obtain(it, 0, it.length, helpPaint, textW).setAlignment(Layout.Alignment.ALIGN_NORMAL).setMaxLines(4).setEllipsize(TextUtils.TruncateAt.END).build() }
        val titleH = big * 1.8f
        val hintH = small * 1.7f
        val helpH = (helpLayout?.height?.toFloat() ?: 0f) + (if (helpLayout != null) pad * 0.6f else 0f)
        // with a graph, room for the page's tallest help, so the graph does not grow and shrink as you move
        if (s.page.graph != null && (s.helpRoom < 0f || s.helpRoomW != textW)) {
            val texts = rows.mapNotNull { it.help } + EDIT_HELP
            s.helpRoom = texts.maxOf { t ->
                StaticLayout.Builder.obtain(t, 0, t.length, helpPaint, textW).setMaxLines(4).build().height.toFloat()
            } + pad * 0.6f
            s.helpRoomW = textW
        }
        val helpRoom = if (s.page.graph != null) maxOf(helpH, s.helpRoom) else helpH
        val heatText = host.heatLine
        val heatH = if (heatText != null) small * 1.5f else 0f
        val playing = host.nowPlaying?.takeIf { it.isNotBlank() }
        val playingH = if (playing != null) small * 1.45f else 0f
        val baseH = pad + titleH + playingH + shown * rowH + pad * 0.5f + helpRoom + heatH + hintH + pad
        // the curve picture takes what room is left, up to a fair size; too small and it is left out
        val graphSide = s.page.graph?.let { minOf(w - pad * 4, unit * 0.62f, h - baseH - pad * 3) }?.takeIf { it >= unit * 0.25f } ?: 0f
        val panelH = baseH + if (graphSide > 0f) graphSide + pad * 0.6f else 0f
        val left = pad
        val right = w - pad
        val topY = ((h - panelH) / 2f).coerceAtLeast(pad)
        r.set(left, topY, right, topY + panelH)
        panel.alpha = (250 * (100 - host.menuSeeThrough.coerceIn(0, 90)) / 100)
        c.drawRoundRect(r, pad, pad, panel)

        var y = topY + pad
        text.textSize = big * 1.1f
        val crumbs = stack.joinToString("  >  ") { it.page.title }
        c.drawText(TextUtils.ellipsize(crumbs, text, right - left - pad * 2, TextUtils.TruncateAt.START).toString(), left + pad, y + big * 1.1f, text)
        y += titleH
        // the video playing now, on every page
        if (playing != null) {
            dim.textSize = small
            c.drawText(TextUtils.ellipsize("Playing: $playing", dim, right - left - pad * 2, TextUtils.TruncateAt.MIDDLE).toString(), left + pad, y + small * 0.6f, dim)
            y += playingH
        }

        for (i in s.top until s.top + shown) {
            val row = rows[i]
            val sel = i == s.index
            val y0 = y + (i - s.top) * rowH
            if (sel) {
                r.set(left + pad * 0.5f, y0, right - pad * 0.5f, y0 + rowH * 0.92f)
                c.drawRoundRect(r, pad * 0.6f, pad * 0.6f, hiFill)
            }
            val base = y0 + rowH * 0.46f + big * 0.36f
            text.textSize = big
            val v = row.value()
            val f = row.adjust
            val editingThis = sel && editing && f != null
            var valueText = if (editingThis) "<  ${v ?: ""}  >" else if (row.opens) listOfNotNull(v, ">").joinToString("  ") else v
            dim.textSize = big
            // a long value (a ready-made curve's name) leaves the label some room
            if (valueText != null) valueText = TextUtils.ellipsize(valueText, if (sel) text else dim, (right - left - pad * 2) * 0.7f, TextUtils.TruncateAt.END).toString()
            val vw = valueText?.let { (if (sel) text else dim).measureText(it) } ?: 0f
            var lx = left + pad
            row.dot()?.let { col ->
                val rad = big * 0.3f
                dotPaint.color = col
                c.drawCircle(lx + rad, base - big * 0.34f, rad, dotPaint)
                ring.strokeWidth = rad * 0.22f
                c.drawCircle(lx + rad, base - big * 0.34f, rad, ring)
                lx += rad * 2f + big * 0.4f
            }
            val label = TextUtils.ellipsize(row.label, text, right - lx - pad * 2 - vw, TextUtils.TruncateAt.END).toString()
            c.drawText(label, lx, base, text)
            if (valueText != null) c.drawText(valueText, right - pad - vw, base, if (sel) text else dim)
            if (editingThis) {
                val bx0 = left + pad; val bx1 = right - pad
                val by = y0 + rowH * 0.82f
                val frac = (f!!.get() - f.min).toFloat() / (f.max - f.min).coerceAtLeast(1)
                r.set(bx0, by, bx1, by + rowH * 0.06f); c.drawRoundRect(r, rowH, rowH, track)
                val zero = if (f.min < 0) (0f - f.min) / (f.max - f.min) else 0f
                val a = bx0 + (bx1 - bx0) * minOf(zero, frac); val b = bx0 + (bx1 - bx0) * maxOf(zero, frac)
                text.color = Color.WHITE
                r.set(a, by, b.coerceAtLeast(a + 2f), by + rowH * 0.06f); c.drawRoundRect(r, rowH, rowH, text)
            }
        }
        y += shown * rowH + pad * 0.5f
        if (helpLayout != null) {
            c.save(); c.translate(left + pad, y); helpLayout.draw(c); c.restore()
        }
        y += helpRoom
        val g = s.page.graph
        if (g != null && graphSide > 0f) {
            drawCurves(c, g, (w - graphSide) / 2f, y, graphSide, s.index - g.firstPoint)
            y += graphSide + pad * 0.6f
        }
        if (heatText != null) {
            dim.textSize = small * 0.8f
            val keep = dim.color
            dim.color = Color.rgb(255, 196, 94)
            c.drawText(TextUtils.ellipsize(heatText, dim, right - left - pad * 2, TextUtils.TruncateAt.END).toString(), left + pad, y + small * 1.1f, dim)
            dim.color = keep
            y += heatH
        }
        dim.textSize = small
        val hint = when {
            editing -> "Back / Next: change    Play: done"
            cur?.adjust?.isChoice == true -> "Back / Next: move    Play: change"
            else -> "Back / Next: move    Play: pick"
        }
        c.drawText(TextUtils.ellipsize(hint, dim, right - left - pad * 2, TextUtils.TruncateAt.END).toString(), left + pad, y + small * 1.2f, dim)
    }

    /** The curves of [g] in a square at ([x], [y]) of side [side]; point [picked] of a single curve stands out. */
    private fun drawCurves(c: Canvas, g: Graph, x: Float, y: Float, side: Float, picked: Int) {
        r.set(x, y, x + side, y + side)
        dotPaint.color = Color.argb(160, 0, 0, 0)
        c.drawRoundRect(r, side * 0.03f, side * 0.03f, dotPaint)
        line.strokeWidth = side * 0.006f
        line.color = Color.argb(90, 190, 198, 220)
        for (q in 1..3) {
            val t = side * q / 4f
            c.drawLine(x + t, y, x + t, y + side, line); c.drawLine(x, y + t, x + side, y + t, line)
        }
        c.drawLine(x, y + side, x + side, y, line)
        line.color = Color.rgb(120, 128, 160)
        c.drawRect(r, line)
        val single = g.channels.size == 1
        if (g.depth) {
            // dark to light along the bottom edge, with far on the left and near on the right
            val bar = side * 0.03f
            r.set(x + side * 0.04f, y + side - bar - side * 0.03f, x + side * 0.96f, y + side - side * 0.03f)
            dotPaint.shader = LinearGradient(r.left, 0f, r.right, 0f, Color.rgb(8, 9, 14), Color.rgb(235, 238, 245), Shader.TileMode.CLAMP)
            c.drawRoundRect(r, bar / 2f, bar / 2f, dotPaint)
            dotPaint.shader = null
            dim.textSize = side * 0.06f
            c.drawText("far", x + side * 0.04f, r.top - side * 0.015f, dim)
            c.drawText("near", x + side * 0.96f - dim.measureText("near"), r.top - side * 0.015f, dim)
        }
        // the master curve last, so it sits on top of the colour ones
        for (pl in plots(g)) {
            curvePath.reset()
            val steps = 48
            for (i in 0..steps) {
                val t = i / steps.toFloat()
                val px = x + t * side; val py = y + (1f - pl.at(t)) * side
                if (i == 0) curvePath.moveTo(px, py) else curvePath.lineTo(px, py)
            }
            line.color = pl.color
            line.strokeWidth = side * (if (single) 0.016f else 0.011f)
            c.drawPath(curvePath, line)
            if (!single) continue
            for (i in pl.ys.indices) {
                val px = x + pl.xs[i] * side; val py = y + (1f - pl.ys[i]) * side
                val big = i == picked
                dotPaint.color = if (big) hiFill.color else pl.color
                val rad = side * (if (big) 0.045f else 0.025f)
                c.drawCircle(px, py, rad, dotPaint)
                if (big) { ring.strokeWidth = side * 0.012f; c.drawCircle(px, py, rad, ring) }
            }
        }
    }

    /** One curve to draw: where its points sit across, their heights 0..1, the curve between them, and its colour. */
    private class Plot(val xs: FloatArray, val ys: FloatArray, val at: (Float) -> Float, val color: Int)

    private fun plots(g: Graph): List<Plot> {
        if (g.depth) {
            val p = host.look.depthCurve
            val f = DepthCurve.function(p)
            // switched off, the curve is kept but drawn greyed out
            return listOf(Plot(DEPTH_X, FloatArray(DepthCurve.N) { p[it] / DepthCurve.TOP.toFloat() }, { t -> f(t.toDouble()).toFloat() },
                if (host.look.depthCurveOn) Color.WHITE else Color.rgb(120, 128, 160)))
        }
        return g.channels.sortedDescending().map { ch ->
            val ys = FxDefs.curvePoints(host.fx, FxDefs.CURVE_KEYS[ch]).let { p -> FloatArray(p.size) { p[it] / 100f } }
            val m = FxMath.curveTangents(ys)
            Plot(FxMath.CURVE_X, ys, { t -> FxMath.curveAt(ys, m, t) }, CURVE_COLORS[ch])
        }
    }

    private companion object {
        /** Curve colours: all, red, green, blue. */
        val CURVE_COLORS = intArrayOf(Color.WHITE, Color.rgb(255, 96, 96), Color.rgb(96, 220, 120), Color.rgb(110, 160, 255))
        const val EDIT_HELP = "Back and next change it. Press play when done."
        /** The framings, as on the PC's video list. */
        val FRAMES = listOf("auto" to "Follow", "fit" to "Whole", "turnfit" to "Whole, turned",
            "fill" to "Fill", "rotate" to "Turn upright", "rotatebig" to "Turn, close-ups")
        const val FRAME_HELP = "Follow pans with the person, Whole shows it all, Whole, turned stands it tall, Fill crops the middle, Turn keeps people upright."
        const val TURN_HELP = "More stays turned longer, Most turns whole shots. For the Turn framings."
        const val DEPTH_HELP = "Left dots move far things, right dots move near things. Up brings them closer, down pushes them back."
        /** Where the depth curve's nine points sit across the graph. */
        val DEPTH_X = FloatArray(DepthCurve.N) { it / (DepthCurve.N - 1f) }
        /** A depth point 0..1000 as a percent, with a decimal only when there is one (12.5%). */
        fun depthText(v: Int) = if (v % 10 == 0) "${v / 10}%" else "${v / 10}.${v % 10}%"
        /** The curve points in words, darkest first. */
        val POINT_WORDS = listOf("darkest tones", "shadows", "middle tones", "lights", "brightest tones")
    }

    init { visibility = GONE; setWillNotDraw(false) }
}
