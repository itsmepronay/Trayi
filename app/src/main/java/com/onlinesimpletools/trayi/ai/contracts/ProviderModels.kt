package com.onlinesimpletools.trayi.ai.contracts

enum class ProviderType(
    val displayName: String,
    val defaultBaseUrl: String,
    val requiresApiKey: Boolean,
    val supportsLocalHttp: Boolean,
    val isLiveAdapterReady: Boolean,
    val billingNote: String,
) {
    DEVELOPMENT_MOCK(
        displayName = "Development Mock",
        defaultBaseUrl = "local://trayi-dev-mock",
        requiresApiKey = false,
        supportsLocalHttp = false,
        isLiveAdapterReady = true,
        billingNote = "Simulated local responses for Developer Mode UI and streaming verification. No network requests are sent.",
    ),
    OPENAI(
        displayName = "OpenAI",
        defaultBaseUrl = "https://api.openai.com/v1",
        requiresApiKey = true,
        supportsLocalHttp = false,
        isLiveAdapterReady = true,
        billingNote = "Uses OpenAI's native Chat Completions & Models API (Authorization: Bearer). API usage is billed via OpenAI Platform separately from ChatGPT Plus/Pro subscriptions.",
    ),
    ANTHROPIC(
        displayName = "Anthropic Claude",
        defaultBaseUrl = "https://api.anthropic.com",
        requiresApiKey = true,
        supportsLocalHttp = false,
        isLiveAdapterReady = true,
        billingNote = "Uses native Anthropic Messages API (x-api-key, anthropic-version: 2023-06-01). API usage is billed via Anthropic Console separately from Claude consumer web subscriptions.",
    ),
    GEMINI(
        displayName = "Google Gemini",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
        requiresApiKey = true,
        supportsLocalHttp = false,
        isLiveAdapterReady = true,
        billingNote = "Uses native Google Gemini REST API (x-goog-api-key). API usage is billed via Google AI Studio / Cloud separately from consumer Google AI plans.",
    ),
    OPENROUTER(
        displayName = "OpenRouter",
        defaultBaseUrl = "https://openrouter.ai/api/v1",
        requiresApiKey = true,
        supportsLocalHttp = false,
        isLiveAdapterReady = true,
        billingNote = "Uses OpenRouter's Chat Completions & Models API (Authorization: Bearer). Usage is charged separately via your OpenRouter account according to the selected model and applicable pricing.",
    ),
    OPENAI_COMPATIBLE(
        displayName = "OpenAI-Compatible",
        defaultBaseUrl = "",
        requiresApiKey = true,
        supportsLocalHttp = false,
        isLiveAdapterReady = true,
        billingNote = "Connects to third-party or self-hosted HTTPS OpenAI-compatible servers (e.g., Groq, Together, LiteLLM, vLLM). For official OpenAI accounts, use the native OpenAI provider.",
    ),
    OLLAMA(
        displayName = "Ollama",
        defaultBaseUrl = "http://127.0.0.1:11434",
        requiresApiKey = false,
        supportsLocalHttp = true,
        isLiveAdapterReady = true,
        billingNote = "Uses native Ollama REST API (/api/chat NDJSON & /api/tags) against an Ollama server on your computer or reachable host (not on-device Android inference). No API key required by default.",
    ),
}

data class CredentialReference(
    val keyAlias: String,
    val hasStoredSecret: Boolean = false,
    val maskedPreview: String? = null,
)

data class ProviderProfile(
    val id: String,
    val displayName: String,
    val providerType: ProviderType,
    val baseUrl: String,
    val credentialRef: CredentialReference? = null,
    val customHeaders: Map<String, String> = emptyMap(),
    val requiresApiKey: Boolean = providerType.requiresApiKey,
    val isEnabled: Boolean = true,
    val isDevelopmentMock: Boolean = providerType == ProviderType.DEVELOPMENT_MOCK,
    val defaultModelId: String = "",
    val createdAtEpochMs: Long = System.currentTimeMillis(),
)

