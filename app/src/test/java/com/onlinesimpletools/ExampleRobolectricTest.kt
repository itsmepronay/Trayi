package com.onlinesimpletools

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.onlinesimpletools.trayi.app.TrayiApp
import com.onlinesimpletools.trayi.app.TrayiViewModel
import com.onlinesimpletools.trayi.data.local.database.TrayiDatabase
import com.onlinesimpletools.trayi.data.local.repositories.RoomTrayiRepository
import com.onlinesimpletools.trayi.di.TrayiContainer
import com.onlinesimpletools.ui.theme.TrayiTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun appName_isTrayi() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("Trayi", appName)
    }

    @Test
    fun navigationBetweenCoreScreens_rendersAllFourDestinations() {
        val viewModel = TrayiViewModel(TrayiContainer())
        composeTestRule.setContent {
            TrayiTheme {
                TrayiApp(viewModel = viewModel)
            }
        }
        composeTestRule.waitForIdle()

        // Chat screen launches in clean standard mode (Developer Mode OFF by default; no dev mock banner)
        composeTestRule.onNodeWithTag("dev_mock_banner").assertDoesNotExist()
        composeTestRule.onNodeWithTag("chat_composer_input").assertIsDisplayed()

        // Navigate to Conversations
        composeTestRule.onNodeWithTag("nav_item_conversations").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("conversations_search_input").assertIsDisplayed()

        // Navigate to Models & Providers
        composeTestRule.onNodeWithTag("nav_item_models").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("active_model_card").assertIsDisplayed()
        composeTestRule.onNodeWithTag("add_provider_button").assertIsDisplayed()

        // Navigate to Settings
        composeTestRule.onNodeWithTag("nav_item_settings").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("theme_option_system").assertIsDisplayed()
        composeTestRule.onNodeWithTag("settings_list").assertIsDisplayed()
    }

    @Test
    fun roomBackedTrayiApp_initializesAndRendersAllCoreDestinations() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = TrayiDatabase.createInMemory(context)
        try {
            val container = TrayiContainer(
                repository = RoomTrayiRepository(database),
            )
            val viewModel = TrayiViewModel(container)
            composeTestRule.setContent {
                TrayiTheme {
                    TrayiApp(viewModel = viewModel)
                }
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("chat_composer_input").assertIsDisplayed()

            composeTestRule.onNodeWithTag("nav_item_conversations").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("conversations_search_input").assertIsDisplayed()

            composeTestRule.onNodeWithTag("nav_item_models").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("add_provider_button").assertIsDisplayed()
        } finally {
            database.close()
        }
    }

    @Test
    fun modelsScreen_displaysGeminiMissingKeyAndSanitizedConnectionFailure() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = TrayiDatabase.createInMemory(context)
        try {
            val container = TrayiContainer(
                repository = RoomTrayiRepository(database),
            )
            val viewModel = TrayiViewModel(container)
            composeTestRule.setContent {
                TrayiTheme {
                    TrayiApp(viewModel = viewModel)
                }
            }
            composeTestRule.waitForIdle()

            // Navigate to Models & Providers
            composeTestRule.onNodeWithTag("nav_item_models").performClick()
            composeTestRule.waitForIdle()

            // Wait for Room seeding to emit the built-in Google Gemini profile
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.providerProfiles.any { it.id == "profile_gemini_blueprint" }
            }
            composeTestRule.waitForIdle()

            // Trigger Gemini connection test with no API key stored
            viewModel.testProviderConnection("profile_gemini_blueprint")
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.connectionTestResults["profile_gemini_blueprint"] != null
            }
            composeTestRule.waitForIdle()

            val result = viewModel.uiState.value.connectionTestResults["profile_gemini_blueprint"]!!
            assertFalse(result.success)
            assertTrue(result.headline.contains("API key", ignoreCase = true))

            // Scroll Models list to the Gemini provider card and verify missing-key & failure banner render
            composeTestRule.onNodeWithTag("models_providers_list")
                .performScrollToNode(hasTestTag("provider_card_profile_gemini_blueprint"))
            composeTestRule.onNodeWithTag("provider_card_profile_gemini_blueprint").assertIsDisplayed()
            composeTestRule.onNodeWithTag("credential_status_profile_gemini_blueprint").assertIsDisplayed()
            composeTestRule.onNodeWithTag("connection_result_profile_gemini_blueprint").assertIsDisplayed()
        } finally {
            database.close()
        }
    }

    @Test
    fun modelsScreen_displaysClaudeMissingKeyRefreshButtonAndSanitizedConnectionFailure() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = TrayiDatabase.createInMemory(context)
        try {
            val container = TrayiContainer(
                repository = RoomTrayiRepository(database),
            )
            val viewModel = TrayiViewModel(container)
            composeTestRule.setContent {
                TrayiTheme {
                    TrayiApp(viewModel = viewModel)
                }
            }
            composeTestRule.waitForIdle()

            // Navigate to Models & Providers
            composeTestRule.onNodeWithTag("nav_item_models").performClick()
            composeTestRule.waitForIdle()

            // Wait for Room seeding to emit the built-in Anthropic Claude profile
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.providerProfiles.any { it.id == "profile_anthropic_blueprint" }
            }
            composeTestRule.waitForIdle()

            // Trigger Claude connection test with no API key stored
            viewModel.testProviderConnection("profile_anthropic_blueprint")
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.connectionTestResults["profile_anthropic_blueprint"] != null
            }
            composeTestRule.waitForIdle()

            val result = viewModel.uiState.value.connectionTestResults["profile_anthropic_blueprint"]!!
            assertFalse(result.success)
            assertTrue(result.headline.contains("API key", ignoreCase = true))

            // Scroll Models list to the Claude provider card and verify missing-key badge, Refresh Models button, and failure banner
            composeTestRule.onNodeWithTag("models_providers_list")
                .performScrollToNode(hasTestTag("provider_card_profile_anthropic_blueprint"))
            composeTestRule.onNodeWithTag("provider_card_profile_anthropic_blueprint").assertIsDisplayed()
            composeTestRule.onNodeWithTag("credential_status_profile_anthropic_blueprint").assertIsDisplayed()
            composeTestRule.onNodeWithTag("refresh_models_profile_anthropic_blueprint").assertIsDisplayed()
            composeTestRule.onNodeWithTag("connection_result_profile_anthropic_blueprint").assertIsDisplayed()
        } finally {
            database.close()
        }
    }

    @Test
    fun modelsScreen_displaysOpenRouterMissingKeyRefreshButtonAndSanitizedConnectionFailure() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = TrayiDatabase.createInMemory(context)
        try {
            val container = TrayiContainer(
                repository = RoomTrayiRepository(database),
            )
            val viewModel = TrayiViewModel(container)
            composeTestRule.setContent {
                TrayiTheme {
                    TrayiApp(viewModel = viewModel)
                }
            }
            composeTestRule.waitForIdle()

            // Navigate to Models & Providers
            composeTestRule.onNodeWithTag("nav_item_models").performClick()
            composeTestRule.waitForIdle()

            // Wait for Room seeding to emit the built-in OpenRouter profile
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.providerProfiles.any { it.id == "profile_openrouter_blueprint" }
            }
            composeTestRule.waitForIdle()

            // Trigger OpenRouter connection test with no API key stored
            viewModel.testProviderConnection("profile_openrouter_blueprint")
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.connectionTestResults["profile_openrouter_blueprint"] != null
            }
            composeTestRule.waitForIdle()

            val result = viewModel.uiState.value.connectionTestResults["profile_openrouter_blueprint"]!!
            assertFalse(result.success)
            assertTrue(result.headline.contains("API key", ignoreCase = true))

            // Scroll Models list to the OpenRouter provider card and verify missing-key badge, Refresh Models button, and failure banner
            composeTestRule.onNodeWithTag("models_providers_list")
                .performScrollToNode(hasTestTag("provider_card_profile_openrouter_blueprint"))
            composeTestRule.onNodeWithTag("provider_card_profile_openrouter_blueprint").assertIsDisplayed()
            composeTestRule.onNodeWithTag("credential_status_profile_openrouter_blueprint").assertIsDisplayed()
            composeTestRule.onNodeWithTag("refresh_models_profile_openrouter_blueprint").assertIsDisplayed()
            composeTestRule.onNodeWithTag("connection_result_profile_openrouter_blueprint").assertIsDisplayed()
        } finally {
            database.close()
        }
    }

    @Test
    fun modelsScreen_displaysOllamaCardRefreshButtonAndSanitizedOfflineFailure() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = TrayiDatabase.createInMemory(context)
        try {
            // Mock HTTP client immediately fails offline so test is deterministic and zero-network
            val offlineClient = okhttp3.OkHttpClient.Builder()
                .addInterceptor { throw java.net.ConnectException("Connection refused to /127.0.0.1:11434") }
                .build()
            val container = TrayiContainer(
                httpClient = offlineClient,
                repository = RoomTrayiRepository(database),
            )
            val viewModel = TrayiViewModel(container)
            composeTestRule.setContent {
                TrayiTheme {
                    TrayiApp(viewModel = viewModel)
                }
            }
            composeTestRule.waitForIdle()

            // Navigate to Models & Providers
            composeTestRule.onNodeWithTag("nav_item_models").performClick()
            composeTestRule.waitForIdle()

            // Wait for Room seeding to emit the built-in Ollama profile
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.providerProfiles.any { it.id == "profile_ollama_blueprint" }
            }
            composeTestRule.waitForIdle()

            // Trigger Ollama connection test without any API key (offline local host)
            viewModel.testProviderConnection("profile_ollama_blueprint")
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.connectionTestResults["profile_ollama_blueprint"] != null
            }
            composeTestRule.waitForIdle()

            val result = viewModel.uiState.value.connectionTestResults["profile_ollama_blueprint"]!!
            assertFalse(result.success)
            assertTrue(result.headline.contains("Ollama", ignoreCase = true))

            // Scroll Models list to the Ollama card and verify LIVE READY actions & offline banner render
            composeTestRule.onNodeWithTag("models_providers_list")
                .performScrollToNode(hasTestTag("provider_card_profile_ollama_blueprint"))
            composeTestRule.onNodeWithTag("provider_card_profile_ollama_blueprint").assertIsDisplayed()
            composeTestRule.onNodeWithTag("test_connection_profile_ollama_blueprint").assertIsDisplayed()
            composeTestRule.onNodeWithTag("refresh_models_profile_ollama_blueprint").assertIsDisplayed()
            composeTestRule.onNodeWithTag("connection_result_profile_ollama_blueprint").assertIsDisplayed()
        } finally {
            database.close()
        }
    }

    @Test
    fun modelsScreen_displaysOpenAiLiveReadyCardRefreshButtonAndSetupGuidance() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = TrayiDatabase.createInMemory(context)
        try {
            val container = TrayiContainer(
                repository = RoomTrayiRepository(database),
            )
            val viewModel = TrayiViewModel(container)
            composeTestRule.setContent {
                TrayiTheme {
                    TrayiApp(viewModel = viewModel)
                }
            }
            composeTestRule.waitForIdle()

            // Navigate to Models & Providers
            composeTestRule.onNodeWithTag("nav_item_models").performClick()
            composeTestRule.waitForIdle()

            // Wait for Room seeding to emit the built-in OpenAI profile
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.providerProfiles.any { it.id == "profile_openai_blueprint" }
            }
            composeTestRule.waitForIdle()

            // Trigger OpenAI connection test with no API key stored (must be real non-simulated missing-key failure)
            viewModel.testProviderConnection("profile_openai_blueprint")
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.connectionTestResults["profile_openai_blueprint"] != null
            }
            composeTestRule.waitForIdle()

            val result = viewModel.uiState.value.connectionTestResults["profile_openai_blueprint"]!!
            assertFalse(result.success)
            assertFalse(result.isSimulated)
            assertTrue(result.headline.contains("API key", ignoreCase = true))

            // Switch temporarily to Anthropic so the OpenAI card shows its "Use in Chat" button as well
            viewModel.selectProvider("profile_anthropic_blueprint")
            composeTestRule.waitForIdle()

            // Scroll Models list to the OpenAI card and verify LIVE READY controls & failure banner render
            composeTestRule.onNodeWithTag("models_providers_list")
                .performScrollToNode(hasTestTag("provider_card_profile_openai_blueprint"))
            composeTestRule.onNodeWithTag("provider_card_profile_openai_blueprint").assertIsDisplayed()
            composeTestRule.onNodeWithTag("credential_status_profile_openai_blueprint").assertIsDisplayed()
            composeTestRule.onNodeWithTag("refresh_models_profile_openai_blueprint").assertIsDisplayed()
            composeTestRule.onNodeWithTag("use_provider_profile_openai_blueprint").assertIsDisplayed()
            composeTestRule.onNodeWithTag("connection_result_profile_openai_blueprint").assertIsDisplayed()

            // Open Configure sheet for OpenAI and verify setup guidance, API keys link, and custom headers field
            composeTestRule.onNodeWithTag("configure_provider_profile_openai_blueprint").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("openai_setup_guidance").assertExists()
            composeTestRule.onNodeWithTag("openai_keys_link_button").assertExists()
            composeTestRule.onNodeWithTag("provider_headers_input").assertExists()
        } finally {
            database.close()
        }
    }
}
