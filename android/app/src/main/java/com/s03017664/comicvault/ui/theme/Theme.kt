package com.s03017664.comicvault.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.s03017664.comicvault.data.DarkModePref

private val DarkColors = darkColorScheme(
    primary = Color(0xFF6366F1),
    onPrimary = Color.White,
    secondary = Color(0xFF10B981),
    onSecondary = Color.White,
    background = Color(0xFF0F1117),
    surface = Color(0xFF181B24),
    surfaceVariant = Color(0xFF222634),
    onBackground = Color(0xFFEEF1F7),
    onSurface = Color(0xFFEEF1F7)
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF4F46E5),
    onPrimary = Color.White,
    secondary = Color(0xFF059669),
    onSecondary = Color.White,
    background = Color(0xFFF4F6FB),
    surface = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFEEF1F8),
    onBackground = Color(0xFF151926),
    onSurface = Color(0xFF151926)
)

@Composable
fun ComicVaultTheme(
    darkModePref: DarkModePref,
    content: @Composable () -> Unit
) {
    val useDark = when (darkModePref) {
        DarkModePref.DARK -> true
        DarkModePref.LIGHT -> false
        DarkModePref.SYSTEM -> isSystemInDarkTheme()
    }
    MaterialTheme(
        colorScheme = if (useDark) DarkColors else LightColors,
        content = content
    )
}
