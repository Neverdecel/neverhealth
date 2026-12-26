package nl.neverhealth.loop

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDate
import java.time.LocalDateTime

/** The training mode without the phone: zones, the recording each second, the record, the journal. Synthetic data only. */
class TrainingModeTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val start = LocalDateTime.of(2026, 11, 10, 18, 0, 0)

    @Test
    fun zonesOnTheHeartRateReserve() {
        val z = Zones(60, 190)
        assertEquals(listOf(125, 138, 151, 164, 177), z.from)
        assertEquals(0, z.of(124))
        assertEquals(1, z.of(125))
        assertEquals(3, z.of(155))
        assertEquals(5, z.of(195))
    }

    @Test
    fun zonesComeFromTheNewestScoreRow() {
        val rows = mapOf(
            LocalDate.of(2026, 11, 9) to ScoreRow("2026-11-09", hrRest = 52.0, hrMax = 190.0),
            LocalDate.of(2026, 11, 10) to ScoreRow("2026-11-10", hrRest = 54.0, hrMax = 191.0),
            LocalDate.of(2026, 11, 11) to ScoreRow("2026-11-11"), // no heart rate yet
        )
        assertEquals(Zones(54, 191), Zones.of(rows, null))
        val ftu = Ftu("MALE", "1990-01-01", 180f, 75f, maxHr = 180, restingHr = 50, vo2Max = 45, trainingBackground = 20, typicalDay = "MOSTLY_SITTING", sleepGoalMinutes = 480)
        assertEquals(Zones(50, 180), Zones.of(emptyMap(), ftu))
        assertEquals(Zones.DEFAULT, Zones.of(emptyMap(), null))
    }

    @Test
    fun zonesUseANewSettingBeforeTheFirstRowOfItsDay() {
        val base = Ftu("MALE", "1990-01-01", 180f, 75f, maxHr = 190, restingHr = 60, vo2Max = 45, trainingBackground = 20, typicalDay = "MOSTLY_SITTING", sleepGoalMinutes = 480)
        fun zones(set: Int, hrMax: Double, peakHr: Double?): Zones {
            val row = ScoreRow("2026-11-09", hrRest = 60.0, hrMax = hrMax, peakHr = peakHr)
            return Zones.of(mapOf(LocalDate.of(2026, 11, 9) to row), base.copy(maxHr = set), base.maxHr)
        }
        assertEquals(Zones(60, 205), zones(205, hrMax = 190.0, peakHr = 0.0))
        assertEquals(Zones(60, 170), zones(170, hrMax = 190.0, peakHr = 0.0))
        assertEquals(Zones(60, 179), zones(170, hrMax = 190.0, peakHr = 179.0))
        // A row from before peak_hr: only a max above the value of Polar is a measured peak.
        assertEquals(Zones(60, 170), zones(170, hrMax = 190.0, peakHr = null))
        assertEquals(Zones(60, 191), zones(170, hrMax = 191.0, peakHr = null))
        assertEquals(Zones(60, 190), zones(190, hrMax = 190.0, peakHr = null))
    }

    @Test
    fun oneSampleEachSecondAlsoWhenTheTickerIsLate() {
        val r = Recorder(Sport.WORKOUT, start, Zones(60, 190), startMs = 0)
        r.onHr(500, 130, emptyList())
        r.tick(500)
        r.tick(3_200) // the ticker slept: seconds 1, 2 and 3 come at once
        assertEquals(listOf(130, 130, 130, 130), r.hrs)
        // No heart rate for more than 5 s: the samples have none.
        r.tick(9_000)
        assertEquals(listOf(130, 130, 130, 130, 130, 130, null, null, null, null), r.hrs)
        val v = r.view()
        assertEquals(10, v.elapsedS)
        assertNull(v.hr)
        assertEquals(130, v.hrAvg)
        assertEquals(listOf(6, 0, 0, 0, 0), v.zoneS) // 130 bpm is Z1
    }

    @Test
    fun distanceIsTheSpeedOverTime() {
        val r = Recorder(Sport.RIDE, start, Zones(60, 190), startMs = 0)
        // 10 m/s (36 km/h) for 60 s, one fix each second.
        for (s in 0..60) {
            r.onSpeed(s * 1_000L, 10.0)
            r.tick(s * 1_000L)
        }
        val v = r.view()
        assertEquals(600.0, v.distanceM, 0.01)
        assertEquals(36.0, v.kmh!!, 0.01)
        assertEquals(36.0, v.kmhAvg!!, 0.01)
    }

    @Test
    fun standingStillAddsNoDistance() {
        val r = Recorder(Sport.RIDE, start, Zones(60, 190), startMs = 0)
        // GPS noise at a traffic light: some tenths of a metre per second.
        for (s in 0..30) r.onSpeed(s * 1_000L, if (s % 2 == 0) 0.4 else 0.2)
        r.tick(30_000)
        assertEquals(0.0, r.view().distanceM, 0.0)
        assertNull(r.view().kmhAvg)
        assertEquals(0.0, r.view().kmh!!, 0.0)
    }

    @Test
    fun aLongGpsGapAddsNoDistanceAndAPoorFixIsIgnored() {
        val r = Recorder(Sport.RIDE, start, Zones(60, 190), startMs = 0)
        r.onSpeed(0, 8.0)
        r.onSpeed(30_000, 8.0) // tunnel: 30 s without a fix
        r.onSpeed(31_000, 8.0, accuracyMps = 5.0) // poor: ignored
        r.onSpeed(32_000, 8.0)
        r.tick(32_000)
        assertEquals(16.0, r.view().distanceM, 0.01) // only 30 → 32 s
        // The speed is shown only while fixes come in.
        r.tick(36_000)
        assertNull(r.view().kmh)
    }

    @Test
    fun climbCountsOnlyRealSteps() {
        val r = Recorder(Sport.RIDE, start, Zones(60, 190), startMs = 0)
        // Barometer noise of ±1 m around 10 m: no climb.
        repeat(60) { r.onAltitude(10.0 + if (it % 2 == 0) 1.0 else -1.0) }
        r.tick(0)
        assertEquals(0.0, r.climbs.last()!!, 0.5)
        // A hill of 30 m and back down.
        repeat(120) { r.onAltitude(40.0) }
        repeat(120) { r.onAltitude(10.0) }
        r.tick(1_000)
        assertEquals(30.0, r.climbs.last()!!, 1.0)
    }

    @Test
    fun theRecordHasNoPosition() {
        val r = Recorder(Sport.RIDE, start, Zones(60, 190), startMs = 0)
        r.onHr(0, 140, listOf(430, 428))
        r.onSpeed(0, 7.0)
        r.tick(0)
        r.onSpeed(1_000, 7.0)
        r.onHr(1_000, 165, listOf(375))
        r.tick(1_000)
        r.bandExercise = true
        val o = r.record("test")
        assertEquals("ride", o.get("sport").asString)
        assertEquals("2026-11-10T18:00", o.get("start").asString)
        assertEquals(2, o.get("duration_s").asInt)
        assertTrue(o.get("band_exercise").asBoolean)
        assertEquals("[140,165]", o.get("hr").toString())
        assertEquals("[25.2,25.2]", o.get("speed_kmh").toString())
        assertEquals("[0.0,7.0]", o.get("distance_cum_m").toString())
        assertEquals("[430,428,375]", o.get("rr_ms").toString())
        assertEquals("[0,1,0,1,0]", o.get("zone_s").toString()) // 140 in Z2, 165 in Z4
        assertEquals("[125,138,151,164,177]", o.getAsJsonObject("zones").get("from_bpm").toString())
        for (k in listOf("lat", "lon", "latitude", "longitude", "route", "position")) assertFalse(o.toString().contains("\"$k"))
        // A workout has no speed at all.
        val w = Recorder(Sport.WORKOUT, start, Zones(60, 190), startMs = 0).apply { tick(0) }.record("test")
        assertFalse(w.has("speed_kmh") || w.has("distance_m"))
    }

    @Test
    fun theJournalGivesTheSameRecord() {
        val lines = mutableListOf<String>()
        val r = Recorder(Sport.RIDE, start, Zones(60, 190), startMs = 0, journal = { lines.add(it) }, placement = Placement.UPPER_ARM)
        for (s in 0..20) {
            r.onHr(s * 1_000L, 120 + s, listOf(500))
            r.onSpeed(s * 1_000L, 5.0 + s * 0.1)
            r.onAltitude(10.0 + s)
            if (s % 2 == 0) r.onSkin(s * 1_000L, 31.0 + s * 0.013)
            if (s % 3 == 0) r.onPpi(s * 1_000L, listOf(PpiBeat(520, 8, s == 9, true), PpiBeat(510, 6, false, true)))
            r.tick(s * 1_000L)
        }
        r.bandExercise = true
        val back = Recorder.fromJournal(lines)!!
        assertEquals(r.record("test").toString(), back.record("test").toString())
        assertEquals(Placement.UPPER_ARM, back.placement)
    }

    private fun journal(at: LocalDateTime = start): List<String> = mutableListOf<String>().also { lines ->
        val r = Recorder(Sport.RIDE, at, Zones(60, 190), startMs = 0, journal = { lines.add(it) })
        for (s in 0..20) { r.onHr(s * 1_000L, 120 + s, listOf(500)); r.tick(s * 1_000L) }
    }

    /** The memory runs out while the app reads a journal: at the open, or in a line. The journal is the only copy. */
    @Test
    fun aJournalStaysWhenTheMemoryOrTheDiskFails() {
        val dir = tmp.newFolder()
        val file = java.io.File(dir, Journal.ACTIVE).apply { writeText(journal().joinToString("\n")) }
        val text = file.readText()
        val log = mutableListOf<String>()
        for (why in listOf<() -> Throwable>({ OutOfMemoryError("test") }, { java.io.IOException("read failed: EIO") })) {
            val bad = object : Disk() { override fun read(file: java.io.File) = throw why() }
            Journal.recover(dir, bad, log::add) { error("nothing to save") }
            // The save itself can also fail.
            Journal.recover(dir, Disk(), log::add) { throw why() }
        }
        assertEquals(text, file.readText())
        assertEquals(4, log.count { "het dagboek blijft" in it })

        // A new training does not replace it, and the next start saves both.
        Journal.setAside(dir, now = 5)
        assertFalse(file.exists())
        file.writeText(journal(start.plusDays(1)).joinToString("\n"))
        Journal.setAside(dir, now = 5)
        assertEquals(2, dir.list()!!.size)
        val saved = mutableListOf<Recorder>()
        Journal.recover(dir, Disk(), log::add, saved::add)
        assertEquals(listOf(start, start.plusDays(1)), saved.map { it.start })
        assertEquals(listOf(21, 21), saved.map { it.hrs.size })
        assertEquals(0, dir.list()!!.size)
    }

    /** Gson can hide a lack of memory in its own exception. A real one depends on the size of the memory, thus the text shows the rule. */
    @Test
    fun aLackOfMemoryInAJournalLineIsAnError() {
        val hidden = com.google.gson.JsonParseException("x", OutOfMemoryError("test"))
        org.junit.Assert.assertThrows(NoMemory::class.java) { readOrDamaged { throw hidden } }
        val source = java.io.File("src/main/java/nl/neverhealth/loop/TrainingMode.kt").readText().substringAfter("fun fromJournal").substringBefore("private fun JsonArray")
        assertEquals(2, Regex("readOrDamaged \\{ JsonParser").findAll(source).count())
        assertFalse("runCatching" in source)
        // A damaged line still does not stop the others, and a damaged first line gives nothing.
        val lines = journal()
        assertEquals(20, Recorder.fromJournal(lines.toMutableList().also { l -> l[l.indexOfLast { it.startsWith("[") }] = "[1," })!!.hrs.size)
        assertNull(Recorder.fromJournal(listOf("{") + lines.drop(1)))
    }

    @Test
    fun theRecordKeepsThePlacementTheSkinTemperatureAndEachPpiBeat() {
        val r = Recorder(Sport.RIDE, start, Zones(60, 190), startMs = 10_000, placement = Placement.UPPER_ARM)
        r.onSkin(10_000, 31.234)
        r.tick(10_000)
        r.tick(11_000)
        // A stale skin value: after more than 10 s without a new one, the second has none.
        r.tick(21_000)
        // Two beats in one message: the last one arrived now, the first one interval before it.
        r.onPpi(21_500, listOf(PpiBeat(800, 12, true, true), PpiBeat(750, 9, false, true)))
        r.onPpi(22_000, listOf(PpiBeat(0, 0, false, false))) // no interval: ignored
        r.onSkin(22_000, 50.0) // not a skin temperature: ignored
        val o = r.record("test")
        assertEquals("upper_arm", o.get("placement").asString)
        val skin = o.getAsJsonArray("skin_c")
        assertEquals(12, skin.size())
        assertEquals(31.23, skin[0].asDouble, 1e-9)
        assertEquals(31.23, skin[10].asDouble, 1e-9)
        assertTrue(skin[11].isJsonNull)
        val ppi = o.getAsJsonObject("ppi")
        assertEquals("[10750,11500]", ppi.get("t_ms").toString())
        assertEquals("[800,750]", ppi.get("ms").toString())
        assertEquals("[12,9]", ppi.get("error_ms").toString())
        assertEquals("[1,0]", ppi.get("blocker").toString())
        assertEquals("[1,1]", ppi.get("contact").toString())
        assertNull(r.view().skinC) // the newest second had no fresh value
        // Without the extras, the record has no empty fields for them, and the wrist is the default.
        val w = Recorder(Sport.WORKOUT, start, Zones(60, 190), startMs = 0).apply { tick(0) }.record("test")
        assertFalse(w.has("skin_c") || w.has("ppi"))
        assertEquals("wrist", w.get("placement").asString)
    }

    @Test
    fun aPhoneRecordingCountsOnlyWithoutABandFile() {
        val store = LocalStore(tmp.newFolder())
        fun ride(at: LocalDateTime, seconds: Int): Recorder =
            Recorder(Sport.RIDE, at, Zones(60, 190), startMs = 0).apply {
                for (s in 0 until seconds) { onHr(s * 1_000L, 150, emptyList()); tick(s * 1_000L) }
            }
        val a = ride(start, 600)
        val b = ride(start.plusHours(2), 600)
        store.put(PhoneTraining.KIND, PhoneTraining.key(a.start), PhoneTraining.SOURCE, JsonParser.parseString(a.record("test").toString()))
        store.put(PhoneTraining.KIND, PhoneTraining.key(b.start), PhoneTraining.SOURCE, JsonParser.parseString(b.record("test").toString()))
        val both = Days.trainingsOf(store, listOf("2026-11-10"))
        assertEquals(listOf(start, start.plusHours(2)), both.map { it.start })
        assertEquals(600, both[0].hr.size)
        assertEquals(150, both[0].hrAvg)

        // The band recorded the first ride itself: its file counts, the phone recording of that time does not.
        store.raw("ble_training", "2026-11-10_U-0-20261110-E-180100-TSESS.BPB",
            TestPb.session(start.plusMinutes(1), 600, List(600) { 140 }, kcal = 200, avg = 140, max = 150))
        val merged = Days.trainingsOf(store, listOf("2026-11-10"))
        assertEquals(listOf(start.plusMinutes(1), start.plusHours(2)), merged.map { it.start })
        assertEquals(140, merged[0].hrAvg)

        val p = PhoneTraining.parse(store.data(PhoneTraining.KIND, PhoneTraining.key(a.start)))!!
        assertEquals(Sport.RIDE, p.sport)
        assertEquals(start.plusSeconds(600), p.end)
    }
}
