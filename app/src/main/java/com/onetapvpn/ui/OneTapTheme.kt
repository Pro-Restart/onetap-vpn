package com.onetapvpn.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

internal val StatusGreen = Color(0xFF85E7AC)
internal val StatusAmber = Color(0xFFF4CB85)

private val OneTapColors = darkColorScheme(
    background = Color(0xFF0D111B),
    onBackground = Color(0xFFE9EDF7),
    surface = Color(0xFF171D2C),
    onSurface = Color(0xFFE9EDF7),
    surfaceVariant = Color(0xFF20283A),
    onSurfaceVariant = Color(0xFFC1CADB),
    primary = Color(0xFF72E5D6),
    onPrimary = Color(0xFF0A1920),
    primaryContainer = Color(0xFF183B3D),
    onPrimaryContainer = Color(0xFFD8FCF6),
    secondary = Color(0xFFB4CCFF),
    secondaryContainer = Color(0xFF232E48),
    onSecondaryContainer = Color(0xFFE2EAFF),
    tertiary = Color(0xFFD1B7FF),
    onTertiary = Color(0xFF201531),
    outline = Color(0xFF8994AD),
    error = Color(0xFFFFB4AB)
)

@Composable
internal fun OneTapTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = OneTapColors, content = content)
}
