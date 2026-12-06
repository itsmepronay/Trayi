package com.onlinesimpletools.trayi.ai.contracts

import kotlinx.coroutines.flow.Flow

/**
 * Shared provider contract isolating the chat UI and orchestration layer from
 * vendor-specific HTTP schemas, authentication headers, and streaming formats.
 */
interface ChatProvider {
    val providerType: ProviderType
    val displayName: String
    val isDevelopmentMock: Boolean

    suspend fun discoverModels(profile: ProviderProfile): Result<List<ModelInfo>>

    fun streamChat(
        profile: ProviderProfile,
        model: ModelInfo,
        messages: List<ChatMessage>,
        config: GenerationConfig = GenerationConfig(),
    ): Flow<ChatChunk>

    suspend fun testConnection(profile: ProviderProfile): ConnectionTestResult
}

/**
 * Explicit retrieval outcome from CredentialVault so callers safely distinguish
 * missing keys, corrupted ciphertext, and unavailable/invalidated Keystore keys.
 */
sealed interface CredentialRetrievalResult {
    data class Found(val secretChars: CharArray) : CredentialRetrievalResult
    data object Missing : CredentialRetrievalResult
    data class Corrupted(val reason: String) : CredentialRetrievalResult
    data class KeyUnavailable(val reason: String) : CredentialRetrievalResult
}

/**
 * Secure credential vault contract.
 * Production Android builds use Android Keystore-backed AES-256-GCM encryption
 * persisted in app-private noBackupFilesDir (EncryptedCredentialVault).
 */
interface CredentialVault {
    val isHardwareBacked: Boolean

    suspend fun storeKey(alias: String, secretChars: CharArray): CredentialReference
    suspend fun retrieveKey(alias: String): CredentialRetrievalResult
    suspend fun hasKey(alias: String): Boolean
    suspend fun getKeyPreview(alias: String): String?
    suspend fun deleteKey(alias: String)
    suspend fun clearAll()
}

/**
 * Isolated in-memory credential vault for tests or fallback non-Android previews.
 * Keeps secrets strictly in volatile memory and overwrites character arrays on deletion.
 */
class InMemoryDevCredentialVault : CredentialVault {
    override val isHardwareBacked: Boolean = false

    private val secrets = mutableMapOf<String, CharArray>()

    override suspend fun storeKey(alias: String, secretChars: CharArray): CredentialReference {
        secrets.remove(alias)?.fill('\u0000')
        val copy = secretChars.copyOf()
        secrets[alias] = copy
        val preview = buildMaskedKeyPreview(copy)
        return CredentialReference(
            keyAlias = alias,
            hasStoredSecret = copy.isNotEmpty(),
            maskedPreview = preview,
        )
    }

    override suspend fun retrieveKey(alias: String): CredentialRetrievalResult {
        val stored = secrets[alias] ?: return CredentialRetrievalResult.Missing
        if (stored.isEmpty()) return CredentialRetrievalResult.Missing
        return CredentialRetrievalResult.Found(stored.copyOf())
    }

    override suspend fun hasKey(alias: String): Boolean = secrets[alias]?.isNotEmpty() == true

    override suspend fun getKeyPreview(alias: String): String? =
        secrets[alias]?.let { buildMaskedKeyPreview(it) }

    override suspend fun deleteKey(alias: String) {
        secrets.remove(alias)?.fill('\u0000')
    }

    override suspend fun clearAll() {
        secrets.values.forEach { it.fill('\u0000') }
        secrets.clear()
    }
}

internal fun buildMaskedKeyPreview(chars: CharArray): String {
    if (chars.isEmpty()) return ""
    return if (chars.size <= 8) {
        "••••${chars.size} chars"
    } else {
        val prefix = chars.take(3).joinToString("")
        val suffix = chars.takeLast(4).joinToString("")
        "$prefix••••$suffix"
    }
}
