package com.alienware377.hololoop.model

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Turning more often, from a video's saved framing, without working the framing out again.
 * Same maths as main/turns.js on the PC; keep the two alike.
 *
 * A key is (time s, turn 0/90/-90, centre across the turned view, cut 0/1). Level 0 leaves the
 * track as it is. 1 (More) stays turned through upright breaks under 30 s and turns a shot from
 * its start, or to its end, when a turn comes within 5 s of it. 2 (Most) also turns every shot
 * that is turned for a part of it, and shots whose subject was too wide for the tall crop, with
 * breaks up to 90 s and shot edges up to 15 s.
 */
object Turns {
    val NAMES = listOf("Normal", "More", "Most")
    private const val RATE = 4

    private class Level(val bridge: Int, val edge: Int, val share: Double = 0.0, val wide: Boolean = false)
    private val LEVELS = arrayOf(null, Level(30, 5), Level(90, 15, 0.15, true))

    /** One turn key or crop key: (t, turn or centre, centre or width, cut). */
    class Key(val t: Double, val a: Double, val b: Double, val cut: Boolean)

    private fun keyAt(keys: List<Key>, t: Double): Int {
        var lo = 0
        var hi = keys.size - 1
        while (lo < hi) { val m = (lo + hi + 1) ushr 1; if (keys[m].t <= t) lo = m else hi = m - 1 }
        return lo
    }

    /**
     * [track]: turn keys (t, turn, centre, cut). [crop]: the crop keys (t, centre, width, cut).
     * [tall]: the picture is already tall or is side-by-side copies (never turned). [usualTurn]: the
     * video's usual turn, 0 when it has none. Returns the same list when there is nothing to do.
     */
    fun reshape(track: List<Key>, crop: List<Key>, minW: Double, tall: Boolean, usualTurn: Int, level: Int, duration: Double): List<Key> {
        val L = LEVELS.getOrNull(level) ?: return track
        if (track.isEmpty() || tall || minW >= 0.92) return track
        val end = maxOf(duration, track.last().t + 1, if (crop.isNotEmpty()) crop.last().t + 1 else 0.0)
        val n = ceil(end * RATE).toInt() + 1
        val r = IntArray(n)
        val c = DoubleArray(n)
        val cut = BooleanArray(n)

        for (i in 0 until n) {
            val t = i.toDouble() / RATE
            val k = keyAt(track, t)
            val K = track[k]
            r[i] = K.a.roundToInt()
            var cc = K.b
            val nx = track.getOrNull(k + 1)
            if (r[i] != 0 && nx != null && nx.a.roundToInt() == r[i] && !nx.cut && t > K.t)
                cc += (nx.b - cc) * min(1.0, (t - K.t) / max(1e-6, nx.t - K.t))
            c[i] = cc
        }
        fun at(t: Double) = Math.round(t * RATE).toInt().coerceIn(0, n - 1)
        cut[0] = true
        for (k in track) if (k.cut) cut[at(k.t)] = true
        for (k in crop) if (k.cut) cut[at(k.t)] = true
        val starts = (0 until n).filter { cut[it] }
        val shots = starts.mapIndexed { j, a -> a to (starts.getOrNull(j + 1) ?: n) }

        var n90 = 0
        var n270 = 0
        for (v in r) { if (v == 90) n90++ else if (v == -90) n270++ }
        // the way to turn new stretches: the way the track mostly turns (the players show a video one way
        // only), else the video's usual turn, else clockwise
        val usual = if (n90 + n270 > 0) (if (n270 > n90) -90 else 90) else if (usualTurn != 0) usualTurn else 90

        fun fill(a: Int, b: Int, d: Int, fixed: Double? = null) {
            val ca = if (a > 0 && r[a - 1] == d) c[a - 1] else null
            val cb = if (b < n && r[b] == d) c[b] else null
            for (i in a until b) {
                r[i] = d
                c[i] = fixed ?: if (ca != null && cb != null) ca + (cb - ca) * (i - a + 1) / (b - a + 1) else ca ?: cb ?: 0.5
            }
        }

        if (L.wide) {
            for ((a, b) in shots) {
                val wide = crop.any { val i = at(it.t); i in a until b && it.b > minW * 1.05 }
                val turned = (a until b).any { r[it] != 0 }
                if (wide && !turned) fill(a, b, usual, 0.5)
            }
        }
        if (L.share > 0) {
            for ((a, b) in shots) {
                var p = 0
                var m = 0
                for (i in a until b) { if (r[i] == 90) p++ else if (r[i] == -90) m++ }
                if (p == 0 && m == 0 || (p + m).toDouble() / (b - a) < L.share) continue
                val d = if (p >= m) 90 else -90
                var i = a
                while (i < b) {
                    var j = i
                    while (j < b && r[j] == 0) j++
                    if (j > i) fill(i, j, d) else j++
                    i = j
                }
            }
        }
        val bridge = L.bridge * RATE
        run {
            var i = 0
            while (i < n) {
                var j = i
                while (j < n && r[j] == r[i]) j++
                if (r[i] == 0 && i > 0 && j < n && r[i - 1] != 0 && r[j] == r[i - 1] && j - i < bridge) fill(i, j, r[i - 1])
                i = j
            }
        }
        val edge = L.edge * RATE
        for ((a, b) in shots) {
            var f = a
            while (f < b && r[f] == 0) f++
            if (f >= b) continue
            if (f > a && f - a < edge) fill(a, f, r[f])
            var l = b - 1
            while (l > a && r[l] == 0) l--
            if (l < b - 1 && b - 1 - l < edge) fill(l + 1, b, r[l])
        }

        val out = ArrayList<Key>()
        for (i in 0 until n) {
            if (i == 0 || r[i] != r[i - 1] || cut[i] || (r[i] != 0 && i % RATE == 0))
                out += Key(Math.round(i * 100.0 / RATE) / 100.0, r[i].toDouble(), Math.round(c[i] * 10000.0) / 10000.0, cut[i])
        }
        return out
    }
}
