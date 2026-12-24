package nl.neverhealth.loop

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime

/** The shared Energy cases in tests/fixtures/scores/energy/: the same expected values as tests/test_energy.py. */
class EnergyTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val cases: List<File> =
        File(System.getProperty("nh.scoreCases") ?: "../../tests/fixtures/scores", "energy")
            .listFiles { f -> f.name.endsWith(".json") }.orEmpty().sortedBy { it.name }

    private fun t(e: JsonElement): LocalDateTime = LocalDateTime.parse(e.asString)

    private fun activity(s: String) = runCatching { Activity.valueOf(s) }.getOrDefault(Activity.UNKNOWN)

    /** The inputs of a case, by date, as the phone reads its local copy. */
    private fun inputs(c: JsonObject): Energy.Inputs {
        val nights = c["nights"].asJsonArray.map { it.asJsonObject }.associate { n ->
            val d = LocalDate.parse(n["date"].asString)
            d to Energy.Night(d, t(n["start"]), t(n["end"]), n["asleep"].asJsonArray.map { a -> t(a.asJsonArray[0]) to t(a.asJsonArray[1]) })
        }
        val spans = c["activity"].asJsonArray.map { it.asJsonArray }.map { Span(t(it[0]), t(it[1]), activity(it[2].asString)) }
        val samples = c["samples"].asJsonArray.map { it.asJsonArray }.map { HrPoint(t(it[0]), it[1].asFloat) }
            .sortedWith(compareBy({ it.ts }, { it.bpm }))
        val trainings = c["trainings"].asJsonArray.map { it.asJsonArray }.map { t(it[0]) to t(it[1]) }
        val met = (c["met"]?.asJsonArray?.toList() ?: emptyList()).map { it.asJsonArray }.map { MetSample(t(it[0]), it[1].asDouble) }
            .sortedWith(compareBy({ it.ts }, { it.met }))
        return Energy.Inputs(
            recorded = { nights[it] },
            activityOf = { d -> spans.filter { it.start.toLocalDate() == d } },
            samplesOf = { d -> samples.filter { it.ts.toLocalDate() == d } },
            trainingsOf = { d -> trainings.filter { !it.first.toLocalDate().isAfter(d) && !it.second.toLocalDate().isBefore(d) } },
            readinessOf = { d -> c["readiness_r"]?.asJsonObject?.get(d.toString())?.asDouble },
            metOf = { d -> met.filter { it.ts.toLocalDate() == d } },
        )
    }

    private fun near(msg: String, want: JsonElement?, got: Double?) {
        if (want == null || want.isJsonNull) assertNull(msg, got) else assertEquals(msg, want.asDouble, got!!, 1e-9)
    }

    private fun int(e: JsonElement): Int? = if (e.isJsonNull) null else e.asInt

    /** docs/scores.md, "Short wake periods": which minutes drain, fill and do not fill. As test_energy.py. */
    @Test
    fun shortWakePeriods() {
        val file = File(System.getProperty("nh.scoreCases") ?: "../../tests/fixtures/scores", "wake/nights.json")
        for (c in JsonParser.parseString(file.readText()).asJsonArray.map { it.asJsonObject }) {
            val name = c["name"].asString
            val d = LocalDate.parse(c["date"].asString)
            val start = d.atTime(2, 0)
            val minutes = c["minutes"].asInt
            val end = start.plusMinutes(minutes.toLong())
            // A case with sleep phases goes through the parser of the band record.
            val night = c["phases"]?.asJsonArray?.let { phases ->
                val json = phases.joinToString(",") { """{"secondsFromSleepStart":${it.asJsonArray[0]},"state":${it.asJsonArray[1]}}""" }
                val store = LocalStore(tmp.newFolder()) { d }
                store.raw("ble_sleep", "$d", """[{"date":"$d","result":{"sleepResultDate":"$d","sleepStartTime":"${start}:00+01:00",
                    "sleepEndTime":"${end}:00+01:00","sleepWakePhases":[$json]}}]""")
                Energy.inputs(store).night(d)!!
            } ?: Energy.Night(d, start, end, c["asleep"].asJsonArray.map {
                start.plusSeconds(it.asJsonArray[0].asLong) to start.plusSeconds(it.asJsonArray[1].asLong)
            })
            // Awake for 4 hours before the night, thus the reservoir is not full.
            val points = Energy.curve(start.minusHours(4), listOf(night), end)
            val i = points.indexOfFirst { it.ts == start }
            val awake = mutableListOf<Int>()
            val noFill = mutableListOf<Int>()
            for (n in 0 until minutes) {
                val step = (points[i + n].reservoir - points[i + n - 1].reservoir) * Energy.RC / 100
                if (points[i + n].awake) {
                    awake.add(n)
                    assertEquals("$name drain at $n", -0.5, step, 1e-9)
                } else if (kotlin.math.abs(step) < 1e-9) noFill.add(n) else assertTrue("$name fill at $n", step > 0)
            }
            assertEquals("$name awake", c["awake"].asJsonArray.map { it.asInt }, awake)
            assertEquals("$name no_fill", c["no_fill"].asJsonArray.map { it.asInt }, noFill)
        }
    }

    @Test
    fun sharedCases() {
        assertTrue("no Energy cases found", cases.size >= 4)
        for (file in cases) {
            val c = JsonParser.parseString(file.readText()).asJsonObject
            val name = file.nameWithoutExtension
            val d = LocalDate.parse(c["date"].asString)
            val exp = c["expect"].asJsonObject
            val inp = inputs(c)
            val r = Energy.day(d, inp, c["hr_max"].asDouble, vo2max = c["vo2max"]?.asDouble)
            assertEquals("$name energy", int(exp["energy"]), r.energy)
            assertEquals("$name energy_low", int(exp["energy_low"]), r.energyLow)
            near("$name physical_load", exp["physical_load"], r.physicalLoad)
            near("$name raised_hr_min", exp["raised_hr_min"], r.raisedHrMin)
            near("$name rest_day_hr", exp["rest_day_hr"], r.restDayHr)
            exp["hr_raised_limit"]?.let { near("$name hr_raised_limit", it, r.hrRaisedLimit) }
            exp["load"]?.let { assertEquals("$name load", int(it), r.load?.load) }
            exp["active_met_h"]?.let { near("$name active_met_h", it, r.load?.activeMetH) }
            exp["hr_met_h"]?.let { near("$name hr_met_h", it, r.load?.hrMetH) }
            val byTs = r.curve.associate { it.ts to it.energy }
            for ((ts, want) in exp["at"].asJsonObject.entrySet()) near("$name at $ts", want, byTs[LocalDateTime.parse(ts)])
            exp["settle"]?.let { want ->
                val n = inp.night(d)
                assertNotNull(name, n)
                assertEquals("$name settle", t(want), n!!.settle)
            }
            exp["night"]?.asJsonArray?.let { want ->
                val n = inp.night(d)
                assertNotNull(name, n)
                assertEquals(name, listOf(t(want[0]), t(want[1])), listOf(n!!.start, n.end))
            }
        }
    }

    @Test
    fun mawtAsPublished() {
        val got = listOf(0.2, 0.25, 0.3, 0.4, 0.5, 0.7).map { Math.round(Energy.mawt(it) * 100) / 100.0 }
        assertEquals(listOf(9.98, 7.85, 6.17, 3.81, 2.36, 0.90), got)
    }

    @Test
    fun screenUsesAKnownRestHeartRate() {
        val file = cases.first { it.nameWithoutExtension == "one_night" }
        val c = JsonParser.parseString(file.readText()).asJsonObject
        val until = LocalDateTime.of(2026, 11, 29, 12, 30)
        val exp = c["expect"].asJsonObject
        val r = Energy.day(LocalDate.of(2026, 11, 29), inputs(c), 180.0, until = until, restHr = 60.0,
            raisedLimit = exp["hr_raised_limit"].asDouble, vo2max = c["vo2max"].asDouble)
        assertNull(r.raisedHrMin)
        assertEquals(int(exp["load"]), r.load?.load)
        assertEquals(until, r.curve.last().ts)
        near("12:30", c["expect"].asJsonObject["at"].asJsonObject["2026-11-29T12:30:00"], r.curve.last().energy)
    }
}
