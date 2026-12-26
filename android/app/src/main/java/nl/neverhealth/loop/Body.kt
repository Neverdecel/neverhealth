package nl.neverhealth.loop

import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlin.math.roundToInt

/**
 * One change of the body values, in the app (BodyStore.kt) or with `neverhealth body` on the laptop. A field that is
 * null keeps the earlier value. [from]: the first date (YYYY-MM-DD) on which the values apply. [written]: the time of
 * the change; of two changes with one start date, the last written one wins. [estimated]: the fields of this change
 * that the app estimated.
 */
data class BodySetting(
    val from: String,
    val sex: String? = null,
    val birthDate: String? = null,
    val heightCm: Float? = null,
    val weightKg: Float? = null,
    val maxHr: Int? = null,
    val restingHr: Int? = null,
    val vo2Max: Int? = null,
    val estimated: List<String>? = null,
    val written: String? = null,
) {
    /** The names of the fields that this change sets. */
    fun fields(): Set<String> = listOf(
        "sex" to sex, "birthDate" to birthDate, "heightCm" to heightCm, "weightKg" to weightKg,
        "maxHr" to maxHr, "restingHr" to restingHr, "vo2Max" to vo2Max,
    ).filter { it.second != null }.map { it.first }.toSet()

    /** This change on top of the [older] one. */
    fun over(older: BodySetting) = BodySetting(
        from, sex ?: older.sex, birthDate ?: older.birthDate, heightCm ?: older.heightCm, weightKg ?: older.weightKg,
        maxHr ?: older.maxHr, restingHr ?: older.restingHr, vo2Max ?: older.vo2Max,
        (older.estimated.orEmpty() - fields() + estimated.orEmpty()).distinct(), written,
    )

    /** A record from before [written] counts as the oldest one of its date. */
    fun writtenAt(): Instant = written?.let { runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull() } ?: Instant.MIN
}

/**
 * The values of Polar that change a score, from [from] (YYYY-MM-DD) on. `neverhealth phone-setup` writes one for each
 * change. Null: Polar did not give the value.
 */
data class PolarBase(
    val from: String,
    val sex: String? = null,
    val restingHr: Double? = null,
    val maxHr: Double? = null,
    val vo2Max: Double? = null,
)

/** The body values that the scores of one date use. Null: no value, for that part of the scores. */
data class BodyValues(val sex: String?, val restingHr: Double?, val maxHr: Double?, val vo2Max: Double?)

/** All body data of the scores: the bases of Polar and the changes of the user, each with its start date. */
class BodyData(polar: List<PolarBase>, val settings: List<BodySetting> = emptyList()) {
    /** Only the bases that change a value. The first one applies to all earlier dates. */
    private val bases: List<PolarBase> = polar.map { it.from }.distinct().sorted().ifEmpty { listOf(Body.OLDEST) }
        .map { from -> Body.baseOn(polar, LocalDate.parse(from)).let { PolarBase(from, it.sex, it.restingHr, it.maxHr, it.vo2Max) } }
        .fold(emptyList()) { out, b ->
            val last = out.lastOrNull()
            if (last == null) listOf(b.copy(from = Body.OLDEST)) else if (last.copy(from = b.from) == b) out else out + b
        }

    /** The highest maximum of Polar: a higher heart rate in an old score row comes from a training. */
    val highestMax: Double? = bases.mapNotNull { it.maxHr }.maxOrNull()

    /** The values of [date]: the base, then the settings. */
    fun on(date: LocalDate): BodyValues = Body.on(Body.baseOn(bases, date), settings, date)

    /** The names of the values of [date] that the app estimated. */
    fun estimatedOn(date: LocalDate): Set<String> = Body.sum(settings, date)?.estimated.orEmpty().toSet()

    /** What changes a score: one line for each base, and [Body.scoreKey] of the settings. */
    val scoreKey: List<String> =
        bases.map { "${it.from} ${Body.BASE} ${it.sex} ${it.restingHr} ${it.maxHr} ${it.vo2Max}" } + Body.scoreKey(settings)
}

/** The body values of a date (docs/scores.md, "Body settings"). The same rules as body.py on the laptop. */
object Body {
    /** The start date of the first base. */
    const val OLDEST = "0001-01-01"
    /** The mark of the line of a base in [BodyData.scoreKey]. */
    const val BASE = "base"

