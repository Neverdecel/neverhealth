package nl.neverhealth.loop

import android.content.Context
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.time.Instant
import java.time.LocalDate
import java.util.zip.GZIPInputStream

/** What the phone holds: the number of [days] with band data, and the size of all records. [low]: little free space. */
data class Stored(val days: Int, val bytes: Long, val low: Boolean = false)

/**
 * The band data of the last [KEEP_DAYS] days, readable on the phone for the screens. Same layout and
 * envelope as the laptop's raw store (`<dir>/<kind>/<key>.json`), so the laptop can render the screens
 * from its own `data/raw`. Lives in the app's private storage only; the bucket gets the encrypted copy.
 *
 * Older records go to the [archive]. [data], [reader], [keys] and [isEmpty] do not see them: the screens, the scores,
 * the cleanup of the band and the bucket use the last days only. Only [put] and [stored] use the archive.
 */
class LocalStore(
    val dir: File,
    val archive: Archive = Archive(File(dir.path + "-archive")),
    private val log: (String) -> Unit = {},
    private val today: () -> LocalDate = { LocalDate.now() },
) {
    private fun file(kind: String, key: String) = File(File(dir, kind), Records.safeKey(key) + ".json")

    /**
     * Store a record. It is on the disk when this returns; an error is an exception, and the record before it stays.
     * A read of an archived day can hold less than the archive. The caller cannot see the archived version, thus the
     * merge with it is here. Too little memory or a disk error is a [NotRead], and then nothing changes.
     */
    @Synchronized
    fun put(kind: String, key: String, source: String, data: Any): Unit = orNoMemory {
        val now = Instant.now().toString()
        val target = file(kind, key)
        val safe = Records.safeKey(key)
        val fresh = Records.gson.toJsonTree(data)
        val old = archive.data(kind, safe, log)
        val all = when {
            old == null -> fresh
            kind == "ble_nightly_recharge" -> MergeCheck.recharge(data("ble_sleep", key) ?: archive.data("ble_sleep", safe), old, fresh)
            else -> MergeCheck.combine(kind, old, fresh)
        }
        if (archive.disk.exists(target) && !readable(target)) {
            // The caller could not merge with it. Perhaps a part of it is still of use.
            archive.take(target, kind, safe)
            log("$kind $safe: het bestand op de telefoon was onleesbaar. Het staat nu in het archief")
        }
        target.parentFile?.mkdirs()
        archive.disk.replace(target) { it.write(Records.envelope(kind, safe, source, now, now, all)) }
        // The content is safe without this. Only the new name can get lost in a power loss: then the version before it is back.
        runCatching { archive.disk.syncDir(target.parentFile!!) }
    }

    /** What [restore] did with a record. */
    enum class Restored { ADDED, SAME, DAMAGED }

    /**
     * Take in a record from a backup: [gz] is the gzip of the file. It never replaces data: the record that is here, on
     * these days or in the archive, stays, and the backup only adds what it lacks. An old date goes directly to the
     * archive. An error is an exception, and then nothing changes. The caller holds the lock of the band read, because
     * that read merges outside this class.
     */
    @Synchronized
    fun restore(kind: String, key: String, gz: ByteArray): Restored = orNoMemory {
        val old = key.take(10).let { DATE.matches(it) && it < today().minusDays(KEEP_DAYS).toString() }
        val here = data(kind, key) ?: archive.data(kind, key, log)
        if (here == null) {
            if (!readable { GZIPInputStream(gz.inputStream()) }) return Restored.DAMAGED
            if (old) archive.add(kind, key, gz) else {
                val target = file(kind, key)
                if (archive.disk.exists(target)) archive.take(target, kind, key) // unreadable, as in [put]
                target.parentFile?.mkdirs()
                archive.disk.replace(target) { out -> GZIPInputStream(gz.inputStream()).use { it.copyTo(out) } }
                runCatching { archive.disk.syncDir(target.parentFile!!) }
            }
            return Restored.ADDED
        }
        val (source, theirs) = readOrDamaged {
            GZIPInputStream(gz.inputStream()).bufferedReader().use { JsonParser.parseReader(it).asJsonObject }.let { it["source"].asString to it["data"]!! }
        }.getOrElse { return Restored.DAMAGED }
        // The record that is here counts as the later read.
        val all = if (kind == "ble_nightly_recharge") MergeCheck.recharge(data("ble_sleep", key) ?: archive.data("ble_sleep", key), theirs, here)
        else MergeCheck.combine(kind, theirs, here)
        if (all == here) return Restored.SAME
        val now = Instant.now().toString()
        if (old) archive.add(kind, key, Sealer.gzip(Records.envelope(kind, key, source, now, now, all))) else put(kind, key, source, all)
        Restored.ADDED
    }

    /** The gzip of the record, for the backup; null when it is not here any more: then the [archive] has it. */
    fun gz(kind: String, key: String): ByteArray? = try {
        Sealer.gzip(archive.disk.read(file(kind, key)).use { it.readBytes() })
    } catch (e: FileNotFoundException) {
        null
    }

    fun kinds(): List<String> = dir.listFiles { f -> f.isDirectory }.orEmpty().map { it.name }.sorted()

    /** [data] can read [f]. As a stream, because a record can be large. */
    private fun readable(f: File): Boolean = readable { archive.disk.read(f) }

    private fun readable(open: () -> InputStream): Boolean = readOrDamaged {
        JsonReader(open().bufferedReader()).use { r ->
            r.isLenient = true // as JsonParser
            var data = false
            r.beginObject()
            while (r.hasNext()) {
                if (r.nextName() == "data") data = true
                r.skipValue()
            }
            r.endObject()
            data && r.peek() == JsonToken.END_DOCUMENT
        }
    }.getOrDefault(false)

    /** The `data` part of a record; null when it is absent or damaged. Throws [NotRead]: that is not "no record". */
    fun data(kind: String, key: String): JsonElement? {
        val f = file(kind, key)
        if (!archive.disk.exists(f)) return null
        return readOrDamaged { archive.disk.read(f).bufferedReader().use { JsonParser.parseReader(it).asJsonObject.get("data") } }.getOrNull()
    }

    /** A reader of the whole record, for a record that is too large to parse at one time (ble_ppi247). */
    fun reader(kind: String, key: String): java.io.Reader? = file(kind, key).takeIf(archive.disk::exists)?.let(archive.disk::read)?.bufferedReader()

    fun keys(kind: String): List<String> =
        File(dir, kind).list()?.filter { it.endsWith(".json") }?.map { it.removeSuffix(".json") }?.sorted().orEmpty()

    fun isEmpty(): Boolean = dir.listFiles()?.none { it.isDirectory && keys(it.name).isNotEmpty() } ?: true

    /**
     * Move the records whose key starts with a date older than [keepDays] days to the [archive]. The move is a rename:
     * after it, no reader sees them. Then pack a part of what waits there. Deletes no data and never throws an
     * [Exception]: the read of the band that calls this is good, also when the archive is not.
     */
    fun prune(keepDays: Long = KEEP_DAYS, budgetMs: Long = PACK_MS) {
        try {
            setAside(today().minusDays(keepDays).toString())
        } catch (e: Exception) {
            log("Archief: verplaatsen mislukt, er is niets verloren: ${e.javaClass.simpleName} ${e.message}")
        }
        archive.pack(budgetMs, log)
    }

    @Synchronized
    private fun setAside(cutoff: String) {
        // Half files of a stop: each [put] holds the same lock, thus none is in progress.
        dir.walkTopDown().filter { it.name.endsWith(".json.tmp") }.forEach { it.delete() }
        var error: Exception? = null
        for (kind in dir.listFiles().orEmpty()) for (key in keys(kind.name)) {
            val date = key.take(10)
            if (!DATE.matches(date) || date >= cutoff) continue
            try {
                archive.take(file(kind.name, key), kind.name, key)
            } catch (e: Exception) {
                error = error ?: e // the others can still go
            }
        }
        error?.let { throw it }
    }

    /** All that the phone holds, with the archive. It looks at each file, thus not on the main thread. */
    fun stored(): Stored {
        val files = (dir.walkTopDown().filter { it.isFile && !it.name.endsWith(".tmp") } + archive.files()).toList()
        val days = files.filter { it.parentFile!!.name in DAY_KINDS }.map { it.name.take(10) }.distinct().size
        return Stored(days, files.sumOf { it.length() }, dir.exists() && archive.disk.free(dir) < LOW_SPACE)
    }

    companion object {
        const val KEEP_DAYS = 30L
        /** The longest time of a [prune], apart from the last record: it is a part of the time of a read. */
        const val PACK_MS = 1_000L
        /** With less free space, the Loop tab shows a line. It changes nothing else. */
        const val LOW_SPACE = 1_000_000_000L
        private val DATE = Regex("""\d{4}-\d{2}-\d{2}""")
        /** A day counts when one of these is there. */
        private val DAY_KINDS = setOf("ble_sleep", "ble_hr247", "ble_daily_summary")
    }
}

/** One local store per process, shared by the screens and the sync worker. */
object SharedLocal {
    @Volatile
    private var instance: LocalStore? = null

    fun get(ctx: Context): LocalStore = instance ?: synchronized(this) {
        val files = ctx.applicationContext.filesDir
        instance ?: LocalStore(File(files, "local"), Archive(File(files, "archive")), Status(ctx.applicationContext)::log).also { instance = it }
    }
}
