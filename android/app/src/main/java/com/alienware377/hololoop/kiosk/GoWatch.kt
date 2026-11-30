package com.alienware377.hololoop.kiosk

/**
 * Tells a Go that dropped out from one that was unplugged, switched off or put to sleep, and walks a
 * short, bounded way back for the one that dropped. No clock, no Android: events and the time come in,
 * and [next] says what to do, so every case can be tested.
 *
 * What the Go does when it drops: its USB devices vanish, about 2 s later its display is removed, and a few
 * seconds on the USB devices come back without the picture. A press of its own power button leaves USB and
 * display in place (its power reads off). Unplugging takes USB and display away and they stay away.
 *
 *  - expected off: HoloLoop is asleep (sleep window, Sleep now) or the Go's power button was pressed. Nothing is done.
 *  - unplugged: USB and display gone for good (over [USB_GAP_MS]). Nothing is done.
 *  - dropped: USB left and came back within [USB_GAP_MS] but no display follows within [DISPLAY_WAIT_MS], or the
 *    display is gone with USB still there and the Go's power reads on.
 *
 * A drop goes through, stopping the moment the display is back and steady:
 *  1. waits while the phone is locked (a locked phone does not bring the picture back; a note asks for it to be
 *     unlocked, which is not a failed try and starts no limit),
 *  2. asks for the display again (the presentation is made anew),
 *  3. the app's own Sleep now, a pause, then Wake up,
 *  4. if that changed nothing at all: once more, or a plain power off and on when the wake does not do it,
 *  5. gives up with a notice, and does not try again for [COOLDOWN_MS].
 * Waits of several seconds sit between the steps, a Go whose display comes and goes more than twice during
 * the walk is left alone, and a hot phone cools before anything touches the Go's power.
 */
class GoWatch(now: Long, usb: Boolean, display: Boolean) {
    enum class Phase { QUIET, WAIT_UNLOCK, ASKED, WAIT_COOL, SLEEPING, WAKING, POWER_OFF, POWER_ON, GAVE_UP }

    sealed interface Step {
        object None : Step
        /** Look for the display again: the Go's presentation is made anew. */
        object AskDisplay : Step
        /** Read whether the Go's screen is on (answer comes back through [power]). */
        object CheckPower : Step
        /** The app's own Sleep now, without touching the sleep schedule or its manual override. */
        object SleepNow : Step
        /** The app's own Wake up, the same way; whatever was playing carries on where it was. */
        object WakeNow : Step
        /** One plain screen on or off command to the Go. */
        data class Power(val on: Boolean) : Step
    }

    enum class NoticeKind { UNLOCK, LOST }
    class Notice(val kind: NoticeKind, val text: String, val needsAccess: Boolean = false)

    var phase = Phase.QUIET; private set
    var notice: Notice? = null; private set
    /** How many times the picture came back after a drop (for the log). */
    var recovered = 0; private set

    // what the outside tells us
    private var usb = usb
    private var display = display
    private var asleep = false
    var locked = false
    var access = true
    var heatOk = true
    /** The app's Wake up also switches the Go's screen on (that option is on), so a plain power command adds nothing. */
    var wakeUsesPower = true
    var enabled = true

    // timeline
    private var usbGoneAt: Long? = null
    private var usbBackAt: Long? = null
    private var usbChangedAt = now
    private var displayGoneAt: Long? = if (display) null else now
    private var displayBackAt = now
    private var quietUntil = 0L
    private var powerOn: Boolean? = null
    private var powerAt = -1L
    private var asking = false
    private var askedAt = 0L
    private var buttonOff = false
    private var dropHandled = false

    // the walk
    private var stepAt = 0L
    private var attempts = 0
    private var flips = 0
    private var changes = 0
    private var coolSince = 0L
    private var cooldownUntil = 0L
    private val starts = ArrayDeque<Long>()
    private var counted = false             // this drop's walk is counted against the limit already

    /** Something is going on that needs a look every second; otherwise the owner can leave it be. */
    val pending: Boolean get() = enabled && (phase != Phase.QUIET || usbBackAt != null || (!display && usb && !buttonOff && !dropHandled))

    private val sequence get() = phase == Phase.ASKED || phase == Phase.WAIT_COOL || phase == Phase.SLEEPING ||
        phase == Phase.WAKING || phase == Phase.POWER_OFF || phase == Phase.POWER_ON
    private val trying get() = phase == Phase.SLEEPING || phase == Phase.WAKING || phase == Phase.POWER_OFF || phase == Phase.POWER_ON

    // ------------------------------------------------------------------ events

