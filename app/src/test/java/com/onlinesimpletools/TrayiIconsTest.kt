package com.onlinesimpletools

import android.content.Context
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.app.TrayiApp
import com.onlinesimpletools.trayi.app.TrayiViewModel
import com.onlinesimpletools.trayi.di.TrayiContainer
import com.onlinesimpletools.ui.icons.TrayiIcons
import com.onlinesimpletools.ui.theme.ThemePreference
import com.onlinesimpletools.ui.theme.TrayiTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TrayiIconsTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun allBundledMaterialSymbolsDrawables_loadCleanlyWithoutThemeErrors() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        val distinctResourceIds = TrayiIcons.allResources.map { it.resId }.distinct()
        assertEquals(52, distinctResourceIds.size)

        TrayiIcons.allResources.forEach { icon ->
            val drawable = context.getDrawable(icon.resId)
            assertNotNull("Expected bundled Material Symbol drawable to load for resId=${icon.resId}", drawable)
        }
    }

    @Test
    fun navigationIcons_useDistinctOutlinedAndFilledVariants() {
        assertNotEquals(TrayiIcons.Chat, TrayiIcons.ChatSelected)
        assertNotEquals(TrayiIcons.Conversations, TrayiIcons.ConversationsSelected)
        assertNotEquals(TrayiIcons.Models, TrayiIcons.ModelsSelected)
        assertNotEquals(TrayiIcons.Settings, TrayiIcons.SettingsSelected)
    }

    @Test
    fun providerTypeIcons_mapEveryProviderSemantically() {
        assertEquals(TrayiIcons.DevMock, TrayiIcons.forProviderType(ProviderType.DEVELOPMENT_MOCK))
        assertEquals(TrayiIcons.LocalHost, TrayiIcons.forProviderType(ProviderType.OLLAMA))
        assertEquals(TrayiIcons.RouterHub, TrayiIcons.forProviderType(ProviderType.OPENROUTER))
        assertEquals(TrayiIcons.CloudProvider, TrayiIcons.forProviderType(ProviderType.OPENAI))
        assertEquals(TrayiIcons.CloudProvider, TrayiIcons.forProviderType(ProviderType.ANTHROPIC))
        assertEquals(TrayiIcons.CloudProvider, TrayiIcons.forProviderType(ProviderType.GEMINI))
        assertEquals(TrayiIcons.EndpointServer, TrayiIcons.forProviderType(ProviderType.OPENAI_COMPATIBLE))

        // Exhaustiveness check over all ProviderType enum entries
        ProviderType.entries.forEach { providerType ->
            assertNotNull(TrayiIcons.forProviderType(providerType))
        }

        // Attachment category icon mapping
        assertEquals(TrayiIcons.Image, TrayiIcons.forAttachmentCategory("IMAGE"))
        assertEquals(TrayiIcons.Document, TrayiIcons.forAttachmentCategory("PDF"))
        assertEquals(TrayiIcons.Document, TrayiIcons.forAttachmentCategory("DOCUMENT"))
        assertEquals(TrayiIcons.Spreadsheet, TrayiIcons.forAttachmentCategory("SPREADSHEET"))
        assertEquals(TrayiIcons.Presentation, TrayiIcons.forAttachmentCategory("PRESENTATION"))
        assertEquals(TrayiIcons.Code, TrayiIcons.forAttachmentCategory("CODE"))
        assertEquals(TrayiIcons.AudioFile, TrayiIcons.forAttachmentCategory("AUDIO"))
        assertEquals(TrayiIcons.VideoFile, TrayiIcons.forAttachmentCategory("VIDEO"))
    }

    @Test
    fun darkThemeNavigationAndIconControls_haveAccessibleDescriptionsAndTouchTargets() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val viewModel = TrayiViewModel(TrayiContainer())

        composeTestRule.setContent {
            TrayiTheme(themePreference = ThemePreference.DARK) {
                TrayiApp(viewModel = viewModel)
            }
        }
        composeTestRule.waitForIdle()

        // Selected / unselected navigation states on launch (Chat selected)
        composeTestRule.onNodeWithTag("nav_item_chat").assertIsDisplayed().assertIsSelected()
        composeTestRule.onNodeWithTag("nav_item_conversations").assertIsDisplayed().assertIsNotSelected()
        composeTestRule.onNodeWithTag("nav_item_models").assertIsDisplayed().assertIsNotSelected()
        composeTestRule.onNodeWithTag("nav_item_settings").assertIsDisplayed().assertIsNotSelected()

        // Icon-only controls on Chat screen meet 48dp minimum touch targets and have meaningful descriptions
        composeTestRule.onNodeWithTag("new_chat_button")
            .assertIsDisplayed()
            .assertContentDescriptionEquals(context.getString(R.string.chat_new_conversation))
            .assertTouchWidthIsEqualTo(48.dp)
            .assertTouchHeightIsEqualTo(48.dp)

        composeTestRule.onNodeWithTag("rename_conversation_button")
            .assertIsDisplayed()
            .assertContentDescriptionEquals(context.getString(R.string.chat_edit_title))
            .assertTouchWidthIsEqualTo(48.dp)
            .assertTouchHeightIsEqualTo(48.dp)

        composeTestRule.onNodeWithTag("attach_file_button")
            .assertIsDisplayed()
            .assertContentDescriptionEquals(context.getString(R.string.chat_attach_file))
            .assertTouchWidthIsEqualTo(48.dp)
            .assertTouchHeightIsEqualTo(48.dp)

        // Send button stays hidden while empty, then appears with 48dp target when non-whitespace text is entered
        composeTestRule.onNodeWithTag("send_message_button").assertDoesNotExist()
        composeTestRule.onNodeWithTag("chat_composer_input").performTextInput("Hello Trayi")
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("send_message_button")
            .assertIsDisplayed()
            .assertContentDescriptionEquals(context.getString(R.string.chat_send_message))
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)

        viewModel.onComposerTextChanged("")
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("send_message_button").assertDoesNotExist()

        // Switch across all remaining destinations and confirm selected/unselected icon state transitions
        composeTestRule.onNodeWithTag("nav_item_conversations").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("nav_item_conversations").assertIsSelected()
        composeTestRule.onNodeWithTag("nav_item_chat").assertIsNotSelected()
        composeTestRule.onNodeWithTag("conversations_new_chat_fab").assertIsDisplayed()

        composeTestRule.onNodeWithTag("nav_item_models").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("nav_item_models").assertIsSelected()
        composeTestRule.onNodeWithTag("nav_item_conversations").assertIsNotSelected()
        composeTestRule.onNodeWithTag("active_model_card").assertIsDisplayed()

        // Switch to Select Model tab to exercise catalog search, filter chip, and model icons
        composeTestRule.onNodeWithTag("models_mode_select").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("picker_provider_row").assertIsDisplayed()
        composeTestRule.onNodeWithTag("model_picker_search_input").assertIsDisplayed()

        composeTestRule.onNodeWithTag("nav_item_settings").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("nav_item_settings").assertIsSelected()
        composeTestRule.onNodeWithTag("nav_item_models").assertIsNotSelected()
        composeTestRule.onNodeWithTag("settings_list").assertIsDisplayed()
    }
}
