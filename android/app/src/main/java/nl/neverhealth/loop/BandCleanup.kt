package nl.neverhealth.loop

import android.content.Context
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.io.Reader
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.Base64

/**
 * One sample block of the 24/7 data. [parts]: the values, one list for the heart rate, and three for the beat-to-beat
 * data (interval, error estimate, status bits).
 */
class Block(val kind: String, val start: LocalTime, val trigger: Int, val parts: List<IntArray>) {
    val at get() = kind to start
    val samples get() = parts[0].size
    val sizes get() = parts.map { it.size }

    /** The hash of the first [sizes] values. A block that is shorter has a different hash. */
    fun digest(sizes: List<Int> = this.sizes): String =
        sha256Hex("$trigger ${parts.zip(sizes).map { (values, n) -> values.asList().subList(0, minOf(n, values.size)) }}".toByteArray())

    fun sameAs(o: Block) = at == o.at && trigger == o.trigger && parts.size == o.parts.size && parts.indices.all { parts[it].contentEquals(o.parts[it]) }
}

/**
 * One day of 24/7 data on the band (`PbAutomaticSampleSessions`): the date in the file counts, not its name. A day can
 * have more than one file. [extra]: what [blocks] does not explain in the [files], or null.
 */
class AutoDay(val date: LocalDate, val blocks: List<Block>, val extra: String?, val files: List<ByteArray>) {
    operator fun plus(o: AutoDay) = AutoDay(date, blocks + o.blocks, listOfNotNull(extra, o.extra).joinToString().ifEmpty { null }, files + o.files)

