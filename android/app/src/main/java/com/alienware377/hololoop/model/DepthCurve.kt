package com.alienware377.hololoop.model

import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Depth curve: a curves-style remap of the video's depth, applied before the hologram is drawn.
 * Nine dots sit at depth 0, 12.5, 25 ... 100 %, where 0 is the farthest (black) and 100 the nearest
 * (white) AFTER the depth has been flipped, so black always means far. Each dot says what depth that
 * tone comes out as. Stored as whole per mille, 0..1000, so the identity is exact:
 * 0, 125, 250, 375, 500, 625, 750, 875, 1000. The curve never goes down, so near and far never swap.
 * Same maths as the PC's ui/depthcurve.js; the maths is in doubles on both sides.
 */
object DepthCurve {
    const val N = 9
    const val TOP = 1000
    /** Entries of the lookup the shaders read. */
    const val LUT_SIZE = 1024
    val IDENTITY: List<Int> = List(N) { it * 125 }

    class Preset(val name: String, val points: List<Int>)

    /** Ready-made curves. The first is the identity. */
    val PRESETS = listOf(
        Preset("None", IDENTITY),
        Preset("Closer background", listOf(250, 285, 330, 395, 490, 620, 750, 875, 1000)),
        Preset("Deeper background", listOf(0, 55, 130, 235, 380, 555, 750, 875, 1000)),
        Preset("Flatter far, deeper person", listOf(0, 40, 80, 120, 170, 330, 560, 780, 1000)),
        Preset("More depth up close", listOf(0, 100, 200, 290, 370, 440, 530, 710, 1000)),
        Preset("Less pop up close", listOf(0, 130, 260, 385, 510, 620, 700, 760, 800)),
    )

    /** The nine dots in words, farthest first. */
    val NAMES = listOf("Black end (farthest)", "Very far", "Far", "Far middle", "Middle", "Near middle", "Near", "Very near", "White end (nearest)")

    fun isIdentity(p: List<Int>) = p == IDENTITY

    /** True when the curve changes anything: switched on, and not the identity. */
    fun active(on: Boolean, p: List<Int>) = on && !isIdentity(p)

    /** [p] as nine whole numbers 0..1000 that never go down; anything that is not nine numbers is the identity. */
    fun clean(p: List<Int>?): List<Int> {
        if (p == null || p.size != N) return IDENTITY
        var top = 0
        return List(N) { i -> top = maxOf(top, p[i].coerceIn(0, TOP)); top }
    }

    /**
     * Dot [i] moved to [v]. Dots it passes are pushed along (a dot to the right never ends below it,
     * one to the left never above it); every other dot stays where it is.
     */
    fun withPoint(p: List<Int>, i: Int, v: Int): List<Int> {
        val out = clean(p).toMutableList()
        val x = v.coerceIn(0, TOP)
        out[i] = x
        for (j in i + 1 until N) if (out[j] < x) out[j] = x
        for (j in i - 1 downTo 0) if (out[j] > x) out[j] = x
        return out
    }

    /**
     * Slopes (per unit of depth) for a monotone cubic through the dots (Fritsch and Carlson), so the
     * curve stays between its dots and never swings past them.
     */
    fun tangents(y: DoubleArray): DoubleArray {
        val n = y.size
        val h = 1.0 / (n - 1)
        val d = DoubleArray(n - 1) { (y[it + 1] - y[it]) / h }
        val m = DoubleArray(n)
        m[0] = d[0]; m[n - 1] = d[n - 2]
        for (k in 1 until n - 1) m[k] = if (d[k - 1] * d[k] <= 0.0) 0.0 else (d[k - 1] + d[k]) * 0.5
        for (k in 0 until n - 1) {
            if (d[k] == 0.0) { m[k] = 0.0; m[k + 1] = 0.0; continue }
            val a = m[k] / d[k]; val b = m[k + 1] / d[k]
            val s = a * a + b * b
            if (s > 9.0) {
                val t = 3.0 / sqrt(s)
                m[k] = t * a * d[k]; m[k + 1] = t * b * d[k]
            }
        }
        return m
    }

    private fun values(p: List<Int>) = clean(p).let { c -> DoubleArray(N) { c[it] / TOP.toDouble() } }

    /** The curve through [p] at depth [x] (0..1), 0..1. */
    fun at(p: List<Int>, x: Double): Double = values(p).let { y -> eval(y, tangents(y), x) }

    /** The curve through [p] as a function of depth 0..1, for drawing it many times. */
    fun function(p: List<Int>): (Double) -> Double {
        val y = values(p)
        val m = tangents(y)
        return { x -> eval(y, m, x) }
    }

    private fun eval(y: DoubleArray, m: DoubleArray, x: Double): Double {
        val n = y.size
        val h = 1.0 / (n - 1)
        val xc = x.coerceIn(0.0, 1.0)
        val k = minOf(n - 2, floor(xc / h).toInt())
        val t = (xc - k * h) / h
        val t2 = t * t
        val t3 = t2 * t
        val v = (2 * t3 - 3 * t2 + 1) * y[k] + (t3 - 2 * t2 + t) * h * m[k] + (-2 * t3 + 3 * t2) * y[k + 1] + (t3 - t2) * h * m[k + 1]
        return v.coerceIn(0.0, 1.0)
    }

    /** The curve as the lookup the shaders read: [LUT_SIZE] entries, entry i = the curve at i / (LUT_SIZE - 1). */
    fun lut(p: List<Int>): FloatArray {
        val y = values(p)
        val m = tangents(y)
        return FloatArray(LUT_SIZE) { eval(y, m, it / (LUT_SIZE - 1).toDouble()).toFloat() }
    }
}
