package nl.neverhealth.loop

import android.content.Context
import com.google.gson.FieldNamingPolicy
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import java.io.File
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
class ScoreStore(private val dir: File) {
    private val gson: Gson = GsonBuilder().setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES).create()

    fun all(): Map<LocalDate, ScoreRow> =
        dir.listFiles { f -> f.name.endsWith(".json") }.orEmpty().mapNotNull { f ->
            runCatching { gson.fromJson(f.readText(), ScoreRow::class.java) }.getOrNull()
        }.associateBy { LocalDate.parse(it.date) }

    @Synchronized
    fun put(row: ScoreRow) {
        dir.mkdirs()
        val tmp = File(dir, "${row.date}.json.tmp")
        tmp.writeText(gson.toJson(row))
        tmp.renameTo(File(dir, "${row.date}.json"))
    }

    /** The JSON tree with the column names, for the outbox. */
    fun tree(row: ScoreRow): JsonObject = gson.toJsonTree(row).asJsonObject

    fun isEmpty() = dir.listFiles { f -> f.name.endsWith(".json") }.isNullOrEmpty()

    /** [Body.scoreKey] of the settings that the rows use. */
    var bodyKey: List<String>
        get() = File(dir, "body").takeIf { it.exists() }?.readLines()?.filter { it.isNotBlank() }.orEmpty()
        set(v) {
            dir.mkdirs()
            File(dir, "body").writeText(v.joinToString("\n"))
        }

    /** The method version of the last calculation of all rows. Rows from before this marker have version 1. */
    var method: Int
        get() = File(dir, "method").takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull() ?: 1
        set(v) {
            dir.mkdirs()
            File(dir, "method").writeText(v.toString())
        }
}

object SharedScores {
    @Volatile
    private var instance: ScoreStore? = null

    fun get(ctx: Context): ScoreStore = instance ?: synchronized(this) {
        instance ?: ScoreStore(File(ctx.applicationContext.filesDir, "scores")).also { instance = it }
    }
}

/** From the local band copy to score rows, with the same rules as `scores.compute` on the laptop. */
object ScoreRows {
    const val KIND = "_phone_scores"
    private const val SOURCE = "neverhealth-app"
    /** Energy uses the 7 nights and the day before a date. */
    private const val REDO_HISTORY_DAYS = 8L

    /** The VO2max of the settings, for MET_hr and the physical load (method version 4). */
    fun vo2max(ftu: Ftu?): Double? = ftu?.vo2Max?.takeIf { it > 3 }?.toDouble()

    fun physical(ftu: Ftu?): Scores.Physical? =
        ftu?.takeIf { it.maxHr > it.restingHr && it.restingHr > 0 }
            ?.let { Scores.Physical(it.restingHr.toDouble(), it.maxHr.toDouble(), it.sex == "FEMALE") }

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
     * The resting and maximum heart rate and the sex of [date], and the highest measured peak up to it (0 without
     * one), or null without body data. The max rises when a training up to this date showed a higher heart rate.
     * [ftu]: the values of Polar.
     */
    private fun physicalOn(
        ftu: Ftu?,
        settings: List<BodySetting>,
        date: LocalDate,
        prior: Map<LocalDate, ScoreRow>,
        peaks: List<Pair<LocalDate, Double>>,
    ): Pair<Scores.Physical, Double>? {
        if (ftu == null) return null
        val now = physical(Body.on(ftu, settings, date)) ?: return null
        // A row from before peak_hr used only [ftu]: a higher max in it came from a training.
        val earlier = prior.filterKeys { it.isBefore(date) }.values
            .mapNotNull { it.peakHr ?: it.hrMax?.takeIf { m -> m > ftu.maxHr } }
        val peak = (earlier + peaks.filter { !it.first.isAfter(date) }.map { it.second }).maxOrNull() ?: 0.0
        return now.copy(max = maxOf(now.max, peak)) to peak
    }