    companion object {
        const val HR = "ble_hr247"
        const val PPI = "ble_ppi247"

        /** The fields of a message: each one a [Shape], or null for a number. [many]: they can come more than one time. */
        private class Shape(val fields: Map<Int, Shape?>, val many: Set<Int> = emptySet())
        private val PACKED = Shape(emptyMap())
        private fun numbers(n: Int) = Shape((1..n).associateWith { null })
        private val TIME = numbers(4)
        private val FILE = Shape(mapOf(
            1 to numbers(3),
            2 to Shape(mapOf(1 to null, 2 to TIME, 3 to PACKED)),
            3 to Shape(mapOf(1 to null, 2 to TIME, 3 to Shape(mapOf(1 to PACKED, 2 to PACKED, 3 to PACKED)))),
        ), many = setOf(2, 3))

        /** The fields that this app does not store, at each level, for example "3.4". */
        private fun unknown(pb: Pb, shape: Shape, path: String = ""): Set<String> = pb.numbers.flatMap { n ->
            val inner = shape.fields[n]
            when {
                n !in shape.fields || (n !in shape.many && pb.count(n) > 1) -> setOf("$path$n")
                inner == null || inner === PACKED -> emptySet()
                else -> pb.msgs(n).flatMap { unknown(it, inner, "$path$n.") }.toSet()
            }
        }.toSet()

        private fun size(v: Long): Int = if (v ushr 7 == 0L) 1 else 1 + size(v ushr 7)

        /** The number of bytes that the known fields of [pb] need. A file with more bytes holds something else too. */
        private fun size(pb: Pb, shape: Shape): Int = shape.fields.entries.filter { it.key in pb.numbers }.sumOf { (n, inner) ->
            fun message(bytes: Int) = 1 + size(bytes.toLong()) + bytes
            when {
                inner == null -> pb.int(n)?.let { 1 + size(it) } ?: 0
                inner === PACKED -> message(pb.uints(n).sumOf { size(it) })
                else -> pb.msgs(n).take(if (n in shape.many) Int.MAX_VALUE else 1).sumOf { message(size(it, inner)) }
            }
        }

        /** Throws when the file is not complete. */
        fun parse(bytes: ByteArray): AutoDay {
            val file = Pb.parse(bytes)
            val day = requireNotNull(file.msg(1)) { "geen datum" }
            fun number(v: Long) = Math.toIntExact(v)
            fun time(t: Pb?) = LocalTime.of(number(t?.int(1) ?: 0), number(t?.int(2) ?: 0), number(t?.int(3) ?: 0), Math.multiplyExact(number(t?.int(4) ?: 0), 1_000_000))
            fun values(v: List<Long>) = IntArray(v.size) { number(v[it]) }
            /** Differences with the value before it, in zigzag form. */
            fun deltas(v: List<Long>): IntArray { var sum = 0L; return IntArray(v.size) { sum += (v[it] ushr 1) xor -(v[it] and 1); number(sum) } }
            val blocks = file.msgs(2).map { Block(HR, time(requireNotNull(it.msg(2))), number(it.int(1) ?: 0), listOf(values(it.uints(3)))) } +
                file.msgs(3).map {
                    val p = it.msg(3)
                    Block(PPI, time(it.msg(2)), number(it.int(1) ?: 0), listOf(deltas(p?.uints(1).orEmpty()), deltas(p?.uints(2).orEmpty()), values(p?.uints(3).orEmpty())))
                }
            // Two rules: a shorter form of a known field can hide the bytes of an unknown one in the total.
            val fields = unknown(file, FILE)
            val rest = bytes.size - size(file, FILE)
            val extra = if (fields.isEmpty() && rest == 0) null else "onbekende velden ${fields.sorted().joinToString().ifEmpty { "?" }} ($rest bytes)"
            return AutoDay(LocalDate.of(number(day.int(1)!!), number(day.int(2)!!), number(day.int(3)!!)), blocks, extra, listOf(bytes))
        }

        private val TRIGGERS = mapOf(
            HR to listOf(null, "TRIGGER_TYPE_HIGH_ACTIVITY", "TRIGGER_TYPE_LOW_ACTIVITY", "TRIGGER_TYPE_TIMED", "TRIGGER_TYPE_MANUAL"),
            PPI to listOf("TRIGGER_TYPE_UNDEFINED", "TRIGGER_TYPE_AUTOMATIC", "TRIGGER_TYPE_MANUAL"),
        )
        /** The bits of the status of an interval, as the SDK names them. */
        private val STATUS = mapOf("SKIN_CONTACT_DETECTED" to 1, "MOVING_DETECTED" to 2, "INTERVAL_DENOTES_OFFLINE_PERIOD" to 4,
            "NO_SKIN_CONTACT" to 0, "NO_MOVING_DETECTED" to 0, "INTERVAL_IS_ONLINE" to 0)

        /** The blocks of [day] in the record of [kind] on the phone. A stream: the PPI of one day is up to 17 MB. */
        private fun stored(reader: Reader, kind: String, day: LocalDate): List<Block> {
            val out = mutableListOf<Block>()
            JsonReader(reader).use { r ->
                fun list(value: () -> Int): IntArray {
                    val v = mutableListOf<Int>()
                    r.beginArray(); while (r.hasNext()) v += value(); r.endArray()
                    return v.toIntArray()
                }
                fun status(): Int {
                    var bits = 0
                    r.beginObject()
                    while (r.hasNext()) { r.nextName(); bits = bits or STATUS.getValue(r.nextString()) }
                    r.endObject()
                    return bits
                }
                fun block() {
                    var start: LocalTime? = null
                    var trigger = -1
                    val parts = Array(if (kind == HR) 1 else 3) { IntArray(0) }
                    r.beginObject()
                    while (r.hasNext()) when (r.nextName()) {
                        "startTime" -> start = LocalTime.parse(r.nextString())
                        "triggerType" -> trigger = TRIGGERS.getValue(kind).indexOf(r.nextString())
                        "hrSamples", "ppiValueList" -> parts[0] = list(r::nextInt)
                        "ppiErrorEstimateList" -> parts[1] = list(r::nextInt)
                        "statusList" -> parts[2] = list(::status)
                        else -> r.skipValue()
                    }
                    r.endObject()
                    out += Block(kind, start!!, trigger, parts.toList())
                }
                r.beginObject()
                while (r.hasNext()) {
                    if (r.nextName() != "data") { r.skipValue(); continue }
                    r.beginArray()
                    while (r.hasNext()) {
                        val from = out.size
                        var date: String? = null
                        r.beginObject()
                        while (r.hasNext()) when (r.nextName()) {
                            "date" -> date = r.nextString()
                            "samples" -> if (r.peek() == JsonToken.BEGIN_ARRAY) { r.beginArray(); while (r.hasNext()) block(); r.endArray() } else block()
                            else -> r.skipValue()
                        }
                        r.endObject()
                        if (date != "$day") out.subList(from, out.size).clear()
                    }
                    r.endArray()
                }
                r.endObject()
            }
            return out
        }

        /** The copy of [day] on the phone. A record that is absent or damaged gives no blocks. */
        fun onPhone(local: LocalStore, day: LocalDate): List<Block> = listOf(HR, PPI).flatMap { kind ->
            runCatching { local.reader(kind, "$day")?.let { stored(it, kind, day) } }.getOrNull().orEmpty()
        }
    }
}

