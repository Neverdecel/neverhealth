package nl.neverhealth.loop

/**
 * The live heart rate and skin temperature of the band while the app is open (docs/phone-app.md, "Live data"),
 * without Android and without the Polar SDK, so the unit tests and the screen images run on the laptop.
 * [LiveBand] feeds a [LiveRaw]; the screen shows a [LiveNow].
 */

/** What the live connection does. */
enum class LivePhase {
    /** Not started: the app is not in front, or no Bluetooth. */
    OFF,
    CONNECTING,
    LIVE,
    /** A read of the band or a training holds the connection (the live stream stops). */
    PAUSED,
    /** The band did not answer within a minute. The app tries again. */
    AWAY,
}

/** The newest values with the monotonic time (ms) at which they came. */
data class LiveRaw(
    val phase: LivePhase = LivePhase.OFF,
    val hr: Int? = null,
    val hrAtMs: Long = Long.MIN_VALUE,
    val skinC: Double? = null,
    val skinAtMs: Long = Long.MIN_VALUE,
)

/** What the Today screen shows. [fresh]: the values are current; else the screen shows them in grey. */
data class LiveNow(val phase: LivePhase, val hr: Int?, val skinC: Double?, val fresh: Boolean) {
    companion object {
        const val HR_FRESH_MS = 5_000L
        const val SKIN_FRESH_MS = 15_000L

        /**
         * Null when the live connection is off. While live, a value older than its limit is not shown. While
         * paused or connecting, the last values stay, in grey. Away: no values.
         */
        fun of(raw: LiveRaw, nowMs: Long): LiveNow? = when (raw.phase) {
            LivePhase.OFF -> null
            LivePhase.AWAY -> LiveNow(LivePhase.AWAY, null, null, fresh = false)
            LivePhase.LIVE -> LiveNow(
                LivePhase.LIVE,
                raw.hr?.takeIf { nowMs - raw.hrAtMs <= HR_FRESH_MS },
                raw.skinC?.takeIf { nowMs - raw.skinAtMs <= SKIN_FRESH_MS },
                fresh = true,
            )
            LivePhase.PAUSED, LivePhase.CONNECTING -> LiveNow(raw.phase, raw.hr, raw.skinC, fresh = false)
        }
    }
}
