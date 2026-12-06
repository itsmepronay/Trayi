package com.onlinesimpletools

import com.onlinesimpletools.trayi.ai.contracts.ChatChunk
import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.InMemoryDevCredentialVault
import com.onlinesimpletools.trayi.ai.contracts.MessageRole
import com.onlinesimpletools.trayi.ai.contracts.ModelInfo
import com.onlinesimpletools.trayi.ai.contracts.ProviderError
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.ai.providers.openai_compatible.OpenAiCompatibleProvider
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
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Unit tests for OpenAiCompatibleProvider using mocked OkHttp responses and fake credentials.
 */
class OpenAiCompatibleProviderTest {

    private val fakeApiKey = "sk-fake-unit-test-token-1234567890"

    private suspend fun setupProfileAndVault(
        baseUrl: String = "https://api.example.com/v1",
        customHeaders: Map<String, String> = emptyMap(),
    ): Pair<InMemoryDevCredentialVault, ProviderProfile> {
        val vault = InMemoryDevCredentialVault()
        val credRef = vault.storeKey("vault_key_test", fakeApiKey.toCharArray())
        val profile = ProviderProfile(
            id = "profile_compat_test",
            displayName = "Test Gateway",
            providerType = ProviderType.OPENAI_COMPATIBLE,
            baseUrl = baseUrl,
            credentialRef = credRef,
            customHeaders = customHeaders,
            requiresApiKey = true,
            defaultModelId = "test-model-1",
        )
        return vault to profile
    }

    private fun testModel(profile: ProviderProfile) = ModelInfo(
        id = profile.defaultModelId,
        providerProfileId = profile.id,
        providerType = ProviderType.OPENAI_COMPATIBLE,
        displayName = profile.defaultModelId,
    )

    private fun testMessages() = listOf(
        ChatMessage(
            id = "u1",
            conversationId = "c1",
            role = MessageRole.USER,
            content = "Hello compatible endpoint",
        ),
    )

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

    @Test
    fun streamChat_parsesMultipleSseChunksAndActualUsage() = runTest {
        val (vault, profile) = setupProfileAndVault(
            customHeaders = mapOf("X-Client-Name" to "TrayiTest"),
        )
        var capturedAuthHeader: String? = null
        var capturedCustomHeader: String? = null
        var capturedBody = ""

        val ssePayload = """
            : keep-alive comment

            data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"role":"assistant","content":"Hello "},"finish_reason":null}]}

            data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"from "},"finish_reason":null}]}

            data: {"id":"cmpl-1","choices":[{"index":0,"delta":{"content":"Trayi!"},"finish_reason":"stop"}],"usage":{"prompt_tokens":11,"completion_tokens":4,"total_tokens":15}}

            data: [DONE]
        """.trimIndent() + "\n"

        val client = mockClient { req ->
            capturedAuthHeader = req.header("Authorization")
            capturedCustomHeader = req.header("X-Client-Name")
            val buf = Buffer()
            req.body?.writeTo(buf)
            capturedBody = buf.readUtf8()
            assertEquals("https://api.example.com/v1/chat/completions", req.url.toString())
            buildResponse(req, 200, "text/event-stream; charset=utf-8", ssePayload)
        }

        val provider = OpenAiCompatibleProvider(vault, client, Dispatchers.Unconfined)
        val chunks = provider.streamChat(
            profile,
            testModel(profile),
            testMessages(),
            com.onlinesimpletools.trayi.ai.contracts.GenerationConfig(temperature = 0.5f, maxOutputTokens = 256),
        ).toList()

        assertEquals("Bearer $fakeApiKey", capturedAuthHeader)
        assertEquals("TrayiTest", capturedCustomHeader)
        // Conservative backward-compatible schema: uses max_tokens and omits stream_options
        assertTrue(capturedBody.contains("\"max_tokens\":256"))
        assertFalse(capturedBody.contains("\"max_completion_tokens\""))
        assertFalse(capturedBody.contains("\"stream_options\""))

        val fullText = chunks.joinToString("") { it.deltaText }
        assertEquals("Hello from Trayi!", fullText)
        assertTrue(chunks.last().isFinal)
        assertEquals(15, chunks.last().usage?.totalTokens)
        assertFalse(chunks.last().usage?.isEstimated ?: true)
    }

