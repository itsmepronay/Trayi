package com.onlinesimpletools.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

enum class ThemePreference {
    SYSTEM,
    LIGHT,
    DARK,
}

@Immutable
data class TrayiExtendedColors(
    val codeSurface: Color,
    val codeHeader: Color,
    val codeText: Color,
    val syntaxKeyword: Color,
    val syntaxString: Color,
    val syntaxComment: Color,
    val syntaxType: Color,
    val success: Color,
    val successContainer: Color,
    val userBubble: Color,
    val userBubbleBorder: Color,
)

val LocalTrayiColors = staticCompositionLocalOf {
    TrayiExtendedColors(
        codeSurface = LightCodeSurface,
        codeHeader = LightCodeHeader,
        codeText = LightCodeText,
        syntaxKeyword = SyntaxKeyword,
        syntaxString = SyntaxString,
        syntaxComment = SyntaxComment,
        syntaxType = SyntaxType,
        success = LightSuccess,
        successContainer = LightSuccessContainer,
        userBubble = LightUserBubble,
        userBubbleBorder = LightUserBubbleBorder,
    )
}

private val TrayiLightColorScheme = lightColorScheme(
    primary = LightPrimary,
    onPrimary = LightOnPrimary,
    primaryContainer = LightPrimaryContainer,
    onPrimaryContainer = LightOnPrimaryContainer,
    secondary = LightSecondary,
    onSecondary = LightOnSecondary,
    secondaryContainer = LightSecondaryContainer,
    onSecondaryContainer = LightOnSecondaryContainer,
    tertiary = LightTertiary,
    onTertiary = LightOnTertiary,
    tertiaryContainer = LightTertiaryContainer,
    onTertiaryContainer = LightOnTertiaryContainer,
    background = LightBackground,
    onBackground = LightOnBackground,
    surface = LightSurface,
    onSurface = LightOnSurface,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = LightOnSurfaceVariant,
    surfaceContainerLowest = LightSurfaceContainerLowest,
    surfaceContainerLow = LightSurfaceContainerLow,
    surfaceContainer = LightSurfaceContainer,
    surfaceContainerHigh = LightSurfaceContainerHigh,
    outline = LightOutline,
    outlineVariant = LightOutlineVariant,
    error = LightError,
    onError = LightOnError,
    errorContainer = LightErrorContainer,
    onErrorContainer = LightOnErrorContainer,
)

private val TrayiDarkColorScheme = darkColorScheme(
    primary = DarkPrimary,
    onPrimary = DarkOnPrimary,
    primaryContainer = DarkPrimaryContainer,
    onPrimaryContainer = DarkOnPrimaryContainer,
    secondary = DarkSecondary,
    onSecondary = DarkOnSecondary,
    secondaryContainer = DarkSecondaryContainer,
    onSecondaryContainer = DarkOnSecondaryContainer,
    tertiary = DarkTertiary,
    onTertiary = DarkOnTertiary,
    tertiaryContainer = DarkTertiaryContainer,
    onTertiaryContainer = DarkOnTertiaryContainer,
    background = DarkBackground,
    onBackground = DarkOnBackground,
    surface = DarkSurface,
    onSurface = DarkOnSurface,
    surfaceVariant = DarkSurfaceVariant,
    onSurfaceVariant = DarkOnSurfaceVariant,
    surfaceContainerLowest = DarkSurfaceContainerLowest,
    surfaceContainerLow = DarkSurfaceContainerLow,
    surfaceContainer = DarkSurfaceContainer,
    surfaceContainerHigh = DarkSurfaceContainerHigh,
    outline = DarkOutline,
    outlineVariant = DarkOutlineVariant,
    error = DarkError,
    onError = DarkOnError,
    errorContainer = DarkErrorContainer,
    onErrorContainer = DarkOnErrorContainer,
)

val TrayiShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun TrayiTheme(
    themePreference: ThemePreference = ThemePreference.SYSTEM,
    content: @Composable () -> Unit,
) {
    val useDarkTheme = when (themePreference) {
        ThemePreference.SYSTEM -> isSystemInDarkTheme()
        ThemePreference.LIGHT -> false
        ThemePreference.DARK -> true
    }

    val colorScheme = if (useDarkTheme) TrayiDarkColorScheme else TrayiLightColorScheme
    val extendedColors = if (useDarkTheme) {
        TrayiExtendedColors(
            codeSurface = DarkCodeSurface,
            codeHeader = DarkCodeHeader,
            codeText = DarkCodeText,
            syntaxKeyword = SyntaxKeyword,
            syntaxString = SyntaxString,
            syntaxComment = SyntaxComment,
            syntaxType = SyntaxType,
            success = DarkSuccess,
            successContainer = DarkSuccessContainer,
            userBubble = DarkUserBubble,
            userBubbleBorder = DarkUserBubbleBorder,
        )
    } else {
        TrayiExtendedColors(
            codeSurface = LightCodeSurface,
            codeHeader = LightCodeHeader,
            codeText = LightCodeText,
            syntaxKeyword = SyntaxKeyword,
            syntaxString = SyntaxString,
            syntaxComment = SyntaxComment,
            syntaxType = SyntaxType,
            success = LightSuccess,
            successContainer = LightSuccessContainer,
            userBubble = LightUserBubble,
            userBubbleBorder = LightUserBubbleBorder,
        )
    }

    CompositionLocalProvider(LocalTrayiColors provides extendedColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = TrayiTypography,
            shapes = TrayiShapes,
            content = content,
        )
    }
}
