package com.alienware377.hololoop.kiosk

import com.alienware377.hololoop.kiosk.GoWatch.NoticeKind
import com.alienware377.hololoop.kiosk.GoWatch.Phase
import com.alienware377.hololoop.kiosk.GoWatch.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GoWatchTest {
    private val T = 1_000_000L
    private val s = 1000L

    /** A Go that is plugged in and showing. */
    private fun watch() = GoWatch(T, usb = true, display = true)

    /** Runs the clock from [from] to [to] (every second) and returns the steps asked for, with the time. */
    private fun GoWatch.run(from: Long, to: Long): List<Pair<Long, Step>> {
        val out = ArrayList<Pair<Long, Step>>()
        var t = from
        while (t <= to) {
            val st = next(t)
            if (st !is Step.None) out += (t - T) / s to st
            t += s
        }
        return out
    }

    private fun steps(l: List<Pair<Long, Step>>) = l.map { it.second }

    /** What an unexpected drop looks like: USB gone, the display 2 s later, USB back 3 s after that without it. */
    private fun GoWatch.drop(at: Long) { usb(false, at); display(false, at + 2 * s); usb(true, at + 5 * s) }

    // ------------------------------------------------------------------ when nothing is done

    @Test fun aGoThatIsShowingIsLeftAlone() {
        val g = watch()
        assertTrue(g.run(T, T + 600 * s).isEmpty())
        assertFalse(g.pending)
    }

    @Test fun thePowerButtonLeavesItAlone() {
        val g = watch()
        // the Go's display goes dark, USB stays; its power reads off
        g.display(false, T + 10 * s)
        val first = g.run(T + 10 * s, T + 14 * s)
        assertEquals(listOf<Step>(Step.CheckPower), steps(first))
        g.power(false, T + 14 * s)
        assertTrue(g.run(T + 15 * s, T + 900 * s).isEmpty())
        assertEquals(Phase.QUIET, g.phase)
        assertNull(g.notice)
        assertFalse(g.pending)
    }

    @Test fun pressingTheButtonAgainClearsIt() {
        val g = watch()
        g.display(false, T + 10 * s)
        g.run(T + 10 * s, T + 14 * s); g.power(false, T + 14 * s)
        g.display(true, T + 100 * s)
        assertTrue(g.run(T + 100 * s, T + 110 * s).isEmpty())
        // later the display goes again, now with its power on: that is a drop
        g.display(false, T + 200 * s)
        assertEquals(listOf<Step>(Step.CheckPower), steps(g.run(T + 200 * s, T + 204 * s)))
    }

    @Test fun asleepMeansExpectedOff() {
        val g = watch()
        g.asleep(true, T)
        g.drop(T + 10 * s)
        assertTrue(g.run(T + 10 * s, T + 300 * s).isEmpty())
        assertNull(g.notice)
    }

    @Test fun unpluggedIsNotADrop() {
        val g = watch()
        g.usb(false, T + 10 * s); g.display(false, T + 12 * s)
        assertTrue(g.run(T + 10 * s, T + 600 * s).isEmpty())
        assertFalse(g.pending)
    }

    @Test fun aQuickReplugThatBringsThePictureIsNotADrop() {
        val g = watch()
        g.usb(false, T + 10 * s); g.display(false, T + 12 * s)
        g.usb(true, T + 14 * s); g.display(true, T + 16 * s)
        assertTrue(g.run(T + 10 * s, T + 120 * s).isEmpty())
    }

    @Test fun aLongUnplugThenAPlugWithAPictureIsNotADrop() {
        val g = watch()
        g.usb(false, T + 10 * s); g.display(false, T + 12 * s)
        g.usb(true, T + 120 * s); g.display(true, T + 123 * s)
        assertTrue(g.run(T + 10 * s, T + 300 * s).isEmpty())
    }

    @Test fun theDisplayLeavingJustBeforeTheUsbIsAnUnplug() {
        val g = watch()
        g.display(false, T + 10 * s); g.usb(false, T + 10 * s + 100)
        assertTrue(g.run(T + 10 * s, T + 100 * s).isEmpty())
    }

    @Test fun aBlinkOfTheUsbRightAfterWakingIsGivenTime() {
        val g = watch()
        g.asleep(true, T); g.asleep(false, T + 50 * s)             // woke up: the Go is switched on again
        g.drop(T + 50 * s)
        assertTrue(g.run(T + 50 * s, T + 64 * s).isEmpty())        // 15 s of grace
    }

    // ------------------------------------------------------------------ a drop and the way back

    @Test fun aDropIsAnsweredWithAskSleepWakeAndThePictureComesBack() {
        val g = watch()
        g.drop(T + 100 * s)
        val l = g.run(T + 105 * s, T + 124 * s)
        // 8 s after USB came back: ask for the display; 6 s on: Sleep now; 4 s on: Wake up
        assertEquals(listOf(113L to Step.AskDisplay, 119L to Step.SleepNow, 123L to Step.WakeNow), l)
        g.display(true, T + 126 * s)
        assertTrue(g.run(T + 140 * s, T + 150 * s).isEmpty())
        assertEquals(Phase.QUIET, g.phase)
        assertNull(g.notice)
        assertEquals(1, g.recovered)
    }

    @Test fun thePictureComingBackByItselfStopsTheWalk() {
        val g = watch()
        g.drop(T + 100 * s)
        val l = g.run(T + 105 * s, T + 114 * s)                    // asked for the display at 113
        assertEquals(listOf<Step>(Step.AskDisplay), steps(l))
        g.display(true, T + 115 * s)                               // the presentation came up
        assertTrue(g.run(T + 115 * s, T + 200 * s).isEmpty())      // no sleep, no wake
        assertEquals(Phase.QUIET, g.phase)
    }

    @Test fun displayGoneWhileTheGoIsOnIsADropToo() {
        val g = watch()
        g.display(false, T + 10 * s)
        assertEquals(listOf<Step>(Step.CheckPower), steps(g.run(T + 10 * s, T + 14 * s)))
        g.power(true, T + 14 * s)
        assertEquals(Step.AskDisplay, g.next(T + 14 * s))
    }

    @Test fun noAnswerFromTheGoCountsAsOn() {
        val g = watch()
        g.display(false, T + 10 * s)
        val l = g.run(T + 10 * s, T + 30 * s)                      // nobody answers the power question
        assertEquals(Step.CheckPower, l.first().second)
        assertTrue(steps(l).contains(Step.AskDisplay))
    }

    @Test fun whenItStaysDarkItTriesOnceMoreThenGivesUpWithANotice() {
        val g = watch()
        g.drop(T + 100 * s)
        val l = steps(g.run(T + 105 * s, T + 400 * s))
        // ask, sleep, wake, (nothing changed) sleep, wake, then the notice and no more
        assertEquals(listOf(Step.AskDisplay, Step.SleepNow, Step.WakeNow, Step.SleepNow, Step.WakeNow), l)
        assertEquals(Phase.GAVE_UP, g.phase)
        assertEquals(NoticeKind.LOST, g.notice!!.kind)
        assertEquals("The Go lost its picture. Unplug and replug it.", g.notice!!.text)
    }

    @Test fun aGoThatBlinkedIsNotTriedAgain() {
        val g = watch()
        g.drop(T + 100 * s)
        g.run(T + 105 * s, T + 120 * s)                            // sleep sent at 119
        g.usb(false, T + 121 * s); g.usb(true, T + 122 * s)        // it blinked in answer
        val rest = steps(g.run(T + 121 * s, T + 400 * s))
        assertEquals(listOf<Step>(Step.WakeNow), rest)             // the wake, and then it is left alone
        assertEquals(Phase.GAVE_UP, g.phase)
    }

    @Test fun withoutTheWakeSwitchingTheScreenThePlainPowerCommandIsTheLastResort() {
        val g = watch()
        g.wakeUsesPower = false
        g.drop(T + 100 * s)
        val l = steps(g.run(T + 105 * s, T + 400 * s))
        assertEquals(listOf(Step.AskDisplay, Step.SleepNow, Step.WakeNow, Step.Power(false), Step.Power(true)), l)
        assertEquals(Phase.GAVE_UP, g.phase)
    }

    @Test fun powerCommandsWaitAtLeastFiveSecondsBetweenThem() {
        val g = watch()
        g.wakeUsesPower = false
        g.drop(T + 100 * s)
        val l = g.run(T + 105 * s, T + 400 * s)
        val times = l.map { it.first }
        for (i in 1 until times.size) assertTrue("gap ${times[i] - times[i - 1]} s", times[i] - times[i - 1] >= 4)
        val off = l.first { it.second == Step.Power(false) }.first
        val on = l.first { it.second == Step.Power(true) }.first
        assertTrue(on - off >= 5)
    }

    @Test fun noAccessMeansNoPowerStepsAndOneNoticeWithAButton() {
        val g = watch()
        g.access = false
        g.drop(T + 100 * s)
        val l = steps(g.run(T + 105 * s, T + 400 * s))
        assertEquals(listOf<Step>(Step.AskDisplay), l)
        assertEquals(NoticeKind.LOST, g.notice!!.kind)
        assertTrue(g.notice!!.needsAccess)
    }

    @Test fun withoutAccessAWakeThatDoesNotTouchThePowerStillRuns() {
        val g = watch()
        g.access = false; g.wakeUsesPower = false
        g.drop(T + 100 * s)
        val l = steps(g.run(T + 105 * s, T + 140 * s))
        assertEquals(listOf(Step.AskDisplay, Step.SleepNow, Step.WakeNow), l)
    }

    @Test fun aDropWithinTenMinutesOfAGiveUpIsLeftAlone() {
        val g = watch()
        g.drop(T + 100 * s)
        g.run(T + 105 * s, T + 200 * s)
        assertEquals(Phase.GAVE_UP, g.phase)
        // the Go is replugged, the picture is back for a while, then it drops again 5 minutes after the give-up
        g.display(true, T + 210 * s)
        g.run(T + 210 * s, T + 220 * s)
        assertEquals(Phase.QUIET, g.phase)
        g.drop(T + 400 * s)
        assertTrue(g.run(T + 405 * s, T + 700 * s).isEmpty())
        assertEquals(Phase.GAVE_UP, g.phase)
        assertEquals(NoticeKind.LOST, g.notice!!.kind)
    }

    @Test fun afterTheTenMinutesADropIsWorkedOnAgain() {
        val g = watch()
        g.drop(T + 100 * s)
        g.run(T + 105 * s, T + 200 * s)
        g.display(true, T + 210 * s); g.run(T + 210 * s, T + 220 * s)
        g.drop(T + 900 * s)                                        // well past the 10 minutes
        assertEquals(Step.AskDisplay, g.run(T + 905 * s, T + 920 * s).first().second)
    }

    @Test fun noMoreThanThreeWalksInHalfAnHour() {
        val g = watch()
        var at = T + 100 * s
        repeat(3) {
            g.drop(at)
            val l = g.run(at + 5 * s, at + 14 * s)
            assertEquals(Step.AskDisplay, l.first().second)
            g.display(true, at + 15 * s)                           // each one comes back by itself
            g.run(at + 15 * s, at + 20 * s)
            at += 200 * s
        }
        g.drop(at)
        assertTrue(g.run(at + 5 * s, at + 60 * s).isEmpty())
        assertEquals(Phase.GAVE_UP, g.phase)
    }

    // ------------------------------------------------------------------ the display coming and going

    @Test fun aDisplayThatKeepsComingAndGoingIsLeftAlone() {
        val g = watch()
        g.drop(T + 100 * s)
        g.run(T + 105 * s, T + 113 * s)                            // asked for the display
        g.display(true, T + 114 * s); g.display(false, T + 115 * s); g.display(true, T + 116 * s)
        assertEquals(emptyList<Step>(), steps(g.run(T + 116 * s, T + 118 * s)))
        assertEquals(Phase.GAVE_UP, g.phase)
        assertEquals(NoticeKind.LOST, g.notice!!.kind)
        // if the picture then stays, the notice goes by itself
        g.run(T + 119 * s, T + 125 * s)
        assertEquals(Phase.QUIET, g.phase)
        assertNull(g.notice)
    }

    @Test fun aFlickerDuringTheSleepStillEndsWithTheGoSwitchedOn() {
        val g = watch()
        g.drop(T + 100 * s)
        g.run(T + 105 * s, T + 120 * s)                            // sleep sent at 119
        g.display(true, T + 120 * s); g.display(false, T + 120 * s + 500); g.display(true, T + 121 * s)
        assertEquals(listOf<Step>(Step.WakeNow), steps(g.run(T + 121 * s, T + 125 * s)))
    }

    // ------------------------------------------------------------------ the phone is locked

    @Test fun aLockedPhoneWaitsForTheUnlockAndThatIsNotAFailedTry() {
        val g = watch()
        g.locked = true
        g.drop(T + 100 * s)
        val l = g.run(T + 105 * s, T + 600 * s)
        assertTrue(l.isEmpty())
        assertEquals(Phase.WAIT_UNLOCK, g.phase)
        assertEquals(NoticeKind.UNLOCK, g.notice!!.kind)
        assertEquals("Unlock the phone to bring the Go's picture back.", g.notice!!.text)
        // unlocked a long while later: the walk starts once, and no ten minute limit is in the way
        g.locked = false
        val after = steps(g.run(T + 700 * s, T + 760 * s))
        assertEquals(listOf(Step.AskDisplay, Step.SleepNow, Step.WakeNow), after.take(3))
        assertNull(g.notice?.takeIf { it.kind == NoticeKind.UNLOCK })
    }

    @Test fun theUnlockNoticeGoesWhenThePictureComesBackByItself() {
        val g = watch()
        g.locked = true
        g.drop(T + 100 * s)
        g.run(T + 105 * s, T + 130 * s)
        g.display(true, T + 140 * s)
        assertTrue(g.run(T + 140 * s, T + 150 * s).isEmpty())
        assertEquals(Phase.QUIET, g.phase)
        assertNull(g.notice)
    }

    @Test fun lockedMidwayStopsTheWalkAndLeavesTheGoOn() {
        val g = watch()
        g.drop(T + 100 * s)
        g.run(T + 105 * s, T + 120 * s)                            // Sleep now was sent at 119
        g.locked = true
        assertEquals(Step.WakeNow, g.next(T + 121 * s))            // the Go is not left asleep
        assertEquals(Phase.WAIT_UNLOCK, g.phase)
        assertEquals(NoticeKind.UNLOCK, g.notice!!.kind)
        assertTrue(g.run(T + 122 * s, T + 300 * s).isEmpty())
    }

    @Test fun afterAnUnlockMidwayTheWalkContinuesWithinTheSameLimits() {
        val g = watch()
        g.drop(T + 100 * s)
        g.run(T + 105 * s, T + 120 * s)
        g.locked = true; g.next(T + 121 * s)
        g.locked = false
        val l = steps(g.run(T + 200 * s, T + 600 * s))
        // asks again, then only one more sleep and wake (the first was try number one), then gives up
        assertEquals(listOf(Step.AskDisplay, Step.SleepNow, Step.WakeNow), l)
        assertEquals(Phase.GAVE_UP, g.phase)
        assertEquals("The Go lost its picture. Unplug and replug it.", g.notice!!.text)
    }

    @Test fun unlockedButStillNoPictureEndsWithTheReplugNotice() {
        val g = watch()
        g.locked = true
        g.drop(T + 100 * s)
        g.run(T + 105 * s, T + 130 * s)
        assertEquals(Phase.WAIT_UNLOCK, g.phase)
        g.locked = false
        val l = steps(g.run(T + 131 * s, T + 500 * s))
        assertEquals(listOf(Step.AskDisplay, Step.SleepNow, Step.WakeNow, Step.SleepNow, Step.WakeNow), l)
        assertEquals(NoticeKind.LOST, g.notice!!.kind)
    }

    // ------------------------------------------------------------------ sleeping, heat

    @Test fun asleepStopsAWalkInProgress() {
        val g = watch()
        g.drop(T + 100 * s)
        g.run(T + 105 * s, T + 114 * s)
        g.asleep(true, T + 115 * s)
        assertTrue(g.run(T + 115 * s, T + 300 * s).isEmpty())
        assertEquals(Phase.QUIET, g.phase)
        assertNull(g.notice)
    }

    @Test fun aHotPhoneCoolsBeforeTheGoIsPutToSleepAndWoken() {
        val g = watch()
        g.heatOk = false
        g.drop(T + 100 * s)
        val l = g.run(T + 105 * s, T + 400 * s)
        assertEquals(listOf<Step>(Step.AskDisplay), steps(l))      // asking for the display is harmless, the rest waits
        assertEquals(Phase.WAIT_COOL, g.phase)
        g.heatOk = true
        assertEquals(Step.SleepNow, g.next(T + 401 * s))
    }

    @Test fun aPhoneThatNeverCoolsEndsWithTheNotice() {
        val g = watch()
        g.heatOk = false
        g.drop(T + 100 * s)
        g.run(T + 105 * s, T + 100 * s + GoWatch.MAX_COOL_WAIT_MS / s * s + 60 * s)
        assertEquals(Phase.GAVE_UP, g.phase)
    }

    @Test fun nothingWhileSwitchedOff() {
        val g = watch()
        g.enabled = false
        g.drop(T + 100 * s)
        assertTrue(g.run(T + 105 * s, T + 300 * s).isEmpty())
    }

    @Test fun pendingOnlyWhileThereIsSomethingToWatch() {
        val g = watch()
        assertFalse(g.pending)
        g.usb(false, T + 10 * s)
        assertFalse(g.pending)                                     // unplugged: nothing to do
        g.display(false, T + 12 * s); g.usb(true, T + 15 * s)
        assertTrue(g.pending)
        g.display(true, T + 17 * s)
        g.next(T + 21 * s)
        assertFalse(g.pending)
    }
}
