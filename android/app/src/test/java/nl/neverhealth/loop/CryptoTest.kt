package nl.neverhealth.loop

import com.goterl.lazysodium.LazySodiumJava
import com.goterl.lazysodium.SodiumJava
import com.goterl.lazysodium.interfaces.Box
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.GZIPInputStream

class CryptoTest {
    private val sodium = LazySodiumJava(SodiumJava())
    private fun jvmSeal(message: ByteArray, publicKey: ByteArray): ByteArray {
        val out = ByteArray(Box.SEALBYTES + message.size)
        check(sodium.cryptoBoxSeal(out, message, message.size.toLong(), publicKey))
        return out
    }

    // Test key pair: secret key = bytes 0..31 (also used by tests/test_remote.py on the laptop).
    private val secret = ByteArray(32) { it.toByte() }
    private val publicB64 = "j0DFrbaPJWJK5bIU6nZ6bslNgp09e14a0bpvPiE4KF8="

    @Test
    fun sealedObjectOpensWithTheSecretKey() {
        val plain = """{"kind":"ble_sleep","key":"2026-11-12","data":{"x":1}}""".toByteArray()
        val blob = Sealer.fromBase64(publicB64, ::jvmSeal).seal(plain)
        assertArrayEquals(Sealer.MAGIC, blob.copyOfRange(0, 4))

        val public = java.util.Base64.getDecoder().decode(publicB64)
        val box = blob.copyOfRange(4, blob.size)
        val opened = ByteArray(box.size - Box.SEALBYTES)
        assertTrue(sodium.cryptoBoxSealOpen(opened, box, box.size.toLong(), public, secret))
        assertArrayEquals(plain, GZIPInputStream(opened.inputStream()).readBytes())

        // Fixture for the laptop's test suite: proves PyNaCl opens what the phone seals.
        File("build/phone-sealed.nh").apply { parentFile.mkdirs() }.writeBytes(blob)
    }

    @Test
    fun outboxQueuesOnlyChangedRecords() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        val outbox = Outbox(dir, Sealer.fromBase64(publicB64, ::jvmSeal)) { "2026-11-12T07:00:00Z" }
        assertTrue(outbox.record("ble_sleep", "2026-11-12", "test", mapOf("v" to 1)))
        assertEquals(false, outbox.record("ble_sleep", "2026-11-12", "test", mapOf("v" to 1)))
        assertTrue(outbox.record("ble_sleep", "2026-11-12", "test", mapOf("v" to 2), based = true))
        assertTrue(outbox.record("ble_training", "2026-11-12_U/0/2026/E", "test", mapOf("v" to 1)))
        assertEquals(
            listOf("raw/ble_sleep/2026-11-12.json.nh", "raw/ble_training/2026-11-12_U-0-2026-E.json.nh"),
            outbox.pending().map { it.first },
        )
    }

    @Test
    fun javaTimeAndSpecialValuesSerialiseLikeTheLaptopExpects() {
        val json = Records.gson.toJson(mapOf("d" to java.time.LocalDate.of(2026, 11, 9),
            "t" to java.time.LocalDateTime.of(2026, 11, 9, 8, 0, 5)))
        assertEquals("""{"d":"2026-11-09","t":"2026-11-09T08:00:05"}""", json)
    }
}
