package com.onlinesimpletools

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.GenerationState
import com.onlinesimpletools.trayi.ai.contracts.InMemoryDevCredentialVault
import com.onlinesimpletools.trayi.ai.contracts.MessageRole
import com.onlinesimpletools.trayi.ai.contracts.ProviderError
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.ai.providers.mock.DevelopmentMockProvider
import com.onlinesimpletools.trayi.ai.providers.openai.OpenAiProvider
import com.onlinesimpletools.trayi.ai.registry.ProviderRegistry
import com.onlinesimpletools.trayi.app.TrayiApp
import com.onlinesimpletools.trayi.app.TrayiViewModel
import com.onlinesimpletools.trayi.core.features.DeveloperFeature
import com.onlinesimpletools.trayi.core.features.DeveloperFeaturePolicy
import com.onlinesimpletools.trayi.core.features.FeatureReleaseStatus
import com.onlinesimpletools.trayi.core.features.InMemoryDeveloperModePreferences
import com.onlinesimpletools.trayi.core.features.SharedPreferencesDeveloperModePreferences
import com.onlinesimpletools.trayi.data.local.database.TrayiDatabase
import com.onlinesimpletools.trayi.data.local.repositories.RoomTrayiRepository
import com.onlinesimpletools.trayi.di.TrayiContainer
import com.onlinesimpletools.ui.theme.ThemePreference
import com.onlinesimpletools.ui.theme.TrayiTheme
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class DeveloperModeAndFeaturePolicyTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    // 1. Fresh-install default: Developer Mode is OFF and dev UI/mock providers are hidden.
    @Test
    fun freshInstall_defaultsDeveloperModeOffAndHidesMockProviderAndDevUi() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefsName = "test_dev_prefs_fresh_${System.nanoTime()}"
        val devPrefs = SharedPreferencesDeveloperModePreferences(context, prefsName = prefsName)
        assertFalse(devPrefs.isDeveloperModeEnabled.value)

        val database = TrayiDatabase.createInMemory(context)
        val viewModelStore = ViewModelStore()
        try {
            val container = TrayiContainer(
                developerModePreferences = devPrefs,
                repository = RoomTrayiRepository(database),
            )
            val viewModel = ViewModelProvider(
                viewModelStore,
                TrayiViewModel.factory(container),
            )[TrayiViewModel::class.java]

            composeTestRule.setContent {
                TrayiTheme(themePreference = ThemePreference.DARK) {
                    TrayiApp(viewModel = viewModel)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.isStorageReady &&
                    viewModel.uiState.value.providerProfiles.isNotEmpty()
            }
            composeTestRule.waitForIdle()

            val state = viewModel.uiState.value
            assertFalse(state.developerModeEnabled)
            assertEquals(DeveloperFeaturePolicy.DEFAULT_GA_PROVIDER_PROFILE_ID, state.selectedProviderProfileId)
            assertEquals(DeveloperFeaturePolicy.DEFAULT_GA_MODEL_ID, state.selectedModelId)
            assertTrue(state.providerProfiles.none { it.isDevelopmentMock || it.id == DevelopmentMockProvider.PROFILE_ID })
            assertTrue(state.availableModels.none { it.isDevelopmentMock || it.id.startsWith("mock/") })

            // Chat screen shows clean Trayi branding, no Dev Preview suffix, no dev mock banner, no /error chip
            composeTestRule.onNodeWithText("Trayi").assertIsDisplayed()
            composeTestRule.onNodeWithText("Welcome to Trayi (Dev Preview)").assertDoesNotExist()
            composeTestRule.onNodeWithTag("dev_mock_banner").assertDoesNotExist()
            composeTestRule.onNodeWithTag("starter_prompt_0").assertIsDisplayed()
            composeTestRule.onNodeWithTag("starter_prompt_2").assertDoesNotExist()
            composeTestRule.onNodeWithText("/error rate_limit").assertDoesNotExist()

            // Settings switch renders OFF cleanly
            composeTestRule.onNodeWithTag("nav_item_settings").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("settings_list")
                .performScrollToNode(hasTestTag("developer_mode_switch"))
            composeTestRule.onNodeWithText("Developer Mode").assertIsDisplayed()
            composeTestRule.onNodeWithTag("developer_mode_switch").assertIsOff()
            composeTestRule.onNodeWithText("Milestone 3", substring = true).assertDoesNotExist()
        } finally {
            viewModelStore.clear()
            ShadowLooper.idleMainLooper()
            database.close()
        }
    }

    // 2. Preference persistence: Toggling Developer Mode persists across app/ViewModel restart.
    @Test
    fun developerModePreference_persistsAcrossRestartWithoutDbMigration() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefsName = "test_dev_prefs_restart_${System.nanoTime()}"

        val firstSessionPrefs = SharedPreferencesDeveloperModePreferences(context, prefsName = prefsName)
        assertFalse(firstSessionPrefs.isDeveloperModeEnabled.value)
        firstSessionPrefs.setDeveloperModeEnabled(true)
        assertTrue(firstSessionPrefs.isDeveloperModeEnabled.value)

        // Simulate process restart with a fresh SharedPreferencesDeveloperModePreferences & ViewModel
        val restartedPrefs = SharedPreferencesDeveloperModePreferences(context, prefsName = prefsName)
        assertTrue(restartedPrefs.isDeveloperModeEnabled.value)

        val restartedStore = ViewModelStore()
        try {
            val restartedVm = ViewModelProvider(
                restartedStore,
                TrayiViewModel.factory(TrayiContainer(developerModePreferences = restartedPrefs)),
            )[TrayiViewModel::class.java]
            ShadowLooper.idleMainLooper()

            assertTrue(restartedVm.uiState.value.developerModeEnabled)
            assertTrue(restartedVm.uiState.value.isFeatureAvailable(DeveloperFeature.DEVELOPMENT_MOCK_PROVIDER))

            // Turn back OFF and verify restart preserves OFF
            restartedVm.setDeveloperModeEnabled(false)
            val thirdPrefs = SharedPreferencesDeveloperModePreferences(context, prefsName = prefsName)
            assertFalse(thirdPrefs.isDeveloperModeEnabled.value)
        } finally {
            restartedStore.clear()
            ShadowLooper.idleMainLooper()
        }
    }

    // 3 & 4. Mock provider hidden when OFF / visible when ON; GA providers remain visible & functional.
    @Test
    fun mockProviderVisibilityAndGaProviders_respectDeveloperModeToggle() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = TrayiDatabase.createInMemory(context)
        val devPrefs = InMemoryDeveloperModePreferences(initialEnabled = false)
        val viewModelStore = ViewModelStore()
        try {
            val container = TrayiContainer(
                developerModePreferences = devPrefs,
                repository = RoomTrayiRepository(database),
            )
            val viewModel = ViewModelProvider(
                viewModelStore,
                TrayiViewModel.factory(container),
            )[TrayiViewModel::class.java]

            composeTestRule.setContent {
                TrayiTheme {
                    TrayiApp(viewModel = viewModel)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.providerProfiles.isNotEmpty()
            }
            composeTestRule.waitForIdle()

            // Navigate to Models & Providers while Developer Mode is OFF
            composeTestRule.onNodeWithTag("nav_item_models").performClick()
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("provider_card_${DevelopmentMockProvider.PROFILE_ID}").assertDoesNotExist()
            composeTestRule.onNodeWithTag("models_providers_list")
                .performScrollToNode(hasTestTag("provider_card_profile_openai_blueprint"))
            composeTestRule.onNodeWithTag("provider_card_profile_openai_blueprint").assertIsDisplayed()
            composeTestRule.onNodeWithTag("models_providers_list")
                .performScrollToNode(hasTestTag("provider_card_profile_gemini_blueprint"))
            composeTestRule.onNodeWithTag("provider_card_profile_gemini_blueprint").assertIsDisplayed()

            // Navigate to Settings and toggle Developer Mode ON via UI switch
            composeTestRule.onNodeWithTag("nav_item_settings").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("settings_list")
                .performScrollToNode(hasTestTag("developer_mode_switch"))
            composeTestRule.onNodeWithTag("developer_mode_switch").performClick()
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("developer_mode_switch").assertIsOn()
            composeTestRule.onNodeWithTag("developer_mode_active_note").assertIsDisplayed()
            assertTrue(viewModel.uiState.value.developerModeEnabled)

            // OFF -> ON must NOT silently switch active GA provider away from OpenAI
            assertEquals(
                DeveloperFeaturePolicy.DEFAULT_GA_PROVIDER_PROFILE_ID,
                viewModel.uiState.value.selectedProviderProfileId,
            )

            // Return to Models & Providers -> Development Mock (Local) and its models are now available
            composeTestRule.onNodeWithTag("nav_item_models").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("models_providers_list")
                .performScrollToNode(hasTestTag("provider_card_${DevelopmentMockProvider.PROFILE_ID}"))
            composeTestRule.onNodeWithTag("provider_card_${DevelopmentMockProvider.PROFILE_ID}").assertIsDisplayed()
            composeTestRule.onNodeWithTag("models_providers_list")
                .performScrollToNode(hasTestTag("models_mode_select"))
            composeTestRule.onNodeWithTag("models_mode_select").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("picker_provider_row")
                .performScrollToNode(hasTestTag("picker_provider_chip_${DevelopmentMockProvider.PROFILE_ID}"))
            composeTestRule.onNodeWithTag("picker_provider_chip_${DevelopmentMockProvider.PROFILE_ID}").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("picker_model_${DevelopmentMockProvider.PROFILE_ID}_mock/trayi-fast")
                .assertIsDisplayed()
            composeTestRule.onNodeWithTag("picker_model_${DevelopmentMockProvider.PROFILE_ID}_mock/trayi-code")
                .assertIsDisplayed()
        } finally {
            viewModelStore.clear()
            ShadowLooper.idleMainLooper()
            database.close()
        }
    }

    // 5. Feature policy invariant: Enabling Developer Mode does NOT mark dev features as GENERAL_AVAILABILITY.
    @Test
    fun featurePolicy_enablingDeveloperModeDoesNotPromoteToGeneralAvailability() {
        val offPolicy = DeveloperFeaturePolicy(developerModeEnabled = false)
        val onPolicy = DeveloperFeaturePolicy(developerModeEnabled = true)

        for (feature in DeveloperFeature.entries) {
            val offAvailability = offPolicy.availabilityOf(feature)
            assertFalse(offAvailability.isAvailable)
            assertTrue(offAvailability.requiresDeveloperMode)
            assertEquals(FeatureReleaseStatus.DEVELOPMENT_ONLY, offAvailability.releaseStatus)

            val onAvailability = onPolicy.availabilityOf(feature)
            assertTrue(onAvailability.isAvailable)
            assertTrue(onAvailability.requiresDeveloperMode)
            assertEquals(
                "Enabling Developer Mode must never promote feature status to GENERAL_AVAILABILITY",
                FeatureReleaseStatus.DEVELOPMENT_ONLY,
                onAvailability.releaseStatus,
            )
        }

        // Explicit promotion to GENERAL_AVAILABILITY makes a feature available even when Developer Mode is OFF
        val promotedPolicy = offPolicy.withFeatureStatus(
            DeveloperFeature.DEVELOPMENT_MOCK_PROVIDER,
            FeatureReleaseStatus.GENERAL_AVAILABILITY,
        )
        val promoted = promotedPolicy.availabilityOf(DeveloperFeature.DEVELOPMENT_MOCK_PROVIDER)
        assertTrue(promoted.isAvailable)
        assertFalse(promoted.requiresDeveloperMode)
        assertEquals(FeatureReleaseStatus.GENERAL_AVAILABILITY, promoted.releaseStatus)
    }

    // 6. Execution gating: Disallowed mock provider/actions & /error triggers are blocked when OFF.
    @Test
    fun executionGating_blocksMockProviderErrorTriggersAndSelectionWhenOff() = runBlocking {
        // ProviderRegistry policy-enforced resolution blocks mock execution when policy has Developer Mode OFF
        val mockProvider = DevelopmentMockProvider(
            chunkDelayMs = 0L,
            isErrorTriggersEnabled = { false },
        )
        val registry = ProviderRegistry(listOf(mockProvider))
        val mockProfile = DevelopmentMockProvider.defaultProfile()
        val mockModel = DevelopmentMockProvider.defaultModelsFor(mockProfile.id).first()

        val blockedAdapter = registry.resolve(mockProfile, DeveloperFeaturePolicy(developerModeEnabled = false))
        val discoveryResult = blockedAdapter.discoverModels(mockProfile)
        assertTrue(discoveryResult.isFailure)
        assertTrue(discoveryResult.exceptionOrNull() is ProviderError.DeveloperFeatureDisabled)

        val testResult = blockedAdapter.testConnection(mockProfile)
        assertFalse(testResult.success)

        var streamError: Throwable? = null
        try {
            blockedAdapter.streamChat(
                profile = mockProfile,
                model = mockModel,
                messages = listOf(
                    ChatMessage(
                        id = "u1",
                        conversationId = "c1",
                        role = MessageRole.USER,
                        content = "Hello",
                    ),
                ),
            ).toList()
        } catch (t: Throwable) {
            streamError = t
        }
        assertTrue(streamError is ProviderError.DeveloperFeatureDisabled)

        // When error triggers are disabled directly on DevelopmentMockProvider, /error rate_limit does NOT trigger simulated error
        val normalChunks = mockProvider.streamChat(
            profile = mockProfile,
            model = mockModel,
            messages = listOf(
                ChatMessage(
                    id = "u2",
                    conversationId = "c1",
                    role = MessageRole.USER,
                    content = "/error rate_limit",
                ),
            ),
        ).toList()
        assertTrue(normalChunks.last().isFinal)

        // ViewModel blocks selectModel / saveProviderProfile for mock while Developer Mode is OFF
        val container = TrayiContainer(developerModePreferences = InMemoryDeveloperModePreferences(false))
        val vm = TrayiViewModel(container)
        ShadowLooper.idleMainLooper()

        vm.selectModel(DevelopmentMockProvider.PROFILE_ID, "mock/trayi-fast")
        assertEquals(DeveloperFeaturePolicy.DEFAULT_GA_PROVIDER_PROFILE_ID, vm.uiState.value.selectedProviderProfileId)

        val saveErr = vm.saveProviderProfile(
            existingId = null,
            displayName = "Sneaky Mock",
            providerType = ProviderType.DEVELOPMENT_MOCK,
            baseUrl = "local://trayi-dev-mock",
            defaultModelId = "mock/trayi-fast",
            rawApiKey = "",
        )
        assertNotNull(saveErr)
    }

    // 7, 8, 9. ON -> OFF while mock active blocks sends safely, preserves history & credentials, updates UI reactively.
    @Test
    fun togglingOffWhileMockActive_blocksSendsWithoutSwitchingProviderAndPreservesHistoryAndKeys() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = TrayiDatabase.createInMemory(context)
        val vault = InMemoryDevCredentialVault()
        val devPrefs = InMemoryDeveloperModePreferences(initialEnabled = true)
        val viewModelStore = ViewModelStore()
        try {
            val offlineClient = okhttp3.OkHttpClient.Builder()
                .addInterceptor { throw java.net.ConnectException("Offline unit test") }
                .build()
            val container = TrayiContainer(
                credentialVault = vault,
                httpClient = offlineClient,
                developerModePreferences = devPrefs,
                providerRegistry = ProviderRegistry(
                    listOf(
                        DevelopmentMockProvider(
                            chunkDelayMs = 0L,
                            isErrorTriggersEnabled = { devPrefs.isDeveloperModeEnabled.value },
                        ),
                        OpenAiProvider(
                            credentialVault = vault,
                            httpClient = offlineClient,
                        ),
                    ),
                ),
                repository = RoomTrayiRepository(database),
            )
            val viewModel = ViewModelProvider(
                viewModelStore,
                TrayiViewModel.factory(container),
            )[TrayiViewModel::class.java]

            composeTestRule.setContent {
                TrayiTheme {
                    TrayiApp(viewModel = viewModel)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.providerProfiles.any { it.id == DevelopmentMockProvider.PROFILE_ID }
            }

            // Store a real user API key on OpenAI to verify it is untouched across Dev Mode toggles
            val err = viewModel.saveProviderProfile(
                existingId = "profile_openai_blueprint",
                displayName = "OpenAI",
                providerType = ProviderType.OPENAI,
                baseUrl = "https://api.openai.com/v1",
                defaultModelId = "gpt-4.1-mini",
                rawApiKey = "sk-test-preserved-credential-123456",
            )
            assertNull(err)
            composeTestRule.waitUntil(timeoutMillis = 6_000) {
                ShadowLooper.idleMainLooper()
                runBlocking { vault.hasKey("vault_key_profile_openai_blueprint") } &&
                    viewModel.uiState.value.providerProfiles.any {
                        it.id == "profile_openai_blueprint" && it.credentialRef?.hasStoredSecret == true
                    } &&
                    viewModel.uiState.value.snackbarMessage == null
            }

            // Select Development Mock and wait until model catalog is ready, then complete one mock chat turn
            viewModel.selectModel(DevelopmentMockProvider.PROFILE_ID, "mock/trayi-fast")
            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.selectedProfile?.id == DevelopmentMockProvider.PROFILE_ID &&
                    viewModel.uiState.value.selectedModel != null
            }
            viewModel.onComposerTextChanged("Hello mock while dev mode is on")
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("send_message_button")
                .assertIsEnabled()
                .performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.generationState is GenerationState.Completed &&
                    (viewModel.uiState.value.activeConversation?.messages?.size ?: 0) >= 2
            }
            composeTestRule.waitForIdle()

            // While ON, Dev Mock banner and DEV MOCK badge render
            composeTestRule.onNodeWithTag("dev_mock_banner").assertIsDisplayed()
            composeTestRule.onNodeWithTag("chat_dev_mock_badge").assertIsDisplayed()
            val savedConvId = viewModel.uiState.value.activeConversationId!!
            val countBeforeOff = viewModel.uiState.value.activeConversation!!.messages.size

            // Switch Developer Mode OFF via Settings UI
            composeTestRule.onNodeWithTag("nav_item_settings").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("settings_list")
                .performScrollToNode(hasTestTag("developer_mode_switch"))
            composeTestRule.onNodeWithTag("developer_mode_switch").performClick()
            composeTestRule.waitForIdle()

            // Return to Chat: banner disappears, restricted banner appears, NO silent switch to paid OpenAI!
            composeTestRule.onNodeWithTag("nav_item_chat").performClick()
            composeTestRule.waitForIdle()

            val afterOff = viewModel.uiState.value
            assertFalse(afterOff.developerModeEnabled)
            assertTrue(afterOff.isActiveModelRestrictedByDeveloperMode)
            assertEquals(DevelopmentMockProvider.PROFILE_ID, afterOff.selectedProviderProfileId)
            assertEquals(savedConvId, afterOff.activeConversationId)
            assertEquals(countBeforeOff, afterOff.activeConversation!!.messages.size)
            assertTrue(runBlocking { vault.hasKey("vault_key_profile_openai_blueprint") })

            composeTestRule.onNodeWithTag("dev_mock_banner").assertDoesNotExist()
            composeTestRule.onNodeWithTag("chat_dev_mock_badge").assertDoesNotExist()
            composeTestRule.onNodeWithTag("dev_model_unavailable_banner").assertIsDisplayed()
            composeTestRule.onNodeWithTag("choose_model_from_banner_button").assertIsDisplayed()

            // Composer Send button is disabled and programmatic sendMessage() is blocked cleanly
            viewModel.onComposerTextChanged("Should not send on mock while OFF")
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("send_message_button").assertIsNotEnabled()
            viewModel.sendMessage()
            composeTestRule.waitForIdle()
            assertTrue(viewModel.uiState.value.generationState is GenerationState.Failed)
            assertEquals(countBeforeOff, viewModel.uiState.value.activeConversation!!.messages.size)

            // User explicitly chooses OpenAI via the recovery banner -> banner clears and GA model becomes active
            composeTestRule.onNodeWithTag("choose_model_from_banner_button").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("picker_model_profile_openai_blueprint_gpt-4.1-mini")
                .assertIsDisplayed()
                .performClick()
            composeTestRule.waitForIdle()

            assertFalse(viewModel.uiState.value.isActiveModelRestrictedByDeveloperMode)
            assertEquals("profile_openai_blueprint", viewModel.uiState.value.selectedProviderProfileId)
            composeTestRule.onNodeWithTag("dev_model_unavailable_banner").assertDoesNotExist()
            assertEquals(countBeforeOff, viewModel.uiState.value.activeConversation!!.messages.size)
        } finally {
            viewModelStore.clear()
            ShadowLooper.idleMainLooper()
            database.close()
        }
    }
}
