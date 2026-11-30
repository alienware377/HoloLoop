package com.alienware377.hololoop.model

import kotlin.math.exp

/** Finds the main subject's depth in a picture, for "Focus on the person". */
object Subject {
    /**
     * [d]: depths (0 far .. 1 near) on an [n] x [n] grid over the shown picture, row 0 at the bottom.
     * Splits the depths into a near and a far group (Otsu's method, cells near the middle count
     * more) and returns the middle depth of the near group when it stands out, else of everything.
     */
    fun depth(d: FloatArray, n: Int): Float {
        val bins = 32
        val hist = FloatArray(bins)
        val w = FloatArray(d.size)
        var total = 0f
        for (y in 0 until n) for (x in 0 until n) {
            val i = y * n + x
            val ux = (x + 0.5f) / n - 0.5f
            val uy = (y + 0.5f) / n - 0.55f      // a little above the middle, where faces usually are
            w[i] = exp(-(ux * ux) / (2 * 0.3f * 0.3f) - (uy * uy) / (2 * 0.35f * 0.35f))
            hist[bin(d[i], bins)] += w[i]
            total += w[i]
        }
        if (total <= 0f) return 0.5f

        // Otsu: the split that best separates the two groups' means
        var sumAll = 0f
        for (b in 0 until bins) sumAll += hist[b] * (b + 0.5f) / bins
        var w0 = 0f; var s0 = 0f
        var best = -1f; var split = bins
        for (b in 0 until bins - 1) {
            w0 += hist[b]; s0 += hist[b] * (b + 0.5f) / bins
            val w1 = total - w0
            if (w0 <= 0f || w1 <= 0f) continue
            val m0 = s0 / w0; val m1 = (sumAll - s0) / w1
            val v = w0 * w1 * (m1 - m0) * (m1 - m0)
            if (v > best) { best = v; split = b + 1 }
        }
        var wNear = 0f; var sNear = 0f; var sFar = 0f
        for (b in 0 until bins) {
            val c = (b + 0.5f) / bins
            if (b >= split) { wNear += hist[b]; sNear += hist[b] * c } else sFar += hist[b] * c
        }
        val wFar = total - wNear
        val standsOut = split < bins && wNear >= 0.1f * total && wFar > 0f && sNear / wNear - sFar / wFar > 0.12f
        val from = if (standsOut) split else 0
        return median(d, w, from, bins)
    }

    private fun bin(v: Float, bins: Int) = (v * bins).toInt().coerceIn(0, bins - 1)

    /** Weighted median of the depths whose bin is [from] or more. */
    private fun median(d: FloatArray, w: FloatArray, from: Int, bins: Int): Float {
        val idx = d.indices.filter { bin(d[it], bins) >= from }.sortedBy { d[it] }
        if (idx.isEmpty()) return 0.5f
        var sum = 0f
        for (i in idx) sum += w[i]
        var acc = 0f
        for (i in idx) { acc += w[i]; if (acc >= 0.5f * sum) return d[i] }
        return d[idx.last()]
    }
}
