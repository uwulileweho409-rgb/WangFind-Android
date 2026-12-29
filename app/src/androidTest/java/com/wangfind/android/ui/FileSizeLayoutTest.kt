package com.wangfind.android.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.wangfind.android.model.Entry
import com.wangfind.android.model.Page
import com.wangfind.android.model.ThemeMode
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FileSizeLayoutTest {
    @get:Rule val compose = createComposeRule()

    // Recreate the signed API 31 home screenshot at 1080 px / 440 dpi with
    // its actual writer, historical label, byte counts and stacked actions.
    private val home = designData(Page.HOME)
    private val rows = listOf("概率论-90efd384.pdf" to 602L, "资料-90efd384.zip" to 169L)
        .mapIndexed { i, (name, size) ->
            val date = LocalDate.now().atTime(1, 8 - i).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            home.items.first { it.ext == name.substringAfterLast('.') }.copy(
                path = "/synthetic/Download/WangFindJourney-90efd384/$name", name = name, size = size,
                added = date, seen = date, baseline = true, source = "com.android.shell",
            )
        }

    private fun checkSize(row: Entry, separator: String): TextLayoutResult {
        val size = "${row.size} B"
        val label = "${row.source}$separator$size${separator}历史 · ${dateText(row.added)}"
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(layouts)) }
        val result = layouts.single()
        assertEquals(label, result.layoutInput.text.text)
        assertFalse(label, result.hasVisualOverflow)
        assertFalse(label, (0 until result.lineCount).any { result.isLineEllipsized(it) })
        val start = label.indexOf(size)
        assertEquals("Split $size in $label", result.getLineForOffset(start),
            result.getLineForOffset(start + size.lastIndex))
        return result
    }

    @Test fun largeTypeKeepsByteCountsAndUnitsTogetherAfterTheWriter() {
        compose.setContent {
            RenderViewport(Viewport(393, 750, 200)) {
                WangFindApp(home.copy(items = rows, theme = ThemeMode.DARK, favorites = emptyList())) {}
            }
        }
        if (captureOption("wfCapture") == "true") compose.saveViewport("home-writer-size-f200")
        for (row in rows) {
            compose.onNodeWithText(row.name).assertIsDisplayed()
            compose.onNodeWithContentDescription("定位 ${row.name}").assertIsDisplayed().assertHasClickAction()
            compose.onNodeWithContentDescription("${row.name} 的更多操作").assertIsDisplayed().assertHasClickAction()
            checkSize(row, "·")
        }
    }

    @Test fun sizeReflowsAcrossSmallScreensAndLandscapeWithoutLosingTheTime() {
        val scene = home.copy(items = rows.take(1), favorites = emptyList())
        val row = rows.first()
        val sizes = listOf(
            Viewport(320, 640), Viewport(393, 750), Viewport(320, 640, 200),
            Viewport(393, 750, 200), Viewport(750, 393, 200), Viewport(393, 750, 200),
        )
        var viewport by mutableStateOf(sizes.first())
        compose.setContent { RenderViewport(viewport) { WangFindApp(scene) {} } }
        for (size in sizes) {
            compose.runOnIdle { viewport = size }
            compose.onNodeWithText("602 B", substring = true, useUnmergedTree = true).performScrollTo()
            val enlarged = size.fontPercent == 200 && size.width < size.height
            val result = checkSize(row, if (enlarged) "·" else "\u200a·\u200a")
            if (size.width > size.height) assertEquals(1, result.lineCount)
            if (captureOption("wfCapture") == "true") {
                compose.saveViewport("home-size-w${size.width}-f${size.fontPercent}")
            }
        }
    }
}
