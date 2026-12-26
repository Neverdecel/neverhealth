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
 * Combine two reads of one band record, so that no sample is lost. A later read normally holds all of an
 * earlier read, and more; after a factory reset of the band it holds less. Same rules as `records.py` on
 * the laptop:
 * - sample series (activity, 24/7 heart rate, beat-to-beat intervals): the union of the blocks by start
 *   time; the block with the most samples per start time, and the newer one when the numbers are equal;
 * - day totals: the day with more steps; skin temperature: the version with the most samples;
 * - trainings: the bigger version (a read can miss a part of a training);
 * - sleep: the longer sleep period, and the newer read when they are equally long. When the two reads have the same
 *   period, a night without a skin temperature gets the one of the other read;
 * - recharge: the version of the night that wins ([recharge]);
 * - other kinds: the newer read, unless it is empty.
 * [combine] gets the local copy and the read of now, so the order is known. The laptop compares the times of the reads.
 *
 * Too little memory is a [NoMemory], never a choice for one of the two: the other one would be lost.
 */
object BandMerge {
    fun combine(kind: String, old: JsonElement?, new: JsonElement): JsonElement {
        if (empty(new)) return old ?: new
        if (old == null || empty(old)) return new
        return readOrDamaged { if (kind in SERIES && addsNothing(kind, old, new)) new else known(kind, old, new) }.getOrElse { bigger(old, new) }
    }

    /**
     * The recharge that belongs to [night], the sleep record after its merge. The band writes the two at the same
     * moment. Without a match, or with two: the newer read. The laptop selects again from all versions (remote.py).
     */
    fun recharge(night: JsonElement?, old: JsonElement?, new: JsonElement): JsonElement {
        val made = moments(night) { it["result"]?.asJsonObject?.get("lastModified") }
        fun matches(e: JsonElement) = moments(e) { it["createdTimestamp"] }.any { it in made }
        return if (old != null && !empty(old) && (empty(new) || (matches(old) && !matches(new)))) old else new
    }

    /** The times in a field of each item. A time without a zone is UTC, as the SDK gives it. */
    private fun moments(items: JsonElement?, field: (JsonObject) -> JsonElement?): Set<Instant> =
        (items as? JsonArray)?.mapNotNull { item ->
            readOrDamaged {
                val text = field(item.asJsonObject)!!.asString
                readOrDamaged { OffsetDateTime.parse(text).toInstant() }.getOrElse { LocalDateTime.parse(text).toInstant(ZoneOffset.UTC) }
            }.getOrNull()
        }?.toSet().orEmpty()

    /** The lists of samples in one block of a series. The first one counts most. */
    private val SERIES = mapOf(
        "ble_hr247" to listOf("hrSamples"),
        "ble_ppi247" to listOf("ppiValueList", "ppiErrorEstimateList", "statusList"),
        "ble_activity_samples" to listOf("metSamples", "stepSamples", "activityInfoList"),
    )

    /** [block] has at least as many samples as [than]. The length of the text says nothing: "100" is longer than "60". */
    private fun atLeast(kind: String, block: JsonElement, than: JsonElement): Boolean {
        fun counts(e: JsonElement): List<Int> {
            val o = if (kind == "ble_ppi247") e.asJsonObject.getAsJsonObject("samples") else e.asJsonObject
            return SERIES.getValue(kind).map { (o[it] as? JsonArray)?.size() ?: 0 }
        }
        return counts(block).zip(counts(than)).firstOrNull { (a, b) -> a != b }?.let { (a, b) -> a > b } ?: true
    }

    /** The sample blocks of a series record, with their keys. */
    private fun blocks(kind: String, data: JsonElement): List<Pair<String, JsonElement>> = when (kind) {
        // An empty day is [{}]; a part with other fields but no list is an unknown shape (an exception).
        "ble_activity_samples" -> data.asJsonArray.flatMap { part ->
            val o = part.asJsonObject
            if (o.size() == 0) emptyList()
            else o.getAsJsonArray("polarActivitySamplesDataList")!!.map { it.asJsonObject["startTime"].asString to it }
        }
        "ble_hr247" -> data.asJsonArray.flatMap { part ->
            val o = part.asJsonObject
            o.getAsJsonArray("samples")!!.map { "${o["date"].asString} ${it.asJsonObject["startTime"].asString}" to it }
        }
        else -> data.asJsonArray.map {
            val o = it.asJsonObject
            "${o["date"].asString} ${o.getAsJsonObject("samples")["startTime"].asString}" to it
        }
    }

    /** Each block of [old] is also in [new], with at least as many samples: the newer read stays as it is. */
    private fun addsNothing(kind: String, old: JsonElement, new: JsonElement): Boolean {
        val have = blocks(kind, new).toMap()
        return blocks(kind, old).all { (k, b) -> have[k]?.let { atLeast(kind, it, b) } == true }
    }

