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
 * DIR/polar.json holds the values of Polar as `phone-setup` writes them. DIR/polar-before.json: the values of an
 * earlier `phone-setup`. The rows then start with these, and an update with the values of polar.json follows.
 */
class ScoreParityTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun writeRows() {
        val dir = File(System.getProperty("nh.parity") ?: return)
        val now = System.getProperty("nh.sampleNow")?.let(LocalDateTime::parse) ?: LocalDate.of(2026, 11, 10).atTime(17, 45)
        val local = LocalStore(dir) { now.toLocalDate() }
        val today = now.toLocalDate()
        fun polar(name: String) = File(dir, name).takeIf { it.exists() }
            ?.let { Gson().fromJson(it.readText(), Array<PolarBase>::class.java).toList() }
        val polar = polar("polar.json")!!
        if (local.keys("ble_sleep").isEmpty()) {
            if (polar.size == 1) {
                local.synthetic(today, now.minusMinutes(4), nights = 24)
            } else {
                // Heart rate and MET on each day, and one training with a high peak: each base has an effect.
                local.energyDay(EnergyDay.HARD, today, now.minusMinutes(4), history = 24)
                val t = today.minusDays(12)
                local.raw("ble_training", "${t}_U-0-${t.toString().replace("-", "")}-E-080000-TSESS.BPB",
                    TestPb.session(t.atTime(8, 0), 1200, List(1200) { 150 + it / 28 }, kcal = 200, avg = 171, max = 192))
            }
        }
        val scores = ScoreStore(tmp.newFolder())
        val settings = local.keys("body_settings").map { Gson().fromJson(local.data("body_settings", it), BodySetting::class.java) }
        polar("polar-before.json")?.let { ScoreRows.update(local, scores, null, BodyData(it, settings), today, today) }
        ScoreRows.update(local, scores, null, BodyData(polar, settings), today, today)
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
