package com.telegram.uploader.utils

import android.content.Context
import android.net.Uri
import android.util.Log
import com.telegram.uploader.data.db.AppDatabaseHelper
import com.telegram.uploader.data.model.TelegramDialog
import com.telegram.uploader.data.model.UploadTask
import com.telegram.uploader.ui.components.SelectedMedia
import com.telegram.uploader.worker.UploadWorker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class UploadPrepState(
    val isPreparing: Boolean = false,
    val statusText: String = "",
    val lastBannerText: String = "",
    val isError: Boolean = false,
    val queuedTick: Int = 0
)

/**
 * Process-lifetime upload preparation runner.
 * Keeps splitting, SHA-256 RESTORE_INFO generation, task insertion, and WorkManager
 * enqueueing alive even when the user switches tabs (Upload -> Queue -> Settings),
 * preventing silent CancellationException aborts and orphaned cacheDir/splits/ files.
 */
object UploadPrepManager {
    private const val TAG = "UploadPrepManager"
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow(UploadPrepState())
    val state: StateFlow<UploadPrepState> = _state.asStateFlow()

    private fun redactSecrets(raw: String): String {
        return raw
            .replace(Regex("\\b\\d{6,12}:[A-Za-z0-9_-]{20,}\\b"), "[REDACTED_TOKEN]")
            .replace(Regex("-100\\d{7,15}"), "[REDACTED_CHAT_ID]")
    }

    private fun recordEvent(dbHelper: AppDatabaseHelper, message: String) {
        try {
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            dbHelper.saveSetting("last_upload_event", "[$stamp] ${redactSecrets(message)}")
        } catch (_: Exception) {}
    }

    fun clearBanner() {
        val cur = _state.value
        if (!cur.isPreparing) {
            _state.value = cur.copy(lastBannerText = "", isError = false)
        }
    }

    fun startJoinParts(context: Context, uris: List<Uri>) {
        if (_state.value.isPreparing || uris.isEmpty()) return
        val appContext = context.applicationContext
        val dbHelper = AppDatabaseHelper.getInstance(appContext)
        _state.value = _state.value.copy(
            isPreparing = true,
            statusText = "Joining ${uris.size} split part file(s)...",
            lastBannerText = "",
            isError = false
        )
        appScope.launch {
            try {
                val res = JoinPartsHelper.joinSelectedPartsToDownloads(appContext, uris)
                val verNote = if (res.verified) " • SHA-256 verified ✓" else ""
                val msg = "Rebuilt ${res.fileName} (${formatBytes(res.totalBytes)})$verNote → ${res.savedLocation}"
                recordEvent(dbHelper, msg)
                _state.value = _state.value.copy(
                    isPreparing = false,
                    statusText = "",
                    lastBannerText = msg,
                    isError = false
                )
            } catch (t: Throwable) {
                val err = redactSecrets(t.message ?: t.javaClass.simpleName)
                Log.e(TAG, "Join split parts failed: $err", t)
                val msg = "Join failed: $err"
                recordEvent(dbHelper, msg)
                _state.value = _state.value.copy(
                    isPreparing = false,
                    statusText = "",
                    lastBannerText = msg,
                    isError = true
                )
            }
        }
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        val digitGroups = (Math.log10(bytes.toDouble()) / Math.log10(1024.0)).toInt().coerceIn(0, units.size - 1)
        val value = bytes / Math.pow(1024.0, digitGroups.toDouble())
        return "%.1f %s".format(value, units[digitGroups])
    }

    fun startExportFree1900(
        context: Context,
        orderedMedia: List<SelectedMedia>,
        forceDocument: Boolean
    ) {
        if (_state.value.isPreparing) return
        val appContext = context.applicationContext
        val dbHelper = AppDatabaseHelper.getInstance(appContext)
        _state.value = _state.value.copy(
            isPreparing = true,
            statusText = "Preparing 1.9 GB split export...",
            lastBannerText = "",
            isError = false
        )
        appScope.launch {
            try {
                var exportedTotal = 0
                for ((idx, media) in orderedMedia.withIndex()) {
                    if (media.size <= FileSplitter.FREE_TELEGRAM_1900_MB_BYTES) continue
                    _state.value = _state.value.copy(
                        statusText = "Exporting ${idx + 1}/${orderedMedia.size}: ${media.name}..."
                    )
                    val parts = FileSplitter.exportSplitPartsToDownloads(
                        context = appContext,
                        uri = Uri.parse(media.uriString),
                        originalName = media.name,
                        totalSize = media.size,
                        mediaType = media.mediaType,
                        forceDocument = forceDocument,
                        maxPartBytes = FileSplitter.FREE_TELEGRAM_1900_MB_BYTES
                    )
                    exportedTotal += parts.size
                }
                val msg = if (exportedTotal > 0) {
                    "Saved $exportedTotal part(s) (<= 1.9 GB each) to Downloads/TelegramUploader!"
                } else {
                    "Selected file(s) are already <= 1.9 GB (no splitting needed). Switch to 48 MB (Phone Bot) to upload directly."
                }
                recordEvent(dbHelper, msg)
                _state.value = _state.value.copy(
                    isPreparing = false,
                    statusText = "",
                    lastBannerText = msg,
                    isError = exportedTotal == 0
                )
            } catch (t: Throwable) {
                val err = redactSecrets(t.message ?: t.javaClass.simpleName)
                Log.e(TAG, "1.9 GB export failed: $err", t)
                val msg = "Split export failed: $err"
                recordEvent(dbHelper, msg)
                _state.value = _state.value.copy(
                    isPreparing = false,
                    statusText = "",
                    lastBannerText = msg,
                    isError = true
                )
            }
        }
    }

