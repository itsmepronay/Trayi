package com.onlinesimpletools.trayi.core.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class EncryptedPayload(
    val iv: ByteArray,
    val ciphertext: ByteArray,
)

sealed class VaultCryptoException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class KeyInvalidated(message: String, cause: Throwable? = null) : VaultCryptoException(message, cause)
    class KeystoreUnavailable(message: String, cause: Throwable? = null) : VaultCryptoException(message, cause)
    class CorruptedCiphertext(message: String, cause: Throwable? = null) : VaultCryptoException(message, cause)
}

/**
 * Injectable cryptographic engine abstraction so Android Keystore AES-GCM
 * can be swapped with a deterministic JVM AES-GCM implementation in unit tests.
 */
interface VaultCipher {
    val isHardwareBacked: Boolean
    val algorithmName: String

    @Throws(VaultCryptoException::class)
    fun encrypt(plaintext: ByteArray): EncryptedPayload

    @Throws(VaultCryptoException::class)
    fun decrypt(payload: EncryptedPayload): ByteArray
}

/**
 * Production Android Keystore AES-256-GCM cipher.
 *
 * - Generates a non-exportable 256-bit AES key inside AndroidKeyStore.
 * - Uses randomized encryption so Android Keystore generates a unique 12-byte GCM IV
 *   for every encryption operation.
 * - Uses 128-bit GCM authentication tag to detect tampered or corrupted ciphertext.
 */
class AndroidKeystoreAesGcmCipher(
    private val keyAlias: String = DEFAULT_KEY_ALIAS,
) : VaultCipher {

    override val isHardwareBacked: Boolean = true
    override val algorithmName: String = TRANSFORMATION

    override fun encrypt(plaintext: ByteArray): EncryptedPayload {
        val secretKey = getOrCreateKey()
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey)
            val iv = cipher.iv
            if (iv == null || iv.size != GCM_IV_LENGTH_BYTES) {
                throw VaultCryptoException.KeystoreUnavailable(
                    "Android Keystore did not produce a valid 12-byte GCM nonce.",
                )
            }
            val ciphertext = cipher.doFinal(plaintext)
            EncryptedPayload(iv = iv, ciphertext = ciphertext)
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw VaultCryptoException.KeyInvalidated(
                "Android Keystore encryption key was permanently invalidated. Re-enter your API key to re-encrypt.",
                e,
            )
        } catch (e: VaultCryptoException) {
            throw e
        } catch (e: Exception) {
            throw VaultCryptoException.KeystoreUnavailable(
                "Unable to encrypt credential with Android Keystore.",
                e,
            )
        }
    }

    override fun decrypt(payload: EncryptedPayload): ByteArray {
        if (payload.iv.size != GCM_IV_LENGTH_BYTES || payload.ciphertext.size <= GCM_TAG_LENGTH_BYTES) {
            throw VaultCryptoException.CorruptedCiphertext("Stored credential payload is malformed or truncated.")
        }
        val secretKey = getExistingKey()
            ?: throw VaultCryptoException.KeyInvalidated(
                "Android Keystore key is missing. Delete and re-enter your stored API key.",
            )
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            val spec = GCMParameterSpec(GCM_TAG_LENGTH_BITS, payload.iv)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, spec)
            cipher.doFinal(payload.ciphertext)
        } catch (e: KeyPermanentlyInvalidatedException) {
            throw VaultCryptoException.KeyInvalidated(
                "Android Keystore encryption key was permanently invalidated. Re-enter your API key.",
                e,
            )
        } catch (e: AEADBadTagException) {
            throw VaultCryptoException.CorruptedCiphertext(
                "Credential integrity check failed. The stored ciphertext may be corrupted.",
                e,
            )
        } catch (e: GeneralSecurityException) {
            throw VaultCryptoException.CorruptedCiphertext(
                "Failed to decrypt stored credential.",
                e,
            )
        } catch (e: Exception) {
            throw VaultCryptoException.KeystoreUnavailable(
                "Android Keystore is temporarily unavailable.",
                e,
            )
        }
    }

    private fun getExistingKey(): SecretKey? {
        return try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            keyStore.getKey(keyAlias, null) as? SecretKey
        } catch (e: UnrecoverableKeyException) {
            throw VaultCryptoException.KeyInvalidated(
                "Android Keystore key could not be recovered. Re-enter your API key.",
                e,
            )
        } catch (e: Exception) {
            throw VaultCryptoException.KeystoreUnavailable(
                "Android Keystore could not be accessed.",
                e,
            )
        }
    }

    private fun getOrCreateKey(): SecretKey {
        getExistingKey()?.let { return it }
        return try {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(AES_KEY_SIZE_BITS)
                .setRandomizedEncryptionRequired(true)
                .build()
            generator.init(spec)
            generator.generateKey()
        } catch (e: Exception) {
            throw VaultCryptoException.KeystoreUnavailable(
                "Could not initialize Android Keystore AES-GCM key.",
                e,
            )
        }
    }

    companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val DEFAULT_KEY_ALIAS = "trayi_credential_vault_aes_gcm_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val AES_KEY_SIZE_BITS = 256
        const val GCM_IV_LENGTH_BYTES = 12
        const val GCM_TAG_LENGTH_BITS = 128
        const val GCM_TAG_LENGTH_BYTES = 16
    }
}
