package com.onlinesimpletools.trayi.ai.providers.gemini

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
 * Native Google Gemini REST API provider adapter.
 *
 * Official Gemini API documentation references:
 * - Overview & REST quickstart: https://ai.google.dev/gemini-api/docs
 * - REST API Reference (models.list, generateContent, streamGenerateContent): https://ai.google.dev/api
 *
 * Protocol & security guarantees:
 * - Default HTTPS base URL: `https://generativelanguage.googleapis.com/v1beta`.
 * - Authentication uses the documented `x-goog-api-key` HTTP header exclusively (never `?key=`
 *   query parameters) so credentials are never embedded in URLs, redirect targets, or diagnostics.
 * - Streaming uses `POST {baseUrl}/models/{model}:streamGenerateContent?alt=sse` with automatic
 *   fallback to non-streaming `application/json` `GenerateContentResponse` payloads.
 * - Model discovery & connection verification use `GET {baseUrl}/models`.
 * - Enforces `EndpointValidator` HTTPS/non-private host checks, protected header rules, manual
 *   same-host HTTPS redirect validation, bounded payload/stream limits, prompt `Call.cancel()`
 *   propagation, and secret-safe error normalization.
 */
class GeminiProvider(
    private val credentialVault: CredentialVault,
    private val httpClient: OkHttpClient = createDefaultHttpClient(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ChatProvider {

    override val providerType: ProviderType = ProviderType.GEMINI
    override val displayName: String = ProviderType.GEMINI.displayName
    override val isDevelopmentMock: Boolean = false

    override suspend fun discoverModels(profile: ProviderProfile): Result<List<ModelInfo>> =
        withContext(ioDispatcher) {
            val urlCheck = EndpointValidator.validateEndpointUrl(profile.baseUrl, profile.providerType)
            if (!urlCheck.isValid || urlCheck.normalizedUrl == null) {
                return@withContext Result.success(defaultModelsFor(profile))
            }

            val headerCheck = EndpointValidator.validateCustomHeaders(profile.customHeaders)
            if (!headerCheck.isValid) {
                return@withContext Result.success(defaultModelsFor(profile))
            }

            // Without a stored credential, return curated Gemini defaults without making unauthenticated calls.
            val credAlias = profile.credentialRef?.keyAlias
            if (credAlias.isNullOrBlank() || !credentialVault.hasKey(credAlias)) {
                return@withContext Result.success(defaultModelsFor(profile))
            }

            val activeCallRef = AtomicReference<Call?>(null)
            val completionHandle = currentCoroutineContext().job.invokeOnCompletion {
                activeCallRef.get()?.cancel()
            }

            var response: Response? = null
            try {
                val modelsUrl = buildModelsListUrl(urlCheck.normalizedUrl)
                val (request, secretRedactor) = buildAuthorizedRequest(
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

                if (!response.isSuccessful) {
                    return@withContext Result.failure(
                        mapHttpError(response, profile.defaultModelId, secretRedactor),
                    )
                }

                val rawBody = readBoundedUtf8(response.body?.source(), EndpointValidator.MAX_RESPONSE_BODY_BYTES)
                val parsedModels = parseModelsList(rawBody, profile)
                if (parsedModels.isEmpty()) {
                    Result.success(defaultModelsFor(profile))
                } else {
                    Result.success(mergeWithConfiguredDefault(parsedModels, profile))
                }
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
                response?.close()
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
                urlCheck.errorMessage ?: "Invalid Google Gemini base URL.",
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
            providerType = ProviderType.GEMINI,
            model = model,
        )

        val payloadJson = buildResolvedGenerateContentRequestJson(resolvedMessages, config)
        val payloadBytes = payloadJson.toByteArray(Charsets.UTF_8)
        OpenAiStyleTransportSupport.enforcePayloadSizeLimit(
            payloadBytes = payloadBytes,
            hasBinaryPayloads = resolvedMessages.any { it.hasBinaryPayloads },
        )

        val targetUrl = buildStreamGenerateContentUrl(urlCheck.normalizedUrl, normalizedModelId)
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
                ?: throw ProviderError.MalformedResponse("Gemini returned an empty response body.")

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
        } catch (_: SocketTimeoutException) {
            throw ProviderError.Timeout()
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            throw ProviderError.NetworkFailure(
                "Connection to Google Gemini failed or was interrupted before completion.",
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
                    detail = urlCheck.errorMessage ?: "Enter a valid HTTPS Gemini API base URL.",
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
                val modelsUrl = buildModelsListUrl(urlCheck.normalizedUrl)
                val (request, secretRedactor) = buildAuthorizedRequest(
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

                if (response.isSuccessful) {
                    val bodyText = readBoundedUtf8(response.body?.source(), EndpointValidator.MAX_RESPONSE_BODY_BYTES)
                    val discovered = parseModelsList(bodyText, profile)
                    val detail = if (discovered.isNotEmpty()) {
                        "Verified Gemini API access ($latencyMs ms). Discovered ${discovered.size} generateContent model(s)."
                    } else {
                        "Verified Gemini API access ($latencyMs ms)."
                    }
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
                    detail = "Google Gemini did not respond before the timeout elapsed.",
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
     * Builds an authenticated Gemini HTTP request using the official `x-goog-api-key` header.
     * Never places the credential in the URL query string.
     * Returns a lightweight redactor function that sanitizes both known secret patterns and
     * any exact echo of the active request key without retaining raw secret characters.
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
                    val trimmedChars = String(lookup.secretChars).trim()
                    if (trimmedChars.isEmpty()) {
                        throw ProviderError.MissingCredentials(profile.displayName)
                    }
                    exactKeyLength = trimmedChars.length
                    if (trimmedChars.length >= 6) {
                        keyFingerprintPrefix = trimmedChars.take(4)
                        keyFingerprintSuffix = trimmedChars.takeLast(4)
                    }
                    // Official Gemini REST authentication header (avoids ?key= in URLs)
                    builder.header(GEMINI_API_KEY_HEADER, trimmedChars)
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
            // Defense-in-depth: also redact non-standard or test API keys if echoed verbatim in server text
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
     * Parses Gemini's `streamGenerateContent?alt=sse` Server-Sent Events stream.
     *
     * Handles arbitrary chunk boundaries, multi-line `data:` event blocks terminated by blank
     * lines (W3C SSE spec), comment/metadata lines, non-duplicating incremental text deltas,
     * safety blocks, usage metadata, and interrupted-stream detection.
     */
    private suspend fun parseSseStream(
        source: BufferedSource,
        emitChunk: suspend (ChatChunk) -> Unit,
    ) {
        var totalBytesRead = 0L
        var emittedAnyText = false
        var lastFinishReason: String? = null
        var lastUsage: TokenUsage? = null
        var promptBlockReason: String? = null
        val eventDataBuffer = StringBuilder()

        suspend fun flushEvent() {
            if (eventDataBuffer.isEmpty()) return
            val payload = eventDataBuffer.toString().trim()
            eventDataBuffer.setLength(0)
            if (payload.isEmpty() || payload == "[DONE]") return

            val parsed = parseGenerateContentFrame(payload)
            if (parsed.promptBlockReason != null) {
                promptBlockReason = parsed.promptBlockReason
            }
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
                // Blank line dispatches accumulated SSE event
                flushEvent()
                continue
            }

            if (rawLine.startsWith(":")) {
                // SSE keep-alive comment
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
            // Ignore non-data SSE fields such as event:, id:, retry:
        }

        // Flush any trailing event that reached EOF without a final blank line
        flushEvent()

        if (!emittedAnyText && promptBlockReason != null) {
            throw ProviderError.MalformedResponse(
                "Gemini blocked this prompt (reason: $promptBlockReason).",
            )
        }

        if (lastFinishReason == null) {
            if (emittedAnyText) {
                throw ProviderError.NetworkFailure(
                    "Gemini stream ended unexpectedly before completion. Partial output was kept as incomplete.",
                )
            } else {
                throw ProviderError.MalformedResponse(
                    "Gemini stream closed before returning a valid response.",
                )
            }
        }

        if (!emittedAnyText) {
            val detail = when (lastFinishReason.uppercase()) {
                "SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII" ->
                    "Gemini did not return text because the response stopped with reason: $lastFinishReason."
                else ->
                    "Gemini returned an empty streaming response."
            }
            throw ProviderError.MalformedResponse(detail)
        }

        emitChunk(
            ChatChunk(
                deltaText = "",
                isFinal = true,
                finishReason = lastFinishReason,
                usage = lastUsage,
            ),
        )
    }

    private suspend fun parseNonStreamingJson(
        source: BufferedSource,
        emitChunk: suspend (ChatChunk) -> Unit,
    ) {
        val rawBody = readBoundedUtf8(source, EndpointValidator.MAX_RESPONSE_BODY_BYTES).trim()
        if (rawBody.isBlank()) {
            throw ProviderError.MalformedResponse("Gemini returned an empty response.")
        }

        val frames = if (rawBody.startsWith("[")) {
            parseGenerateContentArray(rawBody)
        } else {
            listOf(parseGenerateContentFrame(rawBody))
        }

        val combinedText = StringBuilder()
        var lastFinishReason: String? = null
        var lastUsage: TokenUsage? = null
        var blockReason: String? = null
        for (frame in frames) {
            if (frame.textDelta.isNotEmpty()) combinedText.append(frame.textDelta)
            if (frame.finishReason != null) lastFinishReason = frame.finishReason
            if (frame.usage != null) lastUsage = frame.usage
            if (frame.promptBlockReason != null) blockReason = frame.promptBlockReason
        }

        val finalText = combinedText.toString()
        if (finalText.isBlank()) {
            val reason = blockReason ?: lastFinishReason
            val detail = if (!reason.isNullOrBlank()) {
                "Gemini returned no text (reason: $reason)."
            } else {
                "Gemini response did not include assistant text."
            }
            throw ProviderError.MalformedResponse(detail)
        }
        emitChunk(
            ChatChunk(
                deltaText = finalText,
                isFinal = true,
                finishReason = lastFinishReason ?: "STOP",
                usage = lastUsage,
            ),
        )
    }

    private fun parseGenerateContentArray(jsonArray: String): List<ParsedGeminiFrame> {
        val results = mutableListOf<ParsedGeminiFrame>()
        try {
            val buffer = Buffer().writeUtf8(jsonArray)
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_ARRAY) {
                    throw ProviderError.MalformedResponse("Expected JSON array in Gemini response.")
                }
                reader.beginArray()
                while (reader.hasNext()) {
                    if (reader.peek() == JsonReader.Token.BEGIN_OBJECT) {
                        results.add(readGenerateContentObject(reader))
                    } else {
                        reader.skipValue()
                    }
                }
                reader.endArray()
            }
        } catch (e: ProviderError) {
            throw e
        } catch (_: JsonDataException) {
            throw ProviderError.MalformedResponse("Malformed JSON array received from Gemini.")
        } catch (_: JsonEncodingException) {
            throw ProviderError.MalformedResponse("Malformed JSON syntax received from Gemini.")
        } catch (_: Exception) {
            throw ProviderError.MalformedResponse("Unable to parse Gemini response payload.")
        }
        return results
    }

    private data class ParsedGeminiFrame(
        val textDelta: String = "",
        val finishReason: String? = null,
        val usage: TokenUsage? = null,
        val promptBlockReason: String? = null,
        val inlineError: GeminiErrorEnvelope? = null,
    )

    private fun parseGenerateContentFrame(json: String): ParsedGeminiFrame {
        return try {
            val buffer = Buffer().writeUtf8(json)
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
                    throw ProviderError.MalformedResponse("Expected JSON object in Gemini response.")
                }
                readGenerateContentObject(reader)
            }
        } catch (e: ProviderError) {
            throw e
        } catch (_: JsonDataException) {
            throw ProviderError.MalformedResponse("Malformed JSON event received from Gemini.")
        } catch (_: JsonEncodingException) {
            throw ProviderError.MalformedResponse("Malformed JSON syntax received from Gemini.")
        } catch (_: Exception) {
            throw ProviderError.MalformedResponse("Unable to parse Gemini response payload.")
        }
    }

    private fun readGenerateContentObject(reader: JsonReader): ParsedGeminiFrame {
        var textDelta = ""
        var finishReason: String? = null
        var usage: TokenUsage? = null
        var promptBlockReason: String? = null
        var inlineError: GeminiErrorEnvelope? = null

        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "candidates" -> {
                    if (reader.peek() == JsonReader.Token.BEGIN_ARRAY) {
                        reader.beginArray()
                        var parsedFirstCandidate = false
                        while (reader.hasNext()) {
                            if (!parsedFirstCandidate && reader.peek() == JsonReader.Token.BEGIN_OBJECT) {
                                parsedFirstCandidate = true
                                val candidate = readCandidateObject(reader)
                                if (candidate.text.isNotEmpty()) {
                                    textDelta += candidate.text
                                }
                                if (candidate.finishReason != null) {
                                    finishReason = candidate.finishReason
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
                "usageMetadata" -> {
                    usage = readUsageMetadataObject(reader)
                }
                "promptFeedback" -> {
                    promptBlockReason = readPromptBlockReason(reader)
                }
                "error" -> {
                    inlineError = readErrorObject(reader)
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()

        if (inlineError != null) {
            throw mapGeminiErrorEnvelope(
                httpStatus = inlineError.code ?: 500,
                envelope = inlineError,
                modelId = "",
                retryAfterSeconds = null,
                redactor = EndpointValidator::redactSecretsInText,
            )
        }

        return ParsedGeminiFrame(
            textDelta = textDelta,
            finishReason = finishReason,
            usage = usage,
            promptBlockReason = promptBlockReason,
            inlineError = null,
        )
    }

    private data class CandidateReadResult(
        val text: String,
        val finishReason: String?,
    )

    private fun readCandidateObject(reader: JsonReader): CandidateReadResult {
        val sb = StringBuilder()
        var finishReason: String? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "content" -> {
                    if (reader.peek() == JsonReader.Token.BEGIN_OBJECT) {
                        reader.beginObject()
                        while (reader.hasNext()) {
                            when (reader.nextName()) {
                                "parts" -> {
                                    if (reader.peek() == JsonReader.Token.BEGIN_ARRAY) {
                                        reader.beginArray()
                                        while (reader.hasNext()) {
                                            if (reader.peek() == JsonReader.Token.BEGIN_OBJECT) {
                                                val partText = readPartTextIfVisible(reader)
                                                if (partText.isNotEmpty()) sb.append(partText)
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
                    } else {
                        reader.skipValue()
                    }
                }
                "finishReason" -> {
                    if (reader.peek() == JsonReader.Token.STRING) {
                        finishReason = reader.nextString()
                    } else {
                        reader.skipValue()
                    }
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return CandidateReadResult(text = sb.toString(), finishReason = finishReason)
    }

    /**
     * Reads a Gemini `Part` object and returns its `text` unless the part is explicitly marked
     * as an internal reasoning thought (`"thought": true`).
     */
    private fun readPartTextIfVisible(reader: JsonReader): String {
        var text = ""
        var isThought = false
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "text" -> if (reader.peek() == JsonReader.Token.STRING) text = reader.nextString() else reader.skipValue()
                "thought" -> if (reader.peek() == JsonReader.Token.BOOLEAN) isThought = reader.nextBoolean() else reader.skipValue()
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return if (isThought) "" else text
    }

    private fun readUsageMetadataObject(reader: JsonReader): TokenUsage? {
        if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
            reader.skipValue()
            return null
        }
        var prompt: Int? = null
        var candidates: Int? = null
        var total: Int? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "promptTokenCount" -> if (reader.peek() == JsonReader.Token.NUMBER) prompt = reader.nextInt() else reader.skipValue()
                "candidatesTokenCount" -> if (reader.peek() == JsonReader.Token.NUMBER) candidates = reader.nextInt() else reader.skipValue()
                "totalTokenCount" -> if (reader.peek() == JsonReader.Token.NUMBER) total = reader.nextInt() else reader.skipValue()
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        if (prompt == null && candidates == null && total == null) return null
        return TokenUsage(
            promptTokens = prompt,
            completionTokens = candidates,
            totalTokens = total,
            isEstimated = false,
        )
    }

    private fun readPromptBlockReason(reader: JsonReader): String? {
        if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
            reader.skipValue()
            return null
        }
        var blockReason: String? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "blockReason" -> if (reader.peek() == JsonReader.Token.STRING) blockReason = reader.nextString() else reader.skipValue()
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return blockReason
    }

    private data class GeminiErrorEnvelope(
        val code: Int? = null,
        val status: String? = null,
        val message: String? = null,
        val detailReasons: List<String> = emptyList(),
    )

    private fun readErrorObject(reader: JsonReader): GeminiErrorEnvelope {
        if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
            val fallbackMsg = if (reader.peek() == JsonReader.Token.STRING) reader.nextString() else {
                reader.skipValue()
                null
            }
            return GeminiErrorEnvelope(message = fallbackMsg)
        }
        var code: Int? = null
        var status: String? = null
        var message: String? = null
        val reasons = mutableListOf<String>()

        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "code" -> if (reader.peek() == JsonReader.Token.NUMBER) code = reader.nextInt() else reader.skipValue()
                "status" -> if (reader.peek() == JsonReader.Token.STRING) status = reader.nextString() else reader.skipValue()
                "message" -> if (reader.peek() == JsonReader.Token.STRING) message = reader.nextString() else reader.skipValue()
                "details" -> {
                    if (reader.peek() == JsonReader.Token.BEGIN_ARRAY) {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            if (reader.peek() == JsonReader.Token.BEGIN_OBJECT) {
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    when (reader.nextName()) {
                                        "reason" -> if (reader.peek() == JsonReader.Token.STRING) reasons.add(reader.nextString()) else reader.skipValue()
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
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return GeminiErrorEnvelope(
            code = code,
            status = status,
            message = message,
            detailReasons = reasons,
        )
    }

    private fun parseErrorEnvelope(rawBody: String): GeminiErrorEnvelope {
        if (rawBody.isBlank()) return GeminiErrorEnvelope()
        return try {
            val buffer = Buffer().writeUtf8(rawBody)
            var envelope = GeminiErrorEnvelope()
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) return GeminiErrorEnvelope()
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
            GeminiErrorEnvelope()
        }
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
        return mapGeminiErrorEnvelope(statusCode, envelope, modelId, retryAfter, redactor)
    }

    private fun mapGeminiErrorEnvelope(
        httpStatus: Int,
        envelope: GeminiErrorEnvelope,
        modelId: String,
        retryAfterSeconds: Int?,
        redactor: (String) -> String,
    ): ProviderError {
        val grpcStatus = envelope.status?.uppercase().orEmpty()
        val upperReasons = envelope.detailReasons.map { it.uppercase() }
        val lowerMessage = envelope.message.orEmpty().lowercase()
        val safeSnippet = envelope.message
            ?.let(redactor)
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.take(220)
            ?.takeIf { it.isNotBlank() }

        // 1. Check structured Google API error reasons & canonical statuses first
        if (upperReasons.any { it == "API_KEY_INVALID" || it == "API_KEY_EXPIRED" || it == "API_KEY_SERVICE_BLOCKED" } ||
            grpcStatus == "UNAUTHENTICATED" ||
            httpStatus == 401
        ) {
            return ProviderError.InvalidCredentials(
                "Gemini rejected your API key (HTTP $httpStatus). Verify your key in Google AI Studio and ensure the Generative Language API is enabled.",
            )
        }

        if (upperReasons.any { it.contains("BILLING") || it.contains("QUOTA_EXCEEDED") } ||
            httpStatus == 402
        ) {
            return ProviderError.InsufficientCredits(
                "Your Google Gemini API quota or billing limit has been exhausted (HTTP $httpStatus). Check your Google AI Studio or Cloud billing plan.",
            )
        }

        if (grpcStatus == "PERMISSION_DENIED" || httpStatus == 403) {
            return if (lowerMessage.contains("billing") || lowerMessage.contains("quota")) {
                ProviderError.InsufficientCredits(
                    "Google Gemini rejected this request due to billing or quota restrictions (HTTP 403).",
                )
            } else {
                ProviderError.InvalidCredentials(
                    "Access denied by Google Gemini (HTTP 403). Verify API key restrictions, region availability, and model permissions.",
                )
            }
        }

        if (grpcStatus == "RESOURCE_EXHAUSTED" || httpStatus == 429) {
            val isHardQuotaOrBilling = lowerMessage.contains("billing") ||
                lowerMessage.contains("plan and billing") ||
                lowerMessage.contains("daily quota") ||
                lowerMessage.contains("free tier") ||
                lowerMessage.contains("exceeded your current quota")
            return if (isHardQuotaOrBilling) {
                ProviderError.InsufficientCredits(
                    "Google Gemini API quota exhausted (HTTP 429). Check your Google AI Studio usage and billing plan.",
                )
            } else {
                ProviderError.RateLimited(retryAfterSeconds = retryAfterSeconds)
            }
        }

        if (grpcStatus == "NOT_FOUND" || httpStatus == 404) {
            return if (modelId.isNotBlank() && (lowerMessage.contains("model") || lowerMessage.contains("not found"))) {
                ProviderError.UnsupportedModel(modelId)
            } else {
                ProviderError.InvalidEndpointConfig(
                    "Gemini endpoint or model not found (HTTP 404). Verify the base URL (usually https://generativelanguage.googleapis.com/v1beta) and model ID.",
                )
            }
        }

        if (grpcStatus == "INVALID_ARGUMENT" || httpStatus == 400) {
            return when {
                lowerMessage.contains("api key") -> ProviderError.InvalidCredentials(
                    "Gemini reported an invalid API key (HTTP 400). Re-enter a valid key from Google AI Studio.",
                )
                modelId.isNotBlank() && lowerMessage.contains("model") -> ProviderError.UnsupportedModel(modelId)
                else -> ProviderError.InvalidEndpointConfig(
                    safeSnippet?.let { "Gemini rejected the request payload (HTTP 400): $it" }
                        ?: "Gemini rejected the request payload (HTTP 400). Verify your model ID and request settings.",
                )
            }
        }

        if (grpcStatus == "DEADLINE_EXCEEDED" || httpStatus == 504) {
            return ProviderError.Timeout("Google Gemini timed out while generating a response (HTTP $httpStatus).")
        }

        if (httpStatus in 500..599 || grpcStatus == "INTERNAL" || grpcStatus == "UNAVAILABLE") {
            return ProviderError.ServerError(statusCode = httpStatus)
        }

        return ProviderError.InvalidEndpointConfig(
            safeSnippet?.let { "Google Gemini rejected the request (HTTP $httpStatus): $it" }
                ?: "Google Gemini rejected the request (HTTP $httpStatus).",
        )
    }

    private fun parseModelsList(rawBody: String, profile: ProviderProfile): List<ModelInfo> {
        if (rawBody.isBlank()) return emptyList()
        val discovered = mutableListOf<ModelInfo>()
        try {
            val buffer = Buffer().writeUtf8(rawBody)
            JsonReader.of(buffer).use { reader ->
                if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) return emptyList()
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "models" -> {
                            if (reader.peek() == JsonReader.Token.BEGIN_ARRAY) {
                                reader.beginArray()
                                while (reader.hasNext()) {
                                    if (reader.peek() == JsonReader.Token.BEGIN_OBJECT) {
                                        readModelResource(reader, profile)?.let { discovered.add(it) }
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
        } catch (_: Exception) {
            return emptyList()
        }
        return discovered.sortedBy { it.displayName.lowercase() }
    }

    private fun readModelResource(reader: JsonReader, profile: ProviderProfile): ModelInfo? {
        var name: String? = null
        var displayName: String? = null
        var description = ""
        var inputTokenLimit: Int? = null
        val methods = mutableSetOf<String>()

        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "name" -> if (reader.peek() == JsonReader.Token.STRING) name = reader.nextString() else reader.skipValue()
                "displayName" -> if (reader.peek() == JsonReader.Token.STRING) displayName = reader.nextString() else reader.skipValue()
                "description" -> if (reader.peek() == JsonReader.Token.STRING) description = reader.nextString() else reader.skipValue()
                "inputTokenLimit" -> if (reader.peek() == JsonReader.Token.NUMBER) inputTokenLimit = reader.nextInt() else reader.skipValue()
                "supportedGenerationMethods" -> {
                    if (reader.peek() == JsonReader.Token.BEGIN_ARRAY) {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            if (reader.peek() == JsonReader.Token.STRING) {
                                methods.add(reader.nextString())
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

        val rawName = name?.trim().orEmpty()
        if (rawName.isEmpty()) return null
        // Keep only chat/content-generation models (exclude embedding-only or vision-only legacy models)
        if (methods.isNotEmpty() && "generateContent" !in methods) return null

        val cleanId = rawName.removePrefix("models/").trim()
        if (cleanId.isEmpty() || !cleanId.startsWith("gemini", ignoreCase = true)) return null

        return ModelInfo(
            id = cleanId,
            providerProfileId = profile.id,
            providerType = ProviderType.GEMINI,
            displayName = displayName?.takeIf { it.isNotBlank() } ?: cleanId,
            description = description.take(240),
            capabilities = capabilitiesForGeminiModel(cleanId, inputTokenLimit),
            isDevelopmentMock = false,
        )
    }

    private fun mergeWithConfiguredDefault(
        discovered: List<ModelInfo>,
        profile: ProviderProfile,
    ): List<ModelInfo> {
        val configuredId = profile.defaultModelId.trim().removePrefix("models/")
        if (configuredId.isBlank() || discovered.any { it.id == configuredId }) {
            return discovered
        }
        val configured = ModelInfo(
            id = configuredId,
            providerProfileId = profile.id,
            providerType = ProviderType.GEMINI,
            displayName = configuredId,
            description = "Configured default model on ${profile.displayName}.",
            capabilities = capabilitiesForGeminiModel(configuredId, null),
            isDevelopmentMock = false,
        )
        return listOf(configured) + discovered
    }

    /**
     * Builds the native Gemini `GenerateContentRequest` JSON payload:
     * - Top-level `systemInstruction` (combining `config.systemPrompt` and any `MessageRole.SYSTEM` entries)
     * - `contents` array with native `"user"` and `"model"` roles and multimodal `parts`
     *   (`text` and `inlineData` for images, PDF, audio, and video)
     * - Optional `generationConfig` (`temperature`, `maxOutputTokens`) only when explicitly set
     */
    internal fun buildGenerateContentRequestJson(
        messages: List<ChatMessage>,
        config: GenerationConfig,
    ): String {
        val resolved = messages.map { msg ->
            ResolvedMessagePayload(
                message = msg,
                userText = msg.content,
                attachments = emptyList(),
            )
        }
        return buildResolvedGenerateContentRequestJson(resolved, config)
    }

    internal fun buildResolvedGenerateContentRequestJson(
        resolvedMessages: List<ResolvedMessagePayload>,
        config: GenerationConfig,
    ): String {
        val systemTexts = mutableListOf<String>()
        config.systemPrompt?.trim()?.takeIf { it.isNotEmpty() }?.let { systemTexts.add(it) }
        resolvedMessages
            .filter {
                it.message.role == MessageRole.SYSTEM &&
                    it.message.status == MessageStatus.COMPLETED &&
                    it.userText.isNotBlank()
            }
            .forEach { systemTexts.add(it.userText.trim()) }

        val conversationTurns = resolvedMessages.filter {
            it.message.role != MessageRole.SYSTEM &&
                it.message.status == MessageStatus.COMPLETED &&
                (it.userText.isNotBlank() || it.attachments.isNotEmpty())
        }
        if (conversationTurns.isEmpty()) {
            throw ProviderError.InvalidEndpointConfig("Cannot send an empty conversation to Google Gemini.")
        }

        val buffer = Buffer()
        JsonWriter.of(buffer).use { writer ->
            writer.beginObject()

            if (systemTexts.isNotEmpty()) {
                writer.name("systemInstruction")
                writer.beginObject()
                writer.name("parts")
                writer.beginArray()
                writer.beginObject()
                writer.name("text").value(systemTexts.joinToString("\n\n"))
                writer.endObject()
                writer.endArray()
                writer.endObject()
            }

            writer.name("contents")
            writer.beginArray()
            for (resolved in conversationTurns) {
                writer.beginObject()
                writer.name("role").value(
                    when (resolved.message.role) {
                        MessageRole.USER -> "user"
                        MessageRole.ASSISTANT -> "model"
                        MessageRole.SYSTEM -> "user"
                    },
                )
                writer.name("parts")
                writer.beginArray()
                if (resolved.userText.isNotBlank()) {
                    writer.beginObject()
                    writer.name("text").value(resolved.userText)
                    writer.endObject()
                }
                for (att in resolved.attachments) {
                    when (att) {
                        is ResolvedAttachmentPayload.TextBlock -> {
                            writer.beginObject()
                            writer.name("text").value(att.formattedText)
                            writer.endObject()
                        }
                        is ResolvedAttachmentPayload.HistoricalUnavailableMarker -> {
                            writer.beginObject()
                            writer.name("text").value(att.markerText)
                            writer.endObject()
                        }
                        is ResolvedAttachmentPayload.NativeImage -> {
                            writeGeminiInlineData(writer, att.mimeType, att.base64Data)
                        }
                        is ResolvedAttachmentPayload.NativePdf -> {
                            writeGeminiInlineData(writer, "application/pdf", att.base64Data)
                        }
                        is ResolvedAttachmentPayload.NativeAudio -> {
                            writeGeminiInlineData(writer, att.mimeType, att.base64Data)
                        }
                        is ResolvedAttachmentPayload.NativeVideo -> {
                            writeGeminiInlineData(writer, att.mimeType, att.base64Data)
                        }
                        is ResolvedAttachmentPayload.KeyframeImages -> {
                            if (att.metadataText.isNotBlank()) {
                                writer.beginObject()
                                writer.name("text").value(att.metadataText)
                                writer.endObject()
                            }
                            for (frame in att.images) {
                                writeGeminiInlineData(writer, frame.mimeType, frame.base64Data)
                            }
                        }
                    }
                }
                writer.endArray()
                writer.endObject()
            }
            writer.endArray()

            if (config.temperature != null || config.maxOutputTokens != null) {
                writer.name("generationConfig")
                writer.beginObject()
                config.temperature?.let { writer.name("temperature").value(it.toDouble()) }
                config.maxOutputTokens?.let { writer.name("maxOutputTokens").value(it) }
                writer.endObject()
            }

            writer.endObject()
        }
        return buffer.readUtf8()
    }

    private fun writeGeminiInlineData(
        writer: JsonWriter,
        mimeType: String,
        base64Data: String,
    ) {
        writer.beginObject()
        writer.name("inlineData")
        writer.beginObject()
        writer.name("mimeType").value(mimeType)
        writer.name("data").value(base64Data)
        writer.endObject()
        writer.endObject()
    }

    private fun validateSupportedMessageParts(messages: List<ChatMessage>) {
        val hasUnsupportedAttachment = messages.any { msg ->
            msg.status == MessageStatus.COMPLETED &&
                msg.parts.any { it is MessagePart.AttachmentRef }
        }
        if (hasUnsupportedAttachment) {
            throw ProviderError.UnsupportedCapability("image or file attachments in Milestone 4A")
        }
    }

    internal fun normalizeAndValidateModelId(rawModelId: String): String {
        val normalized = rawModelId.trim().removePrefix("models/")
        if (normalized.isEmpty() || !MODEL_ID_REGEX.matches(normalized) || normalized.contains("..")) {
            throw ProviderError.UnsupportedModel(rawModelId.ifBlank { "(empty)" })
        }
        return normalized
    }

    internal fun buildStreamGenerateContentUrl(normalizedBaseUrl: String, modelId: String): String {
        val cleanBase = normalizedBaseUrl.trimEnd('/')
        return "$cleanBase/models/$modelId:streamGenerateContent?alt=sse"
    }

    internal fun buildGenerateContentUrl(normalizedBaseUrl: String, modelId: String): String {
        val cleanBase = normalizedBaseUrl.trimEnd('/')
        return "$cleanBase/models/$modelId:generateContent"
    }

    internal fun buildModelsListUrl(normalizedBaseUrl: String): String {
        val cleanBase = normalizedBaseUrl.trimEnd('/')
        return if (cleanBase.endsWith("/models", ignoreCase = true)) {
            "$cleanBase?pageSize=100"
        } else {
            "$cleanBase/models?pageSize=100"
        }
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
        const val GEMINI_API_KEY_HEADER = "x-goog-api-key"
        const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
        const val DEFAULT_MODEL_ID = "gemini-2.5-flash"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val MODEL_ID_REGEX = Regex("^[A-Za-z0-9._\\-]{1,128}$")
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private const val MAX_REDIRECT_HOPS = 3
        private const val MAX_ERROR_BODY_BYTES = 16 * 1024

        fun createDefaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(180, TimeUnit.SECONDS)
            // Disable automatic redirects so x-goog-api-key can NEVER leak across hosts
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        internal fun capabilitiesForGeminiModel(
            modelId: String,
            inputTokenLimit: Int?,
        ): ModelCapabilities {
            val lower = modelId.trim().removePrefix("models/").lowercase()
            val isMultimodalGemini = lower.startsWith("gemini-1.5") ||
                lower.startsWith("gemini-2") ||
                lower.startsWith("gemini-3") ||
                lower.startsWith("gemini-exp")
            return ModelCapabilities(
                supportsStreaming = true,
                supportsVision = isMultimodalGemini,
                supportsToolCalling = false,
                supportsSystemPrompt = true,
                contextWindowTokens = inputTokenLimit,
                supportsPdfInput = isMultimodalGemini,
                supportsAudioInput = isMultimodalGemini,
                supportsVideoInput = isMultimodalGemini,
            )
        }

        fun defaultModelsFor(profile: ProviderProfile): List<ModelInfo> {
            val curated = listOf(
                ModelInfo(
                    id = "gemini-2.5-flash",
                    providerProfileId = profile.id,
                    providerType = ProviderType.GEMINI,
                    displayName = "Gemini 2.5 Flash",
                    description = "Fast, balanced native Gemini model for everyday reasoning, vision, documents, and media.",
                    capabilities = capabilitiesForGeminiModel("gemini-2.5-flash", 1_048_576),
                    isDevelopmentMock = false,
                ),
                ModelInfo(
                    id = "gemini-2.5-pro",
                    providerProfileId = profile.id,
                    providerType = ProviderType.GEMINI,
                    displayName = "Gemini 2.5 Pro",
                    description = "High-capability native Gemini model for complex analysis, multimodal reasoning, and coding.",
                    capabilities = capabilitiesForGeminiModel("gemini-2.5-pro", 1_048_576),
                    isDevelopmentMock = false,
                ),
                ModelInfo(
                    id = "gemini-2.5-flash-lite",
                    providerProfileId = profile.id,
                    providerType = ProviderType.GEMINI,
                    displayName = "Gemini 2.5 Flash-Lite",
                    description = "Low-latency, cost-efficient native Gemini multimodal model.",
                    capabilities = capabilitiesForGeminiModel("gemini-2.5-flash-lite", 1_048_576),
                    isDevelopmentMock = false,
                ),
            )
            val configuredId = profile.defaultModelId.trim().removePrefix("models/")
            return if (configuredId.isNotBlank() && curated.none { it.id == configuredId }) {
                listOf(
                    ModelInfo(
                        id = configuredId,
                        providerProfileId = profile.id,
                        providerType = ProviderType.GEMINI,
                        displayName = configuredId,
                        description = "Custom Gemini model configured on ${profile.displayName}.",
                        capabilities = capabilitiesForGeminiModel(configuredId, null),
                        isDevelopmentMock = false,
                    ),
                ) + curated
            } else {
                curated
            }
        }
    }
}
