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
import com.onlinesimpletools.trayi.ai.providers.gemini.GeminiProvider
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
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import okhttp3.Call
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
 * Unit and HTTP harness tests for the native Google Gemini REST/SSE provider.
 * Uses mocked OkHttp responses and isolated fake credentials—never real API keys or live network calls.
 */
class GeminiProviderTest {

    private val fakeGeminiApiKey = "AIzaSyFakeUnitTestKey1234567890abcdefgh"

    private suspend fun setupProfileAndVault(
        baseUrl: String = GeminiProvider.DEFAULT_BASE_URL,
        modelId: String = GeminiProvider.DEFAULT_MODEL_ID,
        customHeaders: Map<String, String> = emptyMap(),
        apiKey: String? = fakeGeminiApiKey,
    ): Pair<InMemoryDevCredentialVault, ProviderProfile> {
        val vault = InMemoryDevCredentialVault()
        val credRef = if (apiKey != null) {
            vault.storeKey("vault_key_gemini_test", apiKey.toCharArray())
        } else {
            null
        }
        val profile = ProviderProfile(
            id = "profile_gemini_test",
            displayName = "Google Gemini",
            providerType = ProviderType.GEMINI,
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
        providerType = ProviderType.GEMINI,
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

    @Test
    fun streamChat_buildsExactGeminiRequestPathHeadersAndNativeJsonSchema() = runTest {
        val (vault, profile) = setupProfileAndVault(
            customHeaders = mapOf("X-App-Channel" to "trayi-test"),
        )
        var capturedMethod: String? = null
        var capturedUrl: String? = null
        var capturedGoogHeader: String? = null
        var capturedAuthHeader: String? = null
        var capturedCustomHeader: String? = null
        var capturedBodyJson: String? = null

        val sseResponse = """
            data: {"candidates":[{"content":{"role":"model","parts":[{"text":"Native Gemini reply"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":18,"candidatesTokenCount":4,"totalTokenCount":22}}

        """.trimIndent() + "\n"

        val client = mockClient { req ->
            capturedMethod = req.method
            capturedUrl = req.url.toString()
            capturedGoogHeader = req.header("x-goog-api-key")
            capturedAuthHeader = req.header("Authorization")
            capturedCustomHeader = req.header("X-App-Channel")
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
                content = "Hi Gemini",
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
                content = "Should be skipped because incomplete",
                status = MessageStatus.FAILED,
            ),
            ChatMessage(
                id = "u2",
                conversationId = "c1",
                role = MessageRole.USER,
                content = "Explain coroutines",
            ),
        )

        val provider = GeminiProvider(vault, client, Dispatchers.Unconfined)
        val chunks = provider.streamChat(
            profile = profile,
            model = testModel(profile, "models/gemini-2.5-flash"),
            messages = messages,
            config = GenerationConfig(
                temperature = 0.4f,
                maxOutputTokens = 512,
                systemPrompt = "You are Trayi.",
            ),
        ).toList()

        assertEquals("POST", capturedMethod)
        val url = requireNotNull(capturedUrl)
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse",
            url,
        )
        // Credential must be passed via x-goog-api-key header, NEVER in URL query string or Bearer header
        assertEquals(fakeGeminiApiKey, capturedGoogHeader)
        assertNull(capturedAuthHeader)
        assertFalse(url.contains("key="))
        assertFalse(url.contains(fakeGeminiApiKey))
        assertEquals("trayi-test", capturedCustomHeader)

        // Verify exact native Gemini JSON schema using Moshi (pure JVM safe)
        val mapType = Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java)
        val jsonMap = Moshi.Builder().build().adapter<Map<String, Any?>>(mapType)
            .fromJson(requireNotNull(capturedBodyJson))!!

