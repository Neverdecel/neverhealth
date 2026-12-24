package nl.neverhealth.loop

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncSummaryTest {
    @Test
    fun aReadCountsOnlyWhenDataCameIn() {
        assertTrue(SyncSummary(queued = 5, unchanged = 9).read)
        assertTrue(SyncSummary().read) // nothing on the band to give, and no errors
        assertTrue(SyncSummary(queued = 1, errors = 3).read) // part of the types failed
        assertFalse(SyncSummary(errors = 15).read) // the connection dropped: every type failed
    }
}

class ReadableFailureTest {
    @Test
    fun theLogTextsHaveAnEnglishVersion() {
        for (e in listOf(LoopUnreachable(), LoopLost(), LoopUnpaired())) {
            val text = readableFailure(e.message!!)
            org.junit.Assert.assertNotEquals(e.message, text)
            assertTrue(text.startsWith("the "))
        }
        assertTrue(readableFailure("geen gegevens gelezen, 15 fouten") == "no data came from the Loop")
        // An other text (of the SDK or Android, maybe Dutch) never shows on the English screen.
        org.junit.Assert.assertEquals("an unexpected error", readableFailure("Kan index.json niet schrijven"))
    }
}
