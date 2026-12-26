package nl.neverhealth.loop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate

/** Score rows from the synthetic person: 20 nights of history, the night to [day], and [day] with one training. */
class ScoreRowsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val day = LocalDate.of(2026, 11, 10)
    private val ftu = Ftu("MALE", "1990-01-01", 180f, 75f, maxHr = 190, restingHr = 60, vo2Max = 45,
        trainingBackground = 20, typicalDay = "MOSTLY_SITTING", sleepGoalMinutes = 480)

    private fun local() = LocalStore(tmp.newFolder()) { day }.apply { synthetic(day, day.atTime(19, 45), nights = 20) }

    /** docs/scores.md, "Where the calculation runs": after a new method version, all days of the local copy. */
    @Test
    fun aNewMethodVersionCalculatesTheLocalCopyAgain() {
        val local = LocalStore(tmp.newFolder()) { day }.apply { synthetic(day, day.atTime(19, 45), nights = 40) }
        local.prune()
        val scores = ScoreStore(tmp.newFolder())
        ScoreRows.update(local, scores, null, ftu, from = day, today = day)
        scores.all().values.forEach { scores.put(it.copy(method = Scores.METHOD_VERSION - 1)) }
        // Without a new version, only the dates from [from] change.
        assertEquals(1, ScoreRows.update(local, scores, null, ftu, from = day, today = day))
        scores.method = Scores.METHOD_VERSION - 1
        ScoreRows.update(local, scores, null, ftu, from = day, today = day)
        // The local copy holds today and the 30 days before it.
        assertEquals(31, scores.all().values.count { it.method == Scores.METHOD_VERSION })
        assertEquals(Scores.METHOD_VERSION, scores.method)
    }

    @Test
    fun rowsFromTheLocalCopy() {
        val scoresDir = tmp.newFolder()
        val scores = ScoreStore(scoresDir)
        val changed = ScoreRows.update(local(), scores, null, ftu, from = day, today = day)
        val rows = scores.all()
        assertEquals(21, changed)
        assertEquals(21, rows.size)
        // Method version 3: no score with fewer than 3 earlier nights with HRV (the first 3 dates), an early
        // score with 3 to 13 (11 dates), and the full score with 14 or more (the last 7 dates).
        assertEquals(18, rows.values.count { it.readiness != null })
        assertNull(rows.getValue(day.minusDays(18)).readiness)
        assertEquals(2, rows.getValue(day.minusDays(18)).readinessNights)
        assertNotNull(rows.getValue(day.minusDays(17)).readiness)
        assertEquals(true, rows.getValue(day.minusDays(7)).readinessEarly)
        assertEquals(13, rows.getValue(day.minusDays(7)).readinessNights)
        assertEquals(false, rows.getValue(day).readinessEarly)
        val today = rows.getValue(day)
        assertNotNull(today.sleep)
        assertNotNull(today.readiness)
        assertNotNull(today.hrvZ)
        // The night to [day] has a low HRV (39 against about 46) and a higher heart rate.
        assertTrue("readiness ${today.readiness}", today.readiness!! < 50)
        // Method version 4: Load from the MET of the band, Load = 100 × A / 33.6 (docs/scores.md, Load).
        val a = today.activeMetH!!
        assertTrue("load ${today.load}", today.load!! in 20..60)
        assertEquals(Scores.roundHalfUp(100 * a / 33.6), today.load)
        assertTrue(today.hrMetH!! >= 0.0 && today.hrMetH!! < a)
        assertNotNull(today.hrRaisedLimit)
        assertEquals(60.0, today.hrRest)
        assertTrue(today.hrMax!! >= 190.0)
        // The arc needs 14 earlier score rows.
        assertNotNull(today.sleepLow)
        assertNull(rows.getValue(day.minusDays(7)).sleepLow)
        // The JSON has the column names of the laptop's scores table.
        val json = File(scoresDir, "$day.json").readText()
        assertTrue(json, "\"sleep_need_s\"" in json && "\"readiness_nights\"" in json && "\"hrv_z\"" in json)
        // A second run changes nothing.
        assertEquals(0, ScoreRows.update(local(), scores, null, ftu, from = day.minusDays(1), today = day))
    }

    @Test
    fun loadWithoutPhysicalData() {
        // Without the settings: Load from the MET only (no heart rate part), and no physical load in Energy.
        val scores = ScoreStore(tmp.newFolder())
        ScoreRows.update(local(), scores, null, null, from = day, today = day)
        val today = scores.all().getValue(day)
        assertNotNull(today.load)
        assertEquals(0.0, today.hrMetH!!, 0.0)
        assertNull(today.physicalLoad)
        assertNotNull(today.sleep)
    }

    @Test
    fun aLowerMaximumApplies() {
        // Only a measured training peak goes to later days, not the maximum of the settings in an earlier row.
        val store = local()
        val scores = ScoreStore(tmp.newFolder())
        ScoreRows.update(store, scores, null, ftu, from = day, today = day)
        val polar = listOf(PolarBase(Body.OLDEST, "MALE", 60.0, 190.0, 45.0), PolarBase("$day", "MALE", 60.0, 150.0, 45.0))
        ScoreRows.update(store, scores, null, BodyData(polar), from = day, today = day)
        val rows = scores.all()
        val peak = ScoreRows.trainings(store, day).maxOf { it.hrMax!! }.toDouble()
        assertTrue("peak $peak", peak > 150 && peak < 190)
        assertEquals(190.0, rows.getValue(day.minusDays(1)).hrMax) // the past day keeps its base
        assertEquals(peak, rows.getValue(day).hrMax)
    }

    @Test
    fun aSettingAppliesFromItsDate() {
        val store = local()
        val scores = ScoreStore(tmp.newFolder())
        // The app before the new install: all rows with the old values.
        ScoreRows.update(store, scores, null, ftu, from = day, today = day)
        val before = scores.all()
        val eve = day.minusDays(1)
        // The command was on [eve], the install comes on [day]: the open day is [day] only.
        val settings = listOf(BodySetting("$eve", maxHr = 200, sex = "FEMALE"))
        ScoreRows.update(store, scores, null, ftu, from = day, today = day, settings = settings)
        val late = scores.all()
        // A new install of the same settings, with all rows from the start: the same values.
        val fresh = ScoreStore(tmp.newFolder())
        ScoreRows.update(store, fresh, null, ftu, from = day, today = day, settings = settings)
        assertEquals(fresh.all().getValue(eve), late.getValue(eve))
        assertEquals(fresh.all().getValue(day), late.getValue(day))
        assertEquals(200.0, late.getValue(eve).hrMax)
        // [day] has the training: a different max and sex give a different TRIMP.
        assertTrue(late.getValue(day).trimp != before.getValue(day).trimp)
        // The days before the start date do not change.
        for ((date, row) in before) if (date.isBefore(eve)) assertEquals(row, late.getValue(date))
        // A second run changes nothing.
        assertEquals(0, ScoreRows.update(store, scores, null, ftu, from = day, today = day, settings = settings))
    }

    @Test
    fun settingsWithTheOldValuesChangeNoScore() {
        val store = local()
        val scores = ScoreStore(tmp.newFolder())
        ScoreRows.update(store, scores, null, ftu, from = day, today = day)
        val before = scores.all()
        val same = listOf(BodySetting("${day.minusDays(1)}", sex = "MALE", maxHr = 190, weightKg = 90f))
        assertEquals(0, ScoreRows.update(store, scores, null, ftu, from = day, today = day, settings = same))
        assertEquals(before, scores.all())
    }

    @Test
    fun aRowFromBeforePeakHrKeepsAMeasuredPeak() {
        val store = local()
        val scores = ScoreStore(tmp.newFolder())
        val eve = day.minusDays(1)
        // A training before the local copy: only the old row holds its peak, above the maximum of Polar.
        scores.put(ScoreRow("$eve", hrMax = 191.0, hrRest = 60.0))
        scores.method = Scores.METHOD_VERSION
        ScoreRows.update(store, scores, null, ftu, from = day, today = day,
            settings = listOf(BodySetting("$day", maxHr = 170)))
        assertEquals(191.0, scores.all().getValue(day).hrMax)
    }

    @Test
    fun sharedBodyCases() {
        val c = com.google.gson.JsonParser.parseString(File(System.getProperty("nh.scoreCases"), "../body/cases.json").readText()).asJsonObject
        val gson = com.google.gson.Gson()
        // The cases hold only the body fields. The other fields of the setup come from [ftu].
        fun ftuOf(o: com.google.gson.JsonElement): Ftu {
            val all = gson.toJsonTree(ftu).asJsonObject
            o.asJsonObject.entrySet().forEach { all.add(it.key, it.value) }
            return gson.fromJson(all, Ftu::class.java)
        }
        val base = ftuOf(c["base"])
        val settings = c["settings"].asJsonArray.map { gson.fromJson(it, BodySetting::class.java) }
        for ((date, want) in c["expect"].asJsonObject.entrySet()) {
            val got = Body.on(base, settings, LocalDate.parse(date))
            val w = ftuOf(want)
            assertEquals(date, listOf(w.sex, w.birthDate, w.heightCm, w.weightKg, w.maxHr),
                listOf(got.sex, got.birthDate, got.heightCm, got.weightKg, got.maxHr))
        }
    }

    @Test
    fun aStoredConfigWithoutSettings() {
        val cfg = com.google.gson.Gson().fromJson("""{"deviceId":"X"}""", Config::class.java)
        assertNull(cfg.ftuOn(day))
    }

    /** The score rows of the local copy with the values of Polar. */
    private fun rowsBefore(store: LocalStore): ScoreStore = ScoreStore(tmp.newFolder()).also {
        ScoreRows.update(store, it, null, ftu, from = day, today = day)
    }

    /** An update of the next day: the change of [day] can then only come from the second calculation. */
    private fun redo(store: LocalStore, scores: ScoreStore, settings: List<BodySetting>) =
        ScoreRows.update(store, scores, null, ftu, from = day.plusDays(1), today = day.plusDays(1), settings = settings)

    @Test
    fun anOldRowWithoutPeakAndALowerSetting() {
        val store = local()
        val eve = day.minusDays(1)
        val peak = ScoreRows.trainings(store, day).maxOf { it.hrMax!! }.toDouble()
        val scores = rowsBefore(store)
        // The rows as an app before peak_hr made them: the max of Polar, without a training that reached it.
        for (d in listOf(eve, day)) scores.put(scores.all().getValue(d).copy(peakHr = null, hrMax = 190.0))
        // The setting starts on [day]: the old max of [eve] is in an earlier row, and it is not a measured peak.
        redo(store, scores, listOf(BodySetting("$day", maxHr = 150)))
        assertEquals(190.0, scores.all().getValue(eve).hrMax)
        assertEquals(peak, scores.all().getValue(day).hrMax)
    }

    @Test
    fun aChangeOfSexOnly() {
        val store = local()
        val scores = rowsBefore(store)
        val male = scores.all().getValue(day)
        redo(store, scores, listOf(BodySetting("$day", sex = "FEMALE")))
        val female = scores.all().getValue(day)
        val expected = Scores.trimp(
            Scores.daySamples(Days.hr247(store, day), ScoreRows.trainings(store, day)), day,
            Scores.Physical(60.0, male.hrMax!!, female = true),
        )
        assertTrue(female.trimp != male.trimp)
        assertEquals(expected, female.trimp!!, 1e-9)
    }

    @Test
    fun theSecondCalculationTakesTheStoredValues() {
        val store = local()
        val settings = listOf(BodySetting("$day", maxHr = 200))
        fun redone(change: (ScoreRow) -> ScoreRow): ScoreRow {
            val scores = rowsBefore(store)
            scores.put(change(scores.all().getValue(day)))
            redo(store, scores, settings)
            return scores.all().getValue(day)
        }
        val plain = redone { it }
        // A night with a low stored Readiness charges less.
        val tired = redone { it.copy(readinessR = -3.0) }
        assertTrue("${tired.energy} < ${plain.energy}", tired.energy!! < plain.energy!!)
        // A higher stored resting heart rate of the day gives less effort from the heart rate.
        val rest = redone { it.copy(restDayHr = it.restDayHr!! + 30) }
        assertTrue("${rest.hrMetH} != ${plain.hrMetH}", rest.hrMetH != plain.hrMetH)
    }

    @Test
    fun theSecondCalculationAlsoDoesTheArcOfLoad() {
        val store = local()
        val scores = rowsBefore(store)
        assertNull(scores.all().getValue(day).loadLow)
        for (i in 2L..21L) scores.put(ScoreRow("${day.minusDays(i)}", load = 70 + (i % 5).toInt()))
        redo(store, scores, listOf(BodySetting("$day", maxHr = 200)))
        val rows = scores.all()
        val arc = Scores.scoreRange(Scores.window(rows, day).map { it.load })!!
        assertEquals(arc.first, rows.getValue(day).loadLow!!, 1e-9)
        assertEquals(arc.second, rows.getValue(day).loadHigh!!, 1e-9)
    }

    @Test
    fun theSecondCalculationStopsAt22Days() {
        val store = local()
        // Heart rate on each of the 30 days of the local copy: the record of the day before, with the other date.
        val record = File(store.dir, "ble_hr247/${day.minusDays(1)}.json").readText()
        for (i in 2L..30L) {
            val d = "${day.minusDays(i)}"
            File(store.dir, "ble_hr247/$d.json").writeText(record.replace("${day.minusDays(1)}", d))
        }
        val scores = rowsBefore(store)
        val before = scores.all()
        ScoreRows.update(store, scores, null, ftu, from = day, today = day,
            settings = listOf(BodySetting("${day.minusDays(30)}", maxHr = 200)))
        val after = scores.all()
        for (i in 1L..22L) assertEquals("day $i", 200.0, after.getValue(day.minusDays(i)).hrMax)
        for (i in 23L..30L) assertEquals("day $i", before[day.minusDays(i)], after[day.minusDays(i)])
    }

    @Test
    fun theKeyOfTheSettingsIsStored() {
        val dir = tmp.newFolder()
        val settings = listOf(BodySetting("$day", maxHr = 200))
        ScoreRows.update(local(), ScoreStore(dir), null, ftu, from = day, today = day, settings = settings)
        assertEquals(bodyOf(ftu, settings).scoreKey, ScoreStore(dir).bodyKey)
        assertTrue(ScoreStore(dir).bodyKey.containsAll(Body.scoreKey(settings)))
    }

    @Test
    fun oneUpdateAtATime() {
        val store = local()
        val scores = rowsBefore(store)
        // This update writes no row, thus only the lock of the update itself can make it wait.
        val other = Thread { ScoreRows.update(store, scores, null, ftu, from = day, today = day) }
        synchronized(scores) {
            other.start()
            other.join(3_000)
            assertTrue(other.isAlive)
        }
        other.join(30_000)
        assertTrue(!other.isAlive)
    }
}
