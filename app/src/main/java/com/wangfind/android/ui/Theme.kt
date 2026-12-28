package com.wangfind.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.wangfind.android.model.ListDensity
import com.wangfind.android.model.ThemeMode

object ColorTokens {
    val day = lightColorScheme(
        primary = Color(0xFF00675B),
        onPrimary = Color.White,
        primaryContainer = Color(0xFFCAF4E8),
        onPrimaryContainer = Color(0xFF004D43),
        secondary = Color(0xFF435E58),
        onSecondary = Color.White,
        secondaryContainer = Color(0xFFE0EFEB),
        onSecondaryContainer = Color(0xFF163E37),
        tertiary = Color(0xFF405FA1),
        tertiaryContainer = Color(0xFFDCE6FF),
        onTertiaryContainer = Color(0xFF12326C),
        background = Color(0xFFFCFDFC),
        onBackground = Color(0xFF182523),
        surface = Color(0xFFFCFDFC),
        onSurface = Color(0xFF182523),
        surfaceVariant = Color(0xFFE8EFEC),
        onSurfaceVariant = Color(0xFF50635F),
        surfaceContainerLowest = Color.White,
        surfaceContainerLow = Color(0xFFF3F7F5),
        surfaceContainer = Color(0xFFEBF2EF),
        surfaceContainerHigh = Color(0xFFE5EDE9),
        surfaceContainerHighest = Color(0xFFDFE8E4),
        outline = Color(0xFF6D817B),
        outlineVariant = Color(0xFFCDDAD5),
        inverseSurface = Color(0xFF243834),
        inverseOnSurface = Color(0xFFF1FCF8),
        inversePrimary = Color(0xFF8CDECB),
    )

    val night = darkColorScheme(
        primary = Color(0xFF8CDECB),
        onPrimary = Color(0xFF00382F),
        primaryContainer = Color(0xFF075548),
        onPrimaryContainer = Color(0xFFB5F5E3),
        secondary = Color(0xFFB1CCC4),
        onSecondary = Color(0xFF18352E),
        secondaryContainer = Color(0xFF263F3A),
        onSecondaryContainer = Color(0xFFCBEEE4),
        tertiary = Color(0xFFAFC9FF),
        tertiaryContainer = Color(0xFF254377),
        onTertiaryContainer = Color(0xFFDDE8FF),
        background = Color(0xFF0F1615),
        onBackground = Color(0xFFE3ECE8),
        surface = Color(0xFF0F1615),
        onSurface = Color(0xFFE3ECE8),
        surfaceVariant = Color(0xFF2A3734),
        onSurfaceVariant = Color(0xFFB1C3BD),
        surfaceContainerLowest = Color(0xFF0B1110),
        surfaceContainerLow = Color(0xFF151E1C),
        surfaceContainer = Color(0xFF1A2523),
        surfaceContainerHigh = Color(0xFF202D2A),
        surfaceContainerHighest = Color(0xFF293733),
        outline = Color(0xFF8CA39B),
        outlineVariant = Color(0xFF344740),
        inverseSurface = Color(0xFFDDEBE5),
        inverseOnSurface = Color(0xFF102421),
        inversePrimary = Color(0xFF00675B),
    )

    val amoled = night.copy(
        background = Color.Black,
        surface = Color.Black,
        surfaceDim = Color.Black,
        surfaceContainerLowest = Color.Black,
        surfaceContainerLow = Color.Black,
        surfaceContainer = Color(0xFF111816),
        surfaceContainerHigh = Color(0xFF17221F),
        surfaceContainerHighest = Color(0xFF202D2A),
        surfaceVariant = Color(0xFF1B2926),
        outlineVariant = Color(0xFF344740),
    )
}

object TypographyTokens {
    // Size this relative to the scaled glyphs. An independent 28sp minimum can
    // scale less than 16sp body text on the nonlinear accessibility curve.
    const val searchMinimumEm = 1.75f

    private fun font(size: Int, height: Int, weight: FontWeight = FontWeight.Normal) =
        TextStyle(fontSize = size.sp, lineHeight = height.sp, fontWeight = weight, letterSpacing = 0.sp)

    val material = Typography(
        headlineLarge = font(30, 40, FontWeight.Bold),
        headlineMedium = font(26, 36, FontWeight.Bold),
        headlineSmall = font(23, 32, FontWeight.SemiBold),
        titleLarge = font(21, 30, FontWeight.SemiBold),
        titleMedium = font(17, 25, FontWeight.SemiBold),
        titleSmall = font(15, 22, FontWeight.Medium),
        bodyLarge = font(16, 24),
        bodyMedium = font(14, 21),
        bodySmall = font(12, 18),
        labelLarge = font(14, 20, FontWeight.Medium),
        labelMedium = font(13, 18, FontWeight.Medium),
        labelSmall = font(11, 16, FontWeight.Medium),
    )

    val compactName = font(14, 20, FontWeight.Medium)
    val standardName = material.titleSmall
    val relaxedName = font(16, 24, FontWeight.Medium)
}

@Composable
fun WangFindTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    WangFindTheme(if (dark) ThemeMode.DARK else ThemeMode.LIGHT, ListDensity.STANDARD, content)
}

@Composable
fun WangFindTheme(
    mode: ThemeMode,
    density: ListDensity = ListDensity.STANDARD,
    content: @Composable () -> Unit,
) {
    val scheme = when (mode) {
        ThemeMode.SYSTEM -> if (isSystemInDarkTheme()) ColorTokens.night else ColorTokens.day
        ThemeMode.LIGHT -> ColorTokens.day
        ThemeMode.DARK -> ColorTokens.night
        ThemeMode.AMOLED -> ColorTokens.amoled
    }
    CompositionLocalProvider(LocalRowStyle provides DensityTokens.resolve(density)) {
        MaterialTheme(
            colorScheme = scheme, typography = TypographyTokens.material,
            shapes = ShapeTokens.material, content = content,
        )
    }
}

// The app mark and launcher share the same folder and lens construction.
@Composable
internal fun WangFindMark(modifier: Modifier = Modifier) {
    Canvas(modifier.size(IconTokens.brand)) {
        val u = size.minDimension / 80f
        drawRoundRect(Color(0xFF075D58), cornerRadius = CornerRadius(20 * u))
        drawPath(
            path = Path().apply {
                moveTo(11 * u, 26 * u)
                quadraticTo(11 * u, 20 * u, 17 * u, 20 * u)
                lineTo(30 * u, 20 * u)
                lineTo(38 * u, 28 * u)
                lineTo(63 * u, 28 * u)
                quadraticTo(69 * u, 28 * u, 69 * u, 34 * u)
                lineTo(69 * u, 55 * u)
                lineTo(11 * u, 55 * u)
                close()
            },
            color = Color(0xFF8EE5CE),
        )
        drawRoundRect(
            color = Color(0xFFF1FFFA), topLeft = Offset(11 * u, 34 * u),
            size = Size(58 * u, 27 * u), cornerRadius = CornerRadius(4 * u),
        )
        val accent = Color(0xFF075D58)
        drawCircle(accent, radius = 10 * u, center = Offset(40 * u, 46 * u), style = Stroke(5 * u))
        drawLine(accent, Offset(48 * u, 53 * u), Offset(56 * u, 61 * u), 5 * u, StrokeCap.Round)
    }
}
