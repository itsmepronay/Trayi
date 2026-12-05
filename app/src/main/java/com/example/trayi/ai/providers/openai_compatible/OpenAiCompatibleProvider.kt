package com.example.trayi.ai.providers.openai_compatible

import com.example.trayi.ai.contracts.ChatChunk
import com.example.trayi.ai.contracts.ChatMessage
import com.example.trayi.ai.contracts.ChatProvider
import com.example.trayi.ai.contracts.ConnectionTestResult
import com.example.trayi.ai.contracts.CredentialRetrievalResult
import com.example.trayi.ai.contracts.CredentialVault
import com.example.trayi.ai.contracts.GenerationConfig
import com.example.trayi.ai.contracts.MessageRole
import com.example.trayi.ai.contracts.MessageStatus
import com.example.trayi.ai.contracts.ModelCapabilities
import com.example.trayi.ai.contracts.ModelInfo
import com.example.trayi.ai.contracts.ProviderError
import com.example.trayi.ai.contracts.ProviderProfile
import com.example.trayi.ai.contracts.ProviderType
import com.example.trayi.ai.contracts.TokenUsage
import com.example.trayi.core.security.EndpointValidator
import com.squareup.moshi.JsonDataException
import com.squareup.moshi.JsonEncodingException
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSource
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Live HTTPS OpenAI-compatible Chat Completions adapter with SSE streaming,
 * structured cancellation, safe redirect protection, and secret-safe diagnostics.
 */
