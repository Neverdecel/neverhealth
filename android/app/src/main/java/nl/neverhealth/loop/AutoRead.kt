package nl.neverhealth.loop

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.time.LocalDate
import java.util.Locale

/** One file in the list of the 24/7 folder. [stamp]: its size and its times, when the band gives them. */
class AutoEntry(val name: String, val size: Long, val stamp: String) {
    companion object {
        /** The answer of the band to a request for a folder (`PbPFtpDirectory`). Throws when it is cut off. */
        fun list(folder: ByteArray): List<AutoEntry> = Pb.parse(folder).msgs(1).map { e ->
            val size = e.int(2) ?: 0
            AutoEntry(requireNotNull(e.string(1)) { "bestand zonder naam" }, size, "$size ${e.msg(3)?.localDateTime()} ${e.msg(4)?.localDateTime()}")
        }
    }
}

/**
 * The date in each 24/7 file of the band, from an earlier download, in [file]. The name of a file does not tell its
 * date. Without this index, a read downloads all files to find the files of its days. A lost index costs only time.
 */
class AutoIndex(private val file: File, private val band: String) {
    private data class Known(val stamp: String = "", val date: String = "")
    private data class Data(val band: String = "", val files: Map<String, Known> = emptyMap(), val checked: String? = null)

    private var data: Data = runCatching { Records.gson.fromJson(file.readText(), Data::class.java)!! }.getOrNull()
        ?.takeIf { it.band == band } ?: Data(band)

    /** The day on which a read last downloaded all files to look for a file of that same day. */
    var checked: String?
        get() = data.checked
        set(v) = save(data.copy(checked = v))

    val isEmpty get() = data.files.isEmpty()

    /** The date in [e], or null when the file is new or changed. */
    fun date(e: AutoEntry): LocalDate? =
        data.files[e.name]?.takeIf { it.stamp == e.stamp }?.let { runCatching { LocalDate.parse(it.date) }.getOrNull() }

    /** Keep only the files of [list], with the [dates] that this read found. */
    fun update(list: List<AutoEntry>, dates: Map<String, LocalDate>) = save(data.copy(files = list.mapNotNull { e ->
        (dates[e.name] ?: date(e))?.let { e.name to Known(e.stamp, "$it") }
    }.toMap()))

    /** After a factory reset, the band uses the same names again. */
    fun clear() = save(Data(band))

    private fun save(new: Data) {
        if (new == data) return
        data = new
        val tmp = File(file.path + ".tmp")
        tmp.writeText(Records.gson.toJson(new))
        tmp.renameTo(file)
    }
}

/**
 * Gets the 24/7 files of the days of one read, each file one time. Rules (docs/phone-app.md, "One download for each
 * 24/7 file"): it leaves a file on the band only when the index knows its date and the read does not need that date. A
 * file of a needed day always comes from the band, thus a change that keeps the size cannot stay hidden. When a needed
 * day has no file, the index can be wrong: then it downloads the other files too.
 */
class AutoRead(private val band: BandFiles, private val index: AutoIndex) {
    /** The files of each day, in the order of the band. After an exception: what came before it. */
    val days: Map<LocalDate, List<ByteArray>>
        get() = found.sortedBy { it.first }.groupBy({ it.second }, { it.third })
    /** The path of each file that the app cannot read, with the cause. */
    val bad = mutableMapOf<String, String>()
    var listed = 0
        private set
    var downloads = 0
        private set
    var bytes = 0L
        private set

    private val found = mutableListOf<Triple<Int, LocalDate, ByteArray>>()
    private val dates = mutableMapOf<String, LocalDate>()

    suspend fun run(from: LocalDate, today: LocalDate) {
        val list = AutoEntry.list(ask("")).filter { BandCleaner.FILE.matches(it.name) }
        listed = list.size
        if (list.isEmpty()) {
            // Files do not go away without a cleanup: this can be an error, and then the days must stay open.
            if (!index.isEmpty) bad[BandCleaner.FOLDER] = "de lijst van de 24/7-bestanden is leeg"
            return
        }
        // The newest file first: when the connection drops, today is in.
        val (get, skip) = list.withIndex().reversed().partition { (_, e) -> index.date(e)?.let { it in from..today } != false }
        try {
            for ((i, e) in get) download(i, e, from, today)
            val days = found.map { it.second }.toSet()
            val absent = generateSequence(from) { it.plusDays(1) }.takeWhile { !it.isAfter(today) }.filter { it !in days }.toList()
            // Today can be without a file for hours, thus one time. An earlier day can become final after this read.
            if (skip.isNotEmpty() && (absent.any { it.isBefore(today) } || (absent.isNotEmpty() && index.checked != "$today"))) {
                for ((i, e) in skip) download(i, e, from, today)
                index.checked = "$today"
            }
        } finally {
            // Without the date of a bad file, each read tries that file again, also when its day is final.
            index.update(list.filter { BandCleaner.FOLDER + it.name !in bad }, dates)
        }
    }

    private suspend fun download(i: Int, e: AutoEntry, from: LocalDate, today: LocalDate) {
        var file = get(e.name)
        if (file.size < e.size) {
            // Shorter than the list says. Two equal answers: that is the file, and the list counts differently.
            val again = get(e.name)
            if (again.size < e.size && !again.contentEquals(file)) {
                bad[BandCleaner.FOLDER + e.name] = "onvolledig, ${again.size} van ${e.size} bytes"
                return
            }
            file = again
        }
        val date = try {
            band.autoDate(file)
        } catch (x: Exception) {
            bad[BandCleaner.FOLDER + e.name] = "onleesbaar: ${x.message}"
            return
        }
        dates[e.name] = date
        if (date in from..today) found += Triple(i, date, file)
    }

    private suspend fun get(name: String): ByteArray {
        val file = ask(name)
        downloads++
        bytes += file.size
        return file
    }

    private suspend fun ask(name: String): ByteArray = try {
        band.autoFile(name)
    } catch (e: Throwable) {
        // The SDK can hide the stop of the job in a different exception.
        currentCoroutineContext().ensureActive()
        throw e
    }
}

/** The time of each step of a read, for one line in the app log. */
class Steps(private val clock: () -> Long = System::nanoTime) {
    private val spent = linkedMapOf<String, Long>()
    private var last = clock()

    /** [step] ended now. It started at the end of the step before it. */
    fun done(step: String) {
        val now = clock()
        spent.merge(step, now - last, Long::plus)
        last = now
    }

    override fun toString() = spent.entries.joinToString { (step, ns) -> "$step ${String.format(Locale.ROOT, "%.1f", ns / 1e9)} s" }
}
