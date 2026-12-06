package com.onlinesimpletools

import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.CredentialReference
import com.onlinesimpletools.trayi.ai.contracts.MessagePart
import com.onlinesimpletools.trayi.ai.contracts.MessageRole
import com.onlinesimpletools.trayi.ai.contracts.ModelCapabilities
import com.onlinesimpletools.trayi.ai.contracts.ModelInfo
import com.onlinesimpletools.trayi.ai.contracts.ProviderError
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.ai.providers.anthropic.AnthropicClaudeProvider
import com.onlinesimpletools.trayi.ai.providers.gemini.GeminiProvider
import com.onlinesimpletools.trayi.ai.providers.mock.DevelopmentMockProvider
import com.onlinesimpletools.trayi.ai.providers.ollama.OllamaProvider
import com.onlinesimpletools.trayi.ai.providers.openai.OpenAiProvider
import com.onlinesimpletools.trayi.ai.providers.openai_compatible.OpenAiCompatibleProvider
import com.onlinesimpletools.trayi.ai.contracts.InMemoryDevCredentialVault
import com.onlinesimpletools.trayi.ai.providers.openrouter.OpenRouterProvider
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Verifies real multimodal and extracted-text wire payload routing, capability gating,
 * attachment-only turns, and secret-free error handling across all 6 live providers
 * plus DevelopmentMockProvider.
 */
class AttachmentProviderRoutingTest {

    private lateinit var tempDir: File
    private lateinit var jpegFile: File
    private lateinit var pdfFile: File
    private lateinit var wavFile: File
    private lateinit var mp4File: File

