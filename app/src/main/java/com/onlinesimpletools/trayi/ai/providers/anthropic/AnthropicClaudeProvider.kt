package com.onlinesimpletools.trayi.ai.providers.anthropic

import com.onlinesimpletools.trayi.ai.contracts.ChatChunk
import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.ChatProvider
import com.onlinesimpletools.trayi.ai.contracts.ConnectionTestResult
import com.onlinesimpletools.trayi.ai.contracts.CredentialRetrievalResult
import com.onlinesimpletools.trayi.ai.contracts.CredentialVault
import com.onlinesimpletools.trayi.ai.contracts.GenerationConfig
import com.onlinesimpletools.trayi.ai.contracts.MessagePart
import com.onlinesimpletools.trayi.ai.contracts.MessageRole
import com.onlinesimpletools.trayi.ai.contracts.MessageStatus
import com.onlinesimpletools.trayi.ai.contracts.ModelCapabilities
import com.onlinesimpletools.trayi.ai.contracts.ModelInfo
import com.onlinesimpletools.trayi.ai.contracts.ProviderError
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.ai.contracts.TokenUsage
import com.onlinesimpletools.trayi.ai.providers.openai_compatible.OpenAiStyleTransportSupport
import com.onlinesimpletools.trayi.attachments.AttachmentCapabilityResolver
import com.onlinesimpletools.trayi.attachments.ResolvedAttachmentPayload
import com.onlinesimpletools.trayi.attachments.ResolvedMessagePayload
import com.onlinesimpletools.trayi.core.security.EndpointValidator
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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
 * Native Anthropic Claude Messages & Models API adapter.
 *
 * Official Anthropic API documentation references:
 * - API Overview & Versioning: https://platform.claude.com/docs/en/api/overview
 * - Messages API (`POST /v1/messages`): https://platform.claude.com/docs/en/api/messages
 * - Streaming Messages (SSE): https://platform.claude.com/docs/en/build-with-claude/streaming
 * - Models API (`GET /v1/models`): https://platform.claude.com/docs/en/api/models/list
 * - API Authentication: https://platform.claude.com/docs/en/manage-claude/api-keys
 *
 * Protocol & security guarantees:
 * - Default HTTPS base URL: `https://api.anthropic.com` (also normalizes `/v1` suffix safely).
 * - Authentication uses the documented `x-api-key` header exclusively (never also sending
 *   `Authorization: Bearer`) and wipes `CharArray` credential material immediately after use.
 * - Sends the documented stable `anthropic-version: 2023-06-01` header and does not send
 *   experimental `anthropic-beta` headers.
 * - Maps system prompts to Anthropic's top-level `system` field, enforces required `max_tokens`,
 *   normalizes consecutive same-role turns without discarding content, and explicitly rejects
 *   unsupported multimodal attachments.
 * - Parses Anthropic's native SSE lifecycle (`message_start`, `content_block_start`,
 *   `content_block_delta`, `content_block_stop`, `message_delta`, `message_stop`, `ping`, `error`),
 *   emitting only visible `text_delta` content and requiring `message_stop` for completion.
 */