/** One day on the band before a deletion. [open]: the band can still add samples, thus each block is here. */
data class DayMark(val blocks: Int, val digest: String, val open: List<Mark>? = null) {
    data class Mark(val kind: String, val start: String, val sizes: List<Int>, val digest: String)

    companion object {
        fun of(day: AutoDay, open: Boolean): DayMark {
            val marks = day.blocks.map { Mark(it.kind, "${it.start}", it.sizes, it.digest()) }
            return DayMark(marks.size, sha256Hex(marks.map { "$it" }.sorted().joinToString("\n").toByteArray()), marks.takeIf { open })
        }
    }
}

/**
 * Which 24/7 files the app can delete from the band (docs/phone-app.md, "Clean the band"). A deletion is permanent.
 * Pure functions, so the unit tests run them on the laptop.
 */
object BandCleanup {
    /** The band keeps today and this many days before it. */
    const val KEEP_DAYS = 3L
    /** One day for each cleanup until this many clean results, then [MAX_DAYS]. */
    const val TRUST_AFTER = 3
    const val MAX_DAYS = 3
    /** The app stops after this many deletions, one after the other, that left the day on the band. */
    const val MAX_KEPT = 3
    /** The Loop screen says that the same day stays on the band after this many days with a try. */
    const val STUCK_DAYS = 3
    /** The kind of a raw 24/7 file. Its key is the date and the hash of the file. */
    const val RAW = "ble_auto_raw"
    /** The records that the phone must have in a safe copy before the band can lose a day. */
    val KINDS = setOf(AutoDay.HR, AutoDay.PPI, RAW)
    /** The Loop screen asks the user for help when less than this part of the storage is free. */
    const val ALMOST_FULL = 0.2

    /** The last day that is old enough. */
    fun old(today: LocalDate): LocalDate = today.minusDays(KEEP_DAYS + 1)

    /**
     * The last day that can go, or null. A day must be older than [KEEP_DAYS] and final: a read without errors
     * started at least [ReadPlan.FINAL_AFTER_HOURS] after its end.
     */
    fun until(today: LocalDate, lastComplete: LocalDateTime?): LocalDate? {
        lastComplete ?: return null
        return minOf(old(today), lastComplete.minusHours(ReadPlan.FINAL_AFTER_HOURS).toLocalDate().minusDays(1))
    }

