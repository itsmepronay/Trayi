package com.onlinesimpletools.trayi.core.security

import com.onlinesimpletools.trayi.ai.contracts.CredentialReference
import com.onlinesimpletools.trayi.ai.contracts.CredentialRetrievalResult
import com.onlinesimpletools.trayi.ai.contracts.CredentialVault
import com.onlinesimpletools.trayi.ai.contracts.buildMaskedKeyPreview
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okio.Buffer
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import java.io.File
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets

data class VaultRecord(
    val version: Int,
    val algorithm: String,
    val ivBase64: String,
    val ciphertextBase64: String,
    val maskedPreview: String,
)

interface VaultBackingStore {
    fun readAll(): Map<String, VaultRecord>
    fun writeAll(records: Map<String, VaultRecord>)
    fun deleteAll()
}

/**
 * App-private persistent file store for encrypted credential records.
 * Intended to be placed inside Android's `context.noBackupFilesDir` so ciphertext
 * is never stored in ordinary SharedPreferences, SQLite, or cloud Auto Backup.
 */
class FileVaultBackingStore(
    private val vaultFile: File,
) : VaultBackingStore {

    override fun readAll(): Map<String, VaultRecord> {
        if (!vaultFile.exists() || vaultFile.length() == 0L) return emptyMap()
        val raw = try {
            vaultFile.readText(StandardCharsets.UTF_8)
        } catch (_: Exception) {
            return emptyMap()
        }
        return parseRecords(raw)
    }

    override fun writeAll(records: Map<String, VaultRecord>) {
        if (records.isEmpty()) {
            deleteAll()
            return
        }
        vaultFile.parentFile?.mkdirs()
        val serialized = serializeRecords(records)
        val tempFile = File(vaultFile.parentFile, "${vaultFile.name}.tmp")
        tempFile.writeText(serialized, StandardCharsets.UTF_8)
        if (!tempFile.renameTo(vaultFile)) {
            vaultFile.writeText(serialized, StandardCharsets.UTF_8)
            tempFile.delete()
        }
    }

    override fun deleteAll() {
        if (vaultFile.exists()) {
            vaultFile.delete()
        }
        val tempFile = File(vaultFile.parentFile, "${vaultFile.name}.tmp")
        if (tempFile.exists()) {
            tempFile.delete()
        }
    }

    private fun serializeRecords(records: Map<String, VaultRecord>): String {
        val buffer = Buffer()
        JsonWriter.of(buffer).use { writer ->
            writer.indent = "  "
            writer.beginObject()
            writer.name("schemaVersion").value(SCHEMA_VERSION)
            writer.name("entries")
            writer.beginObject()
            for ((alias, record) in records) {
                writer.name(alias)
                writer.beginObject()
                writer.name("version").value(record.version)
                writer.name("algorithm").value(record.algorithm)
                writer.name("iv").value(record.ivBase64)
                writer.name("ciphertext").value(record.ciphertextBase64)
                writer.name("preview").value(record.maskedPreview)
                writer.endObject()
            }
            writer.endObject()
            writer.endObject()
        }
        return buffer.readUtf8()
    }

    private fun parseRecords(rawJson: String): Map<String, VaultRecord> {
        val result = linkedMapOf<String, VaultRecord>()
        try {
            val buffer = Buffer().writeUtf8(rawJson)
            JsonReader.of(buffer).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "entries" -> {
                            reader.beginObject()
                            while (reader.hasNext()) {
                                val alias = reader.nextName()
                                var version = 1
                                var algorithm = AndroidKeystoreAesGcmCipher.TRANSFORMATION
                                var iv = ""
                                var ciphertext = ""
                                var preview = ""
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    when (reader.nextName()) {
                                        "version" -> version = reader.nextInt()
                                        "algorithm" -> algorithm = reader.nextString()
                                        "iv" -> iv = reader.nextString()
                                        "ciphertext" -> ciphertext = reader.nextString()
                                        "preview" -> preview = reader.nextString()
                                        else -> reader.skipValue()
                                    }
                                }
                                reader.endObject()
                                result[alias] = VaultRecord(
                                    version = version,
                                    algorithm = algorithm,
                                    ivBase64 = iv,
                                    ciphertextBase64 = ciphertext,
                                    maskedPreview = preview,
                                )
                            }
                            reader.endObject()
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
        } catch (_: Exception) {
            return emptyMap()
        }
        return result
    }

    companion object {
        const val SCHEMA_VERSION = 1
        const val DEFAULT_FILENAME = "trayi_encrypted_vault_v1.json"
    }
}

/**
 * Production-oriented encrypted credential vault backed by Android Keystore AES-GCM
 * and app-private file persistence.
 *
 * Security guarantees:
 * - Never writes plaintext API keys to disk, SharedPreferences, SQLite, or logs.
 * - Uses authenticated AES-GCM encryption with a unique nonce per write.
 * - Zeroes intermediate plaintext ByteArrays promptly after encryption/decryption.
 * - Removes persisted ciphertext on deleteKey() / clearAll().
 */
