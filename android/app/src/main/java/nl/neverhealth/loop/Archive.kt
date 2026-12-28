package nl.neverhealth.loop

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Arrays
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** The steps on the disk that can fail. The tests stop or fail each of them. */
open class Disk {
    /** A [FileNotFoundException] only when [file] is not there. Java also gives it when the disk cannot open the file. */
    open fun read(file: File): InputStream = try {
        file.inputStream()
    } catch (e: FileNotFoundException) {
        throw if (exists(file)) IOException(e.message, e) else e
    }

    /** As [File.exists], but an error of the disk is a [DiskError] and not "no". */
    open fun exists(file: File): Boolean = try {
        Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        true
    } catch (e: NoSuchFileException) {
        false
    } catch (e: IOException) {
        throw DiskError(e)
    }

    /** Write [file] in full. When this returns, the content is on the disk, also after a power loss. */
    open fun write(file: File, content: (OutputStream) -> Unit) =
        file.outputStream().use { out -> content(out); sync(out) }

    open fun sync(out: FileOutputStream) = out.fd.sync()

    open fun rename(from: File, to: File) {
        if (!from.renameTo(to)) throw IOException("Kan ${to.name} niet schrijven")
    }

    /** The names in [dir] are on the disk too. */
    open fun syncDir(dir: File) = FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }

    open fun delete(file: File) {
        if (!file.delete()) throw IOException("Kan ${file.name} niet wissen")
    }

    open fun free(dir: File): Long = dir.usableSpace

    /** Write all of [target] or nothing: a power loss or an error never leaves half a file under this name. */
    fun replace(target: File, content: (OutputStream) -> Unit) {
        val tmp = File(target.path + ".tmp")
        try {
            write(tmp, content)
            rename(tmp, target)
        } catch (e: Exception) {
            tmp.delete() // half a file of this call; it can take the last space
            throw e
        }
    }
}

/**
 * The records that are too old for the [LocalStore], packed. For a user without a bucket this is the only copy, thus
 * the app never deletes one.
 *
 * A record comes in with a rename ([take]) to `waiting/<kind>/<key>.json`. Later, [pack] writes it to
 * `packed/<kind>/<key>.json.gz` (gzip of the same bytes). It deletes the waiting file only after it read the packed
 * file back and compared all of it. Thus at each moment one of the two is complete.
 *
 * A record that comes in again, after a later read of the band, gets a number: `<key>~2`. No version replaces a
 * different one. A key never has a `~` ([Records.safeKey]).
 */
class Archive(val dir: File, val disk: Disk = Disk()) {
    private val waiting = File(dir, "waiting")
    private val packed = File(dir, "packed")
    private val packing = ReentrantLock()
    /** Files that gave an error: they go last, so that one bad file does not hold the others. */
    private val failed = mutableSetOf<File>()
    /** What [data] could not read, so that each file gives one line in the log. */
    private val unreadable = mutableSetOf<String>()
    /** This process removed the files that a stop left. */
    private var cleaned = false
    /** The name of [dir] itself is on the disk. */
    private var known = false

    private fun name(key: String, n: Int) = if (n == 1) key else "$key~$n"
    private fun waiting(kind: String, key: String, n: Int) = File(File(waiting, kind), name(key, n) + ".json")
    private fun packed(kind: String, key: String, n: Int) = File(File(packed, kind), name(key, n) + ".json.gz")
    private fun count(kind: String, key: String): Int =
        generateSequence(1) { it + 1 }.first { !disk.exists(waiting(kind, key, it)) && !disk.exists(packed(kind, key, it)) } - 1

    /** Take over [file], the record [kind]/[key] of the local store, as the newest version. */
    @Synchronized
    fun take(file: File, kind: String, key: String) {
        val target = waiting(kind, key, count(kind, key) + 1)
        target.parentFile?.mkdirs()
        disk.rename(file, target)
    }

