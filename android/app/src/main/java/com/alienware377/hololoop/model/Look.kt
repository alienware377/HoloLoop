package com.alienware377.hololoop.model

/**
 * How holograms are shown on the Go. HoloLoop gets these from the PC (its
 * "3D look" page); the phone can override them locally.
 * [depthiness] is the max parallax as a fraction of the picture width.
 */
data class Look(
    val depthiness: Float = 0.32f,
    val focus: Float = 0.5f,
    val fill: Boolean = false,      // false = show the whole picture, true = fill the screen
    val zoom: Float = 1f,
    val iterations: Int = 14,
    val depthInvert: Boolean = false,
    val filterEdge: Boolean = true,
    /** 3D edge fixing, same numbers as the PC: 0 off (original), see [EDGE_MODES]. */
    val edgeFix: Int = 2,
    /** Steady edges: smooth the depth between frames where the picture is still. 0 off, 1 normal, 2 strong. */
    val steady: Int = 1,
    /** The same where something moves (the edge against the background). 0 off, 1 light, 2 strong. */
    val steadyMove: Int = 1,
    /** Smoother surfaces: a finer last step where the 3D finds each point's depth (edge modes 1-3). */
    val smoothSurfaces: Boolean = false,
    /** Thicker outlines: near things' depth grows this many pixels sideways, so a person's rim moves with them. 0 off. */
    val outline: Int = 0,
    /** Focus on the person: 0..100 % of the way from [focus] alone to keeping the main person on the glass. */
    val followPerson: Int = 100,
    /** Depth curve: remaps the depth before it is drawn. Off keeps the dots (see [DepthCurve]). */
    val depthCurveOn: Boolean = false,
    /** The curve's nine dots, 0..1000 per mille of depth at inputs 0, 12.5 ... 100 %. */
    val depthCurve: List<Int> = DepthCurve.IDENTITY,
) {
    /**
     * The same look with the costliest drawing eased, for a phone that has to cool down: fewer steps when
     * finding depth, no extra smoothing step, and the slow "best quality" edges one mode down. Never raises anything.
     */
    fun lighter(): Look = copy(
        iterations = minOf(iterations, LIGHT_ITERATIONS),
        smoothSurfaces = false,
        edgeFix = if (edgeFix > LIGHT_EDGE_MAX) LIGHT_EDGE_MAX else edgeFix,
    )

    companion object {
        /** The "Light" smoothness step count, and the highest edge mode that is not the slow one. */
        const val LIGHT_ITERATIONS = 8
        const val LIGHT_EDGE_MAX = 3
        val OUTLINE_MODES = listOf(0 to "Off", 2 to "Light", 3 to "Normal", 5 to "Strong")
        val FOLLOW_MODES = listOf(0 to "Off", 50 to "Half", 100 to "Full")
        /** Names for [edgeFix], in order. */
        val STEADY_MODES = listOf("Off", "Normal", "Strong")
        val MOVE_MODES = listOf("Off", "Light", "Strong")
        val SMOOTHNESS = listOf(8 to "Light", 14 to "Balanced", 24 to "Best")
        val EDGE_MODES = listOf("Off (original)", "Clean colours", "Clean + fill gaps", "Fill gaps + calmer sides", "Best quality (slow)")
    }
}
