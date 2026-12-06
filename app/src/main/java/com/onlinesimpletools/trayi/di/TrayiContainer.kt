package com.onlinesimpletools.trayi.di

import android.content.Context
import com.onlinesimpletools.trayi.ai.contracts.CredentialVault
import com.onlinesimpletools.trayi.ai.contracts.InMemoryDevCredentialVault
import com.onlinesimpletools.trayi.ai.providers.anthropic.AnthropicClaudeProvider
import com.onlinesimpletools.trayi.ai.providers.gemini.GeminiProvider
import com.onlinesimpletools.trayi.ai.providers.mock.DevelopmentMockProvider
import com.onlinesimpletools.trayi.ai.providers.ollama.OllamaProvider
import com.onlinesimpletools.trayi.ai.providers.openai.OpenAiProvider
import com.onlinesimpletools.trayi.ai.providers.openai_compatible.OpenAiCompatibleProvider
import com.onlinesimpletools.trayi.ai.providers.openrouter.OpenRouterProvider
import com.onlinesimpletools.trayi.ai.registry.ProviderRegistry
import com.onlinesimpletools.trayi.attachments.AttachmentProcessingCoordinator
import com.onlinesimpletools.trayi.attachments.AttachmentStorageManager
import com.onlinesimpletools.trayi.core.features.DeveloperModePreferences
import com.onlinesimpletools.trayi.core.features.InMemoryDeveloperModePreferences
import com.onlinesimpletools.trayi.core.features.SharedPreferencesDeveloperModePreferences
import com.onlinesimpletools.trayi.core.security.AndroidKeystoreAesGcmCipher
import com.onlinesimpletools.trayi.core.security.EncryptedCredentialVault
import com.onlinesimpletools.trayi.core.security.FileVaultBackingStore
import com.onlinesimpletools.trayi.data.local.database.TrayiDatabase
import com.onlinesimpletools.trayi.data.local.repositories.RoomTrayiRepository
import com.onlinesimpletools.trayi.data.repository.InMemoryTrayiRepository
import com.onlinesimpletools.trayi.data.repository.TrayiRepository
import okhttp3.OkHttpClient
import java.io.File

/**
 * Simple manual constructor-injection container for Trayi.
 * Keeps UI, orchestration, provider adapters, Room SQLite persistence, attachments, and Keystore vault decoupled.
 */
class TrayiContainer(
    val credentialVault: CredentialVault = InMemoryDevCredentialVault(),
    httpClient: OkHttpClient = OpenAiCompatibleProvider.createDefaultHttpClient(),
    val developerModePreferences: DeveloperModePreferences = InMemoryDeveloperModePreferences(initialEnabled = false),
    val providerRegistry: ProviderRegistry = ProviderRegistry(
        adapters = listOf(
            DevelopmentMockProvider(
                isErrorTriggersEnabled = { developerModePreferences.isDeveloperModeEnabled.value },
            ),
            OpenAiProvider(
                credentialVault = credentialVault,
                httpClient = httpClient,
            ),
            OpenAiCompatibleProvider(
                credentialVault = credentialVault,
                httpClient = httpClient,
            ),
            GeminiProvider(
                credentialVault = credentialVault,
                httpClient = httpClient,
            ),
            AnthropicClaudeProvider(
                credentialVault = credentialVault,
                httpClient = httpClient,
            ),
            OpenRouterProvider(
                credentialVault = credentialVault,
                httpClient = httpClient,
            ),
            OllamaProvider(
                credentialVault = credentialVault,
                httpClient = httpClient,
            ),
        ),
    ),
    val repository: TrayiRepository = InMemoryTrayiRepository(),
    val attachmentCoordinator: AttachmentProcessingCoordinator = AttachmentProcessingCoordinator(
        storageManager = AttachmentStorageManager(
            File(System.getProperty("java.io.tmpdir"), "trayi_attachments_ephemeral"),
        ),
    ),
) {
    companion object {
        /**
         * Creates the production Android container using:
         * - EncryptedCredentialVault (Android Keystore AES-256-GCM in `noBackupFilesDir`)
         * - AttachmentProcessingCoordinator (`noBackupFilesDir/trayi_attachments`, excluded from cloud backup)
         * - RoomTrayiRepository (local SQLite `trayi_local.db` for non-secret data)
         * - SharedPreferencesDeveloperModePreferences (default OFF, persists without DB migration)
         */
        fun forAndroid(appContext: Context): TrayiContainer {
            val vaultFile = File(appContext.noBackupFilesDir, FileVaultBackingStore.DEFAULT_FILENAME)
            val encryptedVault = EncryptedCredentialVault(
                cipher = AndroidKeystoreAesGcmCipher(),
                backingStore = FileVaultBackingStore(vaultFile),
            )
            val coordinator = AttachmentProcessingCoordinator.forAndroid(appContext)
            val database = TrayiDatabase.create(appContext)
            val roomRepository = RoomTrayiRepository(
                database = database,
                attachmentStorageManager = coordinator.storageManager,
            )
            val devPrefs = SharedPreferencesDeveloperModePreferences(appContext)
            return TrayiContainer(
                credentialVault = encryptedVault,
                developerModePreferences = devPrefs,
                repository = roomRepository,
                attachmentCoordinator = coordinator,
            )
        }
    }
}
