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

/** The body values of a date (docs/scores.md, "Body settings"). The same rule as body.py on the laptop. */
object Body {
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

    /** The first start date of the lines that differ between two [scoreKey] lists, or null without a difference. */
    fun changedFrom(old: List<String>, new: List<String>): LocalDate? =
        ((old - new.toSet()) + (new - old.toSet())).minOfOrNull { it.take(10) }?.let(LocalDate::parse)
}
