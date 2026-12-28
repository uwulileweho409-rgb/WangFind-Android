package com.wangfind.android.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import org.junit.Assert.*
import org.junit.Test

class FileNameTextTest {
    @Test fun fittingNameRemainsOneParagraphWithNoAddedSpacing() {
        val name = AnnotatedString("展览照片.jpg")
        var checks = 0
        assertSame(name, fittedFileName(name, 4) { checks++; true })
        assertEquals(1, checks)
    }

    @Test fun suffixAndSearchHighlightsSurviveEllipsis() {
        val name = buildAnnotatedString {
            append("毕业设计长文档（校对版）.pdf")
            addStyle(SpanStyle(color = Color.Green), 0, 2)
            addStyle(SpanStyle(color = Color.Red), length - 3, length)
        }
        val clipped = fittedFileName(name, name.text.lastIndexOf('.')) { it.length <= 9 }
        assertEquals("毕业设计….pdf", clipped.text)
        assertEquals(2, clipped.spanStyles.size)
        assertEquals(0, clipped.spanStyles.first().start)
        assertEquals(2, clipped.spanStyles.first().end)
        assertEquals(6, clipped.spanStyles.last().start)
        assertEquals(9, clipped.spanStyles.last().end)
    }

    @Test fun shortenedNamesNeverSplitASurrogateOrAJoinedEmoji() {
        val name = AnnotatedString("甲👩‍💻记录.zip")
        val dot = name.text.lastIndexOf('.')
        for (limit in 7..10) {
            val label = fittedFileName(name, dot) { it.length <= limit }
            assertEquals("甲….zip", label.text)
        }
    }
}