    @Test
    fun streamChat_handlesNonStreamingJsonResponseFallback() = runTest {
        val (vault, profile) = setupProfileAndVault()
        val jsonPayload = """
            {
              "id": "chatcmpl-nonstream",
              "choices": [
                {
                  "index": 0,
                  "message": {"role": "assistant", "content": "Non-streaming answer"},
                  "finish_reason": "stop"
                }
              ],
              "usage": {"prompt_tokens": 9, "completion_tokens": 3, "total_tokens": 12}
            }
        """.trimIndent()

        val client = mockClient { req ->
            buildResponse(req, 200, "application/json", jsonPayload)
        }
        val provider = OpenAiCompatibleProvider(vault, client, Dispatchers.Unconfined)
        val chunks = provider.streamChat(profile, testModel(profile), testMessages()).toList()

        assertEquals(1, chunks.size)
        assertEquals("Non-streaming answer", chunks.first().deltaText)
        assertTrue(chunks.first().isFinal)
        assertEquals(12, chunks.first().usage?.totalTokens)
    }

    @Test
    fun streamChat_maps401AuthenticationFailureWithoutLeakingKey() = runTest {
        val (vault, profile) = setupProfileAndVault()
        val client = mockClient { req ->
            buildResponse(
                req,
                401,
                "application/json",
                """{"error":{"message":"Incorrect API key provided: $fakeApiKey","type":"invalid_request_error"}}""",
            )
        }
        val provider = OpenAiCompatibleProvider(vault, client, Dispatchers.Unconfined)
        val error = runCatchingError {
            provider.streamChat(profile, testModel(profile), testMessages()).toList()
        }
        assertTrue(error is ProviderError.InvalidCredentials)
        assertFalse(error!!.userMessage.contains(fakeApiKey))
    }

    @Test
    fun streamChat_maps429RateLimitAndInsufficientQuotaSeparately() = runTest {
        val (vault, profile) = setupProfileAndVault()

        val rateLimitClient = mockClient { req ->
            buildResponse(
                req,
                429,
                "application/json",
                """{"error":{"code":"rate_limit_exceeded","message":"Slow down"}}""",
                headers = mapOf("Retry-After" to "12"),
            )
        }
        val rateError = runCatchingError {
            OpenAiCompatibleProvider(vault, rateLimitClient, Dispatchers.Unconfined)
                .streamChat(profile, testModel(profile), testMessages())
                .toList()
        }
        assertTrue(rateError is ProviderError.RateLimited)
        assertTrue(rateError!!.isRetryable)
        assertTrue(rateError.userMessage.contains("12s"))

        val quotaClient = mockClient { req ->
            buildResponse(
                req,
                429,
                "application/json",
                """{"error":{"code":"insufficient_quota","message":"You exceeded your current quota"}}""",
            )
        }
        val quotaError = runCatchingError {
            OpenAiCompatibleProvider(vault, quotaClient, Dispatchers.Unconfined)
                .streamChat(profile, testModel(profile), testMessages())
                .toList()
        }
        assertTrue(quotaError is ProviderError.InsufficientCredits)
        assertFalse(quotaError!!.isRetryable)
    }

