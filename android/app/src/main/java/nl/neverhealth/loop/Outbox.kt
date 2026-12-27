package nl.neverhealth.loop

import android.content.Context
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.JsonSerializer
import com.google.gson.reflect.TypeToken
import com.google.protobuf.MessageLite
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.Temporal
import java.time.temporal.TemporalAmount
import java.util.Base64

/** JSON for SDK objects: java.time as ISO strings, protobuf messages as base64 bytes. */
object Records {
    private fun <T> asString() = JsonSerializer<T> { src, _, _ -> JsonPrimitive(src.toString()) }

    val gson: Gson = GsonBuilder()
        .registerTypeHierarchyAdapter(Temporal::class.java, asString<Temporal>())
        .registerTypeHierarchyAdapter(TemporalAmount::class.java, asString<TemporalAmount>())
        .registerTypeHierarchyAdapter(ZoneId::class.java, asString<ZoneId>())
        .registerTypeHierarchyAdapter(MessageLite::class.java, JsonSerializer<MessageLite> { src, _, _ ->
            JsonPrimitive(Base64.getEncoder().encodeToString(src.toByteArray()))
        })
        .serializeSpecialFloatingPointValues()
        .create()

    /** Same envelope as the laptop's raw store (src/neverhealth/store.py). */
    fun envelope(kind: String, key: String, source: String, firstFetchedAt: String, fetchedAt: String, data: JsonElement): ByteArray {
        val env = JsonObject().apply {
            addProperty("kind", kind)
            addProperty("key", key)
            addProperty("source", source)
            addProperty("first_fetched_at", firstFetchedAt)
            addProperty("fetched_at", fetchedAt)
            add("data", data)
        }
        return gson.toJson(env).toByteArray(Charsets.UTF_8)
    }

    /** Like store.safe_key on the laptop. */
    fun safeKey(key: String) = key.replace(Regex("[^A-Za-z0-9._-]"), "-")
}

/**
 * Records waiting for upload, already encrypted. index.json remembers per record a hash of its data
 * (never the data itself) and when it was first fetched, so unchanged days are not uploaded again. It also
 * remembers the object that this phone wrote for the record, so an upload replaces only that object ([uploadPending]).
 *
 * A pending file is the sealed object and then [END] and the SHA-256 of the object. Only the phone uses this end: the
 * upload checks it and removes it ([sealed]). The phone cannot decrypt the object, thus this is the only proof that the
 * file is complete. It is in the file itself, because a power loss can also damage the index.
 *
 * [sealer] null: there is no storage. Then no file waits: only the index remembers what changed, for the count of a read.
 */
class Outbox(private val dir: File, private val sealer: Sealer?, private val now: () -> String = { Instant.now().toString() }) {
    /** Records go to a storage. */
    val uploads: Boolean get() = sealer != null

    /** [name] and [etag]: the object that this phone wrote last, and that the next version may replace. */
    private data class Entry(val sha256: String, val first: String, val name: String? = null, val etag: String? = null)

    private val pendingDir = File(dir, "pending").apply { mkdirs() }
    private val indexFile = File(dir, "index.json")
    // A damaged or missing index loses no data: the next read queues each record again (some uploads too many).
    private val index: MutableMap<String, Entry> = runCatching {
        Records.gson.fromJson<MutableMap<String, Entry>>(indexFile.readText(), object : TypeToken<MutableMap<String, Entry>>() {}.type)
    }.getOrNull() ?: mutableMapOf()

    init {
        // The app before version 0.17.0 wrote files without an end. One time: accept those that can be complete.
        val checked = File(dir, "checked")
        if (!checked.exists()) {
            for ((_, file) in pending()) {
                val old = file.readBytes()
                if (sealed(file) == null && old.size >= MIN_SEALED && old.copyOf(Sealer.MAGIC.size).contentEquals(Sealer.MAGIC)) store(file, old)
            }
            replace(checked, ByteArray(0))
        }
    }

    /**
     * Queue a record if it is new or changed. Returns true when queued. [based]: [data] holds all of the version
     * before it. Without that, the new version replaces nothing: not the object of the version before it, and not a
     * version that still waits for its upload. That one gets its own part name.
     */
    @Synchronized
    fun record(kind: String, key: String, source: String, data: Any, based: Boolean = false): Boolean {
        val safe = Records.safeKey(key)
        val tree = Records.gson.toJsonTree(data)
        val sha = sha256Hex(Records.gson.toJson(tree).toByteArray())
        val id = "$kind/$safe"
        val prev = index[id]
        if (prev?.sha256 == sha) return false
        val fetched = now()
        if (sealer != null) {
            val sealed = sealer.seal(Records.envelope(kind, safe, source, prev?.first ?: fetched, fetched, tree))
            // The file first, then the index: after a crash between the two, the next read queues the record again.
            val file = File(pendingDir, "$kind~$safe.json.nh")
            if (!based && isHealth(kind)) sealed(file)?.let { old ->
                store(File(pendingDir, partName(kind, safe, old).removePrefix("raw/").replaceFirst("/", "~")), old)
            }
            store(file, sealed)
        }
        index[id] = Entry(sha, prev?.first ?: fetched, prev?.name.takeIf { based }, prev?.etag.takeIf { based })
        saveIndex()
        return true
    }

