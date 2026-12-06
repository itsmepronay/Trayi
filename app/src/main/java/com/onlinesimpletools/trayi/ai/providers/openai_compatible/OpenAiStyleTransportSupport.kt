package com.onlinesimpletools.trayi.ai.providers.openai_compatible

import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.GenerationConfig
import com.onlinesimpletools.trayi.ai.contracts.MessagePart
import com.onlinesimpletools.trayi.ai.contracts.MessageRole
import com.onlinesimpletools.trayi.ai.contracts.MessageStatus
import com.onlinesimpletools.trayi.ai.contracts.ProviderError
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.attachments.ResolvedAttachmentPayload
import com.onlinesimpletools.trayi.attachments.ResolvedMessagePayload
import com.onlinesimpletools.trayi.core.security.EndpointValidator
import com.squareup.moshi.JsonWriter
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import okio.BufferedSource
import java.util.concurrent.atomic.AtomicReference

/**
 * Shared transport, bounded I/O, secret-redaction, and OpenAI-style request serialization
 * utilities reused across OpenAI native, OpenAI-compatible, and OpenRouter providers without
 * coupling vendor-specific error handling, model discovery, or header policies.
 */
internal object OpenAiStyleTransportSupport {

    private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
    const val DEFAULT_MAX_REDIRECT_HOPS = 3

    fun buildChatCompletionsRequestJson(
        modelId: String,
        messages: List<ChatMessage>,
        config: GenerationConfig,
        stream: Boolean = true,
        includeStreamUsage: Boolean = false,
        useMaxCompletionTokens: Boolean = false,
        includeTemperature: Boolean = true,
        systemRole: String = "system",
    ): String {
        val resolved = messages.map { msg ->
            ResolvedMessagePayload(
                message = msg,
                userText = msg.content,
                attachments = emptyList(),
            )
        }
        return buildResolvedChatCompletionsRequestJson(
            modelId = modelId,
            resolvedMessages = resolved,
            config = config,
            stream = stream,
            includeStreamUsage = includeStreamUsage,
            useMaxCompletionTokens = useMaxCompletionTokens,
            includeTemperature = includeTemperature,
            systemRole = systemRole,
        )
    }

    fun buildResolvedChatCompletionsRequestJson(
        modelId: String,
        resolvedMessages: List<ResolvedMessagePayload>,
        config: GenerationConfig,
        stream: Boolean = true,
        includeStreamUsage: Boolean = false,
        useMaxCompletionTokens: Boolean = false,
        includeTemperature: Boolean = true,
        systemRole: String = "system",
    ): String {
        val buffer = Buffer()
        JsonWriter.of(buffer).use { writer ->
            writer.beginObject()
            writer.name("model").value(modelId)
            writer.name("stream").value(stream)
            if (stream && includeStreamUsage) {
                writer.name("stream_options")
                writer.beginObject()
                writer.name("include_usage").value(true)
                writer.endObject()
            }
            if (includeTemperature) {
                config.temperature?.let { writer.name("temperature").value(it.toDouble()) }
            }
            config.maxOutputTokens?.let { maxTokens ->
                val tokenFieldName = if (useMaxCompletionTokens) "max_completion_tokens" else "max_tokens"
                writer.name(tokenFieldName).value(maxTokens)
            }
            writer.name("messages")
            writer.beginArray()

            if (!config.systemPrompt.isNullOrBlank()) {
                writer.beginObject()
                writer.name("role").value(systemRole)
                writer.name("content").value(config.systemPrompt.trim())
                writer.endObject()
            }

            resolvedMessages
                .filter {
                    it.message.status == MessageStatus.COMPLETED &&
                        (it.userText.isNotBlank() || it.attachments.isNotEmpty())
                }
                .forEach { resolved ->
                    writer.beginObject()
                    writer.name("role").value(
                        when (resolved.message.role) {
                            MessageRole.SYSTEM -> systemRole
                            MessageRole.USER -> "user"
                            MessageRole.ASSISTANT -> "assistant"
                        },
                    )
                    if (!resolved.hasBinaryPayloads) {
                        val combinedText = combineTextPayloads(resolved)
                        writer.name("content").value(combinedText)
                    } else {
                        writer.name("content")
                        writer.beginArray()
                        writeOpenAiMultimodalParts(writer, resolved)
                        writer.endArray()
                    }
                    writer.endObject()
                }

            writer.endArray()
            writer.endObject()
        }
        return buffer.readUtf8()
    }

    private fun combineTextPayloads(resolved: ResolvedMessagePayload): String {
        val segments = mutableListOf<String>()
        if (resolved.userText.isNotBlank()) {
            segments += resolved.userText
        }
        for (att in resolved.attachments) {
            when (att) {
                is ResolvedAttachmentPayload.TextBlock -> segments += att.formattedText
                is ResolvedAttachmentPayload.HistoricalUnavailableMarker -> segments += att.markerText
                else -> Unit
            }
        }
        return segments.joinToString("\n\n")
    }