data class ModelCapabilities(
    val supportsStreaming: Boolean = true,
    val supportsVision: Boolean = false,
    val supportsToolCalling: Boolean = false,
    val supportsSystemPrompt: Boolean = true,
    val contextWindowTokens: Int? = null,
    val supportsPdfInput: Boolean = false,
    val supportsAudioInput: Boolean = false,
    val supportsVideoInput: Boolean = false,
)

data class ModelInfo(
    val id: String,
    val providerProfileId: String,
    val providerType: ProviderType,
    val displayName: String,
    val description: String = "",
    val capabilities: ModelCapabilities = ModelCapabilities(),
    val isDevelopmentMock: Boolean = providerType == ProviderType.DEVELOPMENT_MOCK,
)

enum class MessageRole {
    SYSTEM,
    USER,
    ASSISTANT,
}

enum class MessageStatus {
    COMPLETED,
    STREAMING,
    CANCELLED,
    FAILED,
}

sealed interface MessagePart {
    data class Text(val content: String) : MessagePart
    data class CodeBlock(val language: String, val code: String) : MessagePart
    data class AttachmentRef(
        val id: String,
        val fileName: String,
        val mimeType: String,
        val sizeBytes: Long,
        val category: String = "UNSUPPORTED",
        val managedFilePath: String? = null,
        val previewFilePath: String? = null,
        val extractedText: String? = null,
        val derivedImagePaths: List<String> = emptyList(),
        val isTruncated: Boolean = false,
        val truncationNote: String? = null,
        val pageCount: Int? = null,
        val durationMs: Long? = null,
        val deliverySummary: String? = null,
        val isManagedFileAvailable: Boolean = true,
    ) : MessagePart
}

data class TokenUsage(
    val promptTokens: Int?,
    val completionTokens: Int?,
    val totalTokens: Int?,
    val isEstimated: Boolean = false,
)

data class ChatMessage(
    val id: String,
    val conversationId: String,
    val role: MessageRole,
    val content: String,
    val parts: List<MessagePart> = listOf(MessagePart.Text(content)),
    val modelId: String? = null,
    val providerName: String? = null,
    val isMockResponse: Boolean = false,
    val status: MessageStatus = MessageStatus.COMPLETED,
    val usage: TokenUsage? = null,
    val error: ProviderError? = null,
    val createdAtEpochMs: Long = System.currentTimeMillis(),
)

data class Conversation(
    val id: String,
    val title: String,
    val activeProviderProfileId: String,
    val activeModelId: String,
    val messages: List<ChatMessage> = emptyList(),
    val createdAtEpochMs: Long = System.currentTimeMillis(),
    val updatedAtEpochMs: Long = System.currentTimeMillis(),
)

data class GenerationConfig(
    val temperature: Float? = null,
    val maxOutputTokens: Int? = null,
    val systemPrompt: String? = null,
)

data class ChatChunk(
    val deltaText: String,
    val isFinal: Boolean = false,
    val finishReason: String? = null,
    val usage: TokenUsage? = null,
)

data class GenerationResult(
    val fullText: String,
    val finishReason: String?,
    val usage: TokenUsage?,
    val isMockResponse: Boolean,
)

sealed interface GenerationState {
    data object Idle : GenerationState
    data object Submitting : GenerationState
    data class Streaming(val messageId: String, val partialText: String) : GenerationState
    data class Completed(val messageId: String) : GenerationState
    data class Cancelled(val messageId: String, val partialText: String) : GenerationState
    data class Failed(val error: ProviderError, val retryablePrompt: String?) : GenerationState
}

