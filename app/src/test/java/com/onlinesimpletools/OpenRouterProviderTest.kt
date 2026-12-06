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
import com.onlinesimpletools.trayi.ai.providers.openrouter.OpenRouterProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
import okio.Source
import okio.Timeout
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Comprehensive unit tests for OpenRouterProvider using mocked OkHttp interceptors.
 * All credentials are synthetic placeholders; zero live network calls are performed.
 */
class OpenRouterProviderTest {

    private val fakeKey = "sk-or-v1-FakeOpenRouterTestKey9876543210abcdef123456"

    private fun buildClient(handler: (Request) -> Response): OkHttpClient =
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()

    private fun response(
        request: Request,
        code: Int,
        body: String,
        contentType: String = "application/json; charset=utf-8",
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

    private suspend fun setupProfileAndVault(
        baseUrl: String = OpenRouterProvider.DEFAULT_BASE_URL,
        customHeaders: Map<String, String> = emptyMap(),
        apiKey: String? = fakeKey,
    ): Pair<InMemoryDevCredentialVault, ProviderProfile> {
        val vault = InMemoryDevCredentialVault()
        val alias = "vault_key_openrouter_test"
        val credRef = if (apiKey != null) {
            vault.storeKey(alias, apiKey.toCharArray())
        } else {
            null
        }
        val profile = ProviderProfile(
            id = "profile_openrouter_test",
            displayName = "OpenRouter",
            providerType = ProviderType.OPENROUTER,
            baseUrl = baseUrl,
            credentialRef = credRef,
            customHeaders = customHeaders,
            defaultModelId = "openai/gpt-4o-mini",
            requiresApiKey = true,
        )
        return vault to profile
    }

    private fun sampleModel(id: String = "anthropic/claude-3.5-sonnet"): ModelInfo = ModelInfo(
        id = id,
        providerProfileId = "profile_openrouter_test",
        providerType = ProviderType.OPENROUTER,
        displayName = "Anthropic: Claude 3.5 Sonnet",
    )

    private fun readRequestBody(request: Request): String {
        val buffer = Buffer()
        request.body?.writeTo(buffer)
        return buffer.readUtf8()
    }

    @Test
    fun streamChat_sendsExpectedEndpointBearerAuthDefaultTitleAndPreservesModelId() = runTest {
        val capturedRequest = AtomicReference<Request?>()
        val capturedBody = AtomicReference<String>()
        val (vault, profile) = setupProfileAndVault()

        val client = buildClient { req ->
            capturedRequest.set(req)
            capturedBody.set(readRequestBody(req))
            val sse = buildString {
                append(": OPENROUTER PROCESSING\n\n")
                append("data: {\"id\":\"gen-1\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"Hello \"}}]}\n\n")
                append("data: {\"id\":\"gen-1\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"OpenRouter!\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":4,\"total_tokens\":15}}\n\n")
                append("data: [DONE]\n\n")
            }
            response(req, 200, sse, contentType = "text/event-stream; charset=utf-8")
        }

        val provider = OpenRouterProvider(vault, client)
        val chunks = provider.streamChat(
            profile = profile,
            model = sampleModel("anthropic/claude-3.5-sonnet"),
            messages = listOf(
                ChatMessage("u1", "c1", MessageRole.USER, "Hi there"),
                ChatMessage("a1", "c1", MessageRole.ASSISTANT, "Hello!", status = MessageStatus.COMPLETED),
                ChatMessage("u2", "c1", MessageRole.USER, "Explain SSE"),
            ),
            config = GenerationConfig(
                systemPrompt = "Be concise.",
                temperature = 0.4f,
                maxOutputTokens = 256,
            ),
        ).toList()

        val req = capturedRequest.get()!!
        assertEquals("POST", req.method)
        assertEquals("https://openrouter.ai/api/v1/chat/completions", req.url.toString())
        assertEquals("Bearer $fakeKey", req.header("Authorization"))
        assertEquals("Trayi", req.header(OpenRouterProvider.OPENROUTER_TITLE_HEADER))
        assertNull("HTTP-Referer must be omitted unless explicitly user-configured", req.header("HTTP-Referer"))
        assertTrue(req.body?.contentType()?.toString().orEmpty().startsWith("application/json"))
        assertFalse(req.url.toString().contains(fakeKey))

        val bodyJson = capturedBody.get()
        assertTrue(bodyJson.contains("\"model\":\"anthropic/claude-3.5-sonnet\""))
        assertTrue(bodyJson.contains("\"stream\":true"))
        assertTrue(bodyJson.contains("\"role\":\"system\",\"content\":\"Be concise.\""))
        assertTrue(bodyJson.contains("\"role\":\"user\",\"content\":\"Explain SSE\""))
        assertTrue(bodyJson.contains("\"max_tokens\":256"))

        val combined = chunks.joinToString("") { it.deltaText }
        assertEquals("Hello OpenRouter!", combined)
        assertTrue(chunks.last().isFinal)
        assertEquals("stop", chunks.last().finishReason)
        assertEquals(11, chunks.last().usage?.promptTokens)
        assertEquals(4, chunks.last().usage?.completionTokens)
        assertEquals(15, chunks.last().usage?.totalTokens)
        assertFalse(chunks.last().usage!!.isEstimated)
    }

    @Test
    fun streamChat_forwardsOptionalHttpRefererAndCustomTitleWhileRejectingProtectedHeaders() = runTest {
        val capturedRequest = AtomicReference<Request?>()
        val (vault, profile) = setupProfileAndVault(
            customHeaders = mapOf(
                "HTTP-Referer" to "https://my-app.example.org",
                "X-OpenRouter-Title" to "Custom Trayi Client",
            ),
        )

        val client = buildClient { req ->
            capturedRequest.set(req)
            val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"OK\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
            response(req, 200, sse, contentType = "text/event-stream")
        }
        val provider = OpenRouterProvider(vault, client)
        val chunks = provider.streamChat(
            profile = profile,
            model = sampleModel(),
            messages = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Ping")),
        ).toList()

        assertEquals("OK", chunks.joinToString("") { it.deltaText })
        val req = capturedRequest.get()!!
        assertEquals("https://my-app.example.org", req.header("HTTP-Referer"))
        assertEquals("Custom Trayi Client", req.header("X-OpenRouter-Title"))

        // Protected headers must be rejected before any network call
        val protectedCases = listOf(
            "Authorization" to "Bearer evil",
            "Host" to "evil.example.com",
            "Cookie" to "sid=1",
            "Content-Type" to "text/plain",
            "x-api-key" to "evil",
            "x-goog-api-key" to "evil",
            "anthropic-version" to "2023-06-01",
            "anthropic-beta" to "beta-1",
        )
        val networkCalls = AtomicInteger(0)
        val countingClient = buildClient { req ->
            networkCalls.incrementAndGet()
            response(req, 200, "{}")
        }
        val strictProvider = OpenRouterProvider(vault, countingClient)
        for ((name, value) in protectedCases) {
            val badProfile = profile.copy(customHeaders = mapOf(name to value))
            var error: ProviderError? = null
            try {
                strictProvider.streamChat(
                    profile = badProfile,
                    model = sampleModel(),
                    messages = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Hello")),
                ).toList()
            } catch (e: ProviderError) {
                error = e
            }
            assertTrue("Expected InvalidEndpointConfig for header $name", error is ProviderError.InvalidEndpointConfig)
        }
        assertEquals(0, networkCalls.get())
    }

    @Test
    fun urlNormalization_handlesBareHostApiV1AndChatCompletionsSuffixes() = runTest {
        val capturedUrls = mutableListOf<String>()
        val client = buildClient { req ->
            capturedUrls.add(req.url.toString())
            when {
                req.url.encodedPath.endsWith("/auth/key") ->
                    response(req, 200, """{"data":{"label":"my-key","is_free_tier":false}}""")
                req.url.encodedPath.endsWith("/models") ->
                    response(req, 200, """{"data":[{"id":"openrouter/auto","name":"Auto Router"}]}""")
                else ->
                    response(
                        req,
                        200,
                        "data: {\"choices\":[{\"delta\":{\"content\":\"Hi\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n",
                        contentType = "text/event-stream",
                    )
            }
        }

        val variants = listOf(
            "https://openrouter.ai",
            "https://openrouter.ai/api/v1/",
            "https://openrouter.ai/api/v1/chat/completions",
        )
        for (variant in variants) {
            capturedUrls.clear()
            val (vault, profile) = setupProfileAndVault(baseUrl = variant)
            val provider = OpenRouterProvider(vault, client)

            assertTrue(provider.testConnection(profile).success)
            assertTrue(provider.discoverModels(profile).isSuccess)
            provider.streamChat(
                profile = profile,
                model = sampleModel("openrouter/auto"),
                messages = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Test")),
            ).toList()

            assertEquals(
                listOf(
                    "https://openrouter.ai/api/v1/auth/key",
                    "https://openrouter.ai/api/v1/models",
                    "https://openrouter.ai/api/v1/chat/completions",
                ),
                capturedUrls,
            )
        }
    }

    @Test
    fun streamChat_rejectsUnsupportedAttachmentsWithoutNetworkCall() = runTest {
        val calls = AtomicInteger(0)
        val (vault, profile) = setupProfileAndVault()
        val client = buildClient { req ->
            calls.incrementAndGet()
            response(req, 200, "{}")
        }
        val provider = OpenRouterProvider(vault, client)

        var caught: ProviderError? = null
        try {
            provider.streamChat(
                profile = profile,
                model = sampleModel(),
                messages = listOf(
                    ChatMessage(
                        id = "u_img",
                        conversationId = "c1",
                        role = MessageRole.USER,
                        content = "What is in this photo?",
                        parts = listOf(
                            MessagePart.Text("What is in this photo?"),
                            MessagePart.AttachmentRef("att-1", "image/png", "photo.png", 1024L),
                        ),
                    ),
                ),
            ).toList()
        } catch (e: ProviderError) {
            caught = e
        }
        assertTrue(caught is ProviderError.UnsupportedCapability)
        assertEquals(0, calls.get())
    }

    @Test
    fun discoverModels_parsesModelsCapabilitiesPricingAndIgnoresUnexpectedFields() = runTest {
        val (vault, profile) = setupProfileAndVault()
        val modelsJson = """
            {
              "data": [
                {
                  "id": "anthropic/claude-3.5-sonnet",
                  "canonical_slug": "anthropic/claude-3.5-sonnet-20241022",
                  "name": "Anthropic: Claude 3.5 Sonnet",
                  "description": "Balanced intelligence and speed.",
                  "context_length": 200000,
                  "architecture": {
                    "modality": "text+image->text",
                    "input_modalities": ["text", "image"],
                    "output_modalities": ["text"],
                    "tokenizer": "Claude"
                  },
                  "pricing": {
                    "prompt": "0.000003",
                    "completion": "0.000015",
                    "request": "0"
                  },
                  "supported_parameters": ["max_tokens", "temperature", "tools", "tool_choice"],
                  "per_request_limits": null,
                  "future_unknown_nested": {"a": [1, 2, 3]}
                },
                {
                  "id": "meta-llama/llama-3.1-8b-instruct:free",
                  "name": "Meta: Llama 3.1 8B Instruct (free)",
                  "context_length": 131072,
                  "architecture": {
                    "input_modalities": ["text"],
                    "output_modalities": ["text"]
                  },
                  "pricing": {
                    "prompt": "0",
                    "completion": "0"
                  },
                  "supported_parameters": ["temperature", "top_p"]
                }
              ]
            }
        """.trimIndent()

        val client = buildClient { req ->
            assertEquals("GET", req.method)
            assertEquals("https://openrouter.ai/api/v1/models", req.url.toString())
            assertEquals("Bearer $fakeKey", req.header("Authorization"))
            response(req, 200, modelsJson)
        }

        val provider = OpenRouterProvider(vault, client)
        val result = provider.discoverModels(profile)
        assertTrue(result.isSuccess)
        val models = result.getOrThrow()
        assertEquals(3, models.size)
        assertTrue(models.any { it.id == "openai/gpt-4o-mini" })

        val claude = models.first { it.id == "anthropic/claude-3.5-sonnet" }
        assertEquals("Anthropic: Claude 3.5 Sonnet", claude.displayName)
        assertEquals(200_000, claude.capabilities.contextWindowTokens)
        assertTrue(claude.capabilities.supportsVision)
        assertTrue(claude.capabilities.supportsToolCalling)
        assertTrue(claude.capabilities.supportsStreaming)
        assertTrue(claude.description.contains("$3.00/1M in"))
        assertTrue(claude.description.contains("$15.00/1M out"))

        val llama = models.first { it.id == "meta-llama/llama-3.1-8b-instruct:free" }
        assertEquals(131_072, llama.capabilities.contextWindowTokens)
        assertFalse(llama.capabilities.supportsVision)
        assertFalse(llama.capabilities.supportsToolCalling)
        assertTrue(llama.description.contains("$0/1M tokens"))
    }

    @Test
    fun discoverModels_handlesMissingKeyEmptyPayloadMalformedJsonAndOversizedBody() = runTest {
        // 1. Missing key -> explicit fallback without network call
        val calls = AtomicInteger(0)
        val (emptyVault, noKeyProfile) = setupProfileAndVault(apiKey = null)
        val noNetClient = buildClient { req ->
            calls.incrementAndGet()
            response(req, 200, "{}")
        }
        val fallbackResult = OpenRouterProvider(emptyVault, noNetClient).discoverModels(noKeyProfile)
        assertTrue(fallbackResult.isSuccess)
        assertEquals(0, calls.get())
        assertEquals(1, fallbackResult.getOrThrow().size)
        assertTrue(fallbackResult.getOrThrow().first().description.contains("Fallback", ignoreCase = true))

        // 2. Empty models list -> failure (preserves cached models)
        val (vault, profile) = setupProfileAndVault()
        val emptyDataClient = buildClient { req -> response(req, 200, """{"data":[]}""") }
        val emptyRes = OpenRouterProvider(vault, emptyDataClient).discoverModels(profile)
        assertTrue(emptyRes.isFailure)
        assertTrue(emptyRes.exceptionOrNull() is ProviderError.MalformedResponse)

        // 3. Malformed JSON -> failure
        val malformedClient = buildClient { req -> response(req, 200, "{not-valid-json") }
        val malformedRes = OpenRouterProvider(vault, malformedClient).discoverModels(profile)
        assertTrue(malformedRes.isFailure)
        assertTrue(malformedRes.exceptionOrNull() is ProviderError.MalformedResponse)

        // 4. Oversized models response -> bounded failure
        val largeJson = """{"data":[{"id":"x/model","description":"${"a".repeat(2048)}"}]}"""
        val oversizedClient = buildClient { req -> response(req, 200, largeJson) }
        val boundedProvider = OpenRouterProvider(
            credentialVault = vault,
            httpClient = oversizedClient,
            maxModelsResponseBytes = 256L,
        )
        val oversizedRes = boundedProvider.discoverModels(profile)
        assertTrue(oversizedRes.isFailure)
        assertTrue(oversizedRes.exceptionOrNull() is ProviderError.MalformedResponse)
    }

    @Test
    fun testConnection_verifiesAuthKeyEndpointHandlesMissingKeyAnd401() = runTest {
        // Missing key makes zero network calls
        val networkCalls = AtomicInteger(0)
        val (emptyVault, noKeyProfile) = setupProfileAndVault(apiKey = null)
        val clientNoNet = buildClient { req ->
            networkCalls.incrementAndGet()
            response(req, 200, "{}")
        }
        val missingRes = OpenRouterProvider(emptyVault, clientNoNet).testConnection(noKeyProfile)
        assertFalse(missingRes.success)
        assertEquals(0, networkCalls.get())
        assertTrue(missingRes.headline.contains("API key", ignoreCase = true))

        // Valid key calls GET /api/v1/auth/key
        val (vault, profile) = setupProfileAndVault()
        val okClient = buildClient { req ->
            assertEquals("GET", req.method)
            assertEquals("https://openrouter.ai/api/v1/auth/key", req.url.toString())
            assertEquals("Bearer $fakeKey", req.header("Authorization"))
            response(req, 200, """{"data":{"label":"sk-or-v1-abc...","is_free_tier":true}}""")
        }
        val okRes = OpenRouterProvider(vault, okClient).testConnection(profile)
        assertTrue(okRes.success)
        assertFalse(okRes.isSimulated)
        assertTrue(okRes.detail.contains("free-tier", ignoreCase = true))

        // 401 unauthorized key
        val unauthClient = buildClient { req ->
            response(req, 401, """{"error":{"code":401,"message":"Invalid key $fakeKey"}}""")
        }
        val unauthRes = OpenRouterProvider(vault, unauthClient).testConnection(profile)
        assertFalse(unauthRes.success)
        assertFalse(unauthRes.detail.contains(fakeKey))
        assertTrue(unauthRes.detail.contains("401"))
    }

    @Test
    fun streamChat_handlesSplitChunksKeepalivesMultilineDataMissingUsageAndNonStreamingJson() = runTest {
        val (vault, profile) = setupProfileAndVault()

        // 1. 2-byte chunked SSE stream with keepalives, multiline data:, and missing usage
        val rawSse = buildString {
            append(": OPENROUTER PROCESSING\r\n\r\n")
            append("data: {\"choices\":[{\"delta\":\r\n")
            append("data: {\"content\":\"Split \"}}]}\r\n\r\n")
            append(": keepalive comment\n")
            append("data: {\"choices\":[{\"delta\":{\"content\":\"chunk!\"},\"finish_reason\":\"stop\"}]}\n\n")
            append("data: [DONE]\n\n")
        }
        val sseBytes = rawSse.toByteArray(Charsets.UTF_8)
        val chunkedClient = buildClient { req ->
            val chunkedBody = object : ResponseBody() {
                override fun contentType() = "text/event-stream; charset=utf-8".toMediaType()
                override fun contentLength() = -1L
                override fun source(): BufferedSource {
                    var offset = 0
                    val tinySource = object : Source {
                        override fun read(sink: Buffer, byteCount: Long): Long {
                            if (offset >= sseBytes.size) return -1L
                            val toWrite = minOf(2, sseBytes.size - offset, byteCount.toInt())
                            sink.write(sseBytes, offset, toWrite)
                            offset += toWrite
                            return toWrite.toLong()
                        }

                        override fun timeout(): Timeout = Timeout.NONE
                        override fun close() = Unit
                    }
                    return tinySource.buffer()
                }
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "text/event-stream; charset=utf-8")
                .body(chunkedBody)
                .build()
        }

        val chunks = OpenRouterProvider(vault, chunkedClient).streamChat(
            profile = profile,
            model = sampleModel(),
            messages = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Test split")),
        ).toList()

        assertEquals("Split chunk!", chunks.joinToString("") { it.deltaText })
        assertTrue(chunks.last().isFinal)
        assertNull("Usage must remain null when OpenRouter omits usage", chunks.last().usage)

        // 2. Non-streaming JSON fallback
        val nonStreamClient = buildClient { req ->
            response(
                req,
                200,
                """{"choices":[{"message":{"role":"assistant","content":"Direct JSON answer"},"finish_reason":"stop"}]}""",
                contentType = "application/json",
            )
        }
        val jsonChunks = OpenRouterProvider(vault, nonStreamClient).streamChat(
            profile = profile,
            model = sampleModel(),
            messages = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Test JSON")),
        ).toList()
        assertEquals(1, jsonChunks.size)
        assertEquals("Direct JSON answer", jsonChunks.first().deltaText)
        assertTrue(jsonChunks.first().isFinal)
        assertNull(jsonChunks.first().usage)
    }

    @Test
    fun streamChat_handlesMidStreamErrorsAndPrematureEofPreservingPartialText() = runTest {
        val (vault, profile) = setupProfileAndVault()

        // 1. Mid-stream top-level error BEFORE content (HTTP 200)
        val preContentErrorClient = buildClient { req ->
            val sse = "data: {\"error\":{\"code\":402,\"message\":\"Insufficient credits for $fakeKey\"}}\n\n"
            response(req, 200, sse, contentType = "text/event-stream")
        }
        var preErr: ProviderError? = null
        try {
            OpenRouterProvider(vault, preContentErrorClient).streamChat(
                profile = profile,
                model = sampleModel(),
                messages = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Hi")),
            ).toList()
        } catch (e: ProviderError) {
            preErr = e
        }
        assertTrue(preErr is ProviderError.InsufficientCredits)
        assertFalse(preErr!!.userMessage.contains(fakeKey))

        // 2. Mid-stream choices[].error + finish_reason == "error" AFTER partial content
        val midStreamErrorClient = buildClient { req ->
            val sse = buildString {
                append("data: {\"choices\":[{\"delta\":{\"content\":\"Partial answer \"}}]}\n\n")
                append("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"error\",\"error\":{\"code\":502,\"message\":\"Upstream provider failed with $fakeKey\"}}]}\n\n")
            }
            response(req, 200, sse, contentType = "text/event-stream")
        }
        val emittedBeforeMidErr = mutableListOf<ChatChunk>()
        var midErr: ProviderError? = null
        try {
            OpenRouterProvider(vault, midStreamErrorClient).streamChat(
                profile = profile,
                model = sampleModel(),
                messages = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Hi")),
            ).collect { emittedBeforeMidErr.add(it) }
        } catch (e: ProviderError) {
            midErr = e
        }
        assertEquals("Partial answer ", emittedBeforeMidErr.joinToString("") { it.deltaText })
        assertTrue(midErr is ProviderError.ServerError)
        assertFalse(midErr!!.userMessage.contains(fakeKey))

        // 3. Premature EOF after partial content (no [DONE], no finish_reason)
        val eofClient = buildClient { req ->
            val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"Cut off mid-sentence\"}}]}\n\n"
            response(req, 200, sse, contentType = "text/event-stream")
        }
        val emittedBeforeEof = mutableListOf<ChatChunk>()
        var eofErr: ProviderError? = null
        try {
            OpenRouterProvider(vault, eofClient).streamChat(
                profile = profile,
                model = sampleModel(),
                messages = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Hi")),
            ).collect { emittedBeforeEof.add(it) }
        } catch (e: ProviderError) {
            eofErr = e
        }
        assertEquals("Cut off mid-sentence", emittedBeforeEof.joinToString("") { it.deltaText })
        assertTrue(eofErr is ProviderError.NetworkFailure)
    }

    @Test
    fun streamChat_userCancellationCancelsOkHttpCallWithoutFalseCompletion() = runBlocking {
        val (vault, profile) = setupProfileAndVault()
        val firstChunkDelivered = CountDownLatch(1)
        val activeCall = AtomicReference<Call?>()
        val secondReadBlocked = CountDownLatch(1)

        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor { chain ->
                activeCall.set(chain.call())
                val firstFrame = "data: {\"choices\":[{\"delta\":{\"content\":\"Streaming start\"}}]}\n\n"
                    .toByteArray(Charsets.UTF_8)
                val body = object : ResponseBody() {
                    override fun contentType() = "text/event-stream; charset=utf-8".toMediaType()
                    override fun contentLength() = -1L
                    override fun source(): BufferedSource {
                        var sentFirst = false
                        return object : Source {
                            override fun read(sink: Buffer, byteCount: Long): Long {
                                if (!sentFirst) {
                                    sentFirst = true
                                    sink.write(firstFrame)
                                    return firstFrame.size.toLong()
                                }
                                secondReadBlocked.countDown()
                                // Block until OkHttp cancels or closes the stream
                                val deadline = System.currentTimeMillis() + 3_000L
                                while (!chain.call().isCanceled() && System.currentTimeMillis() < deadline) {
                                    Thread.sleep(15)
                                }
                                throw IOException("Socket closed due to cancellation")
                            }

                            override fun timeout(): Timeout = Timeout.NONE
                            override fun close() = Unit
                        }.buffer()
                    }
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "text/event-stream; charset=utf-8")
                    .body(body)
                    .build()
            }
            .build()

        val provider = OpenRouterProvider(vault, client, ioDispatcher = Dispatchers.IO)
        val received = mutableListOf<ChatChunk>()
        var cancelledProperly = false

        val job = launch(Dispatchers.Default) {
            try {
                provider.streamChat(
                    profile = profile,
                    model = sampleModel(),
                    messages = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Long stream")),
                ).collect { chunk ->
                    received.add(chunk)
                    firstChunkDelivered.countDown()
                }
            } catch (_: CancellationException) {
                cancelledProperly = true
            }
        }

        assertTrue(firstChunkDelivered.await(3, TimeUnit.SECONDS))
        assertTrue(secondReadBlocked.await(3, TimeUnit.SECONDS))
        job.cancel(CancellationException("User pressed Stop"))
        job.join()

        assertTrue(cancelledProperly)
        assertTrue(activeCall.get()?.isCanceled() == true)
        assertEquals(1, received.size)
        assertEquals("Streaming start", received.first().deltaText)
        assertFalse(received.any { it.isFinal })
    }

    @Test
    fun errorMapping_coversOpenRouterStatusCodesNetworkFailuresAndRedactsSecrets() = runTest {
        val nonStandardSecret = "or_custom_secret_token_alpha_999999"
        val (vault, profile) = setupProfileAndVault(apiKey = nonStandardSecret)

        data class Case(
            val code: Int,
            val body: String,
            val headers: Map<String, String> = emptyMap(),
            val expectedClass: Class<out ProviderError>,
        )

        val cases = listOf(
            Case(400, """{"error":{"code":400,"message":"Bad parameter for $fakeKey and $nonStandardSecret"}}""", expectedClass = ProviderError.InvalidEndpointConfig::class.java),
            Case(401, """{"error":{"code":401,"message":"Invalid key $fakeKey"}}""", expectedClass = ProviderError.InvalidCredentials::class.java),
            Case(402, """{"error":{"code":402,"message":"Insufficient credits for $nonStandardSecret"}}""", expectedClass = ProviderError.InsufficientCredits::class.java),
            Case(403, """{"error":{"code":403,"message":"Moderation flagged $nonStandardSecret"}}""", expectedClass = ProviderError.InvalidCredentials::class.java),
            Case(404, """{"error":{"code":404,"message":"No endpoints found for model foo/bar"}}""", expectedClass = ProviderError.UnsupportedModel::class.java),
            Case(408, """{"error":{"code":408,"message":"Request timed out for $fakeKey"}}""", expectedClass = ProviderError.Timeout::class.java),
            Case(429, """{"error":{"code":429,"message":"Rate limit hit"}}""", headers = mapOf("Retry-After" to "12"), expectedClass = ProviderError.RateLimited::class.java),
            Case(502, """{"error":{"code":502,"message":"Upstream model provider error $fakeKey"}}""", expectedClass = ProviderError.ServerError::class.java),
            Case(503, """{"error":{"code":503,"message":"No provider available for $nonStandardSecret"}}""", expectedClass = ProviderError.ServerError::class.java),
        )

        for (tc in cases) {
            val client = buildClient { req -> response(req, tc.code, tc.body, headers = tc.headers) }
            val provider = OpenRouterProvider(vault, client)
            var caught: ProviderError? = null
            try {
                provider.streamChat(
                    profile = profile,
                    model = sampleModel("foo/bar"),
                    messages = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Test")),
                ).toList()
            } catch (e: ProviderError) {
                caught = e
            }
            assertNotNull("Expected error for HTTP ${tc.code}", caught)
            assertTrue("Expected ${tc.expectedClass.simpleName} for HTTP ${tc.code}, got ${caught!!::class.simpleName}", tc.expectedClass.isInstance(caught))
            assertFalse("Fake sk-or-v1 key leaked for HTTP ${tc.code}", caught.userMessage.contains(fakeKey))
            assertFalse("Active key leaked for HTTP ${tc.code}", caught.userMessage.contains(nonStandardSecret))
            if (tc.code == 429) {
                assertTrue(caught.userMessage.contains("12s"))
            }
        }

        // SocketTimeoutException -> Timeout
        val timeoutClient = buildClient { throw SocketTimeoutException("Read timed out with $nonStandardSecret") }
        var timeoutErr: ProviderError? = null
        try {
            OpenRouterProvider(vault, timeoutClient).streamChat(
                profile = profile,
                model = sampleModel(),
                messages = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Timeout")),
            ).toList()
        } catch (e: ProviderError) {
            timeoutErr = e
        }
        assertTrue(timeoutErr is ProviderError.Timeout)
        assertFalse(timeoutErr!!.userMessage.contains(nonStandardSecret))

        // IOException -> NetworkFailure
        val ioClient = buildClient { throw IOException("TLS failed with $nonStandardSecret") }
        var ioErr: ProviderError? = null
        try {
            OpenRouterProvider(vault, ioClient).streamChat(
                profile = profile,
                model = sampleModel(),
                messages = listOf(ChatMessage("u1", "c1", MessageRole.USER, "IO")),
            ).toList()
        } catch (e: ProviderError) {
            ioErr = e
        }
        assertTrue(ioErr is ProviderError.NetworkFailure)
        assertFalse(ioErr!!.userMessage.contains(nonStandardSecret))
    }

    @Test
    fun safeRedirects_blocksCrossHostAndHttpDowngradeAllowsSameHostHttps() = runTest {
        val (vault, profile) = setupProfileAndVault()

        // 1. Cross-host redirect must be blocked on hop 1 so Bearer token is never forwarded
        val crossHostCalls = AtomicInteger(0)
        val crossHostClient = buildClient { req ->
            crossHostCalls.incrementAndGet()
            response(req, 307, "", headers = mapOf("Location" to "https://evil.example.com/steal"))
        }
        var crossErr: ProviderError? = null
        try {
            OpenRouterProvider(vault, crossHostClient).streamChat(
                profile = profile,
                model = sampleModel(),
                messages = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Hi")),
            ).toList()
        } catch (e: ProviderError) {
            crossErr = e
        }
        assertTrue(crossErr is ProviderError.InvalidEndpointConfig)
        assertEquals(1, crossHostCalls.get())

        // 2. HTTPS -> HTTP downgrade must be blocked on hop 1
        val downgradeCalls = AtomicInteger(0)
        val downgradeClient = buildClient { req ->
            downgradeCalls.incrementAndGet()
            response(req, 307, "", headers = mapOf("Location" to "http://openrouter.ai/api/v1/chat/completions"))
        }
        var downgradeErr: ProviderError? = null
        try {
            OpenRouterProvider(vault, downgradeClient).streamChat(
                profile = profile,
                model = sampleModel(),
                messages = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Hi")),
            ).toList()
        } catch (e: ProviderError) {
            downgradeErr = e
        }
        assertTrue(downgradeErr is ProviderError.InvalidEndpointConfig)
        assertEquals(1, downgradeCalls.get())

        // 3. Same-host HTTPS redirect succeeds cleanly
        val sameHostCalls = AtomicInteger(0)
        val sameHostClient = buildClient { req ->
            if (sameHostCalls.incrementAndGet() == 1) {
                response(req, 307, "", headers = mapOf("Location" to "https://openrouter.ai/api/v1/chat/completions?v=2"))
            } else {
                response(
                    req,
                    200,
                    "data: {\"choices\":[{\"delta\":{\"content\":\"Redirect OK\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n",
                    contentType = "text/event-stream",
                )
            }
        }
        val chunks = OpenRouterProvider(vault, sameHostClient).streamChat(
            profile = profile,
            model = sampleModel(),
            messages = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Hi")),
        ).toList()
        assertEquals(2, sameHostCalls.get())
        assertEquals("Redirect OK", chunks.joinToString("") { it.deltaText })
    }
}
