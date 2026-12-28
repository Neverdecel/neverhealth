package nl.neverhealth.loop

import com.google.gson.JsonParser
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.LocalDate
import java.util.zip.GZIPInputStream

/** The file that the user chose, outside the app. */
interface BackupPlace {
    /** Replaces the content of the file. */
    fun write(): OutputStream
    fun read(): InputStream
}

class NoSpace : IOException("te weinig vrije ruimte op de telefoon")

/** A good backup: its size, and the records in it that the cleanup of the band asks for ([BackupProof.id]). */
class Saved(val size: Long, val records: Set<String>)

/** What an import did. [added]: records and rows that were not here. [first], [last]: the days in the file. */
data class Imported(val added: Int, val damaged: Int, val first: LocalDate?, val last: LocalDate?)

/**
 * Makes the backup file and takes one in (docs/phone-app.md, "The backup file"). It holds all that only this phone has: the
 * band records with the archive, the body values, the notes and the score rows. Never a setting, a key or a log.
 */
class Backup(
    private val local: LocalStore,
    private val scores: ScoreStore,
    private val body: File,
    private val notes: File,
    /** For the file of this phone before it goes to the [BackupPlace], and for a file that comes in. */
    private val work: File,
    private val crypto: BackupCrypto,
    private val disk: Disk = Disk(),
    private val log: (String) -> Unit = {},
    /** The wait before the app reads the file at the [BackupPlace] again. */
    private val pauseMs: Long = 5_000,
) {
    // ── Make ────────────────────────────────────────────────────────────────

    /**
     * Make a new file, open it again, copy it to [place], and compare what [place] gives back. The present file at [place]
     * goes away only when the new one is complete and correct on this phone. [step] comes before each part of
     * the work, with the progress from 0 to 1: an exception from it stops the work.
     */
    @Synchronized
    fun save(key: BackupKey, place: BackupPlace, app: String, now: Instant = Instant.now(), step: (Float) -> Unit = {}): Saved {
        val file = fresh("out.tmp")
        val records = mutableSetOf<String>()
        try {
            val made = file.outputStream().buffered(BUFFER).use { write(it, key, app, now, records) { p -> step(p * 0.6f) } }
            val read = file.inputStream().buffered(BUFFER).use { s -> BackupFile.Reader(s, crypto) { _, _, _ -> key }.entries { _, _ -> step(0.65f) } }
            if (made != read) throw IOException("de back-up is niet compleet")
            file.inputStream().use { from -> place.write().use { copy(from, it, file.length()) { p -> step(0.7f + p * 0.2f) } } }
            step(0.9f)
            // A place on the internet can need a moment before it gives the new content.
            repeat(READS) { n ->
                step(0.9f)
                val error = try {
                    place.read().buffered(BUFFER).use { back -> file.inputStream().buffered(BUFFER).use { if (same(it, back)) return Saved(file.length(), records) } }
                    IOException("het bestand op de gekozen plek is anders dan de back-up")
                } catch (e: IOException) {
                    e
                }
                if (n == READS - 1) throw error
                Thread.sleep(pauseMs)
            }
            error("not reached")
        } finally {
            file.delete()
        }
    }

    private fun fresh(name: String) = File(work, name).also {
        work.mkdirs()
        it.delete() // of a stop
    }

    private fun write(out: OutputStream, key: BackupKey, app: String, now: Instant, records: MutableSet<String>, step: (Float) -> Unit): Int {
        val w = BackupFile.Writer(out, key, crypto)
        w.entry(BackupFile.INFO, Sealer.gzip(Records.gson.toJson(mapOf("format" to FORMAT, "made" to "$now", "app" to app)).toByteArray()))
        // The days first, then the archive: a record that moves meanwhile is in the second list.
        val days = local.kinds().flatMap { kind -> local.keys(kind).map { kind to it } }.sortedWith(compareBy({ it.first != "ble_sleep" }, { it.first }, { it.second }))
        fun record(kind: String, key: String, gz: ByteArray) {
            w.entry("raw/$kind/$key", gz)
            if (kind in BandCleanup.KINDS) records += BackupProof.id(kind, key, gz)
        }
        var done = 0
        for ((kind, key2) in days) {
            room()
            step(0.3f * done++ / days.size)
            local.gz(kind, key2)?.let { record(kind, key2, it) }
        }
        val old = local.archive.versions().sortedBy { it.kind != "ble_sleep" }
        done = 0
        for (v in old) {
            room()
            step(0.3f + 0.6f * done++ / old.size)
            local.archive.gz(v)?.let { record(v.kind, v.key, it) }
        }
        for ((name, dir) in listOf("body" to body, "notes" to notes, "scores" to scores.dir)) {
            step(0.95f)
            for (f in dir.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(".tmp") }.sortedBy { it.name })
                w.entry("$name/${f.name}", Sealer.gzip(disk.read(f).use { it.readBytes() }))
        }
        w.finish()
        return w.entries
    }

    /** The backup must not take the last space: the band data needs it. */
    private fun room() {
        if (disk.free(work) < Archive.MARGIN * 2) throw NoSpace()
    }

    // ── Take in ─────────────────────────────────────────────────────────────

    /**
     * Take in the file at [place]. It first copies all of it and opens all of it: a wrong password or a damaged file changes
     * nothing. Then each part comes to the data that is here, and replaces nothing. A stop halfway loses nothing: the same
     * file can come in again. The caller holds the lock of the band read.
     */
    @Synchronized
    fun load(place: BackupPlace, password: String, step: (Float) -> Unit = {}): Imported {
        val file = fresh("in.tmp")
        try {
            place.read().use { from -> file.outputStream().use { copy(from, it, 0) { room(); step(0f) } } }
            lateinit var key: BackupKey
            val days = mutableListOf<LocalDate>()
            val all = file.inputStream().buffered(BUFFER).use { s ->
                BackupFile.Reader(s, crypto) { salt, ops, mem -> crypto.key(password, salt, ops, mem).also { key = it } }.entries { name, gz ->
                    if (name == BackupFile.INFO) check(gz)
                    if (name.startsWith("raw/ble_hr247/")) date(name.substringAfterLast('/'))?.let(days::add)
                    step(0.05f)
                }
            }
            val last = days.maxOrNull()
            var added = 0
            var damaged = 0
            var n = 0
            val rows = mutableListOf<ScoreRow>()
            val marks = mutableMapOf<String, String>()
            file.inputStream().buffered(BUFFER).use { s ->
                BackupFile.Reader(s, crypto) { _, _, _ -> key }.entries { name, gz ->
                    step(0.1f + 0.9f * n++ / all)
                    val parts = name.split("/")
                    val what = when {
                        parts.size == 3 && parts[0] == "raw" && KIND.matches(parts[1]) && KEY.matches(parts[2]) -> {
                            room()
                            local.restore(parts[1], parts[2], gz)
                        }
                        parts.size == 2 && parts[0] == "body" && FILE.matches(parts[1]) -> copyIn(body, parts[1], gz)
                        parts.size == 2 && parts[0] == "notes" && FILE.matches(parts[1]) -> copyIn(notes, parts[1], gz)
                        parts.size == 2 && parts[0] == "scores" -> score(parts[1], gz, rows, marks)
                        else -> null // of a later version
                    }
                    if (what == LocalStore.Restored.ADDED) added++
                    if (what == LocalStore.Restored.DAMAGED) damaged++.also { log("Back-up: $name is onleesbaar en is overgeslagen") }
                }
            }
            added += scores.restore(rows, marks["method"]?.trim()?.toIntOrNull() ?: 1, marks["body"]?.lines().orEmpty().filter { it.isNotBlank() }, last)
            log("Back-up ingelezen: $added toegevoegd, $damaged onleesbaar, $all in het bestand")
            return Imported(added, damaged, days.minOrNull(), last)
        } finally {
            file.delete()
        }
    }

    private fun check(info: ByteArray) {
        val format = readOrDamaged { JsonParser.parseString(text(info)).asJsonObject["format"].asInt }.getOrElse { throw BadBackup.Damaged() }
        if (format > FORMAT) throw BadBackup.TooNew()
    }

    /** One change of the body values or of a note: its name is its time, thus the same name is the same change. */
    private fun copyIn(dir: File, name: String, gz: ByteArray): LocalStore.Restored {
        val target = File(dir, name)
        if (disk.exists(target)) return LocalStore.Restored.SAME
        val content = readOrDamaged { GZIPInputStream(gz.inputStream()).readBytes() }.getOrElse { return LocalStore.Restored.DAMAGED }
        dir.mkdirs()
        disk.replace(target) { it.write(content) }
        runCatching { disk.syncDir(dir) }
        return LocalStore.Restored.ADDED
    }

    private fun score(name: String, gz: ByteArray, rows: MutableList<ScoreRow>, marks: MutableMap<String, String>): LocalStore.Restored? {
        val text = readOrDamaged { text(gz) }.getOrElse { return LocalStore.Restored.DAMAGED }
        if (!name.endsWith(".json")) return null.also { marks[name] = text }
        rows += scores.parse(text) ?: return LocalStore.Restored.DAMAGED
        return null // [ScoreStore.restore] counts it
    }

    private fun text(gz: ByteArray) = String(GZIPInputStream(gz.inputStream()).use { it.readBytes() })

    private fun date(key: String) = runCatching { LocalDate.parse(key.take(10)) }.getOrNull()

    private fun copy(from: InputStream, to: OutputStream, size: Long, step: (Float) -> Unit) {
        val buffer = ByteArray(BackupFile.PART)
        var done = 0L
        while (true) {
            step(if (size > 0) done.toFloat() / size else 0f)
            val n = from.read(buffer)
            if (n < 0) return
            to.write(buffer, 0, n)
            done += n
        }
    }

    private fun same(a: InputStream, b: InputStream): Boolean {
        while (true) {
            val x = a.readNBytes(BUFFER)
            if (!x.contentEquals(b.readNBytes(BUFFER))) return false
            if (x.isEmpty()) return true
        }
    }

    companion object {
        const val FORMAT = 1
        const val MIN_PASSWORD = 10
        private const val BUFFER = 1 shl 16
        private const val READS = 3
        // A name in the file becomes a path on this phone.
        private val KIND = Regex("ble_[a-z0-9_]{1,40}|${PhoneTraining.KIND}")
        private val KEY = Regex("[A-Za-z0-9_][A-Za-z0-9._-]{0,199}")
        private val FILE = Regex("""[A-Za-z0-9_][A-Za-z0-9._-]{0,99}\.json(\.damaged)?""")

        /** The hours between two backups; a phone tries again at the next job ([BackupWorker]). */
        const val EVERY_HOURS = 20L
        /** After this time without a backup, the app also uses mobile data, and the screen tells the problem. */
        const val LATE_HOURS = 72L

        /**
         * A backup must start. [away]: the file is not on this phone, thus the backup uses the network. Then the app waits for Wi-Fi,
         * but not longer than [LATE_HOURS].
         */
        fun due(last: Instant?, now: Instant, away: Boolean, metered: Boolean): Boolean {
            if (last == null || last.isAfter(now)) return true
            val hours = java.time.Duration.between(last, now).toHours()
            return hours >= EVERY_HOURS && (!away || !metered || hours >= LATE_HOURS)
        }

        /**
         * The user must choose a new place: the app may not use the file any more, or it is gone. A place on the internet can also
         * say "not found" without a network. [known]: the place still knows the name of the file.
         */
        fun gone(e: Throwable, known: Boolean) = e is SecurityException || (e is FileNotFoundException && !known)
    }
}