    fun usb(present: Boolean, now: Long) {
        if (present == usb) return
        usb = present; usbChangedAt = now
        if (trying) changes++
        if (!present) { usbGoneAt = now; usbBackAt = null }
        else {
            val gone = usbGoneAt
            usbBackAt = if (gone != null && now - gone <= USB_GAP_MS) now else null
            usbGoneAt = null
        }
    }

    fun display(present: Boolean, now: Long) {
        if (present == display) return
        display = present
        if (sequence) flips++
        if (trying) changes++
        if (present) { displayBackAt = now; displayGoneAt = null; usbBackAt = null }
        else displayGoneAt = now
    }

    /** HoloLoop is asleep for its own reasons (not the recovery's own sleep). */
    fun asleep(v: Boolean, now: Long) {
        if (v == asleep) return
        asleep = v
        // after waking, the Go gets a moment to come back before anyone decides it dropped
        if (!v) quietUntil = maxOf(quietUntil, now + QUIET_AFTER_WAKE_MS)
    }

    /** The app itself just switched the Go's screen: its USB and display may blink for a moment. */
    fun ownPower(now: Long) { quietUntil = maxOf(quietUntil, now + QUIET_AFTER_WAKE_MS) }

    /** The Go's screen state read back (true on, false off, null could not be reached). */
    fun power(on: Boolean?, now: Long) {
        asking = false; powerOn = on; powerAt = now
        if (on == false && phase == Phase.QUIET) buttonOff = true
        if (on == true) buttonOff = false
    }

    // ------------------------------------------------------------------ the decisions

    /** What to do now. Call it about once a second while [pending], and after every event. */
    fun next(now: Long): Step {
        if (!enabled) return Step.None
        if (asking && now - askedAt > POWER_REPLY_MS) { asking = false; powerOn = null; powerAt = now }

        if (asleep) {                                   // expected off: whatever was going on stops
            if (phase != Phase.QUIET) reset()
            return Step.None
        }
        if (display && now - displayBackAt >= STABLE_MS) {
            if (phase != Phase.QUIET) { recovered++; reset() }
            dropHandled = false; usbBackAt = null; buttonOff = false
            return Step.None
        }
        if (sequence && flips > MAX_FLIPS) return giveUp(now)

        return when (phase) {
            Phase.QUIET -> classify(now)
            Phase.WAIT_UNLOCK -> if (locked) Step.None else begin(now)
            Phase.GAVE_UP -> Step.None
            else -> walk(now)
        }
    }

    private fun walk(now: Long): Step {
        if (locked) return lockedMidway()
        val t = now - stepAt
        return when (phase) {
            Phase.ASKED -> if (t >= ASK_WAIT_MS) afterAsk(now) else Step.None
            Phase.WAIT_COOL -> when {
                heatOk -> startTry(now)
                now - coolSince > MAX_COOL_WAIT_MS -> giveUp(now)
                else -> Step.None
            }
            Phase.SLEEPING -> if (t >= SLEEP_PAUSE_MS) { phase = Phase.WAKING; stepAt = now; Step.WakeNow } else Step.None
            Phase.WAKING -> if (t >= VERIFY_MS) afterTry(now) else Step.None
            Phase.POWER_OFF -> if (t >= POWER_PAUSE_MS) { phase = Phase.POWER_ON; stepAt = now; Step.Power(true) } else Step.None
            Phase.POWER_ON -> if (t >= VERIFY_MS) afterTry(now) else Step.None
            else -> Step.None
        }
    }

    /** The phone locked while the walk was going: leave the Go switched on, then wait for the unlock. */
    private fun lockedMidway(): Step {
        val undo = when (phase) {
            Phase.SLEEPING -> Step.WakeNow
            Phase.POWER_OFF -> Step.Power(true)
            else -> Step.None
        }
        phase = Phase.WAIT_UNLOCK
        notice = unlockNotice()
        return undo
    }

    private fun classify(now: Long): Step {
        if (now < quietUntil) return Step.None
        if (dropHandled) return Step.None
        // the USB devices left and came back
        usbBackAt?.let { back ->
            if (display) { usbBackAt = null; return Step.None }      // a plain re-plug: the picture came with it
            return if (now - maxOf(back, quietUntil) >= DISPLAY_WAIT_MS) dropped(now) else Step.None
        }
        // the display went while the USB devices stayed
        val gone = displayGoneAt
        if (!display && usb && usbGoneAt == null && gone != null && !buttonOff) {
            val since = maxOf(gone, usbChangedAt)
            val needed = if (usbChangedAt > gone) DISPLAY_WAIT_MS else SETTLE_MS
            if (now - since < needed) return Step.None
            if (powerAt < gone) {                                    // not asked since it went: ask the Go
                if (asking) return Step.None
                asking = true; askedAt = now
                return Step.CheckPower
            }
            return when (powerOn) {
                false -> { buttonOff = true; Step.None }             // switched off with its own button
                else -> dropped(now)                                 // on (or no way to tell): its picture is lost
            }
        }
        return Step.None
    }

