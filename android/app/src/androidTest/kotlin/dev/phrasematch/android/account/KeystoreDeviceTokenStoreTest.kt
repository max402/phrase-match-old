package dev.phrasematch.android.account

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * GH-285 (issue #285): the Keystore-backed device token store, on a real
 * device keystore and real files. Every acceptance criterion maps to a test
 * here:
 *
 * - AC6, "KeystoreDeviceTokenStore creates one 64-hex token and a new
 *   instance over the same file returns it":
 *   [tokenIsCreatedOnceAndReused] — the first [DeviceTokenStore.token] call
 *   creates a 64-character lower-case hex token, the same instance returns
 *   it again, and a fresh instance over the same file reads the same token
 *   back;
 * - the store's own file layout: [theDefaultFileHoldsTheToken] — a store
 *   built with its default file sits at `noBackupFilesDir/device-token`,
 *   and the file's bytes are the AES/GCM ciphertext, not the token itself;
 * - the ticket's replacement rule, "an unreadable file is replaced by a new
 *   token": [unreadableFileIsReplacedWithANewToken] — one flipped
 *   ciphertext byte makes the GCM tag mismatch, and the next call generates
 *   a fresh valid token and keeps it.
 *
 * Every test uses its own file and its own keystore alias — the alias is
 * derived from a per-test-class UUID, and JUnit4 builds a fresh class
 * instance per test method — so no test can read another's file or reuse
 * another's key, and [cleanUp] removes each test's files afterwards.
 */
@RunWith(AndroidJUnit4::class)
class KeystoreDeviceTokenStoreTest {

    private val targetContext: Context =
        InstrumentationRegistry.getInstrumentation().targetContext

    /** Per-test keystore alias: a fresh class instance per test method gets
     *  a fresh UUID, so two tests never share a key. */
    private val keyAlias: String = "phrasematch.device-token.test-${UUID.randomUUID()}"

    private val files = mutableListOf<File>()

    @After
    fun cleanUp() {
        files.forEach { it.parentFile?.deleteRecursively() }
    }

    private fun newFile(): File =
        File(targetContext.noBackupFilesDir, "device-token-tests/${UUID.randomUUID()}")
            .also { files.add(it) }

    private fun newStore(file: File): KeystoreDeviceTokenStore =
        KeystoreDeviceTokenStore(targetContext, file, keyAlias)

    @Test
    fun tokenIsCreatedOnceAndReused() = runBlocking {
        // AC6, and the ticket's example: one 64-hex token, created once.
        val file = newFile()
        val first = newStore(file)

        val token = first.token()
        assertTrue(
            "the token must be 64 lower-case hex characters, was: $token",
            token.matches(Regex("^[0-9a-f]{64}$")),
        )
        assertEquals("the same instance must return its own token", token, first.token())

        // A new instance over the same file returns the same token: the
        // installation owns exactly the jobs this token proves.
        val second = newStore(file)
        assertEquals("a new instance must read the stored token back", token, second.token())
        assertEquals(token, newStore(file).token())
    }

    @Test
    fun theDefaultFileHoldsTheToken() = runBlocking {
        // The layout the ticket names: a default-constructed store keeps its
        // file under noBackupFilesDir, and the file carries the encrypted
        // token, not the token itself.
        val defaultFile = File(targetContext.noBackupFilesDir, "device-token")
        try {
            val token = KeystoreDeviceTokenStore(targetContext, keyAlias = keyAlias).token()
            assertTrue("expected token file ${defaultFile.absolutePath} to exist", defaultFile.isFile)
            // Latin-1 maps each byte to one character, so this searches the
            // file's raw bytes for the token's exact string.
            val rawText = String(defaultFile.readBytes(), Charsets.ISO_8859_1)
            assertFalse("the stored file must not contain the token string", rawText.contains(token))
            // And the default location round-trips through a second instance.
            assertEquals(
                token,
                KeystoreDeviceTokenStore(targetContext, keyAlias = keyAlias).token(),
            )
        } finally {
            defaultFile.delete()
        }
    }

    @Test
    fun unreadableFileIsReplacedWithANewToken() = runBlocking {
        // The ticket's rule: an unreadable file is replaced by a new token.
        val file = newFile()
        val original = newStore(file).token()

        // Flip the last byte — inside the GCM authentication tag — so the
        // file is the right size and shape but cannot decrypt.
        val altered = file.readBytes().copyOf()
        altered[altered.size - 1] = (altered[altered.size - 1].toInt() xor 0xFF).toByte()
        file.writeBytes(altered)

        val replaced = newStore(file).token()
        assertTrue(
            "the replacement must be a fresh valid token, was: $replaced",
            replaced.matches(Regex("^[0-9a-f]{64}$")),
        )
        assertNotEquals("the unreadable file's token must not survive", original, replaced)
        // The replacement is written and stable, not regenerated per call.
        assertEquals(replaced, newStore(file).token())
    }
}