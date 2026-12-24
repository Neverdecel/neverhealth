package nl.neverhealth.loop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class CatchingTest {
    @Test
    fun anErrorOfTheBandIsAResult() = runBlocking {
        assertTrue(catching { throw IOException("band") }.isFailure)
        assertEquals(3, catching { 3 }.getOrNull())
    }

    @Test
    fun aCancellationFromInsideTheSdkWhileTheJobRunsIsAnError() = runBlocking {
        assertTrue(catching { throw CancellationException("a flow inside the SDK") }.isFailure)
    }

    /** Before the fix, a stopped job went on with each day and counted each one as an error. */
    @Test
    fun aStoppedReadStopsAtOnceAndCountsNoErrors() = runBlocking {
        var days = 0
        var errors = 0
        val waiting = CompletableDeferred<Unit>()
        val read = launch {
            for (day in 1..10) {
                days++
                try {
                    waiting.complete(Unit)
                    awaitCancellation() // a call to the band when Android stops the job
                } catch (e: Exception) {
                    rethrowIfStopped(e)
                    errors++
                }
            }
        }
        waiting.await()
        read.cancelAndJoin()
        assertEquals(1, days)
        assertEquals(0, errors)
    }

    @Test
    fun aTimeoutGoesThroughCatching() = runBlocking {
        var after = false
        val result = withTimeoutOrNull(50) {
            catching { delay(10_000) }
            after = true
        }
        assertNull(result)
        assertFalse(after)
    }
}
