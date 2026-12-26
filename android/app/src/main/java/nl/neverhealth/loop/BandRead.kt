package nl.neverhealth.loop

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The read errors that the Polar SDK 9.0.0 hides. For the files of a day and of a training, it catches each error,
 * writes it to its log and returns an empty or partial result. Its log is the only place that tells an error from a
 * file that is not on the band. Thus [watch] reads the log lines of one call. Calls to the band go one at a time.
 */
object SdkFaults {
    // The tags of the SDK classes that read the files, for example "Error: PolarTrainingSessionUtils/Failed to fetch …".
    private val FAULT = Regex(
        "^(Error: )?Polar(TrainingSession|Sleep|NightlyRecharge|SkinTemperature|Activity|AutomaticSamples)\\w*/.*\\bfailed\\b",
        RegexOption.IGNORE_CASE,
    )
    /** The band has no such file: a normal answer. */
    private const val ABSENT = "NO_SUCH_FILE_OR_DIRECTORY"
    private val lines = mutableListOf<String>()

    /** Each line of the SDK log. The SDK calls this during its call, before the call returns. */
    @Synchronized
    fun log(line: String) {
        if (FAULT.containsMatchIn(line) && ABSENT !in line) lines += line.substringAfter('/').take(300)
    }

    @Synchronized
    private fun take(): List<String> = lines.toList().also { lines.clear() }

    /** The path of the file in an error text, or null. */
    fun path(fault: String): String? = PATH.find(fault)?.value
    private val PATH = Regex("""/U/0/[^\s:,]+""")

    /** The result of [call], and the errors that the SDK hid during it. */
    suspend fun <T> watch(call: suspend () -> T): Pair<T, List<String>> {
        take()
        val value = call()
        // The SDK also catches the stop of this job.
        currentCoroutineContext().ensureActive()
        return value to take()
    }
}

/**
 * How often a file of the band gave an error or nothing, so that one bad file does not hold the days open for all
 * time. Kept in [file]; a lost file only starts the count again.
 */
class Retries(private val file: File, private val now: () -> Instant = Instant::now) {
    enum class Next { AGAIN, STOP, STOPPED }

    private data class Entry(val first: String, val count: Int, val stopped: Boolean)

    private val entries: MutableMap<String, Entry> = runCatching {
        Records.gson.fromJson<MutableMap<String, Entry>>(file.readText(), object : TypeToken<MutableMap<String, Entry>>() {}.type)
    }.getOrNull() ?: mutableMapOf()

    /** Count a failure of [id]. STOP: at least [MIN_READS] failures in at least [hours] hours, reported one time. */
    fun failed(id: String, hours: Long): Next {
        val at = now()
        val old = entries[id] ?: Entry(at.toString(), 0, false)
        if (old.stopped) return Next.STOPPED
        val stop = old.count + 1 >= MIN_READS && Duration.between(Instant.parse(old.first), at).toHours() >= hours
        entries[id] = Entry(old.first, old.count + 1, stop)
        // No read goes further back than this.
        entries.values.removeAll { Duration.between(Instant.parse(it.first), at).toDays() > ReadPlan.MAX_READ_DAYS }
        save()
        return if (stop) Next.STOP else Next.AGAIN
    }

    /** The files with an error, also those that the app gave up. */
    fun ids(): Set<String> = entries.keys.toSet()

    fun stopped(id: String): Boolean = entries[id]?.stopped == true

    fun clear(id: String) {
        if (entries.remove(id) != null) save()
    }

    /** Forget each id that starts with [prefix], but not [failing]: those files are good again, or gone. */
    fun clearOthers(prefix: String, failing: Set<String>) {
        if (entries.keys.removeAll { it.startsWith(prefix) && it !in failing }) save()
    }

    private fun save() {
        val tmp = File(file.path + ".tmp")
        tmp.writeText(Records.gson.toJson(entries))
        tmp.renameTo(file)
    }

    private companion object {
        const val MIN_READS = 3
    }
}

