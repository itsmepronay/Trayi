package com.onlinesimpletools

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.onlinesimpletools.trayi.ai.contracts.ChatChunk
import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.ChatProvider
import com.onlinesimpletools.trayi.ai.contracts.ConnectionTestResult
import com.onlinesimpletools.trayi.ai.contracts.GenerationConfig
import com.onlinesimpletools.trayi.ai.contracts.ModelCapabilities
import com.onlinesimpletools.trayi.ai.contracts.ModelInfo
import com.onlinesimpletools.trayi.ai.contracts.ProviderError
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.ai.providers.openrouter.OpenRouterProvider
import com.onlinesimpletools.trayi.ai.registry.ProviderRegistry
import com.onlinesimpletools.trayi.ai.contracts.InMemoryDevCredentialVault
import com.onlinesimpletools.trayi.app.TrayiViewModel
import com.onlinesimpletools.trayi.data.local.database.TrayiDatabase
import com.onlinesimpletools.trayi.data.local.repositories.RoomTrayiRepository
import com.onlinesimpletools.trayi.data.repository.InMemoryTrayiRepository
import com.onlinesimpletools.trayi.di.TrayiContainer
import com.onlinesimpletools.trayi.features.providers.ContextSizeFilter
import com.onlinesimpletools.trayi.features.providers.ModelCatalogFilter
import com.onlinesimpletools.trayi.features.providers.ModelCatalogFilterState
import com.onlinesimpletools.trayi.features.providers.PriceFilter
import com.onlinesimpletools.trayi.features.providers.PricingKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProviderScopedModelSelectionTest {

    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun roomCatalog_isolatesModelsPerProfileAndPreventsSameNameCollisions() = runTest(testDispatcher) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = TrayiDatabase.createInMemory(context)
        try {
            val repo = RoomTrayiRepository(database, ioDispatcher = testDispatcher)
            repo.initialize()

            val openAiId = "profile_openai_blueprint"
            val customId = "profile_openai_compatible_default"
            val anthropicId = "profile_anthropic_blueprint"
            val openRouterId = "profile_openrouter_blueprint"

            // Both OpenAI native and Custom OpenAI-Compatible expose "gpt-4o-mini"
            // Plus defensively attempt to pass a foreign-profile model into OpenAI replaceModelsForProfile
            repo.replaceModelsForProfile(
                openAiId,
                listOf(
                    ModelInfo(
                        id = "gpt-4o-mini",
                        providerProfileId = openAiId,
                        providerType = ProviderType.OPENAI,
                        displayName = "GPT-4o mini (OpenAI Native)",
                    ),
                    ModelInfo(
                        id = "gpt-4.1-mini",
                        providerProfileId = openAiId,
                        providerType = ProviderType.OPENAI,
                        displayName = "GPT-4.1 mini",
                    ),
                    // Foreign model with mismatched profileId must be ignored by persistence boundary
                    ModelInfo(
                        id = "anthropic/claude-3.5-sonnet",
                        providerProfileId = openRouterId,
                        providerType = ProviderType.OPENROUTER,
                        displayName = "Foreign OpenRouter Model",
                    ),
                ),
            )
            repo.replaceModelsForProfile(
                customId,
                listOf(
                    ModelInfo(
                        id = "gpt-4o-mini",
                        providerProfileId = customId,
                        providerType = ProviderType.OPENAI_COMPATIBLE,
                        displayName = "GPT-4o mini (Custom Gateway)",
                    ),
                ),
            )
            repo.replaceModelsForProfile(
                anthropicId,
                listOf(
                    ModelInfo(
                        id = "claude-sonnet-4-5",
                        providerProfileId = anthropicId,
                        providerType = ProviderType.ANTHROPIC,
                        displayName = "Claude Sonnet 4.5",
                    ),
                ),
            )
            repo.replaceModelsForProfile(
                openRouterId,
                listOf(
                    ModelInfo(
                        id = "openai/gpt-4o-mini",
                        providerProfileId = openRouterId,
                        providerType = ProviderType.OPENROUTER,
                        displayName = "OpenAI: GPT-4o mini (via OpenRouter)",
                    ),
                    ModelInfo(
                        id = "anthropic/claude-3.5-sonnet",
                        providerProfileId = openRouterId,
                        providerType = ProviderType.OPENROUTER,
                        displayName = "Anthropic: Claude 3.5 Sonnet (via OpenRouter)",
                    ),
                ),
            )

            val openAiModels = repo.observeModelsForProfile(openAiId).first()
            val customModels = repo.observeModelsForProfile(customId).first()
            val anthropicModels = repo.observeModelsForProfile(anthropicId).first()
            val openRouterModels = repo.observeModelsForProfile(openRouterId).first()

            assertEquals(setOf("gpt-4o-mini", "gpt-4.1-mini"), openAiModels.map { it.id }.toSet())
            assertTrue(openAiModels.all { it.providerProfileId == openAiId && it.providerType == ProviderType.OPENAI })
            assertEquals("GPT-4o mini (OpenAI Native)", openAiModels.first { it.id == "gpt-4o-mini" }.displayName)

            assertEquals(listOf("gpt-4o-mini"), customModels.map { it.id })
            assertEquals("GPT-4o mini (Custom Gateway)", customModels.first().displayName)
            assertEquals(ProviderType.OPENAI_COMPATIBLE, customModels.first().providerType)

            assertEquals(listOf("claude-sonnet-4-5"), anthropicModels.map { it.id })
            assertEquals(setOf("openai/gpt-4o-mini", "anthropic/claude-3.5-sonnet"), openRouterModels.map { it.id }.toSet())
        } finally {
            database.close()
        }
    }

    @Test
    fun viewModel_switchingProvidersUpdatesSelectedModelSafelyAndBlocksCrossProviderModels() = runTest(testDispatcher) {
        val repo = InMemoryTrayiRepository()
        val fakeOpenAi = StubDiscoveryProvider(
            providerType = ProviderType.OPENAI,
            models = listOf(
                ModelInfo("gpt-4.1-mini", "profile_openai_blueprint", ProviderType.OPENAI, "GPT-4.1 mini"),
                ModelInfo("gpt-4o-mini", "profile_openai_blueprint", ProviderType.OPENAI, "GPT-4o mini"),
            ),
        )
        val fakeClaude = StubDiscoveryProvider(
            providerType = ProviderType.ANTHROPIC,
            models = listOf(
                ModelInfo("claude-sonnet-4-5", "profile_anthropic_blueprint", ProviderType.ANTHROPIC, "Claude Sonnet 4.5"),
                ModelInfo("claude-3-5-haiku-latest", "profile_anthropic_blueprint", ProviderType.ANTHROPIC, "Claude 3.5 Haiku"),
            ),
        )
        val fakeOpenRouter = StubDiscoveryProvider(
            providerType = ProviderType.OPENROUTER,
            models = (1..25).map { idx ->
                ModelInfo(
                    id = "vendor$idx/model-$idx",
                    providerProfileId = "profile_openrouter_blueprint",
                    providerType = ProviderType.OPENROUTER,
                    displayName = "OpenRouter Model $idx",
                )
            },
        )
        val registry = ProviderRegistry(listOf(fakeOpenAi, fakeClaude, fakeOpenRouter))
        val container = TrayiContainer(
            repository = repo,
            providerRegistry = registry,
        )
        val vm = TrayiViewModel(container)
        advanceUntilIdle()

        // Switch to OpenAI -> selects OpenAI's own model and scopes selectedProviderModels strictly to OpenAI
        vm.selectProvider("profile_openai_blueprint")
        advanceUntilIdle()
        assertEquals("profile_openai_blueprint", vm.uiState.value.selectedProviderProfileId)
        assertEquals("gpt-4.1-mini", vm.uiState.value.selectedModelId)
        assertEquals(2, vm.uiState.value.selectedProviderModels.size)
        assertTrue(vm.uiState.value.selectedProviderModels.all { it.providerProfileId == "profile_openai_blueprint" })

        // Switch to Anthropic -> MUST replace gpt-4.1-mini with a valid Anthropic model
        vm.selectProvider("profile_anthropic_blueprint")
        advanceUntilIdle()
        assertEquals("profile_anthropic_blueprint", vm.uiState.value.selectedProviderProfileId)
        assertNotEquals("gpt-4.1-mini", vm.uiState.value.selectedModelId)
        assertTrue(vm.uiState.value.selectedModelId in setOf("claude-sonnet-4-5", "claude-3-5-haiku-latest"))
        assertTrue(vm.uiState.value.selectedProviderModels.all { it.providerProfileId == "profile_anthropic_blueprint" })

        // Attempting to select an OpenAI-only model under Anthropic must be rejected and safely resolved
        vm.selectModel("profile_anthropic_blueprint", "gpt-4o-mini")
        advanceUntilIdle()
        assertEquals("profile_anthropic_blueprint", vm.uiState.value.selectedProviderProfileId)
        assertNotEquals("gpt-4o-mini", vm.uiState.value.selectedModelId)
        assertTrue(vm.uiState.value.selectedModelId in setOf("claude-sonnet-4-5", "claude-3-5-haiku-latest"))

        // OpenRouter keeps all 25 of its own models isolated from native OpenAI & Anthropic lists
        assertEquals(25, vm.uiState.value.modelsForProfile("profile_openrouter_blueprint").size)
        assertEquals(2, vm.uiState.value.modelsForProfile("profile_openai_blueprint").size)
        assertEquals(2, vm.uiState.value.modelsForProfile("profile_anthropic_blueprint").size)
    }

    @Test
    fun viewModel_failedRefreshPreservesCachedModelsAndSetsScopedRefreshError() = runTest(testDispatcher) {
        val repo = InMemoryTrayiRepository()
        val flakyOpenRouter = StubDiscoveryProvider(
            providerType = ProviderType.OPENROUTER,
            models = listOf(
                ModelInfo(
                    id = "openai/gpt-4o-mini",
                    providerProfileId = "profile_openrouter_blueprint",
                    providerType = ProviderType.OPENROUTER,
                    displayName = "OpenAI: GPT-4o mini",
                    description = "Discovered from OpenRouter Models API · Pricing: \$0.15/1M in · \$0.60/1M out",
                ),
                ModelInfo(
                    id = "google/gemini-2.0-flash-exp:free",
                    providerProfileId = "profile_openrouter_blueprint",
                    providerType = ProviderType.OPENROUTER,
                    displayName = "Google: Gemini 2.0 Flash (free)",
                    description = "Discovered from OpenRouter Models API · Pricing: \$0/1M tokens",
                ),
            ),
        )
        val container = TrayiContainer(
            repository = repo,
            providerRegistry = ProviderRegistry(listOf(flakyOpenRouter)),
        )
        val vm = TrayiViewModel(container)
        advanceUntilIdle()

        assertEquals(2, vm.uiState.value.modelsForProfile("profile_openrouter_blueprint").size)
        assertTrue(vm.uiState.value.modelRefreshErrors.isEmpty())

        // Now simulate network outage on refresh
        flakyOpenRouter.failNextDiscovery = ProviderError.NetworkFailure("Offline during catalog refresh")
        vm.refreshProviderModels("profile_openrouter_blueprint")
        advanceUntilIdle()

        // Cached models remain intact & usable, and error is surfaced for OpenRouter only
        assertEquals(2, vm.uiState.value.modelsForProfile("profile_openrouter_blueprint").size)
        assertTrue(
            vm.uiState.value.modelRefreshErrors["profile_openrouter_blueprint"]
                ?.contains("Offline during catalog refresh") == true,
        )
        vm.selectModel("profile_openrouter_blueprint", "google/gemini-2.0-flash-exp:free")
        advanceUntilIdle()
        assertEquals("google/gemini-2.0-flash-exp:free", vm.uiState.value.selectedModelId)

        // Retry succeeds -> error clears
        flakyOpenRouter.failNextDiscovery = null
        vm.refreshProviderModels("profile_openrouter_blueprint")
        advanceUntilIdle()
        assertFalse(vm.uiState.value.modelRefreshErrors.containsKey("profile_openrouter_blueprint"))
        assertEquals(2, vm.uiState.value.modelsForProfile("profile_openrouter_blueprint").size)
    }

    @Test
    fun openRouterFilter_searchesAndFiltersCompleteLargeCatalogAccurately() {
        // Build a 620-model OpenRouter catalog to verify responsive filtering across >500 models
        val catalog = buildList {
            add(
                ModelInfo(
                    id = "anthropic/claude-3.5-sonnet",
                    providerProfileId = "profile_openrouter_blueprint",
                    providerType = ProviderType.OPENROUTER,
                    displayName = "Anthropic: Claude 3.5 Sonnet",
                    description = "Discovered from OpenRouter Models API · Pricing: \$3.00/1M in · \$15.00/1M out",
                    capabilities = ModelCapabilities(
                        supportsVision = true,
                        supportsToolCalling = true,
                        contextWindowTokens = 200_000,
                    ),
                ),
            )
            add(
                ModelInfo(
                    id = "google/gemini-2.5-flash:free",
                    providerProfileId = "profile_openrouter_blueprint",
                    providerType = ProviderType.OPENROUTER,
                    displayName = "Google: Gemini 2.5 Flash (free)",
                    description = "Discovered from OpenRouter Models API · Pricing: \$0/1M tokens",
                    capabilities = ModelCapabilities(
                        supportsVision = true,
                        supportsToolCalling = false,
                        contextWindowTokens = 1_000_000,
                    ),
                ),
            )
            add(
                ModelInfo(
                    id = "openai/gpt-4o-mini",
                    providerProfileId = "profile_openrouter_blueprint",
                    providerType = ProviderType.OPENROUTER,
                    displayName = "OpenAI: GPT-4o mini",
                    description = "Discovered from OpenRouter Models API · Pricing: \$0.15/1M in · \$0.60/1M out",
                    capabilities = ModelCapabilities(
                        supportsVision = true,
                        supportsToolCalling = true,
                        contextWindowTokens = 128_000,
                    ),
                ),
            )
            add(
                ModelInfo(
                    id = "deepseek/deepseek-r1:free",
                    providerProfileId = "profile_openrouter_blueprint",
                    providerType = ProviderType.OPENROUTER,
                    displayName = "DeepSeek: R1 (free)",
                    description = "Discovered from OpenRouter Models API · Pricing: \$0/1M tokens",
                    capabilities = ModelCapabilities(
                        supportsVision = false,
                        supportsToolCalling = false,
                        contextWindowTokens = 64_000,
                    ),
                ),
            )
            for (i in 1..616) {
                val vendor = if (i % 2 == 0) "meta-llama" else "mistralai"
                add(
                    ModelInfo(
                        id = "$vendor/model-variant-$i",
                        providerProfileId = "profile_openrouter_blueprint",
                        providerType = ProviderType.OPENROUTER,
                        displayName = "Synthetic Model Variant $i",
                        description = "Discovered from OpenRouter Models API · Pricing: \$0.20/1M in · \$0.40/1M out",
                        capabilities = ModelCapabilities(
                            supportsVision = false,
                            supportsToolCalling = (i % 10 == 0),
                            contextWindowTokens = 32_768,
                        ),
                    ),
                )
            }
        }

        assertEquals(620, catalog.size)

        val facets = ModelCatalogFilter.computeFacets(ProviderType.OPENROUTER, catalog)
        assertTrue(facets.hasFreeModels)
        assertTrue(facets.hasPaidModels)
        assertTrue(facets.hasVisionModels)
        assertTrue(facets.hasToolModels)
        assertEquals(
            listOf(ContextSizeFilter.CONTEXT_32K, ContextSizeFilter.CONTEXT_128K, ContextSizeFilter.CONTEXT_200K),
            facets.availableContextFilters,
        )
        assertTrue(facets.upstreamProviders.any { it.slug == "anthropic" && it.label == "Anthropic" })
        assertTrue(facets.upstreamProviders.any { it.slug == "meta-llama" && it.count == 308 })

        // Search by ID slug at the very end of the 620-model catalog
        val byId = ModelCatalogFilter.filterModels(
            ProviderType.OPENROUTER,
            catalog,
            ModelCatalogFilterState(query = "model-variant-616"),
        )
        assertEquals(listOf("meta-llama/model-variant-616"), byId.map { it.id })

        // Search by display name
        val byName = ModelCatalogFilter.filterModels(
            ProviderType.OPENROUTER,
            catalog,
            ModelCatalogFilterState(query = "claude 3.5"),
        )
        assertEquals(listOf("anthropic/claude-3.5-sonnet"), byName.map { it.id })

        // Filter Free + Vision
        val freeVision = ModelCatalogFilter.filterModels(
            ProviderType.OPENROUTER,
            catalog,
            ModelCatalogFilterState(priceFilter = PriceFilter.FREE, requireVision = true),
        )
        assertEquals(listOf("google/gemini-2.5-flash:free"), freeVision.map { it.id })

        // Filter Paid + 200k+ context + Tools
        val paidLargeTools = ModelCatalogFilter.filterModels(
            ProviderType.OPENROUTER,
            catalog,
            ModelCatalogFilterState(
                priceFilter = PriceFilter.PAID,
                contextSizeFilter = ContextSizeFilter.CONTEXT_200K,
                requireTools = true,
            ),
        )
        assertEquals(listOf("anthropic/claude-3.5-sonnet"), paidLargeTools.map { it.id })

        // Filter by upstream provider = deepseek
        val deepseekOnly = ModelCatalogFilter.filterModels(
            ProviderType.OPENROUTER,
            catalog,
            ModelCatalogFilterState(upstreamProvider = "deepseek"),
        )
        assertEquals(listOf("deepseek/deepseek-r1:free"), deepseekOnly.map { it.id })

        // Native OpenAI models without pricing/context metadata do not invent bogus facets
        val plainOpenAi = listOf(
            ModelInfo("gpt-4.1-mini", "profile_openai_blueprint", ProviderType.OPENAI, "gpt-4.1-mini"),
        )
        assertEquals(PricingKind.UNKNOWN, ModelCatalogFilter.parsePricingKind(plainOpenAi.first()))
        val plainFacets = ModelCatalogFilter.computeFacets(ProviderType.OPENAI, plainOpenAi)
        assertFalse(plainFacets.hasPricingMetadata)
        assertTrue(plainFacets.upstreamProviders.isEmpty())
        assertTrue(plainFacets.availableContextFilters.isEmpty())
    }

    @Test
    fun openRouterProvider_doesNotArbitrarilyTruncateCatalogBeyond500Models() = runTest {
        val vault = InMemoryDevCredentialVault()
        val keyChars = "sk-or-v1-testkey1234567890abcdef".toCharArray()
        vault.storeKey("vault_or_full", keyChars)
        keyChars.fill('\u0000')

        val profile = ProviderProfile(
            id = "profile_or_full",
            displayName = "OpenRouter",
            providerType = ProviderType.OPENROUTER,
            baseUrl = "https://openrouter.ai/api/v1",
            credentialRef = com.onlinesimpletools.trayi.ai.contracts.CredentialReference("vault_or_full", true, "sk-or••••cdef"),
            defaultModelId = "openrouter/auto",
        )

        val modelsJson = buildString {
            append("""{"data":[""")
            for (i in 1..540) {
                if (i > 1) append(',')
                append("""{"id":"vendor/model-$i","name":"Vendor Model $i","context_length":65536}""")
            }
            append("]}")
        }

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(modelsJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val provider = OpenRouterProvider(vault, client, Dispatchers.Unconfined)
        val result = provider.discoverModels(profile)
        assertTrue(result.isSuccess)
        val discovered = result.getOrThrow()
        // 540 discovered + 1 configured default "openrouter/auto" = 541 (must NOT be truncated at 500)
        assertEquals(541, discovered.size)
        assertTrue(discovered.any { it.id == "vendor/model-540" })
    }

    private class StubDiscoveryProvider(
        override val providerType: ProviderType,
        var models: List<ModelInfo>,
        var failNextDiscovery: Throwable? = null,
    ) : ChatProvider {
        override val displayName: String = providerType.displayName
        override val isDevelopmentMock: Boolean = false

        override suspend fun discoverModels(profile: ProviderProfile): Result<List<ModelInfo>> {
            failNextDiscovery?.let { return Result.failure(it) }
            return Result.success(models)
        }

        override fun streamChat(
            profile: ProviderProfile,
            model: ModelInfo,
            messages: List<ChatMessage>,
            config: GenerationConfig,
        ): Flow<ChatChunk> = flowOf(ChatChunk("ok", isFinal = true, finishReason = "stop"))

        override suspend fun testConnection(profile: ProviderProfile): ConnectionTestResult =
            ConnectionTestResult(true, "Connected", "Stub connection ok")
    }
}
