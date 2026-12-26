package nl.neverhealth.loop

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.util.zip.GZIPInputStream

/** The body values that the user gives in the app: the form, the stored changes and their objects in the bucket. Invented values. */
class BodyStoreTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val today = LocalDate.of(2026, 11, 10)
    private val at = Instant.parse("2026-11-10T09:15:30.123Z")
    private val empty = Config("https://example.invalid", "b", "id", "secret", "key", "X")
    private val polar = empty.copy(ftu = Ftu("MALE", "1990-01-01", 180f, 75.4f, maxHr = 190, restingHr = 60, vo2Max = 45,
        trainingBackground = 30, typicalDay = "MOSTLY_MOVING", sleepGoalMinutes = 420))
    private val log = mutableListOf<String>()
    private fun store(dir: File = File(tmp.root, "body"), disk: Disk = Disk()) = BodyStore(dir, disk, log::add)
    private fun Config.with(store: BodyStore) = copy(app = store.all(), damaged = store.damaged(), unseen = store.unseen())
    // No encryption here: CryptoTest checks the sealed format.
    private fun outbox() = Outbox(File(tmp.root, "outbox"), Sealer(ByteArray(32)) { m, _ -> m }) { "2026-11-10T10:00:00Z" }

    private val filled = BodyForm("FEMALE", "1", "1", "1990", "172", "66", unknown = setOf("maxHr", "restingHr", "vo2Max"))

    // ── The form ────────────────────────────────────────────────────────────

    @Test
    fun theFirstUseGivesAllValuesAndTheEstimates() {
        val now = empty.bodyNow(today)
        assertTrue(now.first)
        assertEquals(setOf("sex", "birthDate", "heightCm", "weightKg", "maxHr", "restingHr", "vo2Max"), BodyForm.of(now).check(now, today).errors.keys)
        val c = filled.check(now, today)
        assertEquals(emptyMap<String, String>(), c.errors)
        assertEquals(BodySetting("$today", "FEMALE", "1990-01-01", 172f, 66f, 183, 60, 34, listOf("maxHr", "restingHr", "vo2Max")), c.change)
    }

    @Test
    fun onlyTheChangedValuesAreStored() {
        val now = polar.bodyNow(today)
        val form = BodyForm.of(now)
        assertEquals(listOf("1", "1", "1990", "180", "75.4", "190", "60", "45"),
            listOf(form.day, form.month, form.year, form.height, form.weight, form.maxHr, form.restingHr, form.vo2Max))
        assertNull(form.check(now, today).change)
        assertEquals(BodySetting("$today", weightKg = 77.5f), form.copy(weight = "77,5").check(now, today).change)
        assertEquals(BodySetting("$today", maxHr = 183, estimated = listOf("maxHr")), form.copy(unknown = setOf("maxHr")).check(now, today).change)
        // An empty field without a value before it is not an error, and gives no estimate by itself.
        val gap = now.copy(vo2Max = null)
        assertEquals(BodySetting("$today", weightKg = 80f), BodyForm.of(gap).copy(weight = "80").check(gap, today).change)
        assertTrue("vo2Max" in BodyForm.of(now).copy(vo2Max = "").check(now, today).errors)
        // The state of the activity.
        assertEquals(filled.copy(tried = true), BodyForm.of(filled.copy(tried = true).toList()))
        assertEquals(BodyForm(), BodyForm.of(BodyForm().toList()))
    }

    /** One time: a birthday and a new weight do not change an estimate. */
    @Test
    fun anEstimateStaysAsItWas() {
        val now = BodyNow("FEMALE", "1990-01-01", 172f, 66f, 183, 60, 34, setOf("maxHr", "restingHr", "vo2Max"))
        val later = today.plusYears(10)
        assertEquals(BodySetting("$later", weightKg = 90f), BodyForm.of(now).copy(weight = "90").check(now, later).change)
        // The same number, now from the user: it is not estimated any more.
        assertEquals(BodySetting("$today", maxHr = 183), BodyForm.of(now).copy(maxHr = "183", unknown = setOf("restingHr", "vo2Max")).check(now, today).change)
    }

    /** The estimate was from a wrong value: a new one, on the first day for all days, later from that day. */
    @Test
    fun aCorrectionCalculatesTheEstimateAgain() {
        val later = BodyNow("FEMALE", "1960-01-01", 172f, 66f, 162, 60, 22, setOf("maxHr", "restingHr", "vo2Max"))
        for (now in listOf(later, later.copy(firstDay = true))) {
            val form = BodyForm.of(now)
            assertEquals(BodySetting("$today", birthDate = "1990-01-01", maxHr = 183, vo2Max = 34, estimated = listOf("maxHr", "vo2Max")),
                form.copy(year = "1990").check(now, today).change)
            assertEquals(BodySetting("$today", sex = "MALE", vo2Max = 36, estimated = listOf("vo2Max")), form.copy(sex = "MALE").check(now, today).change)
            // The user gave this maximum: it stays.
            val own = now.copy(maxHr = 170, estimated = setOf("vo2Max"))
            assertNull(BodyForm.of(own).copy(year = "1990").check(own, today).change!!.maxHr)
        }
        // The weight: only on the first day.
        assertEquals(BodySetting("$today", weightKg = 80f), BodyForm.of(later).copy(weight = "80").check(later, today).change)
        val firstDay = later.copy(firstDay = true)
        assertEquals(BodySetting("$today", weightKg = 80f, vo2Max = 18, estimated = listOf("vo2Max")), BodyForm.of(firstDay).copy(weight = "80").check(firstDay, today).change)
        // A cleared field, and then "I don't know" again.
        val grown = later.copy(weightKg = 80f)
        assertNull(BodyForm.of(grown).check(grown, today).change)
        assertEquals(BodySetting("$today", vo2Max = 18, estimated = listOf("vo2Max")), BodyForm.of(grown).copy(again = setOf("vo2Max")).check(grown, today).change)
        assertEquals(setOf("vo2Max"), BodyForm.of(BodyForm(again = setOf("vo2Max")).toList()).again)
        // Through the store: the first values with a wrong year, corrected on the same day.
        val s = store()
        s.save(empty, filled.copy(year = "1960").check(empty.bodyNow(today), today).change!!, today, at, ::outbox)
        val now = empty.with(s).bodyNow(today)
        s.save(empty.with(s), BodyForm.of(now).copy(year = "1990").check(now, today).change!!, today, at.plusSeconds(60), ::outbox)
        assertEquals(183.0, empty.with(s).scoreBody().on(today.minusYears(1)).maxHr!!, 0.0)
        assertEquals(setOf("maxHr", "restingHr", "vo2Max"), empty.with(s).scoreBody().estimatedOn(today))
    }

    @Test
    fun wrongValues() {
        val now = polar.bodyNow(today)
        val form = BodyForm.of(now)
        fun bad(f: BodyForm) = f.check(now, today).also { assertNull("$f", it.change) }.errors.keys.toList()
        assertEquals(listOf("birthDate"), bad(form.copy(day = "31", month = "2")))
        assertEquals(listOf("birthDate"), bad(form.copy(year = "2020")))
        assertEquals(listOf("birthDate"), bad(form.copy(year = "")))
        assertEquals(listOf("heightCm"), bad(form.copy(height = "17")))
        assertEquals(listOf("weightKg"), bad(form.copy(weight = "7..5")))
        assertEquals(listOf("weightKg"), bad(form.copy(weight = "301")))
        assertEquals(listOf("maxHr"), bad(form.copy(maxHr = "231")))
        assertEquals(listOf("restingHr"), bad(form.copy(restingHr = "121")))
        assertEquals(listOf("vo2Max"), bad(form.copy(vo2Max = "9")))
        assertEquals(listOf("maxHr"), bad(form.copy(maxHr = "100", restingHr = "110")))
        // The equations are for age 20 to 79.
        assertEquals(listOf("maxHr", "vo2Max"), bad(form.copy(year = "1940", unknown = setOf("maxHr", "vo2Max", "restingHr"))))
        val first = empty.bodyNow(today)
        assertEquals(setOf("birthDate", "maxHr", "vo2Max"), filled.copy(day = "", month = "", year = "").check(first, today).errors.keys)
    }

    /** test_body.py has the same file; only the app calculates these. */
    @Test
    fun sharedEstimates() {
        val cases = JsonParser.parseString(File(System.getProperty("nh.scoreCases"), "../body/cases.json").readText()).asJsonObject["estimates"].asJsonArray
        assertTrue(cases.size() >= 7)
        fun int(o: JsonObject, k: String) = o[k].takeIf { !it.isJsonNull }?.asInt
        for (c in cases.map { it.asJsonObject }) {
            val age = c["age"].asInt
            assertEquals("$c", int(c, "maxHr"), Body.estimateMaxHr(age))
            assertEquals("$c", int(c, "vo2Max"), Body.estimateVo2max(age, c["sex"].asString == "FEMALE", c["weightKg"].asFloat))
        }
        assertEquals(36, Body.age(LocalDate.of(1990, 11, 10), today))
        assertEquals(35, Body.age(LocalDate.of(1990, 11, 11), today))
    }

    // ── The stored changes ──────────────────────────────────────────────────

    @Test
    fun theFirstBaseAppliesToAllDaysAndAChangeOfTheNextDayFromThatDay() {
        val s = store()
        s.save(empty, filled.check(empty.bodyNow(today), today).change!!, today, at, ::outbox)
        val cfg = empty.with(s)
        assertEquals(BodyValues("FEMALE", 60.0, 183.0, 34.0), cfg.scoreBody().on(today.minusYears(3)))
        assertFalse(cfg.bodyNow(today).first)
        val next = today.plusDays(1)
        assertFalse(cfg.bodyNow(next).firstDay)
        s.save(cfg, BodySetting("", maxHr = 190), next, at.plusSeconds(86_400), ::outbox)
        val body = empty.with(s).scoreBody()
        assertEquals(183.0, body.on(today).maxHr!!, 0.0)
        assertEquals(190.0, body.on(next).maxHr!!, 0.0)
        assertEquals(setOf("maxHr", "restingHr", "vo2Max"), body.estimatedOn(today))
        assertEquals(setOf("restingHr", "vo2Max"), body.estimatedOn(next))
        assertEquals(listOf(Body.OLDEST, "$next"), s.all().map { it.from })
    }

    /** A mistake in the very first values: each correction on the same day replaces them for all days. */
    @Test
    fun aCorrectionOnTheFirstDayAppliesToAllDays() {
        val s = store()
        s.save(empty, filled.check(empty.bodyNow(today), today).change!!, today, at, ::outbox)
        for ((i, max) in listOf(190, 195).withIndex()) {
            assertTrue(empty.with(s).bodyNow(today).firstDay)
            s.save(empty.with(s), BodySetting("", maxHr = max), today, at.plusSeconds(60L * (i + 1)), ::outbox)
        }
        // The next day: the day of the first values counts, not the day of the last correction.
        s.save(empty.with(s), BodySetting("", maxHr = 170), today.plusDays(1), at.plusSeconds(86_400), ::outbox)
        val body = empty.with(s).scoreBody()
        assertEquals(195.0, body.on(today.minusYears(3)).maxHr!!, 0.0)
        assertEquals(195.0, body.on(today).maxHr!!, 0.0)
        assertEquals(170.0, body.on(today.plusDays(1)).maxHr!!, 0.0)
        assertFalse(empty.with(s).bodyNow(today).firstDay)
        assertEquals(4, s.all().size) // each one is its own record
    }

    /** A second phone gave first values one day later, within the 48 hours: the oldest record still tells the first day. */
    @Test
    fun theOldestRecordTellsTheFirstDay() {
        val one = BodySetting(Body.OLDEST, maxHr = 183, written = "2026-11-10T09:00:00Z")
        val two = BodySetting(Body.OLDEST, maxHr = 190, written = "2026-11-11T10:00:00Z")
        for (order in listOf(listOf(one, two), listOf(two, one))) {
            assertEquals(today, Body.firstDay(order, java.time.ZoneOffset.UTC))
        }
    }

    /** Polar and the laptop never give a first base: a change on the same day applies from that day. */
    @Test
    fun onlyTheFirstValuesOfTheAppCanChangeForAllDays() {
        val laptop = empty.copy(changes = listOf(BodySetting("$today", maxHr = 170, written = "2026-11-10T08:00:00Z")))
        val snapshot = empty.copy(polar = listOf(PolarBase("$today", "MALE", 60.0, 170.0, 45.0)))
        for ((i, cfg) in listOf(polar, laptop, snapshot).withIndex()) {
            val s = store(File(tmp.root, "body$i"))
            repeat(2) {
                assertFalse(cfg.with(s).bodyNow(today).firstDay)
                s.save(cfg.with(s), BodySetting("", maxHr = 180 + it), today, at.plusSeconds(60L * it), ::outbox)
            }
            assertEquals(listOf("$today", "$today"), s.all().map { it.from })
        }
        // The laptop set a value after the first base: the correction then applies from today, above that value.
        val s = store()
        s.save(empty, filled.check(empty.bodyNow(today), today).change!!, today, at.minusSeconds(7200), ::outbox)
        s.save(laptop.with(s), BodySetting("", maxHr = 181), today, at, ::outbox)
        assertEquals(181, laptop.with(s).bodyNow(today).maxHr)
        assertEquals(183.0, laptop.with(s).scoreBody().on(today.minusDays(1)).maxHr!!, 0.0)
    }

    /** Each kind of present value stops a base for all days. */
    @Test
    fun aPresentValueStopsAFirstBase() {
        assertFalse(polar.bodyNow(today).first)
        assertFalse(empty.copy(polar = listOf(PolarBase(Body.OLDEST, vo2Max = 40.0))).bodyNow(today).first)
        assertFalse(empty.copy(body = listOf(BodySetting("2026-11-01", weightKg = 70f))).bodyNow(today).first)
        assertTrue(empty.copy(polar = listOf(PolarBase(Body.OLDEST)), body = emptyList()).bodyNow(today).first)
    }

    /** The clock of the phone went back, or the laptop had a wrong clock: the last change of the user still wins. */
    @Test
    fun theLastChangeWinsWithAWrongClock() {
        val s = store()
        val cfg = polar.copy(changes = listOf(BodySetting("$today", maxHr = 170, written = "2026-11-10T11:00:00+01:00")))
        s.save(cfg, BodySetting("", maxHr = 180), today, Instant.parse("2026-11-10T08:00:00Z"), ::outbox)
        assertEquals(180, cfg.with(s).bodyNow(today).maxHr)
        s.save(cfg.with(s), BodySetting("", maxHr = 181), today, Instant.parse("2026-11-10T07:00:00Z"), ::outbox)
        assertEquals(181, cfg.with(s).bodyNow(today).maxHr)
        // After a flight to the west, it is the day before.
        s.save(cfg.with(s), BodySetting("", maxHr = 182), today.minusDays(1), at, ::outbox)
        assertEquals(182, cfg.with(s).bodyNow(today).maxHr)
        assertEquals(3, s.all().size)
    }

    @Test
    fun aFailedWriteChangesNothing() {
        store().add(BodySetting("", maxHr = 180), emptyList(), first = false, today, at)
        val full = object : Disk() { override fun sync(out: java.io.FileOutputStream) = throw IOException("full") }
        assertThrows(IOException::class.java) { store(disk = full).add(BodySetting("", maxHr = 190), emptyList(), first = false, today, at) }
        assertEquals(listOf(180), store().all().map { it.maxHr })
        // One unreadable file does not take the others away, and stays.
        File(tmp.root, "body/2026-11-09T00-00-00Z.json").writeText("{")
        assertEquals(listOf(180), store().all().map { it.maxHr })
        assertEquals(2, File(tmp.root, "body").list()!!.size)
    }

    /** The first values are unreadable: the app does not ask for first values again, because they would change all days. */
    @Test
    fun aDamagedFileIsNotAFirstUse() {
        val s = store()
        val file = File(tmp.root, "body/2026-11-09T00-00-00Z.json")
        for (text in listOf("{", "", """{"from":"0001-01-01","maxHr":1e9,"written":"2026-11-09T00:00:00Z"}""")) {
            file.parentFile!!.mkdirs()
            file.writeText(text)
            val now = empty.with(s).bodyNow(today)
            assertTrue(now.unseen)
            assertFalse(now.first || now.firstDay)
        }
        // After a save, the line on the screen goes away. The file stays, and the rule stays.
        s.save(empty.with(s), BodySetting("", maxHr = 180), today, at, ::outbox)
        val now = empty.with(s).bodyNow(today)
        assertEquals(listOf("$today"), s.all().map { it.from })
        assertFalse(now.unseen || now.first || now.firstDay)
        assertTrue(s.damaged())
        assertTrue(File(file.path + ".damaged").exists())
    }

    /** Too little memory is not a damaged file: no score runs without the value, and the good file keeps its name. */
    @Test
    fun tooLittleMemoryIsNotADamagedChange() {
        val disk = NoMemoryTest.Poor()
        val s = store(disk = disk)
        s.add(BodySetting("", maxHr = 180), emptyList(), first = false, today, at)
        val bad = File(tmp.root, "body/2026-11-09T00-00-00Z.json").apply { writeText("{") }
        val names = File(tmp.root, "body").list()!!.toSet()
        log.clear()
        disk.poor = { it.name != bad.name }
        for (read in listOf<() -> Any>({ s.all() }, { s.seen() }, { s.queue(outbox()) })) {
            assertThrows(NoMemory::class.java) { read() }
            assertEquals(names, File(tmp.root, "body").list()!!.toSet())
        }
        // A new change is also not stored: it needs the time of the last one.
        assertThrows(NoMemory::class.java) { s.save(polar, BodySetting("", maxHr = 190), today, at, ::outbox) }
        assertEquals(names, File(tmp.root, "body").list()!!.toSet())
        // Only the file that is really damaged gets the other name.
        disk.poor = { false }
        s.seen()
        assertEquals(names - bad.name + "${bad.name}.damaged", File(tmp.root, "body").list()!!.toSet())
        assertEquals(listOf(180), s.all().map { it.maxHr })
    }

    /** Without a damaged file: [BodyStore.damaged] and [BodyStore.unseen] give no answer. */
    @Test
    fun tooLittleMemoryGivesNoAnswerAboutTheFiles() {
        val disk = NoMemoryTest.Poor()
        val s = store(disk = disk)
        s.add(BodySetting("", maxHr = 180), emptyList(), first = false, today, at)
        disk.poor = { true }
        assertThrows(NoMemory::class.java) { s.damaged() }
        assertThrows(NoMemory::class.java) { s.unseen() }
        disk.poor = { false }
        assertFalse(s.damaged() || s.unseen())
    }

    /** The log goes to the bucket and to the laptop: it says only that a value changed. */
    @Test
    fun theLogHoldsNoValue() {
        store().save(empty, filled.check(empty.bodyNow(today), today).change!!, today, at) { throw IOException("66 kg") }
        assertEquals(2, log.size)
        for (v in listOf("183", "172", "66", "1990", "34", "60", "FEMALE")) assertTrue("$v in $log", log.none { v in it })
    }

    // ── The setup of the band ───────────────────────────────────────────────

    @Test
    fun theOwnValuesSetUpTheBand() {
        assertNull(empty.ftuOn(today))
        val s = store()
        s.save(empty, filled.check(empty.bodyNow(today), today).change!!, today, at, ::outbox)
        assertEquals(Ftu("FEMALE", "1990-01-01", 172f, 66f, 183, 60, 34, 10, "MOSTLY_SITTING", 480), empty.with(s).ftuOn(today))
        s.save(polar, BodySetting("", restingHr = 55, vo2Max = 47), today, at.plusSeconds(1), ::outbox)
        // With Polar, the other values of its setup stay.
        val ftu = polar.copy(app = s.all().takeLast(1)).ftuOn(today)!!
        assertEquals(listOf(55, 47, 190, 30, 420), listOf(ftu.restingHr, ftu.vo2Max, ftu.maxHr, ftu.trainingBackground, ftu.sleepGoalMinutes))
    }

    // ── The bucket ──────────────────────────────────────────────────────────

    private class Bucket : ObjectStore {
        val objects = linkedMapOf<String, ByteArray>()
        val puts = mutableListOf<String>()
        override fun put(name: String, body: ByteArray, condition: PutIf): String? {
            puts += name
            objects[name] = body
            return "e"
        }
    }

    private fun Bucket.open(name: String) = objects.getValue(name).let { b ->
        JsonParser.parseString(String(GZIPInputStream(b.copyOfRange(Sealer.MAGIC.size, b.size).inputStream()).readBytes())).asJsonObject
    }

    private fun upload(b: Bucket) = uploadPending(outbox(), b, PhoneCopy({ _, _ -> null }, {}), log::add)

    @Test
    fun eachChangeIsItsOwnObject() {
        val s = store()
        val b = Bucket()
        s.save(empty, filled.check(empty.bodyNow(today), today).change!!, today, at, ::outbox)
        upload(b)
        // Two changes at the same moment also have two names.
        repeat(2) { s.save(empty.with(s), BodySetting("", maxHr = 185 + it), today, at, ::outbox) }
        upload(b)
        s.queue(outbox()) // each start of the app
        assertEquals(0, upload(b))
        assertEquals(listOf("raw/_phone_body/2026-11-10T09-15-30.123Z.json.nh", "raw/_phone_body/2026-11-10T09-15-30.124Z.json.nh",
            "raw/_phone_body/2026-11-10T09-15-30.125Z.json.nh"), b.puts)
        // remote.valid_name on the laptop accepts these names.
        assertTrue(b.puts.all { Regex("raw/[a-z0-9_]+/[A-Za-z0-9._-]+").matches(it.removeSuffix(".nh")) })
        val first = b.open(b.puts[0])
        assertEquals("_phone_body", first["kind"].asString)
        assertEquals(JsonParser.parseString("""{"from":"0001-01-01","sex":"FEMALE","birthDate":"1990-01-01","heightCm":172.0,"weightKg":66.0,"maxHr":183,
            "restingHr":60,"vo2Max":34,"estimated":["maxHr","restingHr","vo2Max"],"written":"2026-11-10T09:15:30.123Z"}"""), first["data"])
        assertEquals(JsonParser.parseString("""{"from":"0001-01-01","maxHr":186,"written":"2026-11-10T09:15:30.125Z"}"""), b.open(b.puts[2])["data"])
    }

    /** The upload removes a damaged waiting file of this kind. The next start of the app queues it again. */
    @Test
    fun aDamagedOrLostUploadComesBack() {
        val s = store()
        val b = Bucket()
        s.save(empty, BodySetting("", maxHr = 185), today, at, ::outbox)
        outbox().pending().single().second.writeBytes(ByteArray(10))
        assertEquals(0, upload(b))
        s.queue(outbox())
        assertEquals(1, upload(b))
        assertEquals(185, b.open(b.puts.single())["data"].asJsonObject["maxHr"].asInt)
        // The outbox did not get it at all.
        s.save(empty, BodySetting("", maxHr = 186), today, at) { throw IOException("full") }
        s.queue(outbox())
        assertEquals(1, upload(b))
    }
}