class OpenAiCompatibleProvider(
    private val credentialVault: CredentialVault,
    private val httpClient: OkHttpClient = createDefaultHttpClient(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ChatProvider {

    override val providerType: ProviderType = ProviderType.OPENAI_COMPATIBLE
    override val displayName: String = ProviderType.OPENAI_COMPATIBLE.displayName
    override val isDevelopmentMock: Boolean = false

    override suspend fun discoverModels(profile: ProviderProfile): Result<List<ModelInfo>> {
        val configuredId = profile.defaultModelId.trim().ifBlank { "custom-model" }
        val configuredModel = ModelInfo(
            id = configuredId,
            providerProfileId = profile.id,
            providerType = ProviderType.OPENAI_COMPATIBLE,
            displayName = configuredId,
            description = "Configured model on ${profile.displayName}. Feature support varies by compatible server.",
            capabilities = ModelCapabilities(
                supportsStreaming = true,
                supportsVision = false,
                supportsToolCalling = false,
                supportsSystemPrompt = true,
            ),
            isDevelopmentMock = false,
        )
        return Result.success(listOf(configuredModel))
    }

    override fun streamChat(
        profile: ProviderProfile,
        model: ModelInfo,
        messages: List<ChatMessage>,
        config: GenerationConfig,
    ): Flow<ChatChunk> = flow {
        val urlCheck = EndpointValidator.validateEndpointUrl(profile.baseUrl, profile.providerType)
        if (!urlCheck.isValid || urlCheck.normalizedUrl == null) {
            throw ProviderError.InvalidEndpointConfig(
                urlCheck.errorMessage ?: "Invalid OpenAI-compatible base URL.",
            )
        }

        val headerCheck = EndpointValidator.validateCustomHeaders(profile.customHeaders)
        if (!headerCheck.isValid) {
            throw ProviderError.InvalidEndpointConfig(
                headerCheck.errorMessage ?: "Invalid custom headers.",
            )
        }

        val targetUrl = buildChatCompletionsUrl(urlCheck.normalizedUrl)
        val payloadJson = buildChatRequestJson(model.id, messages, config)
        val payloadBytes = payloadJson.toByteArray(Charsets.UTF_8)
        if (payloadBytes.size > EndpointValidator.MAX_REQUEST_BODY_BYTES) {
            throw ProviderError.InvalidEndpointConfig(
                "Conversation payload exceeds the ${EndpointValidator.MAX_REQUEST_BODY_BYTES / 1024} KB request limit.",
            )
        }

        val activeCallRef = AtomicReference<Call?>(null)
        val completionHandle = currentCoroutineContext().job.invokeOnCompletion {
            activeCallRef.get()?.cancel()
        }

        var response: Response? = null
        try {
            val request = buildAuthorizedRequest(
                url = targetUrl,
                profile = profile,
                customHeaders = headerCheck.sanitizedHeaders,
                isPost = true,
                jsonBodyBytes = payloadBytes,
            )

            response = executeWithSafeRedirects(
                initialRequest = request,
                profile = profile,
                activeCallRef = activeCallRef,
            )

            if (!response.isSuccessful) {
                throw mapHttpError(response, model.id)
            }

            val body = response.body
                ?: throw ProviderError.MalformedResponse("Provider returned an empty response body.")

            val contentType = response.header("Content-Type").orEmpty().lowercase()
            if (contentType.contains("text/event-stream")) {
                parseSseStream(
                    source = body.source(),
                    emitChunk = { chunk ->
                        currentCoroutineContext().ensureActive()
                        emit(chunk)
                    },
                )
            } else {
                parseNonStreamingJson(
                    source = body.source(),
                    emitChunk = { chunk ->
                        currentCoroutineContext().ensureActive()
                        emit(chunk)
                    },
                )
            }
        } catch (e: CancellationException) {
            activeCallRef.get()?.cancel()
            throw e
        } catch (e: ProviderError) {
            throw e
        } catch (e: SocketTimeoutException) {
            throw ProviderError.Timeout()
        } catch (e: IOException) {
            currentCoroutineContext().ensureActive()
            throw ProviderError.NetworkFailure(
                EndpointValidator.redactSecretsInText(
                    "Connection failed or was interrupted before completion.",
                ),
            )
        } finally {
            completionHandle.dispose()
            response?.close()
            activeCallRef.set(null)
        }
    }.flowOn(ioDispatcher)

    override suspend fun testConnection(profile: ProviderProfile): ConnectionTestResult =
        withContext(ioDispatcher) {
            val urlCheck = EndpointValidator.validateEndpointUrl(profile.baseUrl, profile.providerType)
            if (!urlCheck.isValid || urlCheck.normalizedUrl == null) {
                return@withContext ConnectionTestResult(
                    success = false,
                    headline = "Invalid endpoint URL",
                    detail = urlCheck.errorMessage ?: "Enter a valid HTTPS base URL.",
                )
            }

            val headerCheck = EndpointValidator.validateCustomHeaders(profile.customHeaders)
            if (!headerCheck.isValid) {
                return@withContext ConnectionTestResult(
                    success = false,
                    headline = "Invalid custom headers",
                    detail = headerCheck.errorMessage ?: "Check custom header syntax.",
                )
            }

            val activeCallRef = AtomicReference<Call?>(null)
            val startNanos = System.nanoTime()
            var response: Response? = null
            try {
                val modelsUrl = buildModelsUrl(urlCheck.normalizedUrl)
                val request = buildAuthorizedRequest(
                    url = modelsUrl,
                    profile = profile,
                    customHeaders = headerCheck.sanitizedHeaders,
                    isPost = false,
                    jsonBodyBytes = null,
                )

                response = executeWithSafeRedirects(
                    initialRequest = request,
                    profile = profile,
                    activeCallRef = activeCallRef,
                )
                val latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

                when {
                    response.isSuccessful -> {
                        val bodyText = readBoundedUtf8(response.body?.source(), MAX_ERROR_BODY_BYTES)
                        val count = countDiscoveredModels(bodyText)
                        val detail = if (count != null) {
                            "HTTPS connection verified ($latencyMs ms). Endpoint listed $count model(s)."
                        } else {
                            "HTTPS connection verified ($latencyMs ms)."
                        }
                        ConnectionTestResult(
                            success = true,
                            headline = "Connected to ${profile.displayName}",
                            detail = detail,
                            latencyMs = latencyMs,
                            isSimulated = false,
                        )
                    }
                    response.code == 404 || response.code == 405 -> {
                        ConnectionTestResult(
                            success = true,
                            headline = "Endpoint reachable (/models unsupported)",
                            detail = "HTTPS host responded (HTTP ${response.code}, $latencyMs ms). Some OpenAI-compatible gateways only expose /chat/completions—verify by sending a chat message.",
                            latencyMs = latencyMs,
                            isSimulated = false,
                        )
                    }
                    else -> {
                        val mapped = mapHttpError(response, profile.defaultModelId)
                        ConnectionTestResult(
                            success = false,
                            headline = mapped.title,
                            detail = mapped.userMessage,
                            latencyMs = latencyMs,
                            isSimulated = false,
                        )
                    }
                }
            } catch (e: ProviderError) {
                ConnectionTestResult(
                    success = false,
                    headline = e.title,
                    detail = e.userMessage,
                    isSimulated = false,
                )
            } catch (_: SocketTimeoutException) {
                ConnectionTestResult(
                    success = false,
                    headline = "Connection timed out",
                    detail = "The endpoint did not respond before the timeout elapsed.",
                    isSimulated = false,
                )
            } catch (_: IOException) {
                ConnectionTestResult(
                    success = false,
                    headline = "Network connection failed",
                    detail = "Could not reach ${urlCheck.normalizedUrl}. Verify internet access, TLS certificate, and host name.",
                    isSimulated = false,
                )
            } finally {
                response?.close()
                activeCallRef.set(null)
            }
        }

    private suspend fun buildAuthorizedRequest(
        url: String,
        profile: ProviderProfile,
        customHeaders: Map<String, String>,
        isPost: Boolean,
        jsonBodyBytes: ByteArray?,
    ): Request {
        val builder = Request.Builder()
            .url(url)
            .header("Accept", if (isPost) "text/event-stream, application/json" else "application/json")

        for ((name, value) in customHeaders) {
            builder.header(name, value)
        }

        val credAlias = profile.credentialRef?.keyAlias
        val shouldAttemptKeyLookup = profile.requiresApiKey || profile.credentialRef?.hasStoredSecret == true

        if (shouldAttemptKeyLookup) {
            if (credAlias.isNullOrBlank()) {
                if (profile.requiresApiKey) {
                    throw ProviderError.MissingCredentials(profile.displayName)
                }
            } else {
                when (val lookup = credentialVault.retrieveKey(credAlias)) {
                    is CredentialRetrievalResult.Found -> {
                        try {
                            val token = String(lookup.secretChars).trim()
                            if (token.isEmpty()) {
                                throw ProviderError.MissingCredentials(profile.displayName)
                            }
                            builder.header("Authorization", "Bearer $token")
                        } finally {
                            lookup.secretChars.fill('\u0000')
                        }
                    }
                    is CredentialRetrievalResult.Missing -> {
                        if (profile.requiresApiKey) {
                            throw ProviderError.MissingCredentials(profile.displayName)
                        }
                    }
                    is CredentialRetrievalResult.Corrupted -> {
                        throw ProviderError.InvalidCredentials(lookup.reason)
                    }
                    is CredentialRetrievalResult.KeyUnavailable -> {
                        throw ProviderError.InvalidCredentials(lookup.reason)
                    }
                }
            }
        }

        if (isPost && jsonBodyBytes != null) {
            builder.post(jsonBodyBytes.toRequestBody(JSON_MEDIA_TYPE))
        } else {
            builder.get()
        }
        return builder.build()
    }

    private fun executeWithSafeRedirects(
        initialRequest: Request,
        profile: ProviderProfile,
        activeCallRef: AtomicReference<Call?>,
    ): Response {
        var currentRequest = initialRequest
        var hopCount = 0

        while (true) {
            val call = httpClient.newCall(currentRequest)
            activeCallRef.set(call)
            val response = call.execute()

            if (response.code !in REDIRECT_STATUS_CODES) {
                return response
            }

            val location = response.header("Location")
            val statusCode = response.code
            response.close()

            hopCount++
            if (hopCount > MAX_REDIRECT_HOPS) {
                throw ProviderError.InvalidEndpointConfig(
                    "Endpoint exceeded the maximum of $MAX_REDIRECT_HOPS redirects.",
                )
            }

            val redirectCheck = EndpointValidator.validateRedirectTarget(
                originalUrl = currentRequest.url.toString(),
                locationHeader = location,
                providerType = profile.providerType,
            )
            if (!redirectCheck.allowed || redirectCheck.resolvedUrl == null) {
                throw ProviderError.InvalidEndpointConfig(
                    redirectCheck.rejectionReason
                        ?: "Blocked unsafe redirect to protect credentials.",
                )
            }

            val nextBuilder = currentRequest.newBuilder().url(redirectCheck.resolvedUrl)
            if (statusCode == 303) {
                nextBuilder.get()
            }
            currentRequest = nextBuilder.build()
        }
    }

    private suspend fun parseSseStream(
        source: BufferedSource,
        emitChunk: suspend (ChatChunk) -> Unit,
    ) {
        var totalBytesRead = 0L
        var emittedAnyText = false
        var sawDoneMarker = false
        var lastFinishReason: String? = null
        var lastUsage: TokenUsage? = null

        while (true) {
            currentCoroutineContext().ensureActive()
            val rawLine = readBoundedLine(source, EndpointValidator.MAX_SSE_LINE_CHARS) ?: break
            totalBytesRead += rawLine.length + 1
            if (totalBytesRead > EndpointValidator.MAX_RESPONSE_BODY_BYTES) {
                throw ProviderError.MalformedResponse(
                    "Response stream exceeded the ${EndpointValidator.MAX_RESPONSE_BODY_BYTES / (1024 * 1024)} MB safety limit.",
                )
            }

            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith(":")) {
                continue
            }
            if (!trimmed.startsWith("data:")) {
                // Ignore standard SSE metadata lines like event:, id:, retry:
                continue
            }

            val dataPayload = trimmed.removePrefix("data:").trim()
            if (dataPayload.isEmpty()) continue
            if (dataPayload == "[DONE]") {
                sawDoneMarker = true
                break
            }

            val parsed = parseCompletionFrame(dataPayload)
            if (parsed.usage != null) {
                lastUsage = parsed.usage
            }
            if (parsed.finishReason != null) {
                lastFinishReason = parsed.finishReason
            }
            if (parsed.textDelta.isNotEmpty()) {
                emittedAnyText = true
                emitChunk(
                    ChatChunk(
                        deltaText = parsed.textDelta,
                        isFinal = false,
                        finishReason = parsed.finishReason,
                        usage = parsed.usage,
                    ),
                )
            }
        }

        if (!sawDoneMarker && lastFinishReason == null) {
            if (emittedAnyText) {
                throw ProviderError.NetworkFailure(
                    "Stream ended unexpectedly before completion. Partial output was kept as incomplete.",
                )
            } else {
                throw ProviderError.MalformedResponse(
                    "Stream closed before returning a valid response.",
                )
            }
        }

        if (!emittedAnyText) {
            throw ProviderError.MalformedResponse("Provider returned an empty streaming response.")
        }

        emitChunk(
            ChatChunk(
                deltaText = "",
                isFinal = true,
                finishReason = lastFinishReason ?: "stop",
                usage = lastUsage,
            ),
        )
    }

    private fun readBoundedLine(source: BufferedSource, maxChars: Int): String? {
        if (source.exhausted()) return null
        val newlineIndex = source.indexOf('\n'.code.toByte(), 0L, maxChars.toLong() + 1L)
        return when {
            newlineIndex >= 0L -> {
                val line = source.readUtf8(newlineIndex)
                source.skip(1L) // consume '\n'
                line.removeSuffix("\r")
            }
            source.buffer.size > maxChars -> {
                throw ProviderError.MalformedResponse(
                    "Streaming event exceeded maximum safe line length.",
                )
            }
            else -> {
                val remainder = source.readUtf8()
                if (remainder.length > maxChars) {
                    throw ProviderError.MalformedResponse(
                        "Streaming event exceeded maximum safe line length.",
                    )
                }
                remainder.removeSuffix("\r")
            }
        }
    }

    private suspend fun parseNonStreamingJson(
        source: BufferedSource,
        emitChunk: suspend (ChatChunk) -> Unit,
    ) {
        val rawBody = readBoundedUtf8(source, EndpointValidator.MAX_RESPONSE_BODY_BYTES)
        if (rawBody.isBlank()) {
            throw ProviderError.MalformedResponse("Provider returned an empty response.")
        }
        val parsed = parseCompletionFrame(rawBody)
        if (parsed.textDelta.isBlank()) {
            throw ProviderError.MalformedResponse("Provider response did not include assistant text.")
        }
        emitChunk(
            ChatChunk(
                deltaText = parsed.textDelta,
                isFinal = true,
                finishReason = parsed.finishReason ?: "stop",
                usage = parsed.usage,
            ),
        )
    }

    private data class ParsedFrame(
        val textDelta: String = "",
        val finishReason: String? = null,
        val usage: TokenUsage? = null,
        val errorMessage: String? = null,
    )

    private fun parseCompletionFrame(json: String): ParsedFrame {
        var textDelta = ""
        var finishReason: String? = null
        var usage: TokenUsage? = null
        var errorMessage: String? = null

        try {
            val buffer = Buffer().writeUtf8(json)
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
                    throw ProviderError.MalformedResponse("Expected JSON object in provider response.")
                }
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "choices" -> {
                            if (reader.peek() == JsonReader.Token.BEGIN_ARRAY) {
                                reader.beginArray()
                                var firstParsed = false
                                while (reader.hasNext()) {
                                    if (!firstParsed && reader.peek() == JsonReader.Token.BEGIN_OBJECT) {
                                        firstParsed = true
                                        reader.beginObject()
                                        while (reader.hasNext()) {
                                            when (reader.nextName()) {
                                                "delta" -> {
                                                    val extracted = readContentObject(reader)
                                                    if (extracted.isNotEmpty()) textDelta += extracted
                                                }
                                                "message" -> {
                                                    val extracted = readContentObject(reader)
                                                    if (extracted.isNotEmpty()) textDelta += extracted
                                                }
                                                "finish_reason" -> {
                                                    if (reader.peek() == JsonReader.Token.NULL) {
                                                        reader.nextNull<Unit>()
                                                    } else {
                                                        finishReason = reader.nextString()
                                                    }
                                                }
                                                else -> reader.skipValue()
                                            }
                                        }
                                        reader.endObject()
                                    } else {
                                        reader.skipValue()
                                    }
                                }
                                reader.endArray()
                            } else {
                                reader.skipValue()
                            }
                        }
                        "usage" -> {
                            usage = readUsageObject(reader)
                        }
                        "error" -> {
                            errorMessage = readErrorMessage(reader)
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
        } catch (e: ProviderError) {
            throw e
        } catch (_: JsonDataException) {
            throw ProviderError.MalformedResponse("Malformed JSON event received from provider.")
        } catch (_: JsonEncodingException) {
            throw ProviderError.MalformedResponse("Malformed JSON syntax received from provider.")
        } catch (_: Exception) {
            throw ProviderError.MalformedResponse("Unable to parse provider response payload.")
        }

        if (errorMessage != null) {
            throw ProviderError.ServerError()
        }

        return ParsedFrame(
            textDelta = textDelta,
            finishReason = finishReason,
            usage = usage,
            errorMessage = errorMessage,
        )
    }

    private fun readContentObject(reader: JsonReader): String {
        if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
            reader.skipValue()
            return ""
        }
        val sb = StringBuilder()
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "content" -> {
                    when (reader.peek()) {
                        JsonReader.Token.STRING -> sb.append(reader.nextString())
                        JsonReader.Token.NULL -> reader.nextNull<Unit>()
                        JsonReader.Token.BEGIN_ARRAY -> {
                            reader.beginArray()
                            while (reader.hasNext()) {
                                if (reader.peek() == JsonReader.Token.BEGIN_OBJECT) {
                                    reader.beginObject()
                                    while (reader.hasNext()) {
                                        when (reader.nextName()) {
                                            "text" -> if (reader.peek() == JsonReader.Token.STRING) {
                                                sb.append(reader.nextString())
                                            } else {
                                                reader.skipValue()
                                            }
                                            else -> reader.skipValue()
                                        }
                                    }
                                    reader.endObject()
                                } else {
                                    reader.skipValue()
                                }
                            }
                            reader.endArray()
                        }
                        else -> reader.skipValue()
                    }
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return sb.toString()
    }

    private fun readUsageObject(reader: JsonReader): TokenUsage? {
        if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
            reader.skipValue()
            return null
        }
        var prompt: Int? = null
        var completion: Int? = null
        var total: Int? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "prompt_tokens" -> if (reader.peek() == JsonReader.Token.NUMBER) prompt = reader.nextInt() else reader.skipValue()
                "completion_tokens" -> if (reader.peek() == JsonReader.Token.NUMBER) completion = reader.nextInt() else reader.skipValue()
                "total_tokens" -> if (reader.peek() == JsonReader.Token.NUMBER) total = reader.nextInt() else reader.skipValue()
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        if (prompt == null && completion == null && total == null) return null
        return TokenUsage(
            promptTokens = prompt,
            completionTokens = completion,
            totalTokens = total,
            isEstimated = false,
        )
    }

    private fun readErrorMessage(reader: JsonReader): String? {
        return when (reader.peek()) {
            JsonReader.Token.STRING -> reader.nextString()
            JsonReader.Token.BEGIN_OBJECT -> {
                var msg: String? = null
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "message" -> if (reader.peek() == JsonReader.Token.STRING) msg = reader.nextString() else reader.skipValue()
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                msg
            }
            else -> {
                reader.skipValue()
                null
            }
        }
    }

    private fun mapHttpError(response: Response, modelId: String): ProviderError {
        val statusCode = response.code
        val retryAfter = response.header("Retry-After")?.trim()?.toIntOrNull()
        val bodySnippet = readBoundedUtf8(response.body?.source(), MAX_ERROR_BODY_BYTES)
        val parsed = parseErrorEnvelope(bodySnippet)
        val combinedSignal = listOfNotNull(parsed.code, parsed.type, parsed.message)
            .joinToString(" ")
            .lowercase()

        val safeSnippet = parsed.message
            ?.let { EndpointValidator.redactSecretsInText(it) }
            ?.take(220)

        return when (statusCode) {
            401 -> ProviderError.InvalidCredentials(
                "Authentication failed (HTTP 401). Verify your API key is valid and active.",
            )
            402 -> ProviderError.InsufficientCredits(
                "Your provider reported insufficient credits or billing setup required (HTTP 402).",
            )
            403 -> {
                if (combinedSignal.contains("quota") || combinedSignal.contains("billing") || combinedSignal.contains("credit")) {
                    ProviderError.InsufficientCredits(
                        "Your provider rejected the request due to billing or quota limits (HTTP 403).",
                    )
                } else {
                    ProviderError.InvalidCredentials(
                        "Access denied by provider (HTTP 403). Verify your API key permissions and model access.",
                    )
                }
            }
            404 -> {
                if (combinedSignal.contains("model")) {
                    ProviderError.UnsupportedModel(modelId)
                } else {
                    ProviderError.InvalidEndpointConfig(
                        "Endpoint path not found (HTTP 404). Verify the base URL (usually ending in /v1) and model ID.",
                    )
                }
            }
            429 -> {
                if (combinedSignal.contains("insufficient_quota") || combinedSignal.contains("quota exceeded") || combinedSignal.contains("billing")) {
                    ProviderError.InsufficientCredits(
                        "Your provider account has insufficient API quota or credits (HTTP 429). Check your provider billing dashboard.",
                    )
                } else {
                    ProviderError.RateLimited(retryAfterSeconds = retryAfter)
                }
            }
            in 500..599 -> ProviderError.ServerError(statusCode = statusCode)
            else -> ProviderError.InvalidEndpointConfig(
                safeSnippet?.let { "Provider rejected request (HTTP $statusCode): $it" }
                    ?: "Provider rejected request (HTTP $statusCode).",
            )
        }
    }

    private data class ErrorEnvelope(
        val code: String? = null,
        val type: String? = null,
        val message: String? = null,
    )

    private fun parseErrorEnvelope(rawBody: String): ErrorEnvelope {
        if (rawBody.isBlank()) return ErrorEnvelope()
        return try {
            val buffer = Buffer().writeUtf8(rawBody)
            var code: String? = null
            var type: String? = null
            var message: String? = null
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) return ErrorEnvelope()
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "error" -> {
                            when (reader.peek()) {
                                JsonReader.Token.BEGIN_OBJECT -> {
                                    reader.beginObject()
                                    while (reader.hasNext()) {
                                        when (reader.nextName()) {
                                            "code" -> if (reader.peek() == JsonReader.Token.STRING) code = reader.nextString() else reader.skipValue()
                                            "type" -> if (reader.peek() == JsonReader.Token.STRING) type = reader.nextString() else reader.skipValue()
                                            "message" -> if (reader.peek() == JsonReader.Token.STRING) message = reader.nextString() else reader.skipValue()
                                            else -> reader.skipValue()
                                        }
                                    }
                                    reader.endObject()
                                }
                                JsonReader.Token.STRING -> message = reader.nextString()
                                else -> reader.skipValue()
                            }
                        }
                        "message" -> if (reader.peek() == JsonReader.Token.STRING) message = reader.nextString() else reader.skipValue()
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
            ErrorEnvelope(code = code, type = type, message = message)
        } catch (_: Exception) {
            ErrorEnvelope()
        }
    }

    private fun countDiscoveredModels(rawBody: String): Int? {
        if (rawBody.isBlank()) return null
        return try {
            val buffer = Buffer().writeUtf8(rawBody)
            var count: Int? = null
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) return null
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "data" -> {
                            if (reader.peek() == JsonReader.Token.BEGIN_ARRAY) {
                                var total = 0
                                reader.beginArray()
                                while (reader.hasNext()) {
                                    reader.skipValue()
                                    total++
                                }
                                reader.endArray()
                                count = total
                            } else {
                                reader.skipValue()
                            }
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
            count
        } catch (_: Exception) {
            null
        }
    }

    private fun buildChatRequestJson(
        modelId: String,
        messages: List<ChatMessage>,
        config: GenerationConfig,
    ): String {
        val buffer = Buffer()
        JsonWriter.of(buffer).use { writer ->
            writer.beginObject()
            writer.name("model").value(modelId)
            writer.name("stream").value(true)
            config.temperature?.let { writer.name("temperature").value(it.toDouble()) }
            config.maxOutputTokens?.let { writer.name("max_tokens").value(it) }
            writer.name("messages")
            writer.beginArray()

            if (!config.systemPrompt.isNullOrBlank()) {
                writer.beginObject()
                writer.name("role").value("system")
                writer.name("content").value(config.systemPrompt)
                writer.endObject()
            }

            messages
                .filter { it.content.isNotBlank() && it.status == MessageStatus.COMPLETED }
                .forEach { msg ->
                    writer.beginObject()
                    writer.name("role").value(
                        when (msg.role) {
                            MessageRole.SYSTEM -> "system"
                            MessageRole.USER -> "user"
                            MessageRole.ASSISTANT -> "assistant"
                        },
                    )
                    writer.name("content").value(msg.content)
                    writer.endObject()
                }

            writer.endArray()
            writer.endObject()
        }
        return buffer.readUtf8()
    }

    private fun buildChatCompletionsUrl(normalizedBaseUrl: String): String {
        return if (normalizedBaseUrl.endsWith("/chat/completions", ignoreCase = true)) {
            normalizedBaseUrl
        } else {
            "$normalizedBaseUrl/chat/completions"
        }
    }

    private fun buildModelsUrl(normalizedBaseUrl: String): String {
        val base = normalizedBaseUrl.removeSuffix("/chat/completions")
        return if (base.endsWith("/models", ignoreCase = true)) {
            base
        } else {
            "$base/models"
        }
    }

    private fun readBoundedUtf8(source: BufferedSource?, maxBytes: Int): String {
        if (source == null) return ""
        return try {
            val out = Buffer()
            var remaining = maxBytes.toLong()
            while (remaining > 0L) {
                val read = source.read(out, minOf(remaining, 8192L))
                if (read == -1L) break
                remaining -= read
            }
            out.readUtf8()
        } catch (_: Exception) {
            ""
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private const val MAX_REDIRECT_HOPS = 3
        private const val MAX_ERROR_BODY_BYTES = 16 * 1024

        fun createDefaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(180, TimeUnit.SECONDS)
            // Disable automatic redirects so credentials can NEVER be leaked across hosts
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }
}
