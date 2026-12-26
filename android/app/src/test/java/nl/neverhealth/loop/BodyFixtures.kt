package nl.neverhealth.loop

import java.time.LocalDate

/** The body data of a person with one snapshot of Polar: the values of [ftu] on all dates. Null: no snapshot. */
fun bodyOf(ftu: Ftu?, settings: List<BodySetting> = emptyList()) = BodyData(
    listOfNotNull(ftu?.let { PolarBase(Body.OLDEST, it.sex, it.restingHr.toDouble(), it.maxHr.toDouble(), it.vo2Max.toDouble()) }),
    settings,
)

fun ScoreRows.vo2max(ftu: Ftu?): Double? = vo2max(bodyOf(ftu).on(LocalDate.MAX.withYear(9999)))

fun ScoreRows.update(
    store: LocalStore, scores: ScoreStore, outbox: Outbox?, ftu: Ftu?, from: LocalDate, today: LocalDate,
    settings: List<BodySetting> = emptyList(),
): Int = update(store, scores, outbox, bodyOf(ftu, settings), from, today)

fun TodayData.load(store: LocalStore, scores: ScoreStore, today: LocalDate, vo2max: Double?): List<DayView> =
    load(store, scores, today, BodyData(listOf(PolarBase(Body.OLDEST, vo2Max = vo2max))))

fun Detail.Companion.load(store: LocalStore, scores: ScoreStore, date: LocalDate, ftu: Ftu?, today: LocalDate): Detail =
    load(store, scores, date, bodyOf(ftu), today)

fun EnergyUsual.load(store: LocalStore, scores: ScoreStore, date: LocalDate, ftu: Ftu?): EnergyUsual.Days =
    load(store, scores, date, bodyOf(ftu))

fun Zones.Companion.of(rows: Map<LocalDate, ScoreRow>, ftu: Ftu, baseMax: Int = ftu.maxHr): Zones =
    of(rows, bodyOf(ftu).on(LocalDate.of(2026, 11, 10)), baseMax.toDouble())
