package nl.neverhealth.loop

import java.time.LocalDate

/** Three invented bad nights and an invented note, for the screen "Unusual periods". */
object DemoPeriods {
    /** [rows] with a cold, 5 weeks before [day]: the graphs of the last month do not show these nights. */
    fun withCold(rows: Map<LocalDate, ScoreRow>, day: LocalDate): Map<LocalDate, ScoreRow> = rows + listOf(
        Triple(36, 38.0, 63.0) to 16.1, Triple(35, 31.0, 68.0) to 17.0, Triple(34, 36.0, 64.0) to 15.9,
    ).mapNotNull { (night, breathing) ->
        val d = day.minusDays(night.first.toLong())
        rows[d]?.let { d to it.copy(hrvMs = night.second, rhrBpm = night.third, respRate = breathing, skinTempC = 35.2, sleep = 54) }
    }

    fun state(rows: Map<LocalDate, ScoreRow>, day: LocalDate) = PeriodsState.of(day, withCold(rows, day),
        listOf(PhoneNote("demo", day.minusDays(36), day.minusDays(34), "A cold, with a fever on the second day", listOf(NoteTag.ILL.tag))))
}