    private fun dropped(now: Long): Step {
        dropHandled = true
        attempts = 0; counted = false
        if (now < cooldownUntil) return giveUp(now, newCooldown = false)
        if (locked) { phase = Phase.WAIT_UNLOCK; notice = unlockNotice(); return Step.None }     // waiting, not a failed try
        return begin(now)
    }

    /** Starts (or, after an unlock, starts again) the walk. A drop counts against the limit once, not per start. */
    private fun begin(now: Long): Step {
        notice = null
        if (!counted) {
            while (starts.isNotEmpty() && now - starts.first() > START_WINDOW_MS) starts.removeFirst()
            if (now < cooldownUntil || starts.size >= MAX_STARTS) return giveUp(now, newCooldown = now >= cooldownUntil)
            starts.addLast(now); counted = true
        }
        phase = Phase.ASKED; stepAt = now; flips = 0
        return Step.AskDisplay
    }

    private fun afterAsk(now: Long): Step {
        if (!usb) return giveUp(now)                                 // nothing left to talk to
        if (!heatOk) { phase = Phase.WAIT_COOL; coolSince = now; return Step.None }
        return startTry(now)
    }

    private fun startTry(now: Long): Step {
        val sleepWake = attempts == 0 || wakeUsesPower
        val needsPower = !sleepWake || wakeUsesPower
        if (needsPower && (!access || !usb)) return giveUp(now)
        attempts++; changes = 0; stepAt = now
        return if (sleepWake) { phase = Phase.SLEEPING; Step.SleepNow } else { phase = Phase.POWER_OFF; Step.Power(false) }
    }

    private fun afterTry(now: Long): Step {
        // once more only when the first try changed nothing at all (a Go that blinked is not poked again)
        if (attempts < MAX_ATTEMPTS && changes == 0) {
            if (!heatOk) { phase = Phase.WAIT_COOL; coolSince = now; return Step.None }
            return startTry(now)
        }
        return giveUp(now)
    }

    private fun giveUp(now: Long, newCooldown: Boolean = true): Step {
        val undo = when (phase) {
            Phase.SLEEPING -> Step.WakeNow
            Phase.POWER_OFF -> Step.Power(true)
            else -> Step.None
        }
        phase = Phase.GAVE_UP
        if (newCooldown) cooldownUntil = now + COOLDOWN_MS
        notice = Notice(NoticeKind.LOST, LOST_TEXT, needsAccess = !access && usb)
        return undo
    }

    private fun unlockNotice() = Notice(NoticeKind.UNLOCK, UNLOCK_TEXT)

    private fun reset() {
        phase = Phase.QUIET; notice = null; attempts = 0; flips = 0; changes = 0; counted = false
        dropHandled = false
    }

    companion object {
        const val UNLOCK_TEXT = "Unlock the phone to bring the Go's picture back."
        const val LOST_TEXT = "The Go lost its picture. Unplug and replug it."

        /** USB gone this long or less and back counts as a drop; longer is an unplug. */
        const val USB_GAP_MS = 30_000L
        /** After the USB devices are back, the display has this long to follow. */
        const val DISPLAY_WAIT_MS = 8_000L
        /** A display gone with USB still there waits this long first (the USB side may follow it). */
        const val SETTLE_MS = 3_000L
        const val STABLE_MS = 3_000L
        const val ASK_WAIT_MS = 6_000L
        const val SLEEP_PAUSE_MS = 4_000L
        const val POWER_PAUSE_MS = 6_000L
        const val VERIFY_MS = 10_000L
        const val POWER_REPLY_MS = 5_000L
        const val QUIET_AFTER_WAKE_MS = 15_000L
        const val MAX_COOL_WAIT_MS = 20 * 60_000L
        const val COOLDOWN_MS = 10 * 60_000L
        const val START_WINDOW_MS = 30 * 60_000L
        const val MAX_STARTS = 3
        const val MAX_ATTEMPTS = 2
        /** The display coming and going more than this many times during a walk stops it. */
        const val MAX_FLIPS = 2
    }
}
