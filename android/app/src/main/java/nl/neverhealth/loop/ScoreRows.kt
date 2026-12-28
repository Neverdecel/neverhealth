package nl.neverhealth.loop

import android.content.Context
import com.google.gson.FieldNamingPolicy
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import java.io.File
import java.io.IOException
import java.time.LocalDate

/**
 * One score row for each date, with the parts and the inputs (docs/scores.md). In JSON the fields have the
 * names of the columns of the laptop's `scores` table, so the laptop can compare the rows one to one.
 */
data class ScoreRow(
    val date: String,
    val method: Int = Scores.METHOD_VERSION,
    val sleep: Int? = null,
    val sleepNeedS: Double? = null,
    val sleepDuration: Double? = null,
    val sleepContinuity: Double? = null,
    val sleepRestoration: Double? = null,
    val sleepRegularity: Double? = null,
    val readiness: Int? = null,
    val readinessNights: Int? = null,
    val readinessR: Double? = null,
    /** Method version 3: fewer than 14 nights, thus an early score (docs/scores.md, "Early Readiness"). */
    val readinessEarly: Boolean? = null,
    val hrvZ: Double? = null,
    val rhrZ: Double? = null,
    val skinZ: Double? = null,
    val respZ: Double? = null,
    /** The input values of the night, so the trends need no band data older than 30 days. */
    val hrvMs: Double? = null,
    val rhrBpm: Double? = null,
    val respRate: Double? = null,
    val skinTempC: Double? = null,
    val asleepS: Double? = null,
    val load: Int? = null,
    val trimp: Double? = null,
    val hrRest: Double? = null,
    val hrMax: Double? = null,
    /**
     * The highest heart rate that a training up to this date showed, 0 without one. Only this value goes to later
     * dates, not the maximum of the settings. Null in a row from before it. Not a column on the laptop.
     */
    val peakHr: Double? = null,
    val sleepLow: Double? = null,
    val sleepHigh: Double? = null,
    val readinessLow: Double? = null,
    val readinessHigh: Double? = null,
    val loadLow: Double? = null,
    val loadHigh: Double? = null,
    // Energy (method version 2)
    val energy: Int? = null,
    val energyLow: Int? = null,
    val physicalLoad: Double? = null,
    val raisedHrMin: Double? = null,
    val restDayHr: Double? = null,
    // Load and Energy (method version 4)
    val activeMetH: Double? = null,
    val hrMetH: Double? = null,
    val hrRaisedLimit: Double? = null,
    // Sleep (method version 5): the Settle part and the settle time T in minutes
    val sleepSettle: Double? = null,
    val settleMin: Double? = null,
    // Stress while still (method version 6): information only
    val stillMin: Double? = null,
    val stressMin: Double? = null,
    val calmHr: Double? = null,
    val calmRmssd: Double? = null,
    /**
     * The still periods of the date: the minute of the day, the heart rate and the RMSSD. The calm level of a later
     * date uses them, so the phone reads only the beat data of the dates that change. Not a column on the laptop.
     */
    val still: List<List<Double>>? = null,
)

/**
 * The score rows of all dates. They stay for all time: the local band copy keeps only 30 days, and the
 * arc and the trends need the history of the scores.
 */
