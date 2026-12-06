package com.onlinesimpletools.trayi.ai.providers.openai

import com.onlinesimpletools.trayi.ai.contracts.ChatChunk
import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.ChatProvider
import com.onlinesimpletools.trayi.ai.contracts.ConnectionTestResult
import com.onlinesimpletools.trayi.ai.contracts.CredentialRetrievalResult
import com.onlinesimpletools.trayi.ai.contracts.CredentialVault
import com.onlinesimpletools.trayi.ai.contracts.GenerationConfig
import com.onlinesimpletools.trayi.ai.contracts.MessageStatus
import com.onlinesimpletools.trayi.ai.contracts.ModelCapabilities
import com.onlinesimpletools.trayi.ai.contracts.ModelInfo
import com.onlinesimpletools.trayi.ai.contracts.ProviderError
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.ai.contracts.TokenUsage
import com.onlinesimpletools.trayi.ai.providers.openai_compatible.OpenAiCompatibleProvider
import com.onlinesimpletools.trayi.ai.providers.openai_compatible.OpenAiStyleTransportSupport
import com.onlinesimpletools.trayi.attachments.AttachmentCapabilityResolver
import com.onlinesimpletools.trayi.core.security.EndpointValidator
import com.squareup.moshi.JsonDataException
import com.squareup.moshi.JsonEncodingException
import com.squareup.moshi.JsonReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSource
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Dedicated native OpenAI Chat Completions & Models API adapter.
 *
 * Official OpenAI API references:
 * - Chat Completions (`POST /v1/chat/completions`): https://platform.openai.com/docs/api-reference/chat
 * - Models (`GET /v1/models`): https://platform.openai.com/docs/api-reference/models
 * - API Keys & Organization/Project headers: https://platform.openai.com/api-keys
 *
 * Protocol & security guarantees:
 * - Default HTTPS base URL: `https://api.openai.com/v1`.
 * - Authenticates exclusively via `Authorization: Bearer <API_KEY>` retrieved from
 *   [CredentialVault], zeroing `CharArray` secret material immediately after header creation.
 * - Supports optional non-secret `OpenAI-Organization` and `OpenAI-Project` routing headers
 *   via validated custom headers without treating those identifiers as secrets.
 * - Requests `stream_options: {"include_usage": true}` on streaming requests and never fabricates
 *   token counts when usage is absent.
 * - Adapts model-specific token/sampling/role parameters (`max_completion_tokens`, omitting
 *   unsupported `temperature`, and `developer` role for reasoning models).
 * - Filters clearly non-chat models (embeddings, image/video generation, TTS/Whisper/transcribe,
 *   realtime WebSocket, moderation, legacy completions) without brittle chat-model allowlists.
 * - Reuses [OpenAiStyleTransportSupport] for safe same-host redirects, bounded stream reading,
 *   attachment rejection, and active-key secret redaction.
 */
