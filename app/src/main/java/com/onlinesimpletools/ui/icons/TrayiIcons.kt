package com.onlinesimpletools.ui.icons

import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.onlinesimpletools.R
import com.onlinesimpletools.trayi.ai.contracts.ProviderType

/**
 * Standardized icon sizes for Trayi's Material Symbols Rounded icon system.
 */
object TrayiIconSize {
    /** Compact metadata, inline banners, badges, and button leading icons. */
    val Compact: Dp = 16.dp

    /** Action buttons, chips, and compact toolbars. */
    val Small: Dp = 18.dp

    /** Card headers, settings rows, and list item leading icons. */
    val Medium: Dp = 20.dp

    /** Standard Material 3 navigation, IconButton, and primary action icons. */
    val Default: Dp = 24.dp

    /** Highlighted empty-state badge icons. */
    val Large: Dp = 28.dp

    /** Full empty-state illustration icons. */
    val EmptyState: Dp = 36.dp
}

/**
 * Type-safe handle for a locally bundled Google Material Symbols Rounded Android Vector Drawable.
 */
@Immutable
@JvmInline
value class TrayiIconResource(@DrawableRes val resId: Int)

/**
 * Centralized catalog of locally bundled Google Material Symbols Rounded icons (Apache License 2.0).
 *
 * Primary style: Material Symbols Rounded (Outlined, 24dp optical size, weight 400).
 * Complementary style: Material Symbols Rounded Filled (FILL=1) reserved intentionally for
 * active navigation destinations, primary composer Send/Stop buttons, and active model selection.
 */
object TrayiIcons {
    // Bottom Navigation & Navigation Rail (unselected = outlined, selected = filled)
    val Chat = TrayiIconResource(R.drawable.ic_ms_chat_bubble_rounded)
    val ChatSelected = TrayiIconResource(R.drawable.ic_ms_chat_bubble_rounded_filled)
    val Conversations = TrayiIconResource(R.drawable.ic_ms_forum_rounded)
    val ConversationsSelected = TrayiIconResource(R.drawable.ic_ms_forum_rounded_filled)
    val Models = TrayiIconResource(R.drawable.ic_ms_hub_rounded)
    val ModelsSelected = TrayiIconResource(R.drawable.ic_ms_hub_rounded_filled)
    val Settings = TrayiIconResource(R.drawable.ic_ms_settings_rounded)
    val SettingsSelected = TrayiIconResource(R.drawable.ic_ms_settings_rounded_filled)

    // Chat Composer & Message Actions
    val Send = TrayiIconResource(R.drawable.ic_ms_send_rounded_filled)
    val Stop = TrayiIconResource(R.drawable.ic_ms_stop_rounded_filled)
    val NewChat = TrayiIconResource(R.drawable.ic_ms_add_comment_rounded)
    val Copy = TrayiIconResource(R.drawable.ic_ms_content_copy_rounded)
    val Edit = TrayiIconResource(R.drawable.ic_ms_edit_rounded)
    val Dropdown = TrayiIconResource(R.drawable.ic_ms_keyboard_arrow_down_rounded)
    val Refresh = TrayiIconResource(R.drawable.ic_ms_refresh_rounded)

    // Provider Management & Credentials
    val CloudProvider = TrayiIconResource(R.drawable.ic_ms_cloud_rounded)
    val LocalHost = TrayiIconResource(R.drawable.ic_ms_computer_rounded)
    val RouterHub = TrayiIconResource(R.drawable.ic_ms_hub_rounded)
    val EndpointServer = TrayiIconResource(R.drawable.ic_ms_dns_rounded)
    val DevMock = TrayiIconResource(R.drawable.ic_ms_science_rounded)
    val Key = TrayiIconResource(R.drawable.ic_ms_key_rounded)
    val KeyOff = TrayiIconResource(R.drawable.ic_ms_key_off_rounded)
    val Configure = TrayiIconResource(R.drawable.ic_ms_tune_rounded)
    val NetworkCheck = TrayiIconResource(R.drawable.ic_ms_network_check_rounded)
    val Visibility = TrayiIconResource(R.drawable.ic_ms_visibility_rounded)
    val VisibilityOff = TrayiIconResource(R.drawable.ic_ms_visibility_off_rounded)
    val OpenInNew = TrayiIconResource(R.drawable.ic_ms_open_in_new_rounded)

    // Model Catalog, Search & Filters
    val ModelChip = TrayiIconResource(R.drawable.ic_ms_memory_rounded)
    val Search = TrayiIconResource(R.drawable.ic_ms_search_rounded)
    val Close = TrayiIconResource(R.drawable.ic_ms_close_rounded)
    val SelectedCheck = TrayiIconResource(R.drawable.ic_ms_check_circle_rounded_filled)
    val Tools = TrayiIconResource(R.drawable.ic_ms_build_rounded)
    val Add = TrayiIconResource(R.drawable.ic_ms_add_rounded)