class ScoreStore(val dir: File, private val disk: Disk = Disk()) {
    private val gson: Gson = GsonBuilder().setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES).create()

    /** All rows, without a damaged one. Throws [NotRead]: a row that is there never looks absent. */
    fun all(): Map<LocalDate, ScoreRow> =
        dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty().mapNotNull { f ->
            readOrDamaged { disk.read(f).bufferedReader().use { gson.fromJson(it, ScoreRow::class.java) } }.getOrNull()
        }.associateBy { LocalDate.parse(it.date) }

    /** Store a row. It is on the disk when this returns; an error is an exception, and a complete row stays. */
    @Synchronized
    fun put(row: ScoreRow) = write("${row.date}.json", gson.toJson(row))

    private fun write(name: String, text: String) {
        dir.mkdirs()
        disk.replace(File(dir, name)) { it.write(text.toByteArray()) }
        disk.syncDir(dir)
    }

    /** A row of a backup, or null when it is damaged. */
    fun parse(text: String): ScoreRow? =
        readOrDamaged { gson.fromJson(text, ScoreRow::class.java)!!.also { LocalDate.parse(it.date) } }.getOrNull()

    /**
     * Take in the [rows] of a backup, with the [method] version and the body [key] that they use. [last]: the last day with
     * band data in the backup, which can be a part of a day. A row that is here stays, unless the row of the backup knows
     * more nights before it: a new app calculates its first rows with a short history. Returns the number of rows that came in.
     */
    @Synchronized
    fun restore(rows: List<ScoreRow>, method: Int, key: List<String>, last: LocalDate?): Int {
        val here = all()
        val take = rows.filter { r ->
            val own = here[LocalDate.parse(r.date)] ?: return@filter true
            last != null && LocalDate.parse(r.date) < last && (r.readinessNights ?: 0) > (own.readinessNights ?: 0)
        }
        if (take.isEmpty()) return 0
        // The marks first: after a stop, the next update calculates too much and not too little.
        if (here.isEmpty()) {
            bodyKey = key
            this.method = method
        } else if (method < this.method) this.method = method
        if (last != null) write("restored", maxOf(last, restored ?: last).toString())
        take.forEach(::put)
        return take.size
    }

    /** The rows before this date came from a backup, with more history than this phone has. Null: no backup came in. */
    val restored: LocalDate?
        get() = File(dir, "restored").takeIf(disk::exists)?.readText()?.trim()?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

    /** The JSON tree with the column names, for the outbox. */
    fun tree(row: ScoreRow): JsonObject = gson.toJsonTree(row).asJsonObject

    fun isEmpty() = dir.listFiles { f -> f.name.endsWith(".json") }.isNullOrEmpty()

    /** [BodyData.scoreKey] of the body data that the rows use. Without the line of a base: from an app before the bases. */
    var bodyKey: List<String>
        get() = File(dir, "body").takeIf(disk::exists)?.readLines()?.filter { it.isNotBlank() }.orEmpty()
        set(v) {
            if (v != bodyKey) write("body", v.joinToString("\n"))
        }

    /** The method version of the last calculation of all rows. Rows from before this marker have version 1. */
    var method: Int
        get() = File(dir, "method").takeIf(disk::exists)?.readText()?.trim()?.toIntOrNull() ?: 1
        set(v) {
            if (v != method) write("method", v.toString())
        }
}

object SharedScores {
    @Volatile
    private var instance: ScoreStore? = null

    fun get(ctx: Context): ScoreStore = instance ?: synchronized(this) {
        instance ?: ScoreStore(File(ctx.applicationContext.filesDir, "scores")).also { instance = it }
    }
}

/** Some score rows are not calculated or not stored: the read must keep its days open ([SyncSummary.scores]). */
class ScoresOpen(why: String) : IOException(why)

/** From the local band copy to score rows, with the same rules as `scores.compute` on the laptop. */
object ScoreRows {
    const val KIND = "_phone_scores"
    private const val SOURCE = "neverhealth-app"
    /** Energy uses the 7 nights and the day before a date. */
    private const val REDO_HISTORY_DAYS = 8L

    /** The VO2max of a date, for MET_hr and the physical load (method version 4). */
    fun vo2max(body: BodyValues): Double? = body.vo2Max?.takeIf { it > 3 }

    fun physical(body: BodyValues): Scores.Physical? {
        val rest = body.restingHr ?: return null
        val max = body.maxHr ?: return null
        return if (max > rest && rest > 0) Scores.Physical(rest, max, body.sex == "FEMALE") else null
    }

    /** The trainings that touch [date], also one that started the evening before. */
    fun trainings(store: LocalStore, date: LocalDate): List<Training> {
        val keys = listOf(date.minusDays(1).toString(), date.toString())
        return Days.trainingsOf(store, keys)
            .filter { !it.start.toLocalDate().isAfter(date) && !it.end.toLocalDate().isBefore(date) }
    }

    /**
     * The measured training peaks of the local copy, by start date. A row keeps the highest one (peak_hr),
     * because the local copy keeps only 30 days.
     */
    fun peaks(store: LocalStore): List<Pair<LocalDate, Double>> =
        Days.trainingsOf(store, listOf("")).mapNotNull { t -> t.hrMax?.let { t.start.toLocalDate() to it.toDouble() } }

    /**
     * The resting and maximum heart rate and the sex of [date], or null without them, and the highest measured peak up
     * to it (0 without one). The max rises when a training up to this date showed a higher heart rate. A date without
     * body data also keeps the peak, for the later dates.
     */
    private fun physicalOn(
        body: BodyData,
        date: LocalDate,
        prior: Map<LocalDate, ScoreRow>,
        peaks: List<Pair<LocalDate, Double>>,
    ): Pair<Scores.Physical?, Double> {
        // A row from before peak_hr used only the values of Polar: a max above each of them came from a training.
        val earlier = prior.filterKeys { it.isBefore(date) }.values
            .mapNotNull { it.peakHr ?: it.hrMax?.takeIf { m -> body.highestMax != null && m > body.highestMax } }
        val peak = (earlier + peaks.filter { !it.first.isAfter(date) }.map { it.second }).maxOrNull() ?: 0.0
        return physical(body.on(date))?.let { it.copy(max = maxOf(it.max, peak)) } to peak
    }