        @Suppress("UNCHECKED_CAST")
        val sysInst = jsonMap["systemInstruction"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val sysParts = sysInst["parts"] as List<Map<String, Any?>>
        assertEquals("You are Trayi.\n\nPrefer concise Kotlin answers.", sysParts[0]["text"])

        @Suppress("UNCHECKED_CAST")
        val contents = jsonMap["contents"] as List<Map<String, Any?>>
        assertEquals(3, contents.size)
        assertEquals("user", contents[0]["role"])
        @Suppress("UNCHECKED_CAST")
        assertEquals("Hi Gemini", (contents[0]["parts"] as List<Map<String, Any?>>)[0]["text"])
        assertEquals("model", contents[1]["role"])
        @Suppress("UNCHECKED_CAST")
        assertEquals("Hello! How can I help?", (contents[1]["parts"] as List<Map<String, Any?>>)[0]["text"])
        assertEquals("user", contents[2]["role"])
        @Suppress("UNCHECKED_CAST")
        assertEquals("Explain coroutines", (contents[2]["parts"] as List<Map<String, Any?>>)[0]["text"])

        @Suppress("UNCHECKED_CAST")
        val genConfig = jsonMap["generationConfig"] as Map<String, Any?>
        assertEquals(0.4, (genConfig["temperature"] as Number).toDouble(), 0.01)
        assertEquals(512, (genConfig["maxOutputTokens"] as Number).toInt())

        assertEquals("Native Gemini reply", chunks.joinToString("") { it.deltaText })
        assertTrue(chunks.last().isFinal)
        assertEquals("STOP", chunks.last().finishReason)
        assertEquals(22, chunks.last().usage?.totalTokens)
        assertFalse(chunks.last().usage?.isEstimated ?: true)
    }

