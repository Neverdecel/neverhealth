package nl.neverhealth.loop

import java.time.LocalTime

/**
 * When the app warns about the battery of the band (docs/phone-app.md, "The battery of the band"). Pure
 * functions, so the unit tests run them on the laptop.
 */
object BandBattery {
    const val LOW = 20
    const val VERY_LOW = 10

    /** A warning level ends only this far above its limit. Thus a value that moves by 1% gives no second warning. */
    const val MARGIN = 5

    private val DAY_START = LocalTime.of(8, 0)
    private val DAY_END = LocalTime.of(22, 0)

    /** The warning level for [percent]: [LOW], [VERY_LOW] or null. [warned]: the level of the last warning. */
    fun level(percent: Int, warned: Int?): Int? = when {
        percent <= VERY_LOW || (warned == VERY_LOW && percent < VERY_LOW + MARGIN) -> VERY_LOW
        percent <= LOW || (warned != null && percent < LOW + MARGIN) -> LOW
        else -> null
    }

    /** A new warning is necessary: the battery reached a lower level than the last warning. */
    fun warn(level: Int?, warned: Int?): Boolean = level != null && (warned == null || level < warned)

    /** The app reads the band also at night. A warning waits for the first read of the day. */
    fun quiet(time: LocalTime): Boolean = time < DAY_START || time >= DAY_END
}
