package nl.neverhealth.loop

import com.goterl.lazysodium.LazySodium
import com.goterl.lazysodium.interfaces.PwHash
import com.sun.jna.NativeLong
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.text.Normalizer

/** Why the app cannot use a file as a backup. The screen has a text for each. */
sealed class BadBackup(why: String) : IOException(why) {
    /** The start of the file is not that of a backup. */
    class NotABackup : BadBackup("geen back-upbestand")
    /** The first part does not open: a wrong password, or damage in that part. The two look the same. */
    class WrongPassword : BadBackup("wachtwoord klopt niet, of het begin is beschadigd")
    class Damaged : BadBackup("het bestand is beschadigd of niet compleet")
    /** A later version of the app made it. */
    class TooNew : BadBackup("gemaakt door een nieuwere versie")
}

/** The key of a backup file, and the values that make it from the password. A file holds the values, never the key. */
class BackupKey(val key: ByteArray, val salt: ByteArray, val ops: Int, val memKib: Int)

/** The two functions of libsodium that a backup uses: Argon2id and XChaCha20-Poly1305. The tests give the JVM build of it. */
class BackupCrypto(private val sodium: LazySodium) {
    /** Make the key of [password] with these values. It takes a part of a second and [memKib] of memory: that makes guessing slow. */
    fun key(password: String, salt: ByteArray = random(SALT), ops: Int = OPS, memKib: Int = MEM_KIB): BackupKey = orNoMemory {
        // One form for a letter with an accent: keyboards give different ones.
        val pw = Normalizer.normalize(password, Normalizer.Form.NFC).toByteArray()
        val out = ByteArray(KEY)
        if (!sodium.cryptoPwHash(out, out.size, pw, pw.size, salt, ops.toLong(), NativeLong(memKib * 1024L), PwHash.Alg.PWHASH_ALG_ARGON2ID13)) throw NoMemory()
        BackupKey(out, salt, ops, memKib)
    }

    fun seal(plain: ByteArray, size: Int, ad: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray {
        val out = ByteArray(size + TAG)
        check(sodium.cryptoAeadXChaCha20Poly1305IetfEncrypt(out, null, plain, size.toLong(), ad, ad.size.toLong(), null, nonce, key)) { "versleutelen mislukt" }
        return out
    }

    /** Null: a different key, or a change in the data. */
    fun open(sealed: ByteArray, ad: ByteArray, nonce: ByteArray, key: ByteArray): ByteArray? {
        val out = ByteArray(sealed.size - TAG)
        return out.takeIf { sodium.cryptoAeadXChaCha20Poly1305IetfDecrypt(out, null, null, sealed, sealed.size.toLong(), ad, ad.size.toLong(), nonce, key) }
    }

    companion object {
        const val KEY = 32
        const val SALT = 16
        const val TAG = 16
        /** Three passes over 64 MB. */
        const val OPS = 3
        const val MEM_KIB = 64 * 1024

        fun random(n: Int) = ByteArray(n).also { SecureRandom().nextBytes(it) }
    }
}

/**
 * The format of a backup file (docs/phone-app.md, "The backup file"):
 *
 * [MAGIC], ops and memory (KiB) of Argon2id as 4 bytes each, the salt (16), the nonce start (16). Then parts of
 * [PART] bytes, each with XChaCha20-Poly1305. The nonce of a part is the nonce start, its number (7 bytes) and 1 for the
 * last part (0 for the others). The header is the additional data of each part. Thus a change, a missing part, a different
 * order and an early end all give an error.
 *
 * Inside: entries with a name (2 bytes for the length, UTF-8) and gzip content (4 bytes for the length). An empty name
 * ends the list, with the number of entries (4 bytes). All numbers are big-endian. The first entry is [INFO].
 */
object BackupFile {
    val MAGIC = "NHB1".toByteArray()
    const val HEADER = 4 + 4 + 4 + BackupCrypto.SALT + 16
    const val PART = 1 shl 20
    const val INFO = "backup.json"
    /** Limits for the values in a header: a strange file must not take all memory of the phone. */
    private const val MAX_OPS = 16
    private const val MAX_MEM_KIB = 256 * 1024
    private const val MAX_ENTRY = 128 shl 20

