package com.onlinesimpletools

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.onlinesimpletools.trayi.ai.contracts.ChatChunk
import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.ChatProvider
import com.onlinesimpletools.trayi.ai.contracts.ConnectionTestResult
import com.onlinesimpletools.trayi.ai.contracts.GenerationConfig
import com.onlinesimpletools.trayi.ai.contracts.InMemoryDevCredentialVault
import com.onlinesimpletools.trayi.ai.contracts.ModelCapabilities
import com.onlinesimpletools.trayi.ai.contracts.ModelInfo
import com.onlinesimpletools.trayi.ai.contracts.ProviderError
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.ai.providers.openai_compatible.OpenAiCompatibleProvider
import com.onlinesimpletools.trayi.ai.registry.ProviderRegistry
import com.onlinesimpletools.trayi.app.TrayiApp
import com.onlinesimpletools.trayi.app.TrayiViewModel
import com.onlinesimpletools.trayi.data.local.database.TrayiDatabase
import com.onlinesimpletools.trayi.data.local.repositories.RoomTrayiRepository
import com.onlinesimpletools.trayi.di.TrayiContainer
import com.onlinesimpletools.ui.theme.TrayiTheme
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProviderScopedModelPickerUiTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun modelsScreen_keepsProvidersSeparateFromModelSelectionAndIsolatesPerProvider() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = TrayiDatabase.createInMemory(context)
        try {
            val openAiAdapter = FakeCatalogProvider(
                providerType = ProviderType.OPENAI,
                models = listOf(
                    ModelInfo("gpt-4.1-mini", "profile_openai_blueprint", ProviderType.OPENAI, "GPT-4.1 mini"),
                    ModelInfo("gpt-4o-mini", "profile_openai_blueprint", ProviderType.OPENAI, "GPT-4o mini"),
                ),
            )
            val claudeAdapter = FakeCatalogProvider(
                providerType = ProviderType.ANTHROPIC,
                models = listOf(
                    ModelInfo("claude-sonnet-4-5", "profile_anthropic_blueprint", ProviderType.ANTHROPIC, "Claude Sonnet 4.5"),
                ),
            )
            val openRouterAdapter = FakeCatalogProvider(
                providerType = ProviderType.OPENROUTER,
                models = buildList {
                    add(
                        ModelInfo(
                            id = "anthropic/claude-3.5-sonnet",
                            providerProfileId = "profile_openrouter_blueprint",
                            providerType = ProviderType.OPENROUTER,
                            displayName = "Anthropic: Claude 3.5 Sonnet",
                            description = "Discovered from OpenRouter Models API · Pricing: \$3.00/1M in · \$15.00/1M out",
                            capabilities = ModelCapabilities(supportsVision = true, supportsToolCalling = true, contextWindowTokens = 200_000),
                        ),
                    )
                    add(
                        ModelInfo(
                            id = "google/gemini-2.5-flash:free",
                            providerProfileId = "profile_openrouter_blueprint",
                            providerType = ProviderType.OPENROUTER,
                            displayName = "Google: Gemini 2.5 Flash (free)",
                            description = "Discovered from OpenRouter Models API · Pricing: \$0/1M tokens",
                            capabilities = ModelCapabilities(supportsVision = true, contextWindowTokens = 1_000_000),
                        ),
                    )
                    for (i in 1..40) {
                        add(
                            ModelInfo(
                                id = "meta-llama/llama-3-$i",
                                providerProfileId = "profile_openrouter_blueprint",
                                providerType = ProviderType.OPENROUTER,
                                displayName = "Meta Llama 3 Variant $i",
                                description = "Discovered from OpenRouter Models API · Pricing: \$0.10/1M in · \$0.20/1M out",
                                capabilities = ModelCapabilities(contextWindowTokens = 128_000),
                            ),
                        )
                    }
                },
            )

            val viewModelStore = ViewModelStore()
            val container = TrayiContainer(
                repository = RoomTrayiRepository(database),
                providerRegistry = ProviderRegistry(listOf(openAiAdapter, claudeAdapter, openRouterAdapter)),
            )
            val viewModel = ViewModelProvider(viewModelStore, TrayiViewModel.factory(container))[TrayiViewModel::class.java]
            try {
                composeTestRule.setContent {
                    TrayiTheme {
                        TrayiApp(viewModel = viewModel)
                    }
                }
            composeTestRule.waitForIdle()

            // Wait for Room seeding and catalog discovery
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.modelsForProfile("profile_openrouter_blueprint").size == 42 &&
                    viewModel.uiState.value.modelsForProfile("profile_openai_blueprint").size == 2 &&
                    viewModel.uiState.value.modelsForProfile("profile_anthropic_blueprint").size == 1
            }

            // Navigate to Models screen (starts in Providers management mode — NO combined OpenRouter model dump)
            composeTestRule.onNodeWithTag("nav_item_models").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("models_providers_list").assertIsDisplayed()
            composeTestRule.onNodeWithTag("picker_model_profile_openrouter_blueprint_anthropic/claude-3.5-sonnet")
                .assertDoesNotExist()

            // Tap "Select Model" mode -> select OpenAI provider chip -> ONLY OpenAI models appear
            composeTestRule.onNodeWithTag("models_mode_select").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("picker_provider_row")
                .performScrollToNode(hasTestTag("picker_provider_chip_profile_openai_blueprint"))
            composeTestRule.onNodeWithTag("picker_provider_chip_profile_openai_blueprint").performClick()
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("picker_model_profile_openai_blueprint_gpt-4.1-mini").assertIsDisplayed()
            composeTestRule.onNodeWithTag("picker_model_profile_anthropic_blueprint_claude-sonnet-4-5")
                .assertDoesNotExist()
            composeTestRule.onNodeWithTag("picker_model_profile_openrouter_blueprint_anthropic/claude-3.5-sonnet")
                .assertDoesNotExist()

            // Switch to Anthropic chip -> ONLY Anthropic models appear
            composeTestRule.onNodeWithTag("picker_provider_row")
                .performScrollToNode(hasTestTag("picker_provider_chip_profile_anthropic_blueprint"))
            composeTestRule.onNodeWithTag("picker_provider_chip_profile_anthropic_blueprint").performClick()
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("picker_model_profile_anthropic_blueprint_claude-sonnet-4-5").assertIsDisplayed()
            composeTestRule.onNodeWithTag("picker_model_profile_openai_blueprint_gpt-4.1-mini")
                .assertDoesNotExist()

            // Switch to OpenRouter chip -> search + filter Free works across the 42-model catalog
            composeTestRule.onNodeWithTag("picker_provider_row")
                .performScrollToNode(hasTestTag("picker_provider_chip_profile_openrouter_blueprint"))
            composeTestRule.onNodeWithTag("picker_provider_chip_profile_openrouter_blueprint").performClick()
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("model_picker_search_input").assertIsDisplayed()
            composeTestRule.onNodeWithTag("filter_price_free").performClick()
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("model_picker_lazy_list")
                .performScrollToNode(hasTestTag("picker_model_profile_openrouter_blueprint_google/gemini-2.5-flash:free"))
            composeTestRule.onNodeWithTag("picker_model_profile_openrouter_blueprint_google/gemini-2.5-flash:free")
                .assertIsDisplayed()
            composeTestRule.onNodeWithTag("picker_model_profile_openrouter_blueprint_anthropic/claude-3.5-sonnet")
                .assertDoesNotExist()

            // Clear filters and search by specific model ID
            composeTestRule.onNodeWithTag("model_picker_lazy_list")
                .performScrollToNode(hasTestTag("model_picker_clear_filters"))
            composeTestRule.onNodeWithTag("model_picker_clear_filters").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("model_picker_lazy_list")
                .performScrollToNode(hasTestTag("model_picker_search_input"))
            composeTestRule.onNodeWithTag("model_picker_search_input").performTextInput("llama-3-40")
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("model_picker_lazy_list")
                .performScrollToNode(hasTestTag("picker_model_profile_openrouter_blueprint_meta-llama/llama-3-40"))
            composeTestRule.onNodeWithTag("picker_model_profile_openrouter_blueprint_meta-llama/llama-3-40")
                .assertIsDisplayed()
                .performClick()
            composeTestRule.waitForIdle()

            // Single source of truth updated to OpenRouter + meta-llama/llama-3-40
            assertEquals("profile_openrouter_blueprint", viewModel.uiState.value.selectedProviderProfileId)
            assertEquals("meta-llama/llama-3-40", viewModel.uiState.value.selectedModelId)

            // Failed refresh displays inline error + retry while keeping cached model visible
            openRouterAdapter.failNext = ProviderError.NetworkFailure("Temporary outage")
            composeTestRule.onNodeWithTag("model_picker_lazy_list")
                .performScrollToNode(hasTestTag("picker_refresh_models_button"))
            composeTestRule.onNodeWithTag("picker_refresh_models_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.modelRefreshErrors["profile_openrouter_blueprint"] != null
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("model_picker_lazy_list")
                .performScrollToNode(hasTestTag("model_picker_error"))
            composeTestRule.onNodeWithTag("model_picker_error").assertIsDisplayed()
            composeTestRule.onNodeWithTag("model_picker_retry_button").assertIsDisplayed()
            composeTestRule.onNodeWithTag("model_picker_lazy_list")
                .performScrollToNode(hasTestTag("picker_model_profile_openrouter_blueprint_meta-llama/llama-3-40"))
            composeTestRule.onNodeWithTag("picker_model_profile_openrouter_blueprint_meta-llama/llama-3-40")
                .assertIsDisplayed()
            } finally {
                viewModelStore.clear()
                ShadowLooper.idleMainLooper()
            }
        } finally {
            database.close()
        }
    }

    @Test
    fun chatModelSelectorSheet_isProviderScopedAndLazy() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = TrayiDatabase.createInMemory(context)
        try {
            val openAiAdapter = FakeCatalogProvider(
                providerType = ProviderType.OPENAI,
                models = listOf(
                    ModelInfo("gpt-4.1-mini", "profile_openai_blueprint", ProviderType.OPENAI, "GPT-4.1 mini"),
                ),
            )
            val claudeAdapter = FakeCatalogProvider(
                providerType = ProviderType.ANTHROPIC,
                models = listOf(
                    ModelInfo("claude-sonnet-4-5", "profile_anthropic_blueprint", ProviderType.ANTHROPIC, "Claude Sonnet 4.5"),
                ),
            )
            val viewModelStore = ViewModelStore()
            val container = TrayiContainer(
                repository = RoomTrayiRepository(database),
                providerRegistry = ProviderRegistry(listOf(openAiAdapter, claudeAdapter)),
            )
            val viewModel = ViewModelProvider(viewModelStore, TrayiViewModel.factory(container))[TrayiViewModel::class.java]
            try {
                composeTestRule.setContent {
                    TrayiTheme {
                        TrayiApp(viewModel = viewModel)
                    }
                }
            composeTestRule.waitForIdle()

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.modelsForProfile("profile_openai_blueprint").isNotEmpty() &&
                    viewModel.uiState.value.modelsForProfile("profile_anthropic_blueprint").isNotEmpty()
            }

            // Open Chat's model selector bottom sheet
            composeTestRule.onNodeWithTag("model_selector_chip").performClick()
            composeTestRule.waitForIdle()

            // Starts scoped to active GA provider (OpenAI), NOT showing Anthropic models until Anthropic chip is tapped
            composeTestRule.onNodeWithTag("picker_provider_row").assertIsDisplayed()
            composeTestRule.onNodeWithTag("picker_model_profile_openai_blueprint_gpt-4.1-mini")
                .assertIsDisplayed()
            composeTestRule.onNodeWithTag("picker_model_profile_anthropic_blueprint_claude-sonnet-4-5")
                .assertDoesNotExist()

            // Switch to Anthropic chip inside the Chat picker sheet and pick claude-sonnet-4-5
            composeTestRule.onNodeWithTag("picker_provider_row")
                .performScrollToNode(hasTestTag("picker_provider_chip_profile_anthropic_blueprint"))
            composeTestRule.onNodeWithTag("picker_provider_chip_profile_anthropic_blueprint").performClick()
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("picker_model_profile_anthropic_blueprint_claude-sonnet-4-5")
                .assertIsDisplayed()
                .performClick()
            composeTestRule.waitForIdle()

            assertEquals("profile_anthropic_blueprint", viewModel.uiState.value.selectedProviderProfileId)
            assertEquals("claude-sonnet-4-5", viewModel.uiState.value.selectedModelId)
            } finally {
                viewModelStore.clear()
                ShadowLooper.idleMainLooper()
            }
        } finally {
            database.close()
        }
    }

    @Test
    fun customOpenAiCompatibleGroqProfile_rendersModels11CountAndAllElevenSelectableInUi() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = TrayiDatabase.createInMemory(context)
        try {
            val groqIds = listOf(
                "llama-3.1-8b-instant",
                "llama-3.3-70b-versatile",
                "meta-llama/llama-4-scout-17b-16e-instruct",
                "meta-llama/llama-guard-4-12b",
                "moonshotai/kimi-k2-instruct",
                "openai/gpt-oss-120b",
                "openai/gpt-oss-20b",
                "qwen/qwen3-32b",
                "whisper-large-v3",
                "whisper-large-v3-turbo",
                "allam-2-7b",
            )
            val groqJson = buildString {
                append("""{"object":"list","data":[""")
                groqIds.forEachIndexed { idx, id ->
                    if (idx > 0) append(',')
                    append("""{"id":"$id","object":"model","owned_by":"Groq","context_window":131072}""")
                }
                append("""]}""")
            }
            val mockClient = OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor { chain ->
                    val req = chain.request()
                    assertEquals("https://api.groq.com/openai/v1/models", req.url.toString())
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .header("Content-Type", "application/json")
                        .body(groqJson.toResponseBody("application/json".toMediaType()))
                        .build()
                }
                .build()

            val vault = InMemoryDevCredentialVault()
            val compatProvider = OpenAiCompatibleProvider(vault, mockClient)
            val viewModelStore = ViewModelStore()
            val container = TrayiContainer(
                repository = RoomTrayiRepository(database),
                credentialVault = vault,
                httpClient = mockClient,
                providerRegistry = ProviderRegistry(listOf(compatProvider)),
            )
            val viewModel = ViewModelProvider(viewModelStore, TrayiViewModel.factory(container))[TrayiViewModel::class.java]
            try {
                composeTestRule.setContent {
                    TrayiTheme {
                        TrayiApp(viewModel = viewModel)
                    }
                }
                composeTestRule.waitForIdle()

                val err = viewModel.saveProviderProfile(
                    existingId = "profile_openai_compatible_default",
                    displayName = "Groq",
                    providerType = ProviderType.OPENAI_COMPATIBLE,
                    baseUrl = "https://api.groq.com/openai/v1",
                    defaultModelId = "custom-model",
                    rawApiKey = "gsk_fake_ui_test_key_1234567890",
                    requiresApiKey = true,
                )
                assertEquals(null, err)

                composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                    ShadowLooper.idleMainLooper()
                    viewModel.uiState.value.modelsForProfile("profile_openai_compatible_default").size == 11
                }

                // Navigate to Models & Providers and test connection
                composeTestRule.onNodeWithTag("nav_item_models").performClick()
                composeTestRule.waitForIdle()

                composeTestRule.onNodeWithTag("models_providers_list")
                    .performScrollToNode(hasTestTag("test_connection_profile_openai_compatible_default"))
                composeTestRule.onNodeWithTag("test_connection_profile_openai_compatible_default").performClick()
                composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                    ShadowLooper.idleMainLooper()
                    viewModel.uiState.value.connectionTestResults["profile_openai_compatible_default"] != null
                }
                composeTestRule.waitForIdle()

                // Advance clock so any transient "Saved Groq profile" snackbar dismisses before tapping bottom buttons
                composeTestRule.mainClock.advanceTimeBy(5_000L)
                composeTestRule.waitForIdle()

                composeTestRule.onNodeWithTag("models_providers_list")
                    .performScrollToNode(hasTestTag("browse_models_profile_openai_compatible_default"))
                composeTestRule.waitForIdle()
                composeTestRule.onNodeWithText("Models (11)").assertIsDisplayed()
                assertTrue(
                    viewModel.uiState.value.connectionTestResults["profile_openai_compatible_default"]
                        ?.detail
                        ?.contains("11 model(s)") == true,
                )

                // Open the Groq-scoped model browser and verify the 11th model is displayed and selectable
                composeTestRule.onNodeWithTag("browse_models_profile_openai_compatible_default")
                    .performClick()
                composeTestRule.waitForIdle()
                composeTestRule.onNodeWithTag("models_scoped_browser").assertIsDisplayed()

                composeTestRule.onNodeWithTag("model_picker_lazy_list")
                    .performScrollToNode(hasTestTag("picker_model_profile_openai_compatible_default_allam-2-7b"))
                composeTestRule.onNodeWithTag("picker_model_profile_openai_compatible_default_allam-2-7b")
                    .assertIsDisplayed()
                    .performClick()
                composeTestRule.waitForIdle()

                assertEquals("profile_openai_compatible_default", viewModel.uiState.value.selectedProviderProfileId)
                assertEquals("allam-2-7b", viewModel.uiState.value.selectedModelId)
            } finally {
                viewModelStore.clear()
                ShadowLooper.idleMainLooper()
            }
        } finally {
            database.close()
        }
    }

    private class FakeCatalogProvider(
        override val providerType: ProviderType,
        val models: List<ModelInfo>,
        var failNext: Throwable? = null,
    ) : ChatProvider {
        override val displayName: String = providerType.displayName
        override val isDevelopmentMock: Boolean = false

        override suspend fun discoverModels(profile: ProviderProfile): Result<List<ModelInfo>> {
            failNext?.let { return Result.failure(it) }
            return Result.success(models)
        }

        override fun streamChat(
            profile: ProviderProfile,
            model: ModelInfo,
            messages: List<ChatMessage>,
            config: GenerationConfig,
        ): Flow<ChatChunk> = flowOf(ChatChunk("ok", isFinal = true, finishReason = "stop"))

        override suspend fun testConnection(profile: ProviderProfile): ConnectionTestResult =
            ConnectionTestResult(true, "Connected", "Fake connection ok")
    }
}