    @Test
    fun streamChat_parsesArbitrarySmallChunkBoundariesMultilineEventsAndIgnoresThoughtParts() = runTest {
        val (vault, profile) = setupProfileAndVault()

        // Includes SSE comment, multi-line data: event, thought:true internal part, UTF-8 multibyte text, and multiple deltas
        val rawSse = buildString {
            append(": keep-alive\r\n\r\n")
            append("data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"internal thinking\",\"thought\":true},{\"text\":\"Hello \"}]}}]}\r\n\r\n")
            append("data: {\"candidates\":[{\"content\":{\"role\":\"model\",\n")
            append("data: \"parts\":[{\"text\":\"from \"},{\"text\":\"Gemini 🚀\"}]}}]}\n\n")
            append("data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\" 日本語\"}]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":10,\"candidatesTokenCount\":7,\"totalTokenCount\":17}}\n\n")
        }

        // Deliver only 2 bytes per read() to stress arbitrary TCP/network chunk boundaries
        val fragmentedBody = object : ResponseBody() {
            override fun contentType() = "text/event-stream; charset=utf-8".toMediaType()
            override fun contentLength() = -1L
            override fun source(): BufferedSource {
                val backing = Buffer().writeUtf8(rawSse)
                return object : ForwardingSource(backing) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        return super.read(sink, minOf(byteCount, 2L))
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
                .header("Content-Type", "text/event-stream; charset=utf-8")
                .body(fragmentedBody)
                .build()
        }

        val provider = GeminiProvider(vault, client, Dispatchers.Unconfined)
        val chunks = provider.streamChat(
            profile = profile,
            model = testModel(profile),
            messages = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Test split chunks")),
        ).toList()

        val fullText = chunks.joinToString("") { it.deltaText }
        assertEquals("Hello from Gemini 🚀 日本語", fullText)
        assertFalse(fullText.contains("internal thinking"))
        assertTrue(chunks.last().isFinal)
        assertEquals(17, chunks.last().usage?.totalTokens)
    }

    @Test
    fun streamChat_handlesNonStreamingJsonObjectAndJsonArrayFallbacks() = runTest {
        val (vault, profile) = setupProfileAndVault()
        val msg = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Fallback test"))

        // 1. Single GenerateContentResponse object
        val objectClient = mockClient { req ->
            buildResponse(
                req,
                200,
                "application/json",
                """{"candidates":[{"content":{"role":"model","parts":[{"text":"Single JSON answer"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":5,"candidatesTokenCount":3,"totalTokenCount":8}}""",
            )
        }
        val objectChunks = GeminiProvider(vault, objectClient, Dispatchers.Unconfined)
            .streamChat(profile, testModel(profile), msg)
            .toList()
        assertEquals("Single JSON answer", objectChunks.joinToString("") { it.deltaText })
        assertTrue(objectChunks.last().isFinal)
        assertEquals(8, objectChunks.last().usage?.totalTokens)

        // 2. JSON array response (e.g. if proxy strips ?alt=sse)
        val arrayClient = mockClient { req ->
            buildResponse(
                req,
                200,
                "application/json",
                """[{"candidates":[{"content":{"role":"model","parts":[{"text":"Part A "}]}}]},{"candidates":[{"content":{"role":"model","parts":[{"text":"Part B"}]},"finishReason":"STOP"}]}]""",
            )
        }
        val arrayChunks = GeminiProvider(vault, arrayClient, Dispatchers.Unconfined)
            .streamChat(profile, testModel(profile), msg)
            .toList()
        assertEquals("Part A Part B", arrayChunks.joinToString("") { it.deltaText })
        assertTrue(arrayChunks.last().isFinal)
    }

    @Test
    fun streamChat_rejectsUnsupportedAttachmentsExplicitly() = runTest {
        val (vault, profile) = setupProfileAndVault()
        val client = mockClient { error("Network should not be called for unsupported attachments") }
        val provider = GeminiProvider(vault, client, Dispatchers.Unconfined)

        val messageWithAttachment = ChatMessage(
            id = "u_att",
            conversationId = "c1",
            role = MessageRole.USER,
            content = "Describe this image",
            parts = listOf(
                MessagePart.Text("Describe this image"),
                MessagePart.AttachmentRef("att1", "photo.png", "image/png", 1024L),
            ),
        )
        val err = runCatchingError {
            provider.streamChat(profile, testModel(profile), listOf(messageWithAttachment)).toList()
        }
        assertTrue(err is ProviderError.UnsupportedCapability)
    }

    @Test
    fun streamChat_handlesEmptyMalformedAndSafetyBlockedResponses() = runTest {
        val (vault, profile) = setupProfileAndVault()
        val msg = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Check errors"))

        val malformedClient = mockClient { req ->
            buildResponse(req, 200, "text/event-stream", "data: {broken_json\n\n")
        }
        val malformedErr = runCatchingError {
            GeminiProvider(vault, malformedClient, Dispatchers.Unconfined)
                .streamChat(profile, testModel(profile), msg)
                .toList()
        }
        assertTrue(malformedErr is ProviderError.MalformedResponse)

        val emptyClient = mockClient { req ->
            buildResponse(req, 200, "text/event-stream", "data: {\"candidates\":[{\"finishReason\":\"STOP\"}]}\n\n")
        }
        val emptyErr = runCatchingError {
            GeminiProvider(vault, emptyClient, Dispatchers.Unconfined)
                .streamChat(profile, testModel(profile), msg)
                .toList()
        }
        assertTrue(emptyErr is ProviderError.MalformedResponse)

        val blockedClient = mockClient { req ->
            buildResponse(
                req,
                200,
                "text/event-stream",
                "data: {\"promptFeedback\":{\"blockReason\":\"SAFETY\"}}\n\n",
            )
        }
        val blockedErr = runCatchingError {
            GeminiProvider(vault, blockedClient, Dispatchers.Unconfined)
                .streamChat(profile, testModel(profile), msg)
                .toList()
        }
        assertTrue(blockedErr is ProviderError.MalformedResponse)
        assertTrue(blockedErr!!.userMessage.contains("SAFETY"))
    }

    @Test
    fun streamChat_interruptedStreamPreservesPartialsAndThrowsNetworkFailure() = runTest {
        val (vault, profile) = setupProfileAndVault()
        val firstEvent = "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"Partial Gemini output\"}]}}]}\n\n"

        val interruptingBody = object : ResponseBody() {
            override fun contentType() = "text/event-stream".toMediaType()
            override fun contentLength() = -1L
            override fun source(): BufferedSource {
                val backing = Buffer().writeUtf8(firstEvent)
                return object : ForwardingSource(backing) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        val read = super.read(sink, byteCount)
                        if (read == -1L) throw IOException("Socket closed unexpectedly")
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
        val err = runCatchingError {
            GeminiProvider(vault, client, Dispatchers.Unconfined)
                .streamChat(profile, testModel(profile), listOf(ChatMessage("u1", "c1", MessageRole.USER, "Go")))
                .collect { collected.add(it) }
        }
        assertEquals("Partial Gemini output", collected.joinToString("") { it.deltaText })
        assertTrue(err is ProviderError.NetworkFailure)

        // Premature EOF without finishReason also throws NetworkFailure (never COMPLETED)
        val eofClient = mockClient { req ->
            buildResponse(req, 200, "text/event-stream", firstEvent)
        }
        val eofCollected = mutableListOf<ChatChunk>()
        val eofErr = runCatchingError {
            GeminiProvider(vault, eofClient, Dispatchers.Unconfined)
                .streamChat(profile, testModel(profile), listOf(ChatMessage("u1", "c1", MessageRole.USER, "Go")))
                .collect { eofCollected.add(it) }
        }
        assertEquals("Partial Gemini output", eofCollected.joinToString("") { it.deltaText })
        assertTrue(eofErr is ProviderError.NetworkFailure)
    }

    @Test
    fun streamChat_cancellationStopsStreamAndCancelsUnderlyingCall() = runTest {
        val (vault, profile) = setupProfileAndVault()
        val firstTwoEvents =
            "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"tok0 \"}]}}]}\n\n" +
                "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"tok1 \"}]}}]}\n\n"
        val trailingEvent =
            "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"tok2 \"}]},\"finishReason\":\"STOP\"}]}\n\n"

        val capturedCall = AtomicReference<Call?>(null)
        val allowRemainingRead = CountDownLatch(1)
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(
                Interceptor { chain ->
                    val call = chain.call()
                    capturedCall.set(call)
                    val baseResp = buildResponse(chain.request(), 200, "text/event-stream", firstTwoEvents)
                    baseResp.newBuilder().body(
                        object : ResponseBody() {
                            override fun contentType() = "text/event-stream".toMediaType()
                            override fun contentLength() = -1L
                            override fun source(): BufferedSource {
                                val firstBuffer = Buffer().writeUtf8(firstTwoEvents)
                                val tailBuffer = Buffer().writeUtf8(trailingEvent)
                                var phase = 0
                                return object : ForwardingSource(firstBuffer) {
                                    override fun read(sink: Buffer, byteCount: Long): Long {
                                        if (phase == 0) {
                                            val n = firstBuffer.read(sink, byteCount)
                                            if (n != -1L) return n
                                            phase = 1
                                        }
                                        if (phase == 1) {
                                            // Keep HTTP stream open mid-flight until canceled by collector
                                            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                                            while (!call.isCanceled() && System.nanoTime() < deadline) {
                                                if (allowRemainingRead.await(15, TimeUnit.MILLISECONDS)) break
                                            }
                                            if (call.isCanceled()) {
                                                throw IOException("Call canceled")
                                            }
                                            phase = 2
                                        }
                                        return tailBuffer.read(sink, byteCount)
                                    }

                                    override fun close() {
                                        allowRemainingRead.countDown()
                                        super.close()
                                    }
                                }.buffer()
                            }
                        },
                    ).build()
                },
            )
            .build()

        val collected = mutableListOf<String>()
        val cancelled = AtomicBoolean(false)
        val job = launch {
            try {
                GeminiProvider(vault, client, Dispatchers.IO)
                    .streamChat(profile, testModel(profile), listOf(ChatMessage("u1", "c1", MessageRole.USER, "Stop me")))
                    .collect { chunk ->
                        collected.add(chunk.deltaText)
                        if (collected.size == 2) {
                            throw CancellationException("User pressed stop")
                        }
                    }
            } catch (_: CancellationException) {
                cancelled.set(true)
            }
        }
        job.join()

        assertTrue(cancelled.get())
        assertEquals(2, collected.size)
        assertTrue(capturedCall.get()?.isCanceled() == true)
    }

    @Test
    fun errorNormalization_mapsAllStructuredGeminiErrorsAndRedactsCredentials() = runTest {
        val nonStandardFakeKey = "trayi-fake-gemini-key-987654321"
        val (vault, profile) = setupProfileAndVault(apiKey = nonStandardFakeKey)
        val msg = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Test errors"))

        suspend fun runErrorScenario(
            code: Int,
            body: String,
            headers: Map<String, String> = emptyMap(),
        ): ProviderError {
            val client = mockClient { req -> buildResponse(req, code, "application/json", body, headers) }
            val err = runCatchingError {
                GeminiProvider(vault, client, Dispatchers.Unconfined)
                    .streamChat(profile, testModel(profile), msg)
                    .toList()
            }
            assertNotNull("Expected ProviderError for HTTP $code", err)
            assertFalse("Secret leaked in userMessage for HTTP $code", err!!.userMessage.contains(nonStandardFakeKey))
            assertFalse("Secret leaked in AIza pattern for HTTP $code", err.userMessage.contains(fakeGeminiApiKey))
            return err
        }

        // 1. Missing credentials
        val (emptyVault, emptyProfile) = setupProfileAndVault(apiKey = null)
        val missingErr = runCatchingError {
            GeminiProvider(emptyVault, mockClient { error("No network") }, Dispatchers.Unconfined)
                .streamChat(emptyProfile, testModel(emptyProfile), msg)
                .toList()
        }
        assertTrue(missingErr is ProviderError.MissingCredentials)

        // 2. 401 UNAUTHENTICATED
        val err401 = runErrorScenario(
            401,
            """{"error":{"code":401,"message":"Invalid API key $nonStandardFakeKey","status":"UNAUTHENTICATED"}}""",
        )
        assertTrue(err401 is ProviderError.InvalidCredentials)
        assertFalse(err401.isRetryable)

        // 3. 400 API_KEY_INVALID (common Google API error format)
        val err400Key = runErrorScenario(
            400,
            """{"error":{"code":400,"message":"API key not valid: $fakeGeminiApiKey","status":"INVALID_ARGUMENT","details":[{"reason":"API_KEY_INVALID"}]}}""",
        )
        assertTrue(err400Key is ProviderError.InvalidCredentials)

        // 4. 403 PERMISSION_DENIED
        val err403 = runErrorScenario(
            403,
            """{"error":{"code":403,"message":"Generative Language API has not been used","status":"PERMISSION_DENIED"}}""",
        )
        assertTrue(err403 is ProviderError.InvalidCredentials)

        // 5. 429 transient rate limit with Retry-After
        val err429Rate = runErrorScenario(
            429,
            """{"error":{"code":429,"message":"Too many requests per minute","status":"RESOURCE_EXHAUSTED"}}""",
            headers = mapOf("Retry-After" to "15"),
        )
        assertTrue(err429Rate is ProviderError.RateLimited)
        assertTrue(err429Rate.isRetryable)
        assertTrue(err429Rate.userMessage.contains("15s"))

        // 6. 429 quota / billing exhaustion
        val err429Quota = runErrorScenario(
            429,
            """{"error":{"code":429,"message":"You exceeded your current quota, please check your plan and billing details.","status":"RESOURCE_EXHAUSTED"}}""",
        )
        assertTrue(err429Quota is ProviderError.InsufficientCredits)
        assertFalse(err429Quota.isRetryable)

        // 7. 404 invalid model
        val err404Model = runErrorScenario(
            404,
            """{"error":{"code":404,"message":"models/bad-model is not found for API version v1beta","status":"NOT_FOUND"}}""",
        )
        assertTrue(err404Model is ProviderError.UnsupportedModel)

        // 8. 400 invalid argument with echoed secret (verifies redaction)
        val err400Bad = runErrorScenario(
            400,
            """{"error":{"code":400,"message":"Bad parameter for $nonStandardFakeKey and $fakeGeminiApiKey","status":"INVALID_ARGUMENT"}}""",
        )
        assertTrue(err400Bad is ProviderError.InvalidEndpointConfig)
        assertFalse(err400Bad.userMessage.contains(nonStandardFakeKey))
        assertFalse(err400Bad.userMessage.contains(fakeGeminiApiKey))

        // 9. 503 UNAVAILABLE
        val err503 = runErrorScenario(
            503,
            """{"error":{"code":503,"message":"The model is overloaded.","status":"UNAVAILABLE"}}""",
        )
        assertTrue(err503 is ProviderError.ServerError)
        assertTrue(err503.isRetryable)

        // 10. Timeout & Network IOException
        val timeoutErr = runCatchingError {
            GeminiProvider(vault, mockClient { throw SocketTimeoutException("timeout") }, Dispatchers.Unconfined)
                .streamChat(profile, testModel(profile), msg)
                .toList()
        }
        assertTrue(timeoutErr is ProviderError.Timeout)
        assertTrue(timeoutErr!!.isRetryable)

        val ioErr = runCatchingError {
            GeminiProvider(vault, mockClient { throw IOException("no route") }, Dispatchers.Unconfined)
                .streamChat(profile, testModel(profile), msg)
                .toList()
        }
        assertTrue(ioErr is ProviderError.NetworkFailure)
        assertTrue(ioErr!!.isRetryable)
    }

    @Test
    fun discoverModelsAndTestConnection_parseLiveGeminiModelsAndRespectHeaderAuth() = runTest {
        val (vault, profile) = setupProfileAndVault()
        val modelsPayload = """
            {
              "models": [
                {
                  "name": "models/gemini-2.5-flash",
                  "displayName": "Gemini 2.5 Flash",
                  "description": "Fast multimodal model",
                  "inputTokenLimit": 1048576,
                  "supportedGenerationMethods": ["generateContent", "countTokens"]
                },
                {
                  "name": "models/gemini-2.5-pro",
                  "displayName": "Gemini 2.5 Pro",
                  "description": "Advanced reasoning model",
                  "inputTokenLimit": 1048576,
                  "supportedGenerationMethods": ["generateContent"]
                },
                {
                  "name": "models/text-embedding-004",
                  "displayName": "Text Embedding 004",
                  "supportedGenerationMethods": ["embedContent"]
                }
              ]
            }
        """.trimIndent()

        var capturedUrl: String? = null
        var capturedKeyHeader: String? = null
        val client = mockClient { req ->
            capturedUrl = req.url.toString()
            capturedKeyHeader = req.header("x-goog-api-key")
            buildResponse(req, 200, "application/json", modelsPayload)
        }

        val provider = GeminiProvider(vault, client, Dispatchers.Unconfined)
        val discovered = provider.discoverModels(profile).getOrThrow()

        assertEquals("https://generativelanguage.googleapis.com/v1beta/models?pageSize=100", capturedUrl)
        assertEquals(fakeGeminiApiKey, capturedKeyHeader)
        assertEquals(2, discovered.size)
        assertEquals(listOf("gemini-2.5-flash", "gemini-2.5-pro"), discovered.map { it.id })
        assertEquals(1_048_576, discovered.first().capabilities.contextWindowTokens)

        val testResult = provider.testConnection(profile)
        assertTrue(testResult.success)
        assertFalse(testResult.isSimulated)
        assertTrue(testResult.detail.contains("2 generateContent model(s)"))

        // Without key stored, discoverModels returns curated defaults offline and testConnection returns missing-key failure
        val (emptyVault, emptyProfile) = setupProfileAndVault(apiKey = null)
        val offlineProvider = GeminiProvider(emptyVault, mockClient { error("Should not make HTTP call") }, Dispatchers.Unconfined)
        val defaults = offlineProvider.discoverModels(emptyProfile).getOrThrow()
        assertTrue(defaults.any { it.id == "gemini-2.5-flash" })

        val missingKeyTest = offlineProvider.testConnection(emptyProfile)
        assertFalse(missingKeyTest.success)
        assertTrue(missingKeyTest.headline.contains("API key", ignoreCase = true))
    }

    @Test
    fun redirects_blockCrossHostAndHttpsDowngradeBeforeLeakingKey_andAllowSameHostHttps() = runTest {
        val (vault, profile) = setupProfileAndVault()
        val msg = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Redirect check"))

        // 1. Cross-host redirect must be blocked on hop 1
        val crossHostRequests = AtomicInteger(0)
        val crossHostClient = mockClient { req ->
            crossHostRequests.incrementAndGet()
            buildResponse(
                req,
                302,
                "text/plain",
                "",
                headers = mapOf("Location" to "https://attacker.example.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"),
            )
        }
        val crossHostErr = runCatchingError {
            GeminiProvider(vault, crossHostClient, Dispatchers.Unconfined)
                .streamChat(profile, testModel(profile), msg)
                .toList()
        }
        assertTrue(crossHostErr is ProviderError.InvalidEndpointConfig)
        assertTrue(crossHostErr!!.userMessage.contains("cross-host", ignoreCase = true))
        assertEquals(1, crossHostRequests.get())

        // 2. HTTPS -> HTTP downgrade redirect must be blocked
        val downgradeClient = mockClient { req ->
            buildResponse(
                req,
                301,
                "text/plain",
                "",
                headers = mapOf("Location" to "http://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:streamGenerateContent?alt=sse"),
            )
        }
        val downgradeErr = runCatchingError {
            GeminiProvider(vault, downgradeClient, Dispatchers.Unconfined)
                .streamChat(profile, testModel(profile), msg)
                .toList()
        }
        assertTrue(downgradeErr is ProviderError.InvalidEndpointConfig)
        assertTrue(downgradeErr!!.userMessage.contains("HTTPS", ignoreCase = true))

        // 3. Same-host HTTPS redirect succeeds cleanly
        val sameHostClient = mockClient { req ->
            if (req.url.encodedPath.contains("/v1beta/")) {
                buildResponse(
                    req,
                    307,
                    "text/plain",
                    "",
                    headers = mapOf("Location" to "https://generativelanguage.googleapis.com/v1/models/gemini-2.5-flash:generateContent"),
                )
            } else {
                buildResponse(
                    req,
                    200,
                    "application/json",
                    """{"candidates":[{"content":{"role":"model","parts":[{"text":"Same-host redirect ok"}]},"finishReason":"STOP"}]}""",
                )
            }
        }
        val chunks = GeminiProvider(vault, sameHostClient, Dispatchers.Unconfined)
            .streamChat(profile, testModel(profile), msg)
            .toList()
        assertEquals("Same-host redirect ok", chunks.joinToString("") { it.deltaText })
    }

    private suspend fun runCatchingError(block: suspend () -> Unit): ProviderError? =
        try {
            block()
            null
        } catch (e: ProviderError) {
            e
        }
}
