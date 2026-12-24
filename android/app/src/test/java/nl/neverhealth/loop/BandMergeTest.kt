package nl.neverhealth.loop

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Test

/** The same cases as tests/test_records.py on the laptop (synthetic data only). */
class BandMergeTest {
    private fun json(s: String) = JsonParser.parseString(s)

    private fun act(vararg starts: String) = json(
        """[{"polarActivitySamplesDataList": [""" + starts.joinToString(",") {
            """{"startTime": "$it", "metSamples": [1.0], "stepSamples": [3]}"""
        } + "]}]",
    )

    private fun starts(e: com.google.gson.JsonElement) =
        e.asJsonArray[0].asJsonObject.getAsJsonArray("polarActivitySamplesDataList").map { it.asJsonObject["startTime"].asString }

    @Test
    fun activityAfterAResetKeepsBothReads() {
        val out = BandMerge.combine("ble_activity_samples", act("2026-11-10T00:00", "2026-11-10T08:00"), act("2026-11-10T19:00"))
        assertEquals(listOf("2026-11-10T00:00", "2026-11-10T08:00", "2026-11-10T19:00"), starts(out))
    }

    @Test
    fun aGrowingDayTakesTheNewRead() {
        val later = act("2026-11-10T00:00", "2026-11-10T08:00")
        assertEquals(later, BandMerge.combine("ble_activity_samples", act("2026-11-10T00:00"), later))
    }

    @Test
    fun heartRateUnionByStartTime() {
        val old = json("""[{"date": "2026-11-10", "samples": [{"startTime": "00:00:10.000", "hrSamples": [60]}, {"startTime": "06:00:10.000", "hrSamples": [55]}]}]""")
        val new = json("""[{"date": "2026-11-10", "samples": [{"startTime": "19:00:00.000", "hrSamples": [70]}]}]""")
        val out = BandMerge.combine("ble_hr247", old, new)
        assertEquals(
            listOf("00:00:10.000", "06:00:10.000", "19:00:00.000"),
            out.asJsonArray[0].asJsonObject.getAsJsonArray("samples").map { it.asJsonObject["startTime"].asString },
        )
    }

    @Test
    fun dayTotalsKeepTheBiggerDay() {
        val full = json("""[{"steps": 8000, "activityCalories": 300}]""")
        val afterReset = json("""[{"steps": 12, "activityCalories": 0}]""")
        assertEquals(full, BandMerge.combine("ble_daily_summary", full, afterReset))
        assertEquals(full, BandMerge.combine("ble_daily_summary", afterReset, full))
    }

    @Test
    fun otherKindsTakeTheNewerUnlessEmpty() {
        assertEquals(json("""[{"night": 2}]"""), BandMerge.combine("ble_sleep", json("""[{"night": 1}]"""), json("""[{"night": 2}]""")))
        assertEquals(json("""[{"night": 1}]"""), BandMerge.combine("ble_sleep", json("""[{"night": 1}]"""), json("[]")))
        assertEquals(json("""[{"night": 2}]"""), BandMerge.combine("ble_sleep", null, json("""[{"night": 2}]""")))
    }

    @Test
    fun theSameSamplesKeepTheirForm() {
        val hr = json("""[{"date": "2026-11-10", "samples": [{"startTime": "00:00:00.000"}]}, {"date": "2026-11-10", "samples": [{"startTime": "01:00:00.000"}]}]""")
        assertEquals(hr, BandMerge.combine("ble_hr247", hr, hr))
        val ppi = json("""[{"date": "2026-11-09", "samples": {"startTime": "10:00"}}, {"date": "2026-11-09", "samples": {"startTime": "09:00"}}]""")
        assertEquals(ppi, BandMerge.combine("ble_ppi247", ppi, ppi))
        assertEquals(json("[{}]"), BandMerge.combine("ble_activity_samples", json("[{}]"), json("[{}]")))
    }

    @Test
    fun unknownShapeKeepsTheBigger() {
        val big = json("""[{"x": [1,2,3,4,5,6,7,8,9,10]}]""")
        assertEquals(big, BandMerge.combine("ble_hr247", big, json("""[{"x": [1]}]""")))
    }

    @Test
    fun aTrainingWithoutSamplesDoesNotReplaceTheFullOne() {
        val full = json("""{"sessionSummary": "AAAA", "exercises": [{"index": 0, "exerciseSummary": "BBBB", "samples": "CCCCCCCC"}]}""")
        val part = json("""{"sessionSummary": "AAAA", "exercises": [{"index": 0, "exerciseSummary": "BBBB"}]}""")
        assertEquals(full, BandMerge.combine("ble_training", full, part))
        assertEquals(full, BandMerge.combine("ble_training", part, full))
    }

    /** tests/fixtures/merge/cases.json, that the laptop also runs. The phone gets its reads in the order of time. */
    @Test
    fun theCasesOfTheLaptop() {
        val file = java.io.File(System.getProperty("nh.scoreCases")!!).resolveSibling("merge/cases.json")
        val cases = JsonParser.parseString(file.readText()).asJsonArray.map { it.asJsonObject }
        org.junit.Assert.assertTrue(cases.size >= 9)
        for (case in cases) {
            val out = case.getAsJsonArray("reads").map { it.asJsonObject["data"] }
                .fold(null as com.google.gson.JsonElement?) { old, new -> BandMerge.combine(case["kind"].asString, old, new) }
            assertEquals(case["name"].asString, case["expect"], out)
        }
    }

    @Test
    fun aNightKeepsItsSkinTemperature() {
        val skin = """"sleepSkinTemperatureResult": {"sleepSkinTemperatureCelsius": 34.5}"""
        val old = json("""[{"date": "2026-11-10", "result": {"sleepGoalMinutes": 480, $skin}}]""")
        val new = json("""[{"date": "2026-11-10", "result": {"sleepGoalMinutes": 450}}]""")
        assertEquals(json("""[{"date": "2026-11-10", "result": {"sleepGoalMinutes": 450, $skin}}]"""), BandMerge.combine("ble_sleep", old, new))
        assertEquals(old, BandMerge.combine("ble_sleep", new, old))
    }
}