class AnthropicClaudeProvider(
    private val credentialVault: CredentialVault,
    private val httpClient: OkHttpClient = createDefaultHttpClient(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ChatProvider {

    override val providerType: ProviderType = ProviderType.ANTHROPIC
    override val displayName: String = ProviderType.ANTHROPIC.displayName
    override val isDevelopmentMock: Boolean = false

    override suspend fun discoverModels(profile: ProviderProfile): Result<List<ModelInfo>> =
        withContext(ioDispatcher) {
            val urlCheck = EndpointValidator.validateEndpointUrl(profile.baseUrl, profile.providerType)
            if (!urlCheck.isValid || urlCheck.normalizedUrl == null) {
                return@withContext Result.failure(
                    ProviderError.InvalidEndpointConfig(
                        urlCheck.errorMessage ?: "Invalid Anthropic Claude base URL.",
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

            // Without a stored credential, return an explicit non-remote fallback so offline
            // configuration works without falsely claiming models were discovered remotely.
            val credAlias = profile.credentialRef?.keyAlias
            if (credAlias.isNullOrBlank() || !credentialVault.hasKey(credAlias)) {
                return@withContext Result.success(explicitFallbackModelsFor(profile))
            }

            val activeCallRef = AtomicReference<Call?>(null)
            val completionHandle = currentCoroutineContext().job.invokeOnCompletion {
                activeCallRef.get()?.cancel()
            }

            try {
                val discovered = linkedMapOf<String, ModelInfo>()
                val seenCursors = mutableSetOf<String>()
                var afterId: String? = null
                var pagesFetched = 0

                while (pagesFetched < MAX_MODEL_PAGES && discovered.size < MAX_DISCOVERED_MODELS) {
                    currentCoroutineContext().ensureActive()
                    val pageUrl = buildModelsListUrl(
                        normalizedBaseUrl = urlCheck.normalizedUrl,
                        limit = MODELS_PAGE_LIMIT,
                        afterId = afterId,
                    )
                    val (request, secretRedactor) = buildAuthorizedRequest(
                        url = pageUrl,
                        profile = profile,
                        customHeaders = headerCheck.sanitizedHeaders,
                        isPost = false,
                        jsonBodyBytes = null,
                    )
                    var response: Response? = null
                    try {
                        response = executeWithSafeRedirects(
                            initialRequest = request,
                            profile = profile,
                            activeCallRef = activeCallRef,
                        )
                        if (!response.isSuccessful) {
                            return@withContext Result.failure(
                                mapHttpError(response, profile.defaultModelId, secretRedactor),
                            )
                        }
                        val rawBody = readBoundedUtf8(response.body?.source(), EndpointValidator.MAX_RESPONSE_BODY_BYTES.toLong())
                        val page = parseModelsPage(rawBody, profile)
                        for (model in page.models) {
                            if (discovered.size < MAX_DISCOVERED_MODELS) {
                                discovered.putIfAbsent(model.id, model)
                            }
                        }
                        pagesFetched++
                        val nextCursor = page.lastId?.takeIf { it.isNotBlank() }
                        if (!page.hasMore || nextCursor == null || !seenCursors.add(nextCursor)) {
                            break
                        }
                        afterId = nextCursor
                    } finally {
                        response?.close()
                    }
                }

                if (discovered.isEmpty()) {
                    return@withContext Result.failure(
                        ProviderError.MalformedResponse(
                            "Anthropic Models API returned no selectable models.",
                        ),
                    )
                }

                Result.success(mergeWithConfiguredDefault(discovered.values.toList(), profile))
            } catch (e: CancellationException) {
                activeCallRef.get()?.cancel()
                throw e
            } catch (e: ProviderError) {
                Result.failure(e)
            } catch (_: SocketTimeoutException) {
                Result.failure(ProviderError.Timeout())
            } catch (_: IOException) {
                Result.failure(ProviderError.NetworkFailure())
            } finally {
                completionHandle.dispose()
                activeCallRef.set(null)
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
                urlCheck.errorMessage ?: "Invalid Anthropic Claude base URL.",
            )
        }

        val headerCheck = EndpointValidator.validateCustomHeaders(profile.customHeaders)
        if (!headerCheck.isValid) {
            throw ProviderError.InvalidEndpointConfig(
                headerCheck.errorMessage ?: "Invalid custom headers.",
            )
        }

        val normalizedModelId = normalizeAndValidateModelId(model.id)
        val resolvedMessages = AttachmentCapabilityResolver.resolveConversationMessages(
            messages = messages,
            providerType = ProviderType.ANTHROPIC,
            model = model,
        )

        val payloadJson = buildResolvedMessagesRequestJson(
            modelId = normalizedModelId,
            resolvedMessages = resolvedMessages,
            config = config,
            stream = true,
        )
        val payloadBytes = payloadJson.toByteArray(Charsets.UTF_8)
        OpenAiStyleTransportSupport.enforcePayloadSizeLimit(
            payloadBytes = payloadBytes,
            hasBinaryPayloads = resolvedMessages.any { it.hasBinaryPayloads },
        )

        val targetUrl = buildMessagesUrl(urlCheck.normalizedUrl)
        val activeCallRef = AtomicReference<Call?>(null)
        val completionHandle = currentCoroutineContext().job.invokeOnCompletion {
            activeCallRef.get()?.cancel()
        }

        var response: Response? = null
        try {
            val (request, secretRedactor) = buildAuthorizedRequest(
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
                throw mapHttpError(response, normalizedModelId, secretRedactor)
            }

            val body = response.body
                ?: throw ProviderError.MalformedResponse("Anthropic Claude returned an empty response body.")

            val contentType = response.header("Content-Type").orEmpty().lowercase()
            if (contentType.contains("text/event-stream")) {
                parseSseStream(
                    source = body.source(),
                    modelId = normalizedModelId,
                    redactor = secretRedactor,
                    emitChunk = { chunk ->
                        currentCoroutineContext().ensureActive()
                        emit(chunk)
                    },
                )
            } else {
                parseNonStreamingJson(
                    source = body.source(),
                    modelId = normalizedModelId,
                    redactor = secretRedactor,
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
            throw ProviderError.Timeout()
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            throw ProviderError.NetworkFailure(
                "Connection to Anthropic Claude failed or was interrupted before completion.",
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
                    detail = urlCheck.errorMessage ?: "Enter a valid HTTPS Anthropic API base URL.",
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
            val completionHandle = currentCoroutineContext().job.invokeOnCompletion {
                activeCallRef.get()?.cancel()
            }
            val startNanos = System.nanoTime()
            var response: Response? = null
            try {
                val probeUrl = buildModelsListUrl(
                    normalizedBaseUrl = urlCheck.normalizedUrl,
                    limit = 20,
                    afterId = null,
                )
                val (request, secretRedactor) = buildAuthorizedRequest(
                    url = probeUrl,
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

                if (response.isSuccessful) {
                    val bodyText = readBoundedUtf8(response.body?.source(), EndpointValidator.MAX_RESPONSE_BODY_BYTES.toLong())
                    val pageResult = runCatching { parseModelsPage(bodyText, profile) }
                    val detail = pageResult.fold(
                        onSuccess = { page ->
                            if (page.models.isNotEmpty()) {
                                val moreHint = if (page.hasMore) "+" else ""
                                "Verified Anthropic API access ($latencyMs ms). Found ${page.models.size}$moreHint Claude model(s)."
                            } else {
                                "Verified Anthropic API access ($latencyMs ms), though the model catalog returned empty."
                            }
                        },
                        onFailure = {
                            "Verified Anthropic API access ($latencyMs ms), but model list parsing failed."
                        },
                    )
                    ConnectionTestResult(
                        success = true,
                        headline = "Connected to ${profile.displayName}",
                        detail = detail,
                        latencyMs = latencyMs,
                        isSimulated = false,
                    )
                } else {
                    val mapped = mapHttpError(response, profile.defaultModelId, secretRedactor)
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
                    detail = "Anthropic Claude did not respond before the timeout elapsed.",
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
                completionHandle.dispose()
                response?.close()
                activeCallRef.set(null)
            }
        }

    /**
     * Builds an authenticated Anthropic HTTP request using `x-api-key` exclusively
     * (never also sending `Authorization: Bearer`) and the required `anthropic-version` header.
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
            .header(ANTHROPIC_VERSION_HEADER, ANTHROPIC_API_VERSION)

        for ((name, value) in customHeaders) {
            builder.header(name, value)
        }

        val credAlias = profile.credentialRef?.keyAlias
        if (credAlias.isNullOrBlank()) {
            throw ProviderError.MissingCredentials(profile.displayName)
        }

        var keyFingerprintPrefix: String? = null
        var keyFingerprintSuffix: String? = null
        var exactKeyLength = 0

        when (val lookup = credentialVault.retrieveKey(credAlias)) {
            is CredentialRetrievalResult.Found -> {
                try {
                    val trimmed = String(lookup.secretChars).trim()
                    if (trimmed.isEmpty()) {
                        throw ProviderError.MissingCredentials(profile.displayName)
                    }
                    exactKeyLength = trimmed.length
                    if (trimmed.length >= 8) {
                        keyFingerprintPrefix = trimmed.take(4)
                        keyFingerprintSuffix = trimmed.takeLast(4)
                    }
                    // Official Anthropic API key header (never combined with Authorization: Bearer)
                    builder.header(ANTHROPIC_API_KEY_HEADER, trimmed)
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

        val redactor: (String) -> String = { raw ->
            var cleaned = EndpointValidator.redactSecretsInText(raw)
            if (keyFingerprintPrefix != null && keyFingerprintSuffix != null && exactKeyLength >= 8) {
                val escapedPrefix = Regex.escape(keyFingerprintPrefix)
                val escapedSuffix = Regex.escape(keyFingerprintSuffix)
                val middleLen = (exactKeyLength - 8).coerceAtLeast(0)
                val exactPattern = Regex("$escapedPrefix\\S{$middleLen}$escapedSuffix")
                cleaned = exactPattern.replace(cleaned, "[REDACTED_CREDENTIAL]")
            }
            cleaned
        }

        return builder.build() to redactor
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

    /**
     * Parses Anthropic's native Server-Sent Events stream for `POST /v1/messages`.
     *
     * Lifecycle events handled:
     * - `message_start`: records initial `input_tokens` / `output_tokens`.
     * - `content_block_start`: tracks block type (`text`, `thinking`, `tool_use`, etc.) per index;
     *   only `text` blocks emit user-visible prose.
     * - `content_block_delta`: emits `text_delta.text` only; ignores `thinking_delta`,
     *   `signature_delta`, `input_json_delta`, and unknown delta types.
     * - `content_block_stop`: closes block state for index.
     * - `message_delta`: records `stop_reason` and cumulative `output_tokens`.
     * - `message_stop`: required valid terminal event before marking completion.
     * - `ping`: keepalive, ignored safely.
     * - `error`: throws mapped, secret-redacted `ProviderError`.
     */
    private suspend fun parseSseStream(
        source: BufferedSource,
        modelId: String,
        redactor: (String) -> String,
        emitChunk: suspend (ChatChunk) -> Unit,
    ) {
        var totalBytesRead = 0L
        var emittedAnyText = false
        var receivedMessageStop = false
        var stopReason: String? = null
        var inputTokens: Int? = null
        var outputTokens: Int? = null
        val activeBlockTypes = mutableMapOf<Int, String>()

        var currentEventName: String? = null
        val eventDataBuffer = StringBuilder()

        fun buildCurrentUsage(): TokenUsage? {
            if (inputTokens == null && outputTokens == null) return null
            val total = if (inputTokens != null && outputTokens != null) {
                inputTokens!! + outputTokens!!
            } else {
                null
            }
            return TokenUsage(
                promptTokens = inputTokens,
                completionTokens = outputTokens,
                totalTokens = total,
                isEstimated = false,
            )
        }

        suspend fun flushEvent() {
            val eventHint = currentEventName
            currentEventName = null
            if (eventDataBuffer.isEmpty()) return
            val payload = eventDataBuffer.toString().trim()
            eventDataBuffer.setLength(0)
            if (payload.isEmpty()) return

            val event = parseAnthropicSseEvent(payload, eventHint)
            when (event) {
                is AnthropicSseEvent.MessageStart -> {
                    if (event.inputTokens != null) inputTokens = event.inputTokens
                    if (event.outputTokens != null) outputTokens = event.outputTokens
                }
                is AnthropicSseEvent.ContentBlockStart -> {
                    activeBlockTypes[event.index] = event.blockType
                    if (event.blockType == "text" && event.initialText.isNotEmpty()) {
                        emittedAnyText = true
                        emitChunk(
                            ChatChunk(
                                deltaText = event.initialText,
                                isFinal = false,
                                finishReason = null,
                                usage = buildCurrentUsage(),
                            ),
                        )
                    }
                }
                is AnthropicSseEvent.ContentBlockDelta -> {
                    val blockType = activeBlockTypes[event.index]
                    val isVisibleText = event.deltaType == "text_delta" &&
                        (blockType == null || blockType == "text")
                    if (isVisibleText && event.text.isNotEmpty()) {
                        emittedAnyText = true
                        emitChunk(
                            ChatChunk(
                                deltaText = event.text,
                                isFinal = false,
                                finishReason = null,
                                usage = buildCurrentUsage(),
                            ),
                        )
                    }
                }
                is AnthropicSseEvent.ContentBlockStop -> {
                    activeBlockTypes.remove(event.index)
                }
                is AnthropicSseEvent.MessageDelta -> {
                    if (event.stopReason != null) stopReason = event.stopReason
                    if (event.outputTokens != null) outputTokens = event.outputTokens
                }
                is AnthropicSseEvent.MessageStop -> {
                    receivedMessageStop = true
                }
                is AnthropicSseEvent.Ping, is AnthropicSseEvent.Unknown -> {
                    // Keepalive or forward-compatible event; ignore safely
                }
                is AnthropicSseEvent.StreamError -> {
                    throw mapAnthropicErrorEnvelope(
                        httpStatus = statusForErrorType(event.error.type),
                        envelope = event.error,
                        modelId = modelId,
                        retryAfterSeconds = null,
                        redactor = redactor,
                    )
                }
            }
        }

        while (true) {
            currentCoroutineContext().ensureActive()
            val rawLine = readBoundedLine(source, EndpointValidator.MAX_SSE_LINE_CHARS) ?: break
            totalBytesRead += rawLine.length + 1
            if (totalBytesRead > EndpointValidator.MAX_RESPONSE_BODY_BYTES) {
                throw ProviderError.MalformedResponse(
                    "Response stream exceeded the ${EndpointValidator.MAX_RESPONSE_BODY_BYTES / (1024 * 1024)} MB safety limit.",
                )
            }

            if (rawLine.isEmpty()) {
                flushEvent()
                continue
            }

            if (rawLine.startsWith(":")) {
                // SSE comment / keepalive
                continue
            }

            when {
                rawLine.startsWith("event:") -> {
                    currentEventName = rawLine.removePrefix("event:").trim()
                }
                rawLine.startsWith("data:") -> {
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
                // Ignore id: / retry: or unknown SSE header lines
            }
        }

        // If the coroutine was cancelled concurrently with EOF, propagate CancellationException
        // rather than misclassifying user cancellation as a network failure.
        currentCoroutineContext().ensureActive()

        // Flush any trailing event that reached EOF without a terminating blank line
        flushEvent()

        if (!receivedMessageStop) {
            currentCoroutineContext().ensureActive()
            if (emittedAnyText) {
                throw ProviderError.NetworkFailure(
                    "Anthropic Claude stream ended unexpectedly before message_stop. Partial output was preserved as incomplete.",
                )
            } else {
                throw ProviderError.MalformedResponse(
                    "Anthropic Claude stream closed before completing a valid message.",
                )
            }
        }

        if (!emittedAnyText) {
            val detail = if (!stopReason.isNullOrBlank()) {
                "Anthropic Claude completed without returning text (stop_reason: $stopReason)."
            } else {
                "Anthropic Claude returned an empty streaming response."
            }
            throw ProviderError.MalformedResponse(detail)
        }

        emitChunk(
            ChatChunk(
                deltaText = "",
                isFinal = true,
                finishReason = stopReason ?: "end_turn",
                usage = buildCurrentUsage(),
            ),
        )
    }

    private suspend fun parseNonStreamingJson(
        source: BufferedSource,
        modelId: String,
        redactor: (String) -> String,
        emitChunk: suspend (ChatChunk) -> Unit,
    ) {
        val rawBody = readBoundedUtf8(source, EndpointValidator.MAX_RESPONSE_BODY_BYTES.toLong()).trim()
        if (rawBody.isBlank()) {
            throw ProviderError.MalformedResponse("Anthropic Claude returned an empty response.")
        }

        var responseType: String? = null
        var stopReason: String? = null
        var inputTokens: Int? = null
        var outputTokens: Int? = null
        var inlineError: AnthropicErrorEnvelope? = null
        val combinedText = StringBuilder()

        try {
            val buffer = Buffer().writeUtf8(rawBody)
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
                    throw ProviderError.MalformedResponse("Expected JSON object in Anthropic Claude response.")
                }
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "type" -> responseType = reader.nextNullableString()
                        "stop_reason" -> stopReason = reader.nextNullableString()
                        "error" -> inlineError = readErrorObject(reader)
                        "usage" -> {
                            val (inTok, outTok) = readUsageObject(reader)
                            if (inTok != null) inputTokens = inTok
                            if (outTok != null) outputTokens = outTok
                        }
                        "content" -> {
                            if (reader.peek() == JsonReader.Token.BEGIN_ARRAY) {
                                reader.beginArray()
                                while (reader.hasNext()) {
                                    if (reader.peek() == JsonReader.Token.BEGIN_OBJECT) {
                                        val (blockType, blockText) = readContentBlockObject(reader)
                                        if (blockType == "text" && blockText.isNotEmpty()) {
                                            combinedText.append(blockText)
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
            throw ProviderError.MalformedResponse("Malformed JSON response received from Anthropic Claude.")
        } catch (_: JsonEncodingException) {
            throw ProviderError.MalformedResponse("Malformed JSON syntax received from Anthropic Claude.")
        } catch (_: Exception) {
            throw ProviderError.MalformedResponse("Unable to parse Anthropic Claude response payload.")
        }

        if (responseType == "error" || inlineError != null) {
            val env = inlineError ?: AnthropicErrorEnvelope()
            throw mapAnthropicErrorEnvelope(
                httpStatus = statusForErrorType(env.type),
                envelope = env,
                modelId = modelId,
                retryAfterSeconds = null,
                redactor = redactor,
            )
        }

        val text = combinedText.toString()
        if (text.isBlank()) {
            val detail = if (!stopReason.isNullOrBlank()) {
                "Anthropic Claude returned no text content (stop_reason: $stopReason)."
            } else {
                "Anthropic Claude response did not contain assistant text."
            }
            throw ProviderError.MalformedResponse(detail)
        }

        val total = if (inputTokens != null && outputTokens != null) inputTokens + outputTokens else null
        val usage = if (inputTokens != null || outputTokens != null) {
            TokenUsage(inputTokens, outputTokens, total, isEstimated = false)
        } else {
            null
        }

        emitChunk(
            ChatChunk(
                deltaText = text,
                isFinal = true,
                finishReason = stopReason ?: "end_turn",
                usage = usage,
            ),
        )
    }

    private sealed interface AnthropicSseEvent {
        data class MessageStart(val inputTokens: Int?, val outputTokens: Int?) : AnthropicSseEvent
        data class ContentBlockStart(val index: Int, val blockType: String, val initialText: String) : AnthropicSseEvent
        data class ContentBlockDelta(val index: Int, val deltaType: String, val text: String) : AnthropicSseEvent
        data class ContentBlockStop(val index: Int) : AnthropicSseEvent
        data class MessageDelta(val stopReason: String?, val outputTokens: Int?) : AnthropicSseEvent
        data object MessageStop : AnthropicSseEvent
        data object Ping : AnthropicSseEvent
        data class StreamError(val error: AnthropicErrorEnvelope) : AnthropicSseEvent
        data object Unknown : AnthropicSseEvent
    }

    private fun parseAnthropicSseEvent(json: String, eventHint: String?): AnthropicSseEvent {
        return try {
            val buffer = Buffer().writeUtf8(json)
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
                    throw ProviderError.MalformedResponse("Expected JSON object in Anthropic SSE event.")
                }

                var payloadType: String? = null
                var index = 0
                var msgInputTokens: Int? = null
                var msgOutputTokens: Int? = null
                var blockType = ""
                var blockInitialText = ""
                var deltaType = ""
                var deltaText = ""
                var deltaStopReason: String? = null
                var topLevelUsageOutput: Int? = null
                var errorEnvelope: AnthropicErrorEnvelope? = null

                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "type" -> payloadType = reader.nextNullableString()
                        "index" -> index = reader.nextNullableInt() ?: 0
                        "message" -> {
                            if (reader.peek() == JsonReader.Token.BEGIN_OBJECT) {
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    when (reader.nextName()) {
                                        "usage" -> {
                                            val (inTok, outTok) = readUsageObject(reader)
                                            if (inTok != null) msgInputTokens = inTok
                                            if (outTok != null) msgOutputTokens = outTok
                                        }
                                        else -> reader.skipValue()
                                    }
                                }
                                reader.endObject()
                            } else {
                                reader.skipValue()
                            }
                        }
                        "content_block" -> {
                            val (bType, bText) = readContentBlockObject(reader)
                            blockType = bType
                            blockInitialText = bText
                        }
                        "delta" -> {
                            if (reader.peek() == JsonReader.Token.BEGIN_OBJECT) {
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    when (reader.nextName()) {
                                        "type" -> deltaType = reader.nextNullableString().orEmpty()
                                        "text" -> deltaText = reader.nextNullableString().orEmpty()
                                        "stop_reason" -> deltaStopReason = reader.nextNullableString()
                                        else -> reader.skipValue()
                                    }
                                }
                                reader.endObject()
                            } else {
                                reader.skipValue()
                            }
                        }
                        "usage" -> {
                            val (_, outTok) = readUsageObject(reader)
                            if (outTok != null) topLevelUsageOutput = outTok
                        }
                        "error" -> {
                            errorEnvelope = readErrorObject(reader)
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()

                val effectiveType = payloadType ?: eventHint.orEmpty()
                when (effectiveType) {
                    "message_start" -> AnthropicSseEvent.MessageStart(msgInputTokens, msgOutputTokens)
                    "content_block_start" -> AnthropicSseEvent.ContentBlockStart(index, blockType, blockInitialText)
                    "content_block_delta" -> AnthropicSseEvent.ContentBlockDelta(index, deltaType, deltaText)
                    "content_block_stop" -> AnthropicSseEvent.ContentBlockStop(index)
                    "message_delta" -> AnthropicSseEvent.MessageDelta(deltaStopReason, topLevelUsageOutput)
                    "message_stop" -> AnthropicSseEvent.MessageStop
                    "ping" -> AnthropicSseEvent.Ping
                    "error" -> AnthropicSseEvent.StreamError(errorEnvelope ?: AnthropicErrorEnvelope())
                    else -> AnthropicSseEvent.Unknown
                }
            }
        } catch (e: ProviderError) {
            throw e
        } catch (_: JsonDataException) {
            throw ProviderError.MalformedResponse("Malformed JSON event received from Anthropic Claude.")
        } catch (_: JsonEncodingException) {
            throw ProviderError.MalformedResponse("Malformed JSON syntax received from Anthropic Claude.")
        } catch (_: Exception) {
            throw ProviderError.MalformedResponse("Unable to parse Anthropic Claude stream event.")
        }
    }

    private fun readContentBlockObject(reader: JsonReader): Pair<String, String> {
        if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
            reader.skipValue()
            return "" to ""
        }
        var type = ""
        var text = ""
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "type" -> type = reader.nextNullableString().orEmpty()
                "text" -> text = reader.nextNullableString().orEmpty()
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return type to text
    }

    private fun readUsageObject(reader: JsonReader): Pair<Int?, Int?> {
        if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
            reader.skipValue()
            return null to null
        }
        var input: Int? = null
        var output: Int? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "input_tokens" -> input = reader.nextNullableInt()
                "output_tokens" -> output = reader.nextNullableInt()
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return input to output
    }

    private data class AnthropicErrorEnvelope(
        val type: String? = null,
        val message: String? = null,
    )

    private fun readErrorObject(reader: JsonReader): AnthropicErrorEnvelope {
        if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
            val fallback = reader.nextNullableString()
            return AnthropicErrorEnvelope(message = fallback)
        }
        var type: String? = null
        var message: String? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "type" -> type = reader.nextNullableString()
                "message" -> message = reader.nextNullableString()
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return AnthropicErrorEnvelope(type = type, message = message)
    }

    private fun parseErrorEnvelope(rawBody: String): AnthropicErrorEnvelope {
        if (rawBody.isBlank()) return AnthropicErrorEnvelope()
        return try {
            val buffer = Buffer().writeUtf8(rawBody)
            var envelope = AnthropicErrorEnvelope()
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) return AnthropicErrorEnvelope()
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "error" -> envelope = readErrorObject(reader)
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
            envelope
        } catch (_: Exception) {
            AnthropicErrorEnvelope()
        }
    }

    private fun statusForErrorType(errorType: String?): Int = when (errorType?.lowercase()) {
        "invalid_request_error" -> 400
        "authentication_error" -> 401
        "billing_error" -> 402
        "permission_error" -> 403
        "not_found_error" -> 404
        "request_too_large" -> 413
        "rate_limit_error" -> 429
        "overloaded_error" -> 529
        "api_error" -> 500
        else -> 500
    }

    private fun mapHttpError(
        response: Response,
        modelId: String,
        redactor: (String) -> String,
    ): ProviderError {
        val statusCode = response.code
        val retryAfter = response.header("Retry-After")?.trim()?.toIntOrNull()
        val bodySnippet = readBoundedUtf8(response.body?.source(), MAX_ERROR_BODY_BYTES)
        val envelope = parseErrorEnvelope(bodySnippet)
        return mapAnthropicErrorEnvelope(statusCode, envelope, modelId, retryAfter, redactor)
    }

    private fun mapAnthropicErrorEnvelope(
        httpStatus: Int,
        envelope: AnthropicErrorEnvelope,
        modelId: String,
        retryAfterSeconds: Int?,
        redactor: (String) -> String,
    ): ProviderError {
        val errorType = envelope.type?.lowercase().orEmpty()
        val lowerMessage = envelope.message.orEmpty().lowercase()
        val safeSnippet = envelope.message
            ?.let(redactor)
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.take(220)
            ?.takeIf { it.isNotBlank() }

        if (errorType == "authentication_error" || httpStatus == 401) {
            return ProviderError.InvalidCredentials(
                "Anthropic rejected your API key (HTTP 401). Verify your key in the Anthropic Console and re-enter it in Models & Providers.",
            )
        }

        if (errorType == "billing_error" || httpStatus == 402) {
            return ProviderError.InsufficientCredits(
                "Your Anthropic API account reported a billing or credit limit issue (HTTP $httpStatus). Check your Anthropic Console billing balance.",
            )
        }

        if (errorType == "permission_error" || httpStatus == 403) {
            return if (lowerMessage.contains("credit") || lowerMessage.contains("billing")) {
                ProviderError.InsufficientCredits(
                    "Anthropic denied this request due to billing or credit restrictions (HTTP 403).",
                )
            } else {
                ProviderError.InvalidCredentials(
                    "Access denied by Anthropic (HTTP 403). Verify API key permissions, workspace access, and model eligibility in the Anthropic Console.",
                )
            }
        }

        if (errorType == "rate_limit_error" || httpStatus == 429) {
            return ProviderError.RateLimited(retryAfterSeconds = retryAfterSeconds)
        }

        if (errorType == "not_found_error" || httpStatus == 404) {
            return if (modelId.isNotBlank() && (lowerMessage.contains("model") || lowerMessage.contains("not_found"))) {
                ProviderError.UnsupportedModel(modelId)
            } else {
                ProviderError.InvalidEndpointConfig(
                    "Anthropic endpoint or model not found (HTTP 404). Verify the base URL (usually https://api.anthropic.com) and model ID.",
                )
            }
        }

        if (errorType == "request_too_large" || httpStatus == 413) {
            return ProviderError.InvalidEndpointConfig(
                "Conversation payload exceeded Anthropic's request size limit (HTTP 413). Start a shorter conversation and retry.",
            )
        }

        if (errorType == "invalid_request_error" || httpStatus == 400) {
            return when {
                lowerMessage.contains("credit balance") || lowerMessage.contains("billing") ->
                    ProviderError.InsufficientCredits(
                        "Anthropic rejected the request due to insufficient API credit balance (HTTP 400). Check your Anthropic Console billing.",
                    )
                modelId.isNotBlank() && lowerMessage.contains("model") ->
                    ProviderError.UnsupportedModel(modelId)
                else -> ProviderError.InvalidEndpointConfig(
                    safeSnippet?.let { "Anthropic rejected the request (HTTP 400): $it" }
                        ?: "Anthropic rejected the request parameters (HTTP 400). Verify your model ID and request settings.",
                )
            }
        }

        if (errorType == "overloaded_error" || httpStatus == 529) {
            return ProviderError.ServerError(statusCode = 529)
        }

        if (httpStatus == 504) {
            return ProviderError.Timeout("Anthropic Claude timed out while generating a response (HTTP 504).")
        }

        if (errorType == "api_error" || httpStatus in 500..599) {
            return ProviderError.ServerError(statusCode = httpStatus)
        }

        return ProviderError.InvalidEndpointConfig(
            safeSnippet?.let { "Anthropic Claude rejected the request (HTTP $httpStatus): $it" }
                ?: "Anthropic Claude rejected the request (HTTP $httpStatus).",
        )
    }

    private data class ModelsPage(
        val models: List<ModelInfo>,
        val hasMore: Boolean,
        val lastId: String?,
    )

    private fun parseModelsPage(rawBody: String, profile: ProviderProfile): ModelsPage {
        if (rawBody.isBlank()) {
            throw ProviderError.MalformedResponse("Anthropic Models API returned an empty response.")
        }
        val models = mutableListOf<ModelInfo>()
        var hasMore = false
        var lastId: String? = null
        var sawDataArray = false

        try {
            val buffer = Buffer().writeUtf8(rawBody)
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
                    throw ProviderError.MalformedResponse("Expected JSON object from Anthropic Models API.")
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
                                        readModelObject(reader, profile)?.let { models.add(it) }
                                    } else {
                                        reader.skipValue()
                                    }
                                }
                                reader.endArray()
                            } else {
                                reader.skipValue()
                            }
                        }
                        "has_more" -> {
                            if (reader.peek() == JsonReader.Token.BOOLEAN) {
                                hasMore = reader.nextBoolean()
                            } else {
                                reader.skipValue()
                            }
                        }
                        "last_id" -> lastId = reader.nextNullableString()
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
        } catch (e: ProviderError) {
            throw e
        } catch (_: JsonDataException) {
            throw ProviderError.MalformedResponse("Malformed JSON received from Anthropic Models API.")
        } catch (_: JsonEncodingException) {
            throw ProviderError.MalformedResponse("Malformed JSON syntax received from Anthropic Models API.")
        } catch (_: Exception) {
            throw ProviderError.MalformedResponse("Unable to parse Anthropic Models API response.")
        }

        if (!sawDataArray) {
            throw ProviderError.MalformedResponse("Anthropic Models API response was missing the 'data' list.")
        }

        return ModelsPage(models = models, hasMore = hasMore, lastId = lastId)
    }

    private fun readModelObject(reader: JsonReader, profile: ProviderProfile): ModelInfo? {
        var id: String? = null
        var displayName: String? = null
        var type: String? = null
        var createdAt: String? = null

        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "id" -> id = reader.nextNullableString()
                "display_name" -> displayName = reader.nextNullableString()
                "type" -> type = reader.nextNullableString()
                "created_at" -> createdAt = reader.nextNullableString()
                else -> reader.skipValue()
            }
        }
        reader.endObject()

        val cleanId = id?.trim().orEmpty()
        if (cleanId.isEmpty()) return null
        if (type != null && type != "model") return null

        val desc = if (!createdAt.isNullOrBlank()) {
            "Discovered from Anthropic Models API (released ${createdAt.take(10)})."
        } else {
            "Discovered from Anthropic Models API."
        }

        return ModelInfo(
            id = cleanId,
            providerProfileId = profile.id,
            providerType = ProviderType.ANTHROPIC,
            displayName = displayName?.trim()?.ifBlank { null } ?: cleanId,
            description = desc,
            capabilities = capabilitiesForClaudeModel(cleanId),
            isDevelopmentMock = false,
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
            providerType = ProviderType.ANTHROPIC,
            displayName = configuredId,
            description = "Configured model on ${profile.displayName} (not returned in current Models API page).",
            capabilities = capabilitiesForClaudeModel(configuredId),
            isDevelopmentMock = false,
        )
        return listOf(configuredEntry) + discovered
    }

    private fun validateSupportedMessageParts(messages: List<ChatMessage>) {
        for (msg in messages) {
            if (msg.parts.any { it is MessagePart.AttachmentRef }) {
                throw ProviderError.UnsupportedCapability(
                    "image, PDF, and file attachments on Anthropic Claude in this milestone (text-only conversations are supported)",
                )
            }
        }
    }

    private fun normalizeAndValidateModelId(rawModelId: String): String {
        val clean = rawModelId.trim()
        if (clean.isEmpty()) {
            throw ProviderError.UnsupportedModel("(empty model ID)")
        }
        if (!clean.matches(Regex("^[A-Za-z0-9._:\\-]{1,128}$"))) {
            throw ProviderError.UnsupportedModel(clean)
        }
        return clean
    }

    private sealed interface AnthropicBlock {
        data class Text(val text: String) : AnthropicBlock
        data class Image(val mediaType: String, val base64Data: String) : AnthropicBlock
        data class DocumentPdf(val base64Data: String) : AnthropicBlock
    }

    private data class AnthropicTurn(
        val role: String,
        val blocks: List<AnthropicBlock>,
    ) {
        val isTextOnly: Boolean
            get() = blocks.all { it is AnthropicBlock.Text }

        fun combinedText(): String = blocks
            .filterIsInstance<AnthropicBlock.Text>()
            .joinToString("\n\n") { it.text }
    }

    internal fun buildMessagesRequestJson(
        modelId: String,
        messages: List<ChatMessage>,
        config: GenerationConfig,
        stream: Boolean,
    ): String {
        val resolved = messages.map { msg ->
            ResolvedMessagePayload(
                message = msg,
                userText = msg.content,
                attachments = emptyList(),
            )
        }
        return buildResolvedMessagesRequestJson(
            modelId = modelId,
            resolvedMessages = resolved,
            config = config,
            stream = stream,
        )
    }

    internal fun buildResolvedMessagesRequestJson(
        modelId: String,
        resolvedMessages: List<ResolvedMessagePayload>,
        config: GenerationConfig,
        stream: Boolean,
    ): String {
        val systemParts = mutableListOf<String>()
        if (!config.systemPrompt.isNullOrBlank()) {
            systemParts.add(config.systemPrompt.trim())
        }

        val normalizedTurns = mutableListOf<AnthropicTurn>()
        for (resolved in resolvedMessages) {
            val msg = resolved.message
            if (msg.role == MessageRole.ASSISTANT && msg.status != MessageStatus.COMPLETED) {
                continue
            }

            if (msg.role == MessageRole.SYSTEM) {
                val text = resolved.userText.trim()
                if (text.isNotEmpty()) systemParts.add(text)
                continue
            }

            val turnBlocks = buildBlocksForResolvedTurn(resolved)
            if (turnBlocks.isEmpty()) continue

            val mappedRole = if (msg.role == MessageRole.USER) "user" else "assistant"
            val previous = normalizedTurns.lastOrNull()
            if (previous != null && previous.role == mappedRole) {
                // Merge consecutive same-role turns per Anthropic alternating-turn rule
                // without discarding any user or assistant content.
                normalizedTurns[normalizedTurns.lastIndex] = previous.copy(
                    blocks = previous.blocks + turnBlocks,
                )
            } else {
                normalizedTurns.add(AnthropicTurn(mappedRole, turnBlocks))
            }
        }

        if (normalizedTurns.isEmpty()) {
            throw ProviderError.InvalidEndpointConfig("Cannot send an empty conversation to Anthropic Claude.")
        }

        // Anthropic Messages API requires the first message in `messages` to be role "user".
        // If history starts with an assistant turn, prepend a neutral user anchor rather than discarding context.
        if (normalizedTurns.first().role != "user") {
            normalizedTurns.add(0, AnthropicTurn("user", listOf(AnthropicBlock.Text("[Prior conversation context]"))))
        }

        val maxTokens = (config.maxOutputTokens ?: DEFAULT_MAX_TOKENS)
            .coerceIn(1, MAX_ALLOWED_OUTPUT_TOKENS)

        val buffer = Buffer()
        JsonWriter.of(buffer).use { writer ->
            writer.beginObject()
            writer.name("model").value(modelId)
            writer.name("max_tokens").value(maxTokens.toLong())
            writer.name("stream").value(stream)

            if (systemParts.isNotEmpty()) {
                writer.name("system").value(systemParts.joinToString("\n\n"))
            }

            config.temperature?.let { temp ->
                writer.name("temperature").value(temp.toDouble().coerceIn(0.0, 1.0))
            }

            writer.name("messages")
            writer.beginArray()
            for (turn in normalizedTurns) {
                writer.beginObject()
                writer.name("role").value(turn.role)
                if (turn.isTextOnly) {
                    writer.name("content").value(turn.combinedText())
                } else {
                    writer.name("content")
                    writer.beginArray()
                    for (block in turn.blocks) {
                        when (block) {
                            is AnthropicBlock.Text -> {
                                writer.beginObject()
                                writer.name("type").value("text")
                                writer.name("text").value(block.text)
                                writer.endObject()
                            }
                            is AnthropicBlock.Image -> {
                                writer.beginObject()
                                writer.name("type").value("image")
                                writer.name("source")
                                writer.beginObject()
                                writer.name("type").value("base64")
                                writer.name("media_type").value(block.mediaType)
                                writer.name("data").value(block.base64Data)
                                writer.endObject()
                                writer.endObject()
                            }
                            is AnthropicBlock.DocumentPdf -> {
                                writer.beginObject()
                                writer.name("type").value("document")
                                writer.name("source")
                                writer.beginObject()
                                writer.name("type").value("base64")
                                writer.name("media_type").value("application/pdf")
                                writer.name("data").value(block.base64Data)
                                writer.endObject()
                                writer.endObject()
                            }
                        }
                    }
                    writer.endArray()
                }
                writer.endObject()
            }
            writer.endArray()
            writer.endObject()
        }
        return buffer.readUtf8()
    }

    private fun buildBlocksForResolvedTurn(resolved: ResolvedMessagePayload): List<AnthropicBlock> {
        val blocks = mutableListOf<AnthropicBlock>()
        val trimmedText = resolved.userText.trim()
        if (trimmedText.isNotEmpty()) {
            blocks += AnthropicBlock.Text(trimmedText)
        }
        for (att in resolved.attachments) {
            when (att) {
                is ResolvedAttachmentPayload.TextBlock -> blocks += AnthropicBlock.Text(att.formattedText)
                is ResolvedAttachmentPayload.HistoricalUnavailableMarker -> blocks += AnthropicBlock.Text(att.markerText)
                is ResolvedAttachmentPayload.NativeImage -> blocks += AnthropicBlock.Image(att.mimeType, att.base64Data)
                is ResolvedAttachmentPayload.NativePdf -> blocks += AnthropicBlock.DocumentPdf(att.base64Data)
                is ResolvedAttachmentPayload.KeyframeImages -> {
                    if (att.metadataText.isNotBlank()) {
                        blocks += AnthropicBlock.Text(att.metadataText)
                    }
                    for (frame in att.images) {
                        blocks += AnthropicBlock.Image(frame.mimeType, frame.base64Data)
                    }
                }
                is ResolvedAttachmentPayload.NativeAudio -> {
                    throw ProviderError.UnsupportedCapability("direct audio binary inputs on Anthropic Claude")
                }
                is ResolvedAttachmentPayload.NativeVideo -> {
                    throw ProviderError.UnsupportedCapability("direct video binary inputs on Anthropic Claude")
                }
            }
        }
        return blocks
    }

    private fun readBoundedLine(source: BufferedSource, maxChars: Int): String? {
        if (source.exhausted()) return null
        val lineBytes = Buffer()
        while (!source.exhausted()) {
            val b = source.readByte().toInt() and 0xFF
            if (b == '\n'.code) {
                break
            }
            if (b == '\r'.code) {
                if (source.request(1) && source.buffer[0].toInt() == '\n'.code) {
                    source.readByte()
                }
                break
            }
            lineBytes.writeByte(b)
            if (lineBytes.size > maxChars * 4L) {
                throw ProviderError.MalformedResponse("Streaming line exceeded safe length limit.")
            }
        }
        val decoded = lineBytes.readUtf8()
        if (decoded.length > maxChars) {
            throw ProviderError.MalformedResponse("Streaming line exceeded safe character limit.")
        }
        return decoded
    }

    private fun readBoundedUtf8(source: BufferedSource?, maxBytes: Long): String {
        if (source == null) return ""
        val sink = Buffer()
        var total = 0L
        while (true) {
            val read = source.read(sink, minOf(8192L, maxBytes - total + 1L))
            if (read == -1L) break
            total += read
            if (total > maxBytes) {
                throw ProviderError.MalformedResponse("Response exceeded maximum safe size limit.")
            }
        }
        return sink.readUtf8()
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
            JsonReader.Token.NUMBER -> nextInt()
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
        const val DEFAULT_BASE_URL = "https://api.anthropic.com"
        const val FALLBACK_MODEL_ID = "claude-sonnet-4-20250514"
        const val ANTHROPIC_API_KEY_HEADER = "x-api-key"
        const val ANTHROPIC_VERSION_HEADER = "anthropic-version"

        /**
         * Stable documented Anthropic API version supporting the native Messages API
         * (`max_tokens`, `system`, `temperature`, SSE streaming) and Models API (`GET /v1/models`).
         * Reference: https://platform.claude.com/docs/en/api/overview
         */
        const val ANTHROPIC_API_VERSION = "2023-06-01"

        const val DEFAULT_MAX_TOKENS = 4096
        const val MAX_ALLOWED_OUTPUT_TOKENS = 64_000

        private const val MODELS_PAGE_LIMIT = 100
        private const val MAX_MODEL_PAGES = 10
        private const val MAX_DISCOVERED_MODELS = 500
        private const val MAX_REDIRECT_HOPS = 3
        private const val MAX_ERROR_BODY_BYTES = 16L * 1024L

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

        fun createDefaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        fun buildMessagesUrl(normalizedBaseUrl: String): String {
            val trimmed = normalizedBaseUrl.trimEnd('/')
            return when {
                trimmed.endsWith("/v1/messages") -> trimmed
                trimmed.endsWith("/v1") -> "$trimmed/messages"
                else -> "$trimmed/v1/messages"
            }
        }

        fun buildModelsListUrl(
            normalizedBaseUrl: String,
            limit: Int = MODELS_PAGE_LIMIT,
            afterId: String? = null,
        ): String {
            val trimmed = normalizedBaseUrl.trimEnd('/')
            val baseModelsPath = when {
                trimmed.endsWith("/v1/models") -> trimmed
                trimmed.endsWith("/v1") -> "$trimmed/models"
                else -> "$trimmed/v1/models"
            }
            val parsed = baseModelsPath.toHttpUrlOrNull()
                ?: throw ProviderError.InvalidEndpointConfig("Invalid Anthropic Models URL: $baseModelsPath")
            val urlBuilder = parsed.newBuilder()
                .addQueryParameter("limit", limit.coerceIn(1, 1000).toString())
            if (!afterId.isNullOrBlank()) {
                urlBuilder.addQueryParameter("after_id", afterId.trim())
            }
            return urlBuilder.build().toString()
        }

        /**
         * Conservative capability mapping for Anthropic Claude model families.
         * Claude 3 / 3.5 / 3.7 / 4 models natively support vision and PDF document blocks.
         */
        internal fun capabilitiesForClaudeModel(modelId: String): ModelCapabilities {
            val lower = modelId.trim().lowercase()
            val isMultimodalClaude = lower.startsWith("claude-3") ||
                lower.startsWith("claude-sonnet-4") ||
                lower.startsWith("claude-opus-4") ||
                lower.startsWith("claude-haiku-4") ||
                lower.startsWith("claude-4")
            return ModelCapabilities(
                supportsStreaming = true,
                supportsVision = isMultimodalClaude,
                supportsToolCalling = false,
                supportsSystemPrompt = true,
                supportsPdfInput = isMultimodalClaude,
                supportsAudioInput = false,
                supportsVideoInput = false,
            )
        }

        /**
         * Explicit offline/unauthenticated fallback model entry. Clearly states that it
         * is a fallback placeholder and NOT a remotely discovered list from Anthropic.
         */
        fun explicitFallbackModelsFor(profile: ProviderProfile): List<ModelInfo> {
            val fallbackId = profile.defaultModelId.trim().ifBlank { FALLBACK_MODEL_ID }
            return listOf(
                ModelInfo(
                    id = fallbackId,
                    providerProfileId = profile.id,
                    providerType = ProviderType.ANTHROPIC,
                    displayName = fallbackId,
                    description = "Configured fallback model (not remotely discovered). Add your Anthropic API key and tap Refresh Models to load live models.",
                    capabilities = capabilitiesForClaudeModel(fallbackId),
                    isDevelopmentMock = false,
                ),
            )
        }
    }
}
