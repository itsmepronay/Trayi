package com.onlinesimpletools

import com.onlinesimpletools.trayi.ai.contracts.ChatChunk
import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.GenerationConfig
import com.onlinesimpletools.trayi.ai.contracts.InMemoryDevCredentialVault
import com.onlinesimpletools.trayi.ai.contracts.MessagePart
import com.onlinesimpletools.trayi.ai.contracts.MessageRole
import com.onlinesimpletools.trayi.ai.contracts.MessageStatus
import com.onlinesimpletools.trayi.ai.contracts.ModelInfo
import com.onlinesimpletools.trayi.ai.contracts.ProviderError
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.ai.providers.anthropic.AnthropicClaudeProvider
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Unit and HTTP harness tests for the native Anthropic Claude Messages & Models provider.
 * Uses mocked OkHttp responses and isolated fake credentials—never real API keys or live network calls.
 */
class AnthropicClaudeProviderTest {

    private val fakeAnthropicKey = "sk-ant-api03-fakeUnitTestKey1234567890abcdefgh"

    private suspend fun setupProfileAndVault(
        baseUrl: String = AnthropicClaudeProvider.DEFAULT_BASE_URL,
        modelId: String = AnthropicClaudeProvider.FALLBACK_MODEL_ID,
        customHeaders: Map<String, String> = emptyMap(),
        apiKey: String? = fakeAnthropicKey,
    ): Pair<InMemoryDevCredentialVault, ProviderProfile> {
        val vault = InMemoryDevCredentialVault()
        val credRef = if (apiKey != null) {
            vault.storeKey("vault_key_anthropic_test", apiKey.toCharArray())
        } else {
            null
        }
        val profile = ProviderProfile(
            id = "profile_anthropic_test",
            displayName = "Anthropic Claude",
            providerType = ProviderType.ANTHROPIC,
            baseUrl = baseUrl,
            credentialRef = credRef,
            customHeaders = customHeaders,
            requiresApiKey = true,
            defaultModelId = modelId,
        )
        return vault to profile
    }

    private fun testModel(profile: ProviderProfile, id: String = profile.defaultModelId) = ModelInfo(
        id = id,
        providerProfileId = profile.id,
        providerType = ProviderType.ANTHROPIC,
        displayName = id,
    )

    private fun mockClient(handler: (Request) -> Response): OkHttpClient =
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()

    private fun buildResponse(
        request: Request,
        code: Int,
        contentType: String,
        body: String,
        headers: Map<String, String> = emptyMap(),
    ): Response {
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("HTTP $code")
            .header("Content-Type", contentType)
            .body(body.toResponseBody(contentType.toMediaType()))
        headers.forEach { (k, v) -> builder.header(k, v) }
        return builder.build()
    }

    private fun readRequestBodyUtf8(request: Request): String {
        val sink = Buffer()
        request.body?.writeTo(sink)
        return sink.readUtf8()
    }