    /** The object that this phone wrote for the record of [file], with its etag; null when there is none. */
    @Synchronized
    fun own(file: File): Pair<String, String>? = index[id(file)]?.let { e -> e.name?.let { n -> e.etag?.let { n to it } } }

    /** The storage accepted the last version of this record, and no version waits. */
    @Synchronized
    fun uploaded(kind: String, key: String): Boolean {
        val safe = Records.safeKey(key)
        return index["$kind/$safe"]?.let { it.name != null && it.sha256 != LOST } == true && !File(pendingDir, "$kind~$safe.json.nh").exists()
    }

    /**
     * Remove a file after its upload, but only when it still holds the uploaded bytes: during the upload, a read
     * can queue a newer version of the same record. That version stays for the next upload. [name] and [etag]: the
     * object that now holds it.
     */
    @Synchronized
    fun done(file: File, uploaded: ByteArray, name: String? = null, etag: String? = null) {
        if (sealed(file)?.contentEquals(uploaded) != true) return
        index[id(file)]?.let {
            index[id(file)] = it.copy(name = name, etag = etag)
            saveIndex()
        }
        file.delete()
    }

    /** The sealed object in a pending file; null when the file is not complete (a power loss) or not there. */
    fun sealed(file: File): ByteArray? {
        val bytes = file.takeIf { it.exists() }?.readBytes() ?: return null
        val size = bytes.size - END.size - HASH
        if (size < 0 || !bytes.copyOfRange(size, size + END.size).contentEquals(END)) return null
        val body = bytes.copyOf(size)
        return body.takeIf { sha256(it).contentEquals(bytes.copyOfRange(size + END.size, bytes.size)) }
    }

    /**
     * [file] is not complete: queue [data], the copy of the phone, in its place. Without a copy, remove the file and
     * forget the record, so that the next read or cleanup queues it again. Returns false when nothing is queued.
     */
    @Synchronized
    fun again(file: File, source: String, data: JsonElement?): Boolean {
        if (sealed(file) != null) return true // a read wrote a new version in between
        val id = id(file)
        index[id]?.let { index[id] = it.copy(sha256 = LOST); saveIndex() }
        if (data == null) {
            file.delete()
            return false
        }
        val (kind, key) = id.split("/", limit = 2)
        // The local copy holds each version that this phone uploaded, but a recharge does not (BandRead.store).
        return record(kind, key, source, data, based = kind != "ble_nightly_recharge")
    }

    private fun id(file: File) = file.name.removeSuffix(".json.nh").replaceFirst("~", "/")

    private fun saveIndex() = replace(indexFile, Records.gson.toJson(index).toByteArray())

    private fun store(file: File, sealed: ByteArray) = replace(file, sealed + END + sha256(sealed))

    /** Write all of [bytes] or nothing. On the disk before the new name: a power loss never leaves half a file. */
    private fun replace(target: File, bytes: ByteArray) {
        val tmp = File(target.path + ".tmp")
        tmp.outputStream().use { it.write(bytes); it.fd.sync() }
        if (!tmp.renameTo(target)) throw IOException("Kan ${target.name} niet schrijven")
    }

    /** Pending uploads as (object name in the bucket, file). The band data first, then scores, state and logs. */
    fun pending(): List<Pair<String, File>> =
        (pendingDir.listFiles() ?: emptyArray())
            .filter { it.name.endsWith(".nh") }
            .sortedWith(compareBy<File>({ !it.name.startsWith("ble_") }, { it.name }))
            .map { file -> "raw/" + file.name.replaceFirst("~", "/") to file }

    private companion object {
        val END = "\nEND\n".toByteArray()
        const val HASH = 32
        /** Sealer.MAGIC, the 48 bytes of a sealed box and the smallest gzip file. */
        const val MIN_SEALED = 4 + 48 + 20
        /** The hash in the index of a record whose pending file was damaged: each version is new. */
        const val LOST = ""
        fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)
    }
}

/**
 * Where a damaged pending file comes from again: [data] gives the copy of the phone (kind, key), and [readAgain] asks
 * the next read of the band for a day.
 */
