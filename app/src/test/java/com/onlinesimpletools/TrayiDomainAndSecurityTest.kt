package com.onlinesimpletools

import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.InMemoryDevCredentialVault
import com.onlinesimpletools.trayi.ai.contracts.MessageRole
import com.onlinesimpletools.trayi.ai.contracts.ProviderError
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.ai.providers.mock.DevelopmentMockProvider
import com.onlinesimpletools.trayi.ai.registry.ProviderRegistry
import com.onlinesimpletools.trayi.core.security.EndpointValidator
import com.onlinesimpletools.trayi.data.repository.InMemoryTrayiRepository
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrayiDomainAndSecurityTest {

    @Test
    fun endpointValidator_rejectsHttpAndPrivateHostsForRemoteProviders() {
        val httpResult = EndpointValidator.validateEndpointUrl(
            "http://api.openai.com/v1",
            ProviderType.OPENAI_COMPATIBLE,
        )
        assertFalse(httpResult.isValid)

        val loopbackResult = EndpointValidator.validateEndpointUrl(
            "https://127.0.0.1:8080/v1",
            ProviderType.OPENAI_COMPATIBLE,
        )
        assertFalse(loopbackResult.isValid)

        val metadataResult = EndpointValidator.validateEndpointUrl(
            "https://169.254.169.254/latest/meta-data",
            ProviderType.OPENAI_COMPATIBLE,
        )
        assertFalse(metadataResult.isValid)

        val privateLanResult = EndpointValidator.validateEndpointUrl(
            "https://192.168.1.50/v1",
            ProviderType.OPENAI_COMPATIBLE,
        )
        assertFalse(privateLanResult.isValid)
    }

    @Test
    fun endpointValidator_rejectsEmbeddedCredentialsInUrl() {
        val result = EndpointValidator.validateEndpointUrl(
            "https://user:secretpass@api.example.com/v1",
            ProviderType.OPENAI_COMPATIBLE,
        )
        assertFalse(result.isValid)
        assertTrue(result.errorMessage.orEmpty().contains("Embedded credentials", ignoreCase = true))
    }

    @Test
    fun endpointValidator_allowsLocalOllamaWithWarning_blocksPublicHttpAndObfuscatedIps() {
        // Allowed HTTP for Ollama: loopback, private RFC1918, CGNAT, link-local, mDNS .local, IPv6 loopback/ULA/link-local
        val allowedLocalHttp = listOf(
            "http://127.0.0.1:11434" to "http://127.0.0.1:11434",
            "http://localhost:11434/" to "http://localhost:11434",
            "http://10.0.2.2:11434" to "http://10.0.2.2:11434",
            "http://192.168.1.100:11434/" to "http://192.168.1.100:11434",
            "http://172.16.0.12:11434" to "http://172.16.0.12:11434",
            "http://100.64.10.5:11434" to "http://100.64.10.5:11434",
            "http://169.254.12.34:11434" to "http://169.254.12.34:11434",
            "http://my-mac.local:11434" to "http://my-mac.local:11434",
            "http://[::1]:11434" to "http://[::1]:11434",
            "http://[fc00::1]:11434" to "http://[fc00::1]:11434",
            "http://[fd12:3456::1]:11434" to "http://[fd12:3456::1]:11434",
            "http://[fe80::1]:11434" to "http://[fe80::1]:11434",
            "http://[::ffff:192.168.1.5]:11434" to "http://[::ffff:192.168.1.5]:11434",
        )
        for ((input, expectedNormalized) in allowedLocalHttp) {
            val res = EndpointValidator.validateEndpointUrl(input, ProviderType.OLLAMA)
            assertTrue("Expected Ollama HTTP URL to be allowed: $input (${res.errorMessage})", res.isValid)
            assertEquals(expectedNormalized, res.normalizedUrl)
            assertNotNull("Expected clear local-HTTP warning for $input", res.securityWarning)
        }

        // HTTPS allowed for authenticated reverse proxies / tunnels (and no HTTP warning)
        val httpsProxy = EndpointValidator.validateEndpointUrl(
            "https://ollama.my-domain.example.com/proxy/",
            ProviderType.OLLAMA,
        )
        assertTrue(httpsProxy.isValid)
        assertEquals("https://ollama.my-domain.example.com/proxy", httpsProxy.normalizedUrl)
        assertNull(httpsProxy.securityWarning)

        // Blocked for Ollama: public HTTP hostnames, public IPv4/IPv6, unspecified, cloud metadata, obfuscated IPv4
        val blockedOllamaUrls = listOf(
            "http://ollama.public-example.com:11434",
            "http://fda.gov:11434",
            "http://myserver:11434",
            "http://8.8.8.8:11434",
            "http://0.0.0.0:11434",
            "http://169.254.169.254:11434",
            "https://169.254.169.254/api",
            "http://0177.0.0.1:11434",
            "http://0x7f000001:11434",
            "http://2130706433:11434",
            "http://127.1:11434",
            "http://[::]:11434",
            "http://[2001:4860:4860::8888]:11434",
            "http://[::ffff:8.8.8.8]:11434",
            "http://[::ffff:169.254.169.254]:11434",
            "http://[not-an-ipv6]:11434",
            "http://user:pass@127.0.0.1:11434",
        )
        for (blocked in blockedOllamaUrls) {
            val res = EndpointValidator.validateEndpointUrl(blocked, ProviderType.OLLAMA)
            assertFalse("Expected Ollama URL to be rejected: $blocked", res.isValid)
        }

        // Regression check: public HTTPS domains starting with "fc" or "fd" must NOT be misclassified as IPv6 ULA
        assertTrue(
            EndpointValidator.validateEndpointUrl("https://fda.gov/v1", ProviderType.OPENAI_COMPATIBLE).isValid,
        )
        assertTrue(
            EndpointValidator.validateEndpointUrl("https://fc.example.com/v1", ProviderType.OPENAI_COMPATIBLE).isValid,
        )

        // Redirect validation for Ollama (same-host IPv6 allowed; cross-host, cross-port, HTTPS->HTTP blocked)
        assertTrue(
            EndpointValidator.validateRedirectTarget(
                originalUrl = "http://[::1]:11434/api/tags",
                locationHeader = "/api/v2/tags",
                providerType = ProviderType.OLLAMA,
            ).allowed,
        )
        assertFalse(
            EndpointValidator.validateRedirectTarget(
                originalUrl = "http://127.0.0.1:11434/api/tags",
                locationHeader = "http://127.0.0.1:9999/api/tags",
                providerType = ProviderType.OLLAMA,
            ).allowed,
        )
        assertFalse(
            EndpointValidator.validateRedirectTarget(
                originalUrl = "https://ollama.example.com/api/tags",
                locationHeader = "http://ollama.example.com/api/tags",
                providerType = ProviderType.OLLAMA,
            ).allowed,
        )
    }

    @Test
    fun endpointValidator_validatesHeadersAndRedactsSecrets() {
        val badHeader = EndpointValidator.validateCustomHeaders(mapOf("Host" to "evil.com"))
        assertFalse(badHeader.isValid)

        val crlfHeader = EndpointValidator.validateCustomHeaders(mapOf("X-Test" to "a\r\nInjected: 1"))
        assertFalse(crlfHeader.isValid)

        val redacted = EndpointValidator.redactHeaders(
            mapOf(
                "Authorization" to "Bearer sk-1234567890abcdef",
                "X-Custom" to "safe-value",
            ),
        )
        assertEquals("[REDACTED]", redacted["Authorization"])
        assertEquals("safe-value", redacted["X-Custom"])

        val cleanedText = EndpointValidator.redactSecretsInText("Failed with key sk-abcdef1234567890")
        assertFalse(cleanedText.contains("sk-abcdef1234567890"))
    }

    @Test
    fun endpointValidator_rejectsSecretBearingCustomHeadersBeforePersistence() {
        val secretNameResult = EndpointValidator.validateCustomHeaders(
            mapOf("X-Auth-Token" to "value-123"),
        )
        assertFalse(secretNameResult.isValid)

        val secretKeyNameResult = EndpointValidator.validateCustomHeaders(
            mapOf("X-Secret-Key" to "value-123"),
        )
        assertFalse(secretKeyNameResult.isValid)

        val cookieHeaderResult = EndpointValidator.validateCustomHeaders(
            mapOf("Cookie" to "sid=abc"),
        )
        assertFalse(cookieHeaderResult.isValid)

        val secretValueResult = EndpointValidator.validateCustomHeaders(
            mapOf("X-Trace-Header" to "sk-1234567890abcdefghij"),
        )
        assertFalse(secretValueResult.isValid)

        val safeHeaderResult = EndpointValidator.validateCustomHeaders(
            mapOf("X-Organization-Id" to "org_trayi_alpha"),
        )
        assertTrue(safeHeaderResult.isValid)

        val anthropicVersionOverride = EndpointValidator.validateCustomHeaders(
            mapOf("anthropic-version" to "2023-06-01"),
        )
        assertFalse(anthropicVersionOverride.isValid)

        val anthropicBetaOverride = EndpointValidator.validateCustomHeaders(
            mapOf("anthropic-beta" to "experimental-feature"),
        )
        assertFalse(anthropicBetaOverride.isValid)

        val redactedClaudeText = EndpointValidator.redactSecretsInText(
            "Anthropic rejected key sk-ant-api03-FakeSecretValue1234567890",
        )
        assertFalse(redactedClaudeText.contains("sk-ant-api03-FakeSecretValue1234567890"))

        val redactedOpenRouterText = EndpointValidator.redactSecretsInText(
            "OpenRouter rejected key sk-or-v1-FakeOpenRouterSecretValue1234567890",
        )
        assertFalse(redactedOpenRouterText.contains("sk-or-v1-FakeOpenRouterSecretValue1234567890"))

        val openRouterSafeHeaders = EndpointValidator.validateCustomHeaders(
            mapOf(
                "HTTP-Referer" to "https://my-app.example.org",
                "X-OpenRouter-Title" to "Trayi",
            ),
        )
        assertTrue(openRouterSafeHeaders.isValid)

        // Native OpenAI optional non-secret org/project headers are permitted; sk-proj keys are blocked & redacted
        val openAiSafeHeaders = EndpointValidator.validateCustomHeaders(
            mapOf(
                "OpenAI-Organization" to "org-trayi123456",
                "OpenAI-Project" to "proj_trayi789012",
            ),
        )
        assertTrue(openAiSafeHeaders.isValid)

        val openAiSecretInHeader = EndpointValidator.validateCustomHeaders(
            mapOf("OpenAI-Organization" to "sk-proj-FakeOpenAiSecretValue1234567890"),
        )
        assertFalse(openAiSecretInHeader.isValid)

        val redactedOpenAiProjText = EndpointValidator.redactSecretsInText(
            "OpenAI rejected key sk-proj-FakeOpenAiSecretValue1234567890",
        )
        assertFalse(redactedOpenAiProjText.contains("sk-proj-FakeOpenAiSecretValue1234567890"))
    }

    @Test
    fun credentialVault_storesMasksAndWipesKeys() = runTest {
        val vault = InMemoryDevCredentialVault()
        val raw = "test_placeholder_key_value_1234".toCharArray()
        val ref = vault.storeKey("alias_test", raw)

        assertTrue(ref.hasStoredSecret)
        assertTrue(vault.hasKey("alias_test"))
        assertFalse(ref.maskedPreview.orEmpty().contains("placeholder_key"))

        vault.deleteKey("alias_test")
        assertFalse(vault.hasKey("alias_test"))
        assertNull(vault.getKeyPreview("alias_test"))
    }

    @Test
    fun developmentMockProvider_streamsChunksAndMapsErrorTriggers() = runTest {
        val mock = DevelopmentMockProvider(chunkDelayMs = 0L)
        val profile = DevelopmentMockProvider.defaultProfile()
        val model = DevelopmentMockProvider.defaultModelsFor(profile.id).first()

        val chunks = mock.streamChat(
            profile = profile,
            model = model,
            messages = listOf(
                ChatMessage(
                    id = "m1",
                    conversationId = "c1",
                    role = MessageRole.USER,
                    content = "Give me a Kotlin code example",
                ),
            ),
        ).toList()

        assertTrue(chunks.size > 5)
        assertTrue(chunks.last().isFinal)
        assertNotNull(chunks.last().usage)
        assertTrue(chunks.last().usage!!.isEstimated)

        // Verify simulated rate-limit error mapping
        var caughtError: ProviderError? = null
        try {
            mock.streamChat(
                profile = profile,
                model = model,
                messages = listOf(
                    ChatMessage(
                        id = "m2",
                        conversationId = "c1",
                        role = MessageRole.USER,
                        content = "/error rate_limit",
                    ),
                ),
            ).toList()
        } catch (e: ProviderError) {
            caughtError = e
        }
        assertTrue(caughtError is ProviderError.RateLimited)
        assertTrue(caughtError!!.isRetryable)
    }

    @Test
    fun repositoryExport_neverContainsSecretsAndPreservesHistoryOnModelSwitch() = runTest {
        val repo = InMemoryTrayiRepository()
        repo.initialize()
        val conv = repo.createConversation(
            providerProfileId = DevelopmentMockProvider.PROFILE_ID,
            modelId = "mock/trayi-fast",
            title = "Model Switch Test",
        )
        val withMsg = conv.copy(
            messages = listOf(
                ChatMessage(
                    id = "u1",
                    conversationId = conv.id,
                    role = MessageRole.USER,
                    content = "Hello Trayi",
                ),
            ),
        )
        repo.upsertConversation(withMsg)

        // Switching model keeps existing messages intact
        repo.updateConversationActiveModel(
            conversationId = conv.id,
            providerProfileId = DevelopmentMockProvider.PROFILE_ID,
            modelId = "mock/trayi-code",
        )
        val updated = repo.getConversationOnce(conv.id)!!
        assertEquals("mock/trayi-code", updated.activeModelId)
        assertEquals(1, updated.messages.size)

        val exportedJson = repo.exportConversationsSecretFreeJson()
        assertTrue(exportedJson.contains("\"containsSecrets\": false"))
        assertTrue(exportedJson.contains("Model Switch Test"))
        assertFalse(exportedJson.contains("vault_key_"))
    }

    @Test
    fun providerRegistry_resolvesMockAndPendingAdaptersCleanly() {
        val registry = ProviderRegistry(listOf(DevelopmentMockProvider(chunkDelayMs = 0L)))
        assertTrue(registry.isAdapterRegistered(ProviderType.DEVELOPMENT_MOCK))
        assertFalse(registry.isAdapterRegistered(ProviderType.ANTHROPIC))

        val mockProfile = DevelopmentMockProvider.defaultProfile()
        assertTrue(registry.resolve(mockProfile).isDevelopmentMock)

        // Verify default DI container registers Mock, Native OpenAI, OpenAI-Compatible, Gemini, Claude, OpenRouter, and Ollama
        val container = com.onlinesimpletools.trayi.di.TrayiContainer()
        assertTrue(container.providerRegistry.isAdapterRegistered(ProviderType.DEVELOPMENT_MOCK))
        assertTrue(container.providerRegistry.isAdapterRegistered(ProviderType.OPENAI))
        assertTrue(container.providerRegistry.isAdapterRegistered(ProviderType.OPENAI_COMPATIBLE))
        assertTrue(container.providerRegistry.isAdapterRegistered(ProviderType.GEMINI))
        assertTrue(container.providerRegistry.isAdapterRegistered(ProviderType.ANTHROPIC))
        assertTrue(container.providerRegistry.isAdapterRegistered(ProviderType.OPENROUTER))
        assertTrue(container.providerRegistry.isAdapterRegistered(ProviderType.OLLAMA))
    }
}
