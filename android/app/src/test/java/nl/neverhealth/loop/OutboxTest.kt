package nl.neverhealth.loop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.GZIPInputStream

class OutboxTest {
    @get:Rule
    val tmp = TemporaryFolder()

    // No encryption here: CryptoTest checks the sealed format.
    private fun outbox(dir: File = tmp.root) = Outbox(dir, Sealer(ByteArray(32)) { message, _ -> message }) { "2026-11-11T07:00:00Z" }

    @Test
    fun aDamagedIndexQueuesTheRecordsAgain() {
        val first = outbox()
        assertTrue(first.record("ble_sleep", "2026-11-11", "test", mapOf("v" to 1)))
        assertFalse(outbox().record("ble_sleep", "2026-11-11", "test", mapOf("v" to 1)))
        File(tmp.root, "index.json").writeText("{\"ble_sleep/2026-11-11\": {\"sha2")
        assertTrue(outbox().record("ble_sleep", "2026-11-11", "test", mapOf("v" to 1)))
        assertEquals(emptyList<String>(), tmp.root.walk().filter { it.name.endsWith(".tmp") }.map { it.name }.toList())
    }

    /** Without a storage, nothing waits, but a read still counts what changed. */
    @Test
    fun withoutAStorageNothingWaits() {
        val box = Outbox(tmp.root, null)
        assertTrue(box.record("ble_sleep", "2026-11-11", "test", mapOf("v" to 1)))
        assertFalse(Outbox(tmp.root, null).record("ble_sleep", "2026-11-11", "test", mapOf("v" to 1)))
        assertTrue(box.record("ble_sleep", "2026-11-11", "test", mapOf("v" to 2)))
        assertEquals(0, box.pending().size)
        assertFalse(box.uploads || box.uploaded("ble_sleep", "2026-11-11"))
    }

    @Test
    fun aNewerVersionDuringTheUploadStays() {
        val box = outbox()
        box.record("ble_hr247", "2026-11-11", "test", mapOf("v" to 1))
        val (_, file) = box.pending().single()
        val uploaded = box.sealed(file)!!
        // The upload runs; meanwhile a read queues a newer version of the same record.
        box.record("ble_hr247", "2026-11-11", "test", mapOf("v" to 2), based = true)
        box.done(file, uploaded)
        val left = box.sealed(box.pending().single().second)!!
        val plain = GZIPInputStream(left.copyOfRange(Sealer.MAGIC.size, left.size).inputStream()).readBytes()
        assertTrue(String(plain).contains("\"v\":2"))
        box.done(file, left)
        assertEquals(0, box.pending().size)
    }

    @Test
    fun bandDataGoesFirst() {
        val box = outbox()
        box.record("_phone_log", "2026-11-11", "test", mapOf("v" to 1))
        box.record("_phone_scores", "2026-11-11", "test", mapOf("v" to 1))
        box.record("ble_sleep", "2026-11-11", "test", mapOf("v" to 1))
        box.record("ble_activity_samples", "2026-11-11", "test", mapOf("v" to 1))
        assertEquals(
            listOf(
                "raw/ble_activity_samples/2026-11-11.json.nh", "raw/ble_sleep/2026-11-11.json.nh",
                "raw/_phone_log/2026-11-11.json.nh", "raw/_phone_scores/2026-11-11.json.nh",
            ),
            box.pending().map { it.first },
        )
    }
}