    /**
     * [row] with the columns that the body data changes: the heart rate limits, TRIMP, Load and Energy. A date without
     * the values of Polar loses the TRIMP, the limits and the heart rate part of Load, as on the laptop. It uses the
     * daytime resting heart rate and the raised limit of the row. [energy] takes the Readiness values from the rows.
     * Thus the shorter history of the local copy changes no other value.
     */
    private fun redoBody(
        store: LocalStore,
        date: LocalDate,
        row: ScoreRow,
        body: BodyData,
        prior: Map<LocalDate, ScoreRow>,
        energy: Energy.Inputs,
        peaks: List<Pair<LocalDate, Double>>,
    ): ScoreRow {
        val hr = Days.hr247(store, date)
        // The local copy does not have the data of the row: nothing to calculate from.
        if (hr.isEmpty() && (row.hrMax != null || energy.met(date).isEmpty())) return row
        val (p, peak) = if (hr.isEmpty()) null to row.peakHr else physicalOn(body, date, prior, peaks)
        val e = Energy.day(date, energy, p?.max, restHr = row.restDayHr, raisedLimit = row.hrRaisedLimit, vo2max = vo2max(body.on(date)))
        return row.copy(
            trimp = p?.let { Scores.trimp(Scores.daySamples(hr, trainings(store, date)), date, it) },
            hrRest = p?.rest, hrMax = p?.max, peakHr = peak,
            load = e.load?.load, activeMetH = e.load?.activeMetH, hrMetH = e.load?.hrMetH,
            physicalLoad = e.physicalLoad, energy = e.energy, energyLow = e.energyLow,
        )
    }

    /**
     * The score row of [date], or null without a night and without heart rate. [prior] holds the rows before it.
     * [energy]: the Energy inputs. Give one object to all rows of an update: it reads each date one time.
     */
    fun row(
        store: LocalStore,
        date: LocalDate,
        body: BodyData,
        prior: Map<LocalDate, ScoreRow>,
        energy: Energy.Inputs = Energy.inputs(store),
        peaks: List<Pair<LocalDate, Double>> = peaks(store),
    ): ScoreRow? {
        val nights = (0..Scores.WINDOW_DAYS).mapNotNull { Days.night(store, date.minusDays(it), withHr = false) }
            .map(Scores::nightIn).associateBy { it.date }
        val hr = Days.hr247(store, date)
        // Sleep and Energy use the same settle point (method version 5).
        val night = nights[date]?.copy(settleMin = energy.night(date)?.settleMin)
        if (night == null && hr.isEmpty() && energy.met(date).isEmpty()) return null
        var row = ScoreRow(date.toString())
        if (night != null) {
            val hist = Scores.window(nights, date)
            val s = Scores.sleep(night, hist)
            val r = Scores.readiness(night, hist)
            val z = r.inputs.associate { it.name to it.z }
            row = row.copy(
                sleep = s.score, sleepNeedS = s.needS, sleepDuration = s.duration, sleepContinuity = s.continuity,
                sleepRestoration = s.restoration, sleepRegularity = s.regularity, sleepSettle = s.settle,
                settleMin = night.settleMin,
                readiness = r.score, readinessNights = r.nights, readinessR = r.r, readinessEarly = r.early,
                hrvZ = z["hrv"], rhrZ = z["rhr"], skinZ = z["skin"], respZ = z["resp"],
                hrvMs = night.hrvRmssdMs, rhrBpm = night.hrAvg, respRate = night.breathingRate,
                skinTempC = night.skinTempC, asleepS = night.asleepS,
            )
        }
        if (hr.isNotEmpty()) {
            val (p, peak) = physicalOn(body, date, prior, peaks)
            val t = p?.let { Scores.trimp(Scores.daySamples(hr, trainings(store, date)), date, it) }
            row = row.copy(trimp = t, hrRest = p?.rest, hrMax = p?.max, peakHr = peak)
        }
        val e = Energy.day(date, energy, row.hrMax, vo2max = vo2max(body.on(date)))
        row = row.copy(
            energy = e.energy, energyLow = e.energyLow, physicalLoad = e.physicalLoad,
            raisedHrMin = e.raisedHrMin, restDayHr = e.restDayHr, hrRaisedLimit = e.hrRaisedLimit,
            load = e.load?.load, activeMetH = e.load?.activeMetH, hrMetH = e.load?.hrMetH,
        )
        // Stress while still (method version 6): information only.
        val still = Stress.periods(store, date)?.takeIf { it.isNotEmpty() }?.filter { energy.isRest(it.start) }
        val st = Stress.day(still, Stress.before(date) { Stress.fromRow(it, prior[it]?.still) })
        row = row.copy(
            stillMin = st.stillMin, stressMin = st.stressMin, calmHr = st.calmHr, calmRmssd = st.calmRmssd,
            still = still?.let { Stress.toRow(date, it) },
        )
        val hist = Scores.window(prior, date)
        Scores.scoreRange(hist.map { it.sleep })?.let { row = row.copy(sleepLow = it.first, sleepHigh = it.second) }
        Scores.scoreRange(hist.map { it.readiness })?.let { row = row.copy(readinessLow = it.first, readinessHigh = it.second) }
        Scores.scoreRange(hist.map { it.load })?.let { row = row.copy(loadLow = it.first, loadHigh = it.second) }
        return row
    }

