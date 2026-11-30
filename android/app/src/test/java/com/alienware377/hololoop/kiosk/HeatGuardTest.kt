package com.alienware377.hololoop.kiosk

import com.alienware377.hololoop.fx.FxState
import com.alienware377.hololoop.kiosk.HeatGuard.Level
import com.alienware377.hololoop.model.Look
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeatGuardTest {
    private val t0 = 1_000_000L
    private val s = 1000L

    /** Readings every [step] ms from [from] up to and including [to], all the same. Returns the time of the last one. */
    private fun HeatGuard.hold(from: Long, to: Long, temp: Int?, status: Int? = 0, step: Long = 5 * 1000L): Long {
        var t = from
        while (t <= to) { feed(t, temp, status); t += step }
        return to
    }

    @Test fun coolPhoneStaysNormal() {
        val g = HeatGuard()
        g.hold(t0, t0 + 600 * s, 310)
        assertEquals(Level.NORMAL, g.level)
        assertFalse(g.holdsWork)
    }

    @Test fun unknownReadingsAskForNothing() {
        val g = HeatGuard()
        g.hold(t0, t0 + 120 * s, null, null)
        assertEquals(Level.NORMAL, g.level)
    }

    @Test fun warmNeedsTheReadingToStayUpAndBeSeenMoreThanOnce() {
        val g = HeatGuard()
        assertFalse(g.feed(t0, 346, 0))
        assertFalse(g.feed(t0 + 10 * s, 346, 0))              // two readings, but only 10 s
        assertEquals(Level.NORMAL, g.level)
        assertTrue(g.feed(t0 + 25 * s, 346, 0))               // 25 s and three readings
        assertEquals(Level.WARM, g.level)
        assertTrue(g.holdsWork); assertFalse(g.cooling); assertFalse(g.pausesVideo)
    }

    @Test fun oneReadingAloneNeverMoves() {
        val g = HeatGuard()
        g.feed(t0, 360, 0)
        assertFalse(g.tick(t0 + 120 * s))                     // no second reading, however long it stands
        assertEquals(Level.NORMAL, g.level)
    }

    @Test fun aSpikeThatGoesAwayIsIgnored() {
        val g = HeatGuard()
        g.feed(t0, 360, 0)
        g.feed(t0 + 10 * s, 330, 0)                           // back down before it was confirmed
        g.feed(t0 + 30 * s, 330, 0)
        g.feed(t0 + 40 * s, 360, 0)
        g.feed(t0 + 50 * s, 330, 0)
        assertEquals(Level.NORMAL, g.level)
    }

    @Test fun hotAndCriticalComeAtTheirOwnTemperatures() {
        val g = HeatGuard()
        g.hold(t0, t0 + 30 * s, 356)
        assertEquals(Level.HOT, g.level)
        assertTrue(g.cooling); assertTrue(g.holdsWork); assertFalse(g.pausesVideo)
        g.hold(t0 + 35 * s, t0 + 70 * s, 376)
        assertEquals(Level.CRITICAL, g.level)
        assertTrue(g.pausesVideo)
    }

    @Test fun aRiseThatOnlyPartlyHoldsSettlesOnTheLowerLevel() {
        val g = HeatGuard()
        g.feed(t0, 380, 0)                                    // would be critical
        g.feed(t0 + 10 * s, 350, 0)                           // but is only warm
        g.feed(t0 + 25 * s, 350, 0)
        assertEquals(Level.WARM, g.level)
    }

    @Test fun thermalStatusAsksOnItsOwn() {
        val g = HeatGuard()
        g.hold(t0, t0 + 30 * s, 300, status = 1)
        assertEquals(Level.WARM, g.level)
        val h = HeatGuard()
        h.hold(t0, t0 + 30 * s, 300, status = 3)
        assertEquals(Level.CRITICAL, h.level)
        val m = HeatGuard()
        m.hold(t0, t0 + 30 * s, 300, status = 2)
        assertEquals(Level.HOT, m.level)
    }

    @Test fun warmEndsOnlyWhenClearlyCoolForAMinute() {
        val g = HeatGuard()
        val up = g.hold(t0, t0 + 30 * s, 350)
        assertEquals(Level.WARM, g.level)
        // just under where it came up is not cool enough
        g.hold(up + 5 * s, up + 400 * s, 340)
        assertEquals(Level.WARM, g.level)
        // 33.0 held, but not yet a minute
        val a = up + 405 * s
        g.hold(a, a + 55 * s, 330)
        assertEquals(Level.WARM, g.level)
        g.hold(a + 60 * s, a + 65 * s, 330)
        assertEquals(Level.NORMAL, g.level)
    }

    @Test fun aWobbleAroundTheExitRestartsTheMinute() {
        val g = HeatGuard()
        val up = g.hold(t0, t0 + 30 * s, 350)
        g.hold(up + 5 * s, up + 50 * s, 329)                  // 45 s cool
        g.feed(up + 55 * s, 335, 0)                           // a bit warmer: the count starts over
        g.hold(up + 60 * s, up + 100 * s, 329)
        assertEquals(Level.WARM, g.level)
        g.hold(up + 105 * s, up + 130 * s, 329)
        assertEquals(Level.NORMAL, g.level)
    }

    @Test fun noFlappingAroundAThreshold() {
        val g = HeatGuard()
        var changes = 0
        var t = t0
        // an hour of readings wobbling between 34.3 and 34.7, a reading every 5 s
        for (i in 0 until 720) {
            val temp = if (i % 2 == 0) 343 else 347
            if (g.feed(t, temp, 0)) changes++
            t += 5 * s
        }
        assertTrue("changed $changes times", changes <= 1)
        assertEquals(Level.NORMAL, g.level)                   // never held 20 s above, so never went up
    }

    @Test fun onceUpItStaysUpThroughTheSameWobble() {
        val g = HeatGuard()
        g.hold(t0, t0 + 30 * s, 350)
        var changes = 0
        var t = t0 + 35 * s
        for (i in 0 until 720) {
            if (g.feed(t, if (i % 2 == 0) 343 else 347, 0)) changes++
            t += 5 * s
        }
        assertEquals(0, changes)
        assertEquals(Level.WARM, g.level)
    }

    @Test fun comingDownTakesOneLevelAtATime() {
        val g = HeatGuard()
        var t = g.hold(t0, t0 + 30 * s, 380)
        assertEquals(Level.CRITICAL, g.level)
        // 35.9: out of critical after a minute, but still hot
        g.hold(t + 5 * s, t + 130 * s, 359); t += 130 * s
        assertEquals(Level.HOT, g.level)
        // 34.4: out of hot, a minute later
        g.hold(t + 5 * s, t + 130 * s, 344); t += 130 * s
        assertEquals(Level.WARM, g.level)
        g.hold(t + 5 * s, t + 130 * s, 320)
        assertEquals(Level.NORMAL, g.level)
    }

    @Test fun aThermalStatusThatStaysUpOnACoolPhoneEndsAfterAWhile() {
        val g = HeatGuard()
        val up = g.hold(t0, t0 + 30 * s, 300, status = 1)
        assertEquals(Level.WARM, g.level)
        g.hold(up + 5 * s, up + 200 * s, 300, status = 1)
        assertEquals(Level.WARM, g.level)                     // status still up, not yet trusted away
        g.hold(up + 205 * s, up + 420 * s, 300, status = 1)
        assertEquals(Level.NORMAL, g.level)
    }

    @Test fun switchedOffItStaysNormal() {
        val g = HeatGuard()
        g.hold(t0, t0 + 30 * s, 380)
        assertEquals(Level.CRITICAL, g.level)
        g.enabled = false
        assertEquals(Level.NORMAL, g.level)
        g.hold(t0 + 35 * s, t0 + 200 * s, 380)
        assertEquals(Level.NORMAL, g.level)
        assertEquals(380, g.tempC10)                          // the temperature is still read
        g.enabled = true
        g.hold(t0 + 205 * s, t0 + 240 * s, 380)
        assertEquals(Level.CRITICAL, g.level)
    }

    @Test fun lines() {
        assertNull(HeatGuard.line(Level.NORMAL, 310))
        assertEquals("Phone warm (35 C): downloads paused", HeatGuard.line(Level.WARM, 348))
        assertEquals("Phone hot (36 C): downloads paused, Go slowed down", HeatGuard.line(Level.HOT, 358))
        assertEquals("Phone hot (36 C): Go slowed down", HeatGuard.line(Level.HOT, 358, short = true))
        assertEquals("Phone too hot (38 C): paused until it cools", HeatGuard.line(Level.CRITICAL, 380))
        assertEquals("Phone warm: downloads paused", HeatGuard.line(Level.WARM, null))
        assertEquals("34 C", HeatGuard.degrees(344))
        assertNull(HeatGuard.degrees(null))
    }

    // ------------------------------------------------------------------ what hot does to the drawing

    @Test fun lighterLookEasesTheHeavyDrawingAndNothingElse() {
        val own = Look(iterations = 24, smoothSurfaces = true, edgeFix = 4, steady = 2, depthiness = 0.5f, outline = 5)
        val l = own.lighter()
        assertEquals(Look.LIGHT_ITERATIONS, l.iterations)
        assertFalse(l.smoothSurfaces)
        assertEquals(Look.LIGHT_EDGE_MAX, l.edgeFix)
        assertEquals(own.copy(iterations = l.iterations, smoothSurfaces = false, edgeFix = l.edgeFix), l)
        // the original is untouched
        assertEquals(24, own.iterations); assertEquals(4, own.edgeFix); assertTrue(own.smoothSurfaces)
    }

    @Test fun lighterNeverRaisesAnything() {
        val light = Look(iterations = 6, smoothSurfaces = false, edgeFix = 1)
        assertEquals(light, light.lighter())
        val l = Look(iterations = 14, edgeFix = 2).lighter()
        assertEquals(8, l.iterations); assertEquals(2, l.edgeFix)
    }

    @Test fun calmedFiltersDropTheMovingOnesOnly() {
        val s = FxState().with("grain", 12).with("contrast", 20)
        assertTrue(s.animated)
        val c = s.calmed()
        assertFalse(c.animated)
        assertEquals(20, c["contrast"])
        assertEquals(0, c["grain"])
        assertEquals(12, s["grain"])                          // the saved state is a different object, unchanged
        val still = FxState().with("contrast", 20)
        assertTrue(still.calmed() === still)
    }
}
