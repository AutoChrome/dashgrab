package app.dashgrab.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Amber = Color(0xFFF2B33D)
private val Ink = Color(0xFF1B2430)

private val Dark = darkColorScheme(
    primary = Amber,
    onPrimary = Ink,
    secondary = Color(0xFF8FB8DE),
    background = Color(0xFF11161D),
    surface = Color(0xFF11161D),
    surfaceVariant = Color(0xFF222B36),
    surfaceContainer = Color(0xFF19202A),
)

private val Light = lightColorScheme(
    primary = Color(0xFF8A5A00),
    onPrimary = Color.White,
    secondary = Color(0xFF35618A),
)

@Composable
fun DashGrabTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
}
