package site.litzs.pulse.ui.theme

import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import site.litzs.pulse.ui.*

private val pulseColors =
    lightColorScheme(
        primary = Lime,
        onPrimary = Ink,
        primaryContainer = SoftBlue,
        onPrimaryContainer = Lime,
        secondary = Iris,
        secondaryContainer = SoftSea,
        onSecondaryContainer = Print,
        tertiary = Color(0xFF855338),
        background = Ink,
        surface = Ink,
        surfaceContainer = Panel,
        surfaceContainerHighest = Color(0xffe7ebf5),
        surfaceContainerLow = Color.White,
        surfaceContainerHigh = Panel,
        surfaceVariant = Panel,
        onSurface = Print,
        onBackground = Print,
        onSurfaceVariant = Fog,
        outline = Quiet,
        outlineVariant = Line,
    )

@Composable
fun ChajianTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = pulseColors, typography = appType(), content = content)
}
