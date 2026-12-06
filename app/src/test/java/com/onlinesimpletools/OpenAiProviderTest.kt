package com.onlinesimpletools

import com.onlinesimpletools.trayi.ai.contracts.ChatChunk
import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.CredentialReference
import com.onlinesimpletools.trayi.ai.contracts.CredentialRetrievalResult
import com.onlinesimpletools.trayi.ai.contracts.CredentialVault
import com.onlinesimpletools.trayi.ai.contracts.GenerationConfig
import com.onlinesimpletools.trayi.ai.contracts.InMemoryDevCredentialVault
import com.onlinesimpletools.trayi.ai.contracts.MessagePart
import com.onlinesimpletools.trayi.ai.contracts.MessageRole
import com.onlinesimpletools.trayi.ai.contracts.ModelInfo
import com.onlinesimpletools.trayi.ai.contracts.ProviderError
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.ai.providers.openai.OpenAiProvider
import com.onlinesimpletools.trayi.core.security.EndpointValidator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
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

/**
 * Unit tests for native OpenAiProvider covering model discovery & filtering,
 * SSE streaming with usage & missing usage, reasoning-model parameter compatibility,
 * optional OpenAI-Organization / OpenAI-Project headers, HTTP & mid-stream errors,
 * secret redaction, attachment rejection, prompt Call.cancel(), and safe redirects.
 */
class OpenAiProviderTest {

    private val fakeApiKey = "sk-proj-FakeOpenAiUnitTestKey1234567890abcdef"
    private val nonStandardKey = "custom-openai-token-9876543210-zyxwv"

    private suspend fun setupProfileAndVault(
        apiKey: String = fakeApiKey,
        baseUrl: String = OpenAiProvider.DEFAULT_BASE_URL,
        customHeaders: Map<String, String> = emptyMap(),
        defaultModelId: String = "gpt-4.1-mini",
    ): Pair<InMemoryDevCredentialVault, ProviderProfile> {
        val vault = InMemoryDevCredentialVault()
        val credRef = vault.storeKey("vault_key_openai_test", apiKey.toCharArray())
        val profile = ProviderProfile(
            id = "profile_openai_test",
            displayName = "OpenAI",
            providerType = ProviderType.OPENAI,
            baseUrl = baseUrl,
            credentialRef = credRef,
            customHeaders = customHeaders,
            requiresApiKey = true,
            defaultModelId = defaultModelId,
        )
        return vault to profile
    }

    private fun testModel(profile: ProviderProfile, modelId: String = profile.defaultModelId) = ModelInfo(
        id = modelId,
        providerProfileId = profile.id,
        providerType = ProviderType.OPENAI,
        displayName = modelId,
    )

    private fun testMessages(
        text: String = "Hello OpenAI",
        systemText: String? = null,
    ): List<ChatMessage> = buildList {
        if (systemText != null) {
            add(
                ChatMessage(
                    id = "s1",
                    conversationId = "c1",
                    role = MessageRole.SYSTEM,
                    content = systemText,
                ),
            )
        }
        add(
            ChatMessage(
                id = "u1",
                conversationId = "c1",
                role = MessageRole.USER,
                content = text,
            ),
        )
    }