class PhoneCopy(val data: (String, String) -> JsonElement?, val readAgain: (LocalDate) -> Unit)

/** One outbox per process: the activity and the workers share its index and pending files. */
object SharedOutbox {
    @Volatile
    private var instance: Outbox? = null

    fun get(ctx: Context, cfg: Config): Outbox = instance ?: synchronized(this) {
        // Its own directory without storage: when a storage comes later, its index is empty and each record goes up.
        instance ?: (if (cfg.hasStorage) Outbox(File(ctx.filesDir, "outbox"), Sealer.fromBase64(cfg.publicKey, Sodium::seal))
        else Outbox(File(ctx.filesDir, "outbox-local"), null)).also { instance = it }
    }
}

/**
 * Upload everything in the outbox; a file is removed only after R2 accepted it.
 *
 * A health record never replaces an object that this phone did not write: after a reset of the band, a new phone has
 * only a part of the day. The phone cannot read the bucket, thus R2 checks it (a condition on the PUT). When R2
 * refuses, the record goes to its own object in `raw/_phone_parts/`, and the laptop merges it (remote.py). The state,
 * the logs and the scores of the app always replace: the newest one counts.
 */
fun uploadPending(outbox: Outbox, client: ObjectStore, phone: PhoneCopy?, log: (String) -> Unit): Int {
    var done = 0
    var noEtag = false
    for ((name, file) in outbox.pending()) {
        val body = outbox.sealed(file) ?: restored(outbox, name, file, phone, log) ?: continue
        val (kind, key) = name.removePrefix("raw/").removeSuffix(".json.nh").split("/", limit = 2)
        if (name.startsWith(PARTS)) { // a version that a later read set aside (Outbox.record)
            putPart(client, name, body)
            outbox.done(file, body)
        } else if (!isHealth(kind)) {
            client.put(name, body, PutIf.Always)
            outbox.done(file, body)
        } else {
            val own = outbox.own(file)
            var target = own?.first ?: name
            val etag = try {
                client.put(target, body, own?.let { PutIf.Unchanged(it.second) } ?: PutIf.Absent).also { if (it == null) noEtag = true }
            } catch (e: PutRefused) {
                target = partName(kind, key, body)
                log("In de opslag staat een andere versie van raw/$kind/$key: deze versie apart bewaard, de laptop voegt ze samen")
                putPart(client, target, body)
            }
            outbox.done(file, body, target, etag)
        }
        done++
    }
    if (noEtag) log("De opslag gaf geen ETag terug: elke volgende versie van die dagen wordt een los deel. Kijk naar de opslag")
    if (done > 0) log("$done bestand(en) geüpload")
    return done
}

/** The new content of a pending file that is not complete, or null: then the band has to give it again. */
private fun restored(outbox: Outbox, name: String, file: File, phone: PhoneCopy?, log: (String) -> Unit): ByteArray? {
    val part = name.startsWith(PARTS)
    val (kind, key) = name.removePrefix(if (part) PARTS else "raw/").removeSuffix(".json.nh").split(if (part) "." else "/", limit = 2)
    // A part is an older version: its key has a hash at the end, thus the phone has no copy of it.
    val queued = try {
        orNoMemory { outbox.again(file, if (kind.startsWith("ble_")) Loop.SDK else PhoneTraining.SOURCE, phone?.data?.invoke(kind, key)) }
    } catch (e: NotRead) {
        log("$name was beschadigd op de telefoon en is niet geüpload: ${e.message} voor de kopie op de telefoon, de volgende upload probeert het opnieuw")
        return null
    }
    if (!queued && isHealth(kind)) runCatching { LocalDate.parse(key.take(10)) }.getOrNull()?.let { phone?.readAgain?.invoke(it) }
    log("$name was beschadigd op de telefoon en is niet geüpload: ${if (queued) "opnieuw gemaakt uit de kopie op de telefoon" else "de app haalt het opnieuw op"}")
    return if (queued) outbox.sealed(file) else null
}

/** Write a part. Its name holds the hash of the bytes: when it is there, an earlier try stored the same bytes. */
private fun putPart(client: ObjectStore, name: String, body: ByteArray): String? =
    try {
        client.put(name, body, PutIf.Absent)
    } catch (e: PutRefused) {
        null
    }

const val PARTS = "raw/_phone_parts/"

private fun partName(kind: String, key: String, body: ByteArray) = "$PARTS$kind.$key.${sha256Hex(body).take(12)}.json.nh"

/** A health record: no version of it may replace a version that it does not hold. */
private fun isHealth(kind: String) = kind.startsWith("ble_") || kind == PhoneTraining.KIND
