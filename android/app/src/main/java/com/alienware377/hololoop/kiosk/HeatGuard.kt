package com.alienware377.hololoop.kiosk

/**
 * Keeps the phone from getting hot while it runs the Go for hours: it watches the battery
 * temperature and Android's thermal status and moves between four levels, each asking for a bit more.
 *
 *   normal    nothing held back
 *   warm      downloads, syncing and thumbnails wait
 *   hot       also: the Go is drawn at the lowest rate and the heavy optional drawing is lightened
 *   critical  also: the video is paused until it has cooled
 *
 * Going up needs the reading to stay up for a while and be seen more than once, going down needs the
 * phone to be clearly cooler than where it went up (a gap of 1 to 1.5 degrees) for a minute, one level
 * at a time, so it does not flap around a threshold. Time comes in as a parameter, nothing here reads a clock.
 */
class HeatGuard {
    enum class Level { NORMAL, WARM, HOT, CRITICAL }

    /** Off: the level stays normal (the temperature is still tracked for the display). */
    var enabled = true
        set(v) { if (field != v) { field = v; reset(lastAt) } }

    var level = Level.NORMAL
        private set

    /** Latest battery temperature in tenths of a degree, null when unknown. */
    var tempC10: Int? = null
        private set
    /** Latest Android thermal status (0 none, 1 light, 2 moderate, 3 severe ...), null when unknown. */
    var status: Int? = null
        private set

    private var lastAt = 0L
    private var lastSampleAt = -(1L shl 50)
    private var since = 0L                  // when the current level began

    // going up: the streak of samples above the current level
    private var upSince = -1L
    private var upMin = Level.NORMAL
    private var upSamples = 0

    // going down: since when the phone has been cool enough to leave this level
    private var downSince = -1L
    private var statusStuckSince = -1L
    private var ignoredStatus = -1          // a status written off as stuck: it counts again only if it goes higher

    /** The held-back work (downloads, syncing, thumbnails). */
    val holdsWork get() = level >= Level.WARM
    /** The Go is drawn at the lowest rate and the heavy optional drawing is lightened. */
    val cooling get() = level >= Level.HOT
    /** The video waits. */
    val pausesVideo get() = level == Level.CRITICAL

    /**
     * A new reading. Two readings at least [MIN_SAMPLE_GAP_MS] apart make two samples, so the same
     * value read twice in a second is one. Returns true when the level changed.
     */
    fun feed(now: Long, tempC10: Int?, status: Int?): Boolean {
        this.tempC10 = tempC10; this.status = status
        val fresh = now - lastSampleAt >= MIN_SAMPLE_GAP_MS
        if (fresh) lastSampleAt = now
        return evaluate(now, fresh)
    }

    /** Time passes with no new reading (the last one stands). Returns true when the level changed. */
    fun tick(now: Long): Boolean = evaluate(now, false)

    private fun reset(now: Long) {
        level = Level.NORMAL; since = now; ignoredStatus = -1
        upSince = -1; upSamples = 0; downSince = -1; statusStuckSince = -1
    }

    private fun evaluate(now: Long, sample: Boolean): Boolean {
        lastAt = now
        if (!enabled) { val was = level; if (level != Level.NORMAL) reset(now); return was != level }
        val before = level
        if ((status ?: 0) <= 0) ignoredStatus = -1
        val st = status?.takeIf { it > ignoredStatus }
        val raw = raw(tempC10, st)
        if (raw > level) {
            downSince = -1; statusStuckSince = -1
            if (upSince < 0) { upSince = now; upMin = raw; upSamples = 0 } else if (raw < upMin) upMin = raw
            if (sample) upSamples++
            if (upSamples >= 2 && now - upSince >= CONFIRM_UP_MS) {
                level = upMin; since = now; upSince = -1; upSamples = 0
            }
        } else {
            upSince = -1; upSamples = 0
            if (level != Level.NORMAL) stepDown(now, st)
        }
        return level != before
    }

    private fun stepDown(now: Long, st: Int?) {
        val tempOk = tempC10?.let { it <= exitTenths(level) } ?: true
        val statusIsOk = st?.let { it <= exitStatus(level) } ?: true
        if (!tempOk) { downSince = -1; statusStuckSince = -1; return }
        // a status that stays up while the battery is long cool is not held against the phone forever
        if (!statusIsOk) {
            if (statusStuckSince < 0) statusStuckSince = now
        } else statusStuckSince = -1
        val statusOk = statusIsOk || (statusStuckSince >= 0 && now - statusStuckSince >= STATUS_STUCK_MS)
        if (!statusOk) { downSince = -1; return }
        if (!statusIsOk) ignoredStatus = st ?: ignoredStatus
        if (downSince < 0) downSince = now
        if (now - downSince >= DOWN_HOLD_MS && now - since >= MIN_DWELL_MS) {
            level = Level.values()[level.ordinal - 1]
            since = now; downSince = -1; statusStuckSince = -1
        }
    }

    companion object {
        /** Battery temperature (tenths of a degree) that asks for warm, hot and critical. */
        const val WARM_AT = 345
        const val HOT_AT = 355
        const val CRITICAL_AT = 375
        /** The phone has to be at or below this to leave warm, hot, critical. */
        const val WARM_EXIT = 330
        const val HOT_EXIT = 345
        const val CRITICAL_EXIT = 360

        const val CONFIRM_UP_MS = 20_000L
        const val DOWN_HOLD_MS = 60_000L
        const val MIN_DWELL_MS = 60_000L
        const val MIN_SAMPLE_GAP_MS = 5_000L
        const val STATUS_STUCK_MS = 300_000L

        /** The level a single reading asks for. Thermal status: 1 light, 2 moderate, 3 and up severe. */
        fun raw(tempC10: Int?, status: Int?): Level {
            val byTemp = when {
                tempC10 == null -> Level.NORMAL
                tempC10 >= CRITICAL_AT -> Level.CRITICAL
                tempC10 >= HOT_AT -> Level.HOT
                tempC10 >= WARM_AT -> Level.WARM
                else -> Level.NORMAL
            }
            val byStatus = when {
                status == null -> Level.NORMAL
                status >= 3 -> Level.CRITICAL
                status == 2 -> Level.HOT
                status == 1 -> Level.WARM
                else -> Level.NORMAL
            }
            return if (byTemp > byStatus) byTemp else byStatus
        }

        private fun exitTenths(l: Level) = when (l) { Level.CRITICAL -> CRITICAL_EXIT; Level.HOT -> HOT_EXIT; else -> WARM_EXIT }
        /** The highest status that lets the phone leave [l] (it has to be under the level's own). */
        private fun exitStatus(l: Level) = when (l) { Level.CRITICAL -> 2; Level.HOT -> 1; else -> 0 }

        /** "35 C" (a whole degree, rounded), or null when unknown. */
        fun degrees(tempC10: Int?): String? = tempC10?.let { "${(it + 5) / 10} C" }

        /** The short line shown on the phone and in the Go menu; null while all is fine. */
        fun line(level: Level, tempC10: Int?, short: Boolean = false): String? {
            val t = degrees(tempC10)?.let { " ($it)" } ?: ""
            return when (level) {
                Level.NORMAL -> null
                Level.WARM -> "Phone warm$t: downloads paused"
                Level.HOT -> if (short) "Phone hot$t: Go slowed down" else "Phone hot$t: downloads paused, Go slowed down"
                Level.CRITICAL -> "Phone too hot$t: paused until it cools"
            }
        }
    }
}