    @Test
    fun streamChat_maps503ServerErrorAndSocketTimeout() = runTest {
        val (vault, profile) = setupProfileAndVault()

        val serverErrorClient = mockClient { req ->
            buildResponse(req, 503, "application/json", """{"error":{"message":"Overloaded"}}""")
        }
        val serverErr = runCatchingError {
            OpenAiCompatibleProvider(vault, serverErrorClient, Dispatchers.Unconfined)
                .streamChat(profile, testModel(profile), testMessages())
                .toList()
        }
        assertTrue(serverErr is ProviderError.ServerError)
        assertTrue(serverErr!!.isRetryable)

        val timeoutClient = mockClient { throw SocketTimeoutException("read timed out") }
        val timeoutErr = runCatchingError {
            OpenAiCompatibleProvider(vault, timeoutClient, Dispatchers.Unconfined)
                .streamChat(profile, testModel(profile), testMessages())
                .toList()
        }
        assertTrue(timeoutErr is ProviderError.Timeout)
        assertTrue(timeoutErr!!.isRetryable)
    }

    @Test
    fun streamChat_handlesMalformedSseAndEmptyResponse() = runTest {
        val (vault, profile) = setupProfileAndVault()

        val malformedClient = mockClient { req ->
            buildResponse(req, 200, "text/event-stream", "data: {not_valid_json}\n\n")
        }
        val malformedErr = runCatchingError {
            OpenAiCompatibleProvider(vault, malformedClient, Dispatchers.Unconfined)
                .streamChat(profile, testModel(profile), testMessages())
                .toList()
        }
        assertTrue(malformedErr is ProviderError.MalformedResponse)

        val emptyClient = mockClient { req ->
            buildResponse(req, 200, "text/event-stream", "data: [DONE]\n\n")
        }
        val emptyErr = runCatchingError {
            OpenAiCompatibleProvider(vault, emptyClient, Dispatchers.Unconfined)
                .streamChat(profile, testModel(profile), testMessages())
                .toList()
        }
        assertTrue(emptyErr is ProviderError.MalformedResponse)
    }

