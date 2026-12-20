package com.telegram.uploader.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

@Composable
fun TelegramUploaderTheme(
    themeMode: String = "dark",
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val palette = when (themeMode) {
        "amoled" -> AmoledAppPalette
        "light" -> LightAppPalette
        "system" -> if (systemDark) DarkAppPalette else LightAppPalette
        else -> DarkAppPalette
    }
    activeAppPalette = palette

    val scheme = if (palette.isDark) {
        darkColorScheme(
            primary = TelegramBlue,
            secondary = TelegramLightBlue,
            background = palette.bg,
            surface = palette.card,
            onPrimary = palette.textPrimary,
            onSecondary = palette.textPrimary,
            onBackground = palette.textPrimary,
            onSurface = palette.textPrimary
        )
    } else {
        lightColorScheme(
            primary = TelegramBlue,
            secondary = TelegramLightBlue,
            background = palette.bg,
            surface = palette.card,
            onPrimary = androidx.compose.ui.graphics.Color.White,
            onSecondary = palette.textPrimary,
            onBackground = palette.textPrimary,
            onSurface = palette.textPrimary
        )
    }

    MaterialTheme(
        colorScheme = scheme,
        content = content
    )
}