    @Before
    fun setUp() {
        tempDir = File(System.getProperty("java.io.tmpdir"), "trayi_routing_${System.nanoTime()}")
        tempDir.mkdirs()

        jpegFile = File(tempDir, "photo.jpg").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46))
        }
        pdfFile = File(tempDir, "brief.pdf").apply {
            writeBytes("%PDF-1.4\n1 0 obj <<>> endobj\n%%EOF\n".toByteArray())
        }
        wavFile = File(tempDir, "voice.wav").apply {
            writeBytes("RIFF\u0024\u0000\u0000\u0000WAVEfmt ".toByteArray())
        }
        mp4File = File(tempDir, "clip.mp4").apply {
            writeBytes(byteArrayOf(0x00, 0x00, 0x00, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte()))
        }
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun readRequestBody(req: Request): String {
        val buf = Buffer()
        req.body?.writeTo(buf)
        return buf.readUtf8()
    }

    private fun mockHttpClient(handler: (Request, String) -> Response): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                handler(req, readRequestBody(req))
            }
            .build()

    private fun sseResponse(req: Request, body: String): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", "text/event-stream")
            .body(body.toResponseBody("text/event-stream".toMediaType()))
            .build()

    private fun jsonResponse(req: Request, body: String): Response =
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", "application/json")
            .body(body.toResponseBody("application/json".toMediaType()))
            .build()

    private fun imageRef() = MessagePart.AttachmentRef(
        id = "att_img",
        fileName = "photo.jpg",
        mimeType = "image/jpeg",
        sizeBytes = jpegFile.length(),
        category = "IMAGE",
        managedFilePath = jpegFile.absolutePath,
    )

    private fun pdfRef(extractedText: String? = "Q4 Revenue: $1.2M") = MessagePart.AttachmentRef(
        id = "att_pdf",
        fileName = "brief.pdf",
        mimeType = "application/pdf",
        sizeBytes = pdfFile.length(),
        category = "PDF",
        managedFilePath = pdfFile.absolutePath,
        extractedText = extractedText,
        pageCount = 1,
    )

    private fun audioRef() = MessagePart.AttachmentRef(
        id = "att_wav",
        fileName = "voice.wav",
        mimeType = "audio/wav",
        sizeBytes = wavFile.length(),
        category = "AUDIO",
        managedFilePath = wavFile.absolutePath,
        durationMs = 5_000L,
    )

    private fun videoRef(withKeyframe: Boolean = true) = MessagePart.AttachmentRef(
        id = "att_mp4",
        fileName = "clip.mp4",
        mimeType = "video/mp4",
        sizeBytes = mp4File.length(),
        category = "VIDEO",
        managedFilePath = mp4File.absolutePath,
        extractedText = "Media Type: Video (video/mp4)\nDuration: 0:10",
        derivedImagePaths = if (withKeyframe) listOf(jpegFile.absolutePath) else emptyList(),
        durationMs = 10_000L,
    )

    private fun docxTextRef() = MessagePart.AttachmentRef(
        id = "att_docx",
        fileName = "plan.docx",
        mimeType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        sizeBytes = 512L,
        category = "DOCUMENT",
        extractedText = "Project Plan: Launch Trayi attachments cleanly.",
    )

    // -------------------------------------------------------------------------
    // 1. Native OpenAI
    // -------------------------------------------------------------------------

    @Test
    fun openAi_routesNativeImagePdfVideoKeyframesAudioAndFailsFastOnUnsupportedModel() = runTest {
        val vault = InMemoryDevCredentialVault()
        val secretKey = "sk-live-secret-openai-test-99999"
        val alias = "vault_key_openai_att"
        vault.storeKey(alias, secretKey.toCharArray())
        val profile = ProviderProfile(
            id = "openai_att",
            providerType = ProviderType.OPENAI,
            displayName = "OpenAI",
            baseUrl = "https://api.openai.com/v1",
            defaultModelId = "gpt-4.1-mini",
            credentialRef = CredentialReference(alias, true),
        )

        var capturedBody = ""
        val client = mockHttpClient { req, body ->
            capturedBody = body
            sseResponse(
                req,
                "data: {\"choices\":[{\"delta\":{\"content\":\"Analyzed.\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n",
            )
        }
        val provider = OpenAiProvider(vault, client, Dispatchers.Unconfined)

        // Attachment-only turn with image + PDF + video keyframes on gpt-4.1-mini
        val visionModel = ModelInfo(
            id = "gpt-4.1-mini",
            providerProfileId = profile.id,
            providerType = ProviderType.OPENAI,
            displayName = "GPT-4.1 mini",
            capabilities = ModelCapabilities(supportsStreaming = true, supportsVision = true, supportsPdfInput = true),
        )
        val chunks = provider.streamChat(
            profile = profile,
            model = visionModel,
            messages = listOf(
                ChatMessage(
                    id = "u1",
                    conversationId = "c1",
                    role = MessageRole.USER,
                    content = "",
                    parts = listOf(imageRef(), pdfRef(), videoRef(withKeyframe = true)),
                ),
            ),
        ).toList()

        assertEquals("Analyzed.", chunks.joinToString("") { it.deltaText })
        assertTrue("Expected OpenAI image_url part", capturedBody.contains("\"type\":\"image_url\""))
        assertTrue("Expected OpenAI file PDF part", capturedBody.contains("\"type\":\"file\""))
        assertTrue("Expected video keyframe disclosure", capturedBody.contains("no audio track"))

        // Audio on gpt-4o-audio-preview uses input_audio
        val audioModel = visionModel.copy(
            id = "gpt-4o-audio-preview",
            capabilities = ModelCapabilities(supportsStreaming = true, supportsVision = true, supportsAudioInput = true),
        )
        provider.streamChat(
            profile = profile,
            model = audioModel,
            messages = listOf(
                ChatMessage(id = "u2", conversationId = "c1", role = MessageRole.USER, content = "", parts = listOf(audioRef())),
            ),
        ).toList()
        assertTrue("Expected OpenAI input_audio block", capturedBody.contains("\"type\":\"input_audio\""))
        assertTrue("Expected wav format", capturedBody.contains("\"format\":\"wav\""))

        // Audio on non-audio gpt-4.1-mini fails fast with UnsupportedCapability and never leaks secretKey
        try {
            provider.streamChat(
                profile = profile,
                model = visionModel,
                messages = listOf(
                    ChatMessage(id = "u3", conversationId = "c1", role = MessageRole.USER, content = "", parts = listOf(audioRef())),
                ),
            ).toList()
            fail("Expected UnsupportedCapability for audio on gpt-4.1-mini")
        } catch (err: ProviderError.UnsupportedCapability) {
            assertFalse(err.userMessage.contains(secretKey))
            assertTrue(err.userMessage.contains("audio", ignoreCase = true))
        }
    }

    // -------------------------------------------------------------------------
    // 2. OpenRouter
    // -------------------------------------------------------------------------

    @Test
    fun openRouter_parsesInputModalitiesAndRoutesMultimodalOrFailsFast() = runTest {
        val vault = InMemoryDevCredentialVault()
        val alias = "vault_key_or_att"
        vault.storeKey(alias, "sk-or-v1-secret-test-99999".toCharArray())
        val profile = ProviderProfile(
            id = "or_att",
            providerType = ProviderType.OPENROUTER,
            displayName = "OpenRouter",
            baseUrl = "https://openrouter.ai/api/v1",
            defaultModelId = "openai/gpt-4o-mini",
            credentialRef = CredentialReference(alias, true),
        )

        var capturedChatBody = ""
        val client = mockHttpClient { req, body ->
            if (req.url.encodedPath.endsWith("/models")) {
                jsonResponse(
                    req,
                    """
                    {
                      "data": [
                        {
                          "id": "google/gemini-2.5-pro",
                          "name": "Gemini 2.5 Pro",
                          "context_length": 1000000,
                          "architecture": { "input_modalities": ["text", "image", "file", "audio", "video"] }
                        },
                        {
                          "id": "meta-llama/llama-3.1-8b-instruct",
                          "name": "Llama 3.1 8B",
                          "context_length": 128000,
                          "architecture": { "input_modalities": ["text"] }
                        }
                      ]
                    }
                    """.trimIndent(),
                )
            } else {
                capturedChatBody = body
                sseResponse(
                    req,
                    "data: {\"choices\":[{\"delta\":{\"content\":\"OR OK\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n",
                )
            }
        }

        val provider = OpenRouterProvider(vault, client, Dispatchers.Unconfined)
        val discovered = provider.discoverModels(profile).getOrThrow()
        val gemini = discovered.first { it.id == "google/gemini-2.5-pro" }
        val llama = discovered.first { it.id == "meta-llama/llama-3.1-8b-instruct" }

        assertTrue(gemini.capabilities.supportsVision)
        assertTrue(gemini.capabilities.supportsPdfInput)
        assertTrue(gemini.capabilities.supportsAudioInput)
        assertTrue(gemini.capabilities.supportsVideoInput)
        assertFalse(llama.capabilities.supportsVision)
        assertFalse(llama.capabilities.supportsPdfInput)

        // Vision model accepts image + PDF
        provider.streamChat(
            profile = profile,
            model = gemini,
            messages = listOf(ChatMessage(id = "u1", conversationId = "c1", role = MessageRole.USER, content = "", parts = listOf(imageRef(), pdfRef()))),
        ).toList()
        assertTrue(capturedChatBody.contains("\"type\":\"image_url\""))
        assertTrue(capturedChatBody.contains("\"type\":\"file\""))

        // Text-only OpenRouter model accepts extracted DOCX text, rejects image
        provider.streamChat(
            profile = profile,
            model = llama,
            messages = listOf(ChatMessage(id = "u2", conversationId = "c1", role = MessageRole.USER, content = "", parts = listOf(docxTextRef()))),
        ).toList()
        assertTrue(capturedChatBody.contains("Project Plan: Launch Trayi attachments cleanly."))

        try {
            provider.streamChat(
                profile = profile,
                model = llama,
                messages = listOf(ChatMessage(id = "u3", conversationId = "c1", role = MessageRole.USER, content = "", parts = listOf(imageRef()))),
            ).toList()
            fail("Expected UnsupportedCapability when sending image to text-only OpenRouter model")
        } catch (_: ProviderError.UnsupportedCapability) {
            // expected
        }
    }

    // -------------------------------------------------------------------------
    // 3. Anthropic Claude
    // -------------------------------------------------------------------------

    @Test
    fun anthropic_encodesNativeImageAndPdfDocumentBlocksAndRejectsAudio() = runTest {
        val vault = InMemoryDevCredentialVault()
        val alias = "vault_key_claude_att"
        vault.storeKey(alias, "sk-ant-api03-secret-test-99999".toCharArray())
        val profile = ProviderProfile(
            id = "claude_att",
            providerType = ProviderType.ANTHROPIC,
            displayName = "Anthropic",
            baseUrl = "https://api.anthropic.com",
            defaultModelId = "claude-sonnet-4-20250514",
            credentialRef = CredentialReference(alias, true),
        )
        val model = ModelInfo(
            id = "claude-sonnet-4-20250514",
            providerProfileId = profile.id,
            providerType = ProviderType.ANTHROPIC,
            displayName = "Claude Sonnet 4",
            capabilities = ModelCapabilities(supportsStreaming = true, supportsVision = true, supportsPdfInput = true),
        )

        var capturedBody = ""
        val client = mockHttpClient { req, body ->
            capturedBody = body
            sseResponse(
                req,
                """
                event: message_start
                data: {"type":"message_start","message":{"usage":{"input_tokens":10}}}

                event: content_block_delta
                data: {"type":"content_block_delta","delta":{"type":"text_delta","text":"Claude inspected."}}

                event: message_stop
                data: {"type":"message_stop"}
                """.trimIndent() + "\n\n",
            )
        }
        val provider = AnthropicClaudeProvider(vault, client, Dispatchers.Unconfined)
        val chunks = provider.streamChat(
            profile = profile,
            model = model,
            messages = listOf(
                ChatMessage(
                    id = "u1",
                    conversationId = "c1",
                    role = MessageRole.USER,
                    content = "Summarize these",
                    parts = listOf(MessagePart.Text("Summarize these"), imageRef(), pdfRef(), docxTextRef()),
                ),
            ),
        ).toList()

        assertEquals("Claude inspected.", chunks.joinToString("") { it.deltaText })
        assertTrue(capturedBody.contains("\"type\":\"image\""))
        assertTrue(capturedBody.contains("\"type\":\"document\""))
        assertTrue(capturedBody.contains("\"media_type\":\"application/pdf\""))
        assertTrue(capturedBody.contains("Project Plan: Launch Trayi attachments cleanly."))

        // Audio rejected cleanly
        try {
            provider.streamChat(
                profile = profile,
                model = model,
                messages = listOf(ChatMessage(id = "u2", conversationId = "c1", role = MessageRole.USER, content = "", parts = listOf(audioRef()))),
            ).toList()
            fail("Expected UnsupportedCapability for audio on Claude")
        } catch (_: ProviderError.UnsupportedCapability) {
            // expected
        }
    }

    // -------------------------------------------------------------------------
    // 4. Google Gemini
    // -------------------------------------------------------------------------

    @Test
    fun gemini_encodesNativeImagePdfAudioAndVideoAsInlineData() = runTest {
        val vault = InMemoryDevCredentialVault()
        val alias = "vault_key_gemini_att"
        vault.storeKey(alias, "AIzaSySecretTestGeminiKey99999".toCharArray())
        val profile = ProviderProfile(
            id = "gemini_att",
            providerType = ProviderType.GEMINI,
            displayName = "Gemini",
            baseUrl = "https://generativelanguage.googleapis.com",
            defaultModelId = "gemini-2.5-flash",
            credentialRef = CredentialReference(alias, true),
        )
        val model = ModelInfo(
            id = "gemini-2.5-flash",
            providerProfileId = profile.id,
            providerType = ProviderType.GEMINI,
            displayName = "Gemini 2.5 Flash",
            capabilities = ModelCapabilities(
                supportsStreaming = true,
                supportsVision = true,
                supportsPdfInput = true,
                supportsAudioInput = true,
                supportsVideoInput = true,
            ),
        )

        var capturedBody = ""
        val client = mockHttpClient { req, body ->
            capturedBody = body
            sseResponse(
                req,
                "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"Gemini multimodal OK\"}]},\"finishReason\":\"STOP\"}]}\n\n",
            )
        }
        val provider = GeminiProvider(vault, client, Dispatchers.Unconfined)
        val chunks = provider.streamChat(
            profile = profile,
            model = model,
            messages = listOf(
                ChatMessage(
                    id = "u1",
                    conversationId = "c1",
                    role = MessageRole.USER,
                    content = "",
                    parts = listOf(imageRef(), pdfRef(), audioRef(), videoRef()),
                ),
            ),
        ).toList()

        assertEquals("Gemini multimodal OK", chunks.joinToString("") { it.deltaText })
        assertTrue(capturedBody.contains("\"inlineData\""))
        assertTrue(capturedBody.contains("\"mimeType\":\"image/jpeg\""))
        assertTrue(capturedBody.contains("\"mimeType\":\"application/pdf\""))
        assertTrue(capturedBody.contains("\"mimeType\":\"audio/wav\""))
        assertTrue(capturedBody.contains("\"mimeType\":\"video/mp4\""))
    }

    // -------------------------------------------------------------------------
    // 5. Ollama (Local)
    // -------------------------------------------------------------------------

    @Test
    fun ollama_routesNativeImagesToVisionModelsAndTextToTextModelsAndRejectsImageOnTextOnly() = runTest {
        val profile = ProviderProfile(
            id = "ollama_att",
            providerType = ProviderType.OLLAMA,
            displayName = "Ollama Local",
            baseUrl = "http://192.168.1.50:11434",
            defaultModelId = "llava:latest",
            requiresApiKey = false,
        )

        var capturedBody = ""
        val client = mockHttpClient { req, body ->
            capturedBody = body
            jsonResponse(
                req,
                "{\"model\":\"llava:latest\",\"message\":{\"role\":\"assistant\",\"content\":\"Ollama saw it.\"},\"done\":true}\n",
            )
        }
        val provider = OllamaProvider(InMemoryDevCredentialVault(), client, Dispatchers.Unconfined)

        val visionModel = ModelInfo(
            id = "llava:latest",
            providerProfileId = profile.id,
            providerType = ProviderType.OLLAMA,
            displayName = "llava:latest",
            capabilities = ModelCapabilities(supportsStreaming = true, supportsVision = true),
        )
        val chunks = provider.streamChat(
            profile = profile,
            model = visionModel,
            messages = listOf(ChatMessage(id = "u1", conversationId = "c1", role = MessageRole.USER, content = "", parts = listOf(imageRef()))),
        ).toList()
        assertEquals("Ollama saw it.", chunks.joinToString("") { it.deltaText })
        assertTrue("Expected native Ollama images array", capturedBody.contains("\"images\":["))

        // Text-only Ollama model accepts extracted DOCX text, rejects raw image
        val textModel = visionModel.copy(
            id = "llama3.2:latest",
            capabilities = ModelCapabilities(supportsStreaming = true, supportsVision = false),
        )
        provider.streamChat(
            profile = profile,
            model = textModel,
            messages = listOf(ChatMessage(id = "u2", conversationId = "c1", role = MessageRole.USER, content = "", parts = listOf(docxTextRef()))),
        ).toList()
        assertTrue(capturedBody.contains("Project Plan: Launch Trayi attachments cleanly."))

        try {
            provider.streamChat(
                profile = profile,
                model = textModel,
                messages = listOf(ChatMessage(id = "u3", conversationId = "c1", role = MessageRole.USER, content = "", parts = listOf(imageRef()))),
            ).toList()
            fail("Expected UnsupportedCapability for image on text-only Ollama model")
        } catch (_: ProviderError.UnsupportedCapability) {
            // expected
        }
    }

    // -------------------------------------------------------------------------
    // 6. OpenAI-Compatible & Development Mock
    // -------------------------------------------------------------------------

    @Test
    fun openAiCompatible_supportsExtractedTextAndFailsFastOnUnsupportedBinary() = runTest {
        val vault = InMemoryDevCredentialVault()
        val alias = "vault_key_compat_att"
        vault.storeKey(alias, "sk-compat-secret-123".toCharArray())
        val profile = ProviderProfile(
            id = "compat_att",
            providerType = ProviderType.OPENAI_COMPATIBLE,
            displayName = "Custom HTTPS",
            baseUrl = "https://gateway.example.com/v1",
            defaultModelId = "custom-text-1",
            credentialRef = CredentialReference(alias, true),
        )
        val model = ModelInfo(
            id = "custom-text-1",
            providerProfileId = profile.id,
            providerType = ProviderType.OPENAI_COMPATIBLE,
            displayName = "Custom Text",
            capabilities = ModelCapabilities(supportsStreaming = true, supportsVision = false),
        )

        var capturedBody = ""
        val client = mockHttpClient { req, body ->
            capturedBody = body
            sseResponse(
                req,
                "data: {\"choices\":[{\"delta\":{\"content\":\"Compat OK\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n",
            )
        }
        val provider = OpenAiCompatibleProvider(vault, client, Dispatchers.Unconfined)

        // Extracted text from DOCX & PDF text works
        provider.streamChat(
            profile = profile,
            model = model,
            messages = listOf(ChatMessage(id = "u1", conversationId = "c1", role = MessageRole.USER, content = "", parts = listOf(docxTextRef(), pdfRef()))),
        ).toList()
        assertTrue(capturedBody.contains("Project Plan: Launch Trayi attachments cleanly."))
        assertTrue(capturedBody.contains("Q4 Revenue: $1.2M"))

        // Binary image on text-only custom endpoint fails fast
        try {
            provider.streamChat(
                profile = profile,
                model = model,
                messages = listOf(ChatMessage(id = "u2", conversationId = "c1", role = MessageRole.USER, content = "", parts = listOf(imageRef()))),
            ).toList()
            fail("Expected UnsupportedCapability for image on text-only OpenAI-compatible model")
        } catch (_: ProviderError.UnsupportedCapability) {
            // expected
        }
    }

    @Test
    fun developmentMockProvider_reportsSimulatedAttachmentInspectionClearly() = runTest {
        val mockProvider = DevelopmentMockProvider()
        val profile = DevelopmentMockProvider.defaultProfile()
        val model = mockProvider.discoverModels(profile).getOrThrow().first()

        val text = mockProvider.streamChat(
            profile = profile,
            model = model,
            messages = listOf(
                ChatMessage(
                    id = "u1",
                    conversationId = "c1",
                    role = MessageRole.USER,
                    content = "",
                    parts = listOf(docxTextRef(), imageRef()),
                ),
            ),
        ).toList().joinToString("") { it.deltaText }

        assertNotNull(text)
        assertTrue(text.contains("Development Mock", ignoreCase = true))
        assertTrue(text.contains("plan.docx"))
        assertTrue(text.contains("photo.jpg"))
    }
}
