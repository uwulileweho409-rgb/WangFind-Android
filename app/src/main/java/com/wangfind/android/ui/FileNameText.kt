package com.wangfind.android.ui

import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.LastBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.getTextLayoutResult
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import java.text.BreakIterator
import java.util.Locale
import kotlin.math.roundToInt

private val LocalNameMeasure = staticCompositionLocalOf<TextMeasurer> { error("Missing name measurer") }

@Composable
internal fun WithNameMeasure(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalNameMeasure provides rememberTextMeasurer(cacheSize = 40), content = content)
}

/** A single paragraph keeps the suffix beside its own last line. Only measure shortened
 * candidates if the natural label overflows. Slice annotated text so search spans survive.
 */
internal fun fittedFileName(
    original: AnnotatedString,
    dot: Int,
    fits: (AnnotatedString) -> Boolean,
): AnnotatedString {
    if (dot !in 1 until original.lastIndex || fits(original)) return original
    val boundaries = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(original.text) }
    val ends = mutableListOf(0)
    var cursor = boundaries.next()
    while (cursor in 1 until dot) {
        if (original[cursor - 1] != '\u200d' && original[cursor] != '\u200d') ends.add(cursor)
        cursor = boundaries.next()
    }
    val suffix = original.subSequence(dot, original.length)
    fun candidate(end: Int) = buildAnnotatedString {
        append(original.subSequence(0, end))
        append('…')
        append(suffix)
    }
    var keep = candidate(0)
    var left = 1
    var right = ends.lastIndex
    while (left <= right) {
        val mid = (left + right) ushr 1
        val label = candidate(ends[mid])
        if (fits(label)) {
            keep = label
            left = mid + 1
        } else right = mid - 1
    }
    return keep
}

/**
 * Keep the successful paragraph, including the search spans and font metrics, for drawing.
 * A normal filename needs just its own layout. When even the shortest suffix would overflow
 * we preserve the previous end-ellipsis fallback.
 */
internal fun TextMeasurer.measureFileName(
    original: AnnotatedString,
    dot: Int,
    style: TextStyle,
    lines: Int,
    bounds: Constraints,
): TextLayoutResult {
    var accepted: TextLayoutResult? = null
    val visible = fittedFileName(original, dot) { candidate ->
        val result = measure(text = candidate, style = style, maxLines = lines, constraints = bounds)
        val suffix = candidate.length - (original.length - dot)
        val fits = !result.hasVisualOverflow && result.lineCount > 0 &&
            result.getLineStart(result.lineCount - 1) < suffix
        if (fits) accepted = result
        fits
    }
    return accepted ?: measure(
        text = visible, style = style, maxLines = lines, overflow = TextOverflow.Ellipsis,
        constraints = bounds,
    )
}

/** Share the measured paragraph and complete accessibility text between
 * extension-preserving titles and parent paths with a protected prefix. */
@Composable
internal fun FileNameText(
    original: AnnotatedString,
    dot: Int,
    style: TextStyle,
    color: Color,
    lines: Int,
    centered: Boolean,
    parentPrefix: Int? = null,
) {
    val measurer = LocalNameMeasure.current
    val base = LocalTextStyle.current.merge(style).copy(
        color = color, textAlign = if (centered) TextAlign.Center else TextAlign.Start,
    )
    // This state is read only by drawing and the accessibility action, never by composition.
    // Measuring in layout observes the actual width, font resolution and window density.
    var paragraph by remember(original, dot, base, lines, measurer, parentPrefix) {
        mutableStateOf<TextLayoutResult?>(null)
    }
    Layout(
        modifier = Modifier
            .drawBehind { paragraph?.let { drawText(it) } }
            .semantics {
                text = original
                getTextLayoutResult { output ->
                    val measured = paragraph
                    // A shortened layout cannot be used as character offsets into the full
                    // label. Screen readers should still announce the complete text.
                    if (measured != null && measured.layoutInput.text == original) {
                        output.add(measured)
                        true
                    } else false
                }
            },
    ) { _, constraints ->
        val result = if (parentPrefix == null) {
            measurer.measureFileName(original, dot, base, lines, constraints)
        } else {
            measurer.measureParent(original, parentPrefix, base, lines, constraints)
        }
        paragraph = result
        layout(
            result.size.width, result.size.height,
            mapOf(
                FirstBaseline to result.firstBaseline.roundToInt(),
                LastBaseline to result.lastBaseline.roundToInt(),
            ),
        ) {}
    }
}
