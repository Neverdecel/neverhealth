package nl.neverhealth.loop

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.goterl.lazysodium.LazySodiumJava
import com.goterl.lazysodium.SodiumJava
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BackupStateTest {
    private val ctx: Application = ApplicationProvider.getApplicationContext()
    private val drive = Uri.parse("content://com.google.android.apps.docs.storage/document/1")
    private val here = Uri.parse("content://com.android.providers.downloads.documents/document/1")

    /** With the real values of Argon2id. */
    @Test
    fun theKeyComesBackAfterARestartAndThePasswordIsNotStored() {
        val key = BackupCrypto(LazySodiumJava(SodiumJava())).key("correct horse")
        assertEquals(BackupCrypto.OPS to BackupCrypto.MEM_KIB, key.ops to key.memKib)
        assertNull(BackupState(ctx).uri)
        assertNull(BackupState(ctx).key)
        BackupState(ctx).choose(drive, "a.nhb", key)
        val back = BackupState(ctx)
        assertEquals(drive, back.uri)
        assertArrayEquals(key.key, back.key!!.key)
        assertArrayEquals(key.salt, back.key!!.salt)
        assertEquals(key.ops to key.memKib, back.key!!.ops to back.key!!.memKib)
        assertFalse(ctx.getSharedPreferences("backup", 0).all.values.any { "correct horse" in "$it" })
    }

    @Test
    fun aNewPlaceForgetsTheResultOfTheOldOne() {
        val key = BackupKey(ByteArray(32), ByteArray(16), 1, 8)
        val s = BackupState(ctx)
        s.choose(drive, "a.nhb", key)
        s.good(Instant.parse("2026-11-10T20:00:00Z"), 12)
        s.failed("why", gone = true)
        assertEquals("a failure does not hide the last good backup", Instant.parse("2026-11-10T20:00:00Z"), s.last)
        assertTrue(s.gone)
        s.choose(here, "b.nhb", key)
        assertNull(s.last)
        assertNull(s.failure)
        assertFalse(s.gone)
        s.failed("why", gone = true)
        s.good(Instant.parse("2026-11-11T20:00:00Z"), 13)
        assertNull(s.failure)
        assertFalse(s.gone)
    }

    @Test
    fun aFileOnThePhoneIsNotAwayFromIt() {
        assertTrue(Backups.onPhone(here))
        assertFalse(Backups.onPhone(drive))
        assertFalse(Backups.onPhone(null))
    }
}
