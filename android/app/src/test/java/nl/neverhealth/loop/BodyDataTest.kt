package nl.neverhealth.loop

import com.google.gson.Gson
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate

/** The snapshots of Polar on the phone (docs/scores.md, "The Polar snapshots"). Synthetic values. */
class BodyDataTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val day = LocalDate.of(2026, 11, 10)
    private val start = day.minusDays(5)
    private val first = PolarBase(Body.OLDEST, "MALE", 60.0, 190.0, 45.0)
    private val later = PolarBase("$start", "FEMALE", 50.0, 205.0, 55.0)

    /** Heart rate and MET on each of 28 days: each third day has a walk with a raised heart rate. */
    private val store by lazy { LocalStore(tmp.newFolder()) { day }.apply { energyDay(EnergyDay.WALK, day, day.atTime(20, 0), history = 28) } }

    private fun body(vararg polar: PolarBase) = BodyData(polar.toList())
    private fun update(scores: ScoreStore, body: BodyData, from: LocalDate = day) = ScoreRows.update(store, scores, null, body, from, day)
    private fun fresh(body: BodyData) = ScoreStore(tmp.newFolder()).also { update(it, body) }
    private fun files(scores: File) = scores.listFiles()!!.filter { it.name.endsWith(".json") }.associate { it.name to it.readText() }

    /** [body] as the key of an app from before the bases: only the lines of the settings. */
    private fun oldKey(body: BodyData) = Body.scoreKey(body.settings)

    @Test
    fun aLaterBaseChangesNoEarlierRow() {
        for (a in listOf(first, first.copy(vo2Max = null), first.copy(restingHr = null), first.copy(maxHr = null))) {
            val scores = fresh(body(a))
            val before = scores.all()
            assertTrue(ScoreRows.due(scores, body(a, later)))
            update(scores, body(a, later))
            val after = scores.all()
            for ((d, row) in before) if (d < start) assertEquals("$a $d", row, after[d])
            assertEquals(205.0, after.getValue(start).hrMax)
            assertEquals(50.0, after.getValue(start).hrRest)
            assertNotEquals(before.getValue(day).physicalLoad, after.getValue(day).physicalLoad)
            // The same rows as an app that had the two bases from the start.
            assertEquals("$a", fresh(body(a, later)).all(), after)
            assertFalse(ScoreRows.due(scores, body(a, later)))
        }
    }

    /** Today and the usual Energy take the VO2max of each date. */
    @Test
    fun aLaterVo2maxChangesNoEarlierEnergy() {
        // The walk of 4 days before [day] is before the new value.
        val from = day.minusDays(2)
        val two = body(first, first.copy(from = "$from", vo2Max = 60.0))
        val scores = fresh(body(first))
        val week = TodayData.load(store, scores, day, body(first))
        val usual = EnergyUsual.load(store, scores, day, body(first))
        update(scores, two)
        val weekNow = TodayData.load(store, scores, day, two)
        fun load(v: DayView) = v.energy!!.curve.map { it.load }
        val earlier = week.zip(weekNow).filter { it.first.date < from }
        assertTrue(earlier.any { load(it.first).last() > 0 })
        for ((a, b) in earlier) assertEquals("${a.date}", load(a), load(b))
        assertNotEquals(load(week.last()), load(weekNow.last()))
        val now = EnergyUsual.load(store, scores, day, two)
        fun use(d: EnergyUsual.DayUse) = EnergyUsual.What.entries.map { d.at(it, 600) }
        assertEquals(28, usual.earlier.size)
        // earlier[0] is yesterday; the new value starts 2 days before [day].
        assertTrue(usual.earlier.drop(2).count { it.at(EnergyUsual.What.MOVEMENT, 600)!! > 0 } >= 8)
        assertEquals(usual.earlier.drop(2).map(::use), now.earlier.drop(2).map(::use))
        assertNotEquals(use(usual.today!!), use(now.today!!))
        // The Load screen of an earlier day.
        val d = from.minusDays(1)
        assertEquals(45.0, Detail.load(store, scores, d, two, day).vo2max)
        assertEquals(60.0, Detail.load(store, scores, day, two, day).vo2max)
    }

    /** After the repair, a day can have no base, and the row has the values of the later base. */
    @Test
    fun aDayWithoutABaseLosesTheOldValuesAndGetsThemBack() {
        store.raw("ble_training", "${day.minusDays(8)}_U-0-${day.minusDays(8).toString().replace("-", "")}-E-080000-TSESS.BPB",
            TestPb.session(day.minusDays(8).atTime(8, 0), 600, List(600) { 207 }, kcal = 100, avg = 207, max = 207))
        val scores = fresh(body(later.copy(from = Body.OLDEST)))
        scores.bodyKey = emptyList() // an app from before the bases
        val old = scores.all().getValue(day.minusDays(7))
        assertNotNull(old.trimp)
        val gap = body(PolarBase(Body.OLDEST), later)
        update(scores, gap)
        val row = scores.all().getValue(day.minusDays(7))
        assertEquals(listOf(null, null, null, null), listOf(row.trimp, row.hrRest, row.hrMax, row.physicalLoad))
        assertEquals(0.0, row.hrMetH!!, 0.0)
        // The measured peak of a day without a base still counts later.
        assertEquals(207.0, scores.all().getValue(day).hrMax)
        for (i in 0L..22L) assertEquals("day $i", fresh(gap).all()[day.minusDays(i)], scores.all()[day.minusDays(i)])
        // The rows without a maximum get one when the base comes.
        val both = body(first, later)
        update(scores, both)
        for (i in 0L..22L) assertEquals("day $i", fresh(both).all()[day.minusDays(i)], scores.all()[day.minusDays(i)])
        assertNotNull(scores.all().getValue(day.minusDays(7)).trimp)
    }

    /** The first start after the update with one base: store the key, and write no row. */
    @Test
    fun theFirstStartWithOneBaseOnlyStoresTheKey() {
        val dir = tmp.newFolder()
        val settings = listOf(BodySetting("${day.minusDays(3)}", maxHr = 200))
        val one = BodyData(listOf(first), settings)
        update(ScoreStore(dir), one)
        val scores = ScoreStore(dir).apply { bodyKey = oldKey(one) }
        // A mark that a second calculation of any row would remove.
        for (row in scores.all().values) scores.put(row.copy(trimp = 1.0))
        val before = files(dir)
        assertFalse(ScoreRows.due(scores, one))
        assertEquals(before, files(dir))
        assertEquals(one.scoreKey, scores.bodyKey)
        // The same when a sync comes first: only its own days.
        scores.bodyKey = oldKey(one)
        update(scores, one)
        assertEquals(before - "$day.json", files(dir) - "$day.json")
        // A new setting at the same start still applies, from its date.
        scores.bodyKey = emptyList()
        assertTrue(ScoreRows.due(scores, one))
        update(scores, one)
        val rows = scores.all()
        assertEquals(1.0, rows.getValue(day.minusDays(4)).trimp)
        assertNotEquals(1.0, rows.getValue(day.minusDays(3)).trimp)
        // With two bases, the rows start again.
        scores.bodyKey = oldKey(one)
        assertTrue(ScoreRows.due(scores, BodyData(listOf(first, later), settings)))
    }

    @Test
    fun equalBasesAreOneBase() {
        val scores = fresh(body(first))
        val equal = body(first, first.copy(from = "$start"), first.copy(from = "${day.minusDays(2)}", vo2Max = null))
        assertEquals(body(first).scoreKey, equal.scoreKey)
        assertFalse(ScoreRows.due(scores, equal))
        assertEquals(0, update(scores, equal))
    }

    /** Only the last 22 days: no row outside the local copy of 30 days changes or goes away. */
    @Test
    fun olderRowsStay() {
        val scores = fresh(body(first))
        val old = (23L..90L).map { i ->
            (scores.all()[day.minusDays(i)] ?: ScoreRow("${day.minusDays(i)}")).copy(trimp = 7.0, hrRest = 60.0, hrMax = 190.0, load = 40)
        }
        old.forEach(scores::put)
        update(scores, body(first.copy(restingHr = null), later))
        update(scores, body(first.copy(maxHr = 180.0, vo2Max = 30.0), later))
        val rows = scores.all()
        for (row in old) assertEquals(row, rows[LocalDate.parse(row.date)])
        assertEquals(180.0, rows.getValue(day.minusDays(22)).hrMax)
    }

    /** The maximum of an earlier base in an old row is not a training peak. */
    @Test
    fun aHigherEarlierBaseIsNotAPeak() {
        val lower = body(first.copy(maxHr = 205.0), first.copy(from = "$start", maxHr = 185.0))
        val scores = ScoreStore(tmp.newFolder())
        scores.put(ScoreRow("${day.minusDays(40)}", hrRest = 60.0, hrMax = 205.0)) // from before peak_hr
        scores.method = Scores.METHOD_VERSION
        scores.bodyKey = lower.scoreKey
        update(scores, lower)
        assertEquals(185.0, scores.all().getValue(day).hrMax)
        assertEquals(Zones(60, 185), Zones.of(mapOf(day.minusDays(1) to ScoreRow("${day.minusDays(1)}", hrRest = 60.0, hrMax = 205.0)),
            lower.on(day), lower.highestMax))
        // The two heart rates of the zones come from the same base.
        assertEquals(Zones(50, 205), Zones.of(mapOf(start.minusDays(1) to ScoreRow("${start.minusDays(1)}", hrRest = 60.0, hrMax = 190.0, peakHr = 0.0)),
            body(first, later).on(start), 205.0))
    }

    // ── Changes in the app ──────────────────────────────────────────────────

    /**
     * "A change applies from today": each earlier row stays equal, also with more than one snapshot of Polar, and with
     * days that are in the archive. The row of today is equal to that of an app with the change from the start.
     */
    @Test
    fun aChangeInTheAppChangesNoEarlierRow() {
        for (polar in listOf(listOf(first), listOf(first, later), listOf(first, later, first.copy(from = "${day.minusDays(2)}", vo2Max = 60.0)))) {
            var clock = day.minusDays(20)
            val local = LocalStore(tmp.newFolder()) { clock }.apply { energyDay(EnergyDay.WALK, day, day.atTime(20, 0), history = 45) }
            val scores = ScoreStore(tmp.newFolder())
            ScoreRows.update(local, scores, null, BodyData(polar), clock, clock)
            // 20 days later: the older days go to the archive, and their rows stay.
            clock = day
            local.prune()
            ScoreRows.update(local, scores, null, BodyData(polar), day.minusDays(20), day)
            assertTrue(local.archive.files().any())
            val before = scores.all()
            assertTrue("${before.size}", before.keys.min() < day.minusDays(40))
            for (change in listOf(BodySetting("$day", maxHr = 215), BodySetting("$day", vo2Max = 30), BodySetting("$day", restingHr = 45, sex = "FEMALE", maxHr = 170))) {
                val body = BodyData(polar, listOf(change.copy(written = "2026-11-10T09:00:00Z")))
                assertTrue(ScoreRows.due(scores, body))
                // As the sync does it: it also calculates yesterday again.
                ScoreRows.update(local, scores, null, body, day.minusDays(1), day)
                val after = scores.all()
                assertEquals(before - day, after - day)
                assertNotEquals("$change", before[day], after[day])
                assertFalse(ScoreRows.due(scores, body))
                // Back to the values before it, on the same day.
                ScoreRows.update(local, scores, null, BodyData(polar), day, day)
                assertEquals(before, scores.all())
            }
        }
    }

    /** 200, then 210, then 200 again: the rows follow each step. */
    @Test
    fun aValueThatComesBackOnTheSameDay() {
        val scores = fresh(body(first))
        val steps = mutableListOf<BodySetting>()
        for ((i, max) in listOf(200, 210, 200).withIndex()) {
            steps += BodySetting("$day", maxHr = max, written = "2026-11-10T09:0$i:00Z")
            val b = BodyData(listOf(first), steps.toList())
            assertTrue("step $i", ScoreRows.due(scores, b))
            update(scores, b)
            assertEquals(max.toDouble(), scores.all().getValue(day).hrMax)
        }
        // Also the two values that an earlier app did not have.
        for ((i, change) in listOf(BodySetting("$day", restingHr = 50), BodySetting("$day", restingHr = 55), BodySetting("$day", vo2Max = 40),
            BodySetting("$day", vo2Max = 50)).withIndex()) {
            steps += change.copy(written = "2026-11-10T09:1$i:00Z")
            assertTrue("$change", ScoreRows.due(scores, BodyData(listOf(first), steps.toList())))
            update(scores, BodyData(listOf(first), steps.toList()))
        }
    }

    /** Without any body data, the first base also gives the earlier days their heart rate part. */
    @Test
    fun theFirstBaseGivesTheEarlierDaysTheirValues() {
        val scores = fresh(BodyData(emptyList()))
        assertNull(scores.all().getValue(day.minusDays(4)).hrMax)
        val base = BodySetting(Body.OLDEST, "FEMALE", "1990-01-01", 172f, 66f, 183, 60, 34, listOf("maxHr"), "2026-11-10T08:00:00Z")
        val one = BodyData(emptyList(), listOf(base))
        assertTrue(ScoreRows.due(scores, one))
        update(scores, one)
        val want = fresh(one).all()
        for (i in 0L..22L) assertEquals("day $i", want[day.minusDays(i)], scores.all()[day.minusDays(i)])
        assertEquals(183.0, scores.all().getValue(day.minusDays(4)).hrMax)
        // A correction on the same day: the earlier days follow it.
        val fixed = BodyData(emptyList(), listOf(base, BodySetting(Body.OLDEST, maxHr = 195, written = "2026-11-10T08:30:00Z")))
        assertTrue(ScoreRows.due(scores, fixed))
        update(scores, fixed)
        val right = fresh(fixed).all()
        for (i in 0L..22L) assertEquals("day $i", right[day.minusDays(i)], scores.all()[day.minusDays(i)])
        assertEquals(195.0, scores.all().getValue(day.minusDays(4)).hrMax)
        update(scores, one)
        val before = scores.all()
        update(scores, BodyData(emptyList(), listOf(base, BodySetting("$day", maxHr = 200, written = "2026-11-10T09:00:00Z"))))
        assertEquals(before - day, scores.all() - day)
        assertEquals(200.0, scores.all().getValue(day).hrMax)
    }

    /** The line of an app from before the two new values stays the same: no row starts again after the update. */
    @Test
    fun theKeyOfThePresentSettingsStays() {
        assertEquals(listOf("2026-11-05 null 180", "2026-11-08 FEMALE null"),
            Body.scoreKey(listOf(BodySetting("2026-11-08", sex = "FEMALE", weightKg = 80f), BodySetting("2026-11-05", maxHr = 180), BodySetting("2026-11-06", weightKg = 81f))))
    }

    /** The word "estimated" on the screens of Load and Energy, and not when a training showed a higher heart rate. */
    @Test
    fun theDetailOfADateKnowsItsEstimates() {
        val b = BodyData(listOf(first), listOf(BodySetting("$start", maxHr = 183, vo2Max = 34, estimated = listOf("maxHr", "vo2Max"))))
        val scores = fresh(b)
        assertEquals(emptySet<String>(), Detail.load(store, scores, start.minusDays(1), b, day).estimated)
        assertEquals(setOf("maxHr", "vo2Max"), Detail.load(store, scores, day, b, day).estimated)
        scores.put(scores.all().getValue(day).copy(hrMax = 191.0))
        assertEquals(setOf("vo2Max"), Detail.load(store, scores, day, b, day).estimated)
    }

    /** test_body.py on the laptop reads the same records. A bad one does not count, and the configuration stays readable. */
    @Test
    fun hostileRecords() {
        val file = JsonParser.parseString(File(System.getProperty("nh.scoreCases"), "../body/cases.json").readText()).asJsonObject
        val hostile = file["hostile"].asJsonArray.map { it.asString }
        assertTrue(hostile.size > 50)
        val good = """{"from":"2026-12-01","maxHr":185,"written":"2026-12-01T08:00:00Z"}"""
        for (text in hostile) {
            // Text that is not JSON at all cannot be a part of the configuration.
            val json = runCatching { JsonParser.parseString(text) }.getOrNull() ?: continue
            assertNull(text, BodyReader.read(json))
            val cfg = Gson().fromJson("""{"deviceId":"X","body":[$text],"changes":[$text,$good,null]}""", Config::class.java)
            assertEquals(text, listOf(185), cfg.settings().map { it.maxHr })
            // As Config.load stores it.
            assertEquals(cfg.settings(), Gson().fromJson(Gson().toJson(cfg), Config::class.java).settings())
        }
        // The score update runs with all of them together.
        val all = hostile.filter { runCatching { JsonParser.parseString(it) }.isSuccess && it != "{" }.joinToString(",")
        val base = """{"from":"2026-11-05","maxHr":205,"written":"2026-11-05T08:00:00Z"}"""
        val settings = Gson().fromJson("""{"changes":[$all,$base]}""", Config::class.java).settings()
        assertEquals(fresh(BodyData(listOf(first), Gson().fromJson("[$base]", Array<BodySetting>::class.java).toList())).all(), fresh(BodyData(listOf(first), settings)).all())
        val correct = file["correct"].asJsonArray.map { Gson().fromJson(it.asString, BodySetting::class.java) }
        assertEquals(listOf(100, 230, null), correct.map { it!!.maxHr })
        assertEquals(listOf(30f, 299.9f, null), correct.map { it.weightKg })
    }

    /** test_body.py on the laptop runs the same cases. */
    @Test
    fun sharedChanges() {
        val gson = Gson()
        val cases = JsonParser.parseString(File(System.getProperty("nh.scoreCases"), "../body/cases.json").readText()).asJsonObject["changes"].asJsonArray
        assertTrue(cases.size() >= 5)
        for (c in cases.map { it.asJsonObject }) {
            val polar = c["snapshots"].asJsonArray.map { gson.fromJson(it, PolarBase::class.java) }
            val settings = c["settings"].asJsonArray.map { gson.fromJson(it, BodySetting::class.java) }
            for (order in listOf(settings, settings.reversed())) {
                val data = BodyData(polar, order)
                for ((date, want) in c["expect"].asJsonObject.entrySet()) {
                    assertEquals("${c["name"]} $date", gson.fromJson(want, BodyValues::class.java), data.on(LocalDate.parse(date)))
                }
                for ((date, want) in c["estimated"].asJsonObject.entrySet()) {
                    assertEquals("${c["name"]} $date", want.asJsonArray.map { it.asString }.toSet(), data.estimatedOn(LocalDate.parse(date)))
                }
            }
        }
    }

    /** test_body.py on the laptop runs the same cases. */
    @Test
    fun sharedPolarCases() {
        val gson = Gson()
        val file = File(System.getProperty("nh.scoreCases"), "../body/cases.json")
        val cases = JsonParser.parseString(file.readText()).asJsonObject["polar"].asJsonArray
        assertTrue(cases.size() >= 7)
        for (c in cases.map { it.asJsonObject }) {
            val polar = c["snapshots"].asJsonArray.map { gson.fromJson(it, PolarBase::class.java) }
            val settings = c["settings"]?.asJsonArray?.map { gson.fromJson(it, BodySetting::class.java) }.orEmpty()
            for ((date, want) in c["expect"].asJsonObject.entrySet()) {
                val d = LocalDate.parse(date)
                val expected = gson.fromJson(want, BodyValues::class.java)
                assertEquals("${c["name"]} $date", expected, Body.on(Body.baseOn(polar, d), settings, d))
                assertEquals("${c["name"]} $date", expected, BodyData(polar, settings).on(d))
            }
        }
    }

    @Test
    fun theConfiguration() {
        val gson = Gson()
        // From before the bases: the values of the setup of the band, on all dates.
        val old = gson.fromJson("""{"deviceId":"X","ftu":{"sex":"FEMALE","maxHr":186,"restingHr":58,"vo2Max":44}}""", Config::class.java)
        assertEquals(BodyValues("FEMALE", 58.0, 186.0, 44.0), old.scoreBody().on(day.minusDays(400)))
        assertNull(gson.fromJson("""{"deviceId":"X"}""", Config::class.java).scoreBody().on(day).maxHr)
        // From phone-setup, with empty values and without the data for the band. The app stores it as JSON again.
        val new = gson.fromJson(gson.toJson(gson.fromJson("""{"deviceId":"X","ftu":null,"body":[{"from":"2026-11-08","maxHr":180}],"polar":[
            {"from":"0001-01-01","sex":null,"restingHr":null,"maxHr":null,"vo2Max":45.0},
            {"from":"2026-11-05","sex":"MALE","restingHr":60.0,"maxHr":190.0,"vo2Max":45.0}]}""", Config::class.java)), Config::class.java)
        assertNull(new.ftuOn(day))
        assertEquals(BodyValues(null, null, null, 45.0), new.scoreBody().on(LocalDate.of(2026, 11, 4)))
        assertEquals(BodyValues("MALE", 60.0, 190.0, 45.0), new.scoreBody().on(LocalDate.of(2026, 11, 5)))
        assertEquals(BodyValues("MALE", 60.0, 180.0, 45.0), new.scoreBody().on(LocalDate.of(2026, 11, 8)))
    }
}
