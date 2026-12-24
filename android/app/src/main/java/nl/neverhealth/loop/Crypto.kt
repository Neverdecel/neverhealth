package nl.neverhealth.loop

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.GZIPOutputStream

/**
 * Object format shared with the laptop (src/neverhealth/remote.py):
 * MAGIC + crypto_box_seal(gzip(plain), publicKey). The phone only has the public key: it can
 * encrypt what it uploads, but cannot read anything back.
 */
class Sealer(private val publicKey: ByteArray, private val boxSeal: (ByteArray, ByteArray) -> ByteArray) {
    init {
        require(publicKey.size == 32) { "Publieke sleutel moet 32 bytes zijn" }
    }

    fun seal(plain: ByteArray): ByteArray = MAGIC + boxSeal(gzip(plain), publicKey)

    companion object {
        val MAGIC: ByteArray = "NH1\n".toByteArray(Charsets.US_ASCII)

        fun fromBase64(publicKey: String, boxSeal: (ByteArray, ByteArray) -> ByteArray) =
            Sealer(Base64.getDecoder().decode(publicKey.trim()), boxSeal)

        fun gzip(data: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            GZIPOutputStream(out).use { it.write(data) }
            return out.toByteArray()
        }
    }
}

/** libsodium's crypto_box_seal on Android. */
object Sodium {
    private val sodium by lazy { com.goterl.lazysodium.LazySodiumAndroid(com.goterl.lazysodium.SodiumAndroid()) }

    fun seal(message: ByteArray, publicKey: ByteArray): ByteArray {
        val out = ByteArray(com.goterl.lazysodium.interfaces.Box.SEALBYTES + message.size)
        check(sodium.cryptoBoxSeal(out, message, message.size.toLong(), publicKey)) { "crypto_box_seal mislukt" }
        return out
    }
}

fun sha256Hex(data: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
