package com.onlinesimpletools.trayi.ai.providers.mock

import com.onlinesimpletools.trayi.ai.contracts.ChatChunk
import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.ChatProvider
import com.onlinesimpletools.trayi.ai.contracts.ConnectionTestResult
import com.onlinesimpletools.trayi.ai.contracts.GenerationConfig
import com.onlinesimpletools.trayi.ai.contracts.MessagePart
import com.onlinesimpletools.trayi.ai.contracts.ModelCapabilities
import com.onlinesimpletools.trayi.ai.contracts.ModelInfo
import com.onlinesimpletools.trayi.ai.contracts.ProviderError
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.ai.contracts.TokenUsage
import com.onlinesimpletools.trayi.attachments.formatByteSize
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Isolated development-only mock provider for Milestone 1 UI, streaming,
 * cancellation, markdown/code rendering, and recoverable error verification.
 *
 * Clearly labeled in every response and metadata flag as simulated local output.
 */
class DevelopmentMockProvider(
    private val chunkDelayMs: Long = 28L,
    private val isErrorTriggersEnabled: () -> Boolean = { true },
) : ChatProvider {

    override val providerType: ProviderType = ProviderType.DEVELOPMENT_MOCK
    override val displayName: String = "Development Mock"
    override val isDevelopmentMock: Boolean = true

    override suspend fun discoverModels(profile: ProviderProfile): Result<List<ModelInfo>> {
        return Result.success(defaultModelsFor(profile.id))
    }

    override fun streamChat(
        profile: ProviderProfile,
        model: ModelInfo,
        messages: List<ChatMessage>,
        config: GenerationConfig,
    ): Flow<ChatChunk> = flow {
        val lastMessage = messages.lastOrNull()
        val lastUserText = lastMessage?.content?.trim().orEmpty()
        val lastAttachments = lastMessage?.parts?.filterIsInstance<MessagePart.AttachmentRef>().orEmpty()

        // Explicit test triggers gated behind Developer Mode error-trigger availability.
        if (isErrorTriggersEnabled()) {
            when (lastUserText.lowercase()) {
                "/error auth" -> throw ProviderError.InvalidCredentials()
                "/error rate_limit" -> throw ProviderError.RateLimited(retryAfterSeconds = 15)
                "/error billing" -> throw ProviderError.InsufficientCredits()
                "/error network" -> throw ProviderError.NetworkFailure()
                "/error timeout" -> throw ProviderError.Timeout()
                "/error ollama" -> throw ProviderError.OllamaUnavailable("http://192.168.1.100:11434")
                "/error malformed" -> throw ProviderError.MalformedResponse()
            }
        }

        val responseMarkdown = if (lastAttachments.isNotEmpty()) {
            buildSimulatedAttachmentResponse(
                prompt = lastUserText,
                attachments = lastAttachments,
                model = model,
            )
        } else {
            buildSimulatedMarkdownResponse(
                prompt = lastUserText,
                model = model,
                historyCount = messages.size,
            )
        }

        val tokens = responseMarkdown.split(Regex("(?<=\\s)"))
        for (token in tokens) {
            if (chunkDelayMs > 0L) delay(chunkDelayMs)
            emit(ChatChunk(deltaText = token, isFinal = false))
        }

        val estimatedPromptTokens = ((lastUserText.length + lastAttachments.sumOf { it.extractedText?.length ?: 200 }) / 4)
            .coerceAtLeast(8)
        val estimatedCompletionTokens = (responseMarkdown.length / 4).coerceAtLeast(24)

        emit(
            ChatChunk(
                deltaText = "",
                isFinal = true,
                finishReason = "stop",
                usage = TokenUsage(
                    promptTokens = estimatedPromptTokens,
                    completionTokens = estimatedCompletionTokens,
                    totalTokens = estimatedPromptTokens + estimatedCompletionTokens,
                    isEstimated = true,
                ),
            ),
        )
    }

    override suspend fun testConnection(profile: ProviderProfile): ConnectionTestResult {
        if (chunkDelayMs > 0L) delay(180L)
        return ConnectionTestResult(
            success = true,
            headline = "Development Mock ready",
            detail = "Local simulated adapter responds without network calls or API keys.",
            latencyMs = 12L,
            isSimulated = true,
        )
    }

    private fun buildSimulatedAttachmentResponse(
        prompt: String,
        attachments: List<MessagePart.AttachmentRef>,
        model: ModelInfo,
    ): String = buildString {
        appendLine("### Simulated Attachment Inspection — ${model.displayName}")
        appendLine()
        appendLine("> **Development Mock:** Local simulated inspection only—no live LLM analyzed these files and zero bytes were sent over the network.")
        appendLine()
        if (prompt.isNotBlank()) {
            appendLine("**Prompt:** _\"${prompt.take(160)}\"_")
            appendLine()
        }
        appendLine("**Attached files received (${attachments.size}):**")
        attachments.forEachIndexed { idx, att ->
            appendLine("${idx + 1}. **${att.fileName}** (`${att.mimeType}`, ${formatByteSize(att.sizeBytes)})")
            att.pageCount?.let { appendLine("   - Pages: $it") }
            att.durationMs?.let { appendLine("   - Duration: ${it / 1000}s") }
            if (att.isTruncated && !att.truncationNote.isNullOrBlank()) {
                appendLine("   - Truncation: ${att.truncationNote}")
            }
            val snippet = att.extractedText?.trim()?.take(220)
            if (!snippet.isNullOrBlank()) {
                appendLine("   - Extracted text preview: `${snippet.replace("\n", " ")}`")
            } else {
                appendLine("   - Binary payload staged locally for native multimodal providers.")
            }
        }
        appendLine()
        append("Switch to a configured live provider (OpenAI, Anthropic Claude, Google Gemini, OpenRouter, or Ollama) to run real AI analysis on these attachments.")
    }

    private fun buildSimulatedMarkdownResponse(
        prompt: String,
        model: ModelInfo,
        historyCount: Int,
    ): String {
        val lower = prompt.lowercase()
        return when {
            lower.contains("code") || lower.contains("kotlin") || lower.contains("example") -> """
### Simulated Response (${model.displayName})

> **Development Mock:** This response is generated locally by Trayi's isolated Milestone 1 mock provider—not by a live external LLM.

Here is a sample Kotlin snippet showing how Trayi isolates UI from provider HTTP adapters:

```kotlin
interface ChatProvider {
    val providerType: ProviderType
    fun streamChat(
        profile: ProviderProfile,
        model: ModelInfo,
        messages: List<ChatMessage>,
    ): Flow<ChatChunk>
}
```

You can tap **Copy code** on the block above, switch models from the header chip without losing this thread, or send `/error rate_limit` to verify recoverable error handling.
            """.trimIndent()

            lower.contains("privacy") || lower.contains("security") || lower.contains("key") -> """
### Trayi Privacy & BYOK Boundary

> **Development Mock:** Local simulated output (Milestone 1).

1. **Local-first history:** Conversations remain on your Android device by default with cloud Auto-Backup disabled.
2. **Direct provider calls:** When live adapters launch in Milestones 2–5, requests go directly from your device to the provider you select—never via a mandatory Trayi proxy.
3. **Clear billing boundary:** Consumer subscriptions (ChatGPT, Claude, Google AI) do **not** automatically grant API billing access.

| Layer | Milestone 1 | Planned Target |
| --- | --- | --- |
| Credentials | In-memory dev stub | Android Keystore vault (M2) |
| Storage | In-memory repository | Local SQLite via Room (M3) |
| Providers | Isolated Dev Mock | OpenAI, Claude, Gemini, OpenRouter, Ollama (M2–M5) |
            """.trimIndent()

            else -> """
### Simulated Preview — ${model.displayName}

> **Development Mock:** Local simulated reply for Milestone 1 UI validation (message #$historyCount in this thread).

You asked: _"${prompt.take(120)}"_

- **Streaming & Cancellation:** Tap the **Stop** button mid-stream to verify clean cancellation vs. error states.
- **Model Switching:** Tap the model selector in the top bar to switch models while keeping your full conversation history intact.
- **Test Error Recovery:** Try sending `/error rate_limit`, `/error auth`, or `/error network` to inspect actionable error banners and manual retry.

```json
{
  "mode": "development_mock",
  "model": "${model.id}",
  "network_requests_sent": 0,
  "local_only": true
}
```
            """.trimIndent()
        }
    }

    companion object {
        const val PROFILE_ID = "profile_dev_mock"

        fun defaultProfile(): ProviderProfile = ProviderProfile(
            id = PROFILE_ID,
            displayName = "Development Mock (Local)",
            providerType = ProviderType.DEVELOPMENT_MOCK,
            baseUrl = ProviderType.DEVELOPMENT_MOCK.defaultBaseUrl,
            isEnabled = true,
            isDevelopmentMock = true,
            defaultModelId = "mock/trayi-fast",
        )

        fun defaultModelsFor(profileId: String): List<ModelInfo> = listOf(
            ModelInfo(
                id = "mock/trayi-fast",
                providerProfileId = profileId,
                providerType = ProviderType.DEVELOPMENT_MOCK,
                displayName = "Trayi Mock Fast",
                description = "Simulated low-latency streaming model for Milestone 1 UI & UX testing.",
                capabilities = ModelCapabilities(
                    supportsStreaming = true,
                    supportsVision = false,
                    supportsToolCalling = false,
                    supportsSystemPrompt = true,
                    contextWindowTokens = 32_000,
                ),
                isDevelopmentMock = true,
            ),
            ModelInfo(
                id = "mock/trayi-code",
                providerProfileId = profileId,
                providerType = ProviderType.DEVELOPMENT_MOCK,
                displayName = "Trayi Mock Coder",
                description = "Simulated code & markdown preview model with syntax-highlighted output.",
                capabilities = ModelCapabilities(
                    supportsStreaming = true,
                    supportsVision = false,
                    supportsToolCalling = true,
                    supportsSystemPrompt = true,
                    contextWindowTokens = 128_000,
                ),
                isDevelopmentMock = true,
            ),
        )
    }
}
