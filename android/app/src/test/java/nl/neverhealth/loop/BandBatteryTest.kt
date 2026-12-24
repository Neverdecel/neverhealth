package nl.neverhealth.loop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalTime

class BandBatteryTest {
    /** The values at which the app warns, for a sequence of reads. */
    private fun warnings(vararg reads: Int): List<Int> {
        var warned: Int? = null
        return reads.filter {
            val level = BandBattery.level(it, warned)
            BandBattery.warn(level, warned).also { warned = level }
        }
    }

    @Test
    fun oneWarningAtEachLevel() {
        assertEquals(listOf(20, 10), warnings(27, 21, 20, 15, 11, 10, 5, 4))
        // The first read is already very low: one warning, not two.
        assertEquals(listOf(4), warnings(4, 4, 3))
    }

    @Test
    fun aSmallRiseGivesNoSecondWarning() {
        assertEquals(listOf(20, 10), warnings(20, 21, 20, 10, 11, 10))
    }

    @Test
    fun aChargeStartsAgain() {
        assertEquals(listOf(10, 20), warnings(10, 100, 20))
        // A short charge: only the lower level warns again.
        assertEquals(listOf(5, 10), warnings(5, 18, 10))
    }

    @Test
    fun noWarningAtNight() {
        assertTrue(BandBattery.quiet(LocalTime.of(2, 0)))
        assertTrue(BandBattery.quiet(LocalTime.of(22, 0)))
        assertFalse(BandBattery.quiet(LocalTime.of(8, 0)))
        assertFalse(BandBattery.quiet(LocalTime.of(21, 59)))
    }
}