    private fun parseJsonMap(raw: String): Map<String, Any?> {
        val mapType = Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java)
        return Moshi.Builder().build().adapter<Map<String, Any?>>(mapType).fromJson(raw)!!
    }

    @Test
    fun streamChat_buildsExactAnthropicRequestPathHeadersAndNativeJsonSchema() = runTest {
        val (vault, profile) = setupProfileAndVault(
            customHeaders = mapOf("X-App-Channel" to "trayi-test"),
        )
        var capturedMethod: String? = null
        var capturedUrl: String? = null
        var capturedApiKeyHeader: String? = null
        var capturedAuthHeader: String? = null
        var capturedVersionHeader: String? = null
        var capturedBetaHeader: String? = null
        var capturedCustomHeader: String? = null
        var capturedBodyContentType: String? = null
        var capturedBodyJson: String? = null

        val sseResponse = buildString {
            append("event: message_start\n")
            append("data: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_01\",\"type\":\"message\",\"role\":\"assistant\",\"content\":[],\"model\":\"claude-sonnet-4-20250514\",\"usage\":{\"input_tokens\":31,\"output_tokens\":1}}}\n\n")
            append("event: content_block_start\n")
            append("data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n")
            append("event: content_block_delta\n")
            append("data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Native Claude reply\"}}\n\n")
            append("event: content_block_stop\n")
            append("data: {\"type\":\"content_block_stop\",\"index\":0}\n\n")
            append("event: message_delta\n")
            append("data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\",\"stop_sequence\":null},\"usage\":{\"output_tokens\":6}}\n\n")
            append("event: message_stop\n")
            append("data: {\"type\":\"message_stop\"}\n\n")
        }

        val client = mockClient { req ->
            capturedMethod = req.method
            capturedUrl = req.url.toString()
            capturedApiKeyHeader = req.header("x-api-key")
            capturedAuthHeader = req.header("Authorization")
            capturedVersionHeader = req.header("anthropic-version")
            capturedBetaHeader = req.header("anthropic-beta")
            capturedCustomHeader = req.header("X-App-Channel")
            capturedBodyContentType = req.body?.contentType()?.toString()
            capturedBodyJson = readRequestBodyUtf8(req)
            buildResponse(req, 200, "text/event-stream; charset=utf-8", sseResponse)
        }

        val messages = listOf(
            ChatMessage(
                id = "sys1",
                conversationId = "c1",
                role = MessageRole.SYSTEM,
                content = "Prefer concise Kotlin answers.",
            ),
            ChatMessage(
                id = "u1",
                conversationId = "c1",
                role = MessageRole.USER,
                content = "First user thought",
            ),
            ChatMessage(
                id = "u2",
                conversationId = "c1",
                role = MessageRole.USER,
                content = "Second consecutive user thought",
            ),
            ChatMessage(
                id = "a1",
                conversationId = "c1",
                role = MessageRole.ASSISTANT,
                content = "Hello! How can I help?",
            ),
            ChatMessage(
                id = "a_failed",
                conversationId = "c1",
                role = MessageRole.ASSISTANT,
                content = "Incomplete failed turn must be excluded",
                status = MessageStatus.FAILED,
            ),
            ChatMessage(
                id = "u3",
                conversationId = "c1",
                role = MessageRole.USER,
                content = "Explain sealed interfaces",
            ),
        )

        val provider = AnthropicClaudeProvider(vault, client, Dispatchers.Unconfined)
        val chunks = provider.streamChat(
            profile = profile,
            model = testModel(profile, "claude-sonnet-4-20250514"),
            messages = messages,
            config = GenerationConfig(
                temperature = 0.5f,
                maxOutputTokens = 768,
                systemPrompt = "You are Trayi.",
            ),
        ).toList()

        assertEquals("POST", capturedMethod)
        assertEquals("https://api.anthropic.com/v1/messages", capturedUrl)
        // Exclusive x-api-key header; never also Authorization: Bearer, never anthropic-beta
        assertEquals(fakeAnthropicKey, capturedApiKeyHeader)
        assertNull(capturedAuthHeader)
        assertEquals(AnthropicClaudeProvider.ANTHROPIC_API_VERSION, capturedVersionHeader)
        assertNull(capturedBetaHeader)
        assertEquals("trayi-test", capturedCustomHeader)
        assertTrue(capturedBodyContentType.orEmpty().startsWith("application/json"))

        val jsonMap = parseJsonMap(requireNotNull(capturedBodyJson))
        assertEquals("claude-sonnet-4-20250514", jsonMap["model"])
        assertEquals(768, (jsonMap["max_tokens"] as Number).toInt())
        assertEquals(true, jsonMap["stream"])
        assertEquals("You are Trayi.\n\nPrefer concise Kotlin answers.", jsonMap["system"])
        assertEquals(0.5, (jsonMap["temperature"] as Number).toDouble(), 0.01)

        @Suppress("UNCHECKED_CAST")
        val sentMessages = jsonMap["messages"] as List<Map<String, Any?>>
        assertEquals(3, sentMessages.size)
        assertEquals("user", sentMessages[0]["role"])
        assertEquals("First user thought\n\nSecond consecutive user thought", sentMessages[0]["content"])
        assertEquals("assistant", sentMessages[1]["role"])
        assertEquals("Hello! How can I help?", sentMessages[1]["content"])
        assertEquals("user", sentMessages[2]["role"])
        assertEquals("Explain sealed interfaces", sentMessages[2]["content"])

        assertEquals("Native Claude reply", chunks.joinToString("") { it.deltaText })
        assertTrue(chunks.last().isFinal)
        assertEquals("end_turn", chunks.last().finishReason)
        assertEquals(31, chunks.last().usage?.promptTokens)
        assertEquals(6, chunks.last().usage?.completionTokens)
        assertEquals(37, chunks.last().usage?.totalTokens)
        assertFalse(chunks.last().usage?.isEstimated ?: true)
    }

    @Test
    fun requestBuilder_appliesDefaultMaxTokensAndNormalizesLeadingAssistantTurn() = runTest {
        val (vault, _) = setupProfileAndVault()
        val provider = AnthropicClaudeProvider(vault, mockClient { error("unused") }, Dispatchers.Unconfined)

        val payloadJson = provider.buildMessagesRequestJson(
            modelId = "claude-sonnet-4-20250514",
            messages = listOf(
                ChatMessage(
                    id = "a0",
                    conversationId = "c1",
                    role = MessageRole.ASSISTANT,
                    content = "Welcome to Trayi.",
                ),
                ChatMessage(
                    id = "u1",
                    conversationId = "c1",
                    role = MessageRole.USER,
                    content = "Summarize this.",
                ),
            ),
            config = GenerationConfig(temperature = null, maxOutputTokens = null, systemPrompt = null),
            stream = true,
        )

        val jsonMap = parseJsonMap(payloadJson)
        assertEquals(AnthropicClaudeProvider.DEFAULT_MAX_TOKENS, (jsonMap["max_tokens"] as Number).toInt())
        assertNull(jsonMap["system"])
        assertNull(jsonMap["temperature"])

        @Suppress("UNCHECKED_CAST")
        val sentMessages = jsonMap["messages"] as List<Map<String, Any?>>
        assertEquals(3, sentMessages.size)
        assertEquals("user", sentMessages[0]["role"])
        assertEquals("[Prior conversation context]", sentMessages[0]["content"])
        assertEquals("assistant", sentMessages[1]["role"])
        assertEquals("Welcome to Trayi.", sentMessages[1]["content"])
        assertEquals("user", sentMessages[2]["role"])
        assertEquals("Summarize this.", sentMessages[2]["content"])
    }

    @Test
    fun urlNormalization_handlesBareBaseUrlAndLegacyV1SuffixWithoutDuplication() {
        assertEquals(
            "https://api.anthropic.com/v1/messages",
            AnthropicClaudeProvider.buildMessagesUrl("https://api.anthropic.com"),
        )
        assertEquals(
            "https://api.anthropic.com/v1/messages",
            AnthropicClaudeProvider.buildMessagesUrl("https://api.anthropic.com/v1"),
        )
        assertEquals(
            "https://api.anthropic.com/v1/models?limit=100",
            AnthropicClaudeProvider.buildModelsListUrl("https://api.anthropic.com", limit = 100),
        )
        assertEquals(
            "https://api.anthropic.com/v1/models?limit=100&after_id=claude-sonnet-4-20250514",
            AnthropicClaudeProvider.buildModelsListUrl(
                "https://api.anthropic.com/v1",
                limit = 100,
                afterId = "claude-sonnet-4-20250514",
            ),
        )
    }

    @Test
    fun streamChat_rejectsUnsupportedAttachmentsAndProtectedHeaderOverrides() = runTest {
        val (vault, profile) = setupProfileAndVault()
        var networkCalled = false
        val client = mockClient {
            networkCalled = true
            error("Network must not be called for invalid capability or protected header")
        }
        val provider = AnthropicClaudeProvider(vault, client, Dispatchers.Unconfined)

        // 1. Attachments must fail explicitly with UnsupportedCapability
        var attachmentError: ProviderError? = null
        try {
            provider.streamChat(
                profile = profile,
                model = testModel(profile),
                messages = listOf(
                    ChatMessage(
                        id = "u_img",
                        conversationId = "c1",
                        role = MessageRole.USER,
                        content = "Describe this image",
                        parts = listOf(
                            MessagePart.Text("Describe this image"),
                            MessagePart.AttachmentRef("att1", "photo.jpg", "image/jpeg", 2048L),
                        ),
                    ),
                ),
            ).toList()
        } catch (e: ProviderError) {
            attachmentError = e
        }
        assertTrue(attachmentError is ProviderError.UnsupportedCapability)
        assertFalse(networkCalled)

        // 2. Protected header overrides must be rejected before network execution
        val protectedHeaders = listOf(
            "x-api-key" to "override-value",
            "Authorization" to "Bearer override",
            "anthropic-version" to "2020-01-01",
            "anthropic-beta" to "experimental-feature",
            "Host" to "evil.example.com",
            "Content-Type" to "text/plain",
        )
        for ((headerName, headerValue) in protectedHeaders) {
            val badProfile = profile.copy(customHeaders = mapOf(headerName to headerValue))
            var headerError: ProviderError? = null
            try {
                provider.streamChat(
                    profile = badProfile,
                    model = testModel(badProfile),
                    messages = listOf(
                        ChatMessage(id = "u1", conversationId = "c1", role = MessageRole.USER, content = "Hi"),
                    ),
                ).toList()
            } catch (e: ProviderError) {
                headerError = e
            }
            assertTrue("Expected InvalidEndpointConfig for $headerName", headerError is ProviderError.InvalidEndpointConfig)
        }
        assertFalse(networkCalled)
    }

    @Test
    fun streamChat_parsesArbitrarySmallChunksMultilineEventsPingCommentsAndFiltersNonTextBlocks() = runTest {
        val (vault, profile) = setupProfileAndVault()

        val rawSse = buildString {
            append(": keep-alive comment\r\n\r\n")
            append("event: message_start\r\n")
            append("data: {\"type\":\"message_start\",\"message\":{\"id\":\"msg_02\",\"usage\":{\"input_tokens\":24,\"output_tokens\":1}}}\r\n\r\n")
            append("event: ping\r\n")
            append("data: {\"type\":\"ping\"}\r\n\r\n")
            // Thinking block + thinking_delta + signature_delta MUST NOT leak into visible output
            append("event: content_block_start\r\n")
            append("data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"thinking\",\"thinking\":\"\"}}\r\n\r\n")
            append("event: content_block_delta\r\n")
            append("data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"Internal secret chain of thought\"}}\r\n\r\n")
            append("event: content_block_delta\r\n")
            append("data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"signature_delta\",\"signature\":\"sig_xyz\"}}\r\n\r\n")
            append("event: content_block_stop\r\n")
            append("data: {\"type\":\"content_block_stop\",\"index\":0}\r\n\r\n")
            // Tool use block + input_json_delta MUST NOT leak into visible output
            append("event: content_block_start\r\n")
            append("data: {\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_use\",\"id\":\"toolu_1\",\"name\":\"lookup\",\"input\":{}}}\r\n\r\n")
            append("event: content_block_delta\r\n")
            append("data: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\",\"partial_json\":\"{\\\"city\\\":\\\"NYC\\\"}\"}}\r\n\r\n")
            append("event: content_block_stop\r\n")
            append("data: {\"type\":\"content_block_stop\",\"index\":1}\r\n\r\n")
            // Unknown future event MUST be ignored safely
            append("event: future_telemetry\r\n")
            append("data: {\"type\":\"future_telemetry\",\"ignored\":true}\r\n\r\n")
            // Visible text block with multiline data: payload and UTF-8 multibyte text
            append("event: content_block_start\r\n")
            append("data: {\"type\":\"content_block_start\",\"index\":2,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\r\n\r\n")
            append("event: content_block_delta\r\n")
            append("data: {\"type\":\"content_block_delta\",\"index\":2,\n")
            append("data: \"delta\":{\"type\":\"text_delta\",\"text\":\"Hello \"}}\n\n")
            append("event: content_block_delta\n")
            append("data: {\"type\":\"content_block_delta\",\"index\":2,\"delta\":{\"type\":\"text_delta\",\"text\":\"Claude ✨ नमस्ते!\"}}\n\n")
            append("event: content_block_stop\n")
            append("data: {\"type\":\"content_block_stop\",\"index\":2}\n\n")
            append("event: message_delta\n")
            append("data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":15}}\n\n")
            append("event: message_stop\n")
            append("data: {\"type\":\"message_stop\"}\n\n")
        }

        // Feed the stream 2 bytes at a time to stress-test split CRLF, split UTF-8, and fragmented frames
        val client = mockClient { req ->
            val rawBytes = rawSse.toByteArray(Charsets.UTF_8)
            val underlying = Buffer().write(rawBytes)
            val twoByteChunkedSource = object : ForwardingSource(underlying) {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    return super.read(sink, minOf(byteCount, 2L))
                }
            }.buffer()

            val streamingBody = object : ResponseBody() {
                override fun contentType() = "text/event-stream; charset=utf-8".toMediaType()
                override fun contentLength() = -1L
                override fun source(): BufferedSource = twoByteChunkedSource
            }

            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "text/event-stream; charset=utf-8")
                .body(streamingBody)
                .build()
        }

        val provider = AnthropicClaudeProvider(vault, client, Dispatchers.Unconfined)
        val chunks = provider.streamChat(
            profile = profile,
            model = testModel(profile),
            messages = listOf(ChatMessage(id = "u1", conversationId = "c1", role = MessageRole.USER, content = "Hi")),
        ).toList()

        val fullText = chunks.joinToString("") { it.deltaText }
        assertEquals("Hello Claude ✨ नमस्ते!", fullText)
        assertFalse(fullText.contains("Internal secret"))
        assertFalse(fullText.contains("NYC"))
        assertTrue(chunks.last().isFinal)
        assertEquals("end_turn", chunks.last().finishReason)
        assertEquals(24, chunks.last().usage?.promptTokens)
        assertEquals(15, chunks.last().usage?.completionTokens)
        assertEquals(39, chunks.last().usage?.totalTokens)
    }

    @Test
    fun streamChat_nonStreamingJsonFallback_extractsOnlyVisibleTextBlocks() = runTest {
        val (vault, profile) = setupProfileAndVault()
        val jsonBody = """
            {
              "id": "msg_non_stream",
              "type": "message",
              "role": "assistant",
              "model": "claude-sonnet-4-20250514",
              "content": [
                {"type": "thinking", "thinking": "hidden scratchpad"},
                {"type": "text", "text": "Fallback JSON answer."}
              ],
              "stop_reason": "end_turn",
              "usage": {"input_tokens": 11, "output_tokens": 5}
            }
        """.trimIndent()

        val client = mockClient { req ->
            buildResponse(req, 200, "application/json", jsonBody)
        }
        val provider = AnthropicClaudeProvider(vault, client, Dispatchers.Unconfined)
        val chunks = provider.streamChat(
            profile = profile,
            model = testModel(profile),
            messages = listOf(ChatMessage(id = "u1", conversationId = "c1", role = MessageRole.USER, content = "Hi")),
        ).toList()

        assertEquals(1, chunks.size)
        assertEquals("Fallback JSON answer.", chunks[0].deltaText)
        assertTrue(chunks[0].isFinal)
        assertEquals("end_turn", chunks[0].finishReason)
        assertEquals(16, chunks[0].usage?.totalTokens)
    }

    @Test
    fun streamChat_interruptedBeforeMessageStop_preservesPartialAndNeverMarksCompleted() = runTest {
        val (vault, profile) = setupProfileAndVault()
        val truncatedSse = buildString {
            append("event: message_start\n")
            append("data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":10,\"output_tokens\":1}}}\n\n")
            append("event: content_block_start\n")
            append("data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n")
            append("event: content_block_delta\n")
            append("data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Partial before disconnect\"}}\n\n")
            // Stream terminates abruptly without message_stop
        }

        val client = mockClient { req ->
            buildResponse(req, 200, "text/event-stream", truncatedSse)
        }
        val provider = AnthropicClaudeProvider(vault, client, Dispatchers.Unconfined)

        val received = mutableListOf<ChatChunk>()
        var caught: ProviderError? = null
        try {
            provider.streamChat(
                profile = profile,
                model = testModel(profile),
                messages = listOf(ChatMessage(id = "u1", conversationId = "c1", role = MessageRole.USER, content = "Hi")),
            ).collect { received.add(it) }
        } catch (e: ProviderError) {
            caught = e
        }

        assertEquals("Partial before disconnect", received.joinToString("") { it.deltaText })
        assertTrue(received.none { it.isFinal })
        assertTrue(caught is ProviderError.NetworkFailure)
    }

    @Test
    fun streamChat_sseErrorEventAndEmptyOrMalformedStreams_throwMappedSanitizedErrors() = runTest {
        val (vault, profile) = setupProfileAndVault()

        // 1. Mid-stream SSE error event (overloaded_error) containing leaked secret
        val sseErrorBody = buildString {
            append("event: message_start\n")
            append("data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":8,\"output_tokens\":1}}}\n\n")
            append("event: error\n")
            append("data: {\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded for key $fakeAnthropicKey\"}}\n\n")
        }
        val providerErr = AnthropicClaudeProvider(
            vault,
            mockClient { req -> buildResponse(req, 200, "text/event-stream", sseErrorBody) },
            Dispatchers.Unconfined,
        )
        var sseErr: ProviderError? = null
        try {
            providerErr.streamChat(
                profile = profile,
                model = testModel(profile),
                messages = listOf(ChatMessage(id = "u1", conversationId = "c1", role = MessageRole.USER, content = "Hi")),
            ).toList()
        } catch (e: ProviderError) {
            sseErr = e
        }
        assertTrue(sseErr is ProviderError.ServerError)
        assertTrue(sseErr!!.userMessage.contains("529"))
        assertFalse(sseErr.userMessage.contains(fakeAnthropicKey))

        // 2. Empty message_stop with zero text
        val emptySse = "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n"
        val providerEmpty = AnthropicClaudeProvider(
            vault,
            mockClient { req -> buildResponse(req, 200, "text/event-stream", emptySse) },
            Dispatchers.Unconfined,
        )
        var emptyErr: ProviderError? = null
        try {
            providerEmpty.streamChat(
                profile = profile,
                model = testModel(profile),
                messages = listOf(ChatMessage(id = "u1", conversationId = "c1", role = MessageRole.USER, content = "Hi")),
            ).toList()
        } catch (e: ProviderError) {
            emptyErr = e
        }
        assertTrue(emptyErr is ProviderError.MalformedResponse)

        // 3. Malformed SSE JSON
        val badJsonSse = "event: content_block_delta\ndata: {not valid json\n\n"
        val providerBadJson = AnthropicClaudeProvider(
            vault,
            mockClient { req -> buildResponse(req, 200, "text/event-stream", badJsonSse) },
            Dispatchers.Unconfined,
        )
        var malformedErr: ProviderError? = null
        try {
            providerBadJson.streamChat(
                profile = profile,
                model = testModel(profile),
                messages = listOf(ChatMessage(id = "u1", conversationId = "c1", role = MessageRole.USER, content = "Hi")),
            ).toList()
        } catch (e: ProviderError) {
            malformedErr = e
        }
        assertTrue(malformedErr is ProviderError.MalformedResponse)
    }

    @Test
    fun streamChat_userCancellationPropagatesPromptlyToOkHttpCall() = runTest {
        val (vault, profile) = setupProfileAndVault()
        val firstChunkDelivered = CountDownLatch(1)
        val allowSecondChunk = CountDownLatch(1)
        val capturedCall = AtomicReference<Call?>()
        val wasCancelled = AtomicBoolean(false)

        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                capturedCall.set(chain.call())
                val firstPart = buildString {
                    append("event: message_start\n")
                    append("data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":5,\"output_tokens\":1}}}\n\n")
                    append("event: content_block_start\n")
                    append("data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n")
                    append("event: content_block_delta\n")
                    append("data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"First chunk\"}}\n\n")
                }.toByteArray(Charsets.UTF_8)

                var firstSent = false
                val blockingSource = object : okio.Source {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        if (!firstSent) {
                            firstSent = true
                            sink.write(firstPart)
                            return firstPart.size.toLong()
                        }
                        val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (System.nanoTime() < deadlineNanos) {
                            if (chain.call().isCanceled()) {
                                throw IOException("Canceled")
                            }
                            allowSecondChunk.await(15, TimeUnit.MILLISECONDS)
                        }
                        return -1L
                    }

                    override fun timeout() = okio.Timeout.NONE
                    override fun close() {
                        allowSecondChunk.countDown()
                    }
                }.buffer()

                val body = object : ResponseBody() {
                    override fun contentType() = "text/event-stream".toMediaType()
                    override fun contentLength() = -1L
                    override fun source(): BufferedSource = blockingSource
                }

                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "text/event-stream")
                    .body(body)
                    .build()
            }
            .build()

        val provider = AnthropicClaudeProvider(vault, client, Dispatchers.IO)
        val received = mutableListOf<String>()

        val job = launch(Dispatchers.Default) {
            try {
                provider.streamChat(
                    profile = profile,
                    model = testModel(profile),
                    messages = listOf(ChatMessage(id = "u1", conversationId = "c1", role = MessageRole.USER, content = "Stream")),
                ).collect { chunk ->
                    received.add(chunk.deltaText)
                    firstChunkDelivered.countDown()
                }
            } catch (_: CancellationException) {
                wasCancelled.set(true)
            }
        }

        assertTrue("Timed out waiting for first chunk", firstChunkDelivered.await(3, TimeUnit.SECONDS))
        job.cancel()
        allowSecondChunk.countDown()
        job.join()

        assertTrue(wasCancelled.get())
        assertEquals(listOf("First chunk"), received)
        assertTrue(capturedCall.get()?.isCanceled() == true)
    }

    @Test
    fun discoverModels_paginatesCursorPagesMapsDisplayNameAndGuardsAgainstLoops() = runTest {
        val (vault, profile) = setupProfileAndVault(modelId = "claude-sonnet-4-20250514")
        val requestedUrls = mutableListOf<String>()

        val client = mockClient { req ->
            requestedUrls.add(req.url.toString())
            assertEquals(fakeAnthropicKey, req.header("x-api-key"))
            assertNull(req.header("Authorization"))
            assertEquals(AnthropicClaudeProvider.ANTHROPIC_API_VERSION, req.header("anthropic-version"))

            val body = if (req.url.queryParameter("after_id") == null) {
                """
                {
                  "data": [
                    {"id": "claude-opus-4-20250514", "type": "model", "display_name": "Claude Opus 4", "created_at": "2025-05-14T00:00:00Z"},
                    {"id": "claude-sonnet-4-20250514", "type": "model", "display_name": "Claude Sonnet 4", "created_at": "2025-05-14T00:00:00Z"}
                  ],
                  "has_more": true,
                  "first_id": "claude-opus-4-20250514",
                  "last_id": "claude-sonnet-4-20250514"
                }
                """.trimIndent()
            } else {
                // Intentionally return has_more=true with the SAME last_id to prove loop guard halts cleanly
                """
                {
                  "data": [
                    {"id": "claude-3-5-haiku-20241022", "type": "model", "display_name": "Claude 3.5 Haiku", "created_at": "2024-10-22T00:00:00Z"}
                  ],
                  "has_more": true,
                  "first_id": "claude-3-5-haiku-20241022",
                  "last_id": "claude-sonnet-4-20250514"
                }
                """.trimIndent()
            }
            buildResponse(req, 200, "application/json", body)
        }

        val provider = AnthropicClaudeProvider(vault, client, Dispatchers.Unconfined)
        val result = provider.discoverModels(profile)

        assertTrue(result.isSuccess)
        val models = result.getOrThrow()
        assertEquals(2, requestedUrls.size)
        assertEquals("https://api.anthropic.com/v1/models?limit=100", requestedUrls[0])
        assertEquals("https://api.anthropic.com/v1/models?limit=100&after_id=claude-sonnet-4-20250514", requestedUrls[1])

        assertEquals(
            listOf("claude-opus-4-20250514", "claude-sonnet-4-20250514", "claude-3-5-haiku-20241022"),
            models.map { it.id },
        )
        assertEquals("Claude Opus 4", models[0].displayName)
        assertEquals("Claude Sonnet 4", models[1].displayName)
        assertEquals("Claude 3.5 Haiku", models[2].displayName)
        // Honest capability metadata for Claude 3/4 streaming + native vision & PDF support
        assertTrue(
            models.all {
                it.capabilities.supportsStreaming &&
                    it.capabilities.supportsVision &&
                    it.capabilities.supportsPdfInput &&
                    !it.capabilities.supportsToolCalling
            },
        )
    }

    @Test
    fun discoverModels_missingKeyReturnsExplicitFallbackAndEmptyOrMalformedLiveFails() = runTest {
        // 1. Missing key -> explicit non-remote fallback without hitting network
        val (emptyVault, noKeyProfile) = setupProfileAndVault(apiKey = null)
        val noNetProvider = AnthropicClaudeProvider(
            emptyVault,
            mockClient { error("Network must not be called when API key is missing") },
            Dispatchers.Unconfined,
        )
        val fallbackResult = noNetProvider.discoverModels(noKeyProfile)
        assertTrue(fallbackResult.isSuccess)
        val fallbackList = fallbackResult.getOrThrow()
        assertEquals(1, fallbackList.size)
        assertTrue(fallbackList.first().description.contains("not remotely discovered", ignoreCase = true))

        // 2. Empty live catalog returns Result.failure(MalformedResponse) so cached Room models are preserved
        val (vault, profile) = setupProfileAndVault()
        val emptyLiveProvider = AnthropicClaudeProvider(
            vault,
            mockClient { req -> buildResponse(req, 200, "application/json", """{"data":[],"has_more":false}""") },
            Dispatchers.Unconfined,
        )
        val emptyLiveResult = emptyLiveProvider.discoverModels(profile)
        assertTrue(emptyLiveResult.isFailure)
        assertTrue(emptyLiveResult.exceptionOrNull() is ProviderError.MalformedResponse)

        // 3. Malformed JSON returns Result.failure(MalformedResponse)
        val malformedProvider = AnthropicClaudeProvider(
            vault,
            mockClient { req -> buildResponse(req, 200, "application/json", """not-json""") },
            Dispatchers.Unconfined,
        )
        val malformedResult = malformedProvider.discoverModels(profile)
        assertTrue(malformedResult.isFailure)
        assertTrue(malformedResult.exceptionOrNull() is ProviderError.MalformedResponse)
    }

    @Test
    fun testConnection_verifiesLiveModelsEndpointAndMissingKeyFailure() = runTest {
        // 1. Missing key fails cleanly without network
        val (emptyVault, noKeyProfile) = setupProfileAndVault(apiKey = null)
        val noKeyProvider = AnthropicClaudeProvider(
            emptyVault,
            mockClient { error("Should not execute HTTP without API key") },
            Dispatchers.Unconfined,
        )
        val missingRes = noKeyProvider.testConnection(noKeyProfile)
        assertFalse(missingRes.success)
        assertFalse(missingRes.isSimulated)
        assertTrue(missingRes.headline.contains("API key", ignoreCase = true))

        // 2. Live connection test probes GET /v1/models?limit=20
        val (vault, profile) = setupProfileAndVault()
        var probedUrl: String? = null
        val liveProvider = AnthropicClaudeProvider(
            vault,
            mockClient { req ->
                probedUrl = req.url.toString()
                assertEquals(fakeAnthropicKey, req.header("x-api-key"))
                assertNull(req.header("Authorization"))
                assertEquals(AnthropicClaudeProvider.ANTHROPIC_API_VERSION, req.header("anthropic-version"))
                buildResponse(
                    req,
                    200,
                    "application/json",
                    """{"data":[{"id":"claude-sonnet-4-20250514","type":"model","display_name":"Claude Sonnet 4"}],"has_more":true}""",
                )
            },
            Dispatchers.Unconfined,
        )
        val okRes = liveProvider.testConnection(profile)
        assertTrue(okRes.success)
        assertFalse(okRes.isSimulated)
        assertEquals("https://api.anthropic.com/v1/models?limit=20", probedUrl)
        assertTrue(okRes.detail.contains("1+ Claude model"))
    }

    @Test
    fun httpErrorsAndNetworkFailures_normalizeCleanlyAndRedactStandardAndNonStandardKeys() = runTest {
        val nonStandardFakeKey = "custom_anthropic_secret_99887766"
        val cases = listOf(
            Triple(400, """{"type":"error","error":{"type":"invalid_request_error","message":"Bad parameter with key $nonStandardFakeKey"}}""", ProviderError.InvalidEndpointConfig::class.java),
            Triple(400, """{"type":"error","error":{"type":"invalid_request_error","message":"Your credit balance is too low to access the Anthropic API"}}""", ProviderError.InsufficientCredits::class.java),
            Triple(400, """{"type":"error","error":{"type":"invalid_request_error","message":"model: unknown-claude is invalid"}}""", ProviderError.UnsupportedModel::class.java),
            Triple(401, """{"type":"error","error":{"type":"authentication_error","message":"invalid x-api-key $fakeAnthropicKey"}}""", ProviderError.InvalidCredentials::class.java),
            Triple(402, """{"type":"error","error":{"type":"billing_error","message":"Billing limit reached"}}""", ProviderError.InsufficientCredits::class.java),
            Triple(403, """{"type":"error","error":{"type":"permission_error","message":"Forbidden for key $fakeAnthropicKey"}}""", ProviderError.InvalidCredentials::class.java),
            Triple(404, """{"type":"error","error":{"type":"not_found_error","message":"model: claude-missing not found"}}""", ProviderError.UnsupportedModel::class.java),
            Triple(413, """{"type":"error","error":{"type":"request_too_large","message":"Request exceeds maximum allowed bytes"}}""", ProviderError.InvalidEndpointConfig::class.java),
            Triple(429, """{"type":"error","error":{"type":"rate_limit_error","message":"Rate limit exceeded"}}""", ProviderError.RateLimited::class.java),
            Triple(500, """{"type":"error","error":{"type":"api_error","message":"Internal server error"}}""", ProviderError.ServerError::class.java),
            Triple(529, """{"type":"error","error":{"type":"overloaded_error","message":"Anthropic API is temporarily overloaded"}}""", ProviderError.ServerError::class.java),
        )

        for ((status, body, expectedClass) in cases) {
            val keyToUse = if (body.contains(nonStandardFakeKey)) nonStandardFakeKey else fakeAnthropicKey
            val (vault, profile) = setupProfileAndVault(apiKey = keyToUse)
            val headers = if (status == 429) mapOf("Retry-After" to "17") else emptyMap()
            val provider = AnthropicClaudeProvider(
                vault,
                mockClient { req -> buildResponse(req, status, "application/json", body, headers) },
                Dispatchers.Unconfined,
            )

            var caught: ProviderError? = null
            try {
                provider.streamChat(
                    profile = profile,
                    model = testModel(profile),
                    messages = listOf(ChatMessage(id = "u1", conversationId = "c1", role = MessageRole.USER, content = "Hi")),
                ).toList()
            } catch (e: ProviderError) {
                caught = e
            }

            assertNotNull("Expected error for HTTP $status", caught)
            assertTrue(
                "HTTP $status expected ${expectedClass.simpleName} but got ${caught!!::class.java.simpleName}",
                expectedClass.isInstance(caught),
            )
            assertFalse("Secret leaked in HTTP $status error message", caught.userMessage.contains(keyToUse))
            assertFalse("Fake key leaked in HTTP $status error message", caught.userMessage.contains(fakeAnthropicKey))
            if (status == 429) {
                assertTrue(caught.userMessage.contains("17"))
            }
            if (status == 529) {
                assertTrue(caught.userMessage.contains("529"))
            }
        }

        // SocketTimeoutException -> Timeout
        val (vault, profile) = setupProfileAndVault()
        val timeoutProvider = AnthropicClaudeProvider(
            vault,
            mockClient { throw SocketTimeoutException("read timed out") },
            Dispatchers.Unconfined,
        )
        var timeoutErr: ProviderError? = null
        try {
            timeoutProvider.streamChat(
                profile = profile,
                model = testModel(profile),
                messages = listOf(ChatMessage(id = "u1", conversationId = "c1", role = MessageRole.USER, content = "Hi")),
            ).toList()
        } catch (e: ProviderError) {
            timeoutErr = e
        }
        assertTrue(timeoutErr is ProviderError.Timeout)

        // IOException -> NetworkFailure
        val ioProvider = AnthropicClaudeProvider(
            vault,
            mockClient { throw IOException("connection reset") },
            Dispatchers.Unconfined,
        )
        var ioErr: ProviderError? = null
        try {
            ioProvider.streamChat(
                profile = profile,
                model = testModel(profile),
                messages = listOf(ChatMessage(id = "u1", conversationId = "c1", role = MessageRole.USER, content = "Hi")),
            ).toList()
        } catch (e: ProviderError) {
            ioErr = e
        }
        assertTrue(ioErr is ProviderError.NetworkFailure)
    }

    @Test
    fun redirects_blockCrossHostAndHttpsDowngrade_allowSameHostHttps() = runTest {
        val (vault, profile) = setupProfileAndVault()

        // 1. Cross-host redirect MUST be blocked on hop 1 without forwarding x-api-key
        val crossHostCount = AtomicInteger(0)
        val crossHostClient = mockClient { req ->
            crossHostCount.incrementAndGet()
            buildResponse(req, 302, "text/plain", "", mapOf("Location" to "https://evil.example.net/steal"))
        }
        val crossHostResult = AnthropicClaudeProvider(vault, crossHostClient, Dispatchers.Unconfined)
            .discoverModels(profile)
        assertTrue(crossHostResult.isFailure)
        assertTrue(crossHostResult.exceptionOrNull() is ProviderError.InvalidEndpointConfig)
        assertEquals(1, crossHostCount.get())

        // 2. HTTPS -> HTTP downgrade MUST be blocked on hop 1
        val downgradeCount = AtomicInteger(0)
        val downgradeClient = mockClient { req ->
            downgradeCount.incrementAndGet()
            buildResponse(req, 302, "text/plain", "", mapOf("Location" to "http://api.anthropic.com/v1/models"))
        }
        val downgradeResult = AnthropicClaudeProvider(vault, downgradeClient, Dispatchers.Unconfined)
            .discoverModels(profile)
        assertTrue(downgradeResult.isFailure)
        assertTrue(downgradeResult.exceptionOrNull() is ProviderError.InvalidEndpointConfig)
        assertEquals(1, downgradeCount.get())

        // 3. Same-host HTTPS redirect MUST succeed
        val sameHostCount = AtomicInteger(0)
        val sameHostClient = mockClient { req ->
            val attempt = sameHostCount.incrementAndGet()
            if (attempt == 1) {
                buildResponse(req, 307, "text/plain", "", mapOf("Location" to "https://api.anthropic.com/v1/models?limit=100&redir=1"))
            } else {
                buildResponse(
                    req,
                    200,
                    "application/json",
                    """{"data":[{"id":"claude-sonnet-4-20250514","type":"model","display_name":"Claude Sonnet 4"}],"has_more":false}""",
                )
            }
        }
        val sameHostResult = AnthropicClaudeProvider(vault, sameHostClient, Dispatchers.Unconfined)
            .discoverModels(profile)
        assertTrue(sameHostResult.isSuccess)
        assertEquals(2, sameHostCount.get())
    }
}
