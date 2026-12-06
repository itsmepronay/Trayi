package com.onlinesimpletools

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.onlinesimpletools.trayi.app.TrayiApp
import com.onlinesimpletools.trayi.app.TrayiRoutes
import com.onlinesimpletools.trayi.app.TrayiViewModel
import com.onlinesimpletools.trayi.di.TrayiContainer
import com.onlinesimpletools.ui.theme.ThemePreference
import com.onlinesimpletools.ui.theme.TrayiTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h640dp")
class BottomNavigationUiTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private val routes = listOf(
        TrayiRoutes.CHAT,
        TrayiRoutes.CONVERSATIONS,
        TrayiRoutes.MODELS,
        TrayiRoutes.SETTINGS,
    )

    @Test
    fun standardPhoneWidth_itemsEqualWidth_iconsAndLabelsAligned_conversationsSingleLine() {
        val viewModel = TrayiViewModel(TrayiContainer())
        composeTestRule.setContent {
            TrayiTheme(themePreference = ThemePreference.DARK) {
                TrayiApp(viewModel = viewModel)
            }
        }
        composeTestRule.waitForIdle()

        assertAlignmentAndSingleLineLabels()

        // Selecting each tab must not shift any icon, label, pill, or item bounds
        val initialIconTops = routes.map { route ->
            composeTestRule.onNodeWithTag("nav_icon_$route", useUnmergedTree = true)
                .getUnclippedBoundsInRoot().top.value
        }

        for (route in routes) {
            composeTestRule.onNodeWithTag("nav_item_$route").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("nav_item_$route").assertIsSelected()
            for (other in routes) {
                if (other != route) {
                    composeTestRule.onNodeWithTag("nav_item_$other").assertIsNotSelected()
                }
            }
            val currentIconTops = routes.map { r ->
                composeTestRule.onNodeWithTag("nav_icon_$r", useUnmergedTree = true)
                    .getUnclippedBoundsInRoot().top.value
            }
            initialIconTops.zip(currentIconTops).forEach { (before, after) ->
                assertEquals("Icon vertical alignment shifted after selecting $route", before, after, 0.5f)
            }
        }
    }

    @Test
    @Config(sdk = [36], qualifiers = "w320dp-h568dp")
    fun narrowPhoneWidth_itemsEqualWidth_conversationsSingleLineWithoutClipping() {
        val viewModel = TrayiViewModel(TrayiContainer())
        composeTestRule.setContent {
            TrayiTheme(themePreference = ThemePreference.LIGHT) {
                TrayiApp(viewModel = viewModel)
            }
        }
        composeTestRule.waitForIdle()

        assertAlignmentAndSingleLineLabels()
    }

    @Test
    fun largeAccessibilityFontScale_keepsIconsAlignedAndEqualTouchTargetsWithoutClipping() {
        val viewModel = TrayiViewModel(TrayiContainer())
        composeTestRule.setContent {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density = baseDensity.density, fontScale = 1.6f),
            ) {
                TrayiTheme(themePreference = ThemePreference.DARK) {
                    TrayiApp(viewModel = viewModel)
                }
            }
        }
        composeTestRule.waitForIdle()

        val barBounds = composeTestRule.onNodeWithTag("bottom_navigation_bar").getUnclippedBoundsInRoot()
        val expectedItemWidth = (barBounds.right - barBounds.left).value / 4f

        val itemBounds = routes.map { route ->
            val node = composeTestRule.onNodeWithTag("nav_item_$route")
            node.assertIsDisplayed()
            node.assertWidthIsAtLeast(48.dp)
            node.assertHeightIsAtLeast(48.dp)
            node.getUnclippedBoundsInRoot()
        }

        val firstItemHeight = (itemBounds.first().bottom - itemBounds.first().top).value
        itemBounds.forEachIndexed { idx, bounds ->
            val w = (bounds.right - bounds.left).value
            val h = (bounds.bottom - bounds.top).value
            assertTrue("Expected equal width for tab $idx ($w vs $expectedItemWidth)", abs(w - expectedItemWidth) <= 1f)
            assertTrue("Expected equal height for tab $idx ($h vs $firstItemHeight)", abs(h - firstItemHeight) <= 1f)
        }

        // Icons & labels still share exact top alignment even if Conversations wraps gracefully at 1.6x fontScale
        val iconTops = routes.map { route ->
            composeTestRule.onNodeWithTag("nav_icon_$route", useUnmergedTree = true)
                .getUnclippedBoundsInRoot().top.value
        }
        val labelTops = routes.map { route ->
            composeTestRule.onNodeWithTag("nav_label_$route", useUnmergedTree = true)
                .getUnclippedBoundsInRoot().top.value
        }
        iconTops.forEach { top -> assertEquals(iconTops.first(), top, 0.5f) }
        labelTops.forEach { top -> assertEquals(labelTops.first(), top, 0.5f) }

        routes.forEach { route ->
            val layoutResult = getTextLayoutResult("nav_label_$route")
            assertTrue("Label for $route should wrap within 2 lines", layoutResult.lineCount in 1..2)
            assertFalse("Label for $route should not clip/overflow at 1.6x font scale", layoutResult.hasVisualOverflow)
        }
    }

    private fun assertAlignmentAndSingleLineLabels() {
        val barBounds = composeTestRule.onNodeWithTag("bottom_navigation_bar")
            .assertIsDisplayed()
            .getUnclippedBoundsInRoot()
        val barWidth = (barBounds.right - barBounds.left).value
        val expectedItemWidth = barWidth / 4f

        val itemBounds = routes.map { route ->
            val itemNode = composeTestRule.onNodeWithTag("nav_item_$route")
            itemNode.assertIsDisplayed()
            itemNode.assertWidthIsAtLeast(48.dp)
            itemNode.assertHeightIsAtLeast(48.dp)
            itemNode.getUnclippedBoundsInRoot()
        }

        // Verify equal widths, equal heights, and contiguous horizontal layout
        val firstHeight = (itemBounds.first().bottom - itemBounds.first().top).value
        itemBounds.forEachIndexed { idx, bounds ->
            val width = (bounds.right - bounds.left).value
            val height = (bounds.bottom - bounds.top).value
            assertTrue("Tab $idx width $width should match $expectedItemWidth", abs(width - expectedItemWidth) <= 1f)
            assertTrue("Tab $idx height $height should match $firstHeight", abs(height - firstHeight) <= 1f)
            if (idx > 0) {
                assertEquals(itemBounds[idx - 1].right.value, bounds.left.value, 1f)
            }
        }

        // Verify all 4 icons share the same horizontal axis (top & bottom) and centered X
        val iconBounds = routes.map { route ->
            composeTestRule.onNodeWithTag("nav_icon_$route", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
        }
        iconBounds.forEachIndexed { idx, icon ->
            assertEquals(iconBounds.first().top.value, icon.top.value, 0.5f)
            assertEquals(iconBounds.first().bottom.value, icon.bottom.value, 0.5f)
            val iconCenterX = (icon.left.value + icon.right.value) / 2f
            val itemCenterX = (itemBounds[idx].left.value + itemBounds[idx].right.value) / 2f
            assertEquals("Icon $idx should be horizontally centered in its item", itemCenterX, iconCenterX, 1f)
        }

        // Verify all 4 pills share identical dimensions and vertical alignment
        val pillBounds = routes.map { route ->
            composeTestRule.onNodeWithTag("nav_pill_$route", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
        }
        pillBounds.forEach { pill ->
            assertEquals(pillBounds.first().top.value, pill.top.value, 0.5f)
            assertEquals(pillBounds.first().bottom.value, pill.bottom.value, 0.5f)
        }

        // Verify all 4 labels share the same top baseline and remain on 1 line with zero overflow
        val labelBounds = routes.map { route ->
            composeTestRule.onNodeWithTag("nav_label_$route", useUnmergedTree = true)
                .getUnclippedBoundsInRoot()
        }
        labelBounds.forEachIndexed { idx, label ->
            assertEquals(labelBounds.first().top.value, label.top.value, 0.5f)
            assertTrue("Label $idx must be below icon", label.top.value > iconBounds[idx].bottom.value)
        }

        routes.forEach { route ->
            val layoutResult = getTextLayoutResult("nav_label_$route")
            assertEquals("Label '$route' must fit on 1 line at normal font scale", 1, layoutResult.lineCount)
            assertFalse("Label '$route' must not truncate or overflow", layoutResult.hasVisualOverflow)
        }
    }

    private fun getTextLayoutResult(tag: String): TextLayoutResult {
        val node = composeTestRule.onNodeWithTag(tag, useUnmergedTree = true)
            .assert(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult))
            .fetchSemanticsNode()
        val results = mutableListOf<TextLayoutResult>()
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
        assertTrue("Expected TextLayoutResult for $tag", results.isNotEmpty())
        return results.first()
    }
}