sealed class ProviderError(
    val title: String,
    val userMessage: String,
    val isRetryable: Boolean,
    val safeDiagnosticCode: String,
) : Exception(userMessage) {

    class InvalidCredentials(detail: String = "Check that your API key is valid and has not expired or been revoked.") :
        ProviderError("Invalid or expired credentials", detail, false, "ERR_AUTH_INVALID")

    class MissingCredentials(providerName: String) :
        ProviderError(
            "API key required",
            "Add your own $providerName API key in Models & Providers before sending requests.",
            false,
            "ERR_AUTH_MISSING",
        )

    class InsufficientCredits(detail: String = "Your provider account reported insufficient API credits or a billing restriction.") :
        ProviderError("Billing or credit limit reached", detail, false, "ERR_BILLING_LIMIT")

    class RateLimited(retryAfterSeconds: Int? = null) :
        ProviderError(
            "Rate limit reached",
            if (retryAfterSeconds != null) {
                "Your provider rate-limited this request. Wait about ${retryAfterSeconds}s before retrying."
            } else {
                "Your provider rate-limited this request. Wait a moment and retry manually."
            },
            true,
            "ERR_RATE_LIMIT",
        )

    class UnsupportedModel(modelId: String) :
        ProviderError(
            "Unsupported model",
            "The selected model ($modelId) is unavailable on this provider profile.",
            false,
            "ERR_UNSUPPORTED_MODEL",
        )

    class NetworkFailure(detail: String = "Unable to reach the provider endpoint. Check your network connection.") :
        ProviderError("Network connection failed", detail, true, "ERR_NETWORK")

    class Timeout(detail: String = "The provider did not respond before the timeout elapsed. Retry manually if needed.") :
        ProviderError("Request timed out", detail, true, "ERR_TIMEOUT")

    class ServerError(statusCode: Int? = null) :
        ProviderError(
            "Provider server error",
            if (statusCode != null) {
                "The provider returned HTTP $statusCode. Wait briefly and retry manually."
            } else {
                "The provider encountered an upstream error. Wait briefly and retry manually."
            },
            true,
            "ERR_SERVER_${statusCode ?: 500}",
        )

    class MalformedResponse(detail: String = "The provider returned an unexpected or incomplete stream payload.") :
        ProviderError("Malformed provider response", detail, true, "ERR_MALFORMED_RESPONSE")

    class UnsupportedCapability(capability: String) :
        ProviderError(
            "Unsupported capability",
            "The selected model or custom endpoint does not support $capability.",
            false,
            "ERR_UNSUPPORTED_CAPABILITY",
        )

    class InvalidEndpointConfig(reason: String) :
        ProviderError("Invalid endpoint configuration", reason, false, "ERR_INVALID_ENDPOINT")

    class OllamaUnavailable(endpoint: String) :
        ProviderError(
            "Ollama server unavailable",
            "Could not reach Ollama at $endpoint. Verify Ollama is running and reachable on your local network or tunnel.",
            true,
            "ERR_OLLAMA_UNAVAILABLE",
        )

    class CancelledByUser :
        ProviderError("Generation stopped", "You stopped the response before completion.", false, "ERR_USER_CANCELLED")

    class AdapterNotYetEnabled(providerName: String, targetMilestone: String) :
        ProviderError(
            "$providerName adapter pending ($targetMilestone)",
            "Milestone 1 includes the validated provider profile and contracts. Live $providerName HTTP streaming is scheduled for $targetMilestone.",
            false,
            "ERR_ADAPTER_PENDING",
        )

    class DeveloperFeatureDisabled(
        featureTitle: String = "Development Mock provider",
        detail: String = "This development-only feature is unavailable while Developer Mode is turned off. Choose a generally available provider and model to continue.",
    ) : ProviderError(
        "$featureTitle unavailable",
        detail,
        false,
        "ERR_DEV_FEATURE_DISABLED",
    )
}

data class ConnectionTestResult(
    val success: Boolean,
    val headline: String,
    val detail: String,
    val latencyMs: Long? = null,
    val isSimulated: Boolean = false,
)
