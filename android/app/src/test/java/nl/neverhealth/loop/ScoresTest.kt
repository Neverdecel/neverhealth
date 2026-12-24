package nl.neverhealth.loop

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime

/** The shared test cases in tests/fixtures/scores/: the same expected values as tests/test_scores.py. */
class ScoresTest {
    private val cases: List<File> =
        File(System.getProperty("nh.scoreCases") ?: "../../tests/fixtures/scores").listFiles { f -> f.name.endsWith(".json") }
            .orEmpty().sortedBy { it.name }

    private fun JsonObject.d(k: String): Double? = get(k)?.takeIf { !it.isJsonNull }?.asDouble
    private fun JsonObject.t(k: String): LocalDateTime? = get(k)?.takeIf { !it.isJsonNull }?.asString?.let(LocalDateTime::parse)

    private fun night(o: JsonObject) = Scores.NightIn(
        date = LocalDate.parse(o["date"].asString), hrvRmssdMs = o.d("hrv_rmssd_ms"), hrAvg = o.d("hr_avg"),
        breathingRate = o.d("breathing_rate"), skinTempC = o.d("skin_temp_c"), sleepStart = o.t("sleep_start"),
        sleepEnd = o.t("sleep_end"), asleepS = o.d("asleep_s"), deepS = o.d("deep_s"), remS = o.d("rem_s"), awakeS = o.d("awake_s"),
        settleMin = o.d("settle_min"),
    )

    private fun samples(a: JsonArray) = a.map { HrPoint(LocalDateTime.parse(it.asJsonArray[0].asString), it.asJsonArray[1].asFloat) }

    private fun near(msg: String, want: JsonElement?, got: Double?) {
        if (want == null || want.isJsonNull) assertNull(msg, got) else assertEquals(msg, want.asDouble, got!!, 1e-9)
    }

    @Test
    fun sharedCases() {
        assertTrue("no test cases found", cases.size >= 7)
        for (file in cases) {
            val c = JsonParser.parseString(file.readText()).asJsonObject
            val name = file.nameWithoutExtension
            val day = LocalDate.parse(c["date"].asString)
            val exp = c["expect"].asJsonObject
            c["nights"]?.asJsonArray?.let { arr ->
                val nights = arr.map { night(it.asJsonObject) }.associateBy { it.date }
                val hist = Scores.window(nights, day)
                val r = Scores.readiness(nights.getValue(day), hist)
                exp["readiness"]?.let { assertEquals(name, if (it.isJsonNull) null else it.asInt, r.score) }
                exp["readiness_r"]?.let { near("$name r", it, r.r) }
                exp["readiness_nights"]?.let { assertEquals("$name nights", it.asInt, r.nights) }
                exp["readiness_early"]?.let { assertEquals("$name early", it.asBoolean, r.early) }
                exp["sleep"]?.let { want ->
                    val s = Scores.sleep(nights.getValue(day), hist)
                    assertEquals("$name sleep", want.asInt, s.score)
                    exp["sleep_parts"]?.asJsonObject?.let { p ->
                        near("$name need", p["need_s"], s.needS)
                        near("$name duration", p["duration"], s.duration)
                        near("$name continuity", p["continuity"], s.continuity)
                        near("$name restoration", p["restoration"], s.restoration)
                        near("$name regularity", p["regularity"], s.regularity)
                        p["settle"]?.let { near("$name settle", it, s.settle) }
                    }
                }
            }
            exp["trimp"]?.let { want ->
                val p = c["physical"].asJsonObject
                val phys = Scores.Physical(p["rest"].asDouble, p["max"].asDouble, p["female"].asBoolean)
                val trainings = c["trainings"].asJsonArray.map {
                    val t = it.asJsonObject
                    val start = LocalDateTime.parse(t["start"].asString)
                    val end = LocalDateTime.parse(t["end"].asString)
                    Training(start, java.time.Duration.between(start, end).seconds, null, null, null, samples(t["samples"].asJsonArray))
                }
                val t = Scores.trimp(Scores.daySamples(samples(c["hr247"].asJsonArray), trainings), day, phys)
                near("$name trimp", want, t)
            }
        }
    }

    /** docs/scores.md, Load "Examples": a quiet day (A = 4.5, Load 13) and a busy day (A = 11.1, Load 33). */
    @Test
    fun loadExamplesOfTheDoc() {
        fun day(metOf: (Double) -> Double): Energy.DayLoad {
            val t0 = LocalDateTime.of(2026, 11, 29, 0, 0)
            return Energy.dayLoad((0 until 2880).map { k -> metOf(k / 120.0).let { Energy.Effort(t0.plusSeconds(30L * k), 30.0, it, it) } })!!
        }
        val quiet = day { h -> if (h < 9) 0.9 else 1.3 }
        val busy = day { h -> if (h < 9) 0.9 else if (h < 12) 3.5 else 1.3 }
        assertEquals(13, quiet.load)
        assertEquals(4.5, quiet.activeMetH, 1e-6)
        assertEquals(33, busy.load)
        assertEquals(11.1, busy.activeMetH, 1e-6)
        assertNull(Energy.dayLoad(emptyList()))
    }

    @Test
    fun scoreRange() {
        assertNull(Scores.scoreRange(List(13) { 60 }))
        assertEquals(56.0 to 64.0, Scores.scoreRange(List(14) { 60 }))
    }
}
