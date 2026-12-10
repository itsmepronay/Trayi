package com.onlinesimpletools

import android.content.Context
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.onlinesimpletools.trayi.ai.contracts.ChatChunk
import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.ChatProvider
import com.onlinesimpletools.trayi.ai.contracts.ConnectionTestResult
import com.onlinesimpletools.trayi.ai.contracts.GenerationConfig
import com.onlinesimpletools.trayi.ai.contracts.GenerationState
import com.onlinesimpletools.trayi.ai.contracts.InMemoryDevCredentialVault
import com.onlinesimpletools.trayi.ai.contracts.MessageRole
import com.onlinesimpletools.trayi.ai.contracts.MessageStatus
import com.onlinesimpletools.trayi.ai.contracts.ModelCapabilities
import com.onlinesimpletools.trayi.ai.contracts.ModelInfo
import com.onlinesimpletools.trayi.ai.contracts.ProviderError
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.ai.providers.mock.DevelopmentMockProvider
import com.onlinesimpletools.trayi.ai.registry.ProviderRegistry
import com.onlinesimpletools.trayi.app.TrayiApp
import com.onlinesimpletools.trayi.app.TrayiViewModel
import com.onlinesimpletools.trayi.attachments.AttachmentProcessingCoordinator
import com.onlinesimpletools.trayi.attachments.AttachmentProcessingState
import com.onlinesimpletools.trayi.attachments.AttachmentSource
import com.onlinesimpletools.trayi.attachments.AttachmentStorageManager
import com.onlinesimpletools.trayi.data.local.database.TrayiDatabase
import com.onlinesimpletools.trayi.data.local.repositories.RoomTrayiRepository
import com.onlinesimpletools.trayi.di.TrayiContainer
import com.onlinesimpletools.ui.theme.ThemePreference
import com.onlinesimpletools.ui.theme.TrayiTheme
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * Regression tests for the chat loading / request-preparation UI lifecycle:
 * verifies no duplicate "Preparing request…" indicators are rendered, clean
 * Submitting -> Streaming -> Completed transitions, cancellation cleanup,
 * provider error recovery, and attachment-processing failure safety.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatLoadingLifecycleRegressionTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var attachmentRoot: File
    private lateinit var storageManager: AttachmentStorageManager
    private lateinit var db: TrayiDatabase

    private val openRouterProfileId = "profile_openrouter_blueprint"
    private val openRouterModelId = "openrouter/free"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        attachmentRoot = File(context.noBackupFilesDir, "trayi_loading_reg_${System.nanoTime()}")
        attachmentRoot.mkdirs()
        storageManager = AttachmentStorageManager(attachmentRoot)
        db = TrayiDatabase.createInMemory(context)
    }

    @After
    fun tearDown() {
        db.close()
        attachmentRoot.deleteRecursively()
    }

    private sealed interface StreamStep {
        data class Chunk(val delta: String) : StreamStep
        data class Fail(val error: Throwable) : StreamStep
        data object Complete : StreamStep
    }

    private class ControllableOpenRouterProvider(
        private val stepsChannel: Channel<StreamStep>,
    ) : ChatProvider {
        override val providerType: ProviderType = ProviderType.OPENROUTER
        override val displayName: String = "OpenRouter"
        override val isDevelopmentMock: Boolean = false

        override suspend fun discoverModels(profile: ProviderProfile): Result<List<ModelInfo>> {
            return Result.success(
                listOf(
                    ModelInfo(
                        id = "openrouter/free",
                        displayName = "OpenRouter Free",
                        providerType = ProviderType.OPENROUTER,
                        providerProfileId = profile.id,
                        capabilities = ModelCapabilities(
                            supportsStreaming = true,
                            supportsVision = true,
                            supportsPdfInput = true,
                        ),
                    ),
                ),
            )
        }

        override fun streamChat(
            profile: ProviderProfile,
            model: ModelInfo,
            messages: List<ChatMessage>,
            config: GenerationConfig,
        ): Flow<ChatChunk> = flow {
            for (step in stepsChannel) {
                when (step) {
                    is StreamStep.Chunk -> emit(ChatChunk(deltaText = step.delta))
                    is StreamStep.Fail -> throw step.error
                    StreamStep.Complete -> {
                        emit(ChatChunk(deltaText = "", isFinal = true))
                        return@flow
                    }
                }
            }
        }

        override suspend fun testConnection(profile: ProviderProfile): ConnectionTestResult =
            ConnectionTestResult(success = true, headline = "Connected", detail = "OpenRouter test OK")
    }

    private fun createViewModelWithOpenRouter(
        stepsChannel: Channel<StreamStep>,
    ): Pair<ViewModelStore, TrayiViewModel> {
        val repo = RoomTrayiRepository(db, attachmentStorageManager = storageManager)
        val vault = InMemoryDevCredentialVault()
        runBlocking {
            repo.initialize()
            val storedRef = vault.storeKey("openrouter_key", "sk-or-v1-test-key".toCharArray())
            val openRouterProfile = ProviderProfile(
                id = openRouterProfileId,
                displayName = "OpenRouter",
                providerType = ProviderType.OPENROUTER,
                baseUrl = "https://openrouter.ai/api/v1",
                credentialRef = storedRef,
                defaultModelId = openRouterModelId,
                isEnabled = true,
                isDevelopmentMock = false,
            )
            repo.upsertProviderProfile(openRouterProfile)
            repo.replaceModelsForProfile(
                profileId = openRouterProfileId,
                models = listOf(
                    ModelInfo(
                        id = openRouterModelId,
                        displayName = "OpenRouter Free",
                        providerType = ProviderType.OPENROUTER,
                        providerProfileId = openRouterProfileId,
                        capabilities = ModelCapabilities(
                            supportsStreaming = true,
                            supportsVision = true,
                            supportsPdfInput = true,
                        ),
                    ),
                ),
            )
        }

        val coordinator = AttachmentProcessingCoordinator(
            storageManager = storageManager,
            ioDispatcher = Dispatchers.Unconfined,
        )
        val container = TrayiContainer(
            repository = repo,
            credentialVault = vault,
            providerRegistry = ProviderRegistry(
                listOf(
                    DevelopmentMockProvider(0L),
                    ControllableOpenRouterProvider(stepsChannel),
                ),
            ),
            attachmentCoordinator = coordinator,
        )
        val store = ViewModelStore()
        val viewModel = ViewModelProvider(
            store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = TrayiViewModel(container) as T
            },
        )[TrayiViewModel::class.java]
        return store to viewModel
    }

    private fun sampleCsvSource(name: String = "report.csv"): AttachmentSource = AttachmentSource(
        sourceId = "uri://$name",
        displayName = name,
        declaredMimeType = "text/csv",
        declaredSizeBytes = 28L,
        openStream = { ByteArrayInputStream("Metric,Value\nRevenue,4200\n".toByteArray()) },
    )

    @Test
    fun submittingWithAttachment_rendersSinglePreparingIndicatorTransitionsToStreamingAndClearsOnComplete() {
        val steps = Channel<StreamStep>(Channel.UNLIMITED)
        val (store, viewModel) = createViewModelWithOpenRouter(steps)

        try {
            composeTestRule.setContent {
                TrayiTheme(themePreference = ThemePreference.DARK) {
                    TrayiApp(viewModel = viewModel)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.providerProfiles.any { it.id == openRouterProfileId }
            }
            viewModel.selectModel(openRouterProfileId, openRouterModelId)
            viewModel.stageAttachmentSources(listOf(sampleCsvSource()))
            composeTestRule.waitUntil(timeoutMillis = 3_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.stagedAttachments.any { it.state == AttachmentProcessingState.READY }
            }
            viewModel.onComposerTextChanged("Summarize this file")
            composeTestRule.waitForIdle()

            // Submit the request and wait for the blank assistant placeholder to appear in the transcript
            composeTestRule.onNodeWithTag("send_message_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                ShadowLooper.idleMainLooper()
                val conv = viewModel.uiState.value.activeConversation
                viewModel.uiState.value.generationState is GenerationState.Submitting &&
                    conv?.messages?.any {
                        it.role == MessageRole.ASSISTANT &&
                            it.status == MessageStatus.STREAMING &&
                            it.content.isBlank()
                    } == true
            }
            composeTestRule.waitForIdle()

            // Exactly ONE "Preparing request…" indicator must be visible (inline in assistant row, NOT duplicated at bottom)
            composeTestRule.onAllNodesWithText("Preparing request…").assertCountEquals(1)
            composeTestRule.onNodeWithTag("assistant_preparing_indicator").assertIsDisplayed()
            composeTestRule.onNodeWithTag("generation_status_strip").assertDoesNotExist()
            composeTestRule.onNodeWithTag("stop_generation_button").assertIsDisplayed()

            // An empty metadata/keepalive chunk before actual text must NOT cause overlapping Preparing + Streaming indicators
            steps.trySend(StreamStep.Chunk(""))
            composeTestRule.waitForIdle()
            ShadowLooper.idleMainLooper()
            composeTestRule.waitForIdle()
            composeTestRule.onAllNodesWithText("Preparing request…").assertCountEquals(1)
            composeTestRule.onAllNodesWithText("Streaming response…").assertCountEquals(0)
            composeTestRule.onNodeWithTag("generation_status_strip").assertDoesNotExist()

            // First visible token transitions cleanly from Preparing -> Streaming
            steps.trySend(StreamStep.Chunk("Revenue is 4200."))
            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.generationState is GenerationState.Streaming
            }
            composeTestRule.waitForIdle()

            composeTestRule.onAllNodesWithText("Preparing request…").assertCountEquals(0)
            composeTestRule.onNodeWithTag("assistant_preparing_indicator").assertDoesNotExist()
            composeTestRule.onNodeWithTag("generation_status_strip").assertIsDisplayed()
            composeTestRule.onAllNodesWithText("Streaming response…").assertCountEquals(1)
            composeTestRule.onNodeWithText("Revenue is 4200.", substring = true).assertIsDisplayed()

            // Completion clears all loading/status indicators
            steps.trySend(StreamStep.Complete)
            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.generationState is GenerationState.Completed
            }
            composeTestRule.waitForIdle()

            composeTestRule.onAllNodesWithText("Preparing request…").assertCountEquals(0)
            composeTestRule.onAllNodesWithText("Streaming response…").assertCountEquals(0)
            composeTestRule.onNodeWithTag("assistant_preparing_indicator").assertDoesNotExist()
            composeTestRule.onNodeWithTag("generation_status_strip").assertDoesNotExist()
        } finally {
            steps.close()
            store.clear()
            ShadowLooper.idleMainLooper()
        }
    }

    @Test
    fun cancellationDuringPreparation_clearsPreparingIndicatorAndShowsStoppedStatus() {
        val steps = Channel<StreamStep>(Channel.UNLIMITED)
        val (store, viewModel) = createViewModelWithOpenRouter(steps)

        try {
            composeTestRule.setContent {
                TrayiTheme(themePreference = ThemePreference.DARK) {
                    TrayiApp(viewModel = viewModel)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.providerProfiles.any { it.id == openRouterProfileId }
            }
            viewModel.selectModel(openRouterProfileId, openRouterModelId)
            viewModel.onComposerTextChanged("Cancel while preparing")
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("send_message_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.activeConversation?.messages?.any {
                    it.role == MessageRole.ASSISTANT && it.status == MessageStatus.STREAMING
                } == true
            }
            composeTestRule.waitForIdle()
            composeTestRule.onAllNodesWithText("Preparing request…").assertCountEquals(1)

            // User taps Stop before any token arrives
            composeTestRule.onNodeWithTag("stop_generation_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.generationState is GenerationState.Cancelled &&
                    viewModel.uiState.value.activeConversation?.messages?.none {
                        it.role == MessageRole.ASSISTANT && it.status == MessageStatus.STREAMING
                    } == true
            }
            composeTestRule.waitForIdle()

            composeTestRule.onAllNodesWithText("Preparing request…").assertCountEquals(0)
            composeTestRule.onAllNodesWithText("Streaming response…").assertCountEquals(0)
            composeTestRule.onNodeWithTag("assistant_preparing_indicator").assertDoesNotExist()
            composeTestRule.onNodeWithTag("generation_status_strip").assertIsDisplayed()
            composeTestRule.onNodeWithText("Generation stopped by user").assertIsDisplayed()
            composeTestRule.onNodeWithTag("stop_generation_button").assertDoesNotExist()
            composeTestRule.onNodeWithTag("send_message_button").assertDoesNotExist()
        } finally {
            steps.close()
            store.clear()
            ShadowLooper.idleMainLooper()
        }
    }

    @Test
    fun providerFailureDuringPreparation_clearsPreparingIndicatorAndShowsActionableError() {
        val steps = Channel<StreamStep>(Channel.UNLIMITED)
        val (store, viewModel) = createViewModelWithOpenRouter(steps)

        try {
            composeTestRule.setContent {
                TrayiTheme(themePreference = ThemePreference.DARK) {
                    TrayiApp(viewModel = viewModel)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.providerProfiles.any { it.id == openRouterProfileId }
            }
            viewModel.selectModel(openRouterProfileId, openRouterModelId)
            viewModel.stageAttachmentSources(listOf(sampleCsvSource("budget.csv")))
            composeTestRule.waitUntil(timeoutMillis = 3_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.stagedAttachments.any { it.state == AttachmentProcessingState.READY }
            }
            viewModel.onComposerTextChanged("Analyze budget")
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("send_message_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.activeConversation?.messages?.any {
                    it.role == MessageRole.ASSISTANT && it.status == MessageStatus.STREAMING
                } == true
            }
            composeTestRule.waitForIdle()
            composeTestRule.onAllNodesWithText("Preparing request…").assertCountEquals(1)

            // Provider rejects the request with a rate-limit error before emitting tokens
            steps.trySend(
                StreamStep.Fail(
                    ProviderError.RateLimited(retryAfterSeconds = 15),
                ),
            )
            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.generationState is GenerationState.Failed &&
                    viewModel.uiState.value.activeConversation?.messages?.none {
                        it.role == MessageRole.ASSISTANT && it.status == MessageStatus.STREAMING
                    } == true
            }
            composeTestRule.waitForIdle()

            composeTestRule.onAllNodesWithText("Preparing request…").assertCountEquals(0)
            composeTestRule.onAllNodesWithText("Streaming response…").assertCountEquals(0)
            composeTestRule.onNodeWithTag("assistant_preparing_indicator").assertDoesNotExist()
            composeTestRule.onNodeWithTag("generation_status_strip").assertDoesNotExist()
            composeTestRule.onNodeWithTag("error_recovery_banner").assertIsDisplayed()
            composeTestRule.onNodeWithText("Wait about 15s before retrying", substring = true).assertIsDisplayed()
        } finally {
            steps.close()
            store.clear()
            ShadowLooper.idleMainLooper()
        }
    }

    @Test
    fun attachmentProcessingFailure_doesNotLeaveChatStuckInPreparation() {
        val steps = Channel<StreamStep>(Channel.UNLIMITED)
        val (store, viewModel) = createViewModelWithOpenRouter(steps)

        try {
            composeTestRule.setContent {
                TrayiTheme(themePreference = ThemePreference.DARK) {
                    TrayiApp(viewModel = viewModel)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.providerProfiles.any { it.id == openRouterProfileId }
            }
            viewModel.selectModel(openRouterProfileId, openRouterModelId)

            val unreadableSource = AttachmentSource(
                sourceId = "uri://broken.pdf",
                displayName = "broken.pdf",
                declaredMimeType = "application/pdf",
                declaredSizeBytes = 1024L,
                openStream = { throw IOException("Document provider closed stream unexpectedly") },
            )
            viewModel.stageAttachmentSources(listOf(unreadableSource))
            composeTestRule.waitUntil(timeoutMillis = 3_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.stagedAttachments.any {
                    it.fileName == "broken.pdf" && it.state == AttachmentProcessingState.FAILED
                }
            }

            // Even if sendMessage() is invoked programmatically while a failed attachment is staged,
            // it must block cleanly with an attachment notice and NEVER enter Submitting.
            viewModel.onComposerTextChanged("Read broken file")
            viewModel.sendMessage()
            composeTestRule.waitForIdle()
            ShadowLooper.idleMainLooper()
            composeTestRule.waitForIdle()

            assertEquals(GenerationState.Idle, viewModel.uiState.value.generationState)
            assertTrue(!viewModel.uiState.value.attachmentNotice.isNullOrBlank())
            composeTestRule.onAllNodesWithText("Preparing request…").assertCountEquals(0)
            composeTestRule.onNodeWithTag("assistant_preparing_indicator").assertDoesNotExist()
            composeTestRule.onNodeWithTag("generation_status_strip").assertDoesNotExist()
        } finally {
            steps.close()
            store.clear()
            ShadowLooper.idleMainLooper()
        }
    }
}
