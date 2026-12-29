package com.telegram.uploader.data.model

data class UploadTask(
    val id: Long = 0,
    val uriString: String,
    val fileName: String,
    val fileSize: Long,
    val mimeType: String,
    val mediaType: String, // "video", "photo", "audio", "document"
    val forceDocument: Boolean = false,
    val targetChat: String,
    val chatTitle: String = "",
    val caption: String = "",
    val status: String = "pending", // "pending", "uploading", "completed", "failed", "retrying", "paused"
    val bytesUploaded: Long = 0,
    val errorMessage: String? = null,
    val retryCount: Int = 0,
    val maxRetries: Int = 10,
    val telegramMessageId: Long? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val completedAt: Long? = null,
    val sessionId: String = "",
    val sequenceOrder: Int = 0,
    val skipOrderHold: Boolean = false,
    val parentSha256: String = "",
    val splitTotalParts: Int = 0,
    val sourceName: String = "",
    val sourceSize: Long = 0L,
    val relayedMacTaskId: Long = 0L,
    val relayedMacUrl: String = ""
) {
    val progressPercent: Int
        get() = if (fileSize > 0) ((bytesUploaded.toDouble() / fileSize) * 100).toInt().coerceIn(0, 100) else 0

    val isFinished: Boolean
        get() = status == "completed" || status == "failed"

    val isStreamable: Boolean
        get() = (mediaType == "video" || mediaType == "audio") && !forceDocument
}