class EncryptedCredentialVault(
    private val cipher: VaultCipher,
    private val backingStore: VaultBackingStore,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : CredentialVault {

    override val isHardwareBacked: Boolean
        get() = cipher.isHardwareBacked

    private val mutex = Mutex()

    override suspend fun storeKey(alias: String, secretChars: CharArray): CredentialReference =
        withContext(ioDispatcher) {
            require(alias.isNotBlank()) { "Credential alias cannot be blank." }
            require(secretChars.isNotEmpty()) { "API key cannot be empty." }

            mutex.withLock {
                val plaintextBytes = charsToUtf8Bytes(secretChars)
                try {
                    val encrypted = cipher.encrypt(plaintextBytes)
                    val preview = buildMaskedKeyPreview(secretChars)
                    val record = VaultRecord(
                        version = FileVaultBackingStore.SCHEMA_VERSION,
                        algorithm = cipher.algorithmName,
                        ivBase64 = encrypted.iv.toByteString().base64(),
                        ciphertextBase64 = encrypted.ciphertext.toByteString().base64(),
                        maskedPreview = preview,
                    )
                    val updated = backingStore.readAll().toMutableMap()
                    updated[alias] = record
                    backingStore.writeAll(updated)
                    CredentialReference(
                        keyAlias = alias,
                        hasStoredSecret = true,
                        maskedPreview = preview,
                    )
                } finally {
                    plaintextBytes.fill(0)
                }
            }
        }

    override suspend fun retrieveKey(alias: String): CredentialRetrievalResult =
        withContext(ioDispatcher) {
            mutex.withLock {
                val record = backingStore.readAll()[alias]
                    ?: return@withLock CredentialRetrievalResult.Missing

                val ivBytes = record.ivBase64.decodeBase64()?.toByteArray()
                val cipherBytes = record.ciphertextBase64.decodeBase64()?.toByteArray()
                if (ivBytes == null || cipherBytes == null || ivBytes.isEmpty() || cipherBytes.isEmpty()) {
                    return@withLock CredentialRetrievalResult.Corrupted(
                        "Stored credential metadata is malformed. Remove and re-enter your API key.",
                    )
                }

                var decryptedBytes: ByteArray? = null
                try {
                    decryptedBytes = cipher.decrypt(EncryptedPayload(iv = ivBytes, ciphertext = cipherBytes))
                    val chars = utf8BytesToChars(decryptedBytes)
                    if (chars.isEmpty()) {
                        CredentialRetrievalResult.Corrupted("Decrypted credential was empty.")
                    } else {
                        CredentialRetrievalResult.Found(chars)
                    }
                } catch (e: VaultCryptoException.CorruptedCiphertext) {
                    CredentialRetrievalResult.Corrupted(e.message ?: "Stored credential ciphertext is corrupted.")
                } catch (e: VaultCryptoException.KeyInvalidated) {
                    CredentialRetrievalResult.KeyUnavailable(
                        e.message ?: "Encryption key was invalidated. Remove and re-enter your API key.",
                    )
                } catch (e: VaultCryptoException.KeystoreUnavailable) {
                    CredentialRetrievalResult.KeyUnavailable(
                        e.message ?: "Android Keystore is unavailable.",
                    )
                } finally {
                    decryptedBytes?.fill(0)
                }
            }
        }

    override suspend fun hasKey(alias: String): Boolean = withContext(ioDispatcher) {
        mutex.withLock {
            backingStore.readAll().containsKey(alias)
        }
    }

    override suspend fun getKeyPreview(alias: String): String? = withContext(ioDispatcher) {
        mutex.withLock {
            backingStore.readAll()[alias]?.maskedPreview
        }
    }

    override suspend fun deleteKey(alias: String) = withContext(ioDispatcher) {
        mutex.withLock {
            val current = backingStore.readAll()
            if (!current.containsKey(alias)) return@withLock
            val updated = current.toMutableMap()
            updated.remove(alias)
            backingStore.writeAll(updated)
        }
    }

    override suspend fun clearAll() = withContext(ioDispatcher) {
        mutex.withLock {
            backingStore.deleteAll()
        }
    }

    private fun charsToUtf8Bytes(chars: CharArray): ByteArray {
        val byteBuffer = StandardCharsets.UTF_8.encode(CharBuffer.wrap(chars))
        return ByteArray(byteBuffer.remaining()).also { byteBuffer.get(it) }
    }

    private fun utf8BytesToChars(bytes: ByteArray): CharArray {
        val charBuffer = StandardCharsets.UTF_8.decode(ByteBuffer.wrap(bytes))
        return CharArray(charBuffer.remaining()).also { charBuffer.get(it) }
    }
}
