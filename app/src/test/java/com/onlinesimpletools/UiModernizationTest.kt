package com.onlinesimpletools

import android.content.Context
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.onlinesimpletools.trayi.ai.providers.mock.DevelopmentMockProvider
import com.onlinesimpletools.trayi.app.TrayiApp
import com.onlinesimpletools.trayi.app.TrayiViewModel
import com.onlinesimpletools.trayi.di.TrayiContainer
import com.onlinesimpletools.trayi.features.chat.MarkdownMessageContent
import com.onlinesimpletools.ui.theme.ThemePreference
import com.onlinesimpletools.ui.theme.TrayiTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h640dp")
class UiModernizationTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun markdownMessageContent_rendersLinksBlockquotesTablesStrikethroughAndCodeBlocks() {
        val sample = """
            # Release Summary
            Check [Trayi Docs](https://example.com/docs) or https://example.org/status for ~~legacy~~ **current** notes.
            
            > Privacy boundary: keys stay inside Android Keystore.
            
            ---
            
            | Provider | Status |
            | --- | --- |
            | OpenAI | Ready |
            | Ollama | Local |
            
            ```kotlin
            val longLine = "abcdefghijklmnopqrstuvwxyz_0123456789_horizontal_scroll_test"
            ```
        """.trimIndent()

        composeTestRule.setContent {
            TrayiTheme(themePreference = ThemePreference.DARK) {
                MarkdownMessageContent(
                    markdown = sample,
                    onCopyCode = {},
                )
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithText("Release Summary", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("Trayi Docs", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("Privacy boundary: keys stay inside Android Keystore.", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("Provider").assertIsDisplayed()
        composeTestRule.onNodeWithText("OpenAI").assertIsDisplayed()
        composeTestRule.onNodeWithText("kotlin").assertIsDisplayed()
        composeTestRule.onNodeWithText("abcdefghijklmnopqrstuvwxyz", substring = true).assertIsDisplayed()
    }

    @Test
    fun modelsScreen_separatesDeveloperTestingAndTogglesByokDetails() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val viewModel = TrayiViewModel(TrayiContainer())
        composeTestRule.setContent {
            TrayiTheme(themePreference = ThemePreference.DARK) {
                TrayiApp(viewModel = viewModel)
            }
        }
        composeTestRule.waitForIdle()

        // Navigate to Models with Developer Mode OFF
        composeTestRule.onNodeWithTag("nav_item_models").performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("byok_vault_summary").assertIsDisplayed()
        composeTestRule.onNodeWithText("Developer testing").assertDoesNotExist()
        composeTestRule.onNodeWithTag("provider_card_${DevelopmentMockProvider.PROFILE_ID}").assertDoesNotExist()

        // Expand BYOK details strip
        val byokNoticeSubstring = context.getString(R.string.models_byok_notice_body).take(24)
        assertTrue(composeTestRule.onAllNodesWithText(byokNoticeSubstring, substring = true).fetchSemanticsNodes().isEmpty())
        composeTestRule.onNodeWithTag("byok_vault_summary").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText(byokNoticeSubstring, substring = true).assertIsDisplayed()

        // Turn Developer Mode ON in Settings and verify separation on Models
        composeTestRule.onNodeWithTag("nav_item_settings").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("settings_list")
            .performScrollToNode(hasTestTag("developer_mode_switch"))
        composeTestRule.onNodeWithTag("developer_mode_switch").performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("nav_item_models").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("models_providers_list")
            .performScrollToNode(hasTestTag("provider_card_${DevelopmentMockProvider.PROFILE_ID}"))
        composeTestRule.onNodeWithText("Developer testing").assertIsDisplayed()
        composeTestRule.onNodeWithTag("provider_card_${DevelopmentMockProvider.PROFILE_ID}").assertIsDisplayed()
    }

    @Test
    fun settingsScreen_togglesConcisePrivacyDetails() {
        val viewModel = TrayiViewModel(TrayiContainer())
        composeTestRule.setContent {
            TrayiTheme(themePreference = ThemePreference.DARK) {
                TrayiApp(viewModel = viewModel)
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("nav_item_settings").performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("privacy_details_toggle").assertIsDisplayed()
        composeTestRule.onNodeWithText("Provider data processing disclosure").assertDoesNotExist()

        composeTestRule.onNodeWithTag("privacy_details_toggle").performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("settings_list")
            .performScrollToNode(hasText("Provider data processing disclosure"))
        composeTestRule.onNodeWithText("Provider data processing disclosure").assertIsDisplayed()
        composeTestRule.onNodeWithTag("settings_list")
            .performScrollToNode(hasText("Local inference support"))
        composeTestRule.onNodeWithText("Local inference support").assertIsDisplayed()
    }

    @Test
    @Config(sdk = [36], qualifiers = "w840dp-h1000dp")
    fun tabletLayout_showsNavigationRailWithoutBottomBar() {
        val viewModel = TrayiViewModel(TrayiContainer())
        composeTestRule.setContent {
            TrayiTheme(themePreference = ThemePreference.DARK) {
                TrayiApp(viewModel = viewModel)
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("side_navigation_rail").assertIsDisplayed()
        composeTestRule.onNodeWithTag("bottom_navigation_bar").assertDoesNotExist()
        composeTestRule.onNodeWithTag("nav_item_chat").assertIsDisplayed()
        composeTestRule.onNodeWithTag("nav_item_settings").assertIsDisplayed()
        composeTestRule.onNodeWithTag("chat_composer_input").assertIsDisplayed()
    }

    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h568dp")
    fun compactPhoneWidth_preservesHeaderAndComposerTouchTargets() {
        val viewModel = TrayiViewModel(TrayiContainer())
        composeTestRule.setContent {
            TrayiTheme(themePreference = ThemePreference.DARK) {
                TrayiApp(viewModel = viewModel)
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("new_chat_button")
            .assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        composeTestRule.onNodeWithTag("rename_conversation_button")
            .assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        composeTestRule.onNodeWithTag("attach_file_button")
            .assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        composeTestRule.onNodeWithTag("send_message_button").assertDoesNotExist()

        composeTestRule.onNodeWithTag("chat_composer_input").performTextInput("Hello")
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("send_message_button")
            .assertIsDisplayed()
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        composeTestRule.onNodeWithTag("model_selector_chip").assertIsDisplayed()
        composeTestRule.onNodeWithTag("chat_composer_input").assertIsDisplayed()
    }
}
