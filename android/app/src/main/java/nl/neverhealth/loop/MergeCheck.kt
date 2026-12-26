package nl.neverhealth.loop

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * [BandMerge] hides each error, also a lack of memory, and then returns the larger of the two versions. The other one would
 * be lost. This object examines the result: it calculates by itself what the rules of [BandMerge] give, and it hides no
 * lack of memory. A result that is different is a [NoMemory], and the caller stores nothing. Keep the rules the same as in
 * [BandMerge].
 *
 * A training needs no check: its rule is also "the larger version". Thus the result is correct or the merge itself fails.
 */
object MergeCheck {
    /** [BandMerge.combine] of [old] and [fresh], or a [NoMemory]. */
    fun combine(kind: String, old: JsonElement?, fresh: JsonElement): JsonElement {
        val merged = BandMerge.combine(kind, old, fresh)
        if (old == null || empty(old) || empty(fresh)) return merged
        // An exception here is an unknown form. Then [BandMerge] takes the larger version, and that is its rule.
        if (!readOrDamaged { correct(kind, old, fresh, merged) }.getOrDefault(true)) throw NoMemory()
        return merged
    }

    /** [BandMerge.recharge], or a [NoMemory]. A lack of memory there looks like a night without a match. */
    fun recharge(night: JsonElement?, old: JsonElement?, fresh: JsonElement): JsonElement {
        val chosen = BandMerge.recharge(night, old, fresh)
        if (old == null || empty(old) || empty(fresh)) return chosen
        val made = moments(night) { it["result"]?.asJsonObject?.get("lastModified") }
        fun matches(e: JsonElement) = moments(e) { it["createdTimestamp"] }.any { it in made }
        if (chosen !== if (matches(old) && !matches(fresh)) old else fresh) throw NoMemory()
        return chosen
    }

    /** The times in a field of each item. A time without a zone is UTC. An item without a correct time does not count. */
    private fun moments(items: JsonElement?, field: (JsonObject) -> JsonElement?): Set<Instant> =
        (items as? JsonArray)?.mapNotNull { item ->
            readOrDamaged {
                val text = field(item.asJsonObject)!!.asString
                readOrDamaged { OffsetDateTime.parse(text).toInstant() }.getOrElse { LocalDateTime.parse(text).toInstant(ZoneOffset.UTC) }
            }.getOrNull()
        }?.toSet().orEmpty()

    private fun correct(kind: String, old: JsonElement, fresh: JsonElement, merged: JsonElement): Boolean = when (kind) {
        in SERIES -> best(kind, blocks(kind, old) + blocks(kind, fresh)) == best(kind, blocks(kind, merged))
        "ble_daily_summary" -> merged === if (amount(old) > amount(fresh)) old else fresh
        "ble_skin_temp" -> merged === if (measured(old) > measured(fresh)) old else fresh
        "ble_sleep" -> merged == if (sleepS(old) > sleepS(fresh)) nights(old, fresh) else nights(fresh, old)
        else -> true
    }

    // ── The sample series ───────────────────────────────────────────────────

    private val SERIES = mapOf(
        "ble_hr247" to listOf("hrSamples"),
        "ble_ppi247" to listOf("ppiValueList", "ppiErrorEstimateList", "statusList"),
        "ble_activity_samples" to listOf("metSamples", "stepSamples", "activityInfoList"),
    )

    private fun blocks(kind: String, data: JsonElement): List<Pair<String, JsonObject>> = data.asJsonArray.flatMap { part ->
        val o = part.asJsonObject
        when {
            kind == "ble_ppi247" -> listOf("${o["date"].asString} ${o.getAsJsonObject("samples")["startTime"].asString}" to o)
            kind == "ble_hr247" -> o.getAsJsonArray("samples")!!.map { "${o["date"].asString} ${start(it)}" to it.asJsonObject }
            o.size() == 0 -> emptyList()
            else -> o.getAsJsonArray("polarActivitySamplesDataList")!!.map { start(it) to it.asJsonObject }
        }
    }

    private fun start(block: JsonElement) = block.asJsonObject["startTime"].asString

    /** For each start time the block with the most samples, and the later one when the numbers are equal. */
    private fun best(kind: String, blocks: List<Pair<String, JsonObject>>): Map<String, JsonObject> {
        fun counts(o: JsonObject) = (if (kind == "ble_ppi247") o.getAsJsonObject("samples") else o)
            .let { s -> SERIES.getValue(kind).map { (s[it] as? JsonArray)?.size() ?: 0 } }
        val out = HashMap<String, JsonObject>()
        for ((key, block) in blocks) {
            val have = out[key]
            val more = have?.let { counts(block).zip(counts(it)).firstOrNull { (a, b) -> a != b } }
            if (more == null || more.first > more.second) out[key] = block
        }
        return out
    }

    // ── The other kinds ─────────────────────────────────────────────────────

    /** The steps, and then the calories. */
    private fun amount(e: JsonElement): Long {
        val o = e.asJsonArray.firstOrNull()?.asJsonObject ?: return 0
        return ((o["steps"]?.asInt ?: 0).toLong() shl 32) + (o["activityCalories"]?.asInt ?: 0)
    }

    private fun measured(e: JsonElement) = e.asJsonArray.sumOf { it.asJsonObject.getAsJsonObject("result").getAsJsonArray("skinTemperatureList").size() }

    private fun night(e: JsonElement) = e.asJsonObject["result"] as? JsonObject

    private fun period(e: JsonElement) = listOf(e.asJsonObject["date"], night(e)?.get("sleepStartTime"), night(e)?.get("sleepEndTime"))

    private fun sleepS(record: JsonElement): Long = record.asJsonArray.sumOf { e ->
        readOrDamaged {
            val (start, end) = period(e).drop(1).map { OffsetDateTime.parse(it!!.asString) }
            Duration.between(start, end).seconds.coerceAtLeast(0)
        }.getOrDefault(0L)
    }

    /** The nights of [winner]. One without a skin temperature gets the one of the same sleep in [other]. */
    private fun nights(winner: JsonElement, other: JsonElement): JsonArray {
        val skins = other.asJsonArray.associate { period(it) to night(it)?.get(SKIN) }
        return JsonArray().apply {
            for (item in winner.asJsonArray) {
                val skin = skins[period(item)]
                val own = night(item)
                add(if (own == null || !empty(own[SKIN]) || empty(skin)) item else item.deepCopy().also { night(it)!!.add(SKIN, skin) })
            }
        }
    }

    private const val SKIN = "sleepSkinTemperatureResult"

    private fun empty(e: JsonElement?) =
        e == null || e.isJsonNull || (e.isJsonArray && e.asJsonArray.size() == 0) || (e.isJsonObject && e.asJsonObject.size() == 0)
}