    /**
     * True when the screen must call [update] before it shows the rows: the first run, a new method version or new body
     * data. The first start with the bases of Polar and only one base: store the key, and calculate nothing.
     */
    fun due(scores: ScoreStore, body: BodyData): Boolean = synchronized(scores) {
        if (scores.isEmpty() || scores.method < Scores.METHOD_VERSION) return true
        val old = scores.bodyKey
        if (Body.changedFrom(old, body.scoreKey) != null) return true
        if (old != body.scoreKey) scores.bodyKey = body.scoreKey
        false
    }

    /**
     * Calculate the rows from [from] to [today] again, store them and queue the changed ones for upload.
     * Without stored rows (the first run), or after a new method version, start at the oldest date of the local
     * copy. Rows older than the local copy keep their method. Returns the number of changed rows.
     *
     * [body]: the values of Polar and the body settings. When they changed, the rows from the start date of the change
     * get TRIMP, Load and Energy again, also before [from]. Without this, the days between the command on the laptop
     * and the install of the new app keep the old values. Only dates with their full history in the local copy: 22 days back.
     *
     * A day with too little memory or a disk error, or with a row that the disk refuses, keeps its row, and the other days go on. At the
     * end this gives a [ScoresOpen], and the body key and the method version do not change.
     *
     * A row from before the end of a backup that came in ([ScoreStore.restored]) also stays: the local copy has a shorter history.
     *
     * One update at a time: it reads all rows and writes them later, and the screen and the sync worker can call it
     * at the same time. It waits, thus do not call it on the main thread.
     */
    fun update(
        store: LocalStore,
        scores: ScoreStore,
        outbox: Outbox?,
        body: BodyData,
        from: LocalDate,
        today: LocalDate = LocalDate.now(),
    ): Int = alone(scores) {
        val rows = scores.all().toMutableMap()
        val all = rows.isEmpty() || scores.method < Scores.METHOD_VERSION
        val start = if (all) minOf(oldest(store) ?: from, from) else from
        val energy = Energy.inputs(store)
        val peaks = peaks(store)
        var changed = 0
        var open: ScoresOpen? = null
        fun failed(d: LocalDate, e: IOException) {
            if (open == null) open = ScoresOpen("$d: ${e.javaClass.simpleName} ${e.message}")
        }
        fun save(d: LocalDate, make: () -> ScoreRow?) {
            val row = try {
                readOrDamaged(make).getOrThrow()
            } catch (e: NotRead) {
                return failed(d, e)
            }
            if (row == null || row == rows[d]) return
            try {
                orNoMemory {
                    // The outbox first: after an error in [ScoreStore.put], the next update does both again.
                    outbox?.record(KIND, row.date, SOURCE, scores.tree(row))
                    scores.put(row)
                }
            } catch (e: IOException) {
                return failed(d, e)
            }
            rows[d] = row
            changed++
        }
        val redo = Body.changedFrom(scores.bodyKey, body.scoreKey)
        if (!all && redo != null) {
            val stored = Energy.inputs(store) { rows[it]?.readinessR }
            var d = maxOf(redo, today.minusDays(LocalStore.KEEP_DAYS - REDO_HISTORY_DAYS))
            while (d.isBefore(start) && !d.isAfter(today)) {
                rows[d]?.let { old ->
                    save(d) {
                        val row = redoBody(store, d, old, body, rows, stored, peaks)
                        Scores.scoreRange(Scores.window(rows, d).map { it.load })
                            ?.let { row.copy(loadLow = it.first, loadHigh = it.second) } ?: row
                    }
                }
                d = d.plusDays(1)
            }
        }
        var d = start
        val restored = if (all) null else scores.restored
        while (!d.isAfter(today)) {
            if (restored == null || !d.isBefore(restored) || rows[d] == null) save(d) { row(store, d, body, rows, energy, peaks) }
            d = d.plusDays(1)
        }
        open?.let { throw it }
        scores.bodyKey = body.scoreKey
        if (all) scores.method = Scores.METHOD_VERSION
        changed
    }

    private inline fun <T> alone(scores: ScoreStore, block: () -> T): T = synchronized(scores) { orNoMemory(block) }

    private fun oldest(store: LocalStore): LocalDate? =
        listOf("ble_sleep", "ble_hr247").flatMap(store::keys).mapNotNull { runCatching { LocalDate.parse(it.take(10)) }.getOrNull() }.minOrNull()
}
