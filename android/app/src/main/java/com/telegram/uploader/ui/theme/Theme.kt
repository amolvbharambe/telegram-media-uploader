package com.telegram.uploader.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

@Composable
fun TelegramUploaderTheme(
    themeMode: String = "dark",
    accentPreset: String = "telegram",
    customAccentHex: String = "#24A1DE",
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val basePalette = when (themeMode) {
        "amoled" -> AmoledAppPalette
        "light" -> LightAppPalette
        "system" -> if (systemDark) DarkAppPalette else LightAppPalette
        else -> DarkAppPalette
    }
    val chosenPreset = AccentPresets.find { it.key == accentPreset }
    val resolvedPrimary = when {
        accentPreset == "custom" -> parseHexColor(customAccentHex) ?: AccentPresets.first().primary
        chosenPreset != null -> chosenPreset.primary
        else -> AccentPresets.first().primary
    }
    val resolvedLight = when {
        accentPreset == "custom" -> resolvedPrimary
        chosenPreset != null -> if (basePalette.isDark) chosenPreset.lightOnDark else chosenPreset.lightOnLight
        else -> if (basePalette.isDark) basePalette.accentLightBlue else AccentPresets.first().lightOnLight
    }
    val palette = basePalette.copy(accentPrimary = resolvedPrimary, accentLightBlue = resolvedLight)
    activeAppPalette = palette

    val scheme = if (palette.isDark) {
        darkColorScheme(
            primary = resolvedPrimary,
            secondary = resolvedLight,
            background = palette.bg,
            surface = palette.card,
            onPrimary = palette.textPrimary,
            onSecondary = palette.textPrimary,
            onBackground = palette.textPrimary,
            onSurface = palette.textPrimary
        )
    } else {
        lightColorScheme(
            primary = resolvedPrimary,
            secondary = resolvedLight,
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
