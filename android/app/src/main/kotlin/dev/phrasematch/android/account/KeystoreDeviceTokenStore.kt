package dev.phrasematch.android.account

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import dev.phrasematch.android.network.DeviceTokenStore
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.concurrent.CancellationException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The [DeviceTokenStore] that keeps the installation's device token in the
 *  Android Keystore's protection (GH-285, part of #4).
 *
 *  The token is 32 secure-random bytes rendered as 64 lower-case hex
 *  characters, encrypted with AES/GCM/NoPadding under a 256-bit key that
 *  lives in the `AndroidKeyStore` provider under this store's own alias —
 *  separate from the session key — and never leaves it. The encrypted file
 *  sits under `noBackupFilesDir` and holds the 12-byte IV the cipher
 *  generated for that write followed by the GCM ciphertext, written
 *  atomically with [AtomicFile] on [Dispatchers.IO], exactly the layout
 *  [KeystoreSessionCredentialStore] uses for sessions.
 *
 *  The first [token] call creates the token and writes it; every later call
 *  reads the same file and returns the same token, so one installation owns
 *  exactly the jobs its token proves. A file that cannot be decrypted —
 *  altered bytes, a truncated write, a key the device no longer holds — or
 *  whose plaintext is not a 64-character lower-case hex token is not
 *  trusted: it is deleted and replaced by a new token, the contract's rule
 *  for an installation that lost access to its own jobs. A
 *  [kotlinx.coroutines.CancellationException] from the caller is never
 *  swallowed and never deletes anything. */
class KeystoreDeviceTokenStore(
    context: Context,
    private val file: File = File(context.noBackupFilesDir, "device-token"),
    private val keyAlias: String = "phrasematch.device-token",
) : DeviceTokenStore {

    override suspend fun token(): String = withContext(Dispatchers.IO) {
        // One process-wide lock: two concurrent first calls must not each
        // generate a token and leave the file answering for only one of them.
        synchronized(LOCK) {
            val stored = try {
                readStored()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Exception) {
                // GeneralSecurityException (a GCM tag mismatch from altered
                // bytes), a short or malformed file: untrustworthy, so it
                // goes — through AtomicFile, so a stale .bak goes with it —
                // and a new token takes its place.
                null
            }
            if (stored != null) return@synchronized stored
            AtomicFile(file).delete()
            createToken()
        }
    }

    /** The token the file holds, or null when there is no file. A file that
     *  decrypts to something other than the token's exact shape is a failure
     *  like any other unreadable one. */
    private fun readStored(): String? {
        val bytes = try {
            // AtomicFile's readFully recovers a write that was interrupted
            // before finishWrite, so a stale .bak is read instead of a
            // half-written file.
            AtomicFile(file).readFully()
        } catch (missing: java.io.FileNotFoundException) {
            return null
        }
        if (bytes.size <= IV_LENGTH_BYTES) {
            // Not even a full IV: the file cannot hold a ciphertext.
            error("device token file ${file.name} is ${bytes.size} bytes, too short")
        }
        val plaintext = Cipher.getInstance(CIPHER_TRANSFORMATION).run {
            init(
                Cipher.DECRYPT_MODE,
                deviceKey(),
                GCMParameterSpec(TAG_LENGTH_BITS, bytes, 0, IV_LENGTH_BYTES),
            )
            doFinal(bytes, IV_LENGTH_BYTES, bytes.size - IV_LENGTH_BYTES)
        }
        val token = plaintext.toString(Charsets.UTF_8)
        if (!TOKEN_PATTERN.matches(token)) {
            error("device token file ${file.name} holds ${token.length} characters that are not 64 lower-case hex")
        }
        return token
    }

    /** Generates the token, encrypts it and writes it atomically, and returns
     *  it. */
    private fun createToken(): String {
        val random = ByteArray(TOKEN_BYTES)
        SecureRandom().nextBytes(random)
        val token = random.joinToString("") { "%02x".format(it) }

        // Encrypting with the Keystore key and no explicit IV makes the
        // provider generate a fresh random IV per write; cipher.iv then
        // reports it so the file can carry it for decryption.
        val cipher = Cipher.getInstance(CIPHER_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, deviceKey())
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(token.toByteArray(Charsets.UTF_8))

        file.parentFile?.let { parent ->
            check(parent.isDirectory || parent.mkdirs()) {
                "cannot create the device token directory ${parent.absolutePath}"
            }
        }
        val atomicFile = AtomicFile(file)
        val stream = atomicFile.startWrite()
        try {
            stream.write(iv)
            stream.write(ciphertext)
            atomicFile.finishWrite(stream)
        } catch (failure: Exception) {
            // failWrite removes the half-written file, so a failed write
            // can never leave a file readStored() would hand back as corrupt.
            atomicFile.failWrite(stream)
            throw failure
        }
        return token
    }

    /** The AES-256 GCM key under [keyAlias] in the `AndroidKeyStore`
     *  provider, generated on first use. */
    private fun deviceKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(keyAlias, null)
        if (existing is SecretKey) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    private companion object {
        /** Process-wide: creation is a read-then-write, and two instances in
         *  one process must not interleave it. */
        val LOCK = Any()

        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val CIPHER_TRANSFORMATION =
            "${KeyProperties.KEY_ALGORITHM_AES}/${KeyProperties.BLOCK_MODE_GCM}/${KeyProperties.ENCRYPTION_PADDING_NONE}"

        /** The IV length the AndroidKeyStore provider generates for GCM. */
        const val IV_LENGTH_BYTES = 12

        /** The GCM authentication tag length in bits. */
        const val TAG_LENGTH_BITS = 128

        /** The contract's minimum is 128 bits per installation; this client
         *  uses 256 bits, rendered as 64 lower-case hex characters. */
        const val TOKEN_BYTES = 32

        val TOKEN_PATTERN = Regex("[0-9a-f]{64}")
    }
}