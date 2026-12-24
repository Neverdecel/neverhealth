package nl.neverhealth.loop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the Today screen shows of the live connection (Live.kt). */
class LiveTest {
    private val raw = LiveRaw(LivePhase.LIVE, hr = 72, hrAtMs = 100_000, skinC = 31.4, skinAtMs = 100_000)

    @Test
    fun liveValuesShowWhileTheyAreFresh() {
        assertEquals(LiveNow(LivePhase.LIVE, 72, 31.4, fresh = true), LiveNow.of(raw, 104_000))
        // After 5 s without a heart rate, no heart rate. The skin temperature stays 15 s.
        assertEquals(LiveNow(LivePhase.LIVE, null, 31.4, fresh = true), LiveNow.of(raw, 106_000))
        assertEquals(LiveNow(LivePhase.LIVE, null, null, fresh = true), LiveNow.of(raw, 116_000))
    }

    @Test
    fun aPausedOrConnectingStreamKeepsTheLastValuesInGrey() {
        for (phase in listOf(LivePhase.PAUSED, LivePhase.CONNECTING)) {
            val now = LiveNow.of(raw.copy(phase = phase), 500_000)!!
            assertEquals(72, now.hr)
            assertEquals(31.4, now.skinC!!, 1e-9)
            assertFalse(now.fresh)
        }
    }

    @Test
    fun awayShowsNoValuesAndOffShowsNoCard() {
        val away = LiveNow.of(raw.copy(phase = LivePhase.AWAY), 100_000)!!
        assertNull(away.hr)
        assertNull(away.skinC)
        assertNull(LiveNow.of(raw.copy(phase = LivePhase.OFF), 100_000))
        assertTrue(LiveNow.of(LiveRaw(LivePhase.CONNECTING), 0)!!.hr == null)
    }
}
