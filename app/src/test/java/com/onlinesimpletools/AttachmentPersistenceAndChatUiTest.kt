package com.onlinesimpletools

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.onlinesimpletools.trayi.ai.contracts.ChatMessage
import com.onlinesimpletools.trayi.ai.contracts.GenerationState
import com.onlinesimpletools.trayi.ai.contracts.MessagePart
import com.onlinesimpletools.trayi.ai.contracts.MessageRole
import com.onlinesimpletools.trayi.ai.providers.mock.DevelopmentMockProvider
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * End-to-end Robolectric persistence, cleanup, secret-free export, and Jetpack Compose Chat UI
 * tests for multi-format file attachments.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentPersistenceAndChatUiTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var attachmentRoot: File
    private lateinit var storageManager: AttachmentStorageManager
    private lateinit var db: TrayiDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        attachmentRoot = File(context.noBackupFilesDir, "trayi_ui_att_test_${System.nanoTime()}")
        attachmentRoot.mkdirs()
        storageManager = AttachmentStorageManager(attachmentRoot)
        db = TrayiDatabase.createInMemory(context)
    }

    @After
    fun tearDown() {
        db.close()
        attachmentRoot.deleteRecursively()
    }

    @Test
    fun roomPersistsRestoresDegradesMissingFilesCleansUpOnDeleteAndExportsSecretFreeV2() = runBlocking {
        val repo = RoomTrayiRepository(db, attachmentStorageManager = storageManager)
        repo.initialize()

        val conv = repo.createConversation(
            providerProfileId = "dev_mock",
            modelId = "mock/trayi-fast",
            title = "Attachment Persistence Test",
        )

        // Stage and promote a managed file into the conversation directory
        val staged = storageManager.stageStream(
            attachmentId = "att_persist_1",
            sanitizedFileName = "notes.txt",
            inputStream = ByteArrayInputStream("Important quarterly findings.".toByteArray()),
            maxBytes = 1024 * 1024,
        )
        val promoted = storageManager.promoteToConversation(
            conversationId = conv.id,
            managedFilePath = staged.file.absolutePath,
            previewFilePath = null,
            derivedImagePaths = emptyList(),
        )
        val promotedPath = promoted.managedFilePath
        assertNotNull(promotedPath)
        assertTrue(File(promotedPath!!).exists())

        val userMsg = ChatMessage(
            id = "msg_att_1",
            conversationId = conv.id,
            role = MessageRole.USER,
            content = "Review this file",
            parts = listOf(
                MessagePart.Text("Review this file"),
                MessagePart.AttachmentRef(
                    id = "att_persist_1",
                    fileName = "notes.txt",
                    mimeType = "text/plain",
                    sizeBytes = staged.bytesCopied,
                    category = "TEXT",
                    managedFilePath = promotedPath,
                    extractedText = "Important quarterly findings.",
                    deliverySummary = "Extracted text",
                ),
            ),
        )
        repo.upsertConversation(conv.copy(messages = listOf(userMsg)))

        // Reload and verify restoration
        val restored = repo.getConversationOnce(conv.id)!!
        assertEquals(1, restored.messages.size)
        val att = restored.messages.first().parts.filterIsInstance<MessagePart.AttachmentRef>().first()
        assertEquals("notes.txt", att.fileName)
        assertEquals("Important quarterly findings.", att.extractedText)
        assertTrue(att.isManagedFileAvailable)

        // Secret-free JSON export v2 contains attachment metadata but zero raw paths or secrets
        val exportedJson = repo.exportConversationsSecretFreeJson()
        assertTrue(exportedJson.contains("\"schemaVersion\": 2") || exportedJson.contains("\"schemaVersion\":2"))
        assertTrue(exportedJson.contains("notes.txt"))
        assertFalse("Export must not leak local filesystem paths", exportedJson.contains(attachmentRoot.absolutePath))

        // Delete the managed file externally -> repository degrades gracefully on reload
        assertTrue(File(promotedPath).delete())
        val afterExternalDelete = repo.getConversationOnce(conv.id)!!
        val degradedAtt = afterExternalDelete.messages.first().parts.filterIsInstance<MessagePart.AttachmentRef>().first()
        assertFalse(degradedAtt.isManagedFileAvailable)
        assertEquals("Important quarterly findings.", degradedAtt.extractedText)

        // Create another file in the conversation dir, then delete conversation -> directory wiped
        val leftover = File(File(attachmentRoot, "conversations/${conv.id}"), "extra.bin")
        leftover.parentFile?.mkdirs()
        leftover.writeBytes(byteArrayOf(1, 2, 3))
        assertTrue(leftover.exists())

        repo.deleteConversation(conv.id)
        assertFalse("Conversation attachment directory must be deleted on conversation removal", leftover.exists())
    }

    @Test
    fun chatUi_stagesAttachmentsHandlesFailedRemovalSendsAttachmentOnlyAndOpensPreviewDialog() {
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
        val viewModelStore = ViewModelStore()
        val viewModel = ViewModelProvider(
            viewModelStore,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T = TrayiViewModel(container) as T
            },
        )[TrayiViewModel::class.java]

        try {
            composeTestRule.setContent {
                TrayiTheme(themePreference = ThemePreference.DARK) {
                    TrayiApp(viewModel = viewModel)
                }
            }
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

            // Initially Send is disabled (empty composer, no attachments)
            composeTestRule.onNodeWithTag("send_message_button").assertIsNotEnabled()

            // Stage one valid CSV and one blocked ELF executable
            val validCsv = AttachmentSource(
                sourceId = "uri://sales.csv",
                displayName = "sales.csv",
                declaredMimeType = "text/csv",
                declaredSizeBytes = 24L,
                openStream = { ByteArrayInputStream("Item,Price\nWidget,19.99\n".toByteArray()) },
            )
            val blockedElf = AttachmentSource(
                sourceId = "uri://bad.bin",
                displayName = "bad.txt",
                declaredMimeType = "text/plain",
                declaredSizeBytes = 8L,
                openStream = {
                    ByteArrayInputStream(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1, 0))
                },
            )
            viewModel.stageAttachmentSources(listOf(validCsv, blockedElf))
            composeTestRule.waitUntil(timeoutMillis = 3_000) {
                ShadowLooper.idleMainLooper()
                val staged = viewModel.uiState.value.stagedAttachments
                staged.size == 2 &&
                    staged.any { it.fileName == "sales.csv" && it.state == AttachmentProcessingState.READY } &&
                    staged.any { it.fileName == "bad.txt" && it.state == AttachmentProcessingState.FAILED }
            }
            composeTestRule.waitForIdle()

            // Staged strip displays cards, and Send stays disabled while a failed attachment is staged
            composeTestRule.onNodeWithTag("staged_attachment_strip").assertIsDisplayed()
            composeTestRule.onNodeWithText("sales.csv").assertIsDisplayed()
            composeTestRule.onNodeWithTag("send_message_button").assertIsNotEnabled()

            // Scroll the LazyRow to the failed card and click its remove button
            val failedId = viewModel.uiState.value.stagedAttachments.first { it.fileName == "bad.txt" }.id
            composeTestRule.onNodeWithTag("staged_attachment_strip")
                .performScrollToNode(hasTestTag("staged_attachment_$failedId"))
            composeTestRule.onNodeWithTag("remove_attachment_$failedId").performClick()
            composeTestRule.waitUntil(timeoutMillis = 3_000) {
                ShadowLooper.idleMainLooper()
                viewModel.uiState.value.stagedAttachments.size == 1 &&
                    viewModel.uiState.value.canSendComposer
            }
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("send_message_button").assertIsEnabled()

            // Send attachment-only turn (blank prompt text) and wait for streaming completion
            composeTestRule.onNodeWithTag("send_message_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 10_000) {
                ShadowLooper.idleMainLooper()
                val state = viewModel.uiState.value
                val msgs = state.activeConversation?.messages.orEmpty()
                state.generationState is GenerationState.Completed &&
                    msgs.size >= 2 &&
                    msgs.any {
                        it.role == MessageRole.USER && it.parts.filterIsInstance<MessagePart.AttachmentRef>().isNotEmpty()
                    }
            }
            composeTestRule.waitForIdle()

            // Staged strip cleared and message bubble renders the persisted attachment card
            val sentAttachment = viewModel.uiState.value.activeConversation!!
                .messages.first { it.role == MessageRole.USER }
                .parts.filterIsInstance<MessagePart.AttachmentRef>()
                .first()
            assertEquals("sales.csv", sentAttachment.fileName)
            assertTrue(viewModel.uiState.value.stagedAttachments.isEmpty())

            // Scroll to attachment card inside chat message bubble -> Preview dialog opens
            composeTestRule.onNodeWithTag("chat_message_list")
                .performScrollToNode(hasTestTag("message_attachment_${sentAttachment.id}"))
            composeTestRule.onNodeWithTag("message_attachment_${sentAttachment.id}").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("attachment_preview_dialog").assertExists()
            composeTestRule.onNodeWithTag("copy_extracted_text_button").assertExists()
            composeTestRule.onNodeWithTag("close_attachment_preview_button").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("attachment_preview_dialog").assertDoesNotExist()
        } finally {
            viewModelStore.clear()
            ShadowLooper.idleMainLooper()
        }
    }
}
