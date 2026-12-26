package nl.neverhealth.loop

import java.time.LocalDateTime
import java.util.Base64

/**
 * Protobuf wire format: enough to read the band's training files, the same way as `ble.py` on the laptop.
 * We do not use the SDK's generated classes for this: the screens and their tests stay independent of
 * SDK internals. Field numbers: the generated classes in the SDK (fi.polar.remote.representation).
 */
class Pb private constructor(private val fields: Map<Int, List<Any>>) {
    private class Fixed32(val bits: Int)
    private class Fixed64(val bits: Long)

    /** The numbers of the fields in the message. */
    val numbers: Set<Int> get() = fields.keys

    fun count(n: Int): Int = fields[n]?.size ?: 0

    fun int(n: Int): Long? = fields[n]?.firstOrNull() as? Long

    fun msg(n: Int): Pb? = (fields[n]?.firstOrNull() as? ByteArray)?.let { parse(it) }

    fun msgs(n: Int): List<Pb> = fields[n].orEmpty().filterIsInstance<ByteArray>().map { parse(it) }

    fun string(n: Int): String? = (fields[n]?.firstOrNull() as? ByteArray)?.toString(Charsets.UTF_8)

    fun float(n: Int): Float? = (fields[n]?.firstOrNull() as? Fixed32)?.let { Float.fromBits(it.bits) }

    /** A repeated uint32/uint64, packed or not. */
    fun uints(n: Int): List<Long> = fields[n].orEmpty().flatMap { v ->
        when (v) {
            is Long -> listOf(v)
            is ByteArray -> packed(v)
            else -> emptyList()
        }
    }

    /** PbDuration: hours (1), minutes (2), seconds (3), millis (4). */
    fun durationS(): Double = (int(1) ?: 0) * 3600.0 + (int(2) ?: 0) * 60.0 + (int(3) ?: 0) + (int(4) ?: 0) / 1000.0

    /** PbLocalDateTime: date (1: year, month, day) and time (2: hour, minute, seconds, millis). */
    fun localDateTime(): LocalDateTime? {
        val d = msg(1) ?: return null
        val t = msg(2) ?: return null
        return runCatching {
            LocalDateTime.of(
                d.int(1)!!.toInt(), d.int(2)!!.toInt(), d.int(3)!!.toInt(),
                (t.int(1) ?: 0).toInt(), (t.int(2) ?: 0).toInt(), (t.int(3) ?: 0).toInt(), ((t.int(4) ?: 0) * 1_000_000).toInt(),
            )
        }.getOrNull()
    }

    companion object {
        private val EMPTY = Pb(emptyMap())

        /** Empty for damaged data. Throws [NoMemory]: a message that does not fit in the memory is not empty. */
        fun parseBase64(s: String?, decode: (String) -> ByteArray = Base64.getDecoder()::decode): Pb =
            if (s.isNullOrEmpty()) EMPTY else readOrDamaged { parse(decode(s)) }.getOrDefault(EMPTY)

        /** Throws when [buf] is cut off. */
        fun parse(buf: ByteArray): Pb {
            val out = mutableMapOf<Int, MutableList<Any>>()
            var i = 0
            while (i < buf.size) {
                val (key, next) = varint(buf, i)
                i = next
                val value: Any = when ((key and 7).toInt()) {
                    0 -> varint(buf, i).also { i = it.second }.first
                    1 -> Fixed64(le(buf, i, 8)).also { i += 8 }
                    2 -> {
                        val (n, start) = varint(buf, i)
                        buf.copyOfRange(start, start + n.toInt()).also { i = start + n.toInt() }
                    }
                    5 -> Fixed32(le(buf, i, 4).toInt()).also { i += 4 }
                    else -> throw IllegalArgumentException("protobuf wire type ${key and 7}")
                }
                out.getOrPut((key ushr 3).toInt()) { mutableListOf() }.add(value)
            }
            return Pb(out)
        }

        private fun varint(buf: ByteArray, start: Int): Pair<Long, Int> {
            var result = 0L
            var shift = 0
            var i = start
            while (true) {
                val b = buf[i++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                shift += 7
                if (b < 0x80) return result to i
            }
        }

        private fun le(buf: ByteArray, start: Int, n: Int): Long {
            var v = 0L
            for (k in 0 until n) v = v or ((buf[start + k].toLong() and 0xFF) shl (8 * k))
            return v
        }

        private fun packed(buf: ByteArray): List<Long> {
            val out = mutableListOf<Long>()
            var i = 0
            while (i < buf.size) {
                val (v, next) = varint(buf, i)
                out.add(v)
                i = next
            }
            return out
        }
    }
}