    private fun nonce(header: ByteArray, part: Long, last: Boolean): ByteArray =
        ByteBuffer.allocate(24).put(header, HEADER - 16, 16).putLong((part shl 8) or (if (last) 1 else 0)).array()

    /** Writes the entries to [out]. Only [finish] makes the file complete. */
    class Writer(private val out: OutputStream, private val key: BackupKey, private val crypto: BackupCrypto) {
        private val header = ByteBuffer.allocate(HEADER).put(MAGIC).putInt(key.ops).putInt(key.memKib).put(key.salt).put(BackupCrypto.random(16)).array()
        private val part = ByteArray(PART)
        private var size = 0
        private var number = 0L
        var entries = 0
            private set

        private val data = DataOutputStream(object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
            override fun write(b: ByteArray, off: Int, len: Int) {
                var at = off
                while (at < off + len) {
                    if (size == PART) flushPart(last = false)
                    val n = minOf(PART - size, off + len - at)
                    b.copyInto(part, size, at, at + n)
                    size += n
                    at += n
                }
            }
        })

        init {
            out.write(header)
        }

        private fun flushPart(last: Boolean) {
            out.write(crypto.seal(part, size, header, nonce(header, number++, last), key.key))
            size = 0
        }

        /** [gz]: the gzip of the content. */
        fun entry(name: String, gz: ByteArray) {
            val n = name.toByteArray()
            require(n.isNotEmpty() && n.size < 1 shl 15)
            data.writeShort(n.size)
            data.write(n)
            data.writeInt(gz.size)
            data.write(gz)
            entries++
        }

        fun finish() {
            data.writeShort(0)
            data.writeInt(entries)
            flushPart(last = true)
        }
    }

    /** Reads the entries of a file. The password gives the key, after the reader took its values from the header. */
    class Reader(private val source: InputStream, private val crypto: BackupCrypto, key: (salt: ByteArray, ops: Int, memKib: Int) -> BackupKey) {
        private val header = source.readNBytes(HEADER)
        private val key: BackupKey
        private var number = 0L
        private var ended = false
        /** The first byte of the next part; -1: the end of the file. */
        private var next: Int
        private var part = ByteArray(0)
        private var at = 0

        init {
            if (header.size != HEADER || !header.copyOf(4).contentEquals(MAGIC)) throw BadBackup.NotABackup()
            val h = ByteBuffer.wrap(header, 4, 8)
            val ops = h.int
            val mem = h.int
            if (ops !in 1..MAX_OPS || mem !in 8..MAX_MEM_KIB) throw BadBackup.Damaged()
            this.key = key(header.copyOfRange(12, 12 + BackupCrypto.SALT), ops, mem)
            next = source.read()
        }

        private fun more(): Boolean {
            if (ended) return false
            if (next < 0) throw BadBackup.Damaged()
            val sealed = ByteArrayOutputStream(PART + BackupCrypto.TAG)
            sealed.write(next)
            sealed.write(source.readNBytes(PART + BackupCrypto.TAG - 1))
            next = if (sealed.size() == PART + BackupCrypto.TAG) source.read() else -1
            if (sealed.size() < BackupCrypto.TAG) throw BadBackup.Damaged()
            part = crypto.open(sealed.toByteArray(), header, nonce(header, number, last = next < 0), key.key)
                ?: throw if (number == 0L) BadBackup.WrongPassword() else BadBackup.Damaged()
            ended = next < 0
            number++
            at = 0
            return true
        }

        private val data = DataInputStream(object : InputStream() {
            override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xff }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                while (at == part.size) if (!more()) return -1
                val n = minOf(len, part.size - at)
                part.copyInto(b, off, at, at + n)
                at += n
                return n
            }
        })

        /** Gives each entry to [each], and returns their number after the end of the file is checked. */
        fun entries(each: (name: String, gz: ByteArray) -> Unit): Int = try {
            var n = 0
            while (true) {
                val size = data.readUnsignedShort()
                if (size == 0) break
                val name = String(ByteArray(size).also(data::readFully))
                val length = data.readInt()
                if (length !in 0..MAX_ENTRY) throw BadBackup.Damaged()
                each(name, ByteArray(length).also(data::readFully))
                n++
            }
            if (data.readInt() != n || data.read() != -1) throw BadBackup.Damaged()
            n
        } catch (e: EOFException) {
            throw BadBackup.Damaged()
        }
    }
}
