package com.telegram.uploader.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.telegram.uploader.ui.theme.*

data class SelectedMedia(
    val uriString: String,
    val name: String,
    val size: Long,
    val mimeType: String,
    val mediaType: String,
    val isDuplicate: Boolean = false,
    val duplicateReason: String = "",
    val lastModified: Long = 0L
)

@Composable
fun SelectedMediaRow(
    item: SelectedMedia,
    sequenceNumber: Int = 0,
    onRemove: () -> Unit
) {
    val bgColor = if (item.isDuplicate) AccentRed.copy(alpha = 0.12f) else TelegramCardBg
    val borderColor = if (item.isDuplicate) AccentRed.copy(alpha = 0.4f) else TelegramBorder

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(bgColor)
            .border(1.dp, borderColor, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val icon = when (item.mediaType) {
                "video" -> "🎬"
                "photo" -> "🖼"
                "audio" -> "🎵"
                else -> "📄"
            }
            if (sequenceNumber > 0) {
                Text(
                    text = "#$sequenceNumber",
                    color = TelegramLightBlue,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(TelegramBlue.copy(alpha = 0.18f))
                        .padding(horizontal = 5.dp, vertical = 2.dp)
                )
            }
            Text(text = icon, fontSize = 16.sp)

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = item.name,
                        color = TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    val dateTag = if (item.lastModified > 0L) {
                        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                        " • ${fmt.format(java.util.Date(item.lastModified))}"
                    } else ""
                    Text(
                        text = "(${formatBytes(item.size)}$dateTag)",
                        color = TextSecondary,
                        fontSize = 11.sp
                    )
                }

                if (item.isDuplicate) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = "⚠️ ${item.duplicateReason}",
                        color = AccentRed,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        IconButton(
            onClick = onRemove,
            modifier = Modifier.size(24.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = "Remove",
                tint = AccentRed,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

fun formatBytes(bytes: Long): String {
    if (bytes <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    val digitGroups = (Math.log10(bytes.toDouble()) / Math.log10(1024.0)).toInt().coerceIn(0, units.size - 1)
    val value = bytes / Math.pow(1024.0, digitGroups.toDouble())
    return "%.1f %s".format(value, units[digitGroups])
}
