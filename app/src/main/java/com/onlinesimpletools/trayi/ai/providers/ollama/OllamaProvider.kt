package com.onlinesimpletools.trayi.ai.providers.ollama

import com.onlinesimpletools.trayi.ai.contracts.ChatChunk
import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.ChatProvider
import com.onlinesimpletools.trayi.ai.contracts.ConnectionTestResult
import com.onlinesimpletools.trayi.ai.contracts.CredentialRetrievalResult
import com.onlinesimpletools.trayi.ai.contracts.CredentialVault
import com.onlinesimpletools.trayi.ai.contracts.GenerationConfig
import com.onlinesimpletools.trayi.ai.contracts.MessageRole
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
import com.onlinesimpletools.trayi.attachments.ResolvedAttachmentPayload
import com.onlinesimpletools.trayi.attachments.ResolvedMessagePayload
import com.onlinesimpletools.trayi.core.security.EndpointValidator
import com.squareup.moshi.JsonDataException
import com.squareup.moshi.JsonEncodingException
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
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
import java.net.UnknownServiceException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Native Ollama REST & NDJSON streaming provider adapter.
 *
 * Official Ollama API documentation references:
 * - API Overview: https://docs.ollama.com/api
 * - Chat Completions (`POST /api/chat`, streaming NDJSON): https://docs.ollama.com/api/chat
 * - List Local Models (`GET /api/tags`): https://docs.ollama.com/api/tags
 *
 * Protocol & security guarantees:
 * - Uses Ollama's native endpoints (`/api/chat` with `application/x-ndjson` and `/api/tags`),
 *   NOT OpenAI-compatible SSE parsing.
 * - Requires NO API key for standard local/LAN Ollama servers; supports optional Bearer
 *   authentication from [CredentialVault] for authenticated HTTPS reverse proxies/tunnels.
 * - Validates every base URL and redirect hop through [EndpointValidator] (blocking public HTTP,
 *   cloud metadata endpoints, cross-host/cross-port redirects, and HTTPS->HTTP downgrades).
 * - Preserves exact Ollama model identifiers including tags (e.g., `llama3.2:latest`).
 * - Never fabricates token usage, vision support, or tool-calling support.
 */
