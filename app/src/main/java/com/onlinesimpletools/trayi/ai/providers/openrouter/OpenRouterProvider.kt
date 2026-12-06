package com.onlinesimpletools.trayi.ai.providers.openrouter

import com.onlinesimpletools.trayi.ai.contracts.ChatChunk
import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.ChatProvider
import com.onlinesimpletools.trayi.ai.contracts.ConnectionTestResult
import com.onlinesimpletools.trayi.ai.contracts.CredentialRetrievalResult
import com.onlinesimpletools.trayi.ai.contracts.CredentialVault
import com.onlinesimpletools.trayi.ai.contracts.GenerationConfig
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
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Native OpenRouter Chat Completions, Model Discovery, and Key Verification adapter.
 *
 * Official OpenRouter API documentation references:
 * - API Overview & Headers: https://openrouter.ai/docs/api-reference/overview
 * - Chat Completions (`POST /api/v1/chat/completions`): https://openrouter.ai/docs/api-reference/chat-completion
 * - List Models (`GET /api/v1/models`): https://openrouter.ai/docs/api-reference/list-models
 * - Streaming (SSE): https://openrouter.ai/docs/api-reference/streaming
 * - Errors & Debugging: https://openrouter.ai/docs/api-reference/errors-and-debugging
 * - Key Auth Probe (`GET /api/v1/auth/key`): verified read-only endpoint requiring a valid Bearer key.
 *
 * Protocol & security guarantees:
 * - Default HTTPS base URL: `https://openrouter.ai/api/v1`.
 * - Authenticates exclusively with `Authorization: Bearer <API_KEY>`, zeroing `CharArray`
 *   credential material immediately after header construction.
 * - Sends `X-OpenRouter-Title: Trayi` by default and omits `HTTP-Referer` unless explicitly
 *   configured by the user via validated non-secret custom headers (never invents an unowned URL).
 * - Handles both pre-stream HTTP errors and HTTP 200 mid-stream SSE errors (`error` objects,
 *   `error_type`, `choices[].error`, and `choices[].finish_reason == "error"`).
 * - Ignores OpenRouter SSE keepalive comment lines (such as `: OPENROUTER PROCESSING`) and
 *   supports multiline `data:` records, split chunk boundaries, and `data: [DONE]`.
 */