    /** A record of [until] or earlier still waits for its upload. [names]: the object names of [Outbox.pending]. */
    fun waits(names: List<String>, until: LocalDate): Boolean = names.any { name ->
        // raw/<kind>/<key>, or raw/_phone_parts/<kind>.<key>.<hash>
        val part = name.startsWith(PARTS)
        val key = name.removePrefix(if (part) PARTS else "raw/").substringAfter(if (part) '.' else '/', "")
        // A key without a date is unknown, thus it counts as waiting.
        runCatching { LocalDate.parse(key.take(10)) }.getOrNull()?.let { !it.isAfter(until) } != false
    }

    /**
     * The read error that keeps [day] on the band, or null. [ids]: the entries of [Retries], also those that the app
     * gave up. An error in a 24/7 file or in a list of files has no day, thus it counts for each day. An empty kind
     * ("leeg/…") is no error: while it is open, the read is not complete.
     */
    fun fault(ids: Set<String>, day: LocalDate): String? = ids.firstOrNull { id ->
        val date = id.substringAfter('/').take(10)
        !id.startsWith("leeg/") && (':' in id.substringBefore('/') || runCatching { LocalDate.parse(date) }.getOrNull().let { it == null || it == day })
    }

    /** What the phone does not hold of [band], without the values, or null. The phone can hold more blocks. */
    fun difference(band: AutoDay, phone: List<Block>): String? {
        val left = phone.groupByTo(mutableMapOf()) { it.at }
        val missing = band.blocks.filter { b -> left[b.at]?.let { same -> same.indexOfFirst(b::sameAs).takeIf { it >= 0 }?.let(same::removeAt) } == null }
        val first = missing.firstOrNull()?.let { b ->
            val other = phone.firstOrNull { it.at == b.at }
            "${b.kind} blok ${b.start}: Loop ${b.samples} metingen, telefoon " + when {
                other == null -> "geen blok"
                other.samples == b.samples -> "${other.samples}, met een andere inhoud"
                else -> "${other.samples}"
            } + if (missing.size > 1) " (en ${missing.size - 1} andere blokken)" else ""
        }
        return listOfNotNull(first, band.extra).joinToString("; ").ifEmpty { null }
    }

    fun limit(clean: Int): Int = if (clean < TRUST_AFTER) 1 else MAX_DAYS

    /** The band can add samples to [day] when it is the day of the deletion ([today]), the day before it or later. */
    fun open(day: LocalDate, today: LocalDate) = !day.isBefore(today.minusDays(1))

    /**
     * What a deletion changed in the other days: each day of [before] must be the same, but not the [deleted] days. In
     * an open day the band can add blocks, and samples at the end of a block. Each block from before must be there.
     */
    fun lost(before: Map<LocalDate, DayMark>, after: Map<LocalDate, AutoDay>, deleted: Set<LocalDate>): List<String> =
        before.filterKeys { it !in deleted }.toSortedMap().mapNotNull { (day, mark) ->
            val now = after[day] ?: return@mapNotNull "$day is weg"
            if (mark.open == null) {
                return@mapNotNull if (DayMark.of(now, false) == mark) null else "$day (${mark.blocks} blokken, nu ${now.blocks.size})"
            }
            val left = now.blocks.groupByTo(mutableMapOf()) { it.kind to "${it.start}" }
            mark.open.firstOrNull { m ->
                val same = left[m.kind to m.start]
                val i = same?.indexOfFirst { it.digest(m.sizes) == m.digest } ?: -1
                if (i >= 0) same!!.removeAt(i)
                i < 0
            }?.let { "$day (${it.kind} blok ${it.start}, ${it.sizes[0]} metingen)" }
        }

    /** The line for the Loop screen, or null. Only when the user can get a problem: old data stays on the band. */
    fun notice(state: CleanupState.Data): String? = when {
        state.stopped != null -> "The cleanup of the Loop stopped. The Loop can become full."
        state.stuckOn.size >= STUCK_DAYS -> "Old data cannot leave the Loop. The Loop can become full."
        else -> null
    }

