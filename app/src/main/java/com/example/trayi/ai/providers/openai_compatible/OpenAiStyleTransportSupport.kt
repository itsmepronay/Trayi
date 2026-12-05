package com.example.trayi.ai.providers.openai_compatible

import com.example.trayi.ai.contracts.ChatMessage
import com.example.trayi.ai.contracts.GenerationConfig
import com.example.trayi.ai.contracts.MessagePart
import com.example.trayi.ai.contracts.MessageRole
import com.example.trayi.ai.contracts.MessageStatus
import com.example.trayi.ai.contracts.ProviderError
import com.example.trayi.ai.contracts.ProviderProfile
import com.example.trayi.core.security.EndpointValidator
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
 * utilities reused across OpenAI-compatible and OpenRouter providers without coupling
 * vendor-specific error handling, model discovery, or header policies.
 */
internal object OpenAiStyleTransportSupport {

    private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
    const val DEFAULT_MAX_REDIRECT_HOPS = 3

    fun buildChatCompletionsRequestJson(
        modelId: String,
        messages: List<ChatMessage>,
        config: GenerationConfig,
        stream: Boolean = true,
    ): String {
        val buffer = Buffer()
        JsonWriter.of(buffer).use { writer ->
            writer.beginObject()
            writer.name("model").value(modelId)
            writer.name("stream").value(stream)
            config.temperature?.let { writer.name("temperature").value(it.toDouble()) }
            config.maxOutputTokens?.let { writer.name("max_tokens").value(it) }
            writer.name("messages")
            writer.beginArray()

            if (!config.systemPrompt.isNullOrBlank()) {
                writer.beginObject()
                writer.name("role").value("system")
                writer.name("content").value(config.systemPrompt.trim())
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
