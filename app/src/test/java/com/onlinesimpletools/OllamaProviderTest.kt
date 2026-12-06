package com.onlinesimpletools

import com.onlinesimpletools.trayi.ai.contracts.ChatChunk
import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.CredentialReference
import com.onlinesimpletools.trayi.ai.contracts.GenerationConfig
import com.onlinesimpletools.trayi.ai.contracts.InMemoryDevCredentialVault
import com.onlinesimpletools.trayi.ai.contracts.MessagePart
import com.onlinesimpletools.trayi.ai.contracts.MessageRole
import com.onlinesimpletools.trayi.ai.contracts.MessageStatus
import com.onlinesimpletools.trayi.ai.contracts.ModelInfo
import com.onlinesimpletools.trayi.ai.contracts.ProviderError
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.ai.providers.ollama.OllamaProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownServiceException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Comprehensive unit tests for native [OllamaProvider] covering:
 * - Native `POST /api/chat` serialization and URL normalization
 * - Dedicated NDJSON streaming parser across arbitrary TCP chunk boundaries & CRLF/LF
 * - `GET /api/tags` model discovery, exact tag preservation, metadata & honest capabilities
 * - `testConnection` with zero API key required and optional reverse-proxy Bearer auth
 * - Mid-stream NDJSON errors, HTTP errors, Android cleartext diagnostics, and secret redaction
 * - Prompt OkHttp cancellation while waiting for headers and mid-stream
 * - Safe redirect policy enforcement
 */
class OllamaProviderTest {

    private fun ollamaProfile(
        baseUrl: String = OllamaProvider.DEFAULT_BASE_URL,
        modelId: String = "llama3.2:latest",
        credAlias: String? = null,
        requiresApiKey: Boolean = false,
        customHeaders: Map<String, String> = emptyMap(),
    ): ProviderProfile = ProviderProfile(
        id = "profile_ollama_test",
        displayName = "Local Ollama Server",
        providerType = ProviderType.OLLAMA,
        baseUrl = baseUrl,
        credentialRef = credAlias?.let {
            CredentialReference(keyAlias = it, hasStoredSecret = true, maskedPreview = "prox••••9999")
        },
        customHeaders = customHeaders,
        requiresApiKey = requiresApiKey,
        defaultModelId = modelId,
    )

    private fun modelFor(id: String, profileId: String = "profile_ollama_test"): ModelInfo =
        ModelInfo(
            id = id,
            providerProfileId = profileId,
            providerType = ProviderType.OLLAMA,
            displayName = id,
        )

    private fun clientWith(interceptor: Interceptor): OkHttpClient =
        OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addInterceptor(interceptor)
            .build()