    /** The user must do something: the band is almost full, and a full band cannot store new data. */
    fun almostFull(storage: Pair<Long, Long>?): Boolean = storage != null && storage.second > 0 && storage.first < storage.second * ALMOST_FULL
}

/** The 24/7 folder of the band (`/U/0/AUTOS/`), without the classes of the SDK. */
interface AutoFiles {
    suspend fun names(): List<String>
    suspend fun get(name: String): ByteArray
    /** Deletes the file of each day up to and including [until]. */
    suspend fun delete(until: LocalDate)
}

/** What the cleanup must know of the connection, without the classes of the SDK: [Loop] only gives the facts. */
class BandGate {
    /** The battery of the band on this connection; null when the band did not give it yet. */
    @Volatile
    var level: Int? = null
        private set

    /** The value of the connection before this one says nothing. */
    fun connecting() { level = null }

    fun battery(percent: Int) { level = percent }

    /** Something else needs the band: an exercise that is open on it, a read or a training that waits, or the live data. */
    fun busy(openExercise: Boolean, waiting: Int, training: Boolean, live: Boolean) = openExercise || waiting > 0 || training || live
}

/** What the cleanup must remember, in [file]. Each change is on the disk before the next step. */
class CleanupState(private val file: File, private val disk: Disk = Disk()) {
    companion object {
        fun get(ctx: Context) = CleanupState(File(ctx.applicationContext.filesDir, "cleanup.json"))
    }

    /** A deletion that is not checked yet. [finished]: the band did the full deletion. */
    data class Open(val today: String = "", val days: List<String> = emptyList(), val before: Map<String, DayMark> = emptyMap(), val finished: Boolean = false)

    data class Data(
        /** The oldest day on the band at the last count. */
        val oldest: String? = null,
        /** The day of the last cleanup that ran to its end, and the counts of the band that started on [triesOn]. */
        val ran: String? = null,
        val triesOn: String? = null,
        val tries: Int = 0,
        val clean: Int = 0,
        /** The deletions, one after the other, that left the day on the band without an error of the SDK. */
        val kept: Int = 0,
        /** The oldest day that cannot go, and the days on which the app tried. "": all days, because of one file. */
        val stuckDay: String? = null,
        val stuckOn: List<String> = emptyList(),
        /** Why the cleanup stopped for good on this phone. */
        val stopped: String? = null,
        val open: Open? = null,
        /** The lines of the day [saidOn]: each one goes to the log one time. */
        val saidOn: String? = null,
        val said: List<String> = emptyList(),
    )

    private var loaded: Data? = null

    /** Throws [NotRead]: that is no damaged file, and the next look tries again. A damaged file stops the cleanup for good. */
    val data: Data
        get() = loaded ?: (if (!disk.exists(file)) Data() else
            readOrDamaged { disk.read(file).bufferedReader().use { Records.gson.fromJson(it, Data::class.java)!! } }
                .getOrElse { Data(stopped = "de stand van het opruimen is onleesbaar") }).also { loaded = it }

    fun save(new: Data) {
        val tmp = File(file.path + ".tmp")
        tmp.outputStream().use { it.write(Records.gson.toJson(new).toByteArray()); it.fd.sync() }
        if (!tmp.renameTo(file)) throw IOException("Kan ${file.name} niet schrijven")
        loaded = new
    }

    /**
     * The band lost all its data in a factory reset: the check of an open deletion has no meaning, and the dates in
     * [index] are wrong. Returns true when a check was open.
     */
    fun reset(index: AutoIndex): Boolean {
        index.clear()
        val had = data.open != null
        if (data != Data()) save(data.copy(open = null, kept = 0, oldest = null, stuckDay = null, stuckOn = emptyList()))
        return had
    }
}

/**
 * The automatic cleanup of the band, after a read on the same connection. It
 * deletes only the 24/7 heart rate and PPI. When a rule is not certain, it deletes nothing and says why.
 */
