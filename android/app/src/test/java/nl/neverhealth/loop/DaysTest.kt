package nl.neverhealth.loop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDate
import java.time.LocalDateTime

/** Synthetic records in the shapes that the band gives, as tests/test_ble.py on the laptop. */
class DaysTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val day = LocalDate.of(2026, 11, 10)

    private fun store(): LocalStore = LocalStore(tmp.newFolder()) { day }

    private fun LocalStore.sleep(date: LocalDate, hrv: Int, sleepEndHour: Int = 7) {
        val prev = date.minusDays(1)
        raw("ble_sleep", "$date", """[{"date":"$date","result":{"sleepResultDate":"$date",
            "sleepStartTime":"${prev}T23:00:00+01:00","sleepEndTime":"${date}T0$sleepEndHour:00:00+01:00",
            "sleepWakePhases":[{"secondsFromSleepStart":0,"state":"WAKE"},{"secondsFromSleepStart":30,"state":"NONREM12"},
              {"secondsFromSleepStart":3600,"state":"NONREM3"},{"secondsFromSleepStart":7200,"state":"REM"},
              {"secondsFromSleepStart":9000,"state":"WAKE"},{"secondsFromSleepStart":9060,"state":"NONREM12"},
              {"secondsFromSleepStart":28800,"state":"NONREM12"},{"secondsFromSleepStart":28830,"state":"WAKE"}],
            "sleepSkinTemperatureResult":{"sleepSkinTemperatureCelsius":34.5,"deviationFromBaseLine":-1000.0}}}]""")
        raw("ble_nightly_recharge", "$date", """[{"sleepResultDate":"$date","meanNightlyRecoveryRRI":1000,
            "meanNightlyRecoveryRMSSD":$hrv,"meanNightlyRecoveryRespirationInterval":4000,"ansStatus":-100.0}]""")
    }

    @Test
    fun roundingAsTheLaptop() {
        // 60000 / 960 = 62.5: ble.py rounds half to even (62). The scores of the phone and the laptop must agree.
        val s = store()
        s.raw("ble_sleep", "$day", """[{"date":"$day","result":{"sleepResultDate":"$day",
            "sleepStartTime":"${day.minusDays(1)}T23:00:00+01:00","sleepEndTime":"${day}T07:00:00+01:00",
            "sleepWakePhases":[{"secondsFromSleepStart":0,"state":"NONREM12"}]}}]""")
        s.raw("ble_nightly_recharge", "$day", """[{"sleepResultDate":"$day","meanNightlyRecoveryRRI":960,
            "meanNightlyRecoveryRMSSD":40,"meanNightlyRecoveryRespirationInterval":4000}]""")
        val n = Days.night(s, day, withHr = false)!!
        assertEquals(62, n.hrBpm)
        assertEquals(15.0, n.breathing!!, 0.0)
    }

    @Test
    fun night() {
        val s = store()
        s.sleep(day, hrv = 50)
        s.raw("ble_hr247", "${day.minusDays(1)}", """[{"date":"${day.minusDays(1)}","samples":[
            {"hrSamples":[70],"startTime":"20:00:00.000","triggerType":"TRIGGER_TYPE_TIMED"},
            {"hrSamples":[60],"startTime":"23:11:00.500","triggerType":"TRIGGER_TYPE_TIMED"}]}]""")
        s.raw("ble_hr247", "$day", """[{"date":"$day","samples":[
            {"hrSamples":[50,52],"startTime":"03:00:00.000","triggerType":"TRIGGER_TYPE_LOW_ACTIVITY"}]}]""")
        val n = Days.night(s, day)!!
        assertEquals(LocalDateTime.of(2026, 11, 9, 23, 0), n.start)
        // Phases at or after the end are dropped: 6 segments, light = 3570 + 19740.
        assertEquals(6, n.stages.size)
        assertEquals(listOf(23310L, 3600L, 1800L, 90L), listOf(n.lightS, n.deepS, n.remS, n.wakeS))
        assertEquals(28710L, n.sleepS)
        assertEquals(listOf(50, 60, 15.0, 34.5), listOf(n.hrvMs, n.hrBpm, n.breathing, n.skinTempC))
        // Heart rate within the night (±30 min), as 5-minute means; 20:00 is outside.
        assertEquals(listOf(60f, 51f), n.hr.map { it.bpm })
        assertEquals(LocalDateTime.of(2026, 11, 9, 23, 10), n.hr.first().ts)
        assertNull(Days.night(s, day.minusDays(1)))
    }

    @Test
    fun normalRange() {
        val s = store()
        for (i in 0L..20L) s.sleep(day.minusDays(i), hrv = if (i == 0L) 30 else 50 + (i % 3).toInt())
        val m = Days.nightMetrics(s, Days.night(s, day)!!).associateBy { it.label }
        val hrv = m.getValue("HRV")
        assertEquals(30.0, hrv.value)
        assertEquals(20, hrv.history)
        assertEquals(51.0, hrv.normal!!.median, 0.0)
        assertTrue(hrv.value!! < hrv.normal!!.low)

        val few = store().apply { sleep(day, 40); sleep(day.minusDays(1), 41) }
        val f = Days.nightMetrics(few, Days.night(few, day)!!).first()
        assertNull(f.normal)
        assertEquals(1, f.history)
    }

    @Test
    fun today() {
        val s = store()
        s.raw("ble_activity_samples", "$day", """[{"polarActivitySamplesDataList":[{"startTime":"${day}T00:00",
            "metRecordingInterval":30,"stepRecordingInterval":60,"metSamples":[1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1,1],
            "stepSamples":[1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,100,1],
            "activityInfoList":[{"activityClass":"SLEEP","timeStamp":"${day}T00:00"},{"activityClass":"SLEEP","timeStamp":"${day}T00:00"},
              {"activityClass":"CONTINUOUS_MODERATE","timeStamp":"${day}T00:10"}]}]}]""")
        s.raw("ble_daily_summary", "$day", """[{"date":"$day","steps":200,"activityCalories":100,"trainingCalories":50,"bmrCalories":1500,
            "activityClassTimes":{"timeLightActivity":{"hours":1},"timeContinuousModerateActivity":{"minutes":30},
              "timeIntermittentVigorousActivity":{"minutes":10},"timeSedentary":{"hours":5}}}]""")
        s.raw("ble_hr247", "$day", """[{"date":"$day","samples":[
            {"hrSamples":[100,110,120],"startTime":"08:01:00.000","triggerType":"TRIGGER_TYPE_HIGH_ACTIVITY"},
            {"hrSamples":[70],"startTime":"08:06:00.000","triggerType":"TRIGGER_TYPE_TIMED"}]}]""")
        s.raw("ble_training", "${day}_U-0-20261110-E-080000-TSESS.BPB",
            TestPb.session(day.atTime(8, 0), 600, listOf(120, 121, 0, 123, 124, 125, 126, 127), kcal = 300, avg = 130, max = 170, offline = 5 to 6))
        val t = Days.today(s, day)!!
        assertEquals(200, t.steps)
        assertEquals(6000L, t.activeS)
        assertEquals(1650, t.kcal)
        assertEquals(listOf(120, 101), t.steps15.map { it.value })
        assertEquals(listOf(Activity.SLEEP, Activity.MODERATE), t.activity.map { it.value })
        assertEquals(LocalDateTime.of(2026, 11, 10, 0, 17), t.activity.last().end)
        // The 08:00 block holds the 24/7 samples (100, 110, 120) and the training samples (120..127).
        assertEquals(listOf(118.125f, 70f), t.hr.map { it.bpm })
        assertEquals(LocalDateTime.of(2026, 11, 10, 8, 6), t.dataUntil)

        val tr = t.trainings.single()
        assertEquals(LocalDateTime.of(2026, 11, 10, 8, 0), tr.start)
        assertEquals(600L, tr.durationS)
        assertEquals(listOf(130, 170, 300), listOf(tr.hrAvg, tr.hrMax, tr.kcal))
        // 0 is no value, indices 5..6 are an offline period.
        assertEquals(listOf(0L, 1L, 3L, 4L, 7L), tr.hr.map { java.time.Duration.between(tr.start, it.ts).seconds })
        assertNull(Days.today(s, day.plusDays(1)))
    }

    @Test
    fun localStorePrune() {
        val s = store()
        assertTrue(s.isEmpty())
        s.put("ble_sleep", "${day.minusDays(31)}", "test", listOf(mapOf("a" to 1)))
        s.put("ble_sleep", "${day.minusDays(30)}", "test", listOf(mapOf("a" to 1)))
        s.put("ble_training", "${day.minusDays(40)}_U-0-x", "test", mapOf("a" to 1))
        assertFalse(s.isEmpty())
        assertEquals(1.0, s.data("ble_sleep", "${day.minusDays(30)}")!!.asJsonArray[0].asJsonObject["a"].asDouble, 0.0)
        s.prune()
        assertEquals(listOf("${day.minusDays(30)}"), s.keys("ble_sleep"))
        assertTrue(s.keys("ble_training").isEmpty())
    }
}