    // Status, Feedback & General Actions
    val Info = TrayiIconResource(R.drawable.ic_ms_info_rounded)
    val Warning = TrayiIconResource(R.drawable.ic_ms_warning_rounded)
    val Error = TrayiIconResource(R.drawable.ic_ms_error_rounded)
    val Success = TrayiIconResource(R.drawable.ic_ms_check_circle_rounded)
    val MoreVert = TrayiIconResource(R.drawable.ic_ms_more_vert_rounded)
    val Delete = TrayiIconResource(R.drawable.ic_ms_delete_rounded)
    val DeleteForever = TrayiIconResource(R.drawable.ic_ms_delete_forever_rounded)

    // Settings, Privacy & Security
    val Lock = TrayiIconResource(R.drawable.ic_ms_lock_rounded)
    val Policy = TrayiIconResource(R.drawable.ic_ms_policy_rounded)
    val Security = TrayiIconResource(R.drawable.ic_ms_security_rounded)
    val Shield = TrayiIconResource(R.drawable.ic_ms_shield_rounded)
    val Download = TrayiIconResource(R.drawable.ic_ms_download_rounded)

    // File Attachments & Media Formats
    val AttachFile = TrayiIconResource(R.drawable.ic_ms_attach_file_rounded)
    val Document = TrayiIconResource(R.drawable.ic_ms_description_rounded)
    val Image = TrayiIconResource(R.drawable.ic_ms_image_rounded)
    val Spreadsheet = TrayiIconResource(R.drawable.ic_ms_table_chart_rounded)
    val Presentation = TrayiIconResource(R.drawable.ic_ms_slideshow_rounded)
    val Code = TrayiIconResource(R.drawable.ic_ms_code_rounded)
    val AudioFile = TrayiIconResource(R.drawable.ic_ms_audio_file_rounded)
    val VideoFile = TrayiIconResource(R.drawable.ic_ms_movie_rounded)

    /**
     * Maps each provider category to a semantically appropriate Material Symbol while keeping
     * general-purpose UI actions visually distinct from provider archetypes.
     */
    fun forProviderType(providerType: ProviderType): TrayiIconResource = when (providerType) {
        ProviderType.DEVELOPMENT_MOCK -> DevMock
        ProviderType.OLLAMA -> LocalHost
        ProviderType.OPENROUTER -> RouterHub
        ProviderType.OPENAI,
        ProviderType.ANTHROPIC,
        ProviderType.GEMINI,
        -> CloudProvider
        ProviderType.OPENAI_COMPATIBLE -> EndpointServer
    }

    /**
     * Maps an attachment category name to its Material Symbol icon.
     */
    fun forAttachmentCategory(category: String): TrayiIconResource = when (category.uppercase()) {
        "IMAGE" -> Image
        "PDF", "DOCUMENT", "TEXT" -> Document
        "SPREADSHEET", "DATA" -> Spreadsheet
        "PRESENTATION" -> Presentation
        "CODE" -> Code
        "AUDIO" -> AudioFile
        "VIDEO" -> VideoFile
        else -> AttachFile
    }

    /** Complete set of bundled icon resources for integrity verification in tests. */
    val allResources: List<TrayiIconResource> = listOf(
        Chat,
        ChatSelected,
        Conversations,
        ConversationsSelected,
        Models,
        ModelsSelected,
        Settings,
        SettingsSelected,
        Send,
        Stop,
        NewChat,
        Copy,
        Edit,
        Dropdown,
        Refresh,
        CloudProvider,
        LocalHost,
        RouterHub,
        EndpointServer,
        DevMock,
        Key,
        KeyOff,
        Configure,
        NetworkCheck,
        Visibility,
        VisibilityOff,
        OpenInNew,
        ModelChip,
        Search,
        Close,
        SelectedCheck,
        Tools,
        Add,
        Info,
        Warning,
        Error,
        Success,
        MoreVert,
        Delete,
        DeleteForever,
        Lock,
        Policy,
        Security,
        Shield,
        Download,
        AttachFile,
        Document,
        Image,
        Spreadsheet,
        Presentation,
        Code,
        AudioFile,
        VideoFile,
    )
}

/**
 * Renders a locally bundled Material Symbols Rounded icon with consistent sizing and Material 3
 * tint inheritance (preserving disabled states, navigation states, and dark/light contrast).
 */
@Composable
fun TrayiIcon(
    icon: TrayiIconResource,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    size: Dp = TrayiIconSize.Default,
    tint: Color = LocalContentColor.current,
) {
    Icon(
        painter = painterResource(id = icon.resId),
        contentDescription = contentDescription,
        tint = tint,
        modifier = modifier.size(size),
    )
}
