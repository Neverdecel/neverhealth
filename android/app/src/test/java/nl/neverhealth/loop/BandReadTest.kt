package nl.neverhealth.loop

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Instant
import java.time.LocalDate

/**
 * The read errors that the Polar SDK hides: it writes them only to its log and returns an empty or partial result.
 * The log lines have the form of SDK 9.0.0 (all data synthetic).
 */
class BandReadTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val day = LocalDate.of(2026, 11, 10)
    private val today = day.plusDays(1)
    private var clock = Instant.parse("2026-11-11T07:00:00Z")
    private var connected = true
    private val log = mutableListOf<String>()
    private lateinit var local: LocalStore

    @Before
    fun setUp() {
        local = LocalStore(tmp.newFolder("local"))
    }

    /** One read of the band; its summary. */
    private fun read(block: suspend BandRead.() -> Unit): SyncSummary = runBlocking {
        val summary = SyncSummary()
        val outbox = Outbox(File(tmp.root, "outbox"), Sealer(ByteArray(32)) { message, _ -> message })
        BandRead(outbox, local, Retries(File(tmp.root, "retries.json")) { clock }, summary, { connected }, log::add).block()
        clock = clock.plusSeconds(2 * 3600)
        summary
    }

    private fun session(samples: Boolean, listed: Boolean = true) = JsonParser.parseString(
        """{"reference":{"date":"$day","fileSize":900},"sessionSummary":"CgA=","exercises":[{"index":0,
        "exerciseDataTypes":["EXERCISE_SUMMARY"${if (listed) ",\"SAMPLES_GZIP\"" else ""}],"exerciseSummary":"CgA=",
        "fileSizes":{"BASE.BPB":100${if (listed) ",\"SAMPLES.GZB\":700" else ""}}${if (samples) ",\"samples\":\"CgASAA==\"" else ""}}]}""",
    )

    private val key = "${day}_U-0-20261110-E-080000-TSESS.BPB"
    private val samplesFailed = "Error: PolarTrainingSessionUtils/Failed to fetch SAMPLES.GZB: Request failed:  Error: 202 (SYSTEM_BUSY)"

    // ── Trainings ───────────────────────────────────────────────────────────

    @Test
    fun aTrainingWithoutItsSamplesIsAnErrorAndIsReadAgain() {
        val first = read { training(key, 900) { SdkFaults.log(samplesFailed); session(samples = false) } }
        assertEquals(1, first.errors)
        assertNull(local.data("ble_training", key))
        assertTrue(log.single().contains("SAMPLES.GZB"))
        val second = read { training(key, 900) { session(samples = true) } }
        assertEquals(1, second.queued)
        assertTrue(second.complete)
        read { training(key, 900) { error("a complete training is not read again") } }
    }

    @Test
    fun aTrainingThatAnOlderVersionStoredWithoutSamplesIsReadAgain() {
        local.put("ble_training", key, "test", session(samples = false))
        assertEquals(1, read { training(key, 900) { session(samples = true) } }.queued)
        assertEquals(session(samples = true), local.data("ble_training", key))
    }

    @Test
    fun aTrainingWithoutASamplesFileOnTheBandIsComplete() {
        val first = read { training(key, 900) { session(samples = false, listed = false) } }
        assertTrue(first.complete)
        assertTrue(log.single().contains("geen hartslag"))
        read { training(key, 900) { error("not again") } }
        assertEquals(1, log.size)
    }

    @Test
    fun aTrainingFileThatStaysUnreadableStopsTheRetries() {
        var reads = 0
        val summaries = (1..30).map { read { training(key, 900) { reads++; session(samples = false) } } }
        assertTrue("read $reads times", reads in 3..15)
        assertFalse(summaries.first().complete)
        assertTrue(summaries.last().complete) // it does not hold the other days open
        assertNotNull(local.data("ble_training", key)) // what the band gave is kept
        assertEquals(1, log.count { it.contains("opgegeven") })
    }

    @Test
    fun aLostConnectionDoesNotUseUpTheRetries() {
        connected = false
        val lost = (1..30).map { read { training(key, 900) { session(samples = false) } } }
        assertTrue(lost.none { it.complete })
        connected = true
        assertEquals(1, read { training(key, 900) { session(samples = true) } }.queued)
    }

    // ── Day files ───────────────────────────────────────────────────────────

    private val skinFailed = "PolarSkinTemperatureUtils/Failed to fetch skin temperature data for date: $day, error: Request failed:  Error: 202 (SYSTEM_BUSY)"
    private val skinAbsent = "PolarSkinTemperatureUtils/Failed to fetch skin temperature data for date: $day, error: Request failed:  Error: 103 (NO_SUCH_FILE_OR_DIRECTORY)"

    @Test
    fun aHiddenReadErrorKeepsTheDayOpenAndShowsInTheLog() {
        val failed = read { take("ble_skin_temp", "$day") { SdkFaults.log(skinFailed); emptyList<Any>() } }
        assertFalse(failed.complete)
        assertTrue(log.single().startsWith("ble_skin_temp $day"))
        assertTrue(log.single().contains("SYSTEM_BUSY"))
    }

    @Test
    fun aFileThatIsNotOnTheBandIsNoError() {
        val absent = read { take("ble_skin_temp", "$day") { SdkFaults.log(skinAbsent); emptyList<Any>() }; checkDay(day, today) }
        assertTrue(absent.complete)
        assertEquals(emptyList<String>(), log)
    }

    @Test
    fun theFilesThatCameAreKeptWhenOneFails() {
        val part = listOf(mapOf("polarActivitySamplesDataList" to listOf(mapOf("startTime" to "${day}T00:00", "metSamples" to listOf(1.0)))))
        val s = read {
            take("ble_activity_samples", "$day") {
                SdkFaults.log("PolarActivityUtils/readActivitySamplesDataFromDayDirectory() failed for file: /U/0/20261110/ACT/ASAMPL1.BPB, error: x")
                part
            }
        }
        assertEquals(1, s.queued)
        assertFalse(s.complete)
    }

    @Test
    fun aDamagedAutomaticSamplesFileIsAnErrorButNotForever() {
        val line = "Error: PolarAutomaticSamplesUtils/Failed to parse 247 HR samples file /U/0/AUTOS/AUTOS007.BPB: bad"
        val all = (1..30).map { read { assertEquals(listOf(1), files("ble_hr247", day, today) { SdkFaults.log(line); listOf(1) }) } }
        assertFalse(all.first().complete)
        assertTrue(all.last().complete)
    }

    private fun hrFault(file: Int, why: String) = "Error: PolarAutomaticSamplesUtils/Failed to parse 247 HR samples file /U/0/AUTOS/AUTOS00$file.BPB: $why"

    /** The text of the error can be different at each read: the file is the same. */
    @Test
    fun theRetriesCountTheFileAndNotTheTextOfTheError() {
        val all = (1..30).map { i -> read { files("ble_hr247", day, today) { SdkFaults.log(hrFault(7, "error $i")); listOf(1) } } }
        assertFalse(all.first().complete)
        assertTrue(all.last().complete)
        assertEquals(1, log.count { it.contains("opgegeven") })
    }

    /** A file that the app gave up must not hide a new error in a different file of the same call. */
    @Test
    fun aSecondBadFileHoldsTheDaysOpenAgain() {
        repeat(30) { read { files("ble_hr247", day, today) { SdkFaults.log(hrFault(7, "bad")); listOf(1) } } }
        val both = read { files("ble_hr247", day, today) { SdkFaults.log(hrFault(7, "bad")); SdkFaults.log(hrFault(8, "bad")); listOf(1) } }
        assertFalse(both.complete)
        assertTrue(log.last().contains("AUTOS008"))
    }

    /** After a good read of the file, a new error starts the count again. */
    @Test
    fun aFileThatIsGoodAgainStartsTheCountAgain() {
        repeat(30) { read { files("ble_hr247", day, today) { SdkFaults.log(hrFault(7, "bad")); listOf(1) } } }
        assertTrue(read { files("ble_hr247", day, today) { listOf(1) } }.complete)
        assertFalse(read { files("ble_hr247", day, today) { SdkFaults.log(hrFault(7, "bad")); listOf(1) } }.complete)
    }

    /** tests/fixtures/merge/recharge.json, that the laptop also runs. The phone reads the night first, in the order of time. */
    @Test
    fun theRechargeOfTheWinningNightStays() {
        val file = File(System.getProperty("nh.scoreCases")!!).resolveSibling("merge/recharge.json")
        val cases = JsonParser.parseString(file.readText()).asJsonArray.map { it.asJsonObject }
        assertTrue(cases.size >= 10)
        cases.forEachIndexed { i, case ->
            local = LocalStore(tmp.newFolder("case$i"))
            for (r in case.getAsJsonArray("reads").map { it.asJsonObject }) read {
                for (kind in listOf("ble_sleep", "ble_nightly_recharge")) take(kind, "2026-11-10") { r[kind].takeIf { !it.isJsonNull } }
            }
            assertEquals(case["name"].asString, case["expect"], local.data("ble_nightly_recharge", "2026-11-10"))
        }
    }

    @Test
    fun otherSdkLinesAreNoErrors() {
        val s = read {
            take("ble_skin_temp", "$day") { SdkFaults.log("BDBleApiImpl/HR notification error: failed"); listOf(mapOf("date" to "$day")) }
        }
        assertTrue(s.complete)
    }

    // ── Empty days ──────────────────────────────────────────────────────────

    /** The band was on the wrist: a heart rate each 5 minutes in [hours]. */
    private fun worn(hours: IntRange) = local.raw("ble_hr247", "$day", """[{"date":"$day","samples":[${
        hours.flatMap { h -> (0..55 step 5).map { """{"startTime":"%02d:%02d:00.000","hrSamples":[60]}""".format(h, it) } }.joinToString(",")
    }]}]""")

    @Test
    fun anEmptyFinishedDayThatWasWornIsVisibleAndIsReadAgainForAShortTime() {
        worn(8..20)
        val all = (1..12).map {
            read {
                take("ble_activity_samples", "$day") { listOf(emptyMap<String, Any>()) }
                take("ble_daily_summary", "$day") { null }
                checkDay(day, today)
            }
        }
        assertFalse(all.first().complete)
        assertEquals(0, all.first().errors) // no error on the screen
        assertTrue(all.last().complete)
        assertTrue(all.count { !it.complete } <= 4)
        assertTrue(log.first().startsWith("ble_activity_samples $day: leeg"))
        assertTrue(log.none { it.contains("ble_sleep") }) // nothing shows a night
    }

    @Test
    fun aDayWithoutTheBandAndTodayGiveNoAlarm() {
        val s = read { checkDay(day, today) }
        worn(8..9)
        val short = read { checkDay(day, today) }
        worn(8..20)
        val now = read { checkDay(day, day) }
        assertTrue(s.complete && short.complete && now.complete)
        assertEquals(emptyList<String>(), log)
    }

    @Test
    fun aNightThatTheActivityShowsIsExpected() {
        worn(0..20)
        for (kind in listOf("ble_daily_summary", "ble_skin_temp")) local.raw(kind, "$day", """[{"date":"$day"}]""")
        local.raw("ble_activity_samples", "$day", """[{"polarActivitySamplesDataList":[{"startTime":"${day}T00:00","metRecordingInterval":30,
            "metSamples":[${List(960) { "1.0" }.joinToString(",")}],"activityInfoList":[{"activityClass":"SLEEP","timeStamp":"${day}T00:00"},
            {"activityClass":"LIGHT","timeStamp":"${day}T07:00"}]}]}]""")
        read { checkDay(day, today) }
        assertEquals(listOf("ble_sleep"), log.map { it.substringBefore(' ') })
        // An older day is named, but it does not make the app read a month again.
        assertTrue(read { checkDay(day, day.plusDays(9)) }.complete)
    }
}
