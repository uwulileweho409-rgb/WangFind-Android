package com.wangfind.android.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.dp
import com.wangfind.android.model.ListDensity
import org.junit.Assert.*
import org.junit.Test

class ThemeRulesTest {
    @Test fun readingSurfacesMeetNormalTextContrast() {
        for (scheme in listOf(ColorTokens.day, ColorTokens.night, ColorTokens.amoled)) {
            with(scheme) {
                for ((foreground, base) in listOf(
                    onSurface to surface, onSurfaceVariant to surface, onSurfaceVariant to surfaceContainer,
                    primary to surfaceContainerLow, onPrimary to primary, onPrimaryContainer to primaryContainer,
                    onSecondaryContainer to secondaryContainer, onErrorContainer to errorContainer,
                    onError to error,
                )) {
                    val a = foreground.luminance()
                    val b = base.luminance()
                    val ratio = (maxOf(a, b) + .05f) / (minOf(a, b) + .05f)
                    assertTrue("$foreground on $base has contrast $ratio", ratio >= 4.5f)
                }
            }
        }
    }

    @Test fun blackModeHasTrueBlackPageAndBaseNavigation() {
        assertEquals(Color.Black, ColorTokens.amoled.surface)
        assertEquals(Color.Black, ColorTokens.amoled.background)
        assertEquals(Color.Black, ColorTokens.amoled.surfaceContainerLow)
        assertNotEquals(Color.Black, ColorTokens.night.surface)
    }

    @Test fun densityPresetsGrowWhileRetainingMinimumTouchArea() {
        val rows = ListDensity.entries.map(DensityTokens::resolve)
        assertEquals(3, rows.size)
        assertTrue(rows.all { it.minimum >= 48.dp && it.lines > 0 })
        assertTrue(rows.zipWithNext().all { (left, right) ->
            left.minimum < right.minimum && left.thumbnail < right.thumbnail && left.gridColumn < right.gridColumn
        })
    }
}