    private fun okResponse(
        request: Request,
        body: String,
        contentType: String = "application/x-ndjson",
        code: Int = 200,
        headers: Map<String, String> = emptyMap(),
    ): Response {
        val builder = Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 200) "OK" else "Error")
            .header("Content-Type", contentType)
            .body(body.toResponseBody(contentType.toMediaType()))
        headers.forEach { (k, v) -> builder.header(k, v) }
        return builder.build()
    }

    /** Delivers [payload] in tiny fixed-size byte chunks to exercise cross-boundary line parsing. */
    private fun chunkedResponseBody(
        payload: String,
        chunkSizeBytes: Int,
        contentType: String = "application/x-ndjson",
    ): ResponseBody {
        val bytes = payload.toByteArray(Charsets.UTF_8)
        val source = object : Source {
            private var offset = 0
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (offset >= bytes.size) return -1L
                val toWrite = minOf(chunkSizeBytes, bytes.size - offset, byteCount.toInt())
                sink.write(bytes, offset, toWrite)
                offset += toWrite
                return toWrite.toLong()
            }
            override fun timeout(): Timeout = Timeout.NONE
            override fun close() = Unit
        }
        return object : ResponseBody() {
            override fun contentType(): MediaType = contentType.toMediaType()
            override fun contentLength(): Long = -1L
            override fun source(): BufferedSource = source.buffer()
        }
    }

    @Test
    fun streamChat_serializesNativeChatPayloadNormalizesUrlsAndOmitsOptionsWhenUnset() = runTest {
        val capturedRequest = AtomicReference<Request?>()
        val capturedBody = AtomicReference<String?>()

        val client = clientWith { chain ->
            val req = chain.request()
            capturedRequest.set(req)
            val buf = Buffer()
            req.body?.writeTo(buf)
            capturedBody.set(buf.readUtf8())
            okResponse(
                req,
                """
                {"model":"llama3.2:latest","message":{"role":"assistant","content":"Done"},"done":true,"done_reason":"stop"}
                """.trimIndent() + "\n",
            )
        }

        val provider = OllamaProvider(
            credentialVault = InMemoryDevCredentialVault(),
            httpClient = client,
            ioDispatcher = Dispatchers.Unconfined,
        )

        // 1. Default without options & with /api suffix stripped cleanly while keeping proxy subpath
        val proxyProfile = ollamaProfile(
            baseUrl = "https://home.example.com/ollama/api",
            customHeaders = mapOf("X-Client-Env" to "android"),
        )
        val messages = listOf(
            ChatMessage("m1", "c1", MessageRole.USER, "Hello Ollama", status = MessageStatus.COMPLETED),
            ChatMessage("m2", "c1", MessageRole.ASSISTANT, "Cancelled draft", status = MessageStatus.CANCELLED),
            ChatMessage("m3", "c1", MessageRole.ASSISTANT, "Hi there!", status = MessageStatus.COMPLETED),
            ChatMessage("m4", "c1", MessageRole.USER, "Summarize", status = MessageStatus.COMPLETED),
        )
        provider.streamChat(
            profile = proxyProfile,
            model = modelFor("llama3.2:latest"),
            messages = messages,
            config = GenerationConfig(systemPrompt = "Be concise."),
        ).toList()

        val req1 = capturedRequest.get()!!
        assertEquals("https://home.example.com/ollama/api/chat", req1.url.toString())
        assertNull(req1.header("Authorization"))
        assertEquals("android", req1.header("X-Client-Env"))

        val json1 = capturedBody.get()!!
        assertTrue(json1.contains("\"model\":\"llama3.2:latest\""))
        assertTrue(json1.contains("\"stream\":true"))
        assertTrue(json1.contains("\"role\":\"system\",\"content\":\"Be concise.\""))
        assertTrue(json1.contains("\"role\":\"user\",\"content\":\"Hello Ollama\""))
        assertTrue(json1.contains("\"role\":\"assistant\",\"content\":\"Hi there!\""))
        assertFalse(json1.contains("Cancelled draft"))
        assertFalse("options must be omitted when temperature and maxOutputTokens are null", json1.contains("\"options\""))

        // 2. With temperature and maxOutputTokens -> mapped to Ollama native options.temperature & options.num_predict
        provider.streamChat(
            profile = ollamaProfile(baseUrl = "http://10.0.2.2:11434/api/chat"),
            model = modelFor("qwen2.5:7b"),
            messages = listOf(ChatMessage("m5", "c1", MessageRole.USER, "Test options")),
            config = GenerationConfig(temperature = 0.25f, maxOutputTokens = 256),
        ).toList()

        assertEquals("http://10.0.2.2:11434/api/chat", capturedRequest.get()!!.url.toString())
        val json2 = capturedBody.get()!!
        assertTrue(json2.contains("\"options\":{"))
        assertTrue(json2.contains("\"temperature\":0.25"))
        assertTrue(json2.contains("\"num_predict\":256"))
    }

    @Test
    fun streamChat_rejectsUnsupportedAttachmentsAndEmptyConversations() = runTest {
        val provider = OllamaProvider(
            credentialVault = InMemoryDevCredentialVault(),
            httpClient = clientWith { throw AssertionError("Should fail before network call") },
            ioDispatcher = Dispatchers.Unconfined,
        )

        try {
            provider.streamChat(
                profile = ollamaProfile(),
                model = modelFor("llama3.2:latest"),
                messages = listOf(
                    ChatMessage(
                        id = "att1",
                        conversationId = "c1",
                        role = MessageRole.USER,
                        content = "Analyze image",
                        parts = listOf(
                            MessagePart.Text("Analyze image"),
                            MessagePart.AttachmentRef("a1", "photo.png", "image/png", 1024L),
                        ),
                    ),
                ),
            ).toList()
            fail("Expected UnsupportedCapability for attachment")
        } catch (e: ProviderError.UnsupportedCapability) {
            assertTrue(e.userMessage.contains("Ollama"))
        }

        try {
            provider.streamChat(
                profile = ollamaProfile(),
                model = modelFor("llama3.2:latest"),
                messages = listOf(
                    ChatMessage("m1", "c1", MessageRole.ASSISTANT, "", status = MessageStatus.STREAMING),
                ),
            ).toList()
            fail("Expected InvalidEndpointConfig for empty conversation")
        } catch (e: ProviderError.InvalidEndpointConfig) {
            assertTrue(e.userMessage.contains("empty", ignoreCase = true))
        }
    }

    @Test
    fun streamChat_parsesNdjsonAcrossTwoByteSplitsCrlfNoTrailingNewlineAndHonestTokenUsage() = runTest {
        val ndjsonWithUsage = buildString {
            append("\r\n")
            append("{\"model\":\"llama3.2:latest\",\"message\":{\"role\":\"assistant\",\"content\":\"Hello \"},\"done\":false}\r\n")
            append("   \n")
            append("{\"model\":\"llama3.2:latest\",\"message\":{\"role\":\"assistant\",\"content\":\"native \",\"thinking\":\"ignored\"},\"done\":false,\"extra_unknown\":{\"nested\":true}}\n")
            append("{\"model\":\"llama3.2:latest\",\"message\":{\"role\":\"assistant\",\"content\":\"Ollama!\"},\"done\":true,\"done_reason\":\"stop\",\"prompt_eval_count\":17,\"eval_count\":9}")
        }

        var includeUsage = true
        val client = clientWith { chain ->
            val payload = if (includeUsage) {
                ndjsonWithUsage
            } else {
                """
                {"model":"llama3.2:latest","message":{"role":"assistant","content":"No counts"},"done":true,"done_reason":"length"}
                """.trimIndent()
            }
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "application/x-ndjson")
                .body(chunkedResponseBody(payload, chunkSizeBytes = 2))
                .build()
        }

        val provider = OllamaProvider(
            credentialVault = InMemoryDevCredentialVault(),
            httpClient = client,
            ioDispatcher = Dispatchers.Unconfined,
        )

        val chunks1 = provider.streamChat(
            profile = ollamaProfile(),
            model = modelFor("llama3.2:latest"),
            messages = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Hi")),
        ).toList()

        val fullText1 = chunks1.joinToString("") { it.deltaText }
        assertEquals("Hello native Ollama!", fullText1)
        assertTrue(chunks1.last().isFinal)
        assertEquals("stop", chunks1.last().finishReason)
        val usage = chunks1.last().usage!!
        assertEquals(17, usage.promptTokens)
        assertEquals(9, usage.completionTokens)
        assertEquals(26, usage.totalTokens)
        assertFalse(usage.isEstimated)

        // When Ollama omits prompt_eval_count and eval_count, usage must stay null (never fabricated)
        includeUsage = false
        val chunks2 = provider.streamChat(
            profile = ollamaProfile(),
            model = modelFor("llama3.2:latest"),
            messages = listOf(ChatMessage("u2", "c1", MessageRole.USER, "Hi")),
        ).toList()
        assertEquals("No counts", chunks2.joinToString("") { it.deltaText })
        assertEquals("length", chunks2.last().finishReason)
        assertNull(chunks2.last().usage)
    }

    @Test
    fun streamChat_handlesMidStreamNdjsonErrorPreservingPartialAndRedactingOptionalProxyToken() = runTest {
        val vault = InMemoryDevCredentialVault()
        val fakeProxyToken = "proxy_secret_token_9876543210abcd"
        vault.storeKey("vault_key_ollama_proxy", fakeProxyToken.toCharArray())

        val ndjsonWithMidStreamError = buildString {
            append("{\"model\":\"llama3.2:latest\",\"message\":{\"role\":\"assistant\",\"content\":\"Partial before crash\"},\"done\":false}\n")
            append("{\"error\":\"model 'missing:tag' not found, try pulling it first (token $fakeProxyToken)\"}\n")
        }

        val client = clientWith { chain ->
            assertEquals("Bearer $fakeProxyToken", chain.request().header("Authorization"))
            okResponse(chain.request(), ndjsonWithMidStreamError)
        }

        val provider = OllamaProvider(
            credentialVault = vault,
            httpClient = client,
            ioDispatcher = Dispatchers.Unconfined,
        )

        val emitted = mutableListOf<ChatChunk>()
        var caught: ProviderError? = null
        try {
            provider.streamChat(
                profile = ollamaProfile(
                    baseUrl = "https://ollama.my-proxy.example.com",
                    credAlias = "vault_key_ollama_proxy",
                ),
                model = modelFor("missing:tag"),
                messages = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Hello")),
            ).collect { emitted.add(it) }
        } catch (e: ProviderError) {
            caught = e
        }

        assertEquals("Partial before crash", emitted.joinToString("") { it.deltaText })
        assertTrue(caught is ProviderError.UnsupportedModel)
        assertFalse(caught!!.userMessage.contains(fakeProxyToken))
    }

    @Test
    fun streamChat_rejectsMalformedJsonPrematureEofEmptyStreamAndOversizedLines() = runTest {
        var scenario = "malformed"
        val client = clientWith { chain ->
            val body = when (scenario) {
                "malformed" -> "{not valid json\n"
                "eof_with_partial" -> "{\"message\":{\"role\":\"assistant\",\"content\":\"Half answer\"},\"done\":false}\n"
                "eof_empty" -> ""
                "done_empty_text" -> "{\"message\":{\"role\":\"assistant\",\"content\":\"\"},\"done\":true,\"done_reason\":\"stop\"}\n"
                "oversized_line" -> "{\"message\":{\"content\":\"" + "a".repeat(com.onlinesimpletools.trayi.core.security.EndpointValidator.MAX_SSE_LINE_CHARS + 1024) + "\"},\"done\":true}\n"
                else -> ""
            }
            okResponse(chain.request(), body)
        }

        val provider = OllamaProvider(
            credentialVault = InMemoryDevCredentialVault(),
            httpClient = client,
            ioDispatcher = Dispatchers.Unconfined,
        )
        val userMsgs = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Hello"))

        // 1. Malformed JSON
        scenario = "malformed"
        try {
            provider.streamChat(ollamaProfile(), modelFor("llama3.2"), userMsgs).toList()
            fail("Expected MalformedResponse")
        } catch (_: ProviderError.MalformedResponse) {
            // Expected
        }

        // 2. Premature EOF after partial text -> NetworkFailure (preserving partial text as incomplete)
        scenario = "eof_with_partial"
        val partialCollected = mutableListOf<ChatChunk>()
        try {
            provider.streamChat(ollamaProfile(), modelFor("llama3.2"), userMsgs).collect {
                partialCollected.add(it)
            }
            fail("Expected NetworkFailure on premature EOF with partial output")
        } catch (e: ProviderError.NetworkFailure) {
            assertEquals("Half answer", partialCollected.joinToString("") { it.deltaText })
            assertTrue(e.isRetryable)
        }

        // 3. Premature EOF with no text -> MalformedResponse
        scenario = "eof_empty"
        try {
            provider.streamChat(ollamaProfile(), modelFor("llama3.2"), userMsgs).toList()
            fail("Expected MalformedResponse on empty EOF")
        } catch (_: ProviderError.MalformedResponse) {
            // Expected
        }

        // 4. done=true with empty content -> MalformedResponse
        scenario = "done_empty_text"
        try {
            provider.streamChat(ollamaProfile(), modelFor("llama3.2"), userMsgs).toList()
            fail("Expected MalformedResponse on empty done response")
        } catch (_: ProviderError.MalformedResponse) {
            // Expected
        }

        // 5. Oversized NDJSON line -> MalformedResponse
        scenario = "oversized_line"
        try {
            provider.streamChat(ollamaProfile(), modelFor("llama3.2"), userMsgs).toList()
            fail("Expected MalformedResponse on oversized NDJSON line")
        } catch (_: ProviderError.MalformedResponse) {
            // Expected
        }
    }

    @Test
    fun streamChat_mapsHttpErrorsTimeoutCleartextPolicyAndOfflineWithSecretRedaction() = runTest {
        val vault = InMemoryDevCredentialVault()
        val fakeProxyToken = "sk-proxy-ollama-secret-1122334455"
        vault.storeKey("vault_key_ollama_err", fakeProxyToken.toCharArray())

        var mode = "400"
        val client = clientWith { chain ->
            val req = chain.request()
            when (mode) {
                "400" -> okResponse(req, """{"error":"invalid option with $fakeProxyToken"}""", "application/json", 400)
                "401" -> okResponse(req, """{"error":"unauthorized $fakeProxyToken"}""", "application/json", 401)
                "403" -> okResponse(req, """{"error":"forbidden $fakeProxyToken"}""", "application/json", 403)
                "404_model" -> okResponse(req, """{"error":"model 'unknown:latest' not found"}""", "application/json", 404)
                "404_path" -> okResponse(req, """404 page not found""", "text/plain", 404)
                "408" -> okResponse(req, """{"error":"request timed out"}""", "application/json", 408)
                "429" -> okResponse(req, """{"error":"too many requests"}""", "application/json", 429, mapOf("Retry-After" to "12"))
                "500" -> okResponse(req, """{"error":"internal server failure $fakeProxyToken"}""", "application/json", 500)
                "timeout" -> throw SocketTimeoutException("Read timed out")
                "cleartext" -> throw UnknownServiceException("CLEARTEXT communication to 192.168.1.50 not permitted by network security policy")
                "offline" -> throw ConnectException("Failed to connect to /127.0.0.1:11434")
                else -> throw IOException("Generic IO error")
            }
        }

        val provider = OllamaProvider(
            credentialVault = vault,
            httpClient = client,
            ioDispatcher = Dispatchers.Unconfined,
        )
        val profile = ollamaProfile(
            baseUrl = "https://ollama.proxy.example.com",
            credAlias = "vault_key_ollama_err",
        )
        val msgs = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Hello"))

        suspend fun runAndCatch(testMode: String): ProviderError {
            mode = testMode
            try {
                provider.streamChat(profile, modelFor("unknown:latest"), msgs).toList()
                fail("Expected ProviderError for mode=$testMode")
            } catch (e: ProviderError) {
                assertFalse("Secret leaked in mode=$testMode", e.userMessage.contains(fakeProxyToken))
                return e
            }
            throw AssertionError("Unreachable")
        }

        assertTrue(runAndCatch("400") is ProviderError.InvalidEndpointConfig)
        assertTrue(runAndCatch("401") is ProviderError.InvalidCredentials)
        assertTrue(runAndCatch("403") is ProviderError.InvalidCredentials)
        assertTrue(runAndCatch("404_model") is ProviderError.UnsupportedModel)
        assertTrue(runAndCatch("404_path") is ProviderError.InvalidEndpointConfig)
        assertTrue(runAndCatch("408") is ProviderError.Timeout)

        val rateErr = runAndCatch("429")
        assertTrue(rateErr is ProviderError.RateLimited)
        assertTrue(rateErr.userMessage.contains("12s"))

        assertTrue(runAndCatch("500") is ProviderError.ServerError)
        assertTrue(runAndCatch("timeout") is ProviderError.Timeout)

        val cleartextErr = runAndCatch("cleartext")
        assertTrue(cleartextErr is ProviderError.InvalidEndpointConfig)
        assertTrue(cleartextErr.userMessage.contains("cleartext", ignoreCase = true))
        assertTrue(cleartextErr.userMessage.contains("adb reverse", ignoreCase = true))

        val offlineErr = runAndCatch("offline")
        assertTrue(offlineErr is ProviderError.OllamaUnavailable)
        assertTrue(offlineErr.isRetryable)
    }

    @Test
    fun streamChat_cancellationWhileWaitingForHeadersAndMidStreamCancelsOkHttpCallPromptly() = runBlocking {
        // Case A: Cancel while blocked inside call.execute() awaiting response headers
        val headersStarted = CountDownLatch(1)
        val headersCallCanceled = AtomicBoolean(false)
        val headerBlockClient = clientWith { chain ->
            headersStarted.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!chain.call().isCanceled() && System.nanoTime() < deadline) {
                Thread.sleep(10)
            }
            headersCallCanceled.set(chain.call().isCanceled())
            throw IOException("Canceled")
        }

        val headerProvider = OllamaProvider(
            credentialVault = InMemoryDevCredentialVault(),
            httpClient = headerBlockClient,
            ioDispatcher = Dispatchers.IO,
        )

        var headerCaughtCancel = false
        val headerJob = launch(Dispatchers.Default) {
            try {
                headerProvider.streamChat(
                    profile = ollamaProfile(),
                    model = modelFor("llama3.2:latest"),
                    messages = listOf(ChatMessage("u1", "c1", MessageRole.USER, "Wait for headers")),
                ).collect { }
            } catch (_: CancellationException) {
                headerCaughtCancel = true
            }
        }
        assertTrue("Expected interceptor to start", headersStarted.await(3, TimeUnit.SECONDS))
        headerJob.cancel()
        headerJob.join()
        assertTrue("OkHttp call must be canceled when coroutine cancels awaiting headers", headersCallCanceled.get())
        assertTrue("Must throw CancellationException on user cancel", headerCaughtCancel)

        // Case B: Cancel mid-NDJSON stream after receiving first chunk
        val streamCanceled = AtomicBoolean(false)
        val firstChunkReceived = CountDownLatch(1)
        val midStreamClient = clientWith { chain ->
            val call = chain.call()
            val firstLine = "{\"message\":{\"role\":\"assistant\",\"content\":\"First chunk \"},\"done\":false}\n"
                .toByteArray(Charsets.UTF_8)
            val source = object : Source {
                private var sentFirst = false
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (!sentFirst) {
                        sentFirst = true
                        sink.write(firstLine)
                        return firstLine.size.toLong()
                    }
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                    while (!call.isCanceled() && System.nanoTime() < deadline) {
                        Thread.sleep(10)
                    }
                    streamCanceled.set(call.isCanceled())
                    throw IOException("Canceled mid-stream")
                }
                override fun timeout(): Timeout = Timeout.NONE
                override fun close() = Unit
            }
            val body = object : ResponseBody() {
                override fun contentType(): MediaType = "application/x-ndjson".toMediaType()
                override fun contentLength(): Long = -1L
                override fun source(): BufferedSource = source.buffer()
            }
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "application/x-ndjson")
                .body(body)
                .build()
        }

        val streamProvider = OllamaProvider(
            credentialVault = InMemoryDevCredentialVault(),
            httpClient = midStreamClient,
            ioDispatcher = Dispatchers.IO,
        )

        val collected = mutableListOf<ChatChunk>()
        var streamCaughtCancel = false
        val streamJob = launch(Dispatchers.Default) {
            try {
                streamProvider.streamChat(
                    profile = ollamaProfile(),
                    model = modelFor("llama3.2:latest"),
                    messages = listOf(ChatMessage("u2", "c1", MessageRole.USER, "Stream then cancel")),
                ).collect { chunk ->
                    collected.add(chunk)
                    firstChunkReceived.countDown()
                }
            } catch (_: CancellationException) {
                streamCaughtCancel = true
            }
        }
        assertTrue("Expected first NDJSON chunk", firstChunkReceived.await(3, TimeUnit.SECONDS))
        delay(20)
        streamJob.cancel()
        streamJob.join()

        assertEquals("First chunk ", collected.joinToString("") { it.deltaText })
        assertFalse("Must never emit final chunk when canceled", collected.any { it.isFinal })
        assertTrue("OkHttp call must be canceled promptly mid-stream", streamCanceled.get())
        assertTrue("Mid-stream cancellation must propagate CancellationException", streamCaughtCancel)
    }

    @Test
    fun discoverModels_parsesTagsPreservingExactTagsAndMetadataWithoutFabricatingCapabilities() = runTest {
        val tagsJson = """
            {
              "models": [
                {
                  "name": "llama3.2:latest",
                  "model": "llama3.2:latest",
                  "modified_at": "2026-01-10T10:00:00Z",
                  "size": 2147483648,
                  "digest": "abc123",
                  "details": {
                    "format": "gguf",
                    "family": "llama",
                    "parameter_size": "3.2B",
                    "quantization_level": "Q4_K_M"
                  }
                },
                {
                  "name": "qwen2.5-coder:7b-instruct-q4_K_M",
                  "model": "qwen2.5-coder:7b-instruct-q4_K_M",
                  "size": 524288000,
                  "details": {
                    "format": "gguf",
                    "family": "qwen2",
                    "parameter_size": "7B",
                    "quantization_level": "Q4_K_M"
                  }
                },
                {
                  "name": "llama3.2:latest",
                  "model": "llama3.2:latest",
                  "size": 2147483648
                }
              ]
            }
        """.trimIndent()

        val capturedUrl = AtomicReference<String?>()
        val client = clientWith { chain ->
            capturedUrl.set(chain.request().url.toString())
            assertNull(chain.request().header("Authorization"))
            okResponse(chain.request(), tagsJson, "application/json")
        }

        val provider = OllamaProvider(
            credentialVault = InMemoryDevCredentialVault(),
            httpClient = client,
            ioDispatcher = Dispatchers.Unconfined,
        )

        val result = provider.discoverModels(ollamaProfile(baseUrl = "http://127.0.0.1:11434/api/tags"))
        assertTrue(result.isSuccess)
        assertEquals("http://127.0.0.1:11434/api/tags", capturedUrl.get())

        val models = result.getOrThrow()
        assertEquals(2, models.size) // deduplicated

        val llama = models[0]
        assertEquals("llama3.2:latest", llama.id)
        assertEquals("llama3.2:latest", llama.displayName)
        assertTrue(llama.description.contains("3.2B"))
        assertTrue(llama.description.contains("Q4_K_M"))
        assertTrue(llama.description.contains("GGUF"))
        assertTrue(llama.description.contains("2.0 GB"))
        assertTrue(llama.capabilities.supportsStreaming)
        assertTrue(llama.capabilities.supportsSystemPrompt)
        assertFalse("Must not fabricate vision support from /api/tags", llama.capabilities.supportsVision)
        assertFalse("Must not fabricate tool calling from /api/tags", llama.capabilities.supportsToolCalling)
        assertNull("Must not fabricate context window from /api/tags", llama.capabilities.contextWindowTokens)

        val qwen = models[1]
        assertEquals("qwen2.5-coder:7b-instruct-q4_K_M", qwen.id)
        assertTrue(qwen.description.contains("500 MB"))
    }

    @Test
    fun discoverModels_failsCleanlyOnEmptyModelsMalformedJsonOversizedPayloadAndOffline() = runTest {
        var mode = "empty"
        val client = clientWith { chain ->
            when (mode) {
                "empty" -> okResponse(chain.request(), """{"models":[]}""", "application/json")
                "malformed" -> okResponse(chain.request(), """{"models": [broken""", "application/json")
                "missing_field" -> okResponse(chain.request(), """{"status":"ok"}""", "application/json")
                "oversized" -> okResponse(chain.request(), """{"models":[{"name":"${"x".repeat(512)}"}]}""", "application/json")
                "offline" -> throw ConnectException("Connection refused")
                else -> okResponse(chain.request(), "{}", "application/json")
            }
        }

        val provider = OllamaProvider(
            credentialVault = InMemoryDevCredentialVault(),
            httpClient = client,
            ioDispatcher = Dispatchers.Unconfined,
            maxTagsResponseBytes = 128L,
        )

        mode = "empty"
        val emptyRes = provider.discoverModels(ollamaProfile())
        assertTrue(emptyRes.isFailure)
        assertTrue(emptyRes.exceptionOrNull()!!.message!!.contains("ollama pull", ignoreCase = true))

        mode = "malformed"
        assertTrue(provider.discoverModels(ollamaProfile()).exceptionOrNull() is ProviderError.MalformedResponse)

        mode = "missing_field"
        assertTrue(provider.discoverModels(ollamaProfile()).exceptionOrNull() is ProviderError.MalformedResponse)

        mode = "oversized"
        assertTrue(provider.discoverModels(ollamaProfile()).exceptionOrNull() is ProviderError.MalformedResponse)

        mode = "offline"
        assertTrue(provider.discoverModels(ollamaProfile()).exceptionOrNull() is ProviderError.OllamaUnavailable)
    }

    @Test
    fun testConnection_verifiesNoKeyRequiredOptionalBearerEmptyModelsAndOffline() = runTest {
        val vault = InMemoryDevCredentialVault()
        val optionalToken = "proxy-bearer-secret-42424242"
        vault.storeKey("vault_key_ollama_opt", optionalToken.toCharArray())

        val seenAuthHeader = AtomicReference<String?>()
        var mode = "with_models"
        val client = clientWith { chain ->
            seenAuthHeader.set(chain.request().header("Authorization"))
            when (mode) {
                "with_models" -> okResponse(
                    chain.request(),
                    """{"models":[{"name":"llama3.2:latest"},{"name":"mistral:7b"}]}""",
                    "application/json",
                )
                "empty_models" -> okResponse(chain.request(), """{"models":[]}""", "application/json")
                "offline" -> throw ConnectException("Connection refused")
                else -> okResponse(chain.request(), "{}", "application/json", 500)
            }
        }

        val provider = OllamaProvider(
            credentialVault = vault,
            httpClient = client,
            ioDispatcher = Dispatchers.Unconfined,
        )

        // 1. Local Ollama without any API key succeeds and reports installed count
        val localRes = provider.testConnection(ollamaProfile(baseUrl = "http://127.0.0.1:11434"))
        assertTrue(localRes.success)
        assertFalse(localRes.isSimulated)
        assertNull(seenAuthHeader.get())
        assertTrue(localRes.detail.contains("2 installed model(s)"))

        // 2. Reachable Ollama with 0 models succeeds with actionable `ollama pull` guidance
        mode = "empty_models"
        val emptyRes = provider.testConnection(ollamaProfile(baseUrl = "http://10.0.2.2:11434"))
        assertTrue(emptyRes.success)
        assertTrue(emptyRes.headline.contains("no models", ignoreCase = true))
        assertTrue(emptyRes.detail.contains("ollama pull", ignoreCase = true))

        // 3. Optional reverse-proxy Bearer token is sent ONLY when stored in vault
        mode = "with_models"
        val proxyRes = provider.testConnection(
            ollamaProfile(
                baseUrl = "https://ollama.tailnet.example.com",
                credAlias = "vault_key_ollama_opt",
            ),
        )
        assertTrue(proxyRes.success)
        assertEquals("Bearer $optionalToken", seenAuthHeader.get())

        // 4. Offline Ollama server returns clear unavailable status
        mode = "offline"
        val offlineRes = provider.testConnection(ollamaProfile(baseUrl = "http://127.0.0.1:11434"))
        assertFalse(offlineRes.success)
        assertTrue(offlineRes.headline.contains("Ollama", ignoreCase = true))
    }

    @Test
    fun safeRedirects_blocksCrossHostCrossPortHttpsDowngradeAndAllowsSameHost() = runTest {
        var redirectLocation = "http://192.168.1.99:11434/api/tags"
        var hopCount = 0
        val client = clientWith { chain ->
            hopCount++
            if (hopCount == 1) {
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(307)
                    .message("Temporary Redirect")
                    .header("Location", redirectLocation)
                    .body("".toResponseBody("text/plain".toMediaType()))
                    .build()
            } else {
                okResponse(chain.request(), """{"models":[{"name":"llama3.2:latest"}]}""", "application/json")
            }
        }

        val provider = OllamaProvider(
            credentialVault = InMemoryDevCredentialVault(),
            httpClient = client,
            ioDispatcher = Dispatchers.Unconfined,
        )

        // 1. Cross-host redirect blocked
        hopCount = 0
        redirectLocation = "http://192.168.1.99:11434/api/tags"
        val crossHost = provider.discoverModels(ollamaProfile(baseUrl = "http://192.168.1.50:11434"))
        assertTrue(crossHost.exceptionOrNull() is ProviderError.InvalidEndpointConfig)
        assertEquals(1, hopCount)

        // 2. Cross-port redirect blocked
        hopCount = 0
        redirectLocation = "http://127.0.0.1:8080/api/tags"
        val crossPort = provider.discoverModels(ollamaProfile(baseUrl = "http://127.0.0.1:11434"))
        assertTrue(crossPort.exceptionOrNull() is ProviderError.InvalidEndpointConfig)
        assertEquals(1, hopCount)

        // 3. HTTPS -> HTTP downgrade blocked
        hopCount = 0
        redirectLocation = "http://ollama.proxy.example.com/api/tags"
        val downgrade = provider.discoverModels(ollamaProfile(baseUrl = "https://ollama.proxy.example.com"))
        assertTrue(downgrade.exceptionOrNull() is ProviderError.InvalidEndpointConfig)
        assertEquals(1, hopCount)

        // 4. Same-host, same-port, same-scheme redirect allowed
        hopCount = 0
        redirectLocation = "/v2/api/tags"
        val sameHost = provider.discoverModels(ollamaProfile(baseUrl = "http://127.0.0.1:11434"))
        assertTrue(sameHost.isSuccess)
        assertEquals(2, hopCount)
    }
}
