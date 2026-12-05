package com.example

import com.example.trayi.ai.contracts.ChatChunk
import com.example.trayi.ai.contracts.ChatMessage
import com.example.trayi.ai.contracts.ChatProvider
import com.example.trayi.ai.contracts.ConnectionTestResult
import com.example.trayi.ai.contracts.GenerationConfig
import com.example.trayi.ai.contracts.GenerationState
import com.example.trayi.ai.contracts.InMemoryDevCredentialVault
import com.example.trayi.ai.contracts.MessageRole
import com.example.trayi.ai.contracts.MessageStatus
import com.example.trayi.ai.contracts.ModelInfo
import com.example.trayi.ai.contracts.ProviderError
import com.example.trayi.ai.contracts.ProviderProfile
import com.example.trayi.ai.contracts.ProviderType
import com.example.trayi.ai.contracts.TokenUsage
import com.example.trayi.ai.providers.mock.DevelopmentMockProvider
import com.example.trayi.ai.registry.ProviderRegistry
import com.example.trayi.app.TrayiViewModel
import com.example.trayi.core.security.EndpointValidator
import com.example.trayi.di.TrayiContainer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Application integration tests verifying provider selection, connection testing,
 * streaming state transitions, stop-generation, partial failed-response preservation,
 * non-duplicating manual retries, and zero secret leakage.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TrayiIntegrationTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class ControllableLiveAdapter(
        private val onStream: (List<ChatMessage>) -> Flow<ChatChunk>,
    ) : ChatProvider {
        override val providerType: ProviderType = ProviderType.OPENAI_COMPATIBLE
        override val displayName: String = "OpenAI-Compatible"
        override val isDevelopmentMock: Boolean = false

        override suspend fun discoverModels(profile: ProviderProfile): Result<List<ModelInfo>> =
            Result.success(
                listOf(
                    ModelInfo(
                        id = profile.defaultModelId.ifBlank { "gpt-4o-mini" },
                        providerProfileId = profile.id,
                        providerType = ProviderType.OPENAI_COMPATIBLE,
                        displayName = profile.defaultModelId.ifBlank { "gpt-4o-mini" },
                    ),
                ),
            )

        override fun streamChat(
            profile: ProviderProfile,
            model: ModelInfo,
            messages: List<ChatMessage>,
            config: GenerationConfig,
        ): Flow<ChatChunk> = onStream(messages)

        override suspend fun testConnection(profile: ProviderProfile): ConnectionTestResult =
            ConnectionTestResult(
                success = true,
                headline = "Connected",
                detail = "Live gateway reachable",
                latencyMs = 42L,
                isSimulated = false,
            )
    }

    @Test
    fun providerSelection_connectionTest_andCompletedStreamingPersistence() = runTest {
        val adapter = ControllableLiveAdapter {
            flow {
                emit(ChatChunk("Hello "))
                delay(50)
                emit(ChatChunk("world!"))
                emit(
                    ChatChunk(
                        deltaText = "",
                        isFinal = true,
                        finishReason = "stop",
                        usage = TokenUsage(5, 2, 7, isEstimated = false),
                    ),
                )
            }
        }
        val container = TrayiContainer(
            credentialVault = InMemoryDevCredentialVault(),
            providerRegistry = ProviderRegistry(listOf(DevelopmentMockProvider(0L), adapter)),
        )
        val viewModel = TrayiViewModel(container)
        advanceUntilIdle()

        // Configure and select the OpenAI-Compatible profile
        val formError = viewModel.saveProviderProfile(
            existingId = "profile_openai_compatible_default",
            displayName = "My Gateway",
            providerType = ProviderType.OPENAI_COMPATIBLE,
            baseUrl = "https://api.example.com/v1",
            defaultModelId = "my-live-model",
            rawApiKey = "sk-fake-secret-integration-9876",
            requiresApiKey = true,
            customHeadersText = "X-Trace: enabled",
        )
        assertEquals(null, formError)
        advanceUntilIdle()

        viewModel.testProviderConnection("profile_openai_compatible_default")
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.connectionTestResults["profile_openai_compatible_default"]?.success == true)

        viewModel.startNewConversation()
        viewModel.selectModel("profile_openai_compatible_default", "my-live-model")
        viewModel.onComposerTextChanged("Test live streaming")
        viewModel.sendMessage()

        advanceUntilIdle()

        val activeConv = viewModel.uiState.value.activeConversation!!
        val assistantMsg = activeConv.messages.last()
        assertEquals(MessageRole.ASSISTANT, assistantMsg.role)
        assertEquals(MessageStatus.COMPLETED, assistantMsg.status)
        assertEquals("Hello world!", assistantMsg.content)
        assertFalse(assistantMsg.isMockResponse)
        assertTrue(viewModel.uiState.value.generationState is GenerationState.Completed)

        // Verify export never includes stored API key
        var exportJson = ""
        viewModel.exportConversationsSecretFreeJson { exportJson = it }
        advanceUntilIdle()
        assertTrue(exportJson.isNotBlank())
        assertFalse(exportJson.contains("sk-fake-secret-integration-9876"))
    }

    @Test
    fun stopGeneration_cancelsStreamAndMarksPartialAsCancelledNotCompleted() = runTest {
        val adapter = ControllableLiveAdapter {
            flow {
                emit(ChatChunk("First part "))
                delay(200)
                emit(ChatChunk("second part never emitted"))
                emit(ChatChunk("", isFinal = true))
            }
        }
        val container = TrayiContainer(
            credentialVault = InMemoryDevCredentialVault(),
            providerRegistry = ProviderRegistry(listOf(DevelopmentMockProvider(0L), adapter)),
        )
        val viewModel = TrayiViewModel(container)
        advanceUntilIdle()

        viewModel.startNewConversation()
        advanceUntilIdle()
        viewModel.selectModel("profile_openai_compatible_default", "gpt-4o-mini")
        viewModel.onComposerTextChanged("Stream then stop")
        viewModel.sendMessage()

        advanceTimeBy(50)
        // Duplicate send attempt while streaming must be ignored
        viewModel.sendMessage(overridePrompt = "Duplicate tap")

        viewModel.stopGeneration()
        advanceUntilIdle()

        val state = viewModel.uiState.value
        assertTrue(state.generationState is GenerationState.Cancelled)

        val messages = state.activeConversation!!.messages
        assertEquals(2, messages.size)
        assertEquals(MessageRole.USER, messages[0].role)
        assertEquals(MessageRole.ASSISTANT, messages[1].role)
        assertEquals(MessageStatus.CANCELLED, messages[1].status)
        assertEquals("First part ", messages[1].content)
    }

    @Test
    fun rapidConversationSwitchDuringStreaming_cancelsOriginalWithoutLeakingIntoTarget() = runTest {
        val adapter = ControllableLiveAdapter {
            flow {
                emit(ChatChunk("Original stream partial"))
                delay(300)
                emit(ChatChunk(" should never arrive"))
                emit(ChatChunk("", isFinal = true))
            }
        }
        val container = TrayiContainer(
            credentialVault = InMemoryDevCredentialVault(),
            providerRegistry = ProviderRegistry(listOf(DevelopmentMockProvider(0L), adapter)),
        )
        val viewModel = TrayiViewModel(container)
        advanceUntilIdle()

        val initialConversationId = viewModel.uiState.value.activeConversationId!!
        viewModel.startNewConversation()
        advanceUntilIdle()
        val streamingConversationId = viewModel.uiState.value.activeConversationId!!
        assertTrue(streamingConversationId != initialConversationId)

        viewModel.selectModel("profile_openai_compatible_default", "gpt-4o-mini")
        viewModel.onComposerTextChanged("Start streaming then switch")
        viewModel.sendMessage()

        advanceTimeBy(50)
        // Rapidly switch back to the initial conversation while streaming
        viewModel.selectConversation(initialConversationId)
        advanceUntilIdle()

        assertEquals(initialConversationId, viewModel.uiState.value.activeConversationId)
        assertTrue(viewModel.uiState.value.generationState is GenerationState.Idle)

        // Original streaming conversation kept partial text marked CANCELLED
        val originalConv = container.repository.getConversationOnce(streamingConversationId)!!
        assertEquals(2, originalConv.messages.size)
        assertEquals(MessageStatus.CANCELLED, originalConv.messages[1].status)
        assertEquals("Original stream partial", originalConv.messages[1].content)
    }

    @Test
    fun failedMidStream_preservesPartialAsIncompleteAndRetryDoesNotDuplicateMessages() = runTest {
        var attempt = 0
        val adapter = ControllableLiveAdapter {
            attempt++
            if (attempt == 1) {
                flow {
                    emit(ChatChunk("Partial before drop..."))
                    delay(30)
                    throw ProviderError.NetworkFailure("Connection dropped mid-stream")
                }
            } else {
                flow {
                    emit(ChatChunk("Full recovered response"))
                    emit(ChatChunk("", isFinal = true))
                }
            }
        }
        val container = TrayiContainer(
            credentialVault = InMemoryDevCredentialVault(),
            providerRegistry = ProviderRegistry(listOf(DevelopmentMockProvider(0L), adapter)),
        )
        val viewModel = TrayiViewModel(container)
        advanceUntilIdle()

        viewModel.startNewConversation()
        advanceUntilIdle()
        viewModel.selectModel("profile_openai_compatible_default", "gpt-4o-mini")
        viewModel.onComposerTextChanged("Resilient prompt")
        viewModel.sendMessage()
        advanceUntilIdle()

        // Must preserve partial output marked FAILED (never COMPLETED) and NOT auto-retry
        assertEquals(1, attempt)
        val failedState = viewModel.uiState.value.generationState as GenerationState.Failed
        assertTrue(failedState.retryablePrompt != null)

        val msgsAfterFail = viewModel.uiState.value.activeConversation!!.messages
        assertEquals(2, msgsAfterFail.size)
        assertEquals(MessageStatus.FAILED, msgsAfterFail[1].status)
        assertEquals("Partial before drop...", msgsAfterFail[1].content)

        // Manual retry replaces the failed partial without duplicating user or assistant messages
        viewModel.retryLastFailedGeneration()
        advanceUntilIdle()

        assertEquals(2, attempt)
        val msgsAfterRetry = viewModel.uiState.value.activeConversation!!.messages
        assertEquals(2, msgsAfterRetry.size)
        assertEquals("Resilient prompt", msgsAfterRetry[0].content)
        assertEquals(MessageStatus.COMPLETED, msgsAfterRetry[1].status)
        assertEquals("Full recovered response", msgsAfterRetry[1].content)
    }

    @Test
    fun deleteProviderProfile_deletesUniqueVaultKeyAndPreservesSharedKeyAlias() = runTest {
        val vault = InMemoryDevCredentialVault()
        val container = TrayiContainer(
            credentialVault = vault,
            providerRegistry = ProviderRegistry(listOf(DevelopmentMockProvider(0L))),
        )
        val viewModel = TrayiViewModel(container)
        advanceUntilIdle()

        // Save a custom profile with its own unique key
        val err = viewModel.saveProviderProfile(
            existingId = "profile_custom_unique",
            displayName = "Unique Gateway",
            providerType = ProviderType.OPENAI_COMPATIBLE,
            baseUrl = "https://api.example.com/v1",
            defaultModelId = "gpt-4o-mini",
            rawApiKey = "sk-unique-key-1234567890",
        )
        assertEquals(null, err)
        advanceUntilIdle()
        assertTrue(vault.hasKey("vault_key_profile_custom_unique"))

        // Deleting it removes both profile and unshared vault credential
        viewModel.deleteProviderProfile("profile_custom_unique")
        advanceUntilIdle()
        assertFalse(vault.hasKey("vault_key_profile_custom_unique"))
        assertTrue(viewModel.uiState.value.providerProfiles.none { it.id == "profile_custom_unique" })

        // Now create two profiles sharing one credential alias
        val sharedRef = vault.storeKey("vault_key_shared_team", "sk-shared-key-1234567890".toCharArray())
        val baseProfile = ProviderProfile(
            id = "profile_shared_a",
            displayName = "Shared A",
            providerType = ProviderType.OPENAI_COMPATIBLE,
            baseUrl = "https://api.example.com/v1",
            credentialRef = sharedRef,
            defaultModelId = "gpt-4o-mini",
        )
        container.repository.upsertProviderProfile(baseProfile)
        container.repository.upsertProviderProfile(
            baseProfile.copy(id = "profile_shared_b", displayName = "Shared B"),
        )
        advanceUntilIdle()

        // Deleting Shared A must keep vault_key_shared_team because Shared B still references it
        viewModel.deleteProviderProfile("profile_shared_a")
        advanceUntilIdle()
        assertTrue(vault.hasKey("vault_key_shared_team"))

        // Deleting Shared B (the last owner) removes the vault credential
        viewModel.deleteProviderProfile("profile_shared_b")
        advanceUntilIdle()
        assertFalse(vault.hasKey("vault_key_shared_team"))
    }

    @Test
    fun protectedHeadersAreRejectedByCustomHeaderValidation() {
        val authOverride = EndpointValidator.parseCustomHeadersText("Authorization: Bearer sk-override-1234567890")
        assertTrue(authOverride.isFailure)

        val contentTypeOverride = EndpointValidator.parseCustomHeadersText("Content-Type: text/plain")
        assertTrue(contentTypeOverride.isFailure)

        val secretHeader = EndpointValidator.parseCustomHeadersText("X-Api-Key: secret-val")
        assertTrue(secretHeader.isFailure)

        val validCustom = EndpointValidator.parseCustomHeadersText("X-Org-Id: team-alpha")
        assertTrue(validCustom.isSuccess)
        assertEquals("team-alpha", validCustom.getOrThrow()["X-Org-Id"])
    }

    @Test
    fun geminiEndToEnd_configureTestConnectionDiscoverModelsStreamAndExportSecretFree() = runTest {
        val fakeGeminiKey = "AIzaSyFakeIntegrationKey1234567890abcdef"
        val mockHttpClient = okhttp3.OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                assertEquals(fakeGeminiKey, req.header("x-goog-api-key"))
                val body = when {
                    req.url.encodedPath.endsWith("/models") -> """
                        {
                          "models": [
                            {"name":"models/gemini-2.5-flash","displayName":"Gemini 2.5 Flash","supportedGenerationMethods":["generateContent"]},
                            {"name":"models/gemini-2.5-pro","displayName":"Gemini 2.5 Pro","supportedGenerationMethods":["generateContent"]}
                          ]
                        }
                    """.trimIndent()
                    else -> """
                        data: {"candidates":[{"content":{"role":"model","parts":[{"text":"Gemini "}]}}]}

                        data: {"candidates":[{"content":{"role":"model","parts":[{"text":"live chat!"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":6,"candidatesTokenCount":3,"totalTokenCount":9}}

                    """.trimIndent() + "\n"
                }
                val contentType = if (req.url.encodedPath.endsWith("/models")) {
                    "application/json"
                } else {
                    "text/event-stream; charset=utf-8"
                }
                okhttp3.Response.Builder()
                    .request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", contentType)
                    .body(body.toResponseBody(contentType.toMediaType()))
                    .build()
            }
            .build()

        val vault = InMemoryDevCredentialVault()
        val container = TrayiContainer(
            credentialVault = vault,
            httpClient = mockHttpClient,
            providerRegistry = ProviderRegistry(
                listOf(
                    DevelopmentMockProvider(0L),
                    com.example.trayi.ai.providers.gemini.GeminiProvider(vault, mockHttpClient, testDispatcher),
                ),
            ),
        )
        val viewModel = TrayiViewModel(container)
        advanceUntilIdle()

        val formErr = viewModel.saveProviderProfile(
            existingId = "profile_gemini_blueprint",
            displayName = "Google Gemini",
            providerType = ProviderType.GEMINI,
            baseUrl = com.example.trayi.ai.providers.gemini.GeminiProvider.DEFAULT_BASE_URL,
            defaultModelId = "gemini-2.5-flash",
            rawApiKey = fakeGeminiKey,
            requiresApiKey = true,
            customHeadersText = "",
        )
        assertEquals(null, formErr)
        advanceUntilIdle()

        viewModel.testProviderConnection("profile_gemini_blueprint")
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.connectionTestResults["profile_gemini_blueprint"]?.success == true)
        assertTrue(viewModel.uiState.value.availableModels.any { it.id == "gemini-2.5-pro" })

        viewModel.startNewConversation()
        advanceUntilIdle()
        viewModel.selectModel("profile_gemini_blueprint", "gemini-2.5-pro")
        viewModel.onComposerTextChanged("Hello native Gemini")
        viewModel.sendMessage()
        advanceUntilIdle()

        val conv = viewModel.uiState.value.activeConversation!!
        assertEquals(2, conv.messages.size)
        assertEquals(MessageStatus.COMPLETED, conv.messages[1].status)
        assertEquals("Gemini live chat!", conv.messages[1].content)
        assertFalse(conv.messages[1].isMockResponse)
        assertEquals(9, conv.messages[1].usage?.totalTokens)

        var exported = ""
        viewModel.exportConversationsSecretFreeJson { exported = it }
        advanceUntilIdle()
        assertFalse(exported.contains(fakeGeminiKey))
    }
}