    private fun writeOpenAiMultimodalParts(
        writer: JsonWriter,
        resolved: ResolvedMessagePayload,
    ) {
        if (resolved.userText.isNotBlank()) {
            writeTextPart(writer, resolved.userText)
        }
        for (att in resolved.attachments) {
            when (att) {
                is ResolvedAttachmentPayload.TextBlock -> writeTextPart(writer, att.formattedText)
                is ResolvedAttachmentPayload.HistoricalUnavailableMarker -> writeTextPart(writer, att.markerText)
                is ResolvedAttachmentPayload.NativeImage -> {
                    writeImageUrlPart(writer, att.mimeType, att.base64Data)
                }
                is ResolvedAttachmentPayload.NativePdf -> {
                    writer.beginObject()
                    writer.name("type").value("file")
                    writer.name("file")
                    writer.beginObject()
                    writer.name("filename").value(att.fileName)
                    writer.name("file_data").value("data:application/pdf;base64,${att.base64Data}")
                    writer.endObject()
                    writer.endObject()
                }
                is ResolvedAttachmentPayload.NativeAudio -> {
                    val format = att.openAiAudioFormat
                        ?: throw ProviderError.UnsupportedCapability(
                            "audio format ${att.mimeType} on this OpenAI-style endpoint (only WAV and MP3 are supported for input_audio)",
                        )
                    writer.beginObject()
                    writer.name("type").value("input_audio")
                    writer.name("input_audio")
                    writer.beginObject()
                    writer.name("data").value(att.base64Data)
                    writer.name("format").value(format)
                    writer.endObject()
                    writer.endObject()
                }
                is ResolvedAttachmentPayload.NativeVideo -> {
                    throw ProviderError.UnsupportedCapability(
                        "native video binary payloads on OpenAI-style endpoints",
                    )
                }
                is ResolvedAttachmentPayload.KeyframeImages -> {
                    if (att.metadataText.isNotBlank()) {
                        writeTextPart(writer, att.metadataText)
                    }
                    for (frame in att.images) {
                        writeImageUrlPart(writer, frame.mimeType, frame.base64Data)
                    }
                }
            }
        }
    }

    private fun writeTextPart(writer: JsonWriter, text: String) {
        writer.beginObject()
        writer.name("type").value("text")
        writer.name("text").value(text)
        writer.endObject()
    }

    private fun writeImageUrlPart(writer: JsonWriter, mimeType: String, base64Data: String) {
        writer.beginObject()
        writer.name("type").value("image_url")
        writer.name("image_url")
        writer.beginObject()
        writer.name("url").value("data:$mimeType;base64,$base64Data")
        writer.endObject()
        writer.endObject()
    }

    fun enforcePayloadSizeLimit(payloadBytes: ByteArray, hasBinaryPayloads: Boolean) {
        val limit = if (hasBinaryPayloads) {
            EndpointValidator.MAX_MULTIMODAL_REQUEST_BODY_BYTES
        } else {
            EndpointValidator.MAX_REQUEST_BODY_BYTES
        }
        if (payloadBytes.size > limit) {
            val label = if (hasBinaryPayloads) {
                "${limit / (1024 * 1024)} MB multimodal"
            } else {
                "${limit / 1024} KB"
            }
            throw ProviderError.InvalidEndpointConfig(
                "Conversation payload exceeds the $label request limit. Remove or shrink attachments and try again.",
            )
        }
    }

    fun validateNoUnsupportedAttachments(messages: List<ChatMessage>, providerLabel: String) {
        for (msg in messages) {
            if (msg.parts.any { it is MessagePart.AttachmentRef }) {
                throw ProviderError.UnsupportedCapability(
                    "image, PDF, and file attachments on $providerLabel in this milestone (text-only conversations are supported)",
                )
            }
        }
    }

    fun executeWithSafeRedirects(
        httpClient: OkHttpClient,
        initialRequest: Request,
        profile: ProviderProfile,
        activeCallRef: AtomicReference<Call?>,
        maxRedirectHops: Int = DEFAULT_MAX_REDIRECT_HOPS,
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
            if (hopCount > maxRedirectHops) {
                throw ProviderError.InvalidEndpointConfig(
                    "Endpoint exceeded the maximum of $maxRedirectHops redirects.",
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
     * Reads one UTF-8 line from [source], safely handling LF and CRLF split across
     * arbitrary TCP chunk boundaries while enforcing [maxChars].
     */
    fun readBoundedLine(source: BufferedSource, maxChars: Int): String? {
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

    /**
     * Reads up to [maxBytes] of UTF-8 text. If [failOnExceed] is true, throws
     * [ProviderError.MalformedResponse] when the payload exceeds [maxBytes]; otherwise
     * truncates safely at [maxBytes] (useful for error body snippets).
     */
    fun readBoundedUtf8(
        source: BufferedSource?,
        maxBytes: Long,
        failOnExceed: Boolean,
    ): String {
        if (source == null) return ""
        val sink = Buffer()
        var total = 0L
        while (true) {
            val remaining = maxBytes - total
            val toRead = if (failOnExceed) {
                minOf(8192L, remaining + 1L)
            } else {
                if (remaining <= 0L) break
                minOf(8192L, remaining)
            }
            val read = source.read(sink, toRead)
            if (read == -1L) break
            total += read
            if (failOnExceed && total > maxBytes) {
                throw ProviderError.MalformedResponse("Response exceeded maximum safe size limit.")
            }
        }
        return sink.readUtf8()
    }

    /**
     * Builds a secret-redaction function combining [EndpointValidator.redactSecretsInText]
     * with a length/prefix/suffix fingerprint of the active credential so even non-standard
     * keys never appear in user-visible error messages.
     */
    fun createActiveKeyRedactor(
        keyPrefix: String?,
        keySuffix: String?,
        keyLength: Int,
    ): (String) -> String = { raw ->
        var cleaned = EndpointValidator.redactSecretsInText(raw)
        if (keyPrefix != null && keySuffix != null && keyLength >= 8) {
            val escapedPrefix = Regex.escape(keyPrefix)
            val escapedSuffix = Regex.escape(keySuffix)
            val middleLen = (keyLength - 8).coerceAtLeast(0)
            val exactPattern = Regex("$escapedPrefix\\S{$middleLen}$escapedSuffix")
            cleaned = exactPattern.replace(cleaned, "[REDACTED_CREDENTIAL]")
        }
        cleaned
    }
}
