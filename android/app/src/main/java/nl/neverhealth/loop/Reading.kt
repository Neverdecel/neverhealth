package nl.neverhealth.loop

/**
 * The words under the scores (docs/scores.md, "Words on the screen"). A word tells what a value means, so
 * the user does not have to read the number as a grade. Only the phone shows them; the scores stay the same.
 */
object Reading {
    /** A word; [warn]: the screen shows it in amber. */
    data class Word(val text: String, val warn: Boolean = false)

    /** Sleep at or above this value is a good night. A reading aid, without a source. */
    const val SLEEP_GOOD = 85

    /** Readiness: 50 is the normal of the user. 70 and 30 are one spread (R = ±1) from it. */
    const val READY_ABOVE = 70
    const val READY_BELOW = 30

    /** Energy (method version 4): 5 bars of 20%. Plenty: 4 or 5 bars. Low: 1 bar or none ("consider going to bed"). */
    const val ENERGY_PLENTY = 61
    const val ENERGY_LOW = 20

    /** Load: PAL 1.7 and PAL 2.0, the lifestyle classes of FAO/WHO/UNU (2004), as 100 × (PAL − 1) × 24 / 33.6. */
    const val LOAD_ACTIVE = 50
    const val LOAD_HARD = 71

    /** The bars of the Energy battery: 0 to 5, each bar 20%. */
    fun bars(value: Int): Int = ((value.coerceIn(0, 100) + 19) / 20)

    val SLEEP_PARTS = listOf("Short night" to 0.45, "Restless night" to 0.20, "Light sleep" to 0.20, "Off schedule" to 0.15,
        "Slow to settle" to 0.20)

    /** "Good night", or the part of the method that lost the most points. */
    fun sleep(r: ScoreRow?): Word? {
        val s = r?.sleep ?: return null
        if (s >= SLEEP_GOOD) return Word("Good night")
        val parts = listOf(r.sleepDuration, r.sleepContinuity, r.sleepRestoration, r.sleepRegularity, r.sleepSettle)
        val lost = SLEEP_PARTS.zip(parts).mapNotNull { (p, v) -> v?.let { p.first to p.second * (100 - it) } }
        // maxByOrNull keeps the first part of a tie: the order of the method.
        return Word(lost.maxByOrNull { it.second }?.first ?: "Short night")
    }

    fun readiness(r: ScoreRow?): Word? {
        val v = r?.readiness ?: return null
        return when {
            v >= READY_ABOVE -> Word("Above normal")
            v <= READY_BELOW -> Word("Below normal", warn = true)
            else -> Word("Normal")
        }
    }

    /** Against the normal range of the Load (the arc). [today]: the day is not over yet. */
    fun load(r: ScoreRow?, today: Boolean): Word? {
        val v = r?.load ?: return null
        return when {
            v >= LOAD_HARD -> Word("Hard day")
            v >= LOAD_ACTIVE -> Word(if (today) "Active so far" else "Active day")
            else -> Word(if (today) "Light so far" else "Light day")
        }
    }

    fun energy(value: Int?): Word? = when {
        value == null -> null
        value >= ENERGY_PLENTY -> Word("Plenty")
        value <= ENERGY_LOW -> Word("Low", warn = true)
        else -> Word("Fair")
    }

    fun of(score: Score, r: ScoreRow?, today: Boolean): Word? = when (score) {
        Score.SLEEP -> sleep(r)
        Score.READINESS -> readiness(r)
        Score.LOAD -> load(r, today)
        Score.ENERGY -> energy(r?.energy)
    }
}
