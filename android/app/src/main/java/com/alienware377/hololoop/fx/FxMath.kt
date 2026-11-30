package com.alienware377.hololoop.fx

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The plain maths behind the tone curves, HSL bands, calibration and toning. The shader does
 * the per-pixel part; what can be worked out once per change is done here, and the per-pixel
 * parts are mirrored here too so they can be unit tested.
 */
object FxMath {

    // ------------------------------------------------------------------ tone curves

    /** The fixed inputs of a curve's five points, as fractions. */
    val CURVE_X = floatArrayOf(0f, 0.25f, 0.5f, 0.75f, 1f)

    /**
     * Tangents for a monotone cubic through ([CURVE_X], [ys]) (Fritsch and Carlson), so the
     * curve never swings past its points: between two points it stays between their values.
     */
    fun curveTangents(ys: FloatArray): FloatArray {
        val n = ys.size
        val d = FloatArray(n - 1) { (ys[it + 1] - ys[it]) / (CURVE_X[it + 1] - CURVE_X[it]) }
        val m = FloatArray(n)
        m[0] = d[0]; m[n - 1] = d[n - 2]
        for (k in 1 until n - 1) m[k] = if (d[k - 1] * d[k] <= 0f) 0f else (d[k - 1] + d[k]) * 0.5f
        for (k in 0 until n - 1) {
            if (d[k] == 0f) { m[k] = 0f; m[k + 1] = 0f; continue }
            val a = m[k] / d[k]; val b = m[k + 1] / d[k]
            val s = a * a + b * b
            if (s > 9f) {
                val t = 3f / sqrt(s)
                m[k] = t * a * d[k]; m[k + 1] = t * b * d[k]
            }
        }
        return m
    }

    /** The curve through [ys] (outputs 0..1 at [CURVE_X]) at [x], clamped to 0..1. */
    fun curveAt(ys: FloatArray, m: FloatArray, x: Float): Float {
        val xc = x.coerceIn(0f, 1f)
        var k = 0
        while (k < CURVE_X.size - 2 && xc > CURVE_X[k + 1]) k++
        val h = CURVE_X[k + 1] - CURVE_X[k]
        val t = (xc - CURVE_X[k]) / h
        val t2 = t * t; val t3 = t2 * t
        val y = (2 * t3 - 3 * t2 + 1) * ys[k] + (t3 - 2 * t2 + t) * h * m[k] +
            (-2 * t3 + 3 * t2) * ys[k + 1] + (t3 - t2) * h * m[k + 1]
        return y.coerceIn(0f, 1f)
    }

    fun curveAt(ys: FloatArray, x: Float) = curveAt(ys, curveTangents(ys), x)

    /**
     * The four curves baked into a 256 x 1 RGBA lookup: the master curve first, then each
     * channel's own. Points are 0..100 like the settings.
     */
    fun bakeCurves(all: IntArray, red: IntArray, green: IntArray, blue: IntArray): ByteArray {
        fun ys(p: IntArray) = FloatArray(p.size) { p[it] / 100f }
        val ya = ys(all); val yr = ys(red); val yg = ys(green); val yb = ys(blue)
        val ma = curveTangents(ya); val mr = curveTangents(yr); val mg = curveTangents(yg); val mb = curveTangents(yb)
        val out = ByteArray(256 * 4)
        for (i in 0 until 256) {
            val v = curveAt(ya, ma, i / 255f)
            out[i * 4] = toByte(curveAt(yr, mr, v))
            out[i * 4 + 1] = toByte(curveAt(yg, mg, v))
            out[i * 4 + 2] = toByte(curveAt(yb, mb, v))
            out[i * 4 + 3] = -1
        }
        return out
    }

