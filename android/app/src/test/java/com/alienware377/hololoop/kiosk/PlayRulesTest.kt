package com.alienware377.hololoop.kiosk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayRulesTest {
    private val ready = listOf("a", "b", "c")
    private val none: (String) -> Int = { 0 }

    @Test fun theVideoThatWasOnComesBackNotTheNextOne() {
        // the Go's picture went away and came back: nothing is playing, "b" was on
        assertEquals("b", PlayRules.comeBack("b", ready, none))
    }

    @Test fun nothingToPutBackStartsTheNextOne() {
        assertNull(PlayRules.comeBack(null, ready, none))                 // first start
        assertNull(PlayRules.comeBack("gone", ready, none))               // it left the phone meanwhile
    }

    @Test fun aVideoThatKeepsFailingIsNotPutBack() {
        assertNull(PlayRules.comeBack("b", ready) { if (it == "b") PlayRules.MAX_ERRORS else 0 })
        assertEquals("b", PlayRules.comeBack("b", ready) { if (it == "b") PlayRules.MAX_ERRORS - 1 else 0 })
    }

    @Test fun aShortVideoComesBackAtItsSpotAfterADrop() {
        val short = 3 * 60_000L
        // 1:41 into a 3 minute video, a drop: back a moment before that
        assertEquals(101_000 - PlayRules.REWIND_MS, PlayRules.startAt(short, 0, 101_000, true))
        // picked or reached normally: from the start
        assertEquals(0L, PlayRules.startAt(short, 0, 101_000, false))
    }

    @Test fun aLongVideoKeepsItsSavedSpotButADropUsesTheFresherOne() {
        val long = 90 * 60_000L
        assertEquals(40_000L, PlayRules.startAt(long, 40_000, 0, false))          // restart: the saved spot
        assertEquals(1_000_000L - PlayRules.REWIND_MS, PlayRules.startAt(long, 40_000, 1_000_000, true))
    }

    @Test fun theSpotNeverGoesBelowZero() {
        assertEquals(0L, PlayRules.startAt(60_000, 0, 500, true))
        assertEquals(0L, PlayRules.startAt(60_000, 0, 0, true))                   // no spot known: the start
    }

    @Test fun onlyAnEndNearTheEndIsReal() {
        assertTrue(PlayRules.isRealEnd(178_000, 180_000))
        assertTrue(PlayRules.isRealEnd(180_000, 180_000))
        assertTrue(PlayRules.isRealEnd(0, 0))                     // length never known
        assertFalse(PlayRules.isRealEnd(61_000, 180_000))         // cut short: not a reason to skip
    }

    @Test fun oneErrorTriesAgainAndRepeatedOnesGiveUp() {
        val e = PlayRules.Errors()
        assertFalse(e.gaveUp(e.add("a", 0)))
        assertFalse(e.gaveUp(e.add("a", 10_000)))
        assertTrue(e.gaveUp(e.add("a", 20_000)))
    }

    @Test fun errorsFarApartAreNotRepeatedErrors() {
        val e = PlayRules.Errors()
        e.add("a", 0); e.add("a", 60_000)
        // the first one is more than two minutes old now
        assertEquals(2, e.add("a", 125_000))
        assertFalse(e.gaveUp(2))
    }

    @Test fun errorsAreCountedPerVideoAndCanBeCleared() {
        val e = PlayRules.Errors()
        e.add("a", 0); e.add("a", 1); assertEquals(1, e.add("b", 2))
        e.clear("a")
        assertEquals(1, e.add("a", 3))
    }

    @Test fun retriesWaitLongerEachTime() {
        assertEquals(1_500L, PlayRules.retryDelay(1))
        assertTrue(PlayRules.retryDelay(2) > PlayRules.retryDelay(1))
        assertEquals(PlayRules.retryDelay(4), PlayRules.retryDelay(9))
    }

    @Test fun aGoWakeKeepsTheVideoAndItsSpot() {
        // the whole wake: video "b" played to 2:05, the Go went off and came back (display removed, added, a new
        // presentation with nothing playing). The ticker asks what to do, the answer is the same video at 2:05.
        val spotMs = 125_000L
        val back = PlayRules.comeBack("b", ready, none)
        assertEquals("b", back)
        assertEquals(spotMs - PlayRules.REWIND_MS, PlayRules.startAt(4 * 60_000L, 0, spotMs, true))
        // and asking again after it started (playing again) changes nothing about the order: no key moved on
        assertEquals("b", PlayRules.comeBack(back, ready, none))
    }
}
