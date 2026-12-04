package com.personal.notisync.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF0F62FE),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE6FF),
    onPrimaryContainer = Color(0xFF001B4D),
    secondary = Color(0xFF007D79),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFCFF4F1),
    onSecondaryContainer = Color(0xFF00201F),
    background = Color(0xFFF6F8FC),
    surface = Color.White,
    surfaceVariant = Color(0xFFE9EEF7),
    error = Color(0xFFBA1A1A),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF78A9FF),
    onPrimary = Color(0xFF002D7A),
    primaryContainer = Color(0xFF0043B3),
    onPrimaryContainer = Color(0xFFDCE6FF),
    secondary = Color(0xFF3DDBD9),
    onSecondary = Color(0xFF003736),
    secondaryContainer = Color(0xFF00504E),
    onSecondaryContainer = Color(0xFFCFF4F1),
    background = Color(0xFF10131A),
    surface = Color(0xFF181C25),
    surfaceVariant = Color(0xFF232937),
    error = Color(0xFFFFB4AB),
)

@Composable
fun NotiSyncTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColors else LightColors,
        content = content,
    )
}