    /**
     * The `data` part of the newest version that is readable, or null. An unreadable one stays, with a line in the [log].
     * Throws [NotRead]: the version is there, thus an older one or null is not the answer.
     */
    fun data(kind: String, key: String, log: (String) -> Unit = {}): JsonElement? =
        (count(kind, key) downTo 1).firstNotNullOfOrNull { n ->
            readOrDamaged { open(kind, key, n).bufferedReader().use { JsonParser.parseReader(it).asJsonObject.get("data")!! } }
                .onFailure {
                    if (synchronized(unreadable) { unreadable.add("$kind/${name(key, n)}") }) {
                        log("Archief: $kind ${name(key, n)} is onleesbaar en doet niet mee bij het samenvoegen. Alle versies blijven")
                    }
                }.getOrNull()
        }

    private fun open(kind: String, key: String, n: Int): InputStream =
        try {
            disk.read(waiting(kind, key, n))
        } catch (e: FileNotFoundException) { // packed, perhaps at this moment
            unpack(packed(kind, key, n))
        }

    private fun unpack(file: File): InputStream = disk.read(file).let { raw ->
        try {
            GZIPInputStream(raw, BUFFER)
        } catch (e: IOException) {
            raw.close()
            throw e
        }
    }

    /**
     * Pack the waiting records, the oldest first. It starts no new record after [budgetMs], thus a large backlog takes
     * some calls. A record that has no room for its packed file waits, and the smaller ones go on. One call at a time. No lock that a reader or a [take] needs is held during the work. Never throws an
     * [Exception]: what does not work stays as it is, for the next call.
     */
    fun pack(budgetMs: Long, log: (String) -> Unit) {
        if (!packing.tryLock()) return
        try {
            if (!cleaned) {
                // Half files of a stop. Only this function writes here, and it runs one time at a time.
                packed.walkTopDown().filter { it.name.endsWith(".tmp") }.forEach { it.delete() }
                cleaned = true
            }
            val files = waiting.listFiles().orEmpty().flatMap { it.listFiles { f -> f.name.endsWith(".json") }.orEmpty().toList() }
                .sortedWith(compareBy({ it in failed }, { it.name.take(10) }, { it.name.length }, { it.name }))
            val start = System.nanoTime()
            var error: Exception? = null
            var tried = 0
            var large = 0
            for (file in files) {
                if (tried > 0 && System.nanoTime() - start >= budgetMs * 1_000_000) break
                // The packed file comes next to the original for a moment. It is almost never larger than the original.
                if (disk.free(dir) < file.length() + MARGIN) {
                    large++ // a smaller one can still fit, and gives space
                    continue
                }
                tried++
                try {
                    pack(file)
                    failed -= file
                } catch (e: Exception) {
                    failed += file
                    error = error ?: e
                }
            }
            if (large > 0) log("Archief: te weinig vrije ruimte om $large bestand(en) in te pakken. Ze blijven heel, er is niets gewist")
            error?.let { log("Archief: inpakken mislukt, er is niets verloren: ${it.javaClass.simpleName} ${it.message}") }
        } catch (e: Exception) {
            log("Archief: inpakken mislukt, er is niets verloren: ${e.javaClass.simpleName} ${e.message}")
        } finally {
            packing.unlock()
        }
    }

    private fun pack(file: File) {
        val kind = file.parentFile!!.name
        val key = file.name.removeSuffix(".json").substringBefore('~')
        val n = file.name.removeSuffix(".json").substringAfter('~', "1").toInt()
        val target = packed(kind, key, n)
        // A later read of the band often gives the same data again: then the version before it is sufficient.
        if (n > 1 && !target.exists()) {
            val before = packed(kind, key, n - 1)
            if (same(file, before, onlyData = true)) {
                syncDirs(before)
                // Not when a newer version came in: its number must stay the next one.
                if (synchronized(this) { (count(kind, key) == n).also { if (it) disk.delete(file) } }) return
            }
        }
        // It can be there already, when an earlier call stopped before the deletion.
        if (!same(file, target)) {
            target.parentFile?.mkdirs()
            disk.replace(target) { out ->
                // The disk needs [out] open for its sync.
                val open = object : FilterOutputStream(out) {
                    override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
                    override fun close() = flush()
                }
                GZIPOutputStream(open, BUFFER).use { zip -> file.inputStream().use { it.copyTo(zip, BUFFER) } }
            }
            if (!same(file, target)) throw IOException("${target.name} is anders dan het origineel")
        }
        syncDirs(target)
        disk.delete(file)
    }

