package com.onetapvpn.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val StatusGreen = Color(0xFF75E8B4)
internal val StatusAmber = Color(0xFFF4CB85)
internal val PanelEdge = Color(0xFF303A4C)
internal val PanelInset = Color(0xFF121925)

private val OneTapColors = darkColorScheme(
    background = Color(0xFF0D111B),
    onBackground = Color(0xFFF1F3FC),
    surface = Color(0xFF171E2D),
    onSurface = Color(0xFFF1F3FC),
    surfaceVariant = Color(0xFF1E293A),
    onSurfaceVariant = Color(0xFFBBC7DA),
    primary = Color(0xFF86EBDF),
    onPrimary = Color(0xFF10221F),
    primaryContainer = Color(0xFF173734),
    onPrimaryContainer = Color(0xFFD8FCF6),
    secondary = Color(0xFFBACBFE),
    onSecondary = Color(0xFF1C2A48),
    secondaryContainer = Color(0xFF252F48),
    onSecondaryContainer = Color(0xFFE2EAFF),
    tertiary = Color(0xFFD0BAFF),
    onTertiary = Color(0xFF251839),
    outline = Color(0xFF8592A7),
    outlineVariant = PanelEdge,
    error = Color(0xFFFFB4AB)
)

private val OneTapTypography = Typography().let { baseline ->
    baseline.copy(
        headlineMedium = baseline.headlineMedium.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.65).sp),
        titleLarge = baseline.titleLarge.copy(fontWeight = FontWeight.SemiBold, letterSpacing = (-0.3).sp),
        titleMedium = baseline.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        labelLarge = baseline.labelLarge.copy(fontWeight = FontWeight.SemiBold)
    )
}

@Composable
internal fun OneTapTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = OneTapColors,
        typography = OneTapTypography,
        shapes = Shapes(
            small = RoundedCornerShape(10.dp),
            medium = RoundedCornerShape(16.dp),
            large = RoundedCornerShape(22.dp),
            extraLarge = RoundedCornerShape(28.dp)
        ),
        content = content
    )
}
