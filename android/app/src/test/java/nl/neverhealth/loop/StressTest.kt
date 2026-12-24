package nl.neverhealth.loop

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** The shared cases in tests/fixtures/scores/stress/: the same expected values as tests/test_stress.py. */
class StressTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val dir = File(System.getProperty("nh.scoreCases") ?: "../../tests/fixtures/scores", "stress")

    private fun case(name: String): JsonObject = JsonParser.parseString(File(dir, "$name.json").readText()).asJsonObject

    private fun t(e: JsonElement): LocalDateTime = LocalDateTime.parse(e.asString)

    private fun beats(c: JsonObject): List<Stress.Beat> = c["beats"].asJsonArray.map { it.asJsonArray }.map {
        Stress.Beat(t(it[0]), it[1].asDouble, it[2].asDouble, it[3].asBoolean, it[4].asBoolean)
    }

    private fun checkPeriods(c: JsonObject, got: List<Stress.Period>) {
        val want = c["expect"].asJsonObject["periods"].asJsonArray.map { it.asJsonArray }
        assertEquals(want.map { t(it[0]) }, got.map { it.start })
        for ((p, w) in got.zip(want)) {
            assertEquals(w[1].asDouble, p.hr, 1e-9)
            assertEquals(w[2].asDouble, p.rmssd, 1e-9)
        }
    }

    @Test
    fun periods() {
        val c = case("periods")
        checkPeriods(c, Stress.periods(beats(c)))
    }

    /** The same beats as a ble_ppi247 record of the band, read as a stream. */
    @Test
    fun recordOfTheBand() {
        val c = case("periods")
        val d = LocalDate.parse(c["date"].asString)
        // A new block where a beat does not start at the end of the beat before it.
        val blocks = mutableListOf<MutableList<Stress.Beat>>()
        for (b in beats(c)) {
            val last = blocks.lastOrNull()?.last()
            if (last != null && last.ts.plusNanos(Math.round(last.ppiMs * 1e6)) == b.ts) blocks.last().add(b) else blocks.add(mutableListOf(b))
        }
        val data = JsonArray()
        for (bl in blocks) {
            val samples = JsonObject().apply {
                add("ppiErrorEstimateList", JsonArray().apply { bl.forEach { add(it.errorMs!!.toInt()) } })
                add("ppiValueList", JsonArray().apply { bl.forEach { add(it.ppiMs.toInt()) } })
                addProperty("startTime", bl.first().ts.format(DateTimeFormatter.ofPattern("HH:mm:ss.SSS")))
                add("statusList", JsonArray().apply {
                    bl.forEach {
                        add(JsonObject().apply {
                            addProperty("intervalStatus", if (it.offline == true) "INTERVAL_DENOTES_OFFLINE_PERIOD" else "INTERVAL_IS_ONLINE")
                            addProperty("movement", "MOVING_DETECTED")
                            addProperty("skinContact", if (it.skin == true) "SKIN_CONTACT_DETECTED" else "NO_SKIN_CONTACT_DETECTED")
                        })
                    }
                })
                addProperty("triggerType", "TRIGGER_TYPE_AUTOMATIC")
            }
            data.add(JsonObject().apply {
                addProperty("date", d.toString())
                add("samples", samples)
            })
        }
        val store = LocalStore(tmp.newFolder()) { d }
        store.put("ble_ppi247", d.toString(), "test", data)
        checkPeriods(c, Stress.periods(store, d)!!)
        assertNull(Stress.periods(store, d.plusDays(1)))
    }

    private fun day(name: String) {
        val c = case(name)
        val d = LocalDate.parse(c["date"].asString)
        val still = c["still"].asJsonObject.entrySet().associate { (k, v) ->
            LocalDate.parse(k) to v.asJsonArray.map { it.asJsonArray }.map { Stress.Period(t(it[0]), it[1].asDouble, it[2].asDouble) }
        }
        val r = Stress.day(still[d], Stress.before(d) { still[it].orEmpty() })
        val exp = c["expect"].asJsonObject
        for ((key, got) in listOf("calm_hr" to r.calmHr, "calm_rmssd" to r.calmRmssd, "still_min" to r.stillMin, "stress_min" to r.stressMin)) {
            val want = exp[key]
            if (want.isJsonNull) assertNull("$name $key", got) else assertEquals("$name $key", want.asDouble, got!!, 1e-9)
        }
        assertEquals(name, exp["stress"].asJsonArray.map { t(it) }, r.stress)
    }

    @Test
    fun calmLevelAndStress() = day("day")

    @Test
    fun tooFewStillPeriods() = day("few")

    @Test
    fun noBeatDataGivesNoValues() {
        val r = Stress.day(null, emptyList())
        assertEquals(Stress.Result(), r)
    }

    /** The calm level of a later date uses the still periods of the stored row: they must come back exactly. */
    @Test
    fun stillPeriodsSurviveTheScoreRow() {
        val d = LocalDate.of(2026, 3, 9)
        val periods = listOf(Stress.Period(d.atTime(10, 0), 60000 / 813.0, 41.98765432123), Stress.Period(d.atTime(23, 55), 62.0, 0.1 + 0.2))
        val scores = ScoreStore(tmp.newFolder())
        scores.put(ScoreRow(d.toString(), stillMin = 10.0, calmHr = 60.0, calmRmssd = 60.0, still = Stress.toRow(d, periods)))
        val back = scores.all().getValue(d)
        assertEquals(periods, Stress.fromRow(d, back.still))
        // Stress: a heart rate above 65 and an RMSSD below 48. 10:00 is stress (73.8 bpm, 42 ms). 23:55 is not (62 bpm).
        assertEquals(listOf(d.atTime(10, 0)), Stress.marks(back))
    }
}