class OpenRouterProvider(
    private val credentialVault: CredentialVault,
    private val httpClient: OkHttpClient = OpenAiCompatibleProvider.createDefaultHttpClient(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxModelsResponseBytes: Long = MAX_MODELS_RESPONSE_BYTES,
) : ChatProvider {

    override val providerType: ProviderType = ProviderType.OPENROUTER
    override val displayName: String = ProviderType.OPENROUTER.displayName
    override val isDevelopmentMock: Boolean = false

    override suspend fun discoverModels(profile: ProviderProfile): Result<List<ModelInfo>> =
        withContext(ioDispatcher) {
            val urlCheck = EndpointValidator.validateEndpointUrl(profile.baseUrl, profile.providerType)
            if (!urlCheck.isValid || urlCheck.normalizedUrl == null) {
                return@withContext Result.failure(
                    ProviderError.InvalidEndpointConfig(
                        urlCheck.errorMessage ?: "Invalid OpenRouter base URL.",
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

            // Without a stored key, return an explicit non-remote fallback entry with zero network calls.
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
                                "OpenRouter Models API returned no selectable models.",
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
                    Result.failure(ProviderError.Timeout("OpenRouter timed out while loading models."))
                } catch (_: IOException) {
                    Result.failure(ProviderError.NetworkFailure("Could not reach OpenRouter to refresh models."))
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
                urlCheck.errorMessage ?: "Invalid OpenRouter base URL.",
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
            providerType = ProviderType.OPENROUTER,
            model = model,
        )

        val hasCompletedTurn = resolvedMessages.any {
            it.message.status == com.onlinesimpletools.trayi.ai.contracts.MessageStatus.COMPLETED &&
                (it.userText.isNotBlank() || it.attachments.isNotEmpty())
        }
        if (!hasCompletedTurn) {
            throw ProviderError.InvalidEndpointConfig("Cannot send an empty conversation to OpenRouter.")
        }

        val payloadJson = OpenAiStyleTransportSupport.buildResolvedChatCompletionsRequestJson(
            modelId = cleanModelId,
            resolvedMessages = resolvedMessages,
            config = config,
            stream = true,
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
                    ?: throw ProviderError.MalformedResponse("OpenRouter returned an empty response body.")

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
                throw ProviderError.Timeout("OpenRouter timed out while generating a response.")
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
                throw ProviderError.NetworkFailure(
                    "Connection to OpenRouter failed or was interrupted before completion.",
                )
            } finally {
                activeCallRef.set(null)
                cancelWatcher.cancel()
                response?.close()
            }
        }
    }.buffer(Channel.RENDEZVOUS).flowOn(ioDispatcher)

    /**
     * Verifies the OpenRouter API key using the read-only `GET /api/v1/auth/key` endpoint
     * so authentication is genuinely validated with zero generation charges.
     */
    override suspend fun testConnection(profile: ProviderProfile): ConnectionTestResult =
        withContext(ioDispatcher) {
            val urlCheck = EndpointValidator.validateEndpointUrl(profile.baseUrl, profile.providerType)
            if (!urlCheck.isValid || urlCheck.normalizedUrl == null) {
                return@withContext ConnectionTestResult(
                    success = false,
                    headline = "Invalid endpoint URL",
                    detail = urlCheck.errorMessage ?: "Enter a valid HTTPS OpenRouter base URL.",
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
                    val authKeyUrl = buildAuthKeyUrl(urlCheck.normalizedUrl)
                    val (request, redactor) = buildAuthorizedRequest(
                        url = authKeyUrl,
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
                            maxBytes = MAX_ERROR_BODY_BYTES,
                            failOnExceed = false,
                        )
                        val keyInfo = parseAuthKeyInfo(bodyText)
                        val label = keyInfo?.label?.takeIf { it.isNotBlank() }
                        val tierSuffix = when {
                            keyInfo?.isFreeTier == true -> " (free-tier key)."
                            label != null -> " (key: ${redactor(label)})."
                            else -> "."
                        }
                        ConnectionTestResult(
                            success = true,
                            headline = "Connected to ${profile.displayName}",
                            detail = "Verified OpenRouter API key ($latencyMs ms)$tierSuffix",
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
                        detail = "OpenRouter did not respond before the timeout elapsed.",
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

    /**
     * Builds an authenticated OpenRouter request using `Authorization: Bearer <API_KEY>`
     * and non-sensitive default `X-OpenRouter-Title: Trayi`. Omits `HTTP-Referer` unless
     * explicitly configured by the user via validated custom headers.
     */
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

        var hasCustomTitle = false
        for ((name, value) in customHeaders) {
            if (name.equals(OPENROUTER_TITLE_HEADER, ignoreCase = true) ||
                name.equals("X-Title", ignoreCase = true)
            ) {
                hasCustomTitle = true
            }
            builder.header(name, value)
        }
        if (!hasCustomTitle) {
            builder.header(OPENROUTER_TITLE_HEADER, DEFAULT_APP_TITLE)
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

    /**
     * Parses OpenRouter's Chat Completions SSE stream:
     * - Ignores keepalive comment lines such as `: OPENROUTER PROCESSING`.
     * - Buffers multiline `data:` records until the blank-line SSE event delimiter.
     * - Handles `data: [DONE]`, `choices[].delta.content`, `choices[].finish_reason`, and `usage`.
     * - Detects mid-stream top-level `error`, `choices[].error`, and `choices[].finish_reason == "error"`.
     */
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

            // Check mid-stream error before emitting any further completion state
            if (frame.error != null) {
                throw mapOpenRouterErrorEnvelope(
                    httpStatus = frame.error.numericCode ?: statusForErrorType(frame.error.effectiveErrorType),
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
                        finishReason = frame.finishReason?.takeUnless { it.equals("error", ignoreCase = true) },
                        usage = frame.usage,
                    ),
                )
            }

            if (frame.finishReason != null) {
                if (frame.finishReason.equals("error", ignoreCase = true)) {
                    throw ProviderError.ServerError(statusCode = 502)
                }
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
                // Ignore SSE comments & keepalives like `: OPENROUTER PROCESSING`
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
            // Ignore standard SSE metadata lines such as event:, id:, retry:
        }

        // Propagate user cancellation before evaluating EOF state
        currentCoroutineContext().ensureActive()

        // Flush any trailing event that reached EOF without a blank delimiter line
        if (!sawDoneMarker) {
            flushEvent()
        }

        currentCoroutineContext().ensureActive()

        val hasValidCompletion = sawDoneMarker ||
            (lastFinishReason != null && !lastFinishReason.equals("error", ignoreCase = true))
        if (!hasValidCompletion) {
            if (emittedAnyText) {
                throw ProviderError.NetworkFailure(
                    "OpenRouter stream ended unexpectedly before completion. Partial output was preserved as incomplete.",
                )
            } else {
                throw ProviderError.MalformedResponse(
                    "OpenRouter stream closed before returning a valid response.",
                )
            }
        }

        if (!emittedAnyText) {
            throw ProviderError.MalformedResponse("OpenRouter returned an empty streaming response.")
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
            throw ProviderError.MalformedResponse("OpenRouter returned an empty response.")
        }
        val frame = parseCompletionFrame(rawBody)
        if (frame.error != null) {
            throw mapOpenRouterErrorEnvelope(
                httpStatus = frame.error.numericCode ?: statusForErrorType(frame.error.effectiveErrorType),
                envelope = frame.error,
                modelId = modelId,
                retryAfterSeconds = null,
                redactor = redactor,
            )
        }
        if (frame.finishReason.equals("error", ignoreCase = true)) {
            throw ProviderError.ServerError(statusCode = 502)
        }
        if (frame.textDelta.isBlank()) {
            throw ProviderError.MalformedResponse("OpenRouter response did not contain assistant text.")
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

    private data class OpenRouterErrorEnvelope(
        val numericCode: Int? = null,
        val stringCode: String? = null,
        val errorType: String? = null,
        val metadataErrorType: String? = null,
        val providerName: String? = null,
        val message: String? = null,
    ) {
        val effectiveErrorType: String?
            get() = metadataErrorType ?: errorType ?: stringCode
    }

    private data class ParsedOpenRouterFrame(
        val textDelta: String = "",
        val finishReason: String? = null,
        val usage: TokenUsage? = null,
        val error: OpenRouterErrorEnvelope? = null,
    )

    private fun parseCompletionFrame(json: String): ParsedOpenRouterFrame {
        var textDelta = ""
        var finishReason: String? = null
        var usage: TokenUsage? = null
        var topLevelError: OpenRouterErrorEnvelope? = null
        var choiceError: OpenRouterErrorEnvelope? = null

        try {
            val buffer = Buffer().writeUtf8(json)
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
                    throw ProviderError.MalformedResponse("Expected JSON object in OpenRouter response.")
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
                                                "error" -> {
                                                    choiceError = readErrorObject(reader)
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
                        "error" -> topLevelError = readErrorObject(reader)
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
        } catch (e: ProviderError) {
            throw e
        } catch (_: JsonDataException) {
            throw ProviderError.MalformedResponse("Malformed JSON event received from OpenRouter.")
        } catch (_: JsonEncodingException) {
            throw ProviderError.MalformedResponse("Malformed JSON syntax received from OpenRouter.")
        } catch (_: Exception) {
            throw ProviderError.MalformedResponse("Unable to parse OpenRouter response payload.")
        }

        return ParsedOpenRouterFrame(
            textDelta = textDelta,
            finishReason = finishReason,
            usage = usage,
            error = topLevelError ?: choiceError,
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

    private fun readErrorObject(reader: JsonReader): OpenRouterErrorEnvelope? {
        return when (reader.peek()) {
            JsonReader.Token.NULL -> {
                reader.nextNull<Unit>()
                null
            }
            JsonReader.Token.STRING -> OpenRouterErrorEnvelope(message = reader.nextString())
            JsonReader.Token.BEGIN_OBJECT -> {
                var numericCode: Int? = null
                var stringCode: String? = null
                var errorType: String? = null
                var metadataErrorType: String? = null
                var providerName: String? = null
                var message: String? = null

                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "code" -> {
                            when (reader.peek()) {
                                JsonReader.Token.NUMBER -> numericCode = reader.nextInt()
                                JsonReader.Token.STRING -> {
                                    val raw = reader.nextString()
                                    numericCode = raw.toIntOrNull()
                                    if (numericCode == null) stringCode = raw
                                }
                                else -> reader.skipValue()
                            }
                        }
                        "type", "error_type" -> errorType = reader.nextNullableString()
                        "message" -> message = reader.nextNullableString()
                        "metadata" -> {
                            if (reader.peek() == JsonReader.Token.BEGIN_OBJECT) {
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    when (reader.nextName()) {
                                        "error_type", "type" -> metadataErrorType = reader.nextNullableString()
                                        "provider_name" -> providerName = reader.nextNullableString()
                                        else -> reader.skipValue()
                                    }
                                }
                                reader.endObject()
                            } else {
                                reader.skipValue()
                            }
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                OpenRouterErrorEnvelope(
                    numericCode = numericCode,
                    stringCode = stringCode,
                    errorType = errorType,
                    metadataErrorType = metadataErrorType,
                    providerName = providerName,
                    message = message,
                )
            }
            else -> {
                reader.skipValue()
                null
            }
        }
    }

    private fun parseErrorEnvelope(rawBody: String): OpenRouterErrorEnvelope {
        if (rawBody.isBlank()) return OpenRouterErrorEnvelope()
        return try {
            val buffer = Buffer().writeUtf8(rawBody)
            var envelope = OpenRouterErrorEnvelope()
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) return OpenRouterErrorEnvelope()
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "error" -> envelope = readErrorObject(reader) ?: OpenRouterErrorEnvelope()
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
            OpenRouterErrorEnvelope()
        }
    }

    private fun statusForErrorType(errorType: String?): Int {
        val norm = errorType?.lowercase().orEmpty()
        return when {
            norm.contains("auth") || norm.contains("invalid_api_key") || norm.contains("unauthorized") -> 401
            norm.contains("credit") || norm.contains("payment") || norm.contains("billing") || norm.contains("insufficient") -> 402
            norm.contains("forbidden") || norm.contains("moderation") || norm.contains("permission") -> 403
            norm.contains("not_found") || norm.contains("model_not_found") -> 404
            norm.contains("timeout") -> 408
            norm.contains("rate_limit") || norm.contains("too_many") -> 429
            norm.contains("unavailable") || norm.contains("no_provider") -> 503
            norm.contains("bad_gateway") || norm.contains("provider_error") || norm.contains("upstream") -> 502
            norm.contains("invalid_request") || norm.contains("bad_request") -> 400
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
        return mapOpenRouterErrorEnvelope(statusCode, envelope, modelId, retryAfter, redactor)
    }

    private fun mapOpenRouterErrorEnvelope(
        httpStatus: Int,
        envelope: OpenRouterErrorEnvelope,
        modelId: String,
        retryAfterSeconds: Int?,
        redactor: (String) -> String,
    ): ProviderError {
        val effectiveCode = envelope.numericCode ?: httpStatus
        val combinedSignal = listOfNotNull(
            envelope.stringCode,
            envelope.errorType,
            envelope.metadataErrorType,
            envelope.message,
        ).joinToString(" ").lowercase()

        val safeSnippet = envelope.message
            ?.let(redactor)
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.take(200)
            ?.takeIf { it.isNotBlank() }

        return when {
            effectiveCode == 401 || combinedSignal.contains("invalid_api_key") || combinedSignal.contains("invalid credentials") ->
                ProviderError.InvalidCredentials(
                    "OpenRouter rejected your API key (HTTP 401). Verify your key in OpenRouter settings and re-enter it in Models & Providers.",
                )

            effectiveCode == 402 || combinedSignal.contains("insufficient credits") || combinedSignal.contains("payment_required") || combinedSignal.contains("insufficient_credits") ->
                ProviderError.InsufficientCredits(
                    "Your OpenRouter account has insufficient credits or hit a key spend limit (HTTP 402). Check your OpenRouter credit balance.",
                )

            effectiveCode == 403 -> {
                if (combinedSignal.contains("credit") || combinedSignal.contains("billing") || combinedSignal.contains("limit")) {
                    ProviderError.InsufficientCredits(
                        "OpenRouter rejected this request due to billing or key limit restrictions (HTTP 403).",
                    )
                } else {
                    ProviderError.InvalidCredentials(
                        "OpenRouter denied access to this request (HTTP 403). Verify key permissions, moderation rules, and model access.",
                    )
                }
            }

            effectiveCode == 404 || combinedSignal.contains("model_not_found") -> {
                if (modelId.isNotBlank() && (combinedSignal.contains("model") || combinedSignal.contains("no endpoints") || combinedSignal.contains("not_found"))) {
                    ProviderError.UnsupportedModel(modelId)
                } else {
                    ProviderError.InvalidEndpointConfig(
                        "OpenRouter endpoint or model not found (HTTP 404). Verify the base URL (https://openrouter.ai/api/v1) and selected model ID.",
                    )
                }
            }

            effectiveCode == 408 || combinedSignal.contains("request_timeout") || combinedSignal.contains("timed out") ->
                ProviderError.Timeout(
                    "OpenRouter or the upstream model timed out (HTTP 408). Wait briefly and retry manually if needed.",
                )

            effectiveCode == 429 || combinedSignal.contains("rate_limit") ->
                ProviderError.RateLimited(retryAfterSeconds = retryAfterSeconds)

            effectiveCode == 400 -> {
                if (modelId.isNotBlank() && combinedSignal.contains("not a valid model")) {
                    ProviderError.UnsupportedModel(modelId)
                } else {
                    ProviderError.InvalidEndpointConfig(
                        safeSnippet?.let { "OpenRouter rejected the request (HTTP 400): $it" }
                            ?: "OpenRouter rejected the request parameters (HTTP 400). Verify the selected model ID and prompt.",
                    )
                }
            }

            effectiveCode == 502 -> ProviderError.ServerError(statusCode = 502)
            effectiveCode == 503 -> ProviderError.ServerError(statusCode = 503)
            effectiveCode == 504 -> ProviderError.Timeout("OpenRouter upstream gateway timed out (HTTP 504).")
            effectiveCode in 500..599 -> ProviderError.ServerError(statusCode = effectiveCode)

            else -> ProviderError.InvalidEndpointConfig(
                safeSnippet?.let { "OpenRouter rejected the request (HTTP $effectiveCode): $it" }
                    ?: "OpenRouter rejected the request (HTTP $effectiveCode).",
            )
        }
    }

    private data class AuthKeyInfo(
        val label: String? = null,
        val isFreeTier: Boolean? = null,
    )

    private fun parseAuthKeyInfo(rawBody: String): AuthKeyInfo? {
        if (rawBody.isBlank()) return null
        return try {
            val buffer = Buffer().writeUtf8(rawBody)
            var label: String? = null
            var isFreeTier: Boolean? = null
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) return null
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "data" -> {
                            if (reader.peek() == JsonReader.Token.BEGIN_OBJECT) {
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    when (reader.nextName()) {
                                        "label", "name" -> label = reader.nextNullableString()
                                        "is_free_tier" -> {
                                            if (reader.peek() == JsonReader.Token.BOOLEAN) {
                                                isFreeTier = reader.nextBoolean()
                                            } else {
                                                reader.skipValue()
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
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
            AuthKeyInfo(label = label, isFreeTier = isFreeTier)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseModelsResponse(rawBody: String, profile: ProviderProfile): List<ModelInfo> {
        if (rawBody.isBlank()) {
            throw ProviderError.MalformedResponse("OpenRouter Models API returned an empty response.")
        }
        val models = linkedMapOf<String, ModelInfo>()
        var sawDataArray = false

        try {
            val buffer = Buffer().writeUtf8(rawBody)
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
                    throw ProviderError.MalformedResponse("Expected JSON object from OpenRouter Models API.")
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
                                        readOpenRouterModel(reader, profile)?.let { model ->
                                            models.putIfAbsent(model.id, model)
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
            throw ProviderError.MalformedResponse("Malformed JSON received from OpenRouter Models API.")
        } catch (_: JsonEncodingException) {
            throw ProviderError.MalformedResponse("Malformed JSON syntax received from OpenRouter Models API.")
        } catch (_: Exception) {
            throw ProviderError.MalformedResponse("Unable to parse OpenRouter Models API response.")
        }

        if (!sawDataArray) {
            throw ProviderError.MalformedResponse("OpenRouter Models API response was missing the 'data' list.")
        }
        return models.values.toList()
    }

    private fun readOpenRouterModel(reader: JsonReader, profile: ProviderProfile): ModelInfo? {
        var id: String? = null
        var name: String? = null
        var contextLength: Int? = null
        var topProviderContextLength: Int? = null
        var promptPricePerToken: Double? = null
        var completionPricePerToken: Double? = null
        var explicitVisionSupport = false
        var explicitPdfSupport = false
        var explicitAudioSupport = false
        var explicitVideoSupport = false
        var explicitToolsSupport = false

        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "id" -> id = reader.nextNullableString()
                "name" -> name = reader.nextNullableString()
                "context_length" -> contextLength = reader.nextNullableInt()?.takeIf { it > 0 }
                "top_provider" -> {
                    if (reader.peek() == JsonReader.Token.BEGIN_OBJECT) {
                        reader.beginObject()
                        while (reader.hasNext()) {
                            when (reader.nextName()) {
                                "context_length" -> topProviderContextLength = reader.nextNullableInt()?.takeIf { it > 0 }
                                else -> reader.skipValue()
                            }
                        }
                        reader.endObject()
                    } else {
                        reader.skipValue()
                    }
                }
                "pricing" -> {
                    if (reader.peek() == JsonReader.Token.BEGIN_OBJECT) {
                        reader.beginObject()
                        while (reader.hasNext()) {
                            when (reader.nextName()) {
                                "prompt" -> promptPricePerToken = reader.nextNullableDouble()
                                "completion" -> completionPricePerToken = reader.nextNullableDouble()
                                else -> reader.skipValue()
                            }
                        }
                        reader.endObject()
                    } else {
                        reader.skipValue()
                    }
                }
                "architecture" -> {
                    if (reader.peek() == JsonReader.Token.BEGIN_OBJECT) {
                        reader.beginObject()
                        while (reader.hasNext()) {
                            when (reader.nextName()) {
                                "input_modalities" -> {
                                    if (reader.peek() == JsonReader.Token.BEGIN_ARRAY) {
                                        reader.beginArray()
                                        while (reader.hasNext()) {
                                            when (reader.nextNullableString()?.lowercase()) {
                                                "image" -> explicitVisionSupport = true
                                                "file", "pdf" -> explicitPdfSupport = true
                                                "audio" -> explicitAudioSupport = true
                                                "video" -> explicitVideoSupport = true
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
                    } else {
                        reader.skipValue()
                    }
                }
                "supported_parameters" -> {
                    if (reader.peek() == JsonReader.Token.BEGIN_ARRAY) {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            val param = reader.nextNullableString()?.lowercase()
                            if (param == "tools") {
                                explicitToolsSupport = true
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

        val exactId = id?.trim().orEmpty()
        if (exactId.isEmpty()) return null

        val resolvedContext = contextLength ?: topProviderContextLength
        val pricingSummary = formatPricingSummary(promptPricePerToken, completionPricePerToken)
        val descParts = buildList {
            add("Discovered from OpenRouter Models API")
            if (pricingSummary != null) add(pricingSummary)
        }

        // Only advertise multimodal/tools capabilities when explicitly evidenced by OpenRouter metadata
        return ModelInfo(
            id = exactId,
            providerProfileId = profile.id,
            providerType = ProviderType.OPENROUTER,
            displayName = name?.trim()?.ifBlank { null } ?: exactId,
            description = descParts.joinToString(" · "),
            capabilities = ModelCapabilities(
                supportsStreaming = true,
                supportsVision = explicitVisionSupport,
                supportsToolCalling = explicitToolsSupport,
                supportsSystemPrompt = true,
                contextWindowTokens = resolvedContext,
                supportsPdfInput = explicitPdfSupport,
                supportsAudioInput = explicitAudioSupport,
                supportsVideoInput = explicitVideoSupport,
            ),
            isDevelopmentMock = false,
        )
    }

    private fun formatPricingSummary(promptPerToken: Double?, completionPerToken: Double?): String? {
        if (promptPerToken == null || completionPerToken == null) return null
        if (promptPerToken < 0.0 || completionPerToken < 0.0) return null
        if (promptPerToken == 0.0 && completionPerToken == 0.0) {
            return "Pricing: $0/1M tokens"
        }
        val inPerMillion = promptPerToken * 1_000_000.0
        val outPerMillion = completionPerToken * 1_000_000.0
        return String.format(
            Locale.US,
            "Pricing: $%.2f/1M in · $%.2f/1M out",
            inPerMillion,
            outPerMillion,
        )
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
            providerType = ProviderType.OPENROUTER,
            displayName = configuredId,
            description = "Configured model on ${profile.displayName} (not listed in current OpenRouter catalog page).",
            capabilities = ModelCapabilities(
                supportsStreaming = true,
                supportsVision = false,
                supportsToolCalling = false,
                supportsSystemPrompt = true,
            ),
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

    private fun JsonReader.nextNullableDouble(): Double? {
        return when (peek()) {
            JsonReader.Token.NUMBER -> runCatching { nextDouble() }.getOrNull()
            JsonReader.Token.STRING -> nextString().trim().toDoubleOrNull()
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

    companion object {
        const val DEFAULT_BASE_URL = "https://openrouter.ai/api/v1"
        const val FALLBACK_MODEL_ID = "openrouter/auto"
        const val OPENROUTER_TITLE_HEADER = "X-OpenRouter-Title"
        const val DEFAULT_APP_TITLE = "Trayi"

        const val MAX_MODELS_RESPONSE_BYTES = 10L * 1024L * 1024L // 10 MB safe bound for OpenRouter's full multi-provider catalog
        private const val MAX_ERROR_BODY_BYTES = 16L * 1024L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun buildChatCompletionsUrl(normalizedBaseUrl: String): String {
            val trimmed = normalizedBaseUrl.trimEnd('/')
            return when {
                trimmed.endsWith("/chat/completions", ignoreCase = true) -> trimmed
                trimmed.endsWith("/api/v1", ignoreCase = true) -> "$trimmed/chat/completions"
                trimmed.endsWith("/v1", ignoreCase = true) -> "$trimmed/chat/completions"
                else -> "$trimmed/api/v1/chat/completions"
            }
        }

        fun buildModelsUrl(normalizedBaseUrl: String): String {
            val trimmed = normalizedBaseUrl.trimEnd('/').removeSuffix("/chat/completions")
            return when {
                trimmed.endsWith("/models", ignoreCase = true) -> trimmed
                trimmed.endsWith("/api/v1", ignoreCase = true) -> "$trimmed/models"
                trimmed.endsWith("/v1", ignoreCase = true) -> "$trimmed/models"
                else -> "$trimmed/api/v1/models"
            }
        }

        fun buildAuthKeyUrl(normalizedBaseUrl: String): String {
            val trimmed = normalizedBaseUrl.trimEnd('/').removeSuffix("/chat/completions").removeSuffix("/models")
            return when {
                trimmed.endsWith("/auth/key", ignoreCase = true) -> trimmed
                trimmed.endsWith("/api/v1", ignoreCase = true) -> "$trimmed/auth/key"
                trimmed.endsWith("/v1", ignoreCase = true) -> "$trimmed/auth/key"
                else -> "$trimmed/api/v1/auth/key"
            }
        }

        /**
         * Explicit offline/unauthenticated fallback model entry. Clearly discloses that it
         * is a local fallback placeholder and NOT remotely discovered or validated against
         * the user's OpenRouter account.
         */
        fun explicitFallbackModelsFor(profile: ProviderProfile): List<ModelInfo> {
            val fallbackId = profile.defaultModelId.trim().ifBlank { FALLBACK_MODEL_ID }
            return listOf(
                ModelInfo(
                    id = fallbackId,
                    providerProfileId = profile.id,
                    providerType = ProviderType.OPENROUTER,
                    displayName = fallbackId,
                    description = "Configured fallback model (not remotely discovered or validated against your account). Add your OpenRouter API key and tap Refresh Models.",
                    capabilities = ModelCapabilities(
                        supportsStreaming = true,
                        supportsVision = false,
                        supportsToolCalling = false,
                        supportsSystemPrompt = true,
                    ),
                    isDevelopmentMock = false,
                ),
            )
        }
    }
}
