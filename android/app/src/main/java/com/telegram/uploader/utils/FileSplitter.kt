package com.telegram.uploader.utils

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import kotlin.coroutines.coroutineContext
import kotlin.math.max

data class SplitPartResult(
    val uriString: String,
    val fileName: String,
    val fileSize: Long,
    val mimeType: String,
    val mediaType: String,
    val forceDocument: Boolean,
    val partIndex: Int,
    val totalParts: Int,
    val isBinaryPart: Boolean,
    val sourceName: String
)

object FileSplitter {
    private const val TAG = "FileSplitter"
    const val BOT_API_SAFE_BYTES = 48L * 1024L * 1024L          // 48 MB (safe under public Bot API 50 MB limit)
    const val FREE_TELEGRAM_1900_MB_BYTES = 1900L * 1024L * 1024L // ~1.90 GiB (under Free Telegram 2 GB MTProto limit)

    suspend fun computeFileSha256(
        context: Context,
        uri: Uri,
        totalSize: Long = 0L,
        onProgress: ((String) -> Unit)? = null
    ): String = withContext(Dispatchers.IO) {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1024 * 1024)
        var readBytes = 0L
        var lastReportedStep = -1L
        context.contentResolver.openInputStream(uri)?.use { input ->
            var n: Int
            while (input.read(buf).also { n = it } != -1) {
                coroutineContext.ensureActive()
                md.update(buf, 0, n)
                readBytes += n
                val step = readBytes / (16L * 1024L * 1024L)
                if (onProgress != null && step > lastReportedStep) {
                    lastReportedStep = step
                    if (totalSize > 0L) {
                        val pct = ((readBytes.toDouble() / totalSize) * 100).toInt().coerceIn(0, 100)
                        onProgress("Hashing source ($pct%)...")
                    } else {
                        onProgress("Hashing source (${readBytes / (1024L * 1024L)} MB)...")
                    }
                }
            }
        } ?: throw IllegalStateException("Cannot open file stream for SHA-256 hashing.")
        md.digest().joinToString("") { "%02x".format(it) }
    }

    suspend fun splitForPhoneUpload(
        context: Context,
        uri: Uri,
        originalName: String,
        totalSize: Long,
        mimeType: String,
        mediaType: String,
        forceDocument: Boolean,
        maxPartBytes: Long = BOT_API_SAFE_BYTES,
        onProgress: ((String) -> Unit)? = null
    ): List<SplitPartResult> = withContext(Dispatchers.IO) {
        val resolvedSize = if (totalSize > 0L) totalSize else try {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length.coerceAtLeast(0L) } ?: 0L
        } catch (_: Exception) {
            0L
        }
        if (resolvedSize <= maxPartBytes || maxPartBytes <= 0L) {
            return@withContext listOf(
                SplitPartResult(
                    uriString = uri.toString(),
                    fileName = originalName,
                    fileSize = if (resolvedSize > 0L) resolvedSize else totalSize,
                    mimeType = mimeType,
                    mediaType = mediaType,
                    forceDocument = forceDocument,
                    partIndex = 1,
                    totalParts = 1,
                    isBinaryPart = false,
                    sourceName = originalName
                )
            )
        }

        val splitsRoot = File(context.cacheDir, "splits").apply { mkdirs() }
        val neededHeadroom = resolvedSize + 150L * 1024L * 1024L
        if (splitsRoot.usableSpace in 1L until neededHeadroom) {
            throw IllegalStateException("Low phone storage to split file (need ~${neededHeadroom / (1024L * 1024L)} MB free in app cache).")
        }
        val batchDir = File(splitsRoot, "batch_${System.currentTimeMillis()}").apply { mkdirs() }
        val activeCtx = coroutineContext

        try {
            if (!forceDocument && mediaType == "video") {
                onProgress?.invoke("Splitting MP4 video...")
                val videoParts = trySplitMp4Playable(
                    context = context,
                    uri = uri,
                    originalName = originalName,
                    maxPartBytes = maxPartBytes,
                    outputDir = batchDir
                )
                if (!videoParts.isNullOrEmpty()) {
                    return@withContext videoParts
                }
            }

            splitBinaryToDir(
                context = context,
                uri = uri,
                originalName = originalName,
                totalSize = resolvedSize,
                maxPartBytes = maxPartBytes,
                outputDir = batchDir,
                onPartWritten = { partNum, estTotal ->
                    onProgress?.invoke("Splitting part $partNum/$estTotal...")
                },
                checkActive = { activeCtx.ensureActive() }
            )
        } catch (t: Throwable) {
            // Delete partial chunk files immediately on error or cancellation so cache never leaks
            try { batchDir.deleteRecursively() } catch (_: Exception) {}
            throw t
        }
    }

    suspend fun exportSplitPartsToDownloads(
        context: Context,
        uri: Uri,
        originalName: String,
        totalSize: Long,
        mediaType: String,
        forceDocument: Boolean,
        maxPartBytes: Long = FREE_TELEGRAM_1900_MB_BYTES
    ): List<SplitPartResult> = withContext(Dispatchers.IO) {
        val tempDir = File(context.cacheDir, "export_tmp_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val parts = if (!forceDocument && mediaType == "video") {
                trySplitMp4Playable(context, uri, originalName, maxPartBytes, tempDir)
                    ?: splitBinaryToDir(context, uri, originalName, totalSize, maxPartBytes, tempDir)
            } else {
                splitBinaryToDir(context, uri, originalName, totalSize, maxPartBytes, tempDir)
            }

            val exported = mutableListOf<SplitPartResult>()
            for (part in parts) {
                val srcFile = File(Uri.parse(part.uriString).path ?: continue)
                val destUri = saveFileToDownloads(context, srcFile, part.fileName, part.mimeType)
                srcFile.delete()
                exported.add(part.copy(uriString = destUri))
            }
            exported
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun saveFileToDownloads(context: Context, srcFile: File, displayName: String, mimeType: String): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/TelegramUploader")
            }
            val resolver = context.contentResolver
            val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Could not create Downloads entry for $displayName")
            resolver.openOutputStream(itemUri)?.use { out ->
                FileInputStream(srcFile).use { input ->
                    val buf = ByteArray(2 * 1024 * 1024)
                    var n: Int
                    while (input.read(buf).also { n = it } != -1) {
                        out.write(buf, 0, n)
                    }
                }
            } ?: throw IllegalStateException("Could not open Downloads stream for $displayName")
            return itemUri.toString()
        } else {
            @Suppress("DEPRECATION")
            val dlDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "TelegramUploader")
            dlDir.mkdirs()
            val outFile = File(dlDir, displayName)
            FileInputStream(srcFile).use { input ->
                FileOutputStream(outFile).use { out ->
                    input.copyTo(out, bufferSize = 2 * 1024 * 1024)
                }
            }
            return Uri.fromFile(outFile).toString()
        }
    }

    private fun splitBinaryToDir(
        context: Context,
        uri: Uri,
        originalName: String,
        totalSize: Long,
        maxPartBytes: Long,
        outputDir: File,
        onPartWritten: ((partNum: Int, estTotal: Int) -> Unit)? = null,
        checkActive: (() -> Unit)? = null
    ): List<SplitPartResult> {
        val estParts = max(1, ((totalSize + maxPartBytes - 1L) / maxPartBytes).toInt())
        val buffer = ByteArray(2 * 1024 * 1024)
        val created = mutableListOf<SplitPartResult>()

        context.contentResolver.openInputStream(uri)?.use { input ->
            var partIndex = 1
            var pendingRead = input.read(buffer)
            var offsetInBuf = 0

            while (pendingRead > 0) {
                checkActive?.invoke()
                onPartWritten?.invoke(partIndex, estParts)
                val partName = "$originalName.part${"%03d".format(partIndex)}"
                val outFile = File(outputDir, partName)
                var remaining = maxPartBytes
                var written = 0L

                FileOutputStream(outFile).use { out ->
                    while (remaining > 0 && pendingRead > 0) {
                        checkActive?.invoke()
                        val avail = pendingRead - offsetInBuf
                        val toWrite = minOf(avail.toLong(), remaining).toInt()
                        out.write(buffer, offsetInBuf, toWrite)
                        written += toWrite
                        remaining -= toWrite
                        offsetInBuf += toWrite
                        if (offsetInBuf >= pendingRead) {
                            pendingRead = input.read(buffer)
                            offsetInBuf = 0
                        }
                    }
                }

                if (written > 0) {
                    created.add(
                        SplitPartResult(
                            uriString = Uri.fromFile(outFile).toString(),
                            fileName = partName,
                            fileSize = written,
                            mimeType = "application/octet-stream",
                            mediaType = "document",
                            forceDocument = true,
                            partIndex = partIndex,
                            totalParts = estParts,
                            isBinaryPart = true,
                            sourceName = originalName
                        )
                    )
                    partIndex++
                } else {
                    outFile.delete()
                }
            }
        } ?: throw IllegalStateException("Cannot open file stream for $originalName")

        val actualTotal = created.size
        return created.map { it.copy(totalParts = actualTotal) }
    }

    private fun trySplitMp4Playable(
        context: Context,
        uri: Uri,
        originalName: String,
        maxPartBytes: Long,
        outputDir: File
    ): List<SplitPartResult>? {
        val extractor = MediaExtractor()
        val tempFiles = mutableListOf<File>()
        try {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
            pfd.use {
                extractor.setDataSource(it.fileDescriptor)
            }

            var videoTrack = -1
            var audioTrack = -1
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(android.media.MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && videoTrack == -1) videoTrack = i
                else if (mime.startsWith("audio/") && audioTrack == -1) audioTrack = i
            }
            if (videoTrack == -1) return null

            extractor.selectTrack(videoTrack)
            if (audioTrack != -1) extractor.selectTrack(audioTrack)

            val softLimitBytes = (maxPartBytes * 0.88).toLong().coerceAtLeast(1L * 1024L * 1024L)
            val buf = ByteBuffer.allocate(2 * 1024 * 1024)
            val bufferInfo = MediaCodec.BufferInfo()
            val stem = originalName.substringBeforeLast('.', originalName)

            var partIndex = 1
            var muxer: MediaMuxer? = null
            var curOutFile: File? = null
            var outVideoTrack = -1
            var outAudioTrack = -1
            var approxWritten = 0L
            var partBasePtsUs = -1L

            fun startSegment() {
                val segFile = File(outputDir, "seg_${"%03d".format(partIndex)}.mp4")
                tempFiles.add(segFile)
                val m = MediaMuxer(segFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                outVideoTrack = m.addTrack(extractor.getTrackFormat(videoTrack))
                outAudioTrack = if (audioTrack != -1) m.addTrack(extractor.getTrackFormat(audioTrack)) else -1
                m.start()
                muxer = m
                curOutFile = segFile
                approxWritten = 0L
                partBasePtsUs = -1L
            }

            fun finishSegment() {
                muxer?.stop()
                muxer?.release()
                muxer = null
                val doneFile = curOutFile
                if (doneFile != null && doneFile.length() > maxPartBytes) {
                    throw IllegalStateException("Muxed segment exceeded target byte cap (${doneFile.length()} > $maxPartBytes)")
                }
            }

            startSegment()

            while (true) {
                val trackIdx = extractor.sampleTrackIndex
                if (trackIdx < 0) break

                val sampleSize = extractor.readSampleData(buf, 0)
                if (sampleSize < 0) break

                val sampleTimeUs = extractor.sampleTime
                val sampleFlags = extractor.sampleFlags
                val isVideoKeyFrame = trackIdx == videoTrack && (sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0

                if (isVideoKeyFrame && approxWritten >= softLimitBytes) {
                    finishSegment()
                    partIndex++
                    startSegment()
                }

                if (partBasePtsUs < 0L) {
                    partBasePtsUs = sampleTimeUs
                }

                bufferInfo.offset = 0
                bufferInfo.size = sampleSize
                bufferInfo.presentationTimeUs = (sampleTimeUs - partBasePtsUs).coerceAtLeast(0L)
                bufferInfo.flags = if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0

                val targetTrack = when (trackIdx) {
                    videoTrack -> outVideoTrack
                    audioTrack -> outAudioTrack
                    else -> -1
                }
                if (targetTrack >= 0) {
                    muxer?.writeSampleData(targetTrack, buf, bufferInfo)
                    approxWritten += sampleSize
                }
                extractor.advance()
            }

            finishSegment()

            val nonEmpty = tempFiles.filter { it.exists() && it.length() > 0 }
            if (nonEmpty.isEmpty()) return null

            val totalParts = nonEmpty.size
            val width = maxOf(2, totalParts.toString().length)
            return nonEmpty.mapIndexed { idx, file ->
                val partNum = idx + 1
                val partName = "${stem}_part${"%0${width}d".format(partNum)}of${"%0${width}d".format(totalParts)}.mp4"
                val finalFile = File(outputDir, partName)
                file.renameTo(finalFile)
                SplitPartResult(
                    uriString = Uri.fromFile(finalFile).toString(),
                    fileName = partName,
                    fileSize = finalFile.length(),
                    mimeType = "video/mp4",
                    mediaType = "video",
                    forceDocument = false,
                    partIndex = partNum,
                    totalParts = totalParts,
                    isBinaryPart = false,
                    sourceName = originalName
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "MP4 MediaMuxer split fallback to binary for $originalName: ${e.message}")
            tempFiles.forEach { if (it.exists()) it.delete() }
            return null
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {}
        }
    }

    /**
     * Copies non-persistable Photo Picker / Share-sheet URIs (<= 100 MB) into cacheDir/splits/staged
     * so background WorkManager uploads never fail with SecurityException across app restarts.
     * cleanupCachedSplitUri() automatically removes these files upon completion or cancellation.
     */
    fun stagePickerUriToCacheIfNeeded(
        context: Context,
        uri: Uri,
        safeName: String,
        expectedSize: Long
    ): String {
        if (uri.scheme == "file") return uri.toString()
        val hasPersistedGrant = try {
            context.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
        } catch (_: Exception) {
            false
        }
        val isTempPickerOrShare = !hasPersistedGrant || uri.toString().contains("photopicker", ignoreCase = true)
        if (!isTempPickerOrShare || expectedSize > 100L * 1024L * 1024L) {
            return uri.toString()
        }
        val stagedDir = File(context.cacheDir, "splits/staged").apply { mkdirs() }
        val neededHeadroom = max(expectedSize, 0L) + 150L * 1024L * 1024L
        if (stagedDir.usableSpace < neededHeadroom) {
            return uri.toString()
        }
        val cleanName = safeName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "media.bin" }
        val destFile = File(stagedDir, "${System.currentTimeMillis()}_$cleanName")
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(destFile).use { output ->
                    input.copyTo(output, bufferSize = 256 * 1024)
                }
            } ?: run {
                destFile.delete()
                return uri.toString()
            }
            if (destFile.length() > 0L) {
                Uri.fromFile(destFile).toString()
            } else {
                destFile.delete()
                uri.toString()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not stage picker URI $safeName: ${e.message}")
            destFile.delete()
            uri.toString()
        }
    }

    fun cleanupCachedSplitUri(context: Context, uriString: String) {
        try {
            val uri = Uri.parse(uriString)
            if (uri.scheme == "file") {
                val f = File(uri.path ?: return)
                val splitsRoot = File(context.cacheDir, "splits").canonicalPath
                if (f.canonicalPath.startsWith(splitsRoot) && f.exists()) {
                    val parent = f.parentFile
                    f.delete()
                    if (parent != null && parent.canonicalPath != splitsRoot && (parent.listFiles()?.isEmpty() == true)) {
                        parent.delete()
                    }
                }
            }
        } catch (_: Exception) {}
    }

    suspend fun writeRestoreInfoForBinaryParts(
        context: Context,
        originalName: String,
        binaryParts: List<SplitPartResult>,
        onProgress: ((String) -> Unit)? = null
    ): SplitPartResult = withContext(Dispatchers.IO) {
        val batchDir = File(context.cacheDir, "splits/info_${System.currentTimeMillis()}").apply { mkdirs() }
        val infoName = "$originalName.RESTORE_INFO.txt"
        val infoFile = File(batchDir, infoName)
        val ordered = binaryParts.sortedBy { it.partIndex }
        val joinedMd = java.security.MessageDigest.getInstance("SHA-256")
        val partLines = mutableListOf<String>()
        val winExpr = mutableListOf<String>()
        var totalBytes = 0L
        val buf = ByteArray(1024 * 1024)
        try {
            for ((idx, part) in ordered.withIndex()) {
                coroutineContext.ensureActive()
                onProgress?.invoke("Hashing part ${idx + 1}/${ordered.size} (SHA-256)...")
                val partMd = java.security.MessageDigest.getInstance("SHA-256")
                var pSize = 0L
                context.contentResolver.openInputStream(Uri.parse(part.uriString))?.use { input ->
                    var n: Int
                    while (input.read(buf).also { n = it } != -1) {
                        coroutineContext.ensureActive()
                        partMd.update(buf, 0, n)
                        joinedMd.update(buf, 0, n)
                        pSize += n
                    }
                }
                totalBytes += pSize
                val pHex = partMd.digest().joinToString("") { "%02x".format(it) }
                partLines.add("PART ${"%03d".format(part.partIndex)} | ${part.fileName} | $pSize | $pHex")
                winExpr.add("\"${part.fileName}\"")
            }
            val joinedHex = joinedMd.digest().joinToString("") { "%02x".format(it) }
            val text = buildString {
                appendLine("Telegram Media Uploader — Split Archive Restore Info")
                appendLine("ORIGINAL_NAME: $originalName")
                appendLine("TOTAL_PARTS: ${ordered.size}")
                appendLine("TOTAL_BYTES: $totalBytes")
                appendLine("JOINED_SHA256: $joinedHex")
                appendLine()
                appendLine("--- PARTS (ORDER | FILENAME | BYTES | SHA256) ---")
                partLines.forEach { appendLine(it) }
                appendLine()
                appendLine("--- HOW TO JOIN MANUALLY (LOSSLESS) ---")
                appendLine("macOS / Linux Terminal: cat \"$originalName.part\"* > \"$originalName\"")
                appendLine("Windows CMD:            copy /b ${winExpr.joinToString("+")} \"$originalName\"")
                appendLine("Or pick all parts + this file in Telegram Uploader -> Join Split Parts.")
            }
            infoFile.writeText(text)
            SplitPartResult(
                uriString = Uri.fromFile(infoFile).toString(),
                fileName = infoName,
                fileSize = infoFile.length(),
                mimeType = "text/plain",
                mediaType = "document",
                forceDocument = true,
                partIndex = ordered.size + 1,
                totalParts = ordered.size + 1,
                isBinaryPart = false,
                sourceName = originalName
            )
        } catch (t: Throwable) {
            try { batchDir.deleteRecursively() } catch (_: Exception) {}
            throw t
        }
    }

    /**
     * Removes orphaned temp files under cacheDir/splits/ and cacheDir/export_tmp_*
     * that are older than maxAgeMs and not referenced by any active/paused task.
     */
    suspend fun cleanupOrphanedTempFiles(
        context: Context,
        activeUriStrings: Set<String>,
        maxAgeMs: Long = 10L * 60L * 1000L
    ): Long = withContext(Dispatchers.IO) {
        var freed = 0L
        val now = System.currentTimeMillis()
        try {
            val splitsDir = File(context.cacheDir, "splits")
            if (splitsDir.exists()) {
                splitsDir.walkBottomUp().forEach { entry ->
                    if (entry == splitsDir) return@forEach
                    if (entry.isFile && (now - entry.lastModified()) > maxAgeMs) {
                        val fileUri = Uri.fromFile(entry).toString()
                        if (fileUri !in activeUriStrings) {
                            freed += entry.length()
                            entry.delete()
                        }
                    } else if (entry.isDirectory && (entry.listFiles()?.isEmpty() == true) && (now - entry.lastModified()) > maxAgeMs) {
                        entry.delete()
                    }
                }
            }
            context.cacheDir.listFiles()?.forEach { child ->
                if (child.isDirectory && child.name.startsWith("export_tmp_") && (now - child.lastModified()) > maxAgeMs) {
                    freed += child.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    child.deleteRecursively()
                }
            }
        } catch (_: Exception) {}
        freed
    }

    fun cleanupTaskTempCache(context: Context, uriString: String) {
        cleanupCachedSplitUri(context, uriString)
        try {
            val splitsDir = File(context.cacheDir, "splits")
            if (splitsDir.exists()) {
                splitsDir.listFiles()?.forEach { child ->
                    if (child.isDirectory && (child.listFiles()?.isEmpty() == true)) {
                        child.delete()
                    }
                }
            }
            context.cacheDir.listFiles()?.forEach { child ->
                if (child.isDirectory && child.name.startsWith("export_tmp_") && (child.listFiles()?.isEmpty() == true)) {
                    child.delete()
                }
            }
        } catch (_: Exception) {}
    }
}
