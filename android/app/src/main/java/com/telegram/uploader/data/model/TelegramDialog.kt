package com.telegram.uploader.data.model

data class TelegramDialog(
    val id: String,
    val title: String,
    val type: String // "group", "supergroup", "channel", "user", "saved"
)