class OllamaProvider(
    private val credentialVault: CredentialVault,
    private val httpClient: OkHttpClient = OpenAiCompatibleProvider.createDefaultHttpClient(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxTagsResponseBytes: Long = MAX_TAGS_RESPONSE_BYTES,
) : ChatProvider {

    override val providerType: ProviderType = ProviderType.OLLAMA
    override val displayName: String = ProviderType.OLLAMA.displayName
    override val isDevelopmentMock: Boolean = false

    override suspend fun discoverModels(profile: ProviderProfile): Result<List<ModelInfo>> =
        withContext(ioDispatcher) {
            val urlCheck = EndpointValidator.validateEndpointUrl(profile.baseUrl, profile.providerType)
            if (!urlCheck.isValid || urlCheck.normalizedUrl == null) {
                return@withContext Result.failure(
                    ProviderError.InvalidEndpointConfig(
                        urlCheck.errorMessage ?: "Invalid Ollama server URL.",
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
                    val tagsUrl = buildTagsUrl(urlCheck.normalizedUrl)
                    val (request, redactor) = buildAuthorizedRequest(
                        url = tagsUrl,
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
                        maxBytes = maxTagsResponseBytes,
                        failOnExceed = true,
                    )
                    val parsedModels = parseTagsResponse(rawBody, profile)
                    if (parsedModels.isEmpty()) {
                        return@coroutineScope Result.failure(
                            ProviderError.MalformedResponse(
                                "Connected to Ollama, but no local models are installed yet. Run 'ollama pull <model>' on your Ollama host, then tap Refresh Models.",
                            ),
                        )
                    }
                    Result.success(parsedModels)
                } catch (e: CancellationException) {
                    activeCallRef.get()?.cancel()
                    throw e
                } catch (e: ProviderError) {
                    Result.failure(e)
                } catch (_: SocketTimeoutException) {
                    Result.failure(
                        ProviderError.Timeout(
                            "Ollama server timed out while listing installed models (/api/tags).",
                        ),
                    )
                } catch (e: IOException) {
                    currentCoroutineContext().ensureActive()
                    Result.failure(mapIoException(e, urlCheck.normalizedUrl))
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
                urlCheck.errorMessage ?: "Invalid Ollama server URL.",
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
            providerType = ProviderType.OLLAMA,
            model = model,
        )

        val hasCompletedTurn = resolvedMessages.any {
            it.message.status == MessageStatus.COMPLETED &&
                (it.userText.isNotBlank() || it.attachments.isNotEmpty())
        }
        if (!hasCompletedTurn) {
            throw ProviderError.InvalidEndpointConfig("Cannot send an empty conversation to Ollama.")
        }

        val payloadJson = buildResolvedNativeChatRequestJson(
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

        val targetUrl = buildChatUrl(urlCheck.normalizedUrl)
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
                    ?: throw ProviderError.MalformedResponse("Ollama returned an empty response body.")

                parseNdjsonStream(
                    source = body.source(),
                    modelId = cleanModelId,
                    redactor = redactor,
                    emitChunk = { chunk ->
                        currentCoroutineContext().ensureActive()
                        emit(chunk)
                    },
                )
            } catch (e: CancellationException) {
                activeCallRef.get()?.cancel()
                throw e
            } catch (e: ProviderError) {
                throw e
            } catch (_: SocketTimeoutException) {
                throw ProviderError.Timeout("Ollama timed out while generating a response.")
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                throw mapIoException(e, urlCheck.normalizedUrl)
            } finally {
                activeCallRef.set(null)
                cancelWatcher.cancel()
                response?.close()
            }
        }
    }.buffer(Channel.RENDEZVOUS).flowOn(ioDispatcher)

    /**
     * Verifies Ollama server reachability using the lightweight, read-only `GET /api/tags`
     * endpoint with zero generation cost and reports how many local models are installed.
     */
    override suspend fun testConnection(profile: ProviderProfile): ConnectionTestResult =
        withContext(ioDispatcher) {
            val urlCheck = EndpointValidator.validateEndpointUrl(profile.baseUrl, profile.providerType)
            if (!urlCheck.isValid || urlCheck.normalizedUrl == null) {
                return@withContext ConnectionTestResult(
                    success = false,
                    headline = "Invalid Ollama URL",
                    detail = urlCheck.errorMessage ?: "Enter a valid local/LAN HTTP or HTTPS Ollama URL.",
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
                    val tagsUrl = buildTagsUrl(urlCheck.normalizedUrl)
                    val (request, redactor) = buildAuthorizedRequest(
                        url = tagsUrl,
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
                            maxBytes = maxTagsResponseBytes,
                            failOnExceed = true,
                        )
                        val parsedModels = parseTagsResponse(bodyText, profile)
                        val warningNote = urlCheck.securityWarning?.let { " Note: $it" }.orEmpty()
                        if (parsedModels.isEmpty()) {
                            ConnectionTestResult(
                                success = true,
                                headline = "Connected to ${profile.displayName} (no models installed)",
                                detail = "Ollama server reachable ($latencyMs ms), but no local models are installed yet. Run 'ollama pull <model>' on your Ollama host, then tap Refresh Models.$warningNote",
                                latencyMs = latencyMs,
                                isSimulated = false,
                            )
                        } else {
                            ConnectionTestResult(
                                success = true,
                                headline = "Connected to ${profile.displayName}",
                                detail = "Ollama server reachable ($latencyMs ms). Found ${parsedModels.size} installed model(s).$warningNote",
                                latencyMs = latencyMs,
                                isSimulated = false,
                            )
                        }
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
                        detail = "Ollama at ${urlCheck.normalizedUrl} did not respond before the timeout elapsed.",
                        isSimulated = false,
                    )
                } catch (e: IOException) {
                    currentCoroutineContext().ensureActive()
                    val mapped = mapIoException(e, urlCheck.normalizedUrl)
                    ConnectionTestResult(
                        success = false,
                        headline = mapped.title,
                        detail = mapped.userMessage,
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
     * Builds an Ollama HTTP request.
     * Local Ollama requires no API key by default. If the user stored an optional proxy token
     * in [CredentialVault], attaches `Authorization: Bearer <token>` and zeros the retrieved
     * [CharArray] immediately.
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
            .header(
                "Accept",
                if (isPost) "application/x-ndjson, application/json" else "application/json",
            )

        for ((name, value) in customHeaders) {
            builder.header(name, value)
        }

        var keyPrefix: String? = null
        var keySuffix: String? = null
        var keyLength = 0

        val credAlias = profile.credentialRef?.keyAlias
        if (!credAlias.isNullOrBlank()) {
            when (val lookup = credentialVault.retrieveKey(credAlias)) {
                is CredentialRetrievalResult.Found -> {
                    try {
                        val token = String(lookup.secretChars).trim()
                        if (token.isNotEmpty()) {
                            keyLength = token.length
                            if (token.length >= 8) {
                                keyPrefix = token.take(4)
                                keySuffix = token.takeLast(4)
                            }
                            builder.header("Authorization", "Bearer $token")
                        } else if (profile.requiresApiKey) {
                            throw ProviderError.MissingCredentials(profile.displayName)
                        }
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
        } else if (profile.requiresApiKey) {
            throw ProviderError.MissingCredentials(profile.displayName)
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
     * Parses Ollama's native newline-delimited JSON (`application/x-ndjson`) stream from
     * `POST /api/chat`.
     *
     * Handles arbitrary TCP chunk splits, CRLF/LF delimiters, blank lines, trailing final
     * object without a newline, mid-stream `{"error": ...}` payloads, and final `done: true`
     * metadata (`done_reason`, `prompt_eval_count`, `eval_count`).
     */
    private suspend fun parseNdjsonStream(
        source: BufferedSource,
        modelId: String,
        redactor: (String) -> String,
        emitChunk: suspend (ChatChunk) -> Unit,
    ) {
        var totalBytesRead = 0L
        var emittedAnyText = false
        var sawDone = false
        var lastDoneReason: String? = null
        var finalUsage: TokenUsage? = null

        while (true) {
            currentCoroutineContext().ensureActive()
            val rawLine = OpenAiStyleTransportSupport.readBoundedLine(
                source = source,
                maxChars = EndpointValidator.MAX_SSE_LINE_CHARS,
            ) ?: break

            totalBytesRead += rawLine.length + 1
            if (totalBytesRead > EndpointValidator.MAX_RESPONSE_BODY_BYTES) {
                throw ProviderError.MalformedResponse(
                    "Ollama response stream exceeded the ${EndpointValidator.MAX_RESPONSE_BODY_BYTES / (1024 * 1024)} MB safety limit.",
                )
            }

            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue

            val frame = parseChatStreamLine(trimmed)

            if (frame.errorMessage != null) {
                throw mapOllamaErrorMessage(
                    httpStatus = 502,
                    rawErrorMessage = frame.errorMessage,
                    modelId = modelId,
                    retryAfterSeconds = null,
                    redactor = redactor,
                )
            }

            if (frame.textDelta.isNotEmpty()) {
                emittedAnyText = true
                emitChunk(
                    ChatChunk(
                        deltaText = frame.textDelta,
                        isFinal = false,
                        finishReason = null,
                        usage = null,
                    ),
                )
            }

            if (frame.promptEvalCount != null || frame.evalCount != null) {
                val prompt = frame.promptEvalCount
                val completion = frame.evalCount
                val total = if (prompt != null && completion != null) prompt + completion else null
                finalUsage = TokenUsage(
                    promptTokens = prompt,
                    completionTokens = completion,
                    totalTokens = total,
                    isEstimated = false,
                )
            }

            if (frame.done) {
                sawDone = true
                lastDoneReason = frame.doneReason
                break
            }
        }

        // Propagate user cancellation before evaluating EOF completion state.
        currentCoroutineContext().ensureActive()

        if (!sawDone) {
            if (emittedAnyText) {
                throw ProviderError.NetworkFailure(
                    "Ollama stream ended unexpectedly before completion. Partial output was preserved as incomplete.",
                )
            } else {
                throw ProviderError.MalformedResponse(
                    "Ollama stream closed before returning a valid completion.",
                )
            }
        }

        if (!emittedAnyText) {
            throw ProviderError.MalformedResponse("Ollama returned an empty streaming response.")
        }

        emitChunk(
            ChatChunk(
                deltaText = "",
                isFinal = true,
                finishReason = lastDoneReason?.takeIf { it.isNotBlank() } ?: "stop",
                usage = finalUsage,
            ),
        )
    }

    private data class ParsedOllamaFrame(
        val textDelta: String = "",
        val done: Boolean = false,
        val doneReason: String? = null,
        val promptEvalCount: Int? = null,
        val evalCount: Int? = null,
        val errorMessage: String? = null,
    )

    private fun parseChatStreamLine(json: String): ParsedOllamaFrame {
        var textDelta = ""
        var done = false
        var doneReason: String? = null
        var promptEvalCount: Int? = null
        var evalCount: Int? = null
        var errorMessage: String? = null

        try {
            val buffer = Buffer().writeUtf8(json)
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
                    throw ProviderError.MalformedResponse("Expected JSON object in Ollama NDJSON stream.")
                }
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "message" -> {
                            textDelta = readMessageContent(reader)
                        }
                        "done" -> {
                            done = reader.nextNullableBoolean() ?: false
                        }
                        "done_reason" -> {
                            doneReason = reader.nextNullableString()
                        }
                        "prompt_eval_count" -> {
                            promptEvalCount = reader.nextNullableInt()
                        }
                        "eval_count" -> {
                            evalCount = reader.nextNullableInt()
                        }
                        "error" -> {
                            errorMessage = readErrorField(reader)
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
        } catch (e: ProviderError) {
            throw e
        } catch (_: JsonDataException) {
            throw ProviderError.MalformedResponse("Malformed JSON object received from Ollama stream.")
        } catch (_: JsonEncodingException) {
            throw ProviderError.MalformedResponse("Malformed JSON syntax received from Ollama stream.")
        } catch (_: Exception) {
            throw ProviderError.MalformedResponse("Unable to parse Ollama response payload.")
        }

        return ParsedOllamaFrame(
            textDelta = textDelta,
            done = done,
            doneReason = doneReason,
            promptEvalCount = promptEvalCount,
            evalCount = evalCount,
            errorMessage = errorMessage,
        )
    }

    private fun readMessageContent(reader: JsonReader): String {
        if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
            reader.skipValue()
            return ""
        }
        var content = ""
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "content" -> {
                    content = reader.nextNullableString().orEmpty()
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return content
    }

    private fun readErrorField(reader: JsonReader): String? {
        return when (reader.peek()) {
            JsonReader.Token.NULL -> {
                reader.nextNull<Unit>()
                null
            }
            JsonReader.Token.STRING -> reader.nextString()
            JsonReader.Token.BEGIN_OBJECT -> {
                var msg: String? = null
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "message", "error" -> {
                            val candidate = reader.nextNullableString()
                            if (msg == null && !candidate.isNullOrBlank()) {
                                msg = candidate
                            }
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                msg ?: "Ollama reported an error."
            }
            else -> {
                reader.skipValue()
                null
            }
        }
    }

    private fun parseTagsResponse(rawJson: String, profile: ProviderProfile): List<ModelInfo> {
        if (rawJson.isBlank()) {
            throw ProviderError.MalformedResponse("Ollama /api/tags returned an empty response.")
        }
        val models = mutableListOf<ModelInfo>()
        val seenIds = mutableSetOf<String>()
        try {
            val buffer = Buffer().writeUtf8(rawJson)
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
                    throw ProviderError.MalformedResponse("Expected JSON object from Ollama /api/tags.")
                }
                var sawModelsArray = false
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "models" -> {
                            when (reader.peek()) {
                                JsonReader.Token.NULL -> {
                                    reader.nextNull<Unit>()
                                    sawModelsArray = true
                                }
                                JsonReader.Token.BEGIN_ARRAY -> {
                                    sawModelsArray = true
                                    reader.beginArray()
                                    while (reader.hasNext()) {
                                        if (models.size >= MAX_MODELS) {
                                            reader.skipValue()
                                            continue
                                        }
                                        val parsed = readTagModelEntry(reader, profile)
                                        if (parsed != null && seenIds.add(parsed.id)) {
                                            models.add(parsed)
                                        }
                                    }
                                    reader.endArray()
                                }
                                else -> throw ProviderError.MalformedResponse(
                                    "Ollama /api/tags 'models' field must be an array.",
                                )
                            }
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
                if (!sawModelsArray) {
                    throw ProviderError.MalformedResponse(
                        "Ollama /api/tags response did not include a 'models' field.",
                    )
                }
            }
        } catch (e: ProviderError) {
            throw e
        } catch (_: JsonDataException) {
            throw ProviderError.MalformedResponse("Malformed JSON data from Ollama /api/tags.")
        } catch (_: JsonEncodingException) {
            throw ProviderError.MalformedResponse("Malformed JSON syntax from Ollama /api/tags.")
        } catch (_: Exception) {
            throw ProviderError.MalformedResponse("Unable to parse Ollama /api/tags model list.")
        }
        return models
    }

    private fun readTagModelEntry(reader: JsonReader, profile: ProviderProfile): ModelInfo? {
        if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
            reader.skipValue()
            return null
        }
        var name: String? = null
        var modelField: String? = null
        var sizeBytes: Long? = null
        var format: String? = null
        var family: String? = null
        var parameterSize: String? = null
        var quantizationLevel: String? = null

        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "name" -> name = reader.nextNullableString()
                "model" -> modelField = reader.nextNullableString()
                "size" -> sizeBytes = reader.nextNullableLong()
                "details" -> {
                    if (reader.peek() == JsonReader.Token.BEGIN_OBJECT) {
                        reader.beginObject()
                        while (reader.hasNext()) {
                            when (reader.nextName()) {
                                "format" -> format = reader.nextNullableString()
                                "family" -> family = reader.nextNullableString()
                                "parameter_size" -> parameterSize = reader.nextNullableString()
                                "quantization_level" -> quantizationLevel = reader.nextNullableString()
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

        val exactId = name?.trim()?.takeIf { it.isNotEmpty() }
            ?: modelField?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null

        val metadataParts = buildList {
            parameterSize?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            quantizationLevel?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            family?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            format?.trim()?.takeIf { it.isNotEmpty() }?.let { add(it.uppercase(Locale.US)) }
            sizeBytes?.takeIf { it > 0L }?.let { add(formatModelSize(it)) }
        }
        val description = if (metadataParts.isNotEmpty()) {
            "Local Ollama model · ${metadataParts.joinToString(" · ")}"
        } else {
            "Installed local Ollama model"
        }

        return ModelInfo(
            id = exactId,
            providerProfileId = profile.id,
            providerType = ProviderType.OLLAMA,
            displayName = exactId,
            description = description,
            capabilities = capabilitiesForOllamaModel(exactId),
            isDevelopmentMock = false,
        )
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
        val extractedMessage = extractErrorMessageFromBody(bodySnippet)
        return mapOllamaErrorMessage(
            httpStatus = statusCode,
            rawErrorMessage = extractedMessage,
            modelId = modelId,
            retryAfterSeconds = retryAfter,
            redactor = redactor,
        )
    }

    private fun extractErrorMessageFromBody(rawBody: String): String? {
        if (rawBody.isBlank()) return null
        return try {
            val buffer = Buffer().writeUtf8(rawBody)
            var found: String? = null
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
                    return rawBody.trim().take(200)
                }
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "error" -> found = readErrorField(reader) ?: found
                        "message" -> {
                            val msg = reader.nextNullableString()
                            if (found == null && !msg.isNullOrBlank()) found = msg
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
            found ?: rawBody.trim().take(200)
        } catch (_: Exception) {
            rawBody.trim().take(200)
        }
    }

    private fun mapOllamaErrorMessage(
        httpStatus: Int,
        rawErrorMessage: String?,
        modelId: String,
        retryAfterSeconds: Int?,
        redactor: (String) -> String,
    ): ProviderError {
        val safeSnippet = rawErrorMessage
            ?.let(redactor)
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.take(200)
            ?.takeIf { it.isNotBlank() }

        val lower = safeSnippet?.lowercase(Locale.US).orEmpty()

        return when {
            httpStatus == 401 -> ProviderError.InvalidCredentials(
                "Ollama proxy rejected authentication (HTTP 401). Check your optional reverse-proxy Bearer token in Models & Providers.",
            )

            httpStatus == 403 -> ProviderError.InvalidCredentials(
                "Ollama server or proxy denied access (HTTP 403). Verify reverse-proxy permissions and allowed origins.",
            )

            httpStatus == 404 || (lower.contains("model") && (lower.contains("not found") || lower.contains("try pulling"))) -> {
                if (modelId.isNotBlank() && (lower.contains("model") || lower.contains("pull"))) {
                    ProviderError.UnsupportedModel(modelId)
                } else {
                    ProviderError.InvalidEndpointConfig(
                        "Ollama endpoint not found (HTTP 404). Verify the server base URL (e.g., http://127.0.0.1:11434 or http://10.0.2.2:11434).",
                    )
                }
            }

            httpStatus == 408 || lower.contains("timed out") -> ProviderError.Timeout(
                "Ollama server timed out (HTTP 408). Wait briefly and retry manually if needed.",
            )

            httpStatus == 429 -> ProviderError.RateLimited(retryAfterSeconds = retryAfterSeconds)

            httpStatus == 400 -> {
                ProviderError.InvalidEndpointConfig(
                    safeSnippet?.let { "Ollama rejected the request (HTTP 400): $it" }
                        ?: "Ollama rejected the request parameters (HTTP 400). Verify the selected model and prompt.",
                )
            }

            httpStatus in 500..599 -> {
                if (lower.contains("model") && (lower.contains("not found") || lower.contains("try pulling")) && modelId.isNotBlank()) {
                    ProviderError.UnsupportedModel(modelId)
                } else if (safeSnippet != null && httpStatus == 502 && lower.contains("memory")) {
                    ProviderError.ServerError(statusCode = 500)
                } else {
                    ProviderError.ServerError(statusCode = httpStatus)
                }
            }

            else -> ProviderError.InvalidEndpointConfig(
                safeSnippet?.let { "Ollama request failed (HTTP $httpStatus): $it" }
                    ?: "Ollama request failed with HTTP $httpStatus.",
            )
        }
    }

    private fun mapIoException(e: IOException, normalizedUrl: String): ProviderError {
        val message = e.message.orEmpty()
        if (e is UnknownServiceException || message.contains("CLEARTEXT", ignoreCase = true)) {
            return ProviderError.InvalidEndpointConfig(
                "Android blocked cleartext HTTP to $normalizedUrl because global cleartext traffic is disabled. " +
                    "Use an HTTPS reverse proxy (recommended), an mDNS .local hostname (e.g., http://myhost.local:11434), " +
                    "Android Emulator host alias (http://10.0.2.2:11434), or 'adb reverse tcp:11434 tcp:11434' with http://127.0.0.1:11434.",
            )
        }
        return ProviderError.OllamaUnavailable(normalizedUrl)
    }

    companion object {
        const val DEFAULT_BASE_URL = "http://127.0.0.1:11434"
        const val FALLBACK_MODEL_ID = "llama3.2"
        const val MAX_TAGS_RESPONSE_BYTES = 2L * 1024L * 1024L
        const val MAX_ERROR_BODY_BYTES = 16L * 1024L
        const val MAX_MODELS = 500

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /**
         * Conservative capability detection for local Ollama models.
         * `/api/tags` does not return capability flags, so vision is enabled only for
         * well-known multimodal Ollama model families (e.g. `llava`, `llama3.2-vision`,
         * `gemma3`, `qwen2.5vl`, `moondream`, `minicpm-v`), never for plain text models
         * like `llama3.2:latest`.
         */
        internal fun capabilitiesForOllamaModel(modelId: String): ModelCapabilities {
            val baseName = modelId.trim().lowercase(Locale.US).substringBefore(':')
            val isKnownVisionModel = baseName.startsWith("llava") ||
                baseName.startsWith("bakllava") ||
                baseName.startsWith("moondream") ||
                baseName.startsWith("minicpm-v") ||
                baseName.startsWith("llama3.2-vision") ||
                baseName.startsWith("qwen2.5vl") ||
                baseName.startsWith("qwen2.5-vl") ||
                baseName.startsWith("qwen2-vl") ||
                baseName.startsWith("qwen3-vl") ||
                baseName.startsWith("gemma3") ||
                baseName.startsWith("pixtral") ||
                baseName.startsWith("mistral-small3.1") ||
                baseName.startsWith("granite3.2-vision") ||
                baseName.endsWith("-vision")
            return ModelCapabilities(
                supportsStreaming = true,
                supportsVision = isKnownVisionModel,
                supportsToolCalling = false,
                supportsSystemPrompt = true,
                contextWindowTokens = null,
                supportsPdfInput = false,
                supportsAudioInput = false,
                supportsVideoInput = false,
            )
        }

        /**
         * Returns a non-network placeholder entry when no Ollama models have been cached
         * in Room yet so startup never hangs waiting for an unreachable local server.
         */
        fun fallbackModelsFor(profile: ProviderProfile): List<ModelInfo> {
            val configuredId = profile.defaultModelId.trim().ifBlank { FALLBACK_MODEL_ID }
            return listOf(
                ModelInfo(
                    id = configuredId,
                    providerProfileId = profile.id,
                    providerType = ProviderType.OLLAMA,
                    displayName = configuredId,
                    description = "Configured default Ollama model. Start your Ollama server and tap Refresh Models to load installed local models via GET /api/tags.",
                    capabilities = capabilitiesForOllamaModel(configuredId),
                    isDevelopmentMock = false,
                ),
            )
        }

        /**
         * Strips redundant trailing `/api`, `/api/chat`, `/api/tags`, or `/api/version` segments
         * without disturbing custom reverse-proxy path prefixes (e.g. `https://host/ollama`).
         */
        internal fun normalizeApiRoot(normalizedBaseUrl: String): String {
            var root = normalizedBaseUrl.trimEnd('/')
            val lower = root.lowercase(Locale.US)
            root = when {
                lower.endsWith("/api/chat") -> root.dropLast("/api/chat".length)
                lower.endsWith("/api/tags") -> root.dropLast("/api/tags".length)
                lower.endsWith("/api/version") -> root.dropLast("/api/version".length)
                lower.endsWith("/api") -> root.dropLast("/api".length)
                else -> root
            }
            return root.trimEnd('/')
        }

        internal fun buildChatUrl(normalizedBaseUrl: String): String =
            "${normalizeApiRoot(normalizedBaseUrl)}/api/chat"

        internal fun buildTagsUrl(normalizedBaseUrl: String): String =
            "${normalizeApiRoot(normalizedBaseUrl)}/api/tags"

        internal fun buildNativeChatRequestJson(
            modelId: String,
            messages: List<ChatMessage>,
            config: GenerationConfig,
            stream: Boolean = true,
        ): String {
            val resolved = messages.map { msg ->
                ResolvedMessagePayload(
                    message = msg,
                    userText = msg.content,
                    attachments = emptyList(),
                )
            }
            return buildResolvedNativeChatRequestJson(
                modelId = modelId,
                resolvedMessages = resolved,
                config = config,
                stream = stream,
            )
        }

        internal fun buildResolvedNativeChatRequestJson(
            modelId: String,
            resolvedMessages: List<ResolvedMessagePayload>,
            config: GenerationConfig,
            stream: Boolean = true,
        ): String {
            val buffer = Buffer()
            JsonWriter.of(buffer).use { writer ->
                writer.beginObject()
                writer.name("model").value(modelId)
                writer.name("stream").value(stream)

                writer.name("messages")
                writer.beginArray()

                if (!config.systemPrompt.isNullOrBlank()) {
                    writer.beginObject()
                    writer.name("role").value("system")
                    writer.name("content").value(config.systemPrompt.trim())
                    writer.endObject()
                }

                resolvedMessages
                    .filter {
                        it.message.status == MessageStatus.COMPLETED &&
                            (it.userText.isNotBlank() || it.attachments.isNotEmpty())
                    }
                    .forEach { resolved ->
                        val textSegments = mutableListOf<String>()
                        val base64Images = mutableListOf<String>()
                        if (resolved.userText.isNotBlank()) {
                            textSegments += resolved.userText
                        }
                        for (att in resolved.attachments) {
                            when (att) {
                                is ResolvedAttachmentPayload.TextBlock -> textSegments += att.formattedText
                                is ResolvedAttachmentPayload.HistoricalUnavailableMarker -> textSegments += att.markerText
                                is ResolvedAttachmentPayload.NativeImage -> base64Images += att.base64Data
                                is ResolvedAttachmentPayload.KeyframeImages -> {
                                    if (att.metadataText.isNotBlank()) {
                                        textSegments += att.metadataText
                                    }
                                    att.images.forEach { frame -> base64Images += frame.base64Data }
                                }
                                is ResolvedAttachmentPayload.NativePdf -> {
                                    if (!att.fallbackText.isNullOrBlank()) {
                                        textSegments += att.fallbackText
                                    } else {
                                        throw ProviderError.UnsupportedCapability("native PDF binary payloads on Ollama")
                                    }
                                }
                                is ResolvedAttachmentPayload.NativeAudio -> {
                                    throw ProviderError.UnsupportedCapability("native audio binary payloads on Ollama")
                                }
                                is ResolvedAttachmentPayload.NativeVideo -> {
                                    throw ProviderError.UnsupportedCapability("native video binary payloads on Ollama")
                                }
                            }
                        }

                        writer.beginObject()
                        writer.name("role").value(
                            when (resolved.message.role) {
                                MessageRole.SYSTEM -> "system"
                                MessageRole.USER -> "user"
                                MessageRole.ASSISTANT -> "assistant"
                            },
                        )
                        writer.name("content").value(textSegments.joinToString("\n\n"))
                        if (base64Images.isNotEmpty()) {
                            writer.name("images")
                            writer.beginArray()
                            for (img in base64Images) {
                                writer.value(img)
                            }
                            writer.endArray()
                        }
                        writer.endObject()
                    }

                writer.endArray()

                if (config.temperature != null || config.maxOutputTokens != null) {
                    writer.name("options")
                    writer.beginObject()
                    config.temperature?.let { writer.name("temperature").value(it.toDouble()) }
                    config.maxOutputTokens?.let { writer.name("num_predict").value(it) }
                    writer.endObject()
                }

                writer.endObject()
            }
            return buffer.readUtf8()
        }

        internal fun formatModelSize(sizeBytes: Long): String {
            val gib = 1024.0 * 1024.0 * 1024.0
            val mib = 1024.0 * 1024.0
            return when {
                sizeBytes >= gib -> String.format(Locale.US, "%.1f GB", sizeBytes / gib)
                sizeBytes >= mib -> String.format(Locale.US, "%.0f MB", sizeBytes / mib)
                else -> "${sizeBytes} B"
            }
        }
    }
}

private fun JsonReader.nextNullableString(): String? {
    return if (peek() == JsonReader.Token.NULL) {
        nextNull<Unit>()
        null
    } else if (peek() == JsonReader.Token.STRING) {
        nextString()
    } else {
        skipValue()
        null
    }
}

private fun JsonReader.nextNullableBoolean(): Boolean? {
    return if (peek() == JsonReader.Token.NULL) {
        nextNull<Unit>()
        null
    } else if (peek() == JsonReader.Token.BOOLEAN) {
        nextBoolean()
    } else {
        skipValue()
        null
    }
}

private fun JsonReader.nextNullableInt(): Int? {
    return when (peek()) {
        JsonReader.Token.NULL -> {
            nextNull<Unit>()
            null
        }
        JsonReader.Token.NUMBER -> {
            val d = nextDouble()
            if (d.isFinite()) d.toInt() else null
        }
        else -> {
            skipValue()
            null
        }
    }
}

private fun JsonReader.nextNullableLong(): Long? {
    return when (peek()) {
        JsonReader.Token.NULL -> {
            nextNull<Unit>()
            null
        }
        JsonReader.Token.NUMBER -> {
            val d = nextDouble()
            if (d.isFinite()) d.toLong() else null
        }
        else -> {
            skipValue()
            null
        }
    }
}
