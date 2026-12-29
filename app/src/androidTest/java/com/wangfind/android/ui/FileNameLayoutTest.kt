package com.wangfind.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The name on screen must match the measured paragraph, including its styled extension. */
@RunWith(AndroidJUnit4::class)
class FileNameLayoutTest {
    @get:Rule val compose = createComposeRule()

    private val label = buildAnnotatedString {
        append("毕业设计课程报告.pdf")
        addStyle(SpanStyle(background = Color.Red), length - 3, length)
    }

    private fun title() = compose.onNodeWithText(label.text, useUnmergedTree = true).assertIsDisplayed()

    private fun verifyParagraph(ink: Color) {
        val layouts = mutableListOf<TextLayoutResult>()
        title().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read -> assertTrue(read(layouts)) }
        val result = layouts.single()
        assertEquals(label, result.layoutInput.text)
        assertEquals(ink, result.layoutInput.style.color)
        assertEquals(1, result.lineCount)
        assertFalse(result.hasVisualOverflow)
    }

    private fun verifyPixels(dark: Boolean) {
        val pixels = compose.pixelsOf(title()).toPixelMap()
        var suffix = 0
        var glyphs = 0
        for (y in 0 until pixels.height) for (x in 0 until pixels.width) {
            val pixel = pixels[x, y]
            if (pixel.red > .85f && pixel.green < .15f && pixel.blue < .15f) suffix++
            if (pixel.alpha > .9f && (if (dark) pixel.green > .8f else pixel.red < .2f)) glyphs++
        }
        assertTrue("No highlighted PDF suffix", suffix > 0)
        assertTrue("No contrasting glyphs", glyphs > 0)
    }

    @Test fun naturalParagraphSharesLayoutAndRepaintsWithTheTheme() {
        var dark by mutableStateOf(false)
        compose.setContent {
            RenderViewport(Viewport(360, 720)) {
                WangFindTheme(dark = dark) {
                    Box(Modifier.width(300.dp).background(if (dark) Color.Black else Color.White)) {
                        WithNameMeasure {
                            FileNameText(
                                label, extensionOffset(label.text), DensityTokens.current.title,
                                if (dark) Color.White else Color.Black, 1, false,
                            )
                        }
                    }
                }
            }
        }
        verifyParagraph(Color.Black)
        verifyPixels(false)
        compose.runOnIdle { dark = true }
        verifyParagraph(Color.White)
        verifyPixels(true)
    }

    @Test fun narrowLargeTypePreservesTheHighlightedSuffixAndFullAccessibleName() {
        var narrow by mutableStateOf(true)
        compose.setContent {
            RenderViewport(Viewport(320, 640, if (narrow) 200 else 100)) {
                WangFindTheme(dark = false) {
                    Box(Modifier.width(if (narrow) 144.dp else 300.dp).background(Color.White)) {
                        WithNameMeasure {
                            FileNameText(
                                label, extensionOffset(label.text), DensityTokens.current.title,
                                Color.Black, 1, true,
                            )
                        }
                    }
                }
            }
        }
        // The semantics label remains the full original. A shortened paragraph cannot provide
        // offsets into that original and must not mislead accessibility character navigation.
        title().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { read ->
            assertFalse(read(mutableListOf()))
        }
        verifyPixels(false)
        compose.runOnIdle { narrow = false }
        verifyParagraph(Color.Black)
        verifyPixels(false)
    }
}
