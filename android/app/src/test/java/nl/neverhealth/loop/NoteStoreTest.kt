package nl.neverhealth.loop

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.util.zip.GZIPInputStream

/** The notes about the unusual periods: the files, the objects for the bucket and the rules of the laptop. Invented texts. */
class NoteStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val from = LocalDate.of(2026, 10, 3)
    private val to = LocalDate.of(2026, 10, 5)
    private val at = Instant.parse("2026-11-10T09:15:30.123Z")
    private val log = mutableListOf<String>()
    private val dir by lazy { File(tmp.root, "notes") }
    private fun store(disk: Disk = Disk()) = NoteStore(dir, disk, log::add)
    private fun outbox() = Outbox(File(tmp.root, "outbox"), Sealer(ByteArray(32)) { m, _ -> m }) { "2026-11-10T10:00:00Z" }

    /** test_periods.py has the same file. */
    @Test
    fun sharedCases() {
        val file = JsonParser.parseString(File(System.getProperty("nh.scoreCases"), "../notes/cases.json").readText()).asJsonObject
        val records = (file["hostile"].asJsonArray.toList() + file["records"].asJsonArray.toList())
            .mapNotNull { runCatching { Records.gson.fromJson(it, NoteRecord::class.java) }.getOrNull() }
        val expected = file["notes"].asJsonArray.map { it.asJsonObject }.map { n ->
            PhoneNote(n["id"].asString, LocalDate.parse(n["from"].asString), LocalDate.parse(n["to"].asString), n["text"].asString, n["tags"].asJsonArray.map { it.asString })
        }
        assertEquals(expected, Notes.present(records))
        assertEquals(expected, Notes.present(records.reversed()))
    }

    @Test
    fun aNoteChangesAndGoesAway() {
        val s = store()
        s.save(from, to, "  A cold\nand a fever ", listOf("ziek"), at)
        val first = s.all().single()
        assertEquals(PhoneNote(first.id, from, to, "A cold and a fever", listOf("ziek")), first)
        // The period became longer, and the clock went back: the new text still wins, on the same note.
        s.save(from.plusDays(1), to.plusDays(1), "Flu", emptyList(), at.minusSeconds(3600))
        assertEquals(listOf(PhoneNote(first.id, from, to.plusDays(1), "Flu", emptyList())), s.all())
        s.save(from, to, " ", emptyList(), at.plusSeconds(60))
        assertEquals(emptyList<PhoneNote>(), s.all())
        assertEquals("each change stays", 3, dir.list()!!.size)
        // Nothing to store.
        s.save(from, to, "", emptyList(), at.plusSeconds(90))
        assertEquals(3, dir.list()!!.size)
        assertFalse(log.any { "cold" in it || "Flu" in it })
    }

    /** Two periods became one: the note of the period replaces the two notes. */
    @Test
    fun twoNotesBecomeOne() {
        val s = store()
        s.save(from, from, "One", emptyList(), at)
        s.save(to, to, "Two", emptyList(), at)
        assertEquals(listOf("One", "Two"), s.all().map { it.text })
        s.save(from, to, "One Two", listOf("laat"), at)
        val n = s.all().single()
        assertEquals(listOf(from, to, "One Two"), listOf(n.from, n.to, n.text))
        // A note of a different period stays.
        s.save(to.plusDays(9), to.plusDays(9), "Three", emptyList(), at)
        assertEquals(listOf("One Two", "Three"), s.all().map { it.text })
    }

    /** Each change is one object, with the names that the laptop reads. A second call queues nothing. */
    @Test
    fun theObjectsForTheLaptop() {
        val s = store()
        s.save(from, to, "A cold", listOf("ziek"), at)
        s.save(from, to, "", emptyList(), at.plusSeconds(5))
        val outbox = outbox()
        s.queue(outbox)
        val pending = outbox.pending()
        assertEquals(listOf("raw/_phone_notes/2026-11-10T09-15-30.123Z.json.nh", "raw/_phone_notes/2026-11-10T09-15-35.123Z.json.nh"), pending.map { it.first })
        val data = pending.map { (_, file) ->
            val sealed = outbox.sealed(file)!!
            val text = GZIPInputStream(sealed.copyOfRange(Sealer.MAGIC.size, sealed.size).inputStream()).bufferedReader().readText()
            JsonParser.parseString(text).asJsonObject["data"].asJsonObject
        }
        val id = data[0]["id"].asString
        assertEquals(JsonParser.parseString("""{"id":"$id","from":"2026-10-03","to":"2026-10-05","text":"A cold","tags":["ziek"],"written":"2026-11-10T09:15:30.123Z"}"""), data[0])
        assertEquals(JsonParser.parseString("""{"id":"$id","from":"2026-10-03","to":"2026-10-05","text":"","tags":[],"written":"2026-11-10T09:15:35.123Z"}"""), data[1])
        pending.forEach { it.second.delete() }
        s.queue(outbox())
        assertEquals(emptyList<Any>(), outbox().pending())
    }

    @Test
    fun aFailedWriteKeepsTheOldNote() {
        store().save(from, to, "Old", emptyList(), at)
        val full = object : Disk() { override fun sync(out: java.io.FileOutputStream) = throw IOException("full") }
        assertThrows(IOException::class.java) { store(full).save(from, to, "New", emptyList(), at.plusSeconds(9)) }
        assertEquals(listOf("Old"), store().all().map { it.text })
        // A damaged file does not take the others away, and stays.
        File(dir, "2026-11-09T00-00-00Z.json").writeText("{")
        assertEquals(listOf("Old"), store().all().map { it.text })
        assertEquals(2, dir.list()!!.size)
    }

    /** Too little memory is not "no notes": an error, and nothing changes. */
    @Test
    fun tooLittleMemoryIsAnError() {
        val disk = NoMemoryTest.Poor()
        val s = store(disk)
        s.save(from, to, "Old", emptyList(), at)
        disk.poor = { true }
        assertThrows(NoMemory::class.java) { s.all() }
        assertThrows(NoMemory::class.java) { s.save(from, to, "New", emptyList(), at.plusSeconds(9)) }
        disk.poor = { false }
        assertEquals(listOf("Old"), s.all().map { it.text })
        assertTrue(dir.list()!!.size == 1)
    }
}
