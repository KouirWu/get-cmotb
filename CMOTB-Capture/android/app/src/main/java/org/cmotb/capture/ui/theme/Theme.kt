package org.cmotb.capture.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val CmotbColors = darkColorScheme(
    primary = Color(0xFF7CC7FF),
    onPrimary = Color(0xFF00344F),
    primaryContainer = Color(0xFF0B4B6E),
    onPrimaryContainer = Color(0xFFCDE9FF),
    secondary = Color(0xFFB9D6A0),
    onSecondary = Color(0xFF24341A),
    secondaryContainer = Color(0xFF34472A),
    onSecondaryContainer = Color(0xFFD5EDBE),
    tertiary = Color(0xFFFFC857),
    onTertiary = Color(0xFF3F2E00),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0F1418),
    onBackground = Color(0xFFE1E7EC),
    surface = Color(0xFF12181D),
    onSurface = Color(0xFFE1E7EC),
    surfaceVariant = Color(0xFF1E262D),
    onSurfaceVariant = Color(0xFFBCC8D2),
    outline = Color(0xFF4A5660),
    outlineVariant = Color(0xFF2A343C),
)

@Composable
fun CmotbTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = CmotbColors, content = content)
}
