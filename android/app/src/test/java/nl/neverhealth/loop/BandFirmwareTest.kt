package nl.neverhealth.loop

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.time.LocalDate
import java.time.LocalDateTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class BandFirmwareTest {
    private val log = mutableListOf<String>()
    private val started = LocalDateTime.of(2026, 11, 10, 8, 0)

    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    /** A synthetic `PbDeviceInfo`: version 1.2.300, and the model name "TESTDEV1" as a text that must not reach the log. */
    private val file = bytes(0x1A, 7, 0x08, 1, 0x10, 2, 0x18, 0xAC, 0x02) + bytes(0x3A, 8) + "TESTDEV1".toByteArray()

    private fun read(maxMs: Long = 5_000, get: suspend () -> ByteArray) = runBlocking { BandFirmware.read(log::add, maxMs, get) }

    @Test
    fun aNormalVersion() {
        assertEquals("1.2.300", read { file }?.version)
        assertEquals(emptyList<String>(), log)
        // Zero is a value, not a missing number.
        assertEquals("1.0.0", BandFirmware.version(bytes(0x1A, 6, 0x08, 1, 0x10, 0, 0x18, 0)))
    }

    @Test
    fun anEmptyVersion() {
        assertNull(read { ByteArray(0) })
        assertNull(read { bytes(0x1A, 0) }) // a version without numbers
        assertNull(read { bytes(0x1A, 4, 0x08, 1, 0x10, 2) }) // no patch
        assertEquals(List(3) { "Firmwareversie van de Loop niet gelezen: geen versie in het bestand" }, log)
    }

    /** A failure, a file that is cut off, a lost connection: null and a line, without the text of the error. */
    @Test
    fun aFailureNeverThrows() {
        class BleDisconnected(text: String) : Exception(text)
        assertNull(read { throw IOException("TESTDEV1") })
        assertNull(read { throw Throwable("TESTDEV1") }) // the SDK also throws these
        assertNull(read { file.copyOf(12) })
        // The connection drops while the call waits on a thread of the SDK.
        val lost = CompletableDeferred<ByteArray>()
        assertNull(read {
            withContext(Dispatchers.IO) {
                launch { lost.completeExceptionally(BleDisconnected("TESTDEV1")) }
                lost.await()
            }
        })
        assertEquals(4, log.size)
        assertTrue(log.last(), log.last().endsWith("BleDisconnected"))
        assertFalse(log.any { "TESTDEV1" in it })
    }

    /** The band does not answer. `getFile` of the SDK wraps each error, also a cancellation, in a normal Exception. */
    private suspend fun noAnswer(): ByteArray = try {
        awaitCancellation()
    } catch (e: Throwable) {
        throw Exception(e)
    }

    @Test
    fun aBandThatDoesNotAnswerStopsAtTheLimit() {
        assertNull(read(maxMs = 50) { noAnswer() })
        assertEquals(listOf("Firmwareversie van de Loop niet gelezen: duurde te lang"), log)
    }

    /** Android stops the job in this file: the complete read before it still counts. */
    @Test
    fun aStopOfTheJobDoesNotTakeTheReadAway() {
        var after = false
        runBlocking {
            val asked = CompletableDeferred<Unit>()
            val job = launch {
                BandFirmware.read(log::add) { asked.complete(Unit); noAnswer() }
                after = true
            }
            asked.await()
            job.cancel()
            job.join()
        }
        assertTrue(after)
        assertEquals(1, log.size)
        assertFalse(log.single(), "duurde te lang" in log.single())
    }

    @Test
    fun aFailureKeepsTheLastVersionAndTheReadPlan() {
        val status = Status(RuntimeEnvironment.getApplication())
        assertNull(status.bandFirmware)
        val old = BandFirmware("1.2.3", started.minusDays(4))
        status.bandFirmware = old
        val summary = SyncSummary(queued = 3, firmware = read { throw IOException() })
        summary.firmware?.let { status.bandFirmware = it }
        assertEquals(old, status.bandFirmware)
        assertTrue(summary.complete)
        status.readDone(summary, started, LocalDate.of(2026, 11, 10))
        assertEquals(started, status.lastCompleteRead)
    }

    @Test
    fun theScreenAndThePhoneStateShowTheDate() {
        val firmware = BandFirmware("1.2.3", started)
        assertEquals("Firmware 1.2.3 · read 10 Nov", firmware.line())
        assertEquals(mapOf("version" to "1.2.3", "read_at" to "2026-11-10T08:00"), firmware.state())
    }
}
