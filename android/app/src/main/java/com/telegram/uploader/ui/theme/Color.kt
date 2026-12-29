package com.telegram.uploader.ui.theme

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color

data class AccentPreset(
    val key: String,
    val label: String,
    val primary: Color,
    val lightOnDark: Color,
    val lightOnLight: Color,
    val hex: String
)

val AccentPresets = listOf(
    AccentPreset("telegram", "Blue", Color(0xFF24A1DE), Color(0xFF54B9ED), Color(0xFF0369A1), "#24A1DE"),
    AccentPreset("emerald", "Emerald", Color(0xFF10B981), Color(0xFF34D399), Color(0xFF047857), "#10B981"),
    AccentPreset("purple", "Purple", Color(0xFF8B5CF6), Color(0xFFA78BFA), Color(0xFF6D28D9), "#8B5CF6"),
    AccentPreset("amber", "Amber", Color(0xFFF59E0B), Color(0xFFFBBF24), Color(0xFFB45309), "#F59E0B"),
    AccentPreset("rose", "Rose", Color(0xFFF43F5E), Color(0xFFFB7185), Color(0xFFBE123C), "#F43F5E"),
    AccentPreset("cyan", "Cyan", Color(0xFF06B6D4), Color(0xFF22D3EE), Color(0xFF0E7490), "#06B6D4")
)

fun parseHexColor(raw: String): Color? {
    val clean = raw.trim().removePrefix("#")
    if (clean.length != 6 && clean.length != 8) return null
    val parsed = clean.toLongOrNull(16) ?: return null
    val argb = if (clean.length == 6) (0xFF000000L or parsed) else parsed
    return Color(argb)
}

data class AppColorPalette(
    val bg: Color,
    val card: Color,
    val secondary: Color,
    val border: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val accentPrimary: Color,
    val accentLightBlue: Color,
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
    accentPrimary = Color(0xFF24A1DE),
    accentLightBlue = Color(0xFF54B9ED),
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
    accentPrimary = Color(0xFF24A1DE),
    accentLightBlue = Color(0xFF54B9ED),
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
    accentPrimary = Color(0xFF24A1DE),
    accentLightBlue = Color(0xFF0369A1),
    isDark = false
)

var activeAppPalette by mutableStateOf(DarkAppPalette)

val TelegramBlue: Color get() = activeAppPalette.accentPrimary
val TelegramLightBlue: Color get() = activeAppPalette.accentLightBlue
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
