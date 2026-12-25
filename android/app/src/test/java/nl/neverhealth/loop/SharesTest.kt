package nl.neverhealth.loop

import org.junit.Assert.assertEquals
import org.junit.Test

/** The percents next to the parts of Sleep and the inputs of Readiness: the real share in the score, with the sum 100. */
class SharesTest {
    private val sleep = listOf("Duration" to 0.45, "Continuity" to 0.20, "Restoration" to 0.20, "Regularity" to 0.15, "Settle" to 0.20)

    private fun sleepOf(vararg missing: String) =
        sleepShares(sleep.map { (name, w) -> SleepPart(name, w, if (name in missing) null else 80.0, "") })

    private fun readinessOf(vararg used: String) =
        inputShares(Scores.READINESS_INPUTS.map { InputView(it.name, it.weight, 1.0, 0.0, 2.0, "", if (it.name in used) 0.0 else null) })

    @Test
    fun allPartsOfSleep() = assertEquals(listOf(37, 17, 17, 12, 17), sleepOf())

    @Test
    fun missingPartsOfSleep() {
        assertEquals(listOf(45, 20, 20, 15, null), sleepOf("Settle"))
        assertEquals(listOf(43, 19, 19, null, 19), sleepOf("Regularity"))
        assertEquals(listOf(53, 24, 23, null, null), sleepOf("Regularity", "Settle"))
    }

    @Test
    fun inputsOfReadiness() {
        assertEquals(listOf(50, 25, 15, 10), readinessOf("hrv", "rhr", "skin", "resp"))
        assertEquals(listOf(67, 33, null, null), readinessOf("hrv", "rhr")) // an early score
        assertEquals(listOf<Int?>(null, null, null, null), readinessOf()) // no score yet
    }

    /** Each combination: the sum is 100, and each percent is less than 1 from the real share. */
    @Test
    fun theSumIsAlways100() {
        for (weights in listOf(sleep.map { it.second }, Scores.READINESS_INPUTS.map { it.weight })) for (mask in 1 until (1 shl weights.size)) {
            val parts = weights.mapIndexed { i, w -> w to (mask shr i and 1 == 1) }
            val sum = parts.filter { it.second }.sumOf { it.first }
            val out = shares(parts)
            assertEquals("$parts", 100, out.sumOf { it ?: 0 })
            parts.zip(out).forEach { (p, share) -> if (p.second) assertEquals("$parts", 100 * p.first / sum, share!!.toDouble(), 0.9999) else assertEquals(null, share) }
        }
    }
}
