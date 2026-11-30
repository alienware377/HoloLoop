package com.alienware377.hololoop.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class DepthCurveTest {
    private val flat = DepthCurve.IDENTITY

    @Test fun theDefaultIsTheStraightLineAndDoesNothing() {
        assertEquals(listOf(0, 125, 250, 375, 500, 625, 750, 875, 1000), flat)
        assertEquals(flat, Look().depthCurve)
        assertFalse(Look().depthCurveOn)
        assertFalse(DepthCurve.active(false, flat))
        // switched on but flat: still nothing to draw
        assertFalse(DepthCurve.active(true, flat))
        assertTrue(DepthCurve.active(true, DepthCurve.withPoint(flat, 0, 10)))
        // off keeps the dots but does nothing
        assertFalse(DepthCurve.active(false, DepthCurve.PRESETS[1].points))
    }

    @Test fun theStraightLineMapsEveryDepthToItself() {
        for (i in 0..1000) {
            val x = i / 1000.0
            assertEquals(x, DepthCurve.at(flat, x), 1e-12)
        }
        val lut = DepthCurve.lut(flat)
        assertEquals(DepthCurve.LUT_SIZE, lut.size)
        for (i in lut.indices) assertEquals(i / 1023f, lut[i], 1e-6f)
    }

    @Test fun cleanKeepsNineWholeNumbersThatNeverGoDown() {
        assertEquals(flat, DepthCurve.clean(null))
        assertEquals(flat, DepthCurve.clean(listOf(1, 2, 3)))
        assertEquals(listOf(0, 0, 300, 300, 500, 625, 750, 1000, 1000), DepthCurve.clean(listOf(-5, 0, 300, 100, 500, 625, 750, 5000, 20)))
        assertEquals(flat, DepthCurve.clean(flat))
    }

    @Test fun raisingTheBlackEndLiftsEverythingBelowIt() {
        val p = DepthCurve.withPoint(flat, 0, 300)
        assertEquals(listOf(300, 300, 300, 375, 500, 625, 750, 875, 1000), p)
    }

    @Test fun loweringTheWhiteEndPullsEverythingAboveItDown() {
        val p = DepthCurve.withPoint(flat, 8, 600)
        assertEquals(listOf(0, 125, 250, 375, 500, 600, 600, 600, 600), p)
    }

    @Test fun aMoveInsideTheNeighboursChangesNothingElse() {
        val p = DepthCurve.withPoint(flat, 4, 430)
        assertEquals(listOf(0, 125, 250, 375, 430, 625, 750, 875, 1000), p)
        // the dot may sit right on a neighbour
        assertEquals(375, DepthCurve.withPoint(flat, 4, 375)[3])
        assertEquals(flat, DepthCurve.withPoint(flat, 4, 500))
    }

    @Test fun pushedDotsStayWhereTheyAreWhenTheDotMovesOnTheOtherWay() {
        // a dot dragged up and back down from where the drag began leaves the others as they were then
        val start = DepthCurve.withPoint(flat, 2, 100)
        val up = DepthCurve.withPoint(start, 2, 700)
        assertEquals(listOf(0, 100, 700, 700, 700, 700, 750, 875, 1000), up)
        assertEquals(start, DepthCurve.withPoint(start, 2, 100))
    }

    @Test fun anyMoveKeepsTheDotsInOrderAndInRange() {
        val rnd = Random(7)
        var p = flat
        repeat(5000) {
            val i = rnd.nextInt(DepthCurve.N)
            val v = rnd.nextInt(1400) - 200
            val q = DepthCurve.withPoint(p, i, v)
            assertEquals(v.coerceIn(0, 1000), q[i])
            for (j in 1 until DepthCurve.N) assertTrue(q[j] >= q[j - 1])
            assertTrue(q.all { it in 0..1000 })
            // a dot only moves when the moved dot has to push it
            for (j in 0 until DepthCurve.N) if (j != i && q[j] != p[j]) {
                assertTrue(if (j > i) q[j] == q[i] && p[j] < q[i] else q[j] == q[i] && p[j] > q[i])
            }
            p = q
        }
    }

    @Test fun theCurveNeverGoesDownOrLeavesZeroToOne() {
        val rnd = Random(11)
        repeat(300) {
            var p = flat
            repeat(1 + rnd.nextInt(6)) { p = DepthCurve.withPoint(p, rnd.nextInt(DepthCurve.N), rnd.nextInt(1001)) }
            val lut = DepthCurve.lut(p)
            for (i in 1 until lut.size) assertTrue("$p at $i", lut[i] >= lut[i - 1])
            assertTrue(lut.all { it in 0f..1f })
            // and through the dots themselves
            for (k in 0 until DepthCurve.N) assertEquals(p[k] / 1000.0, DepthCurve.at(p, k / 8.0), 1e-12)
        }
    }

    @Test fun theCurveStaysBetweenItsDots() {
        val p = listOf(0, 20, 30, 40, 900, 910, 920, 930, 1000)
        for (i in 0..800) {
            val x = i / 800.0
            val k = minOf((x * 8).toInt(), 7)
            val y = DepthCurve.at(p, x)
            assertTrue("$x", y >= p[k] / 1000.0 - 1e-12 && y <= p[k + 1] / 1000.0 + 1e-12)
        }
    }

    @Test fun theEndsKeepTheirValues() {
        val p = DepthCurve.withPoint(DepthCurve.withPoint(flat, 0, 250), 8, 800)
        assertEquals(0.25, DepthCurve.at(p, 0.0), 1e-12)
        assertEquals(0.8, DepthCurve.at(p, 1.0), 1e-12)
        val lut = DepthCurve.lut(p)
        assertEquals(0.25f, lut[0], 1e-6f)
        assertEquals(0.8f, lut[1023], 1e-6f)
    }

    @Test fun raisingTheBlackEndLeavesTheForegroundAlone() {
        val p = DepthCurve.PRESETS.first { it.name == "Closer background" }.points
        // the near end (the last third of the depth) is hardly touched
        assertEquals(0.75, DepthCurve.at(p, 0.75), 1e-12)
        assertEquals(1.0, DepthCurve.at(p, 1.0), 1e-12)
        assertEquals(0.875, DepthCurve.at(p, 0.875), 1e-12)
        assertTrue(DepthCurve.at(p, 0.0) > 0.2)
    }

    @Test fun theReadyMadeCurvesAreValidAndDifferent() {
        assertEquals(flat, DepthCurve.PRESETS[0].points)
        for (pr in DepthCurve.PRESETS) {
            assertEquals(pr.name, pr.points, DepthCurve.clean(pr.points))
            assertEquals(DepthCurve.N, pr.points.size)
        }
        assertEquals(DepthCurve.PRESETS.size, DepthCurve.PRESETS.map { it.points }.toSet().size)
        assertEquals(DepthCurve.PRESETS.size, DepthCurve.PRESETS.map { it.name }.toSet().size)
        for (pr in DepthCurve.PRESETS.drop(1)) assertNotEquals(flat, pr.points)
    }

    /** The same case, with the same numbers, is checked by the PC's depthcurve test: both sides must agree. */
    @Test fun matchesTheDesktopMaths() {
        val p = listOf(80, 80, 300, 410, 500, 640, 700, 900, 1000)
        val xs = doubleArrayOf(0.0, 0.01, 0.0625, 0.125, 0.2, 1.0 / 3, 0.5, 0.6180339887498949, 0.75, 0.9, 0.999, 1.0)
        val ys = doubleArrayOf(0.08, 0.08, 0.08, 0.08, 0.19880000000000003, 0.37888888888888883, 0.5, 0.6341123504659874, 0.7, 0.9264, 0.9992031744, 1.0)
        for (i in xs.indices) assertEquals("x=${xs[i]}", ys[i], DepthCurve.at(p, xs[i]), 1e-13)
        val lut = DepthCurve.lut(p)
        assertEquals(0.07999999821186066, lut[0].toDouble(), 0.0)
        assertEquals(0.07999999821186066, lut[1].toDouble(), 0.0)
        assertEquals(0.49955126643180847, lut[511].toDouble(), 0.0)
        assertEquals(1.0, lut[1023].toDouble(), 0.0)
        var sum = 0.0
        for (v in lut) sum += v
        assertEquals(519.9256890118122, sum, 1e-9)
    }
}
