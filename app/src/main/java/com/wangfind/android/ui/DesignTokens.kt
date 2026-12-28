package com.wangfind.android.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.wangfind.android.model.ListDensity

object SpacingTokens {
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val gutter = 20.dp
    val xl = 24.dp
    val page = 32.dp
    val touch = 48.dp
}

object ShapeTokens {
    val small = RoundedCornerShape(8.dp)
    val control = RoundedCornerShape(12.dp)
    val surface = RoundedCornerShape(16.dp)
    val sheet = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
    val material = Shapes(
        extraSmall = RoundedCornerShape(4.dp), small = small, medium = control,
        large = surface, extraLarge = RoundedCornerShape(24.dp),
    )
}

object ElevationTokens {
    val flat = 0.dp
    val panel = 4.dp
}

object MotionTokens {
    const val quick = 120
    const val standard = 180
}

object IconTokens {
    val small = 16.dp
    val inline = 20.dp
    val action = 24.dp
    val brand = 32.dp
    val tile = 56.dp
}

@Immutable
data class RowStyle(
    val minimum: Dp,
    val verticalPadding: Dp,
    val thumbnail: Dp,
    val gridColumn: Dp,
    val title: TextStyle,
    val lines: Int,
)

object DensityTokens {
    private val compact = RowStyle(52.dp, 4.dp, 32.dp, 104.dp, TypographyTokens.compactName, 1)
    private val standard = RowStyle(64.dp, 8.dp, 40.dp, 120.dp, TypographyTokens.standardName, 2)
    private val relaxed = RowStyle(76.dp, 12.dp, 48.dp, 144.dp, TypographyTokens.relaxedName, 2)

    fun resolve(mode: ListDensity): RowStyle = when (mode) {
        ListDensity.COMPACT -> compact
        ListDensity.STANDARD -> standard
        ListDensity.RELAXED -> relaxed
    }

    val current: RowStyle
        @Composable get() = LocalRowStyle.current
}

internal val LocalRowStyle = staticCompositionLocalOf { DensityTokens.resolve(ListDensity.STANDARD) }