/** The files of a training in the SDK result (`PolarExerciseDataTypes`), without the SDK classes. */
object TrainingFiles {
    private val FIELDS = mapOf(
        "EXERCISE_SUMMARY" to ("BASE.BPB" to "exerciseSummary"),
        "ROUTE" to ("ROUTE.BPB" to "route"),
        "ROUTE_GZIP" to ("ROUTE.GZB" to "route"),
        "ROUTE_ADVANCED_FORMAT" to ("ROUTE2.BPB" to "routeAdvanced"),
        "ROUTE_ADVANCED_FORMAT_GZIP" to ("ROUTE2.GZB" to "routeAdvanced"),
        "SAMPLES" to ("SAMPLES.BPB" to "samples"),
        "SAMPLES_GZIP" to ("SAMPLES.GZB" to "samples"),
        "SAMPLES_ADVANCED_FORMAT_GZIP" to ("SAMPLES2.GZB" to "samplesAdvanced"),
    )

    private fun JsonObject.has64(name: String) = get(name)?.takeIf { it.isJsonPrimitive }?.asString?.isNotEmpty() == true

    private fun exercises(session: JsonElement) = session.asJsonObject.getAsJsonArray("exercises")?.map { it.asJsonObject }.orEmpty()

    /** The files that the band listed with a size, but that are not in the result. A summary is always necessary. */
    fun missing(session: JsonElement): List<String> {
        val out = mutableListOf<String>()
        if (!session.asJsonObject.has64("sessionSummary")) out += "TSESS.BPB"
        val exercises = exercises(session)
        if (exercises.none { it.has64("exerciseSummary") }) out += "BASE.BPB"
        for (e in exercises) {
            for (type in e.getAsJsonArray("exerciseDataTypes")?.map { it.asString }.orEmpty()) {
                val (file, field) = FIELDS[type] ?: continue
                if (!e.has64(field) && e.getAsJsonObject("fileSizes")?.get(file)?.asLong != 0L) out += file
            }
        }
        return out.distinct()
    }

    fun hasSamples(session: JsonElement) = exercises(session).any { it.has64("samples") || it.has64("samplesAdvanced") }

    /** The size of all files, as the band gave it in the reference. */
    fun size(session: JsonElement?): Long? =
        runCatching { session?.asJsonObject?.getAsJsonObject("reference")?.get("fileSize")?.asLong }.getOrNull()
}

/** A training on the band: its [path], the [size] of its files, and [load] to get it. */
class TrainingRef(val date: LocalDate, val path: String, val size: Long, val load: suspend () -> Any)

/** The files that the band gives, without the classes of the SDK. The tests have their own band. */
interface BandFiles {
    /** The exact bytes of a file in [BandCleaner.FOLDER]. "": the list of the folder ([AutoEntry.list]). */
    suspend fun autoFile(name: String): ByteArray
    /** The date in a 24/7 file. Throws when the file is not complete. */
    fun autoDate(file: ByteArray): LocalDate
    /** The heart rate and the beat-to-beat data of a 24/7 file, in the form of the SDK. */
    fun autoHr(file: ByteArray): Any
    fun autoPpi(file: ByteArray): List<Any>
    suspend fun trainings(first: LocalDate, last: LocalDate): List<TrainingRef>
    suspend fun sleep(day: LocalDate): Any?
    suspend fun recharge(day: LocalDate): Any?
    suspend fun activity(day: LocalDate): Any?
    suspend fun dayTotals(day: LocalDate): Any?
    suspend fun skinTemperature(day: LocalDate): Any?
}

/**
 * Stores the results of one read of the band, and decides which of them are errors ([SdkFaults]). No SDK classes
 * here, so the unit tests can run it. Rules: docs/phone-app.md, "Hidden read errors".
 */
