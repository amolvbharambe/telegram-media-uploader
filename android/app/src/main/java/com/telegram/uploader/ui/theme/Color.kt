package com.telegram.uploader.ui.theme

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color

data class AppColorPalette(
    val bg: Color,
    val card: Color,
    val secondary: Color,
    val border: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val isDark: Boolean
)

val DarkAppPalette = AppColorPalette(
    bg = Color(0xFF0E1621),
    card = Color(0xFF17212B),
    secondary = Color(0xFF242F3D),
    border = Color(0xFF2B3A4C),
    textPrimary = Color(0xFFFFFFFF),
    textSecondary = Color(0xFF8E9CA8),
    textMuted = Color(0xFF6C7883),
    isDark = true
)

val AmoledAppPalette = AppColorPalette(
    bg = Color(0xFF000000),
    card = Color(0xFF0B0B0E),
    secondary = Color(0xFF16161C),
    border = Color(0xFF262630),
    textPrimary = Color(0xFFFFFFFF),
    textSecondary = Color(0xFFB4BEC9),
    textMuted = Color(0xFF7D8794),
    isDark = true
)

val LightAppPalette = AppColorPalette(
    bg = Color(0xFFF1F5F9),
    card = Color(0xFFFFFFFF),
    secondary = Color(0xFFE2E8F0),
    border = Color(0xFFCBD5E1),
    textPrimary = Color(0xFF0F172A),
    textSecondary = Color(0xFF334155),
    textMuted = Color(0xFF64748B),
    isDark = false
)

var activeAppPalette by mutableStateOf(DarkAppPalette)

val TelegramBlue = Color(0xFF24A1DE)
val TelegramLightBlue = Color(0xFF54B9ED)
val TelegramDarkBg: Color get() = activeAppPalette.bg
val TelegramCardBg: Color get() = activeAppPalette.card
val TelegramSecondaryBg: Color get() = activeAppPalette.secondary
val TelegramBorder: Color get() = activeAppPalette.border

val AccentGreen = Color(0xFF10B981)
val AccentRed = Color(0xFFEF4444)
val AccentAmber = Color(0xFFF59E0B)
val AccentPurple = Color(0xFF8B5CF6)

val TextPrimary: Color get() = activeAppPalette.textPrimary
val TextSecondary: Color get() = activeAppPalette.textSecondary
val TextMuted: Color get() = activeAppPalette.textMuted