class OpenAiProvider(
    private val credentialVault: CredentialVault,
    private val httpClient: OkHttpClient = OpenAiCompatibleProvider.createDefaultHttpClient(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxModelsResponseBytes: Long = MAX_MODELS_RESPONSE_BYTES,
) : ChatProvider {

    override val providerType: ProviderType = ProviderType.OPENAI
    override val displayName: String = ProviderType.OPENAI.displayName
    override val isDevelopmentMock: Boolean = false

    override suspend fun discoverModels(profile: ProviderProfile): Result<List<ModelInfo>> =
        withContext(ioDispatcher) {
            val urlCheck = EndpointValidator.validateEndpointUrl(profile.baseUrl, profile.providerType)
            if (!urlCheck.isValid || urlCheck.normalizedUrl == null) {
                return@withContext Result.failure(
                    ProviderError.InvalidEndpointConfig(
                        urlCheck.errorMessage ?: "Invalid OpenAI base URL.",
                    ),
                )
            }

            val headerCheck = EndpointValidator.validateCustomHeaders(profile.customHeaders)
            if (!headerCheck.isValid) {
                return@withContext Result.failure(
                    ProviderError.InvalidEndpointConfig(
                        headerCheck.errorMessage ?: "Invalid custom headers.",
                    ),
                )
            }

            // Without a stored API key, return an explicit offline fallback entry with zero network calls.
            val credAlias = profile.credentialRef?.keyAlias
            if (credAlias.isNullOrBlank() || !credentialVault.hasKey(credAlias)) {
                return@withContext Result.success(explicitFallbackModelsFor(profile))
            }

            val activeCallRef = AtomicReference<Call?>(null)
            coroutineScope {
                val cancelWatcher = launch(ioDispatcher, start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        activeCallRef.get()?.cancel()
                    }
                }
                var response: Response? = null
                try {
                    val modelsUrl = buildModelsUrl(urlCheck.normalizedUrl)
                    val (request, redactor) = buildAuthorizedRequest(
                        url = modelsUrl,
                        profile = profile,
                        customHeaders = headerCheck.sanitizedHeaders,
                        isPost = false,
                        jsonBodyBytes = null,
                    )

                    response = OpenAiStyleTransportSupport.executeWithSafeRedirects(
                        httpClient = httpClient,
                        initialRequest = request,
                        profile = profile,
                        activeCallRef = activeCallRef,
                    )

                    if (!response.isSuccessful) {
                        return@coroutineScope Result.failure(
                            mapHttpError(response, profile.defaultModelId, redactor),
                        )
                    }

                    val rawBody = OpenAiStyleTransportSupport.readBoundedUtf8(
                        source = response.body?.source(),
                        maxBytes = maxModelsResponseBytes,
                        failOnExceed = true,
                    )
                    val parsedModels = parseModelsResponse(rawBody, profile)
                    if (parsedModels.isEmpty()) {
                        return@coroutineScope Result.failure(
                            ProviderError.MalformedResponse(
                                "OpenAI Models API returned no chat-compatible models for this API key.",
                            ),
                        )
                    }
                    Result.success(mergeWithConfiguredDefault(parsedModels, profile))
                } catch (e: CancellationException) {
                    activeCallRef.get()?.cancel()
                    throw e
                } catch (e: ProviderError) {
                    Result.failure(e)
                } catch (_: SocketTimeoutException) {
                    Result.failure(ProviderError.Timeout("OpenAI timed out while loading models."))
                } catch (_: IOException) {
                    Result.failure(ProviderError.NetworkFailure("Could not reach OpenAI to refresh models."))
                } finally {
                    activeCallRef.set(null)
                    cancelWatcher.cancel()
                    response?.close()
                }
            }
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
                urlCheck.errorMessage ?: "Invalid OpenAI base URL.",
            )
        }

        val headerCheck = EndpointValidator.validateCustomHeaders(profile.customHeaders)
        if (!headerCheck.isValid) {
            throw ProviderError.InvalidEndpointConfig(
                headerCheck.errorMessage ?: "Invalid custom headers.",
            )
        }

        val cleanModelId = model.id.trim()
        if (cleanModelId.isEmpty()) {
            throw ProviderError.UnsupportedModel("(empty model ID)")
        }

        val resolvedMessages = AttachmentCapabilityResolver.resolveConversationMessages(
            messages = messages,
            providerType = ProviderType.OPENAI,
            model = model,
        )

        val hasCompletedTurn = resolvedMessages.any {
            it.message.status == MessageStatus.COMPLETED &&
                (it.userText.isNotBlank() || it.attachments.isNotEmpty())
        }
        if (!hasCompletedTurn) {
            throw ProviderError.InvalidEndpointConfig("Cannot send an empty conversation to OpenAI.")
        }

        val paramPolicy = resolveParameterPolicy(cleanModelId)
        val payloadJson = OpenAiStyleTransportSupport.buildResolvedChatCompletionsRequestJson(
            modelId = cleanModelId,
            resolvedMessages = resolvedMessages,
            config = config,
            stream = true,
            includeStreamUsage = true,
            useMaxCompletionTokens = paramPolicy.useMaxCompletionTokens,
            includeTemperature = paramPolicy.supportsCustomTemperature,
            systemRole = paramPolicy.systemRole,
        )
        val payloadBytes = payloadJson.toByteArray(Charsets.UTF_8)
        OpenAiStyleTransportSupport.enforcePayloadSizeLimit(
            payloadBytes = payloadBytes,
            hasBinaryPayloads = resolvedMessages.any { it.hasBinaryPayloads },
        )

        val targetUrl = buildChatCompletionsUrl(urlCheck.normalizedUrl)
        val activeCallRef = AtomicReference<Call?>(null)

        coroutineScope {
            val cancelWatcher = launch(ioDispatcher, start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    activeCallRef.get()?.cancel()
                }
            }
            var response: Response? = null
            try {
                val (request, redactor) = buildAuthorizedRequest(
                    url = targetUrl,
                    profile = profile,
                    customHeaders = headerCheck.sanitizedHeaders,
                    isPost = true,
                    jsonBodyBytes = payloadBytes,
                )

                response = OpenAiStyleTransportSupport.executeWithSafeRedirects(
                    httpClient = httpClient,
                    initialRequest = request,
                    profile = profile,
                    activeCallRef = activeCallRef,
                )

                if (!response.isSuccessful) {
                    throw mapHttpError(response, cleanModelId, redactor)
                }

                val body = response.body
                    ?: throw ProviderError.MalformedResponse("OpenAI returned an empty response body.")

                val contentType = response.header("Content-Type").orEmpty().lowercase()
                if (contentType.contains("text/event-stream")) {
                    parseSseStream(
                        source = body.source(),
                        modelId = cleanModelId,
                        redactor = redactor,
                        emitChunk = { chunk ->
                            currentCoroutineContext().ensureActive()
                            emit(chunk)
                        },
                    )
                } else {
                    parseNonStreamingJson(
                        source = body.source(),
                        modelId = cleanModelId,
                        redactor = redactor,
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
            } catch (_: SocketTimeoutException) {
                throw ProviderError.Timeout("OpenAI timed out while generating a response.")
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
                throw ProviderError.NetworkFailure(
                    "Connection to OpenAI failed or was interrupted before completion.",
                )
            } finally {
                activeCallRef.set(null)
                cancelWatcher.cancel()
                response?.close()
            }
        }
    }.buffer(Channel.RENDEZVOUS).flowOn(ioDispatcher)

    /**
     * Verifies the OpenAI API key and optional OpenAI-Organization / OpenAI-Project routing
     * headers via read-only `GET /v1/models` with zero token generation charges.
     */
    override suspend fun testConnection(profile: ProviderProfile): ConnectionTestResult =
        withContext(ioDispatcher) {
            val urlCheck = EndpointValidator.validateEndpointUrl(profile.baseUrl, profile.providerType)
            if (!urlCheck.isValid || urlCheck.normalizedUrl == null) {
                return@withContext ConnectionTestResult(
                    success = false,
                    headline = "Invalid endpoint URL",
                    detail = urlCheck.errorMessage ?: "Enter a valid HTTPS OpenAI base URL.",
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
            coroutineScope {
                val cancelWatcher = launch(ioDispatcher, start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        activeCallRef.get()?.cancel()
                    }
                }
                val startNanos = System.nanoTime()
                var response: Response? = null
                try {
                    val modelsUrl = buildModelsUrl(urlCheck.normalizedUrl)
                    val (request, redactor) = buildAuthorizedRequest(
                        url = modelsUrl,
                        profile = profile,
                        customHeaders = headerCheck.sanitizedHeaders,
                        isPost = false,
                        jsonBodyBytes = null,
                    )

                    response = OpenAiStyleTransportSupport.executeWithSafeRedirects(
                        httpClient = httpClient,
                        initialRequest = request,
                        profile = profile,
                        activeCallRef = activeCallRef,
                    )
                    val latencyMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

                    if (response.isSuccessful) {
                        val bodyText = OpenAiStyleTransportSupport.readBoundedUtf8(
                            source = response.body?.source(),
                            maxBytes = maxModelsResponseBytes,
                            failOnExceed = true,
                        )
                        val chatModels = runCatching { parseModelsResponse(bodyText, profile) }.getOrNull()
                        val detail = if (chatModels != null) {
                            "Verified OpenAI API key ($latencyMs ms). Found ${chatModels.size} chat-compatible model(s)."
                        } else {
                            "Verified OpenAI API key ($latencyMs ms)."
                        }
                        ConnectionTestResult(
                            success = true,
                            headline = "Connected to ${profile.displayName}",
                            detail = detail,
                            latencyMs = latencyMs,
                            isSimulated = false,
                        )
                    } else {
                        val mapped = mapHttpError(response, profile.defaultModelId, redactor)
                        ConnectionTestResult(
                            success = false,
                            headline = mapped.title,
                            detail = mapped.userMessage,
                            latencyMs = latencyMs,
                            isSimulated = false,
                        )
                    }
                } catch (e: CancellationException) {
                    activeCallRef.get()?.cancel()
                    throw e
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
                        detail = "OpenAI did not respond before the timeout elapsed.",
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
                    activeCallRef.set(null)
                    cancelWatcher.cancel()
                    response?.close()
                }
            }
        }

    private suspend fun buildAuthorizedRequest(
        url: String,
        profile: ProviderProfile,
        customHeaders: Map<String, String>,
        isPost: Boolean,
        jsonBodyBytes: ByteArray?,
    ): Pair<Request, (String) -> String> {
        val builder = Request.Builder()
            .url(url)
            .header("Accept", if (isPost) "text/event-stream, application/json" else "application/json")

        for ((rawName, value) in customHeaders) {
            val canonicalName = when {
                rawName.equals(HEADER_OPENAI_ORGANIZATION, ignoreCase = true) -> HEADER_OPENAI_ORGANIZATION
                rawName.equals(HEADER_OPENAI_PROJECT, ignoreCase = true) -> HEADER_OPENAI_PROJECT
                else -> rawName
            }
            if (value.isNotBlank()) {
                builder.header(canonicalName, value)
            }
        }

        val credAlias = profile.credentialRef?.keyAlias
        if (credAlias.isNullOrBlank()) {
            throw ProviderError.MissingCredentials(profile.displayName)
        }

        var keyPrefix: String? = null
        var keySuffix: String? = null
        var keyLength = 0

        when (val lookup = credentialVault.retrieveKey(credAlias)) {
            is CredentialRetrievalResult.Found -> {
                try {
                    val token = String(lookup.secretChars).trim()
                    if (token.isEmpty()) {
                        throw ProviderError.MissingCredentials(profile.displayName)
                    }
                    keyLength = token.length
                    if (token.length >= 8) {
                        keyPrefix = token.take(4)
                        keySuffix = token.takeLast(4)
                    }
                    builder.header("Authorization", "Bearer $token")
                } finally {
                    lookup.secretChars.fill('\u0000')
                }
            }
            is CredentialRetrievalResult.Missing -> {
                throw ProviderError.MissingCredentials(profile.displayName)
            }
            is CredentialRetrievalResult.Corrupted -> {
                throw ProviderError.InvalidCredentials(lookup.reason)
            }
            is CredentialRetrievalResult.KeyUnavailable -> {
                throw ProviderError.InvalidCredentials(lookup.reason)
            }
        }

        if (isPost && jsonBodyBytes != null) {
            builder.post(jsonBodyBytes.toRequestBody(JSON_MEDIA_TYPE))
        } else {
            builder.get()
        }

        val redactor = OpenAiStyleTransportSupport.createActiveKeyRedactor(
            keyPrefix = keyPrefix,
            keySuffix = keySuffix,
            keyLength = keyLength,
        )
        return builder.build() to redactor
    }

    private suspend fun parseSseStream(
        source: BufferedSource,
        modelId: String,
        redactor: (String) -> String,
        emitChunk: suspend (ChatChunk) -> Unit,
    ) {
        var totalBytesRead = 0L
        var emittedAnyText = false
        var sawDoneMarker = false
        var lastFinishReason: String? = null
        var lastUsage: TokenUsage? = null
        val eventDataBuffer = StringBuilder()

        suspend fun flushEvent(): Boolean {
            if (eventDataBuffer.isEmpty()) return false
            val payload = eventDataBuffer.toString().trim()
            eventDataBuffer.setLength(0)
            if (payload.isEmpty()) return false

            if (payload == "[DONE]") {
                sawDoneMarker = true
                return true
            }

            val frame = parseCompletionFrame(payload)
            if (frame.error != null) {
                throw mapOpenAiErrorEnvelope(
                    httpStatus = statusForErrorEnvelope(frame.error),
                    envelope = frame.error,
                    modelId = modelId,
                    retryAfterSeconds = null,
                    redactor = redactor,
                )
            }

            if (frame.usage != null) {
                lastUsage = frame.usage
            }

            if (frame.textDelta.isNotEmpty()) {
                emittedAnyText = true
                emitChunk(
                    ChatChunk(
                        deltaText = frame.textDelta,
                        isFinal = false,
                        finishReason = frame.finishReason,
                        usage = frame.usage,
                    ),
                )
            }

            if (frame.finishReason != null) {
                lastFinishReason = frame.finishReason
            }
            return false
        }

        while (true) {
            currentCoroutineContext().ensureActive()
            val rawLine = OpenAiStyleTransportSupport.readBoundedLine(
                source = source,
                maxChars = EndpointValidator.MAX_SSE_LINE_CHARS,
            ) ?: break
            totalBytesRead += rawLine.length + 1
            if (totalBytesRead > EndpointValidator.MAX_RESPONSE_BODY_BYTES) {
                throw ProviderError.MalformedResponse(
                    "Response stream exceeded the ${EndpointValidator.MAX_RESPONSE_BODY_BYTES / (1024 * 1024)} MB safety limit.",
                )
            }

            if (rawLine.isEmpty()) {
                val done = flushEvent()
                if (done) break
                continue
            }

            if (rawLine.startsWith(":")) {
                continue
            }

            if (rawLine.startsWith("data:")) {
                val dataLine = rawLine.removePrefix("data:").removePrefix(" ")
                if (eventDataBuffer.length + dataLine.length + 1 > EndpointValidator.MAX_SSE_LINE_CHARS) {
                    throw ProviderError.MalformedResponse(
                        "Streaming event exceeded maximum safe event size.",
                    )
                }
                if (eventDataBuffer.isNotEmpty()) {
                    eventDataBuffer.append('\n')
                }
                eventDataBuffer.append(dataLine)
            }
        }

        currentCoroutineContext().ensureActive()

        if (!sawDoneMarker) {
            flushEvent()
        }

        currentCoroutineContext().ensureActive()

        val hasValidCompletion = sawDoneMarker || lastFinishReason != null
        if (!hasValidCompletion) {
            if (emittedAnyText) {
                throw ProviderError.NetworkFailure(
                    "OpenAI stream ended unexpectedly before completion. Partial output was preserved as incomplete.",
                )
            } else {
                throw ProviderError.MalformedResponse(
                    "OpenAI stream closed before returning a valid response.",
                )
            }
        }

        if (!emittedAnyText) {
            throw ProviderError.MalformedResponse("OpenAI returned an empty streaming response.")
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

    private suspend fun parseNonStreamingJson(
        source: BufferedSource,
        modelId: String,
        redactor: (String) -> String,
        emitChunk: suspend (ChatChunk) -> Unit,
    ) {
        val rawBody = OpenAiStyleTransportSupport.readBoundedUtf8(
            source = source,
            maxBytes = EndpointValidator.MAX_RESPONSE_BODY_BYTES.toLong(),
            failOnExceed = true,
        ).trim()
        if (rawBody.isBlank()) {
            throw ProviderError.MalformedResponse("OpenAI returned an empty response.")
        }
        val frame = parseCompletionFrame(rawBody)
        if (frame.error != null) {
            throw mapOpenAiErrorEnvelope(
                httpStatus = statusForErrorEnvelope(frame.error),
                envelope = frame.error,
                modelId = modelId,
                retryAfterSeconds = null,
                redactor = redactor,
            )
        }
        if (frame.textDelta.isBlank()) {
            throw ProviderError.MalformedResponse("OpenAI response did not contain assistant text.")
        }
        emitChunk(
            ChatChunk(
                deltaText = frame.textDelta,
                isFinal = true,
                finishReason = frame.finishReason ?: "stop",
                usage = frame.usage,
            ),
        )
    }

    private data class OpenAiErrorEnvelope(
        val code: String? = null,
        val type: String? = null,
        val param: String? = null,
        val message: String? = null,
    )

    private data class ParsedOpenAiFrame(
        val textDelta: String = "",
        val finishReason: String? = null,
        val usage: TokenUsage? = null,
        val error: OpenAiErrorEnvelope? = null,
    )

    private fun parseCompletionFrame(json: String): ParsedOpenAiFrame {
        var textDelta = ""
        var finishReason: String? = null
        var usage: TokenUsage? = null
        var errorEnvelope: OpenAiErrorEnvelope? = null

        try {
            val buffer = Buffer().writeUtf8(json)
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
                    throw ProviderError.MalformedResponse("Expected JSON object in OpenAI response.")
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
                                                    finishReason = reader.nextNullableString()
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
                        "usage" -> usage = readUsageObject(reader)
                        "error" -> errorEnvelope = readErrorObject(reader)
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
        } catch (e: ProviderError) {
            throw e
        } catch (_: JsonDataException) {
            throw ProviderError.MalformedResponse("Malformed JSON event received from OpenAI.")
        } catch (_: JsonEncodingException) {
            throw ProviderError.MalformedResponse("Malformed JSON syntax received from OpenAI.")
        } catch (_: Exception) {
            throw ProviderError.MalformedResponse("Unable to parse OpenAI response payload.")
        }

        return ParsedOpenAiFrame(
            textDelta = textDelta,
            finishReason = finishReason,
            usage = usage,
            error = errorEnvelope,
        )
    }

    private fun readContentObject(reader: JsonReader): String {
        if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
            reader.skipValue()
            return ""
        }
        val sb = StringBuilder()
        var refusalText: String? = null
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
                                            "text" -> reader.nextNullableString()?.let(sb::append)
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
                "refusal" -> {
                    refusalText = reader.nextNullableString()
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return if (sb.isNotEmpty()) sb.toString() else refusalText.orEmpty()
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
                "prompt_tokens" -> prompt = reader.nextNullableInt()
                "completion_tokens" -> completion = reader.nextNullableInt()
                "total_tokens" -> total = reader.nextNullableInt()
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        if (prompt == null && completion == null && total == null) return null
        val resolvedTotal = total ?: if (prompt != null && completion != null) prompt + completion else null
        return TokenUsage(
            promptTokens = prompt,
            completionTokens = completion,
            totalTokens = resolvedTotal,
            isEstimated = false,
        )
    }

    private fun readErrorObject(reader: JsonReader): OpenAiErrorEnvelope? {
        return when (reader.peek()) {
            JsonReader.Token.NULL -> {
                reader.nextNull<Unit>()
                null
            }
            JsonReader.Token.STRING -> OpenAiErrorEnvelope(message = reader.nextString())
            JsonReader.Token.BEGIN_OBJECT -> {
                var code: String? = null
                var type: String? = null
                var param: String? = null
                var message: String? = null
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "code" -> code = reader.nextNullableStringOrNumber()
                        "type" -> type = reader.nextNullableString()
                        "param" -> param = reader.nextNullableString()
                        "message" -> message = reader.nextNullableString()
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                OpenAiErrorEnvelope(code = code, type = type, param = param, message = message)
            }
            else -> {
                reader.skipValue()
                null
            }
        }
    }

    private fun parseErrorEnvelope(rawBody: String): OpenAiErrorEnvelope {
        if (rawBody.isBlank()) return OpenAiErrorEnvelope()
        return try {
            val buffer = Buffer().writeUtf8(rawBody)
            var envelope = OpenAiErrorEnvelope()
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) return OpenAiErrorEnvelope()
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "error" -> envelope = readErrorObject(reader) ?: OpenAiErrorEnvelope()
                        "message" -> {
                            val msg = reader.nextNullableString()
                            if (envelope.message == null && msg != null) {
                                envelope = envelope.copy(message = msg)
                            }
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
            envelope
        } catch (_: Exception) {
            OpenAiErrorEnvelope()
        }
    }

    private fun statusForErrorEnvelope(envelope: OpenAiErrorEnvelope): Int {
        val signal = listOfNotNull(envelope.code, envelope.type, envelope.message)
            .joinToString(" ")
            .lowercase()
        return when {
            signal.contains("invalid_api_key") || signal.contains("authentication") -> 401
            signal.contains("insufficient_quota") || signal.contains("billing_hard_limit") -> 429
            signal.contains("rate_limit") -> 429
            signal.contains("model_not_found") -> 404
            signal.contains("timeout") -> 408
            signal.contains("invalid_request") -> 400
            signal.contains("server_error") || signal.contains("internal_error") -> 500
            else -> 502
        }
    }

    private fun mapHttpError(
        response: Response,
        modelId: String,
        redactor: (String) -> String,
    ): ProviderError {
        val statusCode = response.code
        val retryAfter = response.header("Retry-After")?.trim()?.toIntOrNull()
        val bodySnippet = OpenAiStyleTransportSupport.readBoundedUtf8(
            source = response.body?.source(),
            maxBytes = MAX_ERROR_BODY_BYTES,
            failOnExceed = false,
        )
        val envelope = parseErrorEnvelope(bodySnippet)
        return mapOpenAiErrorEnvelope(statusCode, envelope, modelId, retryAfter, redactor)
    }

    private fun mapOpenAiErrorEnvelope(
        httpStatus: Int,
        envelope: OpenAiErrorEnvelope,
        modelId: String,
        retryAfterSeconds: Int?,
        redactor: (String) -> String,
    ): ProviderError {
        val combinedSignal = listOfNotNull(
            envelope.code,
            envelope.type,
            envelope.param,
            envelope.message,
        ).joinToString(" ").lowercase()

        val safeSnippet = envelope.message
            ?.let(redactor)
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.take(220)
            ?.takeIf { it.isNotBlank() }

        return when {
            httpStatus == 401 || combinedSignal.contains("invalid_api_key") ->
                ProviderError.InvalidCredentials(
                    "OpenAI rejected your API key (HTTP 401). Verify your key at platform.openai.com/api-keys and re-enter it in Models & Providers.",
                )

            httpStatus == 402 ->
                ProviderError.InsufficientCredits(
                    "OpenAI reported a billing or credit balance issue (HTTP 402). OpenAI API billing is separate from ChatGPT subscriptions.",
                )

            httpStatus == 403 -> {
                if (combinedSignal.contains("quota") || combinedSignal.contains("billing") || combinedSignal.contains("credit") || combinedSignal.contains("budget")) {
                    ProviderError.InsufficientCredits(
                        "OpenAI rejected this request due to API billing or budget limits (HTTP 403). OpenAI API usage is billed separately from ChatGPT subscriptions.",
                    )
                } else {
                    ProviderError.InvalidCredentials(
                        "OpenAI denied access (HTTP 403). Verify your API key permissions, organization/project headers, and model access.",
                    )
                }
            }

            httpStatus == 404 || envelope.code.equals("model_not_found", ignoreCase = true) -> {
                if (modelId.isNotBlank() && (combinedSignal.contains("model") || envelope.code.equals("model_not_found", ignoreCase = true))) {
                    ProviderError.UnsupportedModel(modelId)
                } else {
                    ProviderError.InvalidEndpointConfig(
                        "OpenAI endpoint not found (HTTP 404). Verify the base URL (https://api.openai.com/v1) and model ID.",
                    )
                }
            }

            httpStatus == 408 || combinedSignal.contains("timed out") ->
                ProviderError.Timeout(
                    "OpenAI timed out while processing the request (HTTP 408). Retry manually if needed.",
                )

            httpStatus == 429 -> {
                if (combinedSignal.contains("insufficient_quota") ||
                    combinedSignal.contains("billing_hard_limit") ||
                    combinedSignal.contains("quota exceeded") ||
                    combinedSignal.contains("exceeded your current quota") ||
                    combinedSignal.contains("billing")
                ) {
                    ProviderError.InsufficientCredits(
                        "Your OpenAI API account has insufficient quota or credits (HTTP 429). Check billing at platform.openai.com (billed separately from ChatGPT Plus/Pro).",
                    )
                } else {
                    ProviderError.RateLimited(retryAfterSeconds = retryAfterSeconds)
                }
            }

            httpStatus == 400 -> {
                if (modelId.isNotBlank() && (combinedSignal.contains("model_not_found") || combinedSignal.contains("does not exist"))) {
                    ProviderError.UnsupportedModel(modelId)
                } else {
                    ProviderError.InvalidEndpointConfig(
                        safeSnippet?.let { "OpenAI rejected the request (HTTP 400): $it" }
                            ?: "OpenAI rejected the request parameters (HTTP 400). Verify the selected model ID and prompt.",
                    )
                }
            }

            httpStatus == 504 -> ProviderError.Timeout("OpenAI upstream gateway timed out (HTTP 504).")
            httpStatus in 500..599 -> ProviderError.ServerError(statusCode = httpStatus)

            else -> ProviderError.InvalidEndpointConfig(
                safeSnippet?.let { "OpenAI rejected the request (HTTP $httpStatus): $it" }
                    ?: "OpenAI rejected the request (HTTP $httpStatus).",
            )
        }
    }

    private data class RawOpenAiModel(
        val id: String,
        val ownedBy: String?,
        val created: Long?,
    )

    private fun parseModelsResponse(rawBody: String, profile: ProviderProfile): List<ModelInfo> {
        if (rawBody.isBlank()) {
            throw ProviderError.MalformedResponse("OpenAI Models API returned an empty response.")
        }
        val rawModels = linkedMapOf<String, RawOpenAiModel>()
        var sawDataArray = false

        try {
            val buffer = Buffer().writeUtf8(rawBody)
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
                    throw ProviderError.MalformedResponse("Expected JSON object from OpenAI Models API.")
                }
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "data" -> {
                            if (reader.peek() == JsonReader.Token.BEGIN_ARRAY) {
                                sawDataArray = true
                                reader.beginArray()
                                while (reader.hasNext()) {
                                    if (reader.peek() == JsonReader.Token.BEGIN_OBJECT) {
                                        readRawOpenAiModel(reader)?.let { entry ->
                                            if (isChatEligibleModel(entry.id)) {
                                                rawModels.putIfAbsent(entry.id, entry)
                                            }
                                        }
                                    } else {
                                        reader.skipValue()
                                    }
                                }
                                reader.endArray()
                            } else {
                                reader.skipValue()
                            }
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
        } catch (e: ProviderError) {
            throw e
        } catch (_: JsonDataException) {
            throw ProviderError.MalformedResponse("Malformed JSON received from OpenAI Models API.")
        } catch (_: JsonEncodingException) {
            throw ProviderError.MalformedResponse("Malformed JSON syntax received from OpenAI Models API.")
        } catch (_: Exception) {
            throw ProviderError.MalformedResponse("Unable to parse OpenAI Models API response.")
        }

        if (!sawDataArray) {
            throw ProviderError.MalformedResponse("OpenAI Models API response was missing the 'data' list.")
        }

        return rawModels.values
            .sortedWith(compareByDescending<RawOpenAiModel> { it.created ?: 0L }.thenBy { it.id })
            .take(MAX_DISCOVERED_MODELS)
            .map { entry ->
                val ownerPart = entry.ownedBy?.trim()?.takeIf { it.isNotBlank() }?.let { " · Owner: $it" }.orEmpty()
                ModelInfo(
                    id = entry.id,
                    providerProfileId = profile.id,
                    providerType = ProviderType.OPENAI,
                    displayName = entry.id,
                    description = "Discovered from OpenAI Models API$ownerPart",
                    capabilities = capabilitiesForOpenAiModel(entry.id),
                    isDevelopmentMock = false,
                )
            }
    }

    private fun readRawOpenAiModel(reader: JsonReader): RawOpenAiModel? {
        var id: String? = null
        var objectType: String? = null
        var ownedBy: String? = null
        var created: Long? = null

        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "id" -> id = reader.nextNullableString()
                "object" -> objectType = reader.nextNullableString()
                "owned_by" -> ownedBy = reader.nextNullableString()
                "created" -> created = reader.nextNullableLong()
                else -> reader.skipValue()
            }
        }
        reader.endObject()

        if (objectType != null && !objectType.equals("model", ignoreCase = true)) {
            return null
        }
        val cleanId = id?.trim().orEmpty()
        if (cleanId.isEmpty()) return null
        return RawOpenAiModel(id = cleanId, ownedBy = ownedBy, created = created)
    }

    private fun mergeWithConfiguredDefault(
        discovered: List<ModelInfo>,
        profile: ProviderProfile,
    ): List<ModelInfo> {
        val configuredId = profile.defaultModelId.trim()
        if (configuredId.isEmpty() || discovered.any { it.id == configuredId }) {
            return discovered
        }
        val configuredEntry = ModelInfo(
            id = configuredId,
            providerProfileId = profile.id,
            providerType = ProviderType.OPENAI,
            displayName = configuredId,
            description = "Configured model on ${profile.displayName} (not listed in current OpenAI /v1/models response).",
            capabilities = capabilitiesForOpenAiModel(configuredId),
            isDevelopmentMock = false,
        )
        return listOf(configuredEntry) + discovered
    }

    private fun JsonReader.nextNullableString(): String? {
        return when (peek()) {
            JsonReader.Token.STRING -> nextString()
            JsonReader.Token.NULL -> {
                nextNull<Unit>()
                null
            }
            else -> {
                skipValue()
                null
            }
        }
    }

    private fun JsonReader.nextNullableStringOrNumber(): String? {
        return when (peek()) {
            JsonReader.Token.STRING -> nextString()
            JsonReader.Token.NUMBER -> nextString()
            JsonReader.Token.NULL -> {
                nextNull<Unit>()
                null
            }
            else -> {
                skipValue()
                null
            }
        }
    }

    private fun JsonReader.nextNullableInt(): Int? {
        return when (peek()) {
            JsonReader.Token.NUMBER -> runCatching { nextInt() }.getOrNull()
            JsonReader.Token.STRING -> nextString().trim().toIntOrNull()
            JsonReader.Token.NULL -> {
                nextNull<Unit>()
                null
            }
            else -> {
                skipValue()
                null
            }
        }
    }

    private fun JsonReader.nextNullableLong(): Long? {
        return when (peek()) {
            JsonReader.Token.NUMBER -> runCatching { nextLong() }.getOrNull()
            JsonReader.Token.STRING -> nextString().trim().toLongOrNull()
            JsonReader.Token.NULL -> {
                nextNull<Unit>()
                null
            }
            else -> {
                skipValue()
                null
            }
        }
    }

    internal data class ParameterPolicy(
        val useMaxCompletionTokens: Boolean,
        val supportsCustomTemperature: Boolean,
        val systemRole: String,
    )

    companion object {
        const val DEFAULT_BASE_URL = "https://api.openai.com/v1"
        const val FALLBACK_MODEL_ID = "gpt-4.1-mini"
        const val HEADER_OPENAI_ORGANIZATION = "OpenAI-Organization"
        const val HEADER_OPENAI_PROJECT = "OpenAI-Project"

        const val MAX_MODELS_RESPONSE_BYTES = 2L * 1024L * 1024L
        private const val MAX_DISCOVERED_MODELS = 500
        private const val MAX_ERROR_BODY_BYTES = 16L * 1024L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun buildChatCompletionsUrl(normalizedBaseUrl: String): String {
            val trimmed = normalizedBaseUrl.trimEnd('/')
            return when {
                trimmed.endsWith("/chat/completions", ignoreCase = true) -> trimmed
                trimmed.endsWith("/v1", ignoreCase = true) -> "$trimmed/chat/completions"
                else -> "$trimmed/v1/chat/completions"
            }
        }

        fun buildModelsUrl(normalizedBaseUrl: String): String {
            val trimmed = normalizedBaseUrl.trimEnd('/').removeSuffix("/chat/completions")
            return when {
                trimmed.endsWith("/models", ignoreCase = true) -> trimmed
                trimmed.endsWith("/v1", ignoreCase = true) -> "$trimmed/models"
                else -> "$trimmed/v1/models"
            }
        }

        /**
         * Resolves Chat Completions request parameter compatibility for an OpenAI model ID
         * (including fine-tuned IDs like `ft:o4-mini-2025-04-16:org::id`).
         *
         * - Uses `max_completion_tokens` (OpenAI's current parameter across chat & reasoning models).
         * - Omits custom `temperature` for OpenAI reasoning models (`o1*`, `o3*`, `o4*`, `gpt-5*`
         *   excluding `gpt-5-chat*`) where custom temperature values are rejected or restricted.
         * - Uses `"developer"` for modern reasoning models, `"user"` for legacy `o1-mini`/`o1-preview`
         *   that do not accept system/developer roles, and `"system"` for standard chat models.
         */
        internal fun resolveParameterPolicy(modelId: String): ParameterPolicy {
            val base = extractBaseModelId(modelId)
            val isLegacyO1NoSystem = base == "o1-mini" || base.startsWith("o1-mini-") ||
                base == "o1-preview" || base.startsWith("o1-preview-")
            val isReasoningSeries = isOSeriesReasoning(base) || isGpt5Reasoning(base)

            return when {
                isLegacyO1NoSystem -> ParameterPolicy(
                    useMaxCompletionTokens = true,
                    supportsCustomTemperature = false,
                    systemRole = "user",
                )
                isReasoningSeries -> ParameterPolicy(
                    useMaxCompletionTokens = true,
                    supportsCustomTemperature = false,
                    systemRole = "developer",
                )
                else -> ParameterPolicy(
                    useMaxCompletionTokens = true,
                    supportsCustomTemperature = true,
                    systemRole = "system",
                )
            }
        }

        /**
         * Filters out models that are clearly intended for non-chat APIs (embeddings, image/video
         * generation, speech/transcription/TTS, WebSocket realtime, moderation, and legacy text
         * completions) while allowing current, future, and fine-tuned chat models without relying
         * on a brittle chat-name allowlist.
         */
        internal fun isChatEligibleModel(modelId: String): Boolean {
            val base = extractBaseModelId(modelId)
            if (base.isEmpty()) return false

            val nonChatPrefixes = listOf(
                "text-embedding",
                "embedding-",
                "dall-e",
                "gpt-image",
                "chatgpt-image",
                "whisper",
                "tts-",
                "sora",
                "omni-moderation",
                "text-moderation",
                "babbage",
                "davinci",
                "curie",
                "ada",
                "text-davinci",
                "text-curie",
                "text-babbage",
                "text-ada",
                "code-davinci",
                "code-cushman",
                "gpt-realtime",
                "gpt-audio",
            )
            if (nonChatPrefixes.any { base.startsWith(it) }) return false

            val nonChatSegments = listOf(
                "embedding",
                "moderation",
                "transcribe",
                "realtime",
                "-tts",
                "-instruct",
                "image-gen",
                "whisper",
                "audio-preview",
            )
            if (nonChatSegments.any { base.contains(it) }) return false

            return true
        }

        private fun extractBaseModelId(modelId: String): String {
            val normalized = modelId.trim().lowercase()
            if (normalized.startsWith("ft:")) {
                val parts = normalized.split(':')
                if (parts.size >= 2 && parts[1].isNotBlank()) {
                    return parts[1]
                }
            }
            return normalized
        }

        private fun isOSeriesReasoning(baseModel: String): Boolean {
            return baseModel.matches(Regex("^o[1-9](?:[-.].*)?$"))
        }

        private fun isGpt5Reasoning(baseModel: String): Boolean {
            if (!baseModel.startsWith("gpt-5")) return false
            if (baseModel.startsWith("gpt-5-chat")) return false
            return baseModel == "gpt-5" || baseModel.startsWith("gpt-5-") || baseModel.startsWith("gpt-5.")
        }

        /**
         * Conservative capability mapping for official OpenAI model families.
         * OpenAI's `GET /v1/models` does not return modality flags, so only documented
         * multimodal chat families advertise vision / native PDF / audio input support.
         */
        internal fun capabilitiesForOpenAiModel(modelId: String): ModelCapabilities {
            val base = extractBaseModelId(modelId)
            val isLegacyTextOnlyO1 = base == "o1-mini" || base.startsWith("o1-mini-") ||
                base == "o1-preview" || base.startsWith("o1-preview-")
            val isTextOnlyO3Mini = base == "o3-mini" || base.startsWith("o3-mini-")
            val supportsVisionAndPdf = when {
                isLegacyTextOnlyO1 || isTextOnlyO3Mini -> false
                base.startsWith("gpt-4o") || base.startsWith("chatgpt-4o") -> true
                base.startsWith("gpt-4.1") -> true
                base.startsWith("gpt-4.5") -> true
                base.startsWith("gpt-5") -> true
                base == "o1" || base.startsWith("o1-") -> true
                base == "o3" || base.startsWith("o3-") -> true
                base.startsWith("o4-mini") -> true
                base.startsWith("gpt-4-turbo") || base.startsWith("gpt-4-vision") -> true
                else -> false
            }
            val supportsAudio = base.contains("audio") && base.startsWith("gpt-4o")
            return ModelCapabilities(
                supportsStreaming = true,
                supportsVision = supportsVisionAndPdf,
                supportsToolCalling = false,
                supportsSystemPrompt = true,
                contextWindowTokens = null,
                supportsPdfInput = supportsVisionAndPdf,
                supportsAudioInput = supportsAudio,
                supportsVideoInput = false,
            )
        }

        /**
         * Explicit offline/unauthenticated fallback entry. Clearly discloses that it is a local
         * fallback placeholder until the user saves an OpenAI API key and refreshes `/v1/models`.
         */
        fun explicitFallbackModelsFor(profile: ProviderProfile): List<ModelInfo> {
            val fallbackId = profile.defaultModelId.trim().ifBlank { FALLBACK_MODEL_ID }
            return listOf(
                ModelInfo(
                    id = fallbackId,
                    providerProfileId = profile.id,
                    providerType = ProviderType.OPENAI,
                    displayName = fallbackId,
                    description = "Configured fallback model (not remotely discovered or validated against your account). Add your OpenAI API key and tap Refresh Models.",
                    capabilities = capabilitiesForOpenAiModel(fallbackId),
                    isDevelopmentMock = false,
                ),
            )
        }
    }
}