    /**
     * [row] with the columns that a body setting changes: TRIMP, Load and Energy. It uses the resting heart rate
     * and the raised limit of the row. [energy] takes the Readiness values from the rows. Thus the shorter history
     * of the local copy changes no other value.
     */
    private fun redoBody(
        store: LocalStore,
        date: LocalDate,
        row: ScoreRow,
        ftu: Ftu,
        settings: List<BodySetting>,
        prior: Map<LocalDate, ScoreRow>,
        energy: Energy.Inputs,
        vo2max: Double?,
        peaks: List<Pair<LocalDate, Double>>,
    ): ScoreRow {
        val hr = Days.hr247(store, date)
        if (row.hrMax == null || hr.isEmpty()) return row
        val (p, peak) = physicalOn(ftu, settings, date, prior, peaks) ?: return row
        val e = Energy.day(date, energy, p.max, restHr = row.restDayHr, raisedLimit = row.hrRaisedLimit, vo2max = vo2max)
        return row.copy(
            trimp = Scores.trimp(Scores.daySamples(hr, trainings(store, date)), date, p), hrMax = p.max, peakHr = peak,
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
        ftu: Ftu?,
        prior: Map<LocalDate, ScoreRow>,
        energy: Energy.Inputs = Energy.inputs(store),
        vo2max: Double? = null,
        settings: List<BodySetting> = emptyList(),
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
        val body = if (hr.isNotEmpty()) physicalOn(ftu, settings, date, prior, peaks) else null
        if (body != null) {
            val (p, peak) = body
            val t = Scores.trimp(Scores.daySamples(hr, trainings(store, date)), date, p)
            row = row.copy(trimp = t, hrRest = p.rest, hrMax = p.max, peakHr = peak)
        }
        val e = Energy.day(date, energy, row.hrMax, vo2max = vo2max)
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
     * Calculate the rows from [from] to [today] again, store them and queue the changed ones for upload.
     * Without stored rows (the first run), or after a new method version, start at the oldest date of the local
     * copy. Rows older than the local copy keep their method. Returns the number of changed rows.
     *
     * [settings]: the body settings. When they changed, the rows from their start date get TRIMP, Load and Energy
     * again, also before [from]. Without this, the days between the command on the laptop and the install of the
     * new app keep the old values. Only dates with their full history in the local copy: 22 days back.
     *
     * One update at a time: it reads all rows and writes them later, and the screen and the sync worker can call it
     * at the same time. It waits, thus do not call it on the main thread.
     */
    fun update(
        store: LocalStore,
        scores: ScoreStore,
        outbox: Outbox?,
        ftu: Ftu?,
        from: LocalDate,
        today: LocalDate = LocalDate.now(),
        settings: List<BodySetting> = emptyList(),
    ): Int = synchronized(scores) {
        val rows = scores.all().toMutableMap()
        val all = rows.isEmpty() || scores.method < Scores.METHOD_VERSION
        val start = if (all) minOf(oldest(store) ?: from, from) else from
        val vo2 = vo2max(ftu)
        val energy = Energy.inputs(store)
        val peaks = peaks(store)
        val bodyKey = Body.scoreKey(settings)
        var changed = 0
        fun save(d: LocalDate, row: ScoreRow?) {
            if (row == null || row == rows[d]) return
            rows[d] = row
            scores.put(row)
            outbox?.record(KIND, row.date, SOURCE, scores.tree(row))
            changed++
        }
        val redo = Body.changedFrom(scores.bodyKey, bodyKey)
        if (!all && redo != null && ftu != null) {
            val stored = Energy.inputs(store) { rows[it]?.readinessR }
            var d = maxOf(redo, today.minusDays(LocalStore.KEEP_DAYS - REDO_HISTORY_DAYS))
            while (d.isBefore(start) && !d.isAfter(today)) {
                rows[d]?.let { old ->
                    var row = redoBody(store, d, old, ftu, settings, rows, stored, vo2, peaks)
                    Scores.scoreRange(Scores.window(rows, d).map { it.load })
                        ?.let { row = row.copy(loadLow = it.first, loadHigh = it.second) }
                    save(d, row)
                }
                d = d.plusDays(1)
            }
        }
        var d = start
        while (!d.isAfter(today)) {
            save(d, row(store, d, ftu, rows, energy, vo2, settings, peaks))
            d = d.plusDays(1)
        }
        scores.bodyKey = bodyKey
        if (all) scores.method = Scores.METHOD_VERSION
        changed
    }

    private fun oldest(store: LocalStore): LocalDate? =
        listOf("ble_sleep", "ble_hr247").flatMap(store::keys).mapNotNull { runCatching { LocalDate.parse(it.take(10)) }.getOrNull() }.minOrNull()
}