    private fun toByte(v: Float) = (v * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()

    // ------------------------------------------------------------------ HSL bands

    /** Centres of the eight colour bands in degrees: red, orange, yellow, green, aqua, blue, purple, magenta. */
    val BAND_DEG = floatArrayOf(0f, 30f, 60f, 120f, 180f, 240f, 270f, 300f)

    /** How far one band's hue setting turns its colours at 100, in degrees. */
    const val HSL_HUE_DEG = 30f

    /** Degrees from band [i]'s centre down to the previous band's and up to the next one's. */
    fun bandSpan(i: Int): Pair<Float, Float> {
        val n = BAND_DEG.size
        val lo = ((BAND_DEG[i] - BAND_DEG[(i + n - 1) % n]) % 360f + 360f) % 360f
        val hi = ((BAND_DEG[(i + 1) % n] - BAND_DEG[i]) % 360f + 360f) % 360f
        return lo to hi
    }

    private fun smooth(t: Float): Float { val x = t.coerceIn(0f, 1f); return x * x * (3f - 2f * x) }

    /**
     * How much band [i] owns hue [hDeg]: 1 at its centre, easing smoothly to 0 at the
     * neighbouring centres. The eight weights add up to 1 at every hue.
     */
    fun bandWeight(i: Int, hDeg: Float): Float {
        val (lo, hi) = bandSpan(i)
        var d = (hDeg - BAND_DEG[i]) % 360f
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        val t = if (d >= 0f) d / hi else -d / lo
        return 1f - smooth(t)
    }

    /**
     * One pixel through the HSL bands, as the shader does it. [bands] holds hue, saturation and
     * luminance per band, each -1..1.
     */
    fun applyHsl(rgb: FloatArray, bands: Array<FloatArray>): FloatArray {
        val hsv = rgbToHsv(rgb)
        val chroma = rgb.max() - rgb.min()
        val sw = smooth(hsv[1] / 0.2f) * smooth(chroma / 0.03f)
        var dh = 0f; var ds = 0f; var dl = 0f
        for (i in bands.indices) {
            val b = bands[i]
            if (b[0] == 0f && b[1] == 0f && b[2] == 0f) continue
            val w = bandWeight(i, hsv[0] * 360f) * sw
            dh += w * b[0]; ds += w * b[1]; dl += w * b[2]
        }
        if (dh == 0f && ds == 0f && dl == 0f) return rgb.copyOf()
        val h = ((hsv[0] + dh * HSL_HUE_DEG / 360f) % 1f + 1f) % 1f
        val c = hsvToRgb(h, hsv[1], hsv[2])
        val l = luma(c)
        for (j in 0..2) c[j] = (l + (c[j] - l) * (1f + ds)).coerceIn(0f, 1f)
        val k = dl * 0.8f
        if (k < 0f) {
            val g = pow2(k)
            for (j in 0..2) c[j] *= g
        } else if (k > 0f) {
            val g = pow2(k)
            val m = c.max()
            if (m * g > 1f) {
                val t = (m * g - 1f) / (m * g)
                for (j in 0..2) { val v = c[j] / maxOf(m, 1e-4f); c[j] = v + (1f - v) * t }
            } else for (j in 0..2) c[j] *= g
        }
        for (j in 0..2) c[j] = c[j].coerceIn(0f, 1f)
        return c
    }

    fun luma(c: FloatArray) = c[0] * LR + c[1] * LG + c[2] * LB

    private fun pow2(x: Float) = Math.pow(2.0, x.toDouble()).toFloat()

    // ------------------------------------------------------------------ calibration

    private const val LR = 0.299f
    private const val LG = 0.587f
    private const val LB = 0.114f

    /**
     * The calibration as a 3x3 colour matrix (column-major, for glUniformMatrix3fv). Each primary
     * turns around the grey axis by up to 30 degrees and gets more or less colour; greys stay
     * grey. Then [balance] tints the whole picture: below 0 warmer (orange), above 0 cooler (cyan).
     * Every argument runs -1..1.
     */
    fun calibMatrix(balance: Float, hue: FloatArray, sat: FloatArray): FloatArray {
        val third = 1f / 3f
        // each primary's colour part (its offset from grey), turned and scaled
        val cols = Array(3) { j ->
            val c = FloatArray(3) { if (it == j) 1f - third else -third }
            val r = rotateAroundGrey(c, hue[j] * 30f)
            val k = 1f + sat[j] * 0.5f
            FloatArray(3) { r[it] * k }
        }
        // the colour parts of the three primaries must still cancel out, or greys get tinted
        val mean = FloatArray(3) { i -> (cols[0][i] + cols[1][i] + cols[2][i]) * third }
        val gain = floatArrayOf(1f - 0.15f * balance, 1f + 0.03f * balance, 1f + 0.15f * balance)
        val out = FloatArray(9)
        for (j in 0..2) for (i in 0..2) out[j * 3 + i] = (third + cols[j][i] - mean[i]) * gain[i]
        return out
    }

    /** [v] turned [deg] degrees around the grey axis (positive goes red to green to blue). */
    fun rotateAroundGrey(v: FloatArray, deg: Float): FloatArray {
        if (deg == 0f) return v.copyOf()
        val a = Math.toRadians(deg.toDouble())
        val c = cos(a).toFloat(); val s = sin(a).toFloat()
        val k = 1f / sqrt(3f)
        // Rodrigues around (1,1,1)/sqrt(3)
        val dot = (v[0] + v[1] + v[2]) * k
        val cx = k * (v[2] - v[1]); val cy = k * (v[0] - v[2]); val cz = k * (v[1] - v[0])
        return floatArrayOf(
            v[0] * c + cx * s + k * dot * (1 - c),
            v[1] * c + cy * s + k * dot * (1 - c),
            v[2] * c + cz * s + k * dot * (1 - c),
        )
    }

    // ------------------------------------------------------------------ toning

    /** A colour's offset from its own grey for hue [deg] at [sat] 0..1, so adding it tints without brightening. */
    fun toneOffset(deg: Float, sat: Float): FloatArray {
        val c = hsvToRgb(deg / 360f, 1f, 1f)
        val l = c[0] * LR + c[1] * LG + c[2] * LB
        return FloatArray(3) { (c[it] - l) * sat * 0.25f }
    }

    // ------------------------------------------------------------------ colour helpers

    fun hsvToRgb(h: Float, s: Float, v: Float): FloatArray {
        val hh = (h - floor(h)) * 6f
        fun ch(o: Float): Float {
            val p = abs(((hh + o) % 6f) - 3f) - 1f
            return v * (1f - s + s * p.coerceIn(0f, 1f))
        }
        return floatArrayOf(ch(0f), ch(4f), ch(2f))
    }

    fun rgbToHsv(c: FloatArray): FloatArray {
        val mx = c.max(); val mn = c.min(); val d = mx - mn
        val h = when {
            d <= 0f -> 0f
            mx == c[0] -> ((c[1] - c[2]) / d / 6f + 1f) % 1f
            mx == c[1] -> ((c[2] - c[0]) / d + 2f) / 6f
            else -> ((c[0] - c[1]) / d + 4f) / 6f
        }
        return floatArrayOf(h, if (mx > 0f) d / mx else 0f, mx)
    }

    /** An opaque Android colour int for hue [deg] at full saturation and brightness. */
    fun hueColor(deg: Float): Int {
        val c = hsvToRgb(deg / 360f, 1f, 1f)
        return (0xFF shl 24) or ((c[0] * 255f + 0.5f).toInt() shl 16) or ((c[1] * 255f + 0.5f).toInt() shl 8) or (c[2] * 255f + 0.5f).toInt()
    }
}