class BandRead(
    private val outbox: Outbox,
    private val local: LocalStore?,
    private val retries: Retries,
    private val s: SyncSummary,
    private val connected: () -> Boolean,
    private val log: (String) -> Unit,
) {
    /**
     * Read [from]..[today], the newest day first: the nights, the trainings, the 24/7 files ([AutoRead]), and then the
     * activity, the day totals and the skin temperature. The band writes its last data after the start of the sync,
     * thus the small files of today come after the large downloads. When the night of today was not complete at the
     * start, the read asks for it one more time at the end. [progress] gets the days and the kind, for the screen.
     */
    suspend fun days(band: BandFiles, from: LocalDate, today: LocalDate, index: AutoIndex, steps: Steps, progress: (String, String) -> Unit) {
        val fmt = DateTimeFormatter.ofPattern("d MMM", Locale.UK)
        val range = if (from == today) today.format(fmt) else "${from.format(fmt)} – ${today.format(fmt)}"
        val days = generateSequence(today) { it.minusDays(1) }.takeWhile { !it.isBefore(from) }.toList()
        suspend fun one(kind: String, day: LocalDate, fetch: suspend () -> Any?) {
            progress(day.format(fmt), kind)
            take(kind, "$day", fetch)
        }
        /** Sleep first: the recharge that stays belongs to the night that stays. Returns true when both are complete. */
        suspend fun night(day: LocalDate): Boolean {
            var sleep: Any? = null
            var recharge: Any? = null
            one("ble_sleep", day) { band.sleep(day).also { sleep = it } }
            one("ble_nightly_recharge", day) { band.recharge(day).also { recharge = it } }
            return NIGHT_FIELDS.all { nightHas(sleep, it) } && hasContent(recharge?.let(Records.gson::toJsonTree))
        }
        val complete = days.map { night(it) }.first()
        steps.done("nacht")
        progress(range, "ble_training")
        for (ref in files("ble_training", from, today) { band.trainings(from, today) }.orEmpty()) training("${ref.date}_${ref.path.trim('/')}", ref.size, ref.load)
        steps.done("trainingen")
        progress(range, "ble_hr247")
        val found = auto(band, from, today, index) { day, files ->
            steps.done("24/7 ophalen")
            one("ble_hr247", day) { files.map(band::autoHr) }
            one("ble_ppi247", day) { files.flatMap(band::autoPpi) }
            steps.done("24/7 opslaan")
        }
        for (day in days.filter { it !in found }) for (kind in AUTO_KINDS) one(kind, day) { null }
        steps.done("24/7 ophalen")
        for (day in days) {
            one("ble_activity_samples", day) { band.activity(day) }
            one("ble_daily_summary", day) { band.dayTotals(day) }
            one("ble_skin_temp", day) { band.skinTemperature(day) }
        }
        steps.done("dagbestanden")
        if (!complete) {
            val now = night(today)
            steps.done("nacht opnieuw")
            if (now) log("De nacht was pas aan het einde van de uitlezing compleet")
        }
        for (day in days) step("controle $day") { checkDay(day, today) }
    }

    /**
     * The 24/7 files. Returns the days with a file. The two kinds come from the same file, thus an error counts for both.
     */
    private suspend fun auto(band: BandFiles, from: LocalDate, today: LocalDate, index: AutoIndex, onDay: suspend (LocalDate, List<ByteArray>) -> Unit): Set<LocalDate> {
        val read = AutoRead(band, index, onDay)
        val lost = try {
            read.run(from, today)
            null
        } catch (e: Exception) {
            rethrowIfStopped(e) // Android stopped the job
            e
        }
        for (kind in AUTO_KINDS) {
            val bad = read.bad.mapKeys { "$kind:${it.key}" }
            // After an exception, the read did not see each file: the counts of the others stay.
            if (lost == null && connected()) retries.clearOthers("$kind:", bad.keys)
            for ((id, why) in bad) hidden(id, "$kind $from..$today", "${id.substringAfter(':')} $why")
            if (lost != null) {
                // The days stay open (errors > 0): the next read gets them again.
                s.errors++
                log("$kind $from..$today: ${lost.javaClass.simpleName} ${lost.message}")
            }
        }
        s.auto = "${read.downloads} van ${read.listed} 24/7-bestanden, ${read.bytes / 1000} kB" +
            if (read.untimed > 0) ", ${read.untimed} zonder tijd in de lijst" else ""
        return read.days
    }

    /** An error in [block], also too little memory, is an error of the read: the days stay open, and the read goes on. */
    private suspend inline fun step(what: String, block: () -> Unit) {
        try {
            orNoMemory(block)
        } catch (e: Exception) {
            rethrowIfStopped(e)
            s.errors++
            log("$what: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    /** One kind of one day. A partial result is stored too: [BandMerge] keeps what earlier reads gave. */
    suspend fun take(kind: String, key: String, fetch: suspend () -> Any?) = step("$kind $key") {
        val (data, faults) = SdkFaults.watch(fetch)
        if (data != null && !(data is Collection<*> && data.isEmpty())) store(kind, key, Records.gson.toJsonTree(data))
        if (faults.isEmpty()) retries.clear("$kind/$key") else hidden("$kind/$key", "$kind $key", faults.first())
    }

    /** One call for some days (the list of trainings). Null after an error; what came when the SDK hid an error. */
    suspend fun <T> files(kind: String, first: LocalDate, last: LocalDate, fetch: suspend () -> List<T>): List<T>? =
        try {
            val (data, faults) = SdkFaults.watch(fetch)
            // Count each file: its path is the same at each read, but the text of the error and the days are not.
            val files = faults.associateBy { "$kind:${SdkFaults.path(it) ?: "?"}" }
            if (connected()) retries.clearOthers("$kind:", files.keys)
            for ((id, fault) in files) hidden(id, "$kind $first..$last", fault)
            data
        } catch (e: Exception) {
            rethrowIfStopped(e) // Android stopped the job: stop the read, do not count each day as an error
            // The days stay open (errors > 0): the next read gets them again.
            s.errors++
            log("$kind $first..$last: ${e.javaClass.simpleName} ${e.message}")
            null
        }

    /**
     * One training. A training file does not change after the training: read it again only when its [size] changed or
     * when the stored copy is not complete. A training with a missing file is an error and is not stored, until the
     * retries stop: then what the band gave is stored.
     */
    suspend fun training(key: String, size: Long, fetch: suspend () -> Any) {
        val id = "ble_training/$key@$size"
        step("ble_training $key") {
            val stored = local?.data("ble_training", key)
            if (retries.stopped(id) || (TrainingFiles.size(stored) == size && complete(stored))) {
                s.unchanged++
                return
            }
            val (session, faults) = SdkFaults.watch(fetch)
            val tree = Records.gson.toJsonTree(session)
            val missing = TrainingFiles.missing(tree)
            if (missing.isNotEmpty() || faults.isNotEmpty()) {
                hidden(id, "ble_training $key", "onvolledig, mist ${missing.joinToString().ifEmpty { "niets" }}${faults.firstOrNull()?.let { " ($it)" } ?: ""}")
                if (!retries.stopped(id)) return
            } else {
                retries.clear(id)
                if (!TrainingFiles.hasSamples(tree)) log("ble_training $key: geen hartslagmetingen op de Loop voor deze training")
            }
            store("ble_training", key, tree)
        }
    }

    private fun complete(session: JsonElement?) =
        session != null && runCatching { TrainingFiles.missing(session).isEmpty() }.getOrDefault(false)

    private fun store(kind: String, key: String, fresh: JsonElement) {
        // A read after a reset of the band holds less than the copy on the phone: keep both (BandMerge).
        val old = local?.data(kind, key)
        val recharge = kind == "ble_nightly_recharge"
        // [days] reads the night first, thus the local copy holds the night that won.
        val merged = if (recharge) MergeCheck.recharge(local?.data("ble_sleep", key), old, fresh) else MergeCheck.combine(kind, old, fresh)
        local?.put(kind, key, SOURCE, merged)
        // A changed recharge does not hold the one before it: the bucket gets both, and the laptop selects.
        if (outbox.record(kind, key, SOURCE, merged, based = old != null && !recharge)) s.queued++ else s.unchanged++
    }

    /** An error that the SDK hid. It holds the day open, but one bad file does not do so for all time. */
    private fun hidden(id: String, what: String, text: String) {
        // Without a connection, each file fails: that says nothing about this file.
        val next = if (connected()) retries.failed(id, FAULT_HOURS) else Retries.Next.AGAIN
        if (next == Retries.Next.AGAIN) s.errors++
        when (next) {
            Retries.Next.AGAIN -> log("$what: leesfout, de volgende uitlezing probeert het opnieuw: $text")
            Retries.Next.STOP -> log("$what: opgegeven na herhaalde leesfouten: $text")
            Retries.Next.STOPPED -> {}
        }
    }

    /**
     * After the read of a finished [day]: name the kinds that are empty while the heart rate shows that the user wore
     * the band. A recent day stays open for some more reads. A day without the band gives no line.
     */
    fun checkDay(day: LocalDate, today: LocalDate) {
        val store = local ?: return
        if (!day.isBefore(today)) return
        val hours = Days.hr247(store, day).map { it.ts.hour }.distinct().size
        if (hours < WORN_HOURS) return
        val asleep = Days.activity(store, day).filter { it.value == Activity.SLEEP }
            .sumOf { Duration.between(it.start, it.end).toMinutes() }
        val expected = DAY_KINDS.toMutableList()
        if (asleep >= NightWait.MIN_SLEEP_MIN) expected += "ble_sleep"
        if ((Days.night(store, day, withHr = false)?.sleepS ?: 0) >= RECHARGE_SLEEP_S) expected += "ble_nightly_recharge"
        for (kind in expected) {
            val id = "leeg/$kind/$day"
            if (hasContent(store.data(kind, "$day"))) {
                retries.clear(id)
                continue
            }
            when (retries.failed(id, EMPTY_HOURS)) {
                Retries.Next.AGAIN -> {
                    // An older day only comes with the first read of a new install, and that read covers a month.
                    val again = !day.isBefore(today.minusDays(RECENT_DAYS))
                    if (again) s.open++
                    log("$kind $day: leeg, maar de Loop heeft hartslag van $hours uren van die dag" +
                        if (again) ". De volgende uitlezing probeert het opnieuw" else "")
                }
                Retries.Next.STOP -> log("$kind $day: blijft leeg op de Loop, de dag is afgesloten")
                Retries.Next.STOPPED -> {}
            }
        }
    }

    private fun nightHas(sleep: Any?, field: String): Boolean = Records.gson.toJsonTree(sleep).let { nights ->
        nights.isJsonArray && nights.asJsonArray.any { n -> ((n as? JsonObject)?.get("result") as? JsonObject)?.get(field)?.isJsonNull == false }
    }

    /** The SDK gives `[{}]` for a day without activity files. */
    private fun hasContent(data: JsonElement?): Boolean =
        data != null && data.isJsonArray && data.asJsonArray.any { it.isJsonObject && it.asJsonObject.size() > 0 }

    private companion object {
        const val SOURCE = Loop.SDK
        const val FAULT_HOURS = 24L
        const val EMPTY_HOURS = 6L
        /** The heart rate of this many different hours: the user wore the band that day. */
        const val WORN_HOURS = 6
        const val RECENT_DAYS = 2L
        /** The band makes a Nightly Recharge only after enough sleep. */
        const val RECHARGE_SLEEP_S = 4 * 3600L
        /** The band can write the skin temperature of a night later than the night. */
        val NIGHT_FIELDS = listOf("sleepEndTime", "sleepSkinTemperatureResult")
        val AUTO_KINDS = listOf("ble_hr247", "ble_ppi247")
        val DAY_KINDS = listOf("ble_activity_samples", "ble_daily_summary", "ble_skin_temp")
    }
}