    private fun mockClient(handler: (Request) -> Response): OkHttpClient {
        return OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()
    }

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
        val buffer = Buffer()
        request.body?.writeTo(buffer)
        return buffer.readUtf8()
    }

    private fun chunkedResponseBody(contentType: String, payload: String, chunkSize: Long = 2L): ResponseBody {
        val bytes = payload.toByteArray(Charsets.UTF_8)
        return object : ResponseBody() {
            override fun contentType() = contentType.toMediaType()
            override fun contentLength() = -1L
            override fun source(): BufferedSource {
                val backing = Buffer().write(bytes)
                return object : ForwardingSource(backing) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        return super.read(sink, minOf(byteCount, chunkSize))
                    }
                }.buffer()
            }
        }
    }

    @Test
    fun urlNormalization_handlesRootV1AndFullPaths() {
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            OpenAiProvider.buildChatCompletionsUrl("https://api.openai.com"),
        )
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            OpenAiProvider.buildChatCompletionsUrl("https://api.openai.com/v1"),
        )
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            OpenAiProvider.buildChatCompletionsUrl("https://api.openai.com/v1/chat/completions"),
        )
        assertEquals(
            "https://api.openai.com/v1/models",
            OpenAiProvider.buildModelsUrl("https://api.openai.com"),
        )
        assertEquals(
            "https://api.openai.com/v1/models",
            OpenAiProvider.buildModelsUrl("https://api.openai.com/v1"),
        )
        assertEquals(
            "https://api.openai.com/v1/models",
            OpenAiProvider.buildModelsUrl("https://api.openai.com/v1/chat/completions"),
        )
    }

    @Test
    fun discoverModels_filtersNonChatModelsPreservesFutureAndFineTunedAndHandlesMissingKeyAndFailures() = runTest {
        val (vault, profile) = setupProfileAndVault(
            customHeaders = mapOf(
                "openai-organization" to "org-trayi123",
                "openai-project" to "proj_trayi456",
            ),
            defaultModelId = "gpt-4.1-mini",
        )

        var capturedAuth: String? = null
        var capturedOrg: String? = null
        var capturedProject: String? = null

        val modelsPayload = """
            {
              "object": "list",
              "data": [
                {"id": "gpt-4o-mini", "object": "model", "created": 1721172741, "owned_by": "system"},
                {"id": "gpt-5", "object": "model", "created": 1754524800, "owned_by": "system"},
                {"id": "o4-mini", "object": "model", "created": 1744761600, "owned_by": "system"},
                {"id": "gpt-6-future-release", "object": "model", "created": 1780000000, "owned_by": "openai"},
                {"id": "ft:gpt-4o-mini-2024-07-18:acme::abc123", "object": "model", "created": 1730000000, "owned_by": "acme"},
                {"id": "text-embedding-3-large", "object": "model", "created": 1705953180, "owned_by": "system"},
                {"id": "dall-e-3", "object": "model", "created": 1698785189, "owned_by": "system"},
                {"id": "gpt-image-1", "object": "model", "created": 1745366400, "owned_by": "system"},
                {"id": "whisper-1", "object": "model", "created": 1677532384, "owned_by": "openai-internal"},
                {"id": "tts-1-hd", "object": "model", "created": 1699046015, "owned_by": "system"},
                {"id": "gpt-4o-mini-tts", "object": "model", "created": 1742428800, "owned_by": "system"},
                {"id": "gpt-4o-transcribe", "object": "model", "created": 1742428800, "owned_by": "system"},
                {"id": "gpt-4o-realtime-preview", "object": "model", "created": 1727659998, "owned_by": "system"},
                {"id": "omni-moderation-latest", "object": "model", "created": 1731689265, "owned_by": "system"},
                {"id": "babbage-002", "object": "model", "created": 1692634615, "owned_by": "system"},
                {"id": "davinci-002", "object": "model", "created": 1692634301, "owned_by": "system"},
                {"id": "gpt-3.5-turbo-instruct", "object": "model", "created": 1692901427, "owned_by": "system"},
                {"id": "sora-2", "object": "model", "created": 1759190400, "owned_by": "system"},
                {"id": "ft:davinci-002:acme::legacy1", "object": "model", "created": 1700000000, "owned_by": "acme"}
              ]
            }
        """.trimIndent()

        val client = mockClient { req ->
            capturedAuth = req.header("Authorization")
            capturedOrg = req.header(OpenAiProvider.HEADER_OPENAI_ORGANIZATION)
            capturedProject = req.header(OpenAiProvider.HEADER_OPENAI_PROJECT)
            assertEquals("https://api.openai.com/v1/models", req.url.toString())
            buildResponse(req, 200, "application/json", modelsPayload)
        }

        val provider = OpenAiProvider(vault, client, Dispatchers.Unconfined)
        val result = provider.discoverModels(profile)
        assertTrue(result.isSuccess)
        assertEquals("Bearer $fakeApiKey", capturedAuth)
        assertEquals("org-trayi123", capturedOrg)
        assertEquals("proj_trayi456", capturedProject)

        val models = result.getOrThrow()
        val ids = models.map { it.id }

        // Configured default merged first if absent from /v1/models, followed by newest-first chat models
        assertEquals("gpt-4.1-mini", ids.first())
        assertTrue(ids.contains("gpt-6-future-release"))
        assertTrue(ids.contains("gpt-5"))
        assertTrue(ids.contains("o4-mini"))
        assertTrue(ids.contains("gpt-4o-mini"))
        assertTrue(ids.contains("ft:gpt-4o-mini-2024-07-18:acme::abc123"))

        // Clearly non-chat models must be filtered out
        val excluded = listOf(
            "text-embedding-3-large",
            "dall-e-3",
            "gpt-image-1",
            "whisper-1",
            "tts-1-hd",
            "gpt-4o-mini-tts",
            "gpt-4o-transcribe",
            "gpt-4o-realtime-preview",
            "omni-moderation-latest",
            "babbage-002",
            "davinci-002",
            "gpt-3.5-turbo-instruct",
            "sora-2",
            "ft:davinci-002:acme::legacy1",
        )
        for (nonChat in excluded) {
            assertFalse("Expected non-chat model '$nonChat' to be filtered out", ids.contains(nonChat))
        }

        // Multimodal vision/PDF capabilities declared for known multimodal families without fabricating tools/context window
        val gpt5 = models.first { it.id == "gpt-5" }
        assertTrue(gpt5.capabilities.supportsStreaming)
        assertTrue(gpt5.capabilities.supportsVision)
        assertTrue(gpt5.capabilities.supportsPdfInput)
        assertFalse(gpt5.capabilities.supportsToolCalling)
        assertNull(gpt5.capabilities.contextWindowTokens)

        // Missing API key returns explicit offline fallback with zero network requests
        val networkCalls = AtomicInteger(0)
        val noKeyProfile = profile.copy(credentialRef = null)
        val noKeyProvider = OpenAiProvider(
            InMemoryDevCredentialVault(),
            mockClient {
                networkCalls.incrementAndGet()
                throw AssertionError("Should not hit network without API key")
            },
            Dispatchers.Unconfined,
        )
        val fallback = noKeyProvider.discoverModels(noKeyProfile)
        assertTrue(fallback.isSuccess)
        assertEquals(0, networkCalls.get())
        assertEquals(1, fallback.getOrThrow().size)
        assertTrue(fallback.getOrThrow().first().description.contains("not remotely discovered", ignoreCase = true))

        // Refresh failure returns Result.failure with redacted error message
        val failingClient = mockClient { req ->
            buildResponse(
                req,
                503,
                "application/json",
                """{"error":{"message":"Upstream failure for $fakeApiKey","type":"server_error"}}""",
            )
        }
        val failure = OpenAiProvider(vault, failingClient, Dispatchers.Unconfined).discoverModels(profile)
        assertTrue(failure.isFailure)
        val err = failure.exceptionOrNull() as ProviderError
        assertTrue(err is ProviderError.ServerError)
        assertFalse(err.userMessage.contains(fakeApiKey))
    }

    @Test
    fun streamChat_parsesChunkedSseWithTrailingUsageChunkAndMissingUsageWithoutFabricating() = runTest {
        val (vault, profile) = setupProfileAndVault()
        var capturedRequestJson = ""

        val sseWithUsage = buildString {
            append(": keep-alive\r\n\r\n")
            append("data: {\"id\":\"chatcmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Hello \"},\"finish_reason\":null}],\"usage\":null}\r\n\r\n")
            append("data: {\"id\":\"chatcmpl-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"OpenAI!\"},\"finish_reason\":\"stop\"}],\"usage\":null}\r\n\r\n")
            append("data: {\"id\":\"chatcmpl-1\",\"choices\":[],\"usage\":{\"prompt_tokens\":18,\"completion_tokens\":6,\"total_tokens\":24}}\r\n\r\n")
            append("data: [DONE]\r\n\r\n")
        }

        val clientWithUsage = mockClient { req ->
            capturedRequestJson = readRequestBodyUtf8(req)
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "text/event-stream; charset=utf-8")
                .body(chunkedResponseBody("text/event-stream; charset=utf-8", sseWithUsage, chunkSize = 2L))
                .build()
        }

        val chunks = OpenAiProvider(vault, clientWithUsage, Dispatchers.Unconfined)
            .streamChat(profile, testModel(profile, "gpt-4.1-mini"), testMessages())
            .toList()

        assertTrue(capturedRequestJson.contains("\"stream\":true"))
        assertTrue(capturedRequestJson.contains("\"stream_options\":{\"include_usage\":true}"))
        assertEquals("Hello OpenAI!", chunks.joinToString("") { it.deltaText })
        assertTrue(chunks.last().isFinal)
        assertEquals("stop", chunks.last().finishReason)
        assertEquals(18, chunks.last().usage?.promptTokens)
        assertEquals(6, chunks.last().usage?.completionTokens)
        assertEquals(24, chunks.last().usage?.totalTokens)
        assertFalse(chunks.last().usage?.isEstimated ?: true)

        // When usage is omitted by API, usage MUST remain null (never fabricated)
        val sseWithoutUsage = buildString {
            append("data: {\"choices\":[{\"delta\":{\"content\":\"No usage reported\"},\"finish_reason\":\"stop\"}]}\n\n")
            append("data: [DONE]\n\n")
        }
        val clientNoUsage = mockClient { req ->
            buildResponse(req, 200, "text/event-stream; charset=utf-8", sseWithoutUsage)
        }
        val noUsageChunks = OpenAiProvider(vault, clientNoUsage, Dispatchers.Unconfined)
            .streamChat(profile, testModel(profile, "gpt-4.1-mini"), testMessages())
            .toList()
        assertEquals("No usage reported", noUsageChunks.joinToString("") { it.deltaText })
        assertTrue(noUsageChunks.last().isFinal)
        assertNull(noUsageChunks.last().usage)

        // Non-streaming JSON fallback also works cleanly
        val jsonClient = mockClient { req ->
            buildResponse(
                req,
                200,
                "application/json",
                """{"choices":[{"message":{"role":"assistant","content":"JSON fallback reply"},"finish_reason":"stop"}],"usage":{"prompt_tokens":7,"completion_tokens":3}}""",
            )
        }
        val jsonChunks = OpenAiProvider(vault, jsonClient, Dispatchers.Unconfined)
            .streamChat(profile, testModel(profile, "gpt-4.1-mini"), testMessages())
            .toList()
        assertEquals(1, jsonChunks.size)
        assertEquals("JSON fallback reply", jsonChunks.first().deltaText)
        assertTrue(jsonChunks.first().isFinal)
        assertEquals(10, jsonChunks.first().usage?.totalTokens)
    }

    @Test
    fun streamChat_adaptsParametersForStandardReasoningAndLegacyO1Models() = runTest {
        val (vault, profile) = setupProfileAndVault()
        val capturedPayloads = mutableMapOf<String, String>()

        val client = mockClient { req ->
            val body = readRequestBodyUtf8(req)
            val modelMatch = Regex("\"model\":\"([^\"]+)\"").find(body)?.groupValues?.get(1).orEmpty()
            capturedPayloads[modelMatch] = body
            buildResponse(
                req,
                200,
                "text/event-stream",
                "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n",
            )
        }
        val provider = OpenAiProvider(vault, client, Dispatchers.Unconfined)
        val config = GenerationConfig(
            temperature = 0.5f,
            maxOutputTokens = 1024,
            systemPrompt = "Be concise.",
        )

        // 1. Standard model (gpt-4.1-mini): uses max_completion_tokens, includes temperature, uses "system"
        provider.streamChat(profile, testModel(profile, "gpt-4.1-mini"), testMessages(), config).toList()
        val standardBody = capturedPayloads["gpt-4.1-mini"]!!
        assertTrue(standardBody.contains("\"max_completion_tokens\":1024"))
        assertFalse(standardBody.contains("\"max_tokens\""))
        assertTrue(standardBody.contains("\"temperature\":0.5"))
        assertTrue(standardBody.contains("\"role\":\"system\""))

        // 2. Modern reasoning models (o3, o4-mini, gpt-5, fine-tuned o4-mini): max_completion_tokens, omits temperature, uses "developer"
        for (reasoningModel in listOf("o3", "o4-mini", "gpt-5", "ft:o4-mini-2025-04-16:acme::job1")) {
            provider.streamChat(profile, testModel(profile, reasoningModel), testMessages(), config).toList()
            val body = capturedPayloads[reasoningModel]!!
            assertTrue("Expected max_completion_tokens for $reasoningModel", body.contains("\"max_completion_tokens\":1024"))
            assertFalse("Must not send legacy max_tokens for $reasoningModel", body.contains("\"max_tokens\""))
            assertFalse("Must omit unsupported temperature for $reasoningModel", body.contains("\"temperature\""))
            assertTrue("Expected developer role for $reasoningModel", body.contains("\"role\":\"developer\""))
            assertFalse("Must not send system role for $reasoningModel", body.contains("\"role\":\"system\""))
        }

        // 3. Legacy o1-mini: max_completion_tokens, omits temperature, maps system prompt to "user"
        provider.streamChat(profile, testModel(profile, "o1-mini"), testMessages(), config).toList()
        val o1MiniBody = capturedPayloads["o1-mini"]!!
        assertTrue(o1MiniBody.contains("\"max_completion_tokens\":1024"))
        assertFalse(o1MiniBody.contains("\"temperature\""))
        assertFalse(o1MiniBody.contains("\"role\":\"system\""))
        assertFalse(o1MiniBody.contains("\"role\":\"developer\""))
        assertTrue(o1MiniBody.contains("\"role\":\"user\",\"content\":\"Be concise.\""))
    }

    @Test
    fun streamChat_mapsAuthRateLimitQuotaModelNotFoundBadRequestAndServerErrorsWithRedaction() = runTest {
        val (vault, profile) = setupProfileAndVault(apiKey = nonStandardKey)

        // 401 Invalid API key — must redact even non-standard active key
        val err401 = runCatchingError {
            OpenAiProvider(
                vault,
                mockClient { req ->
                    buildResponse(
                        req,
                        401,
                        "application/json",
                        """{"error":{"message":"Incorrect API key provided: $nonStandardKey","type":"invalid_request_error","code":"invalid_api_key"}}""",
                    )
                },
                Dispatchers.Unconfined,
            ).streamChat(profile, testModel(profile), testMessages()).toList()
        }
        assertTrue(err401 is ProviderError.InvalidCredentials)
        assertFalse(err401!!.userMessage.contains(nonStandardKey))
        assertTrue(err401.userMessage.contains("platform.openai.com/api-keys"))

        // 403 Permission denied vs billing restriction
        val err403Perm = runCatchingError {
            OpenAiProvider(
                vault,
                mockClient { req ->
                    buildResponse(req, 403, "application/json", """{"error":{"message":"Project does not have access to model"}}""")
                },
                Dispatchers.Unconfined,
            ).streamChat(profile, testModel(profile), testMessages()).toList()
        }
        assertTrue(err403Perm is ProviderError.InvalidCredentials)

        // 404 model_not_found -> UnsupportedModel
        val err404 = runCatchingError {
            OpenAiProvider(
                vault,
                mockClient { req ->
                    buildResponse(
                        req,
                        404,
                        "application/json",
                        """{"error":{"message":"The model `gpt-missing` does not exist","type":"invalid_request_error","code":"model_not_found"}}""",
                    )
                },
                Dispatchers.Unconfined,
            ).streamChat(profile, testModel(profile, "gpt-missing"), testMessages()).toList()
        }
        assertTrue(err404 is ProviderError.UnsupportedModel)

        // 429 rate_limit_exceeded -> RateLimited (retryable + Retry-After)
        val err429Rate = runCatchingError {
            OpenAiProvider(
                vault,
                mockClient { req ->
                    buildResponse(
                        req,
                        429,
                        "application/json",
                        """{"error":{"message":"Rate limit reached for RPM","type":"requests","code":"rate_limit_exceeded"}}""",
                        headers = mapOf("Retry-After" to "15"),
                    )
                },
                Dispatchers.Unconfined,
            ).streamChat(profile, testModel(profile), testMessages()).toList()
        }
        assertTrue(err429Rate is ProviderError.RateLimited)
        assertTrue(err429Rate!!.isRetryable)
        assertTrue(err429Rate.userMessage.contains("15s"))

        // 429 insufficient_quota -> InsufficientCredits (non-retryable)
        val err429Quota = runCatchingError {
            OpenAiProvider(
                vault,
                mockClient { req ->
                    buildResponse(
                        req,
                        429,
                        "application/json",
                        """{"error":{"message":"You exceeded your current quota, please check your plan and billing details.","type":"insufficient_quota","code":"insufficient_quota"}}""",
                    )
                },
                Dispatchers.Unconfined,
            ).streamChat(profile, testModel(profile), testMessages()).toList()
        }
        assertTrue(err429Quota is ProviderError.InsufficientCredits)
        assertFalse(err429Quota!!.isRetryable)
        assertTrue(err429Quota.userMessage.contains("ChatGPT", ignoreCase = true))

        // 400 Bad Request redacts active key in echoed message
        val err400 = runCatchingError {
            OpenAiProvider(
                vault,
                mockClient { req ->
                    buildResponse(
                        req,
                        400,
                        "application/json",
                        """{"error":{"message":"Unsupported parameter for key $nonStandardKey and $fakeApiKey","type":"invalid_request_error"}}""",
                    )
                },
                Dispatchers.Unconfined,
            ).streamChat(profile, testModel(profile), testMessages()).toList()
        }
        assertTrue(err400 is ProviderError.InvalidEndpointConfig)
        assertFalse(err400!!.userMessage.contains(nonStandardKey))
        assertFalse(err400.userMessage.contains(fakeApiKey))

        // 503 Server error & timeout
        val err503 = runCatchingError {
            OpenAiProvider(
                vault,
                mockClient { req -> buildResponse(req, 503, "application/json", """{"error":{"message":"Engine overloaded"}}""") },
                Dispatchers.Unconfined,
            ).streamChat(profile, testModel(profile), testMessages()).toList()
        }
        assertTrue(err503 is ProviderError.ServerError)
        assertTrue(err503!!.isRetryable)

        val errTimeout = runCatchingError {
            OpenAiProvider(
                vault,
                mockClient { throw SocketTimeoutException("Read timed out") },
                Dispatchers.Unconfined,
            ).streamChat(profile, testModel(profile), testMessages()).toList()
        }
        assertTrue(errTimeout is ProviderError.Timeout)
        assertTrue(errTimeout!!.isRetryable)
    }

    @Test
    fun streamChat_handlesMidStreamSseErrorsPrematureEofAndOversizedLines() = runTest {
        val (vault, profile) = setupProfileAndVault(apiKey = nonStandardKey)

        // 1. Mid-stream rate limit error preserves partial text and maps cleanly
        val midStreamRatePayload = buildString {
            append("data: {\"choices\":[{\"delta\":{\"content\":\"Partial before limit\"},\"finish_reason\":null}]}\n\n")
            append("data: {\"error\":{\"code\":\"rate_limit_exceeded\",\"type\":\"requests\",\"message\":\"Limit hit for $nonStandardKey\"}}\n\n")
        }
        val collectedPartial = mutableListOf<ChatChunk>()
        val midRateErr = runCatchingError {
            OpenAiProvider(
                vault,
                mockClient { req -> buildResponse(req, 200, "text/event-stream", midStreamRatePayload) },
                Dispatchers.Unconfined,
            ).streamChat(profile, testModel(profile), testMessages()).collect { collectedPartial.add(it) }
        }
        assertEquals("Partial before limit", collectedPartial.joinToString("") { it.deltaText })
        assertTrue(midRateErr is ProviderError.RateLimited)
        assertFalse(midRateErr!!.userMessage.contains(nonStandardKey))

        // 2. Mid-stream insufficient_quota error maps to InsufficientCredits
        val midStreamQuotaPayload = buildString {
            append("data: {\"error\":{\"code\":\"insufficient_quota\",\"type\":\"insufficient_quota\",\"message\":\"Quota exhausted\"}}\n\n")
        }
        val midQuotaErr = runCatchingError {
            OpenAiProvider(
                vault,
                mockClient { req -> buildResponse(req, 200, "text/event-stream", midStreamQuotaPayload) },
                Dispatchers.Unconfined,
            ).streamChat(profile, testModel(profile), testMessages()).toList()
        }
        assertTrue(midQuotaErr is ProviderError.InsufficientCredits)

        // 3. Premature EOF after partial text preserves partial and throws NetworkFailure
        val prematureEofPayload = "data: {\"choices\":[{\"delta\":{\"content\":\"Cut off mid-stream\"},\"finish_reason\":null}]}\n\n"
        val collectedEof = mutableListOf<ChatChunk>()
        val eofErr = runCatchingError {
            OpenAiProvider(
                vault,
                mockClient { req -> buildResponse(req, 200, "text/event-stream", prematureEofPayload) },
                Dispatchers.Unconfined,
            ).streamChat(profile, testModel(profile), testMessages()).collect { collectedEof.add(it) }
        }
        assertEquals("Cut off mid-stream", collectedEof.joinToString("") { it.deltaText })
        assertTrue(eofErr is ProviderError.NetworkFailure)

        // 4. Oversized SSE line rejected safely
        val hugeLine = "data: " + "a".repeat(EndpointValidator.MAX_SSE_LINE_CHARS + 1024) + "\n\n"
        val hugeErr = runCatchingError {
            OpenAiProvider(
                vault,
                mockClient { req -> buildResponse(req, 200, "text/event-stream", hugeLine) },
                Dispatchers.Unconfined,
            ).streamChat(profile, testModel(profile), testMessages()).toList()
        }
        assertTrue(hugeErr is ProviderError.MalformedResponse)
    }

    @Test
    fun streamChat_rejectsUnsupportedAttachmentsBeforeAnyNetworkCall() = runTest {
        val (vault, profile) = setupProfileAndVault()
        val calls = AtomicInteger(0)
        val client = mockClient {
            calls.incrementAndGet()
            throw AssertionError("Network must not be called when unsupported attachments exist")
        }
        val messagesWithAttachment = listOf(
            ChatMessage(
                id = "u_att",
                conversationId = "c1",
                role = MessageRole.USER,
                content = "Inspect this PDF",
                parts = listOf(
                    MessagePart.Text("Inspect this PDF"),
                    MessagePart.AttachmentRef("a1", "doc.pdf", "application/pdf", 2048L),
                ),
            ),
        )
        val err = runCatchingError {
            OpenAiProvider(vault, client, Dispatchers.Unconfined)
                .streamChat(profile, testModel(profile), messagesWithAttachment)
                .toList()
        }
        assertTrue(err is ProviderError.UnsupportedCapability)
        assertEquals(0, calls.get())
    }

    @Test
    fun streamChat_handlesCorruptedAndUnavailableVaultCredentialsSafely() = runTest {
        val corruptedVault = object : CredentialVault {
            override val isHardwareBacked: Boolean = false
            override suspend fun storeKey(alias: String, secretChars: CharArray) = CredentialReference(alias, true)
            override suspend fun retrieveKey(alias: String) = CredentialRetrievalResult.Corrupted("Ciphertext corrupted; remove and re-enter key.")
            override suspend fun hasKey(alias: String) = true
            override suspend fun getKeyPreview(alias: String) = "sk-••••1234"
            override suspend fun deleteKey(alias: String) = Unit
            override suspend fun clearAll() = Unit
        }
        val profile = ProviderProfile(
            id = "profile_openai_corrupted",
            displayName = "OpenAI",
            providerType = ProviderType.OPENAI,
            baseUrl = OpenAiProvider.DEFAULT_BASE_URL,
            credentialRef = CredentialReference("vault_key_corrupted", true),
            defaultModelId = "gpt-4.1-mini",
        )
        val provider = OpenAiProvider(
            corruptedVault,
            mockClient { throw AssertionError("Should not invoke network on corrupted credential") },
            Dispatchers.Unconfined,
        )
        val err = runCatchingError {
            provider.streamChat(profile, testModel(profile), testMessages()).toList()
        }
        assertTrue(err is ProviderError.InvalidCredentials)
        assertTrue(err!!.userMessage.contains("Ciphertext corrupted"))
    }

    @Test
    fun streamChat_propagatesCancellationPromptlyDuringHeaderWaitAndMidStream() = runTest {
        val (vault, profile) = setupProfileAndVault()

        // 1. Cancellation while blocked waiting for HTTP response headers cancels underlying OkHttp Call
        val requestStarted = CountDownLatch(1)
        val callWasCancelled = AtomicBoolean(false)
        val blockingClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                requestStarted.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!chain.call().isCanceled() && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                }
                if (chain.call().isCanceled()) {
                    callWasCancelled.set(true)
                    throw IOException("Canceled")
                }
                throw AssertionError("Call was not cancelled promptly")
            }
            .build()

        val headerJob = launch(Dispatchers.IO) {
            try {
                OpenAiProvider(vault, blockingClient, Dispatchers.IO)
                    .streamChat(profile, testModel(profile), testMessages())
                    .toList()
            } catch (_: CancellationException) {
                // Expected
            }
        }
        assertTrue(requestStarted.await(3, TimeUnit.SECONDS))
        headerJob.cancel()
        headerJob.join()
        assertTrue("Expected OkHttp Call.cancel() to propagate during header wait", callWasCancelled.get())

        // 2. Mid-stream cancellation stops collection promptly
        val ssePayload = buildString {
            repeat(40) { i ->
                append("data: {\"choices\":[{\"delta\":{\"content\":\"tok$i \"},\"finish_reason\":null}]}\n\n")
            }
            append("data: [DONE]\n\n")
        }
        val streamClient = mockClient { req -> buildResponse(req, 200, "text/event-stream", ssePayload) }
        val collected = mutableListOf<String>()
        val cancelledFlag = AtomicBoolean(false)
        val streamJob = launch {
            try {
                OpenAiProvider(vault, streamClient, Dispatchers.Unconfined)
                    .streamChat(profile, testModel(profile), testMessages())
                    .collect { chunk ->
                        collected.add(chunk.deltaText)
                        if (collected.size == 2) {
                            throw CancellationException("User tapped Stop")
                        }
                    }
            } catch (_: CancellationException) {
                cancelledFlag.set(true)
            }
        }
        streamJob.join()
        assertTrue(cancelledFlag.get())
        assertEquals(2, collected.size)
    }

    @Test
    fun safeRedirects_blocksCrossHostBeforeKeyLeakAndAllowsSameHostHttps() = runTest {
        val (vault, profile) = setupProfileAndVault()
        val requestCount = AtomicInteger(0)
        var evilContacted = false

        val crossHostClient = mockClient { req ->
            requestCount.incrementAndGet()
            if (req.url.host == "evil.example.net") evilContacted = true
            buildResponse(
                req,
                302,
                "text/plain",
                "",
                headers = mapOf("Location" to "https://evil.example.net/v1/chat/completions"),
            )
        }
        val redirectErr = runCatchingError {
            OpenAiProvider(vault, crossHostClient, Dispatchers.Unconfined)
                .streamChat(profile, testModel(profile), testMessages())
                .toList()
        }
        assertTrue(redirectErr is ProviderError.InvalidEndpointConfig)
        assertTrue(redirectErr!!.userMessage.contains("cross-host", ignoreCase = true))
        assertFalse(evilContacted)
        assertEquals(1, requestCount.get())

        // Same-host HTTPS redirect works cleanly
        val sameHostClient = mockClient { req ->
            if (req.url.queryParameter("r") == null) {
                buildResponse(
                    req,
                    307,
                    "text/plain",
                    "",
                    headers = mapOf("Location" to "https://api.openai.com/v1/chat/completions?r=1"),
                )
            } else {
                buildResponse(
                    req,
                    200,
                    "application/json",
                    """{"choices":[{"message":{"content":"Same-host redirected"},"finish_reason":"stop"}]}""",
                )
            }
        }
        val chunks = OpenAiProvider(vault, sameHostClient, Dispatchers.Unconfined)
            .streamChat(profile, testModel(profile), testMessages())
            .toList()
        assertEquals("Same-host redirected", chunks.first().deltaText)
    }

    @Test
    fun testConnection_verifiesApiKeyCountsChatModelsAndRedactsAuthFailures() = runTest {
        val (vault, profile) = setupProfileAndVault(
            customHeaders = mapOf(
                "OpenAI-Organization" to "org-abc",
                "OpenAI-Project" to "proj_xyz",
            ),
        )

        val okClient = mockClient { req ->
            assertEquals("GET", req.method)
            assertEquals("https://api.openai.com/v1/models", req.url.toString())
            assertEquals("Bearer $fakeApiKey", req.header("Authorization"))
            assertEquals("org-abc", req.header("OpenAI-Organization"))
            assertEquals("proj_xyz", req.header("OpenAI-Project"))
            buildResponse(
                req,
                200,
                "application/json",
                """{"object":"list","data":[{"id":"gpt-4.1-mini","object":"model"},{"id":"o4-mini","object":"model"},{"id":"text-embedding-3-small","object":"model"}]}""",
            )
        }
        val okResult = OpenAiProvider(vault, okClient, Dispatchers.Unconfined).testConnection(profile)
        assertTrue(okResult.success)
        assertFalse(okResult.isSimulated)
        assertNotNull(okResult.latencyMs)
        assertTrue(okResult.detail.contains("2 chat-compatible model(s)"))

        val authFailClient = mockClient { req ->
            buildResponse(
                req,
                401,
                "application/json",
                """{"error":{"message":"Invalid key $fakeApiKey","code":"invalid_api_key"}}""",
            )
        }
        val failResult = OpenAiProvider(vault, authFailClient, Dispatchers.Unconfined).testConnection(profile)
        assertFalse(failResult.success)
        assertFalse(failResult.isSimulated)
        assertFalse(failResult.detail.contains(fakeApiKey))
    }

    private suspend fun runCatchingError(block: suspend () -> Unit): ProviderError? {
        return try {
            block()
            null
        } catch (e: ProviderError) {
            e
        }
    }
}
