package nl.neverhealth.loop

import com.google.gson.Gson
import com.google.gson.JsonObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * The phone half of the parity check (.claude/skills/phone-test/scripts/parity.py). Only on request:
 *   ./gradlew :app:testDebugUnitTest --tests '*ScoreParityTest*' -Pparity=DIR [-PsampleNow=2026-11-10T19:45]
 * Reads the band records in DIR (or writes the synthetic person there when DIR has none), calculates the score
 * rows as the app does, and writes them to DIR/_phone_scores/ in the envelope of the outbox. The laptop then
 * builds its database from the same DIR and compares the rows.
 */
class ScoreParityTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val ftu = Ftu("MALE", "1990-01-01", 180f, 75f, maxHr = 190, restingHr = 60, vo2Max = 45,
        trainingBackground = 20, typicalDay = "MOSTLY_SITTING", sleepGoalMinutes = 480)

    @Test
    fun writeRows() {
        val dir = File(System.getProperty("nh.parity") ?: return)
        val now = System.getProperty("nh.sampleNow")?.let(LocalDateTime::parse) ?: LocalDate.of(2026, 11, 10).atTime(17, 45)
        val local = LocalStore(dir) { now.toLocalDate() }
        if (local.keys("ble_sleep").isEmpty()) local.synthetic(now.toLocalDate(), now.minusMinutes(4), nights = 24)
        val scores = ScoreStore(tmp.newFolder())
        val settings = local.keys("body_settings").map { Gson().fromJson(local.data("body_settings", it), BodySetting::class.java) }
        ScoreRows.update(local, scores, null, ftu, now.toLocalDate(), now.toLocalDate(), settings)
        val out = File(dir, ScoreRows.KIND).apply { mkdirs() }
        for ((date, row) in scores.all()) {
            val env = JsonObject().apply {
                addProperty("kind", ScoreRows.KIND)
                addProperty("key", date.toString())
                addProperty("source", "parity")
                add("data", scores.tree(row))
            }
            File(out, "$date.json").writeText(env.toString())
        }
    }
}