    /** The name of [file], and the names of the folders above it, are on the disk. */
    private fun syncDirs(file: File) {
        listOf(file.parentFile!!, packed, dir).forEach(disk::syncDir)
        if (!known) disk.syncDir(dir.absoluteFile.parentFile!!)
        known = true
    }

    /**
     * [archived] opens and holds each byte of [file]; [onlyData]: each byte of its data. The start of a record holds
     * the time of the read, and that changes with each read.
     */
    private fun same(file: File, archived: File, onlyData: Boolean = false): Boolean = try {
        file.inputStream().buffered(BUFFER).use { a ->
            unpack(archived).buffered(BUFFER).use { b ->
                if (onlyData && !(skipToData(a) && skipToData(b))) return false
                val x = ByteArray(BUFFER)
                val y = ByteArray(BUFFER)
                do {
                    val n = a.readNBytes(x, 0, BUFFER)
                    if (b.readNBytes(y, 0, BUFFER) != n || !Arrays.equals(x, 0, n, y, 0, n)) return false
                } while (n == BUFFER) // the read of the end of [b] also checks its CRC
                true
            }
        }
    } catch (e: IOException) {
        false // absent or damaged
    }

    private fun skipToData(s: InputStream): Boolean {
        s.mark(HEAD)
        val at = String(s.readNBytes(HEAD), Charsets.ISO_8859_1).indexOf("\"data\":")
        if (at < 0) return false
        s.reset()
        s.readNBytes(at) // skipNBytes needs Android 14
        return true
    }

    /** A version of a record in this archive. */
    data class Version(val kind: String, val key: String, val n: Int)

    /** Each version, for the backup. List the [LocalStore] first: a record moves only from there to here. */
    fun versions(): List<Version> = files().map {
        val name = it.name.removeSuffix(".gz").removeSuffix(".json")
        Version(it.parentFile!!.name, name.substringBefore('~'), name.substringAfter('~', "1").toInt())
    }.distinct().sortedWith(compareBy({ it.kind }, { it.key }, { it.n })).toList()

    /** The gzip of [v], as it is; null when [pack] removed it, because the version before it has the same data. */
    fun gz(v: Version): ByteArray? = try {
        Sealer.gzip(disk.read(waiting(v.kind, v.key, v.n)).use { it.readBytes() })
    } catch (e: FileNotFoundException) {
        try {
            disk.read(packed(v.kind, v.key, v.n)).use { it.readBytes() }
        } catch (e: FileNotFoundException) {
            null
        }
    }

    /** Add [gz], the gzip of a complete record from a backup, as the newest version. It is on the disk when this returns. */
    fun add(kind: String, key: String, gz: ByteArray) {
        packing.lock() // [pack] removes the half files here
        try {
            synchronized(this) {
                val target = packed(kind, key, count(kind, key) + 1)
                target.parentFile?.mkdirs()
                disk.replace(target) { it.write(gz) }
                syncDirs(target)
            }
        } finally {
            packing.unlock()
        }
    }

    /** All records, for the days and the size on the screen. */
    fun files(): Sequence<File> = sequenceOf(waiting, packed).flatMap { it.walkTopDown() }.filter { it.isFile && !it.name.endsWith(".tmp") }

    companion object {
        /** The free space that stays while a record is packed. */
        const val MARGIN = 50_000_000L
        private const val BUFFER = 1 shl 16
        private const val HEAD = 1024
    }
}