class BandCleaner(
    private val files: AutoFiles,
    private val local: LocalStore,
    private val state: CleanupState,
    private val faults: () -> Set<String>,
    private val outbox: Outbox,
    private val index: AutoIndex,
    private val battery: () -> Int?,
    /** [BandGate.busy] at this moment. */
    private val busy: () -> Boolean,
    private val connected: () -> Boolean,
    private val log: (String) -> Unit,
    /** Without a bucket: what is in a backup outside this phone. Null: there is no such backup. */
    private val backup: BackupProof? = null,
    private val now: () -> Instant = Instant::now,
) {
    private open class Wait(why: String) : Exception(why)
    /** A file that the app cannot read: it stays so, thus it counts for the screen. */
    private class Stuck(why: String) : Wait(why)

    /** [started]: the start of the read before it. Throws only when Android stops the job. */
    suspend fun run(started: LocalDateTime, read: SyncSummary) {
        val today = started.toLocalDate()
        try {
            clean(started, today, read)
        } catch (e: Exception) {
            // The SDK can hide the stop of the job in a different exception.
            currentCoroutineContext().ensureActive()
            if (e is Stuck) runCatching { stuck("", today) }
            runCatching { say(today, if (e is Wait) "Opruimen wacht: ${e.message}" else "Opruimen onderbroken: ${e.javaClass.simpleName} ${e.message}") }
                .onFailure { if (it is NotRead) log("Opruimen wacht: ${it.message}") } // no state, thus no list of the lines of today
        }
    }

    private suspend fun clean(started: LocalDateTime, today: LocalDate, read: SyncSummary) {
        // The phone would have the only copy of a deleted day.
        if (!outbox.uploads && backup == null) return say(today, "Opruimen staat uit: er is geen opslag en geen back-up buiten de telefoon, de Loop houdt zijn gegevens")
        state.data.stopped?.let { return say(today, "Automatisch opruimen staat uit: $it") }
        val open = state.data.open
        // Nothing to do: no count of the band, thus no longer read.
        if (open == null && (state.data.ran == "$today" || state.data.oldest?.let { LocalDate.parse(it).isAfter(BandCleanup.old(today)) } == true)) return
        if (!read.complete) throw Wait("de uitlezing is niet compleet")
        // Before the count: that downloads all files.
        if (!outbox.uploads && !backup!!.recent(now())) throw Wait("er is geen recente back-up")
        val until = BandCleanup.until(today, started) ?: return
        ready()
        val tries = if (state.data.triesOn == "$today") state.data.tries else 0
        if (tries >= MAX_TRIES) throw Wait("vandaag al $MAX_TRIES keer onderbroken")
        state.save(state.data.copy(triesOn = "$today", tries = tries + 1))

        val before = count()
        if (open != null && !settle(open, before)) return
        if (state.data.ran == "$today") return
        val (days, blocked) = select(before, until)
        if (days.isNotEmpty()) {
            ready()
            val job = CleanupState.Open("$today", days.map { "$it" }, before.map { (d, f) -> "$d" to DayMark.of(f, BandCleanup.open(d, today)) }.toMap())
            // On the disk before the deletion: when anything stops here, the next read checks the band first.
            state.save(state.data.copy(ran = "$today", open = job))
            log("Opruimen: ${days.joinToString()} wissen van de Loop (alleen 24/7 hartslag en slag-tot-slag)")
            // Before the deletion, thus also when anything stops here: the band can use a deleted name again.
            index.clear()
            files.delete(days.last())
            // The SDK hides each error of the deletion, also the stop of the job.
            currentCoroutineContext().ensureActive()
            if (!connected()) throw IOException("verbinding viel weg tijdens het wissen")
            state.save(state.data.copy(open = job.copy(finished = true)))
            if (!settle(state.data.open!!, count())) return
        } else {
            state.save(state.data.copy(ran = "$today", oldest = before.keys.minOrNull()?.toString()))
        }
        blocked?.let { (day, why) ->
            if (days.isEmpty()) stuck("$day", today)
            say(today, "Opruimen wacht: $day blijft op de Loop: $why")
        }
    }

    /** The conditions that can change during the cleanup. */
    private fun ready() {
        if (busy()) throw Wait("er loopt een training of een live-meting, of de app is open")
        val level = battery() ?: throw Wait("batterij van de Loop onbekend")
        if (level <= BandBattery.LOW) throw Wait("batterij van de Loop te laag")
    }

    /** Download all 24/7 files. One file that the app cannot read stops the cleanup: the SDK could delete it. */
    private suspend fun count(): Map<LocalDate, AutoDay> {
        val out = mutableMapOf<LocalDate, AutoDay>()
        for (name in files.names().map { it.removePrefix(FOLDER) }) {
            currentCoroutineContext().ensureActive()
            if (busy()) throw Wait("een training of een live-meting gaat voor")
            if (!FILE.matches(name)) {
                // The SDK deletes these too, but it does not read them.
                if (".BPB" in name || DAY_FOLDER.containsMatchIn(name)) throw Stuck("onbekend bestand $name op de Loop")
                continue
            }
            val bytes = files.get(name)
            val day = try {
                AutoDay.parse(bytes)
            } catch (e: Exception) {
                throw Stuck("bestand $name op de Loop is onleesbaar (${e.message})")
            }
            out[day.date] = out[day.date]?.plus(day) ?: day
        }
        if (!connected()) throw IOException("verbinding viel weg")
        // The SDK can return an empty list after an error: no proof that the files are gone.
        if (out.isEmpty()) throw Wait("de Loop geeft geen 24/7-bestanden")
        return out
    }

    /**
     * The oldest days that pass all rules, and the next one that must stay, with the reason. A deletion takes all older
     * days with it. It looks at more days than it can delete now: the raw file of a day that is different goes to the
     * storage first, so a later cleanup can delete that day without a loss of time.
     */
    private fun select(band: Map<LocalDate, AutoDay>, until: LocalDate): Pair<List<LocalDate>, Pair<LocalDate, String>?> {
        val limit = BandCleanup.limit(state.data.clean)
        val days = mutableListOf<LocalDate>()
        var blocked: Pair<LocalDate, String>? = null
        for (day in band.keys.sorted().filter { !it.isAfter(until) }.take(2 * limit)) {
            BandCleanup.fault(faults(), day)?.let { return days to (blocked ?: (day to "leesfout in $it")) }
            if (BandCleanup.waits(outbox.pending().map { it.first }, day)) {
                return days to (blocked ?: (day to "er wachten nog gegevens op de upload"))
            }
            if (!outbox.uploads && listOf(AutoDay.HR, AutoDay.PPI).any { kind -> local.gz(kind, "$day")?.let { !backup!!.holds(kind, "$day", it, now()) } == true }) {
                return days to (blocked ?: (day to "nog niet lang genoeg in de back-up"))
            }
            val file = band.getValue(day)
            val different = BandCleanup.difference(file, AutoDay.onPhone(local, day))
            if (different != null && !stored(file)) {
                if (blocked == null) blocked = day to "$different. Het ruwe bestand gaat eerst naar de opslag"
            } else if (blocked == null && days.size < limit) {
                if (different != null) log("Opruimen: $day is anders op de telefoon ($different), het ruwe bestand staat in de opslag")
                days += day
            }
        }
        return days to blocked
    }

    /** The storage has these exact files of the band. If not, they go to the outbox now. Without a bucket: the backup has them. */
    private fun stored(day: AutoDay): Boolean = day.files.map { bytes ->
        val sha = sha256Hex(bytes)
        val key = "${day.date}_$sha"
        val raw = mapOf("date" to day.date, "sha256" to sha, "file" to Base64.getEncoder().encodeToString(bytes))
        if (!outbox.uploads) return@map inBackup(key, raw)
        outbox.record(BandCleanup.RAW, key, Loop.SDK, raw)
        outbox.uploaded(BandCleanup.RAW, key)
    }.all { it }

    /** The backup has the raw file [key]. If the phone does not have it, it goes to the days or the archive now, for the next backup. */
    private fun inBackup(key: String, raw: Any): Boolean {
        val here = listOfNotNull(local.gz(BandCleanup.RAW, key)) +
            local.archive.versions().filter { it.kind == BandCleanup.RAW && it.key == key }.mapNotNull(local.archive::gz)
        if (here.isEmpty()) local.put(BandCleanup.RAW, key, Loop.SDK, raw)
        return here.any { backup!!.holds(BandCleanup.RAW, key, it, now()) }
    }

    /** The same [day] cannot go again. */
    private fun stuck(day: String, today: LocalDate) {
        val on = if (state.data.stuckDay == day) state.data.stuckOn else emptyList()
        state.save(state.data.copy(stuckDay = day, stuckOn = (on + "$today").distinct().takeLast(BandCleanup.STUCK_DAYS)))
    }

    /**
     * Check a deletion against a new count. A different day that changed stops the cleanup for good. A deleted day that
     * is still there lost nothing: the SDK hides its errors, thus try again on a later day, [BandCleanup.MAX_KEPT] times.
     * Returns false when the cleanup stopped.
     */
    private fun settle(open: CleanupState.Open, now: Map<LocalDate, AutoDay>): Boolean {
        val days = open.days.map(LocalDate::parse)
        val lost = BandCleanup.lost(open.before.mapKeys { LocalDate.parse(it.key) }, now, days.toSet())
        val left = days.filter { it in now }
        val kept = if (left.isEmpty()) 0 else state.data.kept + if (open.finished) 1 else 0
        val wrong = when {
            lost.isNotEmpty() -> "na het wissen van ${days.joinToString()} zijn andere dagen veranderd: ${lost.joinToString()}"
            kept >= BandCleanup.MAX_KEPT -> "na $kept keer wissen staat er nog op de Loop: ${left.joinToString()}"
            else -> null
        }
        val clean = wrong == null && left.isEmpty()
        state.save(state.data.copy(open = null, stopped = wrong, kept = kept, clean = state.data.clean + if (clean) 1 else 0, oldest = now.keys.minOrNull()?.toString(),
            stuckDay = if (clean) null else state.data.stuckDay, stuckOn = if (clean) emptyList() else state.data.stuckOn))
        log(when {
            wrong != null -> "FOUT bij het opruimen, automatisch opruimen gestopt op deze telefoon: $wrong"
            clean -> "Opruimen geslaagd: ${days.joinToString()} gewist, ${now.size} dagen op de Loop ongewijzigd"
            open.finished -> "Opruimen: ${left.joinToString()} staat nog op de Loop na het wissen, er is niets verloren. Later opnieuw"
            else -> "Opruimen: het wissen van ${left.joinToString()} was onderbroken, er is niets verloren"
        })
        if (wrong == null && left.isNotEmpty()) stuck("${left.first()}", LocalDate.parse(open.today))
        return wrong == null
    }

    /** One line in the log for each cause and each day. */
    private fun say(today: LocalDate, line: String) {
        val said = if (state.data.saidOn == "$today") state.data.said else emptyList()
        if (line in said) return
        log(line)
        state.save(state.data.copy(saidOn = "$today", said = said + line))
    }

    companion object {
        const val FOLDER = "/U/0/AUTOS/"
        /** Counts of the band for each day that something stopped before the end. */
        const val MAX_TRIES = 3
        /** The files that the SDK reads (`PolarAutomaticSamplesUtils`). */
        val FILE = Regex("""AUTOS\d{3}\.BPB""")
        private val DAY_FOLDER = Regex("""^\d{8}/""")
    }
}
