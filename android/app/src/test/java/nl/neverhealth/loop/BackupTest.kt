package nl.neverhealth.loop

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.goterl.lazysodium.LazySodiumJava
import com.goterl.lazysodium.SodiumJava
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import java.time.LocalDate
import java.util.zip.GZIPInputStream
import kotlin.random.Random

/** The backup file: what one phone saves, another phone gets back, and no import replaces data (all data synthetic). */
class BackupTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val crypto = BackupCrypto(LazySodiumJava(SodiumJava()))
    private val today = LocalDate.of(2026, 11, 10)
    private val old = today.minusDays(40)
    private val password = "correct horse"
    private val key by lazy { weak(password) }
    /** The smallest values of Argon2id: the tests must be fast. */
    private fun weak(password: String) = crypto.key(password, ops = 1, memKib = 8)

    private class Place(var content: ByteArray = ByteArray(0)) : BackupPlace {
        var writes = 0
        override fun write(): OutputStream = object : ByteArrayOutputStream() {
            init { writes++; content = ByteArray(0) }
            override fun close() { content = toByteArray() }
        }
        override fun read(): InputStream = ByteArrayInputStream(content)
    }

    private inner class Phone(name: String, disk: Disk = Disk(), date: LocalDate = today) {
        val dir = File(tmp.root, name).apply { mkdirs() }
        val log = mutableListOf<String>()
        val archive = Archive(File(dir, "archive"), disk)
        val local = LocalStore(File(dir, "local"), archive, log::add) { date }
        val scores = ScoreStore(File(dir, "scores"))
        val body = File(dir, "body")
        val notes = File(dir, "notes")
        val backup = Backup(local, scores, body, notes, File(dir, "backup"), crypto, disk, log::add, pauseMs = 0)
        fun save(place: BackupPlace = Place()) = place.also { backup.save(key, it, "test", Instant.parse("2026-11-10T20:00:00Z")) }
        fun load(place: BackupPlace, with: String = password) = backup.load(place, with)
        fun all(kind: String, key: String) = local.data(kind, key) ?: archive.data(kind, key)
        /** Each file with its unpacked content, without the archive layout. */
        fun files(): Map<String, String> = dir.walkTopDown().filter { it.isFile }.associate { it.relativeTo(dir).path to it.readText(Charsets.ISO_8859_1) }
    }

    private fun json(s: String): JsonElement = JsonParser.parseString(s)
    private fun hr(day: LocalDate, vararg hours: Int) =
        json("""[{"date":"$day","samples":[${hours.joinToString(",") { """{"startTime":"%02d:00:00.000","hrSamples":[${50 + it}]}""".format(it) }}]}]""")
    private fun hours(e: JsonElement?) = e!!.asJsonArray.flatMap { it.asJsonObject.getAsJsonArray("samples") }.map { it.asJsonObject["startTime"].asString.take(2).toInt() }

    private fun Phone.fill() {
        local.put("ble_hr247", "$old", "band", hr(old, 1, 2))
        local.put("ble_hr247", "$today", "band", hr(today, 1, 2))
        local.put("ble_training", "${today}_E_1", "band", json("""{"a":1}"""))
        local.put(PhoneTraining.KIND, "${today}T10-00-00", "phone", json("""{"b":2}"""))
        local.prune()
        for ((d, name, text) in listOf(Triple(body, "a.json", """{"from":"0001-01-01"}"""), Triple(notes, "n.json", """{"id":"x"}"""), Triple(notes, "m.json.damaged", "{"))) {
            d.mkdirs()
            File(d, name).writeText(text)
        }
        scores.put(ScoreRow("${today.minusDays(3)}", readiness = 55, readinessNights = 20))
        scores.bodyKey = listOf("one", "two")
        scores.method = Scores.METHOD_VERSION
    }

    // ── The file ────────────────────────────────────────────────────────────

    private fun file(vararg entries: Pair<String, ByteArray>, key: BackupKey = this.key): ByteArray = ByteArrayOutputStream().also { out ->
        BackupFile.Writer(out, key, crypto).apply { entries.forEach { entry(it.first, it.second) }; finish() }
    }.toByteArray()

    private fun read(file: ByteArray, password: String = this.password): List<Pair<String, ByteArray>> = mutableListOf<Pair<String, ByteArray>>().also { all ->
        BackupFile.Reader(file.inputStream(), crypto) { s, o, m -> crypto.key(password, s, o, m) }.entries { n, b -> all += n to b }
    }

    @Test
    fun eachSizeComesBackTheSame() {
        for (size in listOf(0, 1, BackupFile.PART - 9, BackupFile.PART, 2 * BackupFile.PART + 77)) {
            val content = Random(size).nextBytes(size)
            val back = read(file("a" to content, "raw/ble_é/1" to byteArrayOf(7)))
            assertEquals(listOf("a", "raw/ble_é/1"), back.map { it.first })
            assertArrayEquals(content, back[0].second)
        }
        // The end of the list is at the exact end of a part.
        val exact = BackupFile.PART - (2 + 1 + 4) - (2 + 4)
        assertEquals(BackupFile.HEADER + BackupFile.PART + BackupCrypto.TAG, file("a" to ByteArray(exact)).size)
        assertEquals(1, read(file("a" to ByteArray(exact))).size)
    }

    @Test
    fun theFileShowsNoContentAndNoFileIsTheSame() {
        val a = file("raw/ble_hr247/2026-11-10" to "secret words".toByteArray())
        assertFalse("ble_" in String(a, Charsets.ISO_8859_1) || "secret" in String(a, Charsets.ISO_8859_1))
        assertFalse(a.contentEquals(file("raw/ble_hr247/2026-11-10" to "secret words".toByteArray())))
    }

    @Test
    fun aChangedFileNeverGivesData() {
        val part = BackupFile.PART + BackupCrypto.TAG
        val good = file("a" to Random(1).nextBytes(2 * BackupFile.PART + 100))
        val h = BackupFile.HEADER
        fun part(n: Int) = good.copyOfRange(h + n * part, minOf(h + (n + 1) * part, good.size))
        val head = good.copyOf(h)
        val bad = mapOf(
            "cut at a part" to good.copyOf(h + 2 * part), "cut in a part" to good.copyOf(good.size - 1), "only the first part" to good.copyOf(h + part),
            "one byte more" to good + 0, "a part away" to head + part(0) + part(2), "parts swapped" to head + part(1) + part(0) + part(2),
            "a part twice" to head + part(0) + part(0) + part(1) + part(2), "a bit in the last part" to good.copyOf().also { it[good.size - 20] = (it[good.size - 20] + 1).toByte() },
            "a bit in the nonce" to good.copyOf().also { it[h - 1] = (it[h - 1] + 1).toByte() }, "no parts" to head,
        )
        assertEquals(1, read(good).size)
        for ((what, f) in bad) assertThrows(what, BadBackup::class.java) { read(f) }
    }

    @Test
    fun theReasonTellsTheUserWhatToDo() {
        val f = file("a" to ByteArray(10))
        assertThrows(BadBackup.WrongPassword::class.java) { read(f, "a different one") }
        assertThrows(BadBackup.NotABackup::class.java) { read("PK other file".toByteArray() + ByteArray(100)) }
        assertThrows(BadBackup.NotABackup::class.java) { read(ByteArray(0)) }
        // A strange header must not take all memory.
        assertThrows(BadBackup.Damaged::class.java) { read(f.copyOf().also { it[8] = 0x7f }) }
        // An accent as one letter or as two.
        assertEquals(1, read(file("a" to ByteArray(1), key = weak("caf\u00e9 caf\u00e9")), "cafe\u0301 cafe\u0301").size)
    }

    // ── From one phone to the next one ──────────────────────────────────────

    @Test
    fun aNewPhoneGetsAllOfTheOldOne() {
        val a = Phone("a").apply { fill() }
        val b = Phone("b")
        val done = b.load(a.save())
        assertEquals(Imported(8, 0, old, today), done)
        for ((kind, k) in listOf("ble_hr247" to "$old", "ble_hr247" to "$today", "ble_training" to "${today}_E_1", PhoneTraining.KIND to "${today}T10-00-00")) {
            assertNotNull(a.all(kind, k))
            assertEquals(a.all(kind, k), b.all(kind, k))
        }
        // The old day goes directly to the archive: the screens use the last days only.
        assertNull(b.local.data("ble_hr247", "$old"))
        for (f in listOf("body/a.json", "notes/n.json", "notes/m.json.damaged", "scores/body", "scores/method", "scores/${today.minusDays(3)}.json"))
            assertEquals(f, a.files()[f], b.files()[f])
        assertEquals(emptyList<String>(), File(b.dir, "backup").list()!!.toList())
        // The file of the second phone gives the same again.
        assertEquals(0, a.load(b.save()).added)
    }

    /** A new kind of file in the app must be a choice: a setting or a key never goes to the backup. */
    @Test
    fun theFileHoldsOnlyTheKnownNames() {
        val a = Phone("a").apply { fill() }
        File(a.dir, "scores/x.tmp").writeText("half")
        val names = read((a.save() as Place).content).map { it.first }
        assertEquals(BackupFile.INFO, names.first())
        assertEquals(setOf("backup.json", "raw/ble_hr247/$old", "raw/ble_hr247/$today", "raw/ble_training/${today}_E_1", "raw/${PhoneTraining.KIND}/${today}T10-00-00",
            "body/a.json", "notes/n.json", "notes/m.json.damaged", "scores/${today.minusDays(3)}.json", "scores/body", "scores/method"), names.toSet())
    }

    @Test
    fun anImportAddsAndReplacesNothing() {
        val a = Phone("a").apply { fill() }
        val b = Phone("b")
        b.local.put("ble_hr247", "$old", "band", hr(old, 2, 3))
        b.local.put("ble_hr247", "$today", "band", hr(today, 5))
        b.local.prune()
        b.body.mkdirs()
        File(b.body, "a.json").writeText("""{"from":"2026-11-10"}""")
        val file = a.save()
        b.load(file)
        assertEquals(listOf(1, 2, 3), hours(b.all("ble_hr247", "$old")).sorted())
        assertEquals(listOf(1, 2, 5), hours(b.all("ble_hr247", "$today")).sorted())
        assertEquals("""{"from":"2026-11-10"}""", File(b.body, "a.json").readText())
        // The version of before is still in the archive.
        assertEquals(2, b.archive.versions().size)
        // One more time: nothing changes.
        val before = b.files()
        assertEquals(0, b.load(file).added)
        assertEquals(before, b.files())
    }

    @Test
    fun aBadFileChangesNothing() {
        val f = (Phone("a").apply { fill() }.save() as Place).content
        val b = Phone("b")
        assertThrows(BadBackup.WrongPassword::class.java) { b.load(Place(f), "something else") }
        // Damage at the end: the app opens the full file before it takes in the first record.
        val long = file(BackupFile.INFO to Sealer.gzip("""{"format":1}""".toByteArray()), "raw/ble_hr247/$today" to Sealer.gzip(Records.envelope("ble_hr247", "$today", "s", "", "", hr(today, 1))),
            "x" to ByteArray(BackupFile.PART))
        assertThrows(BadBackup.Damaged::class.java) { b.load(Place(long.copyOf(long.size - 1))) }
        assertThrows(BadBackup.TooNew::class.java) { b.load(Place(file(BackupFile.INFO to Sealer.gzip("""{"format":2}""".toByteArray())))) }
        assertEquals(emptyMap<String, String>(), b.files())
        assertEquals(1, b.load(Place(long)).added)
    }

    @Test
    fun aNameInTheFileNeverLeavesItsFolder() {
        val gz = Sealer.gzip(Records.envelope("ble_hr247", "x", "s", "", "", hr(today, 1)))
        val b = Phone("b")
        val names = listOf("raw/../x", "raw/ble_hr247/../../x", "raw/ble_hr247/..", "raw/other/x", "raw/_phone_state/x", "body/../x.json", "notes/..", "notes/x.txt", "body/.json", "scores/../x.json", "settings", "/x")
        val done = b.load(Place(file(BackupFile.INFO to Sealer.gzip("""{"format":1}""".toByteArray()), *names.map { it to gz }.toTypedArray())))
        assertEquals(0, done.added)
        assertEquals(emptyMap<String, String>(), b.files())
        assertEquals(listOf("b"), tmp.root.list()!!.toList())
    }

    @Test
    fun aDamagedRecordIsSkippedAndCounted() {
        val a = Phone("a").apply { fill() }
        File(a.dir, "local/ble_hr247/$today.json").writeText("""{"kind":"ble_hr247","data":[""")
        val b = Phone("b")
        assertEquals(1, b.load(a.save()).damaged)
        assertNull(b.all("ble_hr247", "$today"))
        assertNotNull(b.all("ble_hr247", "$old"))
    }

    /** tests/fixtures/backup/laptop.nhb: made with backup.py, from invented data (tests/test_backup.py). */
    @Test
    fun aFileOfTheLaptopComesIn() {
        val content = File("../../tests/fixtures/backup/laptop.nhb").readBytes()
        val b = Phone("b")
        val done = b.load(Place(content))
        assertEquals(old to LocalDate.of(2026, 11, 9), done.first to done.last)
        assertEquals(0, done.damaged)
        assertEquals(listOf(1), hours(b.archive.data("ble_hr247", "$old")))
        assertEquals(listOf(2), hours(b.local.data("ble_hr247", "2026-11-09")))
        val body = BodyStore(b.body).all()
        assertEquals(listOf(BodySetting(Body.OLDEST, "FEMALE", "1995-02-03", 170f, 64.5f, 187, 58, 41, written = "2026-10-01T00:00:00Z")), body)
        val note = NoteStore(b.notes).all().single()
        assertEquals(listOf("late concert", listOf("laat"), LocalDate.of(2026, 11, 2)), listOf(note.text, note.tags, note.from))
        val row = b.scores.all().getValue(LocalDate.of(2026, 11, 9))
        assertNotNull(row.load)
        assertEquals(Scores.METHOD_VERSION, b.scores.method)
        assertEquals("a second time", 0, b.load(Place(content)).added)
    }

    // ── The place ───────────────────────────────────────────────────────────

    @Test
    fun theFileOfBeforeStaysWhenTheNewOneFails() {
        val a = Phone("a").apply { fill() }
        val place = a.save(Place()) as Place
        val before = place.content
        // A stop during the work on this phone, and an error of the disk: a record must never be absent without an error.
        assertThrows(IllegalStateException::class.java) { a.backup.save(key, place, "test") { if (it > 0.5f) error("stop") } }
        val broken = Phone("a", object : Disk() {
            override fun read(file: File): InputStream = if (file.name.startsWith("$today")) throw IOException("I/O error") else super.read(file)
        })
        assertThrows(IOException::class.java) { broken.save(place) }
        val full = Phone("a", object : Disk() { override fun free(dir: File) = 1_000L })
        assertThrows(NoSpace::class.java) { full.save(place) }
        assertArrayEquals(before, place.content)
        assertEquals(1, place.writes)
        assertEquals(emptyList<String>(), File(a.dir, "backup").list()!!.toList())
    }

    @Test
    fun aPlaceThatGivesSomethingElseBackIsAFailure() {
        val a = Phone("a").apply { fill() }
        val short = object : BackupPlace {
            var got = ByteArray(0)
            override fun write() = object : ByteArrayOutputStream() { override fun close() { got = toByteArray() } }
            override fun read(): InputStream = got.copyOf(got.size - 1).inputStream()
        }
        assertThrows(IOException::class.java) { a.save(short) }
        // Slow: the new content comes at the third read.
        val slow = object : BackupPlace {
            val inner = Place()
            var reads = 0
            override fun write() = inner.write()
            override fun read(): InputStream = if (++reads < 3) throw FileNotFoundException() else inner.read()
        }
        a.save(slow)
        assertEquals(3, slow.reads)
        val e = assertThrows(FileNotFoundException::class.java) {
            a.save(object : BackupPlace { override fun write() = throw FileNotFoundException(); override fun read() = throw FileNotFoundException() })
        }
        assertTrue(Backup.gone(e, known = false))
        assertFalse("only without a network", Backup.gone(e, known = true))
        assertTrue(Backup.gone(SecurityException(), known = true))
    }

    /** The cleanup of the band asks for these records with the bytes that are on the phone. */
    @Test
    fun aGoodBackupNamesTheRecordsForTheCleanup() {
        val a = Phone("a").apply { fill() }
        val got = a.backup.save(key, Place(), "test").records
        assertEquals(2, got.size)
        assertTrue(BackupProof.id("ble_hr247", "$today", a.local.gz("ble_hr247", "$today")!!) in got)
        assertTrue(BackupProof.id("ble_hr247", "$old", a.archive.gz(a.archive.versions().single())!!) in got)
    }

    /** During a backup, the app can move a record to the archive, and pack it. */
    @Test
    fun aRecordThatMovesMeanwhileIsInTheFile() {
        for (step in 0..12) {
            val a = Phone("a$step", date = today.minusDays(20)).apply { local.put("ble_hr247", "$old", "band", hr(old, 1)); local.put("ble_hr247", "${old.plusDays(1)}", "band", hr(old, 2)) }
            val later = LocalStore(File(a.dir, "local"), a.archive) { today }
            val place = Place()
            var n = 0
            a.backup.save(key, place, "test") { if (n++ == step) later.prune() }
            assertEquals("step $step", setOf("raw/ble_hr247/$old", "raw/ble_hr247/${old.plusDays(1)}"), read(place.content).map { it.first }.filter { it.startsWith("raw/") }.toSet())
        }
    }

    // ── The scores ──────────────────────────────────────────────────────────

    @Test
    fun aRowWithMoreNightsBeforeItWins() {
        fun row(day: Long, value: Int, nights: Int?) = ScoreRow("${today.minusDays(day)}", readiness = value, readinessNights = nights)
        val s = ScoreStore(File(tmp.root, "s"))
        listOf(row(5, 1, 0), row(4, 1, 20), row(2, 1, 1)).forEach(s::put)
        s.method = Scores.METHOD_VERSION
        s.bodyKey = listOf("own")
        val taken = s.restore(listOf(row(9, 2, 20), row(5, 2, 20), row(4, 2, 20), row(2, 2, 21)), 5, listOf("other"), last = today.minusDays(2))
        assertEquals(2, taken)
        // The last day of the backup can be a part of a day: the row that is here stays.
        assertEquals(mapOf(9L to 2, 5L to 2, 4L to 1, 2L to 1), s.all().mapKeys { today.toEpochDay() - it.key.toEpochDay() }.mapValues { it.value.readiness })
        assertEquals(listOf("own"), s.bodyKey)
        assertEquals("the rows of an earlier method are calculated again", 5, s.method)
    }

    @Test
    fun theFirstReadKeepsTheRowsOfTheBackup() {
        val now = today.atTime(17, 45)
        val phone = Phone("new")
        Demo(phone.local, today, now).write()
        val body = Config("", "", "", "", "", "X", ftu = Demo.FTU).scoreBody()
        // Rows that this phone cannot calculate by itself: 20 nights are before them.
        val days = (1L..9L).map { today.minusDays(it) }
        phone.scores.restore(days.map { ScoreRow("$it", readiness = 77, readinessNights = 28) }, Scores.METHOD_VERSION, body.scoreKey, last = today.minusDays(2))
        ScoreRows.update(phone.local, phone.scores, null, body, today.minusDays(30), today)
        val rows = phone.scores.all()
        for (d in days.filter { it < today.minusDays(2) }) assertEquals("$d", 77 to null, rows[d]!!.readiness to rows[d]!!.sleep)
        for (d in listOf(today.minusDays(2), today)) assertNotNull("$d", rows[d]!!.sleep)
    }

    // ── When ────────────────────────────────────────────────────────────────

    @Test
    fun theBackupWaitsForWifiButNotForever() {
        val now = Instant.parse("2026-11-10T20:00:00Z")
        fun due(hours: Long?, away: Boolean = true, metered: Boolean = false) = Backup.due(hours?.let { now.minusSeconds(it * 3600) }, now, away, metered)
        assertTrue(due(null, metered = true))
        assertFalse(due(19))
        assertTrue(due(20))
        assertFalse(due(71, metered = true))
        assertTrue(due(72, metered = true))
        assertTrue(due(20, away = false, metered = true))
        assertTrue("a clock that was wrong", due(-5))
    }

    @Test
    fun aNewPasswordIsLongEnoughAndTheSameTwice() {
        assertEquals(null to null, PasswordForm("0123456789", "0123456789").errors())
        assertNotNull(PasswordForm("012345678", "012345678").errors().first)
        assertNotNull(PasswordForm("0123456789", "0123456780").errors().second)
    }

    @Test
    fun theLoopTabAsksForAttentionOnlyWhenItIsNecessary() {
        assertTrue(BackupView().line().second)
        assertFalse(BackupView("f", last = "14:05").line().second)
        assertFalse(BackupView("f").line().second)
        assertTrue(BackupView("f", last = "9 Nov 14:05", problem = "x").line().second)
    }

    @Test
    fun theUnpackedRecordInTheFileIsTheOriginal() {
        val a = Phone("a").apply { fill() }
        val original = File(a.dir, "local/ble_hr247/$today.json").readText()
        val entry = read((a.save() as Place).content).first { it.first == "raw/ble_hr247/$today" }
        assertEquals(original, String(GZIPInputStream(entry.second.inputStream()).readBytes()))
    }
}
