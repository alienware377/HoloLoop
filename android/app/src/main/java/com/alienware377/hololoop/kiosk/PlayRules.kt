package com.alienware377.hololoop.kiosk

/**
 * What plays after the Go's picture went away and came back, after a sleep, or after an error.
 *
 * The rule: the video that was on comes back on at its spot. Only a real end of the video, or the
 * same error again and again, moves on to the next one. None of this touches the order the next
 * videos come in (the shuffle history lives with the playlist, and nothing here changes it).
 */
object PlayRules {
    /** Videos at least this long keep a saved spot for good (a restart, or picking them again, carries on). */
    const val LONG_MS = 10 * 60_000L

    /** An error this many times within [ERROR_WINDOW_MS] on one video moves on. */
    const val MAX_ERRORS = 3
    const val ERROR_WINDOW_MS = 120_000L

    /** A little before the spot, so the picture does not come back after the moment it stopped at. */
    const val REWIND_MS = 1_500L

    /** The end of a video is real when it was reported this close to where the video stops. */
    const val END_SLACK_MS = 6_000L

    /**
     * The video to put back on when the Go has no video running ([current] was playing before it went),
     * or null when there is nothing to put back and the next one should start.
     * [ready] are the keys that can be played now, [errors] counts the failed tries a key has.
     */
    fun comeBack(current: String?, ready: Collection<String>, errors: (String) -> Int): String? =
        current?.takeIf { it in ready && errors(it) < MAX_ERRORS }

    /**
     * Where a video starts, in ms. [interrupted]: it was on already and is being put back (the Go came back,
     * the phone woke up, an error), so it carries on from [spot] whatever its length. Otherwise only a long
     * video carries on, from the [saved] spot kept for it.
     */
    fun startAt(durationMs: Long, saved: Long, spot: Long, interrupted: Boolean): Long = when {
        interrupted && spot > 0 -> (spot - REWIND_MS).coerceAtLeast(0)
        durationMs >= LONG_MS -> saved.coerceAtLeast(0)
        else -> 0
    }

    /**
     * Whether the player's "ended" is the video really finishing: its last known position is near the end
     * (or the length was never known). One cut short (a bad file) is an error, not a skip.
     */
    fun isRealEnd(positionMs: Long, durationMs: Long): Boolean =
        durationMs <= 0 || positionMs >= durationMs - END_SLACK_MS

    /** Waiting time before the next try of a video that failed, in ms; [n] counts the errors so far (1 = first). */
    fun retryDelay(n: Int): Long = 1_500L * n.coerceIn(1, 4)

    /**
     * Counts player errors per video. A video that keeps failing within a couple of minutes is given up on;
     * one that fails now and then is simply tried again where it was.
     */
    class Errors(private val windowMs: Long = ERROR_WINDOW_MS, private val limit: Int = MAX_ERRORS) {
        private val at = HashMap<String, ArrayList<Long>>()

        /** Notes an error of [key] at [now]. Returns how many there were in the window (this one included). */
        fun add(key: String, now: Long): Int {
            val l = at.getOrPut(key) { ArrayList() }
            l.removeAll { now - it > windowMs }
            l.add(now)
            return l.size
        }

        /** True once [add] reached the limit: stop trying this video. */
        fun gaveUp(count: Int) = count >= limit

        fun clear(key: String) { at.remove(key) }
    }
}