    private fun known(kind: String, old: JsonElement, new: JsonElement): JsonElement = when (kind) {
        "ble_activity_samples" -> {
            val parts = old.asJsonArray + new.asJsonArray
            val blocks = parts.flatMap { part ->
                part.asJsonObject.getAsJsonArray("polarActivitySamplesDataList")?.map { it.asJsonObject["startTime"].asString to it }.orEmpty()
            }
            val head = new.asJsonArray[0].asJsonObject.deepCopy().apply { remove("polarActivitySamplesDataList") }
            head.add("polarActivitySamplesDataList", union(kind, blocks))
            JsonArray().apply { add(head) }
        }
        "ble_hr247" -> {
            val days = sortedMapOf<String, MutableList<Pair<String, JsonElement>>>()
            for (part in old.asJsonArray + new.asJsonArray) {
                val o = part.asJsonObject
                val list = days.getOrPut(o["date"].asString) { mutableListOf() }
                o.getAsJsonArray("samples")?.forEach { list += it.asJsonObject["startTime"].asString to it }
            }
            val out = JsonArray()
            for ((date, samples) in days) {
                val day = JsonObject()
                day.addProperty("date", date)
                day.add("samples", union(kind, samples))
                out.add(day)
            }
            out
        }
        "ble_ppi247" -> union(kind, (old.asJsonArray + new.asJsonArray).map {
            val o = it.asJsonObject
            "${o["date"].asString} ${o.getAsJsonObject("samples")["startTime"].asString}" to it
        })
        "ble_daily_summary" -> if (amount(old) > amount(new)) old else new
        "ble_sleep" -> if (sleepS(old) > sleepS(new)) withSkin(old.asJsonArray, new.asJsonArray)
            else withSkin(new.asJsonArray, old.asJsonArray)
        "ble_skin_temp" -> if (measured(old) > measured(new)) old else new
        "ble_training" -> bigger(old, new)
        else -> new
    }

    private fun night(e: JsonElement) = e.asJsonObject["result"] as? JsonObject

    private fun period(e: JsonElement) = listOf(e.asJsonObject["date"], night(e)?.get("sleepStartTime"), night(e)?.get("sleepEndTime"))

    /** The length of the sleep period in a sleep record; 0 when it is not known. */
    private fun sleepS(record: JsonElement): Long = record.asJsonArray.sumOf { e ->
        readOrDamaged {
            val (start, end) = period(e).drop(1).map { OffsetDateTime.parse(it!!.asString) }
            Duration.between(start, end).seconds.coerceAtLeast(0)
        }.getOrDefault(0L)
    }

    /** [nights], each with the skin temperature of the same sleep in [other] when it has none. */
    private fun withSkin(nights: JsonArray, other: JsonArray): JsonArray {
        val skins = other.associate { period(it) to night(it)?.get(SKIN) }
        return JsonArray().apply {
            for (item in nights) {
                val skin = skins[period(item)]
                add(if (night(item) == null || !empty(night(item)!![SKIN]) || empty(skin)) item
                    else item.deepCopy().also { night(it)!!.add(SKIN, skin) })
            }
        }
    }

    private const val SKIN = "sleepSkinTemperatureResult"

    private operator fun JsonArray.plus(other: JsonArray): List<JsonElement> = toList() + other.toList()

    private fun amount(e: JsonElement): Pair<Int, Int> {
        val o = e.asJsonArray.firstOrNull()?.asJsonObject ?: return 0 to 0
        return (o["steps"]?.asInt ?: 0) to (o["activityCalories"]?.asInt ?: 0)
    }

    private operator fun Pair<Int, Int>.compareTo(other: Pair<Int, Int>) =
        compareValuesBy(this, other, { it.first }, { it.second })

    /** The skin temperature samples of a record. An unknown shape gives an exception. */
    private fun measured(e: JsonElement) = e.asJsonArray.sumOf { it.asJsonObject.getAsJsonObject("result").getAsJsonArray("skinTemperatureList").size() }

    /** [blocks]: the older read first. */
    private fun union(kind: String, blocks: List<Pair<String, JsonElement>>): JsonArray {
        val out = sortedMapOf<String, JsonElement>()
        for ((key, block) in blocks) if (out[key]?.let { atLeast(kind, block, it) } != false) out[key] = block
        return JsonArray().apply { out.values.forEach(::add) }
    }

    /** The longer text; only for a shape without known samples. */
    private fun bigger(old: JsonElement, new: JsonElement) = if (old.toString().length > new.toString().length) old else new

    private fun empty(e: JsonElement?) =
        e == null || e.isJsonNull || (e.isJsonArray && e.asJsonArray.size() == 0) || (e.isJsonObject && e.asJsonObject.size() == 0)
}