    /**
     * The base of [date] from the values of Polar, in any order (docs/scores.md, "The Polar snapshots"). Only the very
     * first one also applies to the dates before it. The heart rates and the sex come together from the newest one
     * with both heart rates. The VO2max comes from the newest one that has it.
     */
    fun baseOn(polar: List<PolarBase>, date: LocalDate): BodyValues {
        val sorted = polar.sortedBy { it.from }
        val until = maxOf(date.toString(), sorted.firstOrNull()?.from.orEmpty())
        val known = sorted.filter { it.from <= until }
        val hearts = known.lastOrNull { it.restingHr != null && it.maxHr != null }
        return BodyValues(hearts?.sex, hearts?.restingHr, hearts?.maxHr, known.lastOrNull { it.vo2Max != null }?.vo2Max)
    }

    /** In the order in which the changes apply: a later start date wins, then the last written one. */
    private fun inOrder(settings: List<BodySetting>) = settings.sortedWith(compareBy({ it.from }, { it.writtenAt() }))

    /** All changes up to [date] as one, or null without one. */
    fun sum(settings: List<BodySetting>, date: LocalDate): BodySetting? =
        inOrder(settings).filter { it.from <= date.toString() }.reduceOrNull { old, new -> new.over(old) }

    fun on(base: BodyValues, settings: List<BodySetting>, date: LocalDate): BodyValues = sum(settings, date)?.let { s ->
        BodyValues(s.sex ?: base.sex, s.restingHr?.toDouble() ?: base.restingHr, s.maxHr?.toDouble() ?: base.maxHr,
            s.vo2Max?.toDouble() ?: base.vo2Max)
    } ?: base

    fun on(base: Ftu, settings: List<BodySetting>, date: LocalDate): Ftu = sum(settings, date)?.let { s ->
        base.copy(
            sex = s.sex ?: base.sex, birthDate = s.birthDate ?: base.birthDate, heightCm = s.heightCm ?: base.heightCm,
            weightKg = s.weightKg ?: base.weightKg, maxHr = s.maxHr ?: base.maxHr, restingHr = s.restingHr ?: base.restingHr,
            vo2Max = s.vo2Max ?: base.vo2Max,
        )
    } ?: base

    /**
     * The day on which the user gave the first values in the app, or null. Only when nothing else gave a value from a
     * later date: a setting of the laptop always has its own date. Then a correction for all days has no effect.
     */
    fun firstDay(settings: List<BodySetting>, zone: ZoneId = ZoneId.systemDefault()): LocalDate? =
        settings.takeIf { l -> l.isNotEmpty() && l.all { it.from == OLDEST && it.writtenAt() != Instant.MIN } }
            ?.minOf { it.writtenAt() }?.atZone(zone)?.toLocalDate()

    /**
     * The part of the settings that changes a score: one line for each start date. The changes of one date are one
     * line, so that a value that the user sets back on the same day is also a difference.
     */
    fun scoreKey(settings: List<BodySetting>): List<String> =
        inOrder(settings).groupBy { it.from }.values.map { day -> day.reduce { old, new -> new.over(old) } }
            .filter { it.sex != null || it.maxHr != null || it.restingHr != null || it.vo2Max != null }
            // The two last values only when they are there: the line of an app from before them stays the same.
            .map { "${it.from} ${it.sex} ${it.maxHr}" + if (it.restingHr != null || it.vo2Max != null) " ${it.restingHr} ${it.vo2Max}" else "" }

    // ── Estimates (docs/scores.md, "Estimated values") ──────────────────────

    /** The equations are for these ages. */
    val ESTIMATE_AGES = 20..79
    const val RESTING_HR = 60

    fun age(birthDate: LocalDate, today: LocalDate): Int = java.time.Period.between(birthDate, today).years

    /** Tanaka et al. 2001. Null outside [ESTIMATE_AGES]. */
    fun estimateMaxHr(age: Int): Int? = if (age in ESTIMATE_AGES) (208 - 0.7 * age).roundToInt() else null

    /** Myers et al. 2017. Null outside [ESTIMATE_AGES], and outside the values that the Loop accepts. */
    fun estimateVo2max(age: Int, female: Boolean, weightKg: Float): Int? =
        if (age !in ESTIMATE_AGES) null
        else (79.9 - 0.39 * age - (if (female) 13.7 else 0.0) - 0.28 * weightKg).roundToInt().takeIf { it in 10..95 }

    /**
     * The first start date of the lines that differ between two [BodyData.scoreKey] lists, or null without a
     * difference. A key from before the bases does not tell which base the rows used. With one base, the rows then
     * stay as they are. With more, they start again from the first one.
     */
    fun changedFrom(old: List<String>, new: List<String>): LocalDate? {
        fun isBase(line: String) = line.split(" ").getOrNull(1) == BASE
        val now = if (old.none(::isBase) && new.count(::isBase) <= 1) new.filterNot(::isBase) else new
        return ((old - now.toSet()) + (now - old.toSet())).minOfOrNull { it.take(10) }?.let(LocalDate::parse)
    }
}