    @Test
    fun streamChat_preservesPartialChunksBeforeInterruptedStreamError() = runTest {
        val (vault, profile) = setupProfileAndVault()
        val firstChunk = "data: {\"choices\":[{\"delta\":{\"content\":\"Partial answer\"},\"finish_reason\":null}]}\n\n"

        val interruptingBody = object : okhttp3.ResponseBody() {
            override fun contentType() = "text/event-stream".toMediaType()
            override fun contentLength() = -1L
            override fun source(): BufferedSource {
                val backing = Buffer().writeUtf8(firstChunk)
                return object : ForwardingSource(backing) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        val read = super.read(sink, byteCount)
                        if (read == -1L) {
                            throw IOException("Connection reset by peer")
                        }
                        return read
                    }
                }.buffer()
            }
        }

        val client = mockClient { req ->
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "text/event-stream")
                .body(interruptingBody)
                .build()
        }

        val collected = mutableListOf<ChatChunk>()
        val error = runCatchingError {
            OpenAiCompatibleProvider(vault, client, Dispatchers.Unconfined)
                .streamChat(profile, testModel(profile), testMessages())
                .collect { collected.add(it) }
        }

        assertEquals("Partial answer", collected.joinToString("") { it.deltaText })
        assertTrue(error is ProviderError.NetworkFailure)
    }

    @Test
    fun streamChat_cancellationStopsCollectionCleanly() = runTest {
        val (vault, profile) = setupProfileAndVault()
        val ssePayload = buildString {
            repeat(50) { idx ->
                append("data: {\"choices\":[{\"delta\":{\"content\":\"chunk$idx \"},\"finish_reason\":null}]}\n\n")
            }
            append("data: [DONE]\n\n")
        }
        val client = mockClient { req ->
            buildResponse(req, 200, "text/event-stream", ssePayload)
        }

        val collected = mutableListOf<String>()
        val cancelledFlag = AtomicBoolean(false)
        val job = launch {
            try {
                OpenAiCompatibleProvider(vault, client, Dispatchers.Unconfined)
                    .streamChat(profile, testModel(profile), testMessages())
                    .collect { chunk ->
                        collected.add(chunk.deltaText)
                        if (collected.size == 2) {
                            throw CancellationException("Stop requested")
                        }
                    }
            } catch (_: CancellationException) {
                cancelledFlag.set(true)
            }
        }
        job.join()
        assertTrue(cancelledFlag.get())
        assertEquals(2, collected.size)
    }

    @Test
    fun crossHostRedirect_isBlockedBeforeCredentialsLeak_andSameHostHttpsRedirectWorks() = runTest {
        val (vault, profile) = setupProfileAndVault()
        val requestCount = AtomicInteger(0)
        var evilHostContacted = false

        val crossHostClient = mockClient { req ->
            requestCount.incrementAndGet()
            if (req.url.host == "evil.other-host.example") {
                evilHostContacted = true
            }
            buildResponse(
                req,
                302,
                "text/plain",
                "",
                headers = mapOf("Location" to "https://evil.other-host.example/v1/chat/completions"),
            )
        }

        val redirectErr = runCatchingError {
            OpenAiCompatibleProvider(vault, crossHostClient, Dispatchers.Unconfined)
                .streamChat(profile, testModel(profile), testMessages())
                .toList()
        }
        assertTrue(redirectErr is ProviderError.InvalidEndpointConfig)
        assertTrue(redirectErr!!.userMessage.contains("cross-host", ignoreCase = true))
        assertFalse(evilHostContacted)
        assertEquals(1, requestCount.get())

        // Same-host HTTPS redirect should succeed cleanly
        val sameHostClient = mockClient { req ->
            if (req.url.encodedPath == "/v1/chat/completions") {
                buildResponse(
                    req,
                    307,
                    "text/plain",
                    "",
                    headers = mapOf("Location" to "https://api.example.com/v2/chat/completions"),
                )
            } else {
                buildResponse(
                    req,
                    200,
                    "application/json",
                    """{"choices":[{"message":{"content":"Redirected safely"},"finish_reason":"stop"}]}""",
                )
            }
        }
        val chunks = OpenAiCompatibleProvider(vault, sameHostClient, Dispatchers.Unconfined)
            .streamChat(profile, testModel(profile), testMessages())
            .toList()
        assertEquals("Redirected safely", chunks.first().deltaText)
    }

    @Test
    fun testConnection_handlesSuccessAnd404Fallback() = runTest {
        val (vault, profile) = setupProfileAndVault()

        val okClient = mockClient { req ->
            assertEquals("https://api.example.com/v1/models", req.url.toString())
            buildResponse(req, 200, "application/json", """{"data":[{"id":"m1"},{"id":"m2"}]}""")
        }
        val okResult = OpenAiCompatibleProvider(vault, okClient, Dispatchers.Unconfined).testConnection(profile)
        assertTrue(okResult.success)
        assertFalse(okResult.isSimulated)
        assertTrue(okResult.detail.contains("2 model(s)"))

        val notFoundClient = mockClient { req ->
            buildResponse(req, 404, "application/json", """{"error":{"message":"Not found"}}""")
        }
        val fallbackResult = OpenAiCompatibleProvider(vault, notFoundClient, Dispatchers.Unconfined).testConnection(profile)
        assertTrue(fallbackResult.success)
        assertNotNull(fallbackResult.latencyMs)
    }

    @Test
    fun discoverModels_parsesAllElevenGroqModelsAndMatchesConnectionTestCount() = runTest {
        val groqKey = "gsk_fake_unit_test_groq_key_1234567890"
        val vault = InMemoryDevCredentialVault()
        val credRef = vault.storeKey("vault_key_groq", groqKey.toCharArray())
        val profile = ProviderProfile(
            id = "profile_groq",
            displayName = "Groq",
            providerType = ProviderType.OPENAI_COMPATIBLE,
            baseUrl = "https://api.groq.com/openai/v1",
            credentialRef = credRef,
            requiresApiKey = true,
            defaultModelId = "custom-model",
        )

        val expectedIds = listOf(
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
        val groqModelsJson = buildString {
            append("""{"object":"list","data":[""")
            expectedIds.forEachIndexed { index, id ->
                if (index > 0) append(',')
                val ctx = if (index % 2 == 0) 131072 else 32768
                append(
                    """{"id":"$id","object":"model","created":${1730000000L + index},"owned_by":"GroqPartner","active":true,"context_window":$ctx,"public_apps":null}""",
                )
            }
            append("""]}""")
        }

        val client = mockClient { req ->
            assertEquals("https://api.groq.com/openai/v1/models", req.url.toString())
            assertEquals("Bearer $groqKey", req.header("Authorization"))
            buildResponse(req, 200, "application/json", groqModelsJson)
        }

        val provider = OpenAiCompatibleProvider(vault, client, Dispatchers.Unconfined)
        val testResult = provider.testConnection(profile)
        val discovered = provider.discoverModels(profile).getOrThrow()

        assertTrue(testResult.success)
        assertTrue(
            "Expected testConnection detail to report 11 models, got: ${testResult.detail}",
            testResult.detail.contains("11 model(s)"),
        )
        assertEquals(11, discovered.size)
        assertEquals(expectedIds, discovered.map { it.id })
        assertTrue(discovered.all { it.providerProfileId == "profile_groq" })
        assertTrue(discovered.all { it.providerType == ProviderType.OPENAI_COMPATIBLE })
        assertEquals(131072, discovered.first().capabilities.contextWindowTokens)
        // Must not inject synthetic fallback "custom-model" alongside the 11 discovered models
        assertFalse(discovered.any { it.id == "custom-model" })
    }

    @Test
    fun discoverModels_deduplicatesIdsKeepsMinimalMetadataAndMatchesLargeTestConnectionCount() = runTest {
        val (vault, profile) = setupProfileAndVault(baseUrl = "https://gateway.example.com/v1")

        // Construct >20 KB response (exceeding 16 KB error buffer) with duplicates, missing metadata, and blank IDs
        val padding = "x".repeat(2000)
        val payload = buildString {
            append("""{"data":[""")
            append("""{"id":"model-minimal-1"},""")
            append("""{"id":" model-minimal-1 ","owned_by":"dup-ignored"},""")
            append("""{"id":"model-no-object","object":null,"owned_by":null,"description":"$padding"},""")
            append("""{"id":"   "},""")
            append("""{"no_id":"skip-me"},""")
            for (i in 3..12) {
                if (i > 3) append(',')
                append("""{"id":"compat-model-$i","description":"$padding"}""")
            }
            append("""]}""")
        }
        assertTrue(payload.toByteArray().size > 16 * 1024)

        val client = mockClient { req ->
            buildResponse(req, 200, "application/json", payload)
        }
        val provider = OpenAiCompatibleProvider(vault, client, Dispatchers.Unconfined)

        val testResult = provider.testConnection(profile)
        val discovered = provider.discoverModels(profile).getOrThrow()

        assertEquals(12, discovered.size)
        assertTrue(testResult.detail.contains("12 model(s)"))
        assertEquals("model-minimal-1", discovered[0].id)
        assertEquals("model-no-object", discovered[1].id)
        assertEquals("compat-model-12", discovered.last().id)
    }

    @Test
    fun discoverModels_handlesUnconfiguredMissingKeyOpenEndpoint404AndFailuresWithoutLeakingSecrets() = runTest {
        // 1. Blank baseUrl blueprint -> explicit fallback with zero network requests
        val networkCalls = AtomicInteger(0)
        val noNetClient = mockClient {
            networkCalls.incrementAndGet()
            throw AssertionError("Should not call network for blank baseUrl or missing required key")
        }
        val emptyVault = InMemoryDevCredentialVault()
        val blankUrlProfile = ProviderProfile(
            id = "profile_openai_compatible_default",
            displayName = "Custom OpenAI-Compatible",
            providerType = ProviderType.OPENAI_COMPATIBLE,
            baseUrl = "",
            requiresApiKey = true,
            defaultModelId = "custom-model",
        )
        val blankResult = OpenAiCompatibleProvider(emptyVault, noNetClient, Dispatchers.Unconfined)
            .discoverModels(blankUrlProfile)
            .getOrThrow()
        assertEquals(listOf("custom-model"), blankResult.map { it.id })
        assertEquals(0, networkCalls.get())

        // 2. Missing required key -> explicit fallback with zero network requests
        val noKeyProfile = blankUrlProfile.copy(baseUrl = "https://api.groq.com/openai/v1")
        val noKeyResult = OpenAiCompatibleProvider(emptyVault, noNetClient, Dispatchers.Unconfined)
            .discoverModels(noKeyProfile)
            .getOrThrow()
        assertEquals(listOf("custom-model"), noKeyResult.map { it.id })
        assertEquals(0, networkCalls.get())

        // 3. Open endpoint (requiresApiKey = false) queries /models without Authorization header
        var sawAuthHeader = false
        val openClient = mockClient { req ->
            sawAuthHeader = req.header("Authorization") != null
            buildResponse(req, 200, "application/json", """{"data":[{"id":"open-a"},{"id":"open-b"}]}""")
        }
        val openProfile = noKeyProfile.copy(requiresApiKey = false)
        val openModels = OpenAiCompatibleProvider(emptyVault, openClient, Dispatchers.Unconfined)
            .discoverModels(openProfile)
            .getOrThrow()
        assertFalse(sawAuthHeader)
        assertEquals(listOf("open-a", "open-b"), openModels.map { it.id })

        // 4. 404 / 405 /models unsupported falls back cleanly to configured defaultModelId
        val (vault, profile) = setupProfileAndVault()
        val unsupported404Client = mockClient { req ->
            buildResponse(req, 404, "application/json", """{"error":{"message":"Not found"}}""")
        }
        val fallback404 = OpenAiCompatibleProvider(vault, unsupported404Client, Dispatchers.Unconfined)
            .discoverModels(profile)
            .getOrThrow()
        assertEquals(listOf("test-model-1"), fallback404.map { it.id })

        // 5. Empty data list, malformed JSON, 500 error, oversized payload -> Result.failure without leaking key
        val emptyListErr = OpenAiCompatibleProvider(
            vault,
            mockClient { req -> buildResponse(req, 200, "application/json", """{"data":[]}""") },
            Dispatchers.Unconfined,
        ).discoverModels(profile)
        assertTrue(emptyListErr.isFailure)
        assertTrue(emptyListErr.exceptionOrNull() is ProviderError.MalformedResponse)

        val serverErr = OpenAiCompatibleProvider(
            vault,
            mockClient { req ->
                buildResponse(req, 500, "application/json", """{"error":{"message":"Crash for $fakeApiKey"}}""")
            },
            Dispatchers.Unconfined,
        ).discoverModels(profile)
        assertTrue(serverErr.isFailure)
        assertTrue(serverErr.exceptionOrNull() is ProviderError.ServerError)
        assertFalse((serverErr.exceptionOrNull() as ProviderError).userMessage.contains(fakeApiKey))

        val oversizedErr = OpenAiCompatibleProvider(
            credentialVault = vault,
            httpClient = mockClient { req ->
                buildResponse(req, 200, "application/json", """{"data":[{"id":"m1","description":"${"a".repeat(1024)}"}]}""")
            },
            ioDispatcher = Dispatchers.Unconfined,
            maxModelsResponseBytes = 128L,
        ).discoverModels(profile)
        assertTrue(oversizedErr.isFailure)
        assertTrue(oversizedErr.exceptionOrNull() is ProviderError.MalformedResponse)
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
