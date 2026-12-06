package com.quest3dbrowser.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val DarkColors = darkColorScheme(
  primary = Color(0xFF00D2FF),
  onPrimary = Color(0xFF001F2A),
  secondary = Color(0xFF27E08E),
  onSecondary = Color(0xFF002114),
  background = Color(0xFF0B0E14),
  onBackground = Color(0xFFEAF0F6),
  surface = Color(0xFF141923),
  onSurface = Color(0xFFEAF0F6),
  surfaceVariant = Color(0xFF1D2433),
  onSurfaceVariant = Color(0xFF9FB0C7),
  error = Color(0xFFFF6B6B),
)

@Composable
fun Quest3DBrowserTheme(content: @Composable () -> Unit) {
  MaterialTheme(
    colorScheme = DarkColors,
    content = content,
  )
}
