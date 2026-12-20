package com.telegram.uploader.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.telegram.uploader.ui.theme.TelegramCardBg
import com.telegram.uploader.ui.theme.TelegramLightBlue
import com.telegram.uploader.ui.theme.TextPrimary
import com.telegram.uploader.ui.theme.TextSecondary

object HelpCatalog {
    fun topic(key: String): Pair<String, String> = when (key) {
        "themes" -> "Appearance Themes" to "Pick Dark (default), AMOLED True Black (#000000) to save OLED battery, Light for bright sunlight, or Follow System."
        "active_dock" -> "Keep Active Upload in Sight" to "Shows a slim live progress bar for the currently uploading file beneath the top stats strip across every tab (Upload, Queue, Settings) and while scrolling."
        "reminders" -> "Daily Summary Reminder" to "Posts one local notification per day at your chosen time summarizing Done, Active, Paused, and Failed uploads."
        "filename_caption" -> "Filename in Telegram Caption" to "When ON, blank captions use the file name and custom captions append the file name on a new line so videos and photos always show their names in Telegram."
        "strict_order" -> "Strict Telegram Delivery Order" to "When ON, if a file fails and retries, later queued files wait instead of jumping ahead — keeping exact order in Telegram. Tap Skip on any retrying item to release the hold."
        "cache" -> "Temp Video Cache" to "Deletes only temporary staged/split copies in app cache after each upload finishes. Your phone gallery originals and Telegram files are never touched."
        "about" -> "About, Changes & Tips" to "Shows live Version + Build, creator attribution, Recent Changes, Version History, and practical Tips & Tricks."
        else -> "Help" to "Plain-English guidance for this section."
    }
}

@Composable
fun HelpQuestionButton(topicKey: String) {
    var open by remember { mutableStateOf(false) }
    TextButton(
        onClick = { open = true },
        modifier = Modifier.size(width = 30.dp, height = 26.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)
    ) {
        Text("?", color = TelegramLightBlue, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    }
    if (open) {
        val (title, body) = HelpCatalog.topic(topicKey)
        AlertDialog(
            onDismissRequest = { open = false },
            containerColor = TelegramCardBg,
            title = { Text("❓ $title", color = TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
            text = { Text(body, color = TextSecondary, fontSize = 13.sp, lineHeight = 19.sp) },
            confirmButton = {
                TextButton(onClick = { open = false }) { Text("Got it", color = TelegramLightBlue) }
            }
        )
    }
}
