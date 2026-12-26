package nl.neverhealth.loop

import java.time.LocalDate

/**
 * One setting of `neverhealth body` on the laptop. A field that is null keeps the earlier value. [from]: the first
 * date (YYYY-MM-DD) on which the values apply.
 */
data class BodySetting(
    val from: String,
    val sex: String? = null,
    val birthDate: String? = null,
    val heightCm: Float? = null,
    val weightKg: Float? = null,
    val maxHr: Int? = null,
)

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

/** All body data of the scores: the bases of Polar and the settings of `neverhealth body`, each with its start date. */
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

    fun on(base: BodyValues, settings: List<BodySetting>, date: LocalDate): BodyValues =
        settings.sortedBy { it.from }.filter { it.from <= date.toString() }.fold(base) { v, s ->
            v.copy(sex = s.sex ?: v.sex, maxHr = s.maxHr?.toDouble() ?: v.maxHr)
        }

    fun on(base: Ftu, settings: List<BodySetting>, date: LocalDate): Ftu =
        settings.sortedBy { it.from }.filter { it.from <= date.toString() }.fold(base) { f, s ->
            f.copy(
                sex = s.sex ?: f.sex, birthDate = s.birthDate ?: f.birthDate, heightCm = s.heightCm ?: f.heightCm,
                weightKg = s.weightKg ?: f.weightKg, maxHr = s.maxHr ?: f.maxHr,
            )
        }

    /** The part of the settings that changes a score: one line for each start date, sex and maximum. */
    fun scoreKey(settings: List<BodySetting>): List<String> =
        settings.filter { it.sex != null || it.maxHr != null }.map { "${it.from} ${it.sex} ${it.maxHr}" }.sorted()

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
