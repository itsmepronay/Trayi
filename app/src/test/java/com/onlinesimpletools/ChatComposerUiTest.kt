package com.onlinesimpletools

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.onlinesimpletools.trayi.ai.contracts.ChatChunk
import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.ChatProvider
import com.onlinesimpletools.trayi.ai.contracts.ConnectionTestResult
import com.onlinesimpletools.trayi.ai.contracts.GenerationConfig
import com.onlinesimpletools.trayi.ai.contracts.GenerationState
import com.onlinesimpletools.trayi.ai.contracts.InMemoryDevCredentialVault
import com.onlinesimpletools.trayi.ai.contracts.MessagePart
import com.onlinesimpletools.trayi.ai.contracts.MessageRole
import com.onlinesimpletools.trayi.ai.contracts.ModelCapabilities
import com.onlinesimpletools.trayi.ai.contracts.ModelInfo
import com.onlinesimpletools.trayi.ai.contracts.ProviderProfile
import com.onlinesimpletools.trayi.ai.contracts.ProviderType
import com.onlinesimpletools.trayi.ai.providers.mock.DevelopmentMockProvider
import com.onlinesimpletools.trayi.ai.registry.ProviderRegistry
import com.onlinesimpletools.trayi.app.TrayiApp
import com.onlinesimpletools.trayi.app.TrayiViewModel
import com.onlinesimpletools.trayi.attachments.AttachmentProcessingCoordinator
import com.onlinesimpletools.trayi.attachments.AttachmentProcessingState
import com.onlinesimpletools.trayi.attachments.AttachmentSource
import com.onlinesimpletools.trayi.attachments.AttachmentStorageManager
import com.onlinesimpletools.trayi.core.features.InMemoryDeveloperModePreferences
import com.onlinesimpletools.trayi.data.local.database.TrayiDatabase
import com.onlinesimpletools.trayi.data.local.repositories.RoomTrayiRepository
import com.onlinesimpletools.trayi.di.TrayiContainer
import com.onlinesimpletools.ui.theme.ThemePreference
import com.onlinesimpletools.ui.theme.TrayiTheme
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h640dp")
class ChatComposerUiTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var attachmentRoot: File
    private lateinit var storageManager: AttachmentStorageManager
    private lateinit var db: TrayiDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        attachmentRoot = File(context.noBackupFilesDir, "trayi_composer_ui_${System.nanoTime()}")
        attachmentRoot.mkdirs()
        storageManager = AttachmentStorageManager(attachmentRoot)
        db = TrayiDatabase.createInMemory(context)
    }

    @After
    fun tearDown() {
        db.close()
        attachmentRoot.deleteRecursively()
    }

    private fun csvAttachment(name: String = "notes.csv"): AttachmentSource = AttachmentSource(
        sourceId = "uri://$name",
        displayName = name,
        declaredMimeType = "text/csv",
        declaredSizeBytes = 32L,
        openStream = { ByteArrayInputStream("col1,col2\n1,2\n".toByteArray()) },
    )

    private fun createMockViewModel(): Pair<ViewModelStore, TrayiViewModel> {
        val repo = RoomTrayiRepository(db, attachmentStorageManager = storageManager)
        val coordinator = AttachmentProcessingCoordinator(
            storageManager = storageManager,
            ioDispatcher = Dispatchers.Unconfined,
        )
        val container = TrayiContainer(
            developerModePreferences = InMemoryDeveloperModePreferences(initialEnabled = true),
            repository = repo,
            attachmentCoordinator = coordinator,
        )
        val store = ViewModelStore()
        val vm = ViewModelProvider(
            store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = TrayiViewModel(container) as T
            },
        )[TrayiViewModel::class.java]
        return store to vm
    }

    private fun waitForMockModelReady(viewModel: TrayiViewModel) {
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            ShadowLooper.idleMainLooper()
            viewModel.uiState.value.providerProfiles.any { it.id == DevelopmentMockProvider.PROFILE_ID }
        }
        viewModel.selectModel(DevelopmentMockProvider.PROFILE_ID, "mock/trayi-fast")
        composeTestRule.waitUntil(timeoutMillis = 5_000) {
            ShadowLooper.idleMainLooper()
            viewModel.uiState.value.selectedProfile?.id == DevelopmentMockProvider.PROFILE_ID &&
                viewModel.uiState.value.selectedModel != null
        }
        composeTestRule.waitForIdle()
    }

    @Test
    fun emptyAndWhitespaceOnlyInput_hidesSendButtonAndKeepsPlusAligned() {
        val (store, viewModel) = createMockViewModel()
        try {
            composeTestRule.setContent {
                TrayiTheme(themePreference = ThemePreference.DARK) {
                    TrayiApp(viewModel = viewModel)
                }
            }
            waitForMockModelReady(viewModel)

            // 1. Empty message: only '+' attachment action is visible; send is hidden
            composeTestRule.onNodeWithTag("attach_file_button")
                .assertIsDisplayed()
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
            composeTestRule.onNodeWithTag("chat_composer_input").assertIsDisplayed()
            composeTestRule.onNodeWithTag("send_message_button").assertDoesNotExist()
            composeTestRule.onNodeWithTag("stop_generation_button").assertDoesNotExist()

            val attachBounds = composeTestRule.onNodeWithTag("attach_file_button").getBoundsInRoot()
            val inputBounds = composeTestRule.onNodeWithTag("chat_composer_input").getBoundsInRoot()
            val attachCenterY = (attachBounds.top.value + attachBounds.bottom.value) / 2f
            val inputCenterY = (inputBounds.top.value + inputBounds.bottom.value) / 2f
            assertTrue(
                "Expected attach button and empty input centers to align (attach=$attachCenterY, input=$inputCenterY)",
                abs(attachCenterY - inputCenterY) <= 1.5f,
            )

            // 4. Whitespace-only input: send remains hidden and unavailable
            composeTestRule.onNodeWithTag("chat_composer_input").performTextInput("   \n\t  ")
            composeTestRule.waitForIdle()
            assertFalse(viewModel.uiState.value.shouldShowSendButton)
            assertFalse(viewModel.uiState.value.canSendComposer)
            composeTestRule.onNodeWithTag("send_message_button").assertDoesNotExist()
        } finally {
            store.clear()
            ShadowLooper.idleMainLooper()
        }
    }

    @Test
    fun singleLineAndMultilineInput_alignsControlsExpandsNaturallyAndDisappearsOnClear() {
        val (store, viewModel) = createMockViewModel()
        try {
            composeTestRule.setContent {
                TrayiTheme(themePreference = ThemePreference.DARK) {
                    TrayiApp(viewModel = viewModel)
                }
            }
            waitForMockModelReady(viewModel)

            // 2. Single-line message: circular upward-arrow send button appears and vertically centers
            composeTestRule.onNodeWithTag("chat_composer_input").performTextInput("Single line message")
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("send_message_button")
                .assertIsDisplayed()
                .assertIsEnabled()
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)

            val containerSingle = composeTestRule.onNodeWithTag("chat_composer_container").getBoundsInRoot()
            val attachSingle = composeTestRule.onNodeWithTag("attach_file_button").getBoundsInRoot()
            val inputSingle = composeTestRule.onNodeWithTag("chat_composer_input").getBoundsInRoot()
            val sendSingle = composeTestRule.onNodeWithTag("send_message_button").getBoundsInRoot()

            val attachCenterY = (attachSingle.top.value + attachSingle.bottom.value) / 2f
            val inputCenterY = (inputSingle.top.value + inputSingle.bottom.value) / 2f
            val sendCenterY = (sendSingle.top.value + sendSingle.bottom.value) / 2f
            assertTrue(
                "Single-line attach/input/send vertical centers must match (attach=$attachCenterY, input=$inputCenterY, send=$sendCenterY)",
                abs(attachCenterY - inputCenterY) <= 1.5f && abs(sendCenterY - inputCenterY) <= 1.5f,
            )
            assertTrue(
                "Input must not overlap or push Send outside composer",
                attachSingle.right <= inputSingle.left &&
                    inputSingle.right <= sendSingle.left &&
                    sendSingle.right <= containerSingle.right,
            )

            // 3. Multiline message: composer expands naturally, controls anchor at bottom without overlap
            val singleHeight = containerSingle.bottom.value - containerSingle.top.value
            composeTestRule.onNodeWithTag("chat_composer_input")
                .performTextReplacement("Line one\nLine two\nLine three\nLine four")
            composeTestRule.waitForIdle()

            val containerMulti = composeTestRule.onNodeWithTag("chat_composer_container").getBoundsInRoot()
            val attachMulti = composeTestRule.onNodeWithTag("attach_file_button").getBoundsInRoot()
            val inputMulti = composeTestRule.onNodeWithTag("chat_composer_input").getBoundsInRoot()
            val sendMulti = composeTestRule.onNodeWithTag("send_message_button").getBoundsInRoot()

            val multiHeight = containerMulti.bottom.value - containerMulti.top.value
            assertTrue(
                "Multiline composer height ($multiHeight) must exceed single-line height ($singleHeight)",
                multiHeight > singleHeight + 20f,
            )
            assertTrue(
                "Multiline action buttons must remain bottom-aligned together",
                abs(attachMulti.bottom.value - sendMulti.bottom.value) <= 1.5f,
            )
            assertTrue(
                "Multiline text must not overlap or clip Send button",
                inputMulti.right <= sendMulti.left && sendMulti.right <= containerMulti.right,
            )

            // 3b. 7+ lines caps growth via maxLines=5 while keeping controls bottom-aligned and non-overlapping
            val fourLineHeight = multiHeight
            composeTestRule.onNodeWithTag("chat_composer_input")
                .performTextReplacement("L1\nL2\nL3\nL4\nL5\nL6\nL7")
            composeTestRule.waitForIdle()
            val sevenLineContainer = composeTestRule.onNodeWithTag("chat_composer_container").getBoundsInRoot()
            val sevenLineSend = composeTestRule.onNodeWithTag("send_message_button").getBoundsInRoot()
            val sevenLineAttach = composeTestRule.onNodeWithTag("attach_file_button").getBoundsInRoot()
            val sevenLineHeight = sevenLineContainer.bottom.value - sevenLineContainer.top.value
            assertTrue(
                "Composer height ($sevenLineHeight) must stay bounded when exceeding maxLines=5 (4-line=$fourLineHeight)",
                sevenLineHeight <= fourLineHeight * 1.45f,
            )
            assertTrue(abs(sevenLineAttach.bottom.value - sevenLineSend.bottom.value) <= 1.5f)

            // 7. Clearing text removes send button again
            composeTestRule.onNodeWithTag("chat_composer_input").performTextReplacement("")
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("send_message_button").assertDoesNotExist()
        } finally {
            store.clear()
            ShadowLooper.idleMainLooper()
        }
    }

    @Test
    fun attachmentsAndTextPlusAttachment_showSendDispatchAndHideOnRemoval() {
        val (store, viewModel) = createMockViewModel()
        try {
            composeTestRule.setContent {
                TrayiTheme(themePreference = ThemePreference.DARK) {
                    TrayiApp(viewModel = viewModel)
                }
            }
            waitForMockModelReady(viewModel)

            // 5. Attachment only: stage supported attachment -> Send appears
            viewModel.stageAttachmentSources(listOf(csvAttachment("budget.csv")))
            composeTestRule.waitUntil(timeoutMillis = 3_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.stagedAttachments.any {
                    it.fileName == "budget.csv" && it.state == AttachmentProcessingState.READY
                }
            }
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("send_message_button")
                .assertIsDisplayed()
                .assertIsEnabled()

            // 7. Remove all attachments with empty text -> Send disappears
            val stagedId = viewModel.uiState.value.stagedAttachments.first().id
            composeTestRule.onNodeWithTag("remove_attachment_$stagedId").performClick()
            composeTestRule.waitForIdle()
            assertTrue(viewModel.uiState.value.stagedAttachments.isEmpty())
            composeTestRule.onNodeWithTag("send_message_button").assertDoesNotExist()

            // 6. Text plus attachment: stage file + enter text -> Send dispatches both
            viewModel.stageAttachmentSources(listOf(csvAttachment("report.csv")))
            composeTestRule.waitUntil(timeoutMillis = 3_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.stagedAttachments.any {
                    it.fileName == "report.csv" && it.state == AttachmentProcessingState.READY
                }
            }
            composeTestRule.onNodeWithTag("chat_composer_input").performTextInput("Analyze this CSV")
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("send_message_button")
                .assertIsDisplayed()
                .assertIsEnabled()
                .performClick()

            composeTestRule.waitUntil(timeoutMillis = 10_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.generationState is GenerationState.Completed
            }
            composeTestRule.waitForIdle()

            val userMessage = viewModel.uiState.value.activeConversation!!
                .messages.first { it.role == MessageRole.USER }
            assertEquals("Analyze this CSV", userMessage.content)
            val sentAttachments = userMessage.parts.filterIsInstance<MessagePart.AttachmentRef>()
            assertEquals(1, sentAttachments.size)
            assertEquals("report.csv", sentAttachments.first().fileName)

            // After send, composer is empty and send button disappears again
            composeTestRule.onNodeWithTag("send_message_button").assertDoesNotExist()
        } finally {
            store.clear()
            ShadowLooper.idleMainLooper()
        }
    }

    @Test
    fun streamingState_replacesSendWithStopAndCancelsCleanly() {
        val steps = Channel<StreamStep>(Channel.UNLIMITED)
        val (store, viewModel) = createControllableOpenRouterViewModel(steps)
        try {
            composeTestRule.setContent {
                TrayiTheme(themePreference = ThemePreference.DARK) {
                    TrayiApp(viewModel = viewModel)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.providerProfiles.any { it.id == "profile_openrouter_blueprint" }
            }
            viewModel.selectModel("profile_openrouter_blueprint", "openrouter/free")
            composeTestRule.onNodeWithTag("chat_composer_input").performTextInput("Stream test")
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("send_message_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.generationState is GenerationState.Submitting
            }
            steps.trySend(StreamStep.Chunk("Partial stream..."))
            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.generationState is GenerationState.Streaming
            }
            composeTestRule.waitForIdle()

            // 8. Streaming response: Stop action replaces Send and cancels generation
            composeTestRule.onNodeWithTag("send_message_button").assertDoesNotExist()
            composeTestRule.onNodeWithTag("stop_generation_button")
                .assertIsDisplayed()
                .assertIsEnabled()
                .performClick()

            composeTestRule.waitUntil(timeoutMillis = 5_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.generationState is GenerationState.Cancelled
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("stop_generation_button").assertDoesNotExist()
            composeTestRule.onNodeWithTag("send_message_button").assertDoesNotExist()
        } finally {
            steps.close()
            store.clear()
            ShadowLooper.idleMainLooper()
        }
    }

    @Test
    fun navigationAndImeIntegration_composerDoesNotOverlapBottomNav() {
        val (store, viewModel) = createMockViewModel()
        try {
            composeTestRule.setContent {
                TrayiTheme(themePreference = ThemePreference.DARK) {
                    Box(modifier = Modifier.fillMaxSize()) {
                        TrayiApp(viewModel = viewModel)
                    }
                }
            }
            waitForMockModelReady(viewModel)

            // 10. Composer remains cleanly above bottom navigation bar
            val composerBounds = composeTestRule.onNodeWithTag("chat_composer_container").getBoundsInRoot()
            val navBounds = composeTestRule.onNodeWithTag("bottom_navigation_bar").getBoundsInRoot()
            assertTrue(
                "Composer bottom (${composerBounds.bottom}) must stay above bottom nav top (${navBounds.top})",
                composerBounds.bottom <= navBounds.top,
            )

            // Switch tabs and return to Chat: composer remains positioned above bottom nav without overlap
            composeTestRule.onNodeWithTag("nav_item_models").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("nav_item_conversations").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("nav_item_chat").performClick()
            composeTestRule.waitForIdle()

            val composerAfterNav = composeTestRule.onNodeWithTag("chat_composer_container").getBoundsInRoot()
            val navAfterNav = composeTestRule.onNodeWithTag("bottom_navigation_bar").getBoundsInRoot()
            assertTrue(composerAfterNav.bottom <= navAfterNav.top)
        } finally {
            store.clear()
            ShadowLooper.idleMainLooper()
        }
    }

    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h568dp")
    fun smallScreenAndLargeFontScale_preserveLayoutFitAndTouchTargets() {
        val (store, viewModel) = createMockViewModel()
        try {
            composeTestRule.setContent {
                val baseDensity = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(
                        density = baseDensity.density,
                        fontScale = 1.6f,
                    ),
                ) {
                    TrayiTheme(themePreference = ThemePreference.DARK) {
                        TrayiApp(viewModel = viewModel)
                    }
                }
            }
            waitForMockModelReady(viewModel)

            // 11 & 12. Small screen (320dp) + increased font scale (1.6x)
            composeTestRule.onNodeWithTag("chat_composer_input").performTextInput("Compact screen")
            composeTestRule.waitForIdle()

            val container = composeTestRule.onNodeWithTag("chat_composer_container").getBoundsInRoot()
            val attach = composeTestRule.onNodeWithTag("attach_file_button").getBoundsInRoot()
            val input = composeTestRule.onNodeWithTag("chat_composer_input").getBoundsInRoot()
            val send = composeTestRule.onNodeWithTag("send_message_button").getBoundsInRoot()

            assertTrue("Composer must fit within 320dp width", container.left >= 0.dp && container.right <= 320.dp)
            assertTrue("Controls must not overlap horizontally", attach.right <= input.left && input.right <= send.left)
            assertTrue("Send button must stay inside composer", send.right <= container.right)

            composeTestRule.onNodeWithTag("attach_file_button")
                .assertIsDisplayed()
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
            composeTestRule.onNodeWithTag("send_message_button")
                .assertIsDisplayed()
                .assertIsEnabled()
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
        } finally {
            store.clear()
            ShadowLooper.idleMainLooper()
        }
    }

    private sealed interface StreamStep {
        data class Chunk(val delta: String) : StreamStep
        data object Complete : StreamStep
    }

    private fun createControllableOpenRouterViewModel(
        stepsChannel: Channel<StreamStep>,
    ): Pair<ViewModelStore, TrayiViewModel> {
        val repo = RoomTrayiRepository(db, attachmentStorageManager = storageManager)
        val vault = InMemoryDevCredentialVault()
        runBlocking {
            repo.initialize()
            val storedRef = vault.storeKey("openrouter_key", "sk-or-v1-test-key".toCharArray())
            val profile = ProviderProfile(
                id = "profile_openrouter_blueprint",
                displayName = "OpenRouter",
                providerType = ProviderType.OPENROUTER,
                baseUrl = "https://openrouter.ai/api/v1",
                defaultModelId = "openrouter/free",
                credentialRef = storedRef,
                isEnabled = true,
                isDevelopmentMock = false,
            )
            repo.upsertProviderProfile(profile)
        }
        val provider = object : ChatProvider {
            override val providerType: ProviderType = ProviderType.OPENROUTER
            override val displayName: String = "OpenRouter"
            override val isDevelopmentMock: Boolean = false

            override suspend fun discoverModels(profile: ProviderProfile): Result<List<ModelInfo>> =
                Result.success(
                    listOf(
                        ModelInfo(
                            id = "openrouter/free",
                            displayName = "OpenRouter Free",
                            providerType = ProviderType.OPENROUTER,
                            providerProfileId = profile.id,
                            capabilities = ModelCapabilities(supportsStreaming = true),
                        ),
                    ),
                )

            override fun streamChat(
                profile: ProviderProfile,
                model: ModelInfo,
                messages: List<ChatMessage>,
                config: GenerationConfig,
            ): Flow<ChatChunk> = flow {
                for (step in stepsChannel) {
                    when (step) {
                        is StreamStep.Chunk -> emit(ChatChunk(deltaText = step.delta))
                        StreamStep.Complete -> {
                            emit(ChatChunk(deltaText = "", isFinal = true))
                            return@flow
                        }
                    }
                }
            }

            override suspend fun testConnection(profile: ProviderProfile): ConnectionTestResult =
                ConnectionTestResult(success = true, headline = "Connected", detail = "OK")
        }
        val registry = ProviderRegistry(
            listOf(
                DevelopmentMockProvider(0L),
                provider,
            ),
        )
        val container = TrayiContainer(
            credentialVault = vault,
            repository = repo,
            providerRegistry = registry,
        )
        val store = ViewModelStore()
        val vm = ViewModelProvider(
            store,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = TrayiViewModel(container) as T
            },
        )[TrayiViewModel::class.java]
        return store to vm
    }
}
