package com.onlinesimpletools

import com.onlinesimpletools.trayi.ai.contracts.ChatChunk
import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.ChatProvider
import com.onlinesimpletools.trayi.ai.contracts.ConnectionTestResult
import com.onlinesimpletools.trayi.ai.contracts.GenerationConfig
import com.onlinesimpletools.trayi.ai.contracts.GenerationState
import com.onlinesimpletools.trayi.ai.contracts.InMemoryDevCredentialVault
import com.onlinesimpletools.trayi.ai.contracts.MessageRole
import com.onlinesimpletools.trayi.ai.contracts.MessageStatus
import com.onlinesimpletools.trayi.ai.contracts.ModelInfo
import com.onlinesimpletools.trayi.ai.contracts.ProviderError
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.ai.contracts.TokenUsage
import com.onlinesimpletools.trayi.ai.providers.mock.DevelopmentMockProvider
import com.onlinesimpletools.trayi.ai.registry.ProviderRegistry
import com.onlinesimpletools.trayi.app.TrayiViewModel
import com.onlinesimpletools.trayi.core.security.EndpointValidator
import com.onlinesimpletools.trayi.di.TrayiContainer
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
                    com.onlinesimpletools.trayi.ai.providers.gemini.GeminiProvider(vault, mockHttpClient, testDispatcher),
                ),
            ),
        )
        val viewModel = TrayiViewModel(container)
        advanceUntilIdle()

        val formErr = viewModel.saveProviderProfile(
            existingId = "profile_gemini_blueprint",
            displayName = "Google Gemini",
            providerType = ProviderType.GEMINI,
            baseUrl = com.onlinesimpletools.trayi.ai.providers.gemini.GeminiProvider.DEFAULT_BASE_URL,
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

    @Test
    fun claudeEndToEnd_configureTestDiscoverPreserveCacheOnRefreshFailureStreamAndExportSecretFree() = runTest {
        val fakeClaudeKey = "sk-ant-api03-FakeIntegrationKey9876543210abcdef"
        var failModelsRefresh = false
        val mockHttpClient = okhttp3.OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                assertEquals(fakeClaudeKey, req.header("x-api-key"))
                assertEquals(null, req.header("Authorization"))
                assertEquals(
                    com.onlinesimpletools.trayi.ai.providers.anthropic.AnthropicClaudeProvider.ANTHROPIC_API_VERSION,
                    req.header("anthropic-version"),
                )

                if (req.url.encodedPath.endsWith("/v1/models")) {
                    if (failModelsRefresh) {
                        val errBody = """{"type":"error","error":{"type":"overloaded_error","message":"Overloaded with $fakeClaudeKey"}}"""
                        return@addInterceptor okhttp3.Response.Builder()
                            .request(req)
                            .protocol(okhttp3.Protocol.HTTP_1_1)
                            .code(529)
                            .message("Overloaded")
                            .header("Content-Type", "application/json")
                            .body(errBody.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    val modelsBody = """
                        {
                          "data": [
                            {"id": "claude-opus-4-20250514", "type": "model", "display_name": "Claude Opus 4"},
                            {"id": "claude-sonnet-4-20250514", "type": "model", "display_name": "Claude Sonnet 4"}
                          ],
                          "has_more": false
                        }
                    """.trimIndent()
                    return@addInterceptor okhttp3.Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", "application/json")
                        .body(modelsBody.toResponseBody("application/json".toMediaType()))
                        .build()
                }

                val sseBody = buildString {
                    append("event: message_start\n")
                    append("data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":14,\"output_tokens\":1}}}\n\n")
                    append("event: content_block_start\n")
                    append("data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n")
                    append("event: content_block_delta\n")
                    append("data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Claude \"}}\n\n")
                    append("event: content_block_delta\n")
                    append("data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"live chat!\"}}\n\n")
                    append("event: content_block_stop\n")
                    append("data: {\"type\":\"content_block_stop\",\"index\":0}\n\n")
                    append("event: message_delta\n")
                    append("data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":4}}\n\n")
                    append("event: message_stop\n")
                    append("data: {\"type\":\"message_stop\"}\n\n")
                }
                okhttp3.Response.Builder()
                    .request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "text/event-stream; charset=utf-8")
                    .body(sseBody.toResponseBody("text/event-stream; charset=utf-8".toMediaType()))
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
                    com.onlinesimpletools.trayi.ai.providers.anthropic.AnthropicClaudeProvider(vault, mockHttpClient, testDispatcher),
                ),
            ),
        )
        val viewModel = TrayiViewModel(container)
        advanceUntilIdle()

        val formErr = viewModel.saveProviderProfile(
            existingId = "profile_anthropic_blueprint",
            displayName = "Anthropic Claude",
            providerType = ProviderType.ANTHROPIC,
            baseUrl = com.onlinesimpletools.trayi.ai.providers.anthropic.AnthropicClaudeProvider.DEFAULT_BASE_URL,
            defaultModelId = "claude-sonnet-4-20250514",
            rawApiKey = fakeClaudeKey,
            requiresApiKey = true,
            customHeadersText = "",
        )
        assertEquals(null, formErr)
        advanceUntilIdle()

        viewModel.testProviderConnection("profile_anthropic_blueprint")
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.connectionTestResults["profile_anthropic_blueprint"]?.success == true)
        assertTrue(viewModel.uiState.value.availableModels.any { it.id == "claude-opus-4-20250514" })

        // Simulate transient Anthropic overload during manual Refresh Models -> cached models must be preserved
        failModelsRefresh = true
        viewModel.refreshProviderModels("profile_anthropic_blueprint")
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.availableModels.any { it.id == "claude-opus-4-20250514" })
        val snackbar = viewModel.uiState.value.snackbarMessage.orEmpty()
        assertTrue(snackbar.contains("cached", ignoreCase = true) || snackbar.contains("529") || snackbar.contains("refresh", ignoreCase = true))
        assertFalse(snackbar.contains(fakeClaudeKey))

        // Live streaming chat on selected Claude model
        viewModel.startNewConversation()
        advanceUntilIdle()
        viewModel.selectModel("profile_anthropic_blueprint", "claude-opus-4-20250514")
        viewModel.onComposerTextChanged("Hello native Claude")
        viewModel.sendMessage()
        advanceUntilIdle()

        val conv = viewModel.uiState.value.activeConversation!!
        assertEquals(2, conv.messages.size)
        assertEquals(MessageStatus.COMPLETED, conv.messages[1].status)
        assertEquals("Claude live chat!", conv.messages[1].content)
        assertFalse(conv.messages[1].isMockResponse)
        assertEquals(18, conv.messages[1].usage?.totalTokens)

        var exported = ""
        viewModel.exportConversationsSecretFreeJson { exported = it }
        advanceUntilIdle()
        assertFalse(exported.contains(fakeClaudeKey))
    }

    @Test
    fun openRouterEndToEnd_configureTestDiscoverPreserveCacheStreamAndExportSecretFree() = runTest {
        val fakeOpenRouterKey = "sk-or-v1-FakeIntegrationKey1234567890abcdef123456"
        var failModelsRefresh = false
        val mockHttpClient = okhttp3.OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                assertEquals("Bearer $fakeOpenRouterKey", req.header("Authorization"))
                assertEquals("Trayi", req.header("X-OpenRouter-Title"))
                assertEquals("https://my-client.example.org", req.header("HTTP-Referer"))

                when {
                    req.url.encodedPath.endsWith("/auth/key") -> {
                        val authBody = """{"data":{"label":"sk-or-v1-test...","is_free_tier":false}}"""
                        okhttp3.Response.Builder()
                            .request(req)
                            .protocol(okhttp3.Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("Content-Type", "application/json")
                            .body(authBody.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    req.url.encodedPath.endsWith("/models") -> {
                        if (failModelsRefresh) {
                            val errBody = """{"error":{"code":503,"message":"No upstream provider available for $fakeOpenRouterKey"}}"""
                            okhttp3.Response.Builder()
                                .request(req)
                                .protocol(okhttp3.Protocol.HTTP_1_1)
                                .code(503)
                                .message("Service Unavailable")
                                .header("Content-Type", "application/json")
                                .body(errBody.toResponseBody("application/json".toMediaType()))
                                .build()
                        } else {
                            val modelsBody = """
                                {
                                  "data": [
                                    {
                                      "id": "anthropic/claude-3.5-sonnet",
                                      "name": "Anthropic: Claude 3.5 Sonnet",
                                      "context_length": 200000,
                                      "architecture": {"input_modalities": ["text", "image"]},
                                      "pricing": {"prompt": "0.000003", "completion": "0.000015"},
                                      "supported_parameters": ["tools", "temperature"]
                                    },
                                    {
                                      "id": "openai/gpt-4o-mini",
                                      "name": "OpenAI: GPT-4o Mini",
                                      "context_length": 128000,
                                      "architecture": {"input_modalities": ["text"]},
                                      "pricing": {"prompt": "0.00000015", "completion": "0.0000006"},
                                      "supported_parameters": ["temperature"]
                                    }
                                  ]
                                }
                            """.trimIndent()
                            okhttp3.Response.Builder()
                                .request(req)
                                .protocol(okhttp3.Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .header("Content-Type", "application/json")
                                .body(modelsBody.toResponseBody("application/json".toMediaType()))
                                .build()
                        }
                    }
                    else -> {
                        val sseBody = buildString {
                            append(": OPENROUTER PROCESSING\n\n")
                            append("data: {\"choices\":[{\"delta\":{\"content\":\"OpenRouter \"}}]}\n\n")
                            append("data: {\"choices\":[{\"delta\":{\"content\":\"routed chat!\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5,\"total_tokens\":15}}\n\n")
                            append("data: [DONE]\n\n")
                        }
                        okhttp3.Response.Builder()
                            .request(req)
                            .protocol(okhttp3.Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("Content-Type", "text/event-stream; charset=utf-8")
                            .body(sseBody.toResponseBody("text/event-stream; charset=utf-8".toMediaType()))
                            .build()
                    }
                }
            }
            .build()

        val vault = InMemoryDevCredentialVault()
        val container = TrayiContainer(
            credentialVault = vault,
            httpClient = mockHttpClient,
            providerRegistry = ProviderRegistry(
                listOf(
                    DevelopmentMockProvider(0L),
                    com.onlinesimpletools.trayi.ai.providers.openrouter.OpenRouterProvider(vault, mockHttpClient, testDispatcher),
                ),
            ),
        )
        val viewModel = TrayiViewModel(container)
        advanceUntilIdle()

        val formErr = viewModel.saveProviderProfile(
            existingId = "profile_openrouter_blueprint",
            displayName = "OpenRouter",
            providerType = ProviderType.OPENROUTER,
            baseUrl = com.onlinesimpletools.trayi.ai.providers.openrouter.OpenRouterProvider.DEFAULT_BASE_URL,
            defaultModelId = "openrouter/auto",
            rawApiKey = fakeOpenRouterKey,
            requiresApiKey = true,
            customHeadersText = "HTTP-Referer: https://my-client.example.org",
        )
        assertEquals(null, formErr)
        advanceUntilIdle()

        // 1. Test connection succeeds and discovers models
        viewModel.testProviderConnection("profile_openrouter_blueprint")
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.connectionTestResults["profile_openrouter_blueprint"]?.success == true)
        assertTrue(viewModel.uiState.value.availableModels.any { it.id == "anthropic/claude-3.5-sonnet" })

        // 2. Transient model refresh failure preserves previously cached models & never leaks secret
        failModelsRefresh = true
        viewModel.refreshProviderModels("profile_openrouter_blueprint")
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.availableModels.any { it.id == "anthropic/claude-3.5-sonnet" })
        val snackbar = viewModel.uiState.value.snackbarMessage.orEmpty()
        assertTrue(snackbar.contains("cached", ignoreCase = true))
        assertFalse(snackbar.contains(fakeOpenRouterKey))

        // 3. Test connection while /models fails still succeeds on /auth/key, reports skipped refresh, and preserves cache
        viewModel.testProviderConnection("profile_openrouter_blueprint")
        advanceUntilIdle()
        val partialResult = viewModel.uiState.value.connectionTestResults["profile_openrouter_blueprint"]!!
        assertTrue(partialResult.success)
        assertTrue(partialResult.detail.contains("Model refresh skipped", ignoreCase = true))
        assertFalse(partialResult.detail.contains(fakeOpenRouterKey))
        assertTrue(viewModel.uiState.value.availableModels.any { it.id == "anthropic/claude-3.5-sonnet" })

        // 4. Live streaming chat on selected OpenRouter model
        viewModel.startNewConversation()
        advanceUntilIdle()
        viewModel.selectModel("profile_openrouter_blueprint", "anthropic/claude-3.5-sonnet")
        viewModel.onComposerTextChanged("Hello OpenRouter")
        viewModel.sendMessage()
        advanceUntilIdle()

        val conv = viewModel.uiState.value.activeConversation!!
        assertEquals(2, conv.messages.size)
        assertEquals(MessageStatus.COMPLETED, conv.messages[1].status)
        assertEquals("OpenRouter routed chat!", conv.messages[1].content)
        assertFalse(conv.messages[1].isMockResponse)
        assertEquals(15, conv.messages[1].usage?.totalTokens)

        // 5. Secret-free export never contains OpenRouter API key
        var exported = ""
        viewModel.exportConversationsSecretFreeJson { exported = it }
        advanceUntilIdle()
        assertFalse(exported.contains(fakeOpenRouterKey))
    }

    @Test
    fun ollamaEndToEnd_zeroStartupProbeTestConnectionDiscoverPreserveCacheStreamAndExportSecretFree() = runTest {
        var tagsRequests = 0
        var offline = false
        val mockHttpClient = okhttp3.OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                // Local Ollama must not require an Authorization header
                assertEquals(null, req.header("Authorization"))
                when {
                    req.url.encodedPath.endsWith("/api/tags") -> {
                        tagsRequests++
                        if (offline) {
                            throw java.net.ConnectException("Failed to connect to /10.0.2.2:11434")
                        }
                        val tagsBody = """
                            {
                              "models": [
                                {
                                  "name": "llama3.2:latest",
                                  "size": 2147483648,
                                  "details": {"format": "gguf", "family": "llama", "parameter_size": "3.2B", "quantization_level": "Q4_K_M"}
                                },
                                {
                                  "name": "qwen2.5-coder:7b",
                                  "size": 4831838208,
                                  "details": {"format": "gguf", "family": "qwen2", "parameter_size": "7B", "quantization_level": "Q4_K_M"}
                                }
                              ]
                            }
                        """.trimIndent()
                        okhttp3.Response.Builder()
                            .request(req)
                            .protocol(okhttp3.Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("Content-Type", "application/json")
                            .body(tagsBody.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    req.url.encodedPath.endsWith("/api/chat") -> {
                        val ndjsonBody = buildString {
                            append("{\"model\":\"qwen2.5-coder:7b\",\"message\":{\"role\":\"assistant\",\"content\":\"Ollama \"},\"done\":false}\n")
                            append("{\"model\":\"qwen2.5-coder:7b\",\"message\":{\"role\":\"assistant\",\"content\":\"NDJSON live!\"},\"done\":true,\"done_reason\":\"stop\",\"prompt_eval_count\":11,\"eval_count\":4}\n")
                        }
                        okhttp3.Response.Builder()
                            .request(req)
                            .protocol(okhttp3.Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("Content-Type", "application/x-ndjson")
                            .body(ndjsonBody.toResponseBody("application/x-ndjson".toMediaType()))
                            .build()
                    }
                    else -> throw AssertionError("Unexpected Ollama path: ${req.url}")
                }
            }
            .build()

        val vault = InMemoryDevCredentialVault()
        val container = TrayiContainer(
            credentialVault = vault,
            httpClient = mockHttpClient,
            providerRegistry = ProviderRegistry(
                listOf(
                    DevelopmentMockProvider(0L),
                    com.onlinesimpletools.trayi.ai.providers.ollama.OllamaProvider(vault, mockHttpClient, testDispatcher),
                ),
            ),
        )
        val viewModel = TrayiViewModel(container)
        advanceUntilIdle()

        // 1. Startup must NOT send unsolicited network probes to Ollama (avoids hangs away from LAN)
        assertEquals(0, tagsRequests)

        // 2. Configure local Ollama without any API key
        val formErr = viewModel.saveProviderProfile(
            existingId = "profile_ollama_blueprint",
            displayName = "Host Ollama",
            providerType = ProviderType.OLLAMA,
            baseUrl = "http://10.0.2.2:11434",
            defaultModelId = "llama3.2:latest",
            rawApiKey = "",
            requiresApiKey = false,
            customHeadersText = "",
        )
        assertEquals(null, formErr)
        advanceUntilIdle()
        assertEquals(0, tagsRequests)

        // 3. Explicit Test Connection reaches /api/tags and discovers exact tagged models
        viewModel.testProviderConnection("profile_ollama_blueprint")
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.connectionTestResults["profile_ollama_blueprint"]?.success == true)
        assertTrue(viewModel.uiState.value.availableModels.any { it.id == "qwen2.5-coder:7b" })
        assertTrue(tagsRequests >= 1)

        // 4. Going offline during Refresh Models preserves previously cached Ollama models
        offline = true
        viewModel.refreshProviderModels("profile_ollama_blueprint")
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.availableModels.any { it.id == "qwen2.5-coder:7b" })
        assertTrue(viewModel.uiState.value.snackbarMessage.orEmpty().contains("cached", ignoreCase = true))

        // 5. Live NDJSON chat stream completes with real prompt/eval token counts
        offline = false
        viewModel.startNewConversation()
        advanceUntilIdle()
        viewModel.selectModel("profile_ollama_blueprint", "qwen2.5-coder:7b")
        viewModel.onComposerTextChanged("Hello local Ollama")
        viewModel.sendMessage()
        advanceUntilIdle()

        val conv = viewModel.uiState.value.activeConversation!!
        assertEquals(2, conv.messages.size)
        assertEquals(MessageStatus.COMPLETED, conv.messages[1].status)
        assertEquals("Ollama NDJSON live!", conv.messages[1].content)
        assertFalse(conv.messages[1].isMockResponse)
        assertEquals(15, conv.messages[1].usage?.totalTokens)

        var exported = ""
        viewModel.exportConversationsSecretFreeJson { exported = it }
        advanceUntilIdle()
        assertTrue(exported.contains("Ollama NDJSON live!"))
        assertTrue(exported.contains("\"containsSecrets\": false"))
    }

    @Test
    fun openAiEndToEnd_configureWithOrgProjectTestDiscoverPreserveCacheStreamAndExportSecretFree() = runTest {
        val fakeOpenAiKey = "sk-proj-FakeOpenAiIntegrationKey1234567890abcdef"
        var failModelsRefresh = false
        val mockHttpClient = okhttp3.OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                assertEquals("Bearer $fakeOpenAiKey", req.header("Authorization"))
                assertEquals("org-trayi-int", req.header("OpenAI-Organization"))
                assertEquals("proj_trayi_int", req.header("OpenAI-Project"))

                if (req.url.encodedPath.endsWith("/models")) {
                    if (failModelsRefresh) {
                        val errBody = """{"error":{"code":"server_error","message":"Transient outage for $fakeOpenAiKey"}}"""
                        return@addInterceptor okhttp3.Response.Builder()
                            .request(req)
                            .protocol(okhttp3.Protocol.HTTP_1_1)
                            .code(503)
                            .message("Service Unavailable")
                            .header("Content-Type", "application/json")
                            .body(errBody.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    val modelsBody = """
                        {
                          "object": "list",
                          "data": [
                            {"id": "gpt-4.1-mini", "object": "model", "created": 1744588800, "owned_by": "system"},
                            {"id": "o4-mini", "object": "model", "created": 1744761600, "owned_by": "system"},
                            {"id": "text-embedding-3-large", "object": "model", "created": 1705953180, "owned_by": "system"}
                          ]
                        }
                    """.trimIndent()
                    return@addInterceptor okhttp3.Response.Builder()
                        .request(req)
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", "application/json")
                        .body(modelsBody.toResponseBody("application/json".toMediaType()))
                        .build()
                }

                val sseBody = buildString {
                    append("data: {\"choices\":[{\"delta\":{\"content\":\"OpenAI \"},\"finish_reason\":null}],\"usage\":null}\n\n")
                    append("data: {\"choices\":[{\"delta\":{\"content\":\"native chat!\"},\"finish_reason\":\"stop\"}],\"usage\":null}\n\n")
                    append("data: {\"choices\":[],\"usage\":{\"prompt_tokens\":14,\"completion_tokens\":6,\"total_tokens\":20}}\n\n")
                    append("data: [DONE]\n\n")
                }
                okhttp3.Response.Builder()
                    .request(req)
                    .protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "text/event-stream; charset=utf-8")
                    .body(sseBody.toResponseBody("text/event-stream; charset=utf-8".toMediaType()))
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
                    com.onlinesimpletools.trayi.ai.providers.openai.OpenAiProvider(vault, mockHttpClient, testDispatcher),
                ),
            ),
        )
        val viewModel = TrayiViewModel(container)
        advanceUntilIdle()

        val formErr = viewModel.saveProviderProfile(
            existingId = "profile_openai_blueprint",
            displayName = "OpenAI",
            providerType = ProviderType.OPENAI,
            baseUrl = com.onlinesimpletools.trayi.ai.providers.openai.OpenAiProvider.DEFAULT_BASE_URL,
            defaultModelId = "gpt-4.1-mini",
            rawApiKey = fakeOpenAiKey,
            requiresApiKey = true,
            customHeadersText = "OpenAI-Organization: org-trayi-int\nOpenAI-Project: proj_trayi_int",
        )
        assertEquals(null, formErr)
        advanceUntilIdle()

        // 1. Test connection verifies key & discovers filtered chat models (excluding embeddings)
        viewModel.testProviderConnection("profile_openai_blueprint")
        advanceUntilIdle()
        val testRes = viewModel.uiState.value.connectionTestResults["profile_openai_blueprint"]!!
        assertTrue(testRes.success)
        assertFalse(testRes.isSimulated)
        assertTrue(viewModel.uiState.value.availableModels.any { it.id == "o4-mini" })
        assertFalse(viewModel.uiState.value.availableModels.any { it.id == "text-embedding-3-large" })

        // 2. Refresh failure preserves cached OpenAI models and never leaks API key
        failModelsRefresh = true
        viewModel.refreshProviderModels("profile_openai_blueprint")
        advanceUntilIdle()
        assertTrue(viewModel.uiState.value.availableModels.any { it.id == "o4-mini" })
        val snackbar = viewModel.uiState.value.snackbarMessage.orEmpty()
        assertTrue(snackbar.contains("cached", ignoreCase = true))
        assertFalse(snackbar.contains(fakeOpenAiKey))

        // 3. Live streaming chat on selected o4-mini model captures exact usage metadata
        viewModel.startNewConversation()
        advanceUntilIdle()
        viewModel.selectModel("profile_openai_blueprint", "o4-mini")
        viewModel.onComposerTextChanged("Hello native OpenAI")
        viewModel.sendMessage()
        advanceUntilIdle()

        val conv = viewModel.uiState.value.activeConversation!!
        assertEquals(2, conv.messages.size)
        assertEquals(MessageStatus.COMPLETED, conv.messages[1].status)
        assertEquals("OpenAI native chat!", conv.messages[1].content)
        assertFalse(conv.messages[1].isMockResponse)
        assertEquals(20, conv.messages[1].usage?.totalTokens)

        // 4. Secret-free export never contains OpenAI API key
        var exported = ""
        viewModel.exportConversationsSecretFreeJson { exported = it }
        advanceUntilIdle()
        assertTrue(exported.contains("OpenAI native chat!"))
        assertFalse(exported.contains(fakeOpenAiKey))
    }

    @Test
    fun openAiCompatibleEndToEnd_groqElevenModels_isolatedAcrossMultipleProfiles_refreshAndStability() = runTest {
        val groqKey = "gsk_fake_integration_groq_key_123456"
        val togetherKey = "tok_fake_integration_together_654321"
        val failGroqRefresh = java.util.concurrent.atomic.AtomicBoolean(false)

        val groqModelIds = listOf(
            "llama-3.1-8b-instant",
            "llama-3.3-70b-versatile",
            "meta-llama/llama-4-scout-17b-16e-instruct",
            "meta-llama/llama-guard-4-12b",
            "moonshotai/kimi-k2-instruct",
            "openai/gpt-oss-120b",
            "openai/gpt-oss-20b",
            "qwen/qwen3-32b",
            "whisper-large-v3",
            "whisper-large-v3-turbo",
            "allam-2-7b",
        )
        val togetherModelIds = listOf(
            "llama-3.3-70b-versatile", // intentional overlap across distinct OPENAI_COMPATIBLE profiles
            "Qwen/Qwen2.5-72B-Instruct-Turbo",
            "deepseek-ai/DeepSeek-V3",
        )

        val mockHttpClient = okhttp3.OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                val host = req.url.host
                when {
                    host == "api.groq.com" && req.url.encodedPath == "/openai/v1/models" -> {
                        assertEquals("Bearer $groqKey", req.header("Authorization"))
                        if (failGroqRefresh.get()) {
                            val errBody = """{"error":{"message":"Groq outage for $groqKey","type":"server_error"}}"""
                            return@addInterceptor okhttp3.Response.Builder()
                                .request(req)
                                .protocol(okhttp3.Protocol.HTTP_1_1)
                                .code(503)
                                .message("Service Unavailable")
                                .header("Content-Type", "application/json")
                                .body(errBody.toResponseBody("application/json".toMediaType()))
                                .build()
                        }
                        val json = buildString {
                            append("""{"object":"list","data":[""")
                            groqModelIds.forEachIndexed { idx, id ->
                                if (idx > 0) append(',')
                                append("""{"id":"$id","object":"model","owned_by":"Groq","context_window":131072}""")
                            }
                            append("""]}""")
                        }
                        okhttp3.Response.Builder()
                            .request(req)
                            .protocol(okhttp3.Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("Content-Type", "application/json")
                            .body(json.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    host == "api.together.xyz" && req.url.encodedPath == "/v1/models" -> {
                        assertEquals("Bearer $togetherKey", req.header("Authorization"))
                        val json = buildString {
                            append("""{"data":[""")
                            togetherModelIds.forEachIndexed { idx, id ->
                                if (idx > 0) append(',')
                                append("""{"id":"$id"}""")
                            }
                            append("""]}""")
                        }
                        okhttp3.Response.Builder()
                            .request(req)
                            .protocol(okhttp3.Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .header("Content-Type", "application/json")
                            .body(json.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    else -> throw AssertionError("Unexpected URL: ${req.url}")
                }
            }
            .build()

        val vault = InMemoryDevCredentialVault()
        val container = TrayiContainer(
            credentialVault = vault,
            httpClient = mockHttpClient,
            providerRegistry = ProviderRegistry(
                listOf(
                    DevelopmentMockProvider(0L),
                    com.onlinesimpletools.trayi.ai.providers.openai_compatible.OpenAiCompatibleProvider(
                        vault,
                        mockHttpClient,
                        testDispatcher,
                    ),
                ),
            ),
        )
        val viewModel = TrayiViewModel(container)
        advanceUntilIdle()

        // 1. Configure Groq via Custom OpenAI-Compatible profile
        val groqErr = viewModel.saveProviderProfile(
            existingId = "profile_openai_compatible_default",
            displayName = "Groq",
            providerType = ProviderType.OPENAI_COMPATIBLE,
            baseUrl = "https://api.groq.com/openai/v1",
            defaultModelId = "custom-model",
            rawApiKey = groqKey,
            requiresApiKey = true,
        )
        assertEquals(null, groqErr)
        advanceUntilIdle()

        viewModel.testProviderConnection("profile_openai_compatible_default")
        advanceUntilIdle()

        val testRes = viewModel.uiState.value.connectionTestResults["profile_openai_compatible_default"]!!
        assertTrue(testRes.success)
        assertTrue(testRes.detail.contains("11 model(s)"))
        val groqModels = viewModel.uiState.value.modelsForProfile("profile_openai_compatible_default")
        assertEquals(11, groqModels.size)
        assertEquals(groqModelIds, groqModels.map { it.id })

        // 2. Add a second Custom OpenAI-Compatible profile (Together) with overlapping model ID
        val togetherErr = viewModel.saveProviderProfile(
            existingId = null,
            displayName = "Together AI",
            providerType = ProviderType.OPENAI_COMPATIBLE,
            baseUrl = "https://api.together.xyz/v1",
            defaultModelId = "deepseek-ai/DeepSeek-V3",
            rawApiKey = togetherKey,
            requiresApiKey = true,
        )
        assertEquals(null, togetherErr)
        advanceUntilIdle()

        val togetherProfile = viewModel.uiState.value.providerProfiles.first { it.displayName == "Together AI" }
        assertEquals(11, viewModel.uiState.value.modelsForProfile("profile_openai_compatible_default").size)
        assertEquals(3, viewModel.uiState.value.modelsForProfile(togetherProfile.id).size)

        // 3. Select a Groq model and verify it stays stable across successful and failed refreshes
        viewModel.selectModel("profile_openai_compatible_default", "llama-3.3-70b-versatile")
        advanceUntilIdle()
        assertEquals("profile_openai_compatible_default", viewModel.uiState.value.selectedProviderProfileId)
        assertEquals("llama-3.3-70b-versatile", viewModel.uiState.value.selectedModelId)

        viewModel.refreshProviderModels("profile_openai_compatible_default")
        advanceUntilIdle()
        assertEquals(11, viewModel.uiState.value.modelsForProfile("profile_openai_compatible_default").size)
        assertEquals("llama-3.3-70b-versatile", viewModel.uiState.value.selectedModelId)

        // 4. Failed refresh preserves all 11 cached Groq models, keeps Together isolated, and redacts API key
        failGroqRefresh.set(true)
        viewModel.refreshProviderModels("profile_openai_compatible_default")
        advanceUntilIdle()
        assertEquals(11, viewModel.uiState.value.modelsForProfile("profile_openai_compatible_default").size)
        assertEquals(3, viewModel.uiState.value.modelsForProfile(togetherProfile.id).size)
        assertEquals("llama-3.3-70b-versatile", viewModel.uiState.value.selectedModelId)
        val refreshErr = viewModel.uiState.value.modelRefreshErrors["profile_openai_compatible_default"].orEmpty()
        assertTrue(refreshErr.isNotBlank())
        assertFalse(refreshErr.contains(groqKey))
    }
}
