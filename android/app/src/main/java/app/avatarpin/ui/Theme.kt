package app.avatarpin.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/** 与 Web 演示/设计稿一致的橙色调，深色优先（照片编辑场景下深色背景更不容易干扰判色）。 */
private val Accent = Color(0xFFFF7A45)
private val DarkBackground = Color(0xFF101216)
private val DarkSurface = Color(0xFF1A1D23)
private val LightBackground = Color(0xFFF7F7F8)
private val LightSurface = Color(0xFFFFFFFF)

private val DarkScheme = darkColorScheme(
    primary = Accent,
    onPrimary = Color(0xFF1A0F08),
    secondary = Color(0xFF8AB4F8),
    background = DarkBackground,
    onBackground = Color(0xFFE8E8EA),
    surface = DarkSurface,
    onSurface = Color(0xFFE8E8EA),
    error = Color(0xFFFF6B6B),
)

private val LightScheme = lightColorScheme(
    primary = Accent,
    onPrimary = Color.White,
    secondary = Color(0xFF1A73E8),
    background = LightBackground,
    onBackground = Color(0xFF1A1C1E),
    surface = LightSurface,
    onSurface = Color(0xFF1A1C1E),
    error = Color(0xFFCC2B2B),
)

@Composable
fun AvatarPinTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (darkTheme) DarkScheme else LightScheme, content = content)
}