    fun startQueueUpload(
        context: Context,
        orderedMedia: List<SelectedMedia>,
        cleanChat: String,
        chatTitle: String,
        baseCaption: String,
        forceDocument: Boolean,
        autoSkipDuplicates: Boolean,
        autoSplitEnabled: Boolean,
        rememberDialog: Boolean
    ) {
        if (_state.value.isPreparing) return
        val appContext = context.applicationContext
        val dbHelper = AppDatabaseHelper.getInstance(appContext)
        _state.value = _state.value.copy(
            isPreparing = true,
            statusText = "Preparing ${orderedMedia.size} file(s)...",
            lastBannerText = "",
            isError = false
        )

        appScope.launch {
            val insertedUris = mutableSetOf<String>()
            val uninsertedTempUris = mutableListOf<String>()
            try {
                dbHelper.saveSetting("default_target_chat", cleanChat)
                dbHelper.saveSetting("default_chat_title", chatTitle)
                if (rememberDialog) {
                    dbHelper.saveKnownDialogs(
                        listOf(
                            TelegramDialog(
                                id = cleanChat,
                                title = chatTitle.ifBlank { cleanChat },
                                type = "group"
                            )
                        )
                    )
                }

                var queuedCount = 0
                var skippedCount = 0
                var splitPartsTotal = 0
                val batchSessionId = SessionReportWriter.makeSessionId()
                val createdSessionTasks = mutableListOf<UploadTask>()
                var seqIdx = 0

                val transportMode = dbHelper.getSetting("upload_transport_mode", com.telegram.uploader.BuildConfig.DEFAULT_TRANSPORT)
                val effectiveMaxPartBytes = com.telegram.uploader.network.TelegramApiClient.getEffectiveUploadMaxBytes(dbHelper)
                val shouldPhoneSplit = autoSplitEnabled && transportMode != "mac_relay" && (transportMode != "native_mtproto" || com.telegram.uploader.BuildConfig.HAS_MTPROTO)

                for ((idx, media) in orderedMedia.withIndex()) {
                    seqIdx++
                    if (autoSkipDuplicates && media.isDuplicate) {
                        skippedCount++
                        continue
                    }

                    val labelPrefix = "[${idx + 1}/${orderedMedia.size}] ${media.name}"
                    var parentSha256 = ""
                    if (shouldPhoneSplit && media.size > effectiveMaxPartBytes) {
                        _state.value = _state.value.copy(statusText = "Hashing $labelPrefix (SHA-256)...")
                        parentSha256 = try {
                            FileSplitter.computeFileSha256(
                                context = appContext,
                                uri = Uri.parse(media.uriString),
                                totalSize = media.size,
                                onProgress = { msg ->
                                    _state.value = _state.value.copy(statusText = "$labelPrefix: $msg")
                                }
                            )
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            Log.w(TAG, "Parent SHA-256 skipped for ${media.name}: ${e.message}")
                            ""
                        }
                        if (autoSkipDuplicates && parentSha256.isNotEmpty()) {
                            val existingSet = dbHelper.findCompletedSplitSet(cleanChat, parentSha256)
                            if (existingSet != null) {
                                skippedCount++
                                continue
                            }
                        }
                    }

                    val parts = if (shouldPhoneSplit && media.size > effectiveMaxPartBytes) {
                        _state.value = _state.value.copy(statusText = "Splitting $labelPrefix...")
                        FileSplitter.splitForPhoneUpload(
                            context = appContext,
                            uri = Uri.parse(media.uriString),
                            originalName = media.name,
                            totalSize = media.size,
                            mimeType = media.mimeType,
                            mediaType = media.mediaType,
                            forceDocument = forceDocument,
                            maxPartBytes = effectiveMaxPartBytes,
                            onProgress = { msg ->
                                _state.value = _state.value.copy(statusText = "$labelPrefix: $msg")
                            }
                        )
                    } else {
                        _state.value = _state.value.copy(statusText = "Staging $labelPrefix...")
                        val stagedUri = FileSplitter.stagePickerUriToCacheIfNeeded(
                            context = appContext,
                            uri = Uri.parse(media.uriString),
                            safeName = media.name,
                            expectedSize = media.size
                        )
                        listOf(
                            SplitPartResult(
                                uriString = stagedUri,
                                fileName = media.name,
                                fileSize = media.size,
                                mimeType = media.mimeType,
                                mediaType = media.mediaType,
                                forceDocument = forceDocument,
                                partIndex = 1,
                                totalParts = 1,
                                isBinaryPart = false,
                                sourceName = media.name
                            )
                        )
                    }
                    parts.forEach { uninsertedTempUris.add(it.uriString) }

                    if (parts.size > 1) splitPartsTotal += parts.size
                    val binaryParts = parts.filter { it.isBinaryPart }
                    val enqueueList = if (binaryParts.size > 1) {
                        try {
                            val infoPart = FileSplitter.writeRestoreInfoForBinaryParts(
                                context = appContext,
                                originalName = media.name,
                                binaryParts = binaryParts,
                                onProgress = { msg ->
                                    _state.value = _state.value.copy(statusText = "$labelPrefix: $msg")
                                }
                            )
                            uninsertedTempUris.add(infoPart.uriString)
                            parts + infoPart
                        } catch (e: Exception) {
                            Log.w(TAG, "RESTORE_INFO generation skipped for ${media.name}: ${e.message}")
                            parts
                        }
                    } else {
                        parts
                    }

                    val dataPartsCount = parts.size
                    for (part in enqueueList) {
                        val isRestoreInfo = part.fileName.endsWith(".RESTORE_INFO.txt", ignoreCase = true)
                        val trackParentHash = dataPartsCount > 1 && parentSha256.isNotEmpty() && !isRestoreInfo
                        val partCaption = when {
                            isRestoreInfo ->
                                "[Restore Info] ${part.sourceName} — SHA-256 & 1-line join commands"
                            part.totalParts > 1 -> {
                                val prefix = "[Part ${part.partIndex}/${part.totalParts}]"
                                if (baseCaption.isNotEmpty()) "$prefix $baseCaption" else "$prefix ${part.sourceName}"
                            }
                            else -> baseCaption
                        }
                        val task = UploadTask(
                            uriString = part.uriString,
                            fileName = part.fileName,
                            fileSize = part.fileSize,
                            mimeType = part.mimeType,
                            mediaType = part.mediaType,
                            forceDocument = part.forceDocument,
                            targetChat = cleanChat,
                            chatTitle = chatTitle,
                            caption = partCaption,
                            sessionId = batchSessionId,
                            sequenceOrder = if (part.totalParts > 1) (seqIdx * 100 + part.partIndex) else seqIdx,
                            parentSha256 = if (trackParentHash) parentSha256 else "",
                            splitTotalParts = if (trackParentHash) dataPartsCount else 0,
                            sourceName = if (trackParentHash) media.name else "",
                            sourceSize = if (trackParentHash) media.size else 0L
                        )
                        val insertedId = dbHelper.insertTask(task)
                        insertedUris.add(part.uriString)
                        createdSessionTasks.add(task.copy(id = insertedId))
                        queuedCount++
                    }
                }

                if (createdSessionTasks.isNotEmpty()) {
                    try {
                        SessionReportWriter.writeSessionReport(appContext, batchSessionId, createdSessionTasks)
                    } catch (_: Exception) {}
                }

                if (queuedCount > 0) {
                    UploadWorker.isQueuePausedFlag = false
                    dbHelper.saveSetting("queue_paused", "false")
                    UploadWorker.enqueueWork(appContext)
                }

                val splitNote = if (splitPartsTotal > 0) " ($splitPartsTotal split parts)" else ""
                val msg = when {
                    queuedCount == 0 && skippedCount > 0 ->
                        "Skipped $skippedCount duplicate file(s) — nothing new queued."
                    queuedCount == 0 ->
                        "Nothing queued. Please re-pick your file(s) and try again."
                    skippedCount > 0 ->
                        "Queued $queuedCount item(s)$splitNote ($skippedCount duplicate(s) skipped)!"
                    else ->
                        "Queued $queuedCount item(s)$splitNote for background upload!"
                }
                recordEvent(dbHelper, msg)
                _state.value = UploadPrepState(
                    isPreparing = false,
                    statusText = "",
                    lastBannerText = msg,
                    isError = queuedCount == 0,
                    queuedTick = if (queuedCount > 0) _state.value.queuedTick + 1 else _state.value.queuedTick
                )
            } catch (t: Throwable) {
                uninsertedTempUris.filter { it !in insertedUris }.forEach { uriStr ->
                    FileSplitter.cleanupCachedSplitUri(appContext, uriStr)
                }
                val err = redactSecrets(t.message ?: t.javaClass.simpleName)
                Log.e(TAG, "Upload preparation failed: $err", t)
                val msg = "Could not prepare upload: $err"
                recordEvent(dbHelper, msg)
                _state.value = _state.value.copy(
                    isPreparing = false,
                    statusText = "",
                    lastBannerText = msg,
                    isError = true
                )
            }
        }
    }
}
