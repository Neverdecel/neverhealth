package nl.neverhealth.loop

import android.content.Context
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * One change of a note, as in the files and in the bucket. [id]: the note; each change of it has the same id, and the last
 * [written] one counts. Without text and tags: the user removed the note. Gson can leave each field null.
 */
data class NoteRecord(
    val id: String? = null,
    val from: String? = null,
    val to: String? = null,
    val text: String? = null,
    val tags: List<String?>? = null,
    val written: String? = null,
)

/** A note about the days [from] to [to]. [tags]: the names of the laptop ([NoteTag]), or other ones. */
data class PhoneNote(val id: String, val from: LocalDate, val to: LocalDate, val text: String, val tags: List<String>) {
    fun covers(start: LocalDate, end: LocalDate) = from <= end && start <= to
}

/** The causes that the user can tap. [tag]: the tag of the laptop (review.py), so that an analysis finds both. */
enum class NoteTag(val tag: String, val label: String) {
    ILL("ziek", "Ill"),
    ALCOHOL("alcohol", "Alcohol"),
    LATE("laat", "Late or short night"),
    STRESS("stress", "Stress"),
    TRAINING("training", "Hard training"),
    TRAVEL("reizen", "Travel or other bed"),
    FOOD("eten", "Late meal"),
    ;

    companion object {
        fun label(tag: String) = entries.firstOrNull { it.tag == tag }?.label ?: "#$tag"
    }
}

/** The rules of the notes, without Android: notes.py has the same ones. Both run tests/fixtures/notes/cases.json. */
object Notes {
    const val MAX_TEXT = 500
    private const val MAX_DAYS = 366
    private val DATE = Regex("""(19|20)\d\d-\d\d-\d\d""")
    private val TAG = Regex("""[\p{L}\p{N}_-]{1,40}""")

    fun clean(text: String) = text.split(Regex("""\s+""")).filter { it.isNotEmpty() }.joinToString(" ").take(MAX_TEXT)

    /** The change as a note with its time, or null when the app cannot write such a record. */
    private fun read(r: NoteRecord): Pair<Instant, PhoneNote>? = runCatching {
        require(listOf(r.from!!, r.to!!).all(DATE::matches) && r.id!!.isNotEmpty())
        val from = LocalDate.parse(r.from)
        val to = LocalDate.parse(r.to)
        require(ChronoUnit.DAYS.between(from, to) in 0 until MAX_DAYS)
        val tags = r.tags.orEmpty().map { it!! }
        require(tags.all(TAG::matches))
        Instant.parse(r.written) to PhoneNote(r.id!!, from, to, clean(r.text.orEmpty()), tags.distinct())
    }.getOrNull()

    /** The present notes, oldest first: of each note the last written change, and not the removed ones. */
    fun present(records: List<NoteRecord>): List<PhoneNote> = records.mapNotNull(::read).groupBy { it.second.id }.values
        .map { of -> of.maxBy { it.first }.second }.filter { it.text.isNotEmpty() || it.tags.isNotEmpty() }
        .sortedWith(compareBy({ it.from }, { it.to }, { it.text }))

    fun lastWritten(records: List<NoteRecord>): Instant? = records.mapNotNull { read(it)?.first }.maxOrNull()
}

/**
 * The notes about the unusual periods: one file for each change, never replaced, as [BodyStore]. A copy of each change goes
 * to the bucket as its own object, and the laptop reads it (docs/scores.md, "Unusual periods"). The log never holds a text.
 */
class NoteStore(private val dir: File, private val disk: Disk = Disk(), private val log: (String) -> Unit = {}) {
    private fun files() = dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty().sortedBy { it.name }

    /** Without a damaged file; that one stays where it is. Too little memory or a disk error is a [NotRead]. */
    private fun records(): List<NoteRecord> = files().mapNotNull { f ->
        readOrDamaged { Records.gson.fromJson(disk.read(f).use { String(it.readBytes()) }, NoteRecord::class.java)!! }
            .onFailure { log("Notities: een bestand is onleesbaar en telt niet mee. Het blijft staan") }.getOrNull()
    }

    fun all(): List<PhoneNote> = Notes.present(records())

    /**
     * Give the period from [from] to [to] this note, in place of its present notes. Two of them are there when two periods
     * became one: then the first one gets the text, and the other ones go away. Without text and tags, the period has
     * no note any more. The note keeps the days that it had. An error is an exception. Then the period still has a note:
     * the new text goes on the disk before an old one goes away.
     */
    @Synchronized
    fun save(from: LocalDate, to: LocalDate, text: String, tags: List<String>, now: Instant = Instant.now()) {
        val records = records()
        val old = Notes.present(records).filter { it.covers(from, to) }
        val clean = Notes.clean(text)
        if (old.isEmpty() && clean.isEmpty() && tags.isEmpty()) return
        // Always the last written one, also when a clock was wrong.
        var at = maxOf(now.truncatedTo(ChronoUnit.MILLIS), Notes.lastWritten(records)?.plusMillis(1) ?: Instant.MIN)
        fun add(r: NoteRecord) {
            val written = "$at"
            at = at.plusMillis(1)
            dir.mkdirs()
            disk.replace(File(dir, Records.safeKey(written) + ".json")) { it.write(Records.gson.toJson(r.copy(written = written)).toByteArray()) }
        }
        add(NoteRecord(old.firstOrNull()?.id ?: UUID.randomUUID().toString(), "${(old.map { it.from } + from).min()}", "${(old.map { it.to } + to).max()}",
            clean, tags.distinct()))
        for (n in old.drop(1)) add(NoteRecord(n.id, "${n.from}", "${n.to}", "", emptyList()))
        runCatching { disk.syncDir(dir) }
        log("Notitie gewijzigd in de app") // never the text
    }

    /** Queue each change for the bucket. The outbox skips what it already has. See [BodyStore.queue]. */
    fun queue(outbox: Outbox) = records().filter { it.written != null }.forEach { outbox.record(KIND, it.written!!, SOURCE, it) }

    companion object {
        const val KIND = "_phone_notes"
        private const val SOURCE = "neverhealth-app"

        /** [App] calls this at each start: a change that did not get to the outbox goes there now. */
        fun queueAtStart(ctx: Context) {
            val store = of(ctx)
            if (store.files().isEmpty()) return
            store.queue(SharedOutbox.get(ctx, Config.load(ctx) ?: return))
        }

        fun of(ctx: Context) = NoteStore(File(ctx.filesDir, "notes"), log = Status(ctx)::log)
    }
}
