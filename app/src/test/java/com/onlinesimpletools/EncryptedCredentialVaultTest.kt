package com.onlinesimpletools

import com.onlinesimpletools.trayi.ai.contracts.CredentialRetrievalResult
import com.onlinesimpletools.trayi.core.security.AndroidKeystoreAesGcmCipher
import com.onlinesimpletools.trayi.core.security.EncryptedCredentialVault
import com.onlinesimpletools.trayi.core.security.EncryptedPayload
import com.onlinesimpletools.trayi.core.security.FileVaultBackingStore
import com.onlinesimpletools.trayi.core.security.VaultCipher
import com.onlinesimpletools.trayi.core.security.VaultCryptoException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * JVM tests for EncryptedCredentialVault + FileVaultBackingStore using a real
 * javax.crypto AES-256-GCM cipher abstraction (and failure-injection fakes).
 */
class EncryptedCredentialVaultTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class SoftwareAesGcmCipher(
        private val secretKey: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey(),
    ) : VaultCipher {
        private val random = SecureRandom()
        override val isHardwareBacked: Boolean = false
        override val algorithmName: String = AndroidKeystoreAesGcmCipher.TRANSFORMATION

        override fun encrypt(plaintext: ByteArray): EncryptedPayload {
            val iv = ByteArray(12).also { random.nextBytes(it) }
            val cipher = Cipher.getInstance(algorithmName)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
            return EncryptedPayload(iv = iv, ciphertext = cipher.doFinal(plaintext))
        }

        override fun decrypt(payload: EncryptedPayload): ByteArray {
            if (payload.iv.size != 12 || payload.ciphertext.size <= 16) {
                throw VaultCryptoException.CorruptedCiphertext("Malformed payload")
            }
            return try {
                val cipher = Cipher.getInstance(algorithmName)
                cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, payload.iv))
                cipher.doFinal(payload.ciphertext)
            } catch (e: AEADBadTagException) {
                throw VaultCryptoException.CorruptedCiphertext("GCM auth tag mismatch", e)
            }
        }
    }

    private fun newVaultFile(): File = File(tempFolder.root, "trayi_test_vault.json")

    @Test
    fun saveAndRetrieve_roundTripsAndNeverWritesPlaintextToDisk() = runTest {
        val file = newVaultFile()
        val store = FileVaultBackingStore(file)
        val vault = EncryptedCredentialVault(SoftwareAesGcmCipher(), store, Dispatchers.Unconfined)

        val fakeSecret = "sk-fake-test-credential-9988776655"
        val ref = vault.storeKey("alias_openai_compat", fakeSecret.toCharArray())

        assertTrue(ref.hasStoredSecret)
        assertTrue(vault.hasKey("alias_openai_compat"))
        assertEquals("sk-••••6655", ref.maskedPreview)
        assertTrue(file.exists())

        // Verify raw persisted file contains NO plaintext secret
        val rawFileText = file.readText()
        assertFalse(rawFileText.contains(fakeSecret))
        assertFalse(rawFileText.contains("9988776655"))
        assertTrue(rawFileText.contains("AES/GCM/NoPadding"))

        // Verify decryption returns exact original characters
        val retrieved = vault.retrieveKey("alias_openai_compat")
        assertTrue(retrieved is CredentialRetrievalResult.Found)
        assertArrayEquals(fakeSecret.toCharArray(), (retrieved as CredentialRetrievalResult.Found).secretChars)
    }

    @Test
    fun replaceExistingCredential_overwritesCiphertextAndPreview() = runTest {
        val file = newVaultFile()
        val vault = EncryptedCredentialVault(SoftwareAesGcmCipher(), FileVaultBackingStore(file), Dispatchers.Unconfined)

        vault.storeKey("alias_1", "sk-first-fake-key-1111".toCharArray())
        val ref2 = vault.storeKey("alias_1", "sk-second-fake-key-2222".toCharArray())

        assertEquals("sk-••••2222", ref2.maskedPreview)
        val retrieved = vault.retrieveKey("alias_1") as CredentialRetrievalResult.Found
        assertEquals("sk-second-fake-key-2222", String(retrieved.secretChars))
    }

    @Test
    fun deleteCredential_removesEntryAndPersistedCiphertext() = runTest {
        val file = newVaultFile()
        val store = FileVaultBackingStore(file)
        val vault = EncryptedCredentialVault(SoftwareAesGcmCipher(), store, Dispatchers.Unconfined)

        vault.storeKey("alias_del", "sk-delete-me-fake-3333".toCharArray())
        assertTrue(file.exists())
        val ciphertextBefore = store.readAll()["alias_del"]?.ciphertextBase64
        assertTrue(!ciphertextBefore.isNullOrEmpty())

        vault.deleteKey("alias_del")
        assertFalse(vault.hasKey("alias_del"))
        assertNull(vault.getKeyPreview("alias_del"))
        assertTrue(vault.retrieveKey("alias_del") is CredentialRetrievalResult.Missing)
        // When last credential is removed, persisted vault file is deleted cleanly
        assertFalse(file.exists())
    }

    @Test
    fun missingCredential_returnsMissingResult() = runTest {
        val vault = EncryptedCredentialVault(
            SoftwareAesGcmCipher(),
            FileVaultBackingStore(newVaultFile()),
            Dispatchers.Unconfined,
        )
        assertFalse(vault.hasKey("does_not_exist"))
        assertTrue(vault.retrieveKey("does_not_exist") is CredentialRetrievalResult.Missing)
    }

    @Test
    fun nonceUniqueness_encryptingSameSecretProducesDistinctIvsAndCiphertexts() = runTest {
        val file = newVaultFile()
        val store = FileVaultBackingStore(file)
        val vault = EncryptedCredentialVault(SoftwareAesGcmCipher(), store, Dispatchers.Unconfined)

        val secret = "sk-identical-secret-4444"
        vault.storeKey("alias_a", secret.toCharArray())
        vault.storeKey("alias_b", secret.toCharArray())

        val records = store.readAll()
        val recA = records["alias_a"]!!
        val recB = records["alias_b"]!!
        assertNotEquals(recA.ivBase64, recB.ivBase64)
        assertNotEquals(recA.ciphertextBase64, recB.ciphertextBase64)
    }

    @Test
    fun corruptedCiphertext_returnsCorruptedResultSafely() = runTest {
        val file = newVaultFile()
        val store = FileVaultBackingStore(file)
        val cipher = SoftwareAesGcmCipher()
        val vault = EncryptedCredentialVault(cipher, store, Dispatchers.Unconfined)

        vault.storeKey("alias_corrupt", "sk-valid-fake-secret-5555".toCharArray())

        // Tamper with ciphertext bytes on disk
        val original = store.readAll()["alias_corrupt"]!!
        val tampered = original.copy(
            ciphertextBase64 = "AAAA" + original.ciphertextBase64.drop(4),
        )
        store.writeAll(mapOf("alias_corrupt" to tampered))

        val result = vault.retrieveKey("alias_corrupt")
        assertTrue(result is CredentialRetrievalResult.Corrupted)
    }

    @Test
    fun keystoreInvalidatedOrUnavailable_returnsKeyUnavailableSafely() = runTest {
        val file = newVaultFile()
        val store = FileVaultBackingStore(file)
        val workingVault = EncryptedCredentialVault(SoftwareAesGcmCipher(), store, Dispatchers.Unconfined)
        workingVault.storeKey("alias_inv", "sk-fake-secret-6666".toCharArray())

        val invalidatedCipher = object : VaultCipher {
            override val isHardwareBacked: Boolean = true
            override val algorithmName: String = AndroidKeystoreAesGcmCipher.TRANSFORMATION
            override fun encrypt(plaintext: ByteArray): EncryptedPayload =
                throw VaultCryptoException.KeyInvalidated("Key permanently invalidated")
            override fun decrypt(payload: EncryptedPayload): ByteArray =
                throw VaultCryptoException.KeyInvalidated("Key permanently invalidated")
        }
        val vaultAfterInvalidation = EncryptedCredentialVault(invalidatedCipher, store, Dispatchers.Unconfined)
        assertTrue(vaultAfterInvalidation.retrieveKey("alias_inv") is CredentialRetrievalResult.KeyUnavailable)

        val unavailableCipher = object : VaultCipher {
            override val isHardwareBacked: Boolean = true
            override val algorithmName: String = AndroidKeystoreAesGcmCipher.TRANSFORMATION
            override fun encrypt(plaintext: ByteArray): EncryptedPayload =
                throw VaultCryptoException.KeystoreUnavailable("Keystore unavailable")
            override fun decrypt(payload: EncryptedPayload): ByteArray =
                throw VaultCryptoException.KeystoreUnavailable("Keystore unavailable")
        }
        val vaultUnavailable = EncryptedCredentialVault(unavailableCipher, store, Dispatchers.Unconfined)
        assertTrue(vaultUnavailable.retrieveKey("alias_inv") is CredentialRetrievalResult.KeyUnavailable)
    }
}
