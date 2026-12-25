package nl.neverhealth.loop

import android.app.Application
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDate

/** One read of all the days, from the log lines of the SDK up to the status of the app, with a band of the test. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BandDaysTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val today = LocalDate.of(2026, 11, 11)
    private val yesterday = today.minusDays(1)
    private val log = mutableListOf<String>()
    private val status by lazy { Status(RuntimeEnvironment.getApplication()) }
    private val local by lazy { LocalStore(File(tmp.root, "local")) }

    /** Two days with all kinds; the band was on the wrist. */
    private open inner class Band : BandFiles {
        /** The file of a day is its date as text. */
        override suspend fun autoFile(name: String): ByteArray = when (name) {
            "" -> TestPb.msg(1 to TestPb.msg(1 to "AUTOS000.BPB".toByteArray(), 2 to 10), 1 to TestPb.msg(1 to "AUTOS001.BPB".toByteArray(), 2 to 10))
            else -> "${if (name == "AUTOS000.BPB") yesterday else today}".toByteArray()
        }
        override fun autoDate(file: ByteArray): LocalDate = LocalDate.parse(String(file))
        override fun autoHr(file: ByteArray): Any =
            mapOf("date" to String(file), "samples" to (8..20).map { mapOf("startTime" to "%02d:00:00.000".format(it), "hrSamples" to listOf(60)) })
        override fun autoPpi(file: ByteArray): List<Any> =
            if (String(file) == "$today") listOf(mapOf("date" to today, "samples" to mapOf("startTime" to "10:00"))) else emptyList()
        override suspend fun trainings(first: LocalDate, last: LocalDate) = listOf(TrainingRef(yesterday, "/U/0/T.BPB", 9) { training() })
        open suspend fun training(): Any = JsonParser.parseString("""{"reference":{"fileSize":9},"sessionSummary":"CgA=",
            "exercises":[{"exerciseDataTypes":["SAMPLES"],"fileSizes":{"SAMPLES.BPB":5},"exerciseSummary":"CgA=","samples":"CgA="}]}""")
        override suspend fun sleep(day: LocalDate): Any? = listOf(mapOf("date" to day, "result" to mapOf("sleepEndTime" to "x", "sleepSkinTemperatureResult" to mapOf("v" to 1))))
        override suspend fun recharge(day: LocalDate): Any? = listOf(mapOf("sleepResultDate" to day))
        override suspend fun activity(day: LocalDate): Any? = listOf(mapOf("polarActivitySamplesDataList" to
            listOf(mapOf("startTime" to "${day}T00:00", "metSamples" to listOf(1.0)))))
        override suspend fun dayTotals(day: LocalDate): Any? = listOf(mapOf("steps" to 5))
        override suspend fun skinTemperature(day: LocalDate): Any? = listOf(mapOf("date" to day))
    }

    private fun read(band: BandFiles): SyncSummary = runBlocking {
        val summary = SyncSummary()
        val outbox = Outbox(File(tmp.root, "outbox"), Sealer(ByteArray(32)) { m, _ -> m })
        BandRead(outbox, local, Retries(File(tmp.root, "retries.json")), summary, { true }, log::add)
            .days(band, yesterday, today, AutoIndex(File(tmp.root, "auto_files.json"), "A"), Steps()) { _, _ -> }
        status.readDone(summary, today.atTime(9, 0), yesterday)
        summary
    }

    @Before
    fun setUp() {
        status // the logs of the app
    }

    @Test
    fun aCompleteReadStoresEachKindAndMakesTheDaysFinal() {
        val s = read(Band())
        assertEquals(emptyList<String>(), log)
        assertEquals(6 * 2 + 1 + 1, s.queued)
        assertEquals(listOf("ble_activity_samples", "ble_daily_summary", "ble_hr247", "ble_nightly_recharge", "ble_ppi247",
            "ble_skin_temp", "ble_sleep", "ble_training"), local.dir.list()!!.sorted())
        assertEquals(listOf("${yesterday}_U-0-T.BPB"), local.keys("ble_training"))
        assertEquals(today.atTime(9, 0), status.lastCompleteRead)
    }

    @Test
    fun aDayThatTheUploadLostIsReadAgainUntilACompleteRead() {
        val now = today.atTime(9, 0)
        val before = now.minusHours(1)
        fun from() = status.readFrom(now, localEmpty = false)
        status.lastCompleteRead = now
        assertEquals(today, from())
        status.readAgain(today.minusDays(5), before)
        status.readAgain(today.minusDays(3), before) // the oldest day counts
        assertEquals(today.minusDays(5), from())
        status.readDone(SyncSummary(errors = 1), now, today.minusDays(5))
        assertEquals(today.minusDays(5), from())
        // An upload during the read asks for a day: the read could be past that day.
        status.readAgain(today.minusDays(4), now.plusMinutes(1))
        status.readDone(SyncSummary(), now, today.minusDays(5))
        assertEquals(today.minusDays(5), from())
        // A read that started later, and that had all the days.
        status.readDone(SyncSummary(), now.plusMinutes(9), today)
        assertEquals(today.minusDays(5), from())
        status.readDone(SyncSummary(), now.plusMinutes(9), today.minusDays(5))
        assertEquals(today, from())
        status.readAgain(today.minusDays(400), before)
        assertEquals(today.minusDays(ReadPlan.MAX_READ_DAYS), from())
        status.readDone(SyncSummary(), now, from())
        assertEquals(today, from())
    }

    @Test
    fun aHiddenErrorOfTheSdkKeepsTheDaysOpen() {
        val s = read(object : Band() {
            override suspend fun sleep(day: LocalDate): Any? {
                Logs.sdk("PolarSleepUtils/Failed to parse sleep data for $day: Error: 202 (SYSTEM_BUSY)")
                return emptyList<Any>()
            }
        })
        assertEquals(3, s.errors) // the read asks two times for the night of today
        assertNull(status.lastCompleteRead)
        assertTrue(Logs.day.lines(Logs.SDK, LocalDate.now()).isNotEmpty())
    }

    @Test
    fun anEmptyDayThatWasWornKeepsTheDaysOpen() {
        val s = read(object : Band() {
            override suspend fun dayTotals(day: LocalDate): Any? = if (day == yesterday) null else super.dayTotals(day)
        })
        assertEquals(0 to 1, s.errors to s.open)
        assertNull(status.lastCompleteRead)
    }

    @Test
    fun aTrainingWithoutItsSamplesKeepsTheDaysOpen() {
        val s = read(object : Band() {
            override suspend fun training(): Any = JsonParser.parseString("""{"reference":{"fileSize":9},"sessionSummary":"CgA=",
                "exercises":[{"exerciseDataTypes":["SAMPLES"],"fileSizes":{"SAMPLES.BPB":5},"exerciseSummary":"CgA="}]}""")
        })
        assertFalse(s.complete)
        assertEquals(emptyList<String>(), local.keys("ble_training"))
    }

    @Test
    fun aFailedCallForSomeDaysKeepsTheDaysOpenAndTheRestComesIn() {
        val s = read(object : Band() {
            override suspend fun autoFile(name: String): ByteArray = error("lost")
        })
        assertEquals(2, s.errors) // one for each kind of the 24/7 files
        assertTrue(local.keys("ble_sleep").size == 2 && local.keys("ble_hr247").isEmpty())
        assertNull(status.lastCompleteRead)
    }
}
