package com.telegram.uploader.utils

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

data class JoinResult(
    val fileName: String,
    val savedLocation: String,
    val totalBytes: Long,
    val partsCount: Int,
    val sha256: String,
    val verified: Boolean,
    val restoreInfoUsed: Boolean
)

object JoinPartsHelper {
    private val partRegex = Regex("^(.+)\\.part(\\d+)$", RegexOption.IGNORE_CASE)

    private fun displayName(context: Context, uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val n = c.getString(0)
                if (!n.isNullOrBlank()) return n.trim()
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "part"
    }

    private fun bytesToHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        bytes.forEach { b -> append("%02x".format(b)) }
    }

    private fun parseRestoreInfo(text: String): Triple<String, Int, String> {
        var origName = ""
        var totalParts = 0
        var joinedSha = ""
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            when {
                line.startsWith("ORIGINAL_NAME:") -> origName = line.substringAfter(':').trim()
                line.startsWith("TOTAL_PARTS:") -> totalParts = line.substringAfter(':').trim().toIntOrNull() ?: 0
                line.startsWith("JOINED_SHA256:") -> joinedSha = line.substringAfter(':').trim().lowercase()
            }
        }
        return Triple(origName, totalParts, joinedSha)
    }

    suspend fun joinSelectedPartsToDownloads(
        context: Context,
        uris: List<Uri>
    ): JoinResult = withContext(Dispatchers.IO) {
        if (uris.isEmpty()) throw IllegalArgumentException("Select .part001, .part002... files first.")

        val parts = mutableListOf<Triple<Int, String, Uri>>()
        var restoreInfoUri: Uri? = null

        for (uri in uris) {
            val name = displayName(context, uri)
            if (name.endsWith(".RESTORE_INFO.txt", ignoreCase = true) && restoreInfoUri == null) {
                restoreInfoUri = uri
                continue
            }
            val match = partRegex.matchEntire(name) ?: continue
            val base = match.groupValues[1]
            val num = match.groupValues[2].toIntOrNull() ?: continue
            parts.add(Triple(num, base, uri))
        }

        if (parts.isEmpty()) {
            throw IllegalArgumentException("No valid .part001 / .part002 files selected.")
        }

        val bases = parts.map { it.second }.distinct()
        if (bases.size > 1) {
            throw IllegalArgumentException("Mixed split files selected: ${bases.joinToString(", ")}. Pick parts from one file at a time.")
        }

        val ordered = parts.sortedBy { it.first }
        val expectedSeq = (1..ordered.size).toList()
        val actualSeq = ordered.map { it.first }
        if (actualSeq != expectedSeq) {
            val maxPart = actualSeq.maxOrNull() ?: ordered.size
            val missing = (1..maxPart).filter { it !in actualSeq }
            throw IllegalArgumentException("Missing part number(s): $missing. Select every part in sequence.")
        }

        val (infoName, infoParts, expectedSha) = if (restoreInfoUri != null) {
            val txt = context.contentResolver.openInputStream(restoreInfoUri)?.bufferedReader()?.use { it.readText() } ?: ""
            parseRestoreInfo(txt)
        } else {
            Triple("", 0, "")
        }

        if (infoParts > 0 && infoParts != ordered.size) {
            throw IllegalArgumentException("Expected $infoParts part(s) per RESTORE_INFO.txt, selected ${ordered.size}.")
        }

        val outFileName = infoName.ifBlank { ordered.first().second }
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(2 * 1024 * 1024)
        var totalBytes = 0L

        val savedLocation: String
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, outFileName)
                put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/TelegramUploader/Joined")
            }
            val outUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Could not create output file in Downloads/TelegramUploader/Joined.")
            try {
                resolver.openOutputStream(outUri)?.use { out ->
                    for ((_, _, partUri) in ordered) {
                        resolver.openInputStream(partUri)?.use { input ->
                            var n: Int
                            while (input.read(buf).also { n = it } != -1) {
                                out.write(buf, 0, n)
                                digest.update(buf, 0, n)
                                totalBytes += n
                            }
                        } ?: throw IllegalStateException("Could not read one of the selected part files.")
                    }
                } ?: throw IllegalStateException("Could not open Downloads output stream.")
                val finalSha = bytesToHex(digest.digest())
                if (expectedSha.isNotEmpty() && finalSha != expectedSha) {
                    resolver.delete(outUri, null, null)
                    throw IllegalStateException("SHA-256 mismatch! Rebuilt file removed to prevent corrupt output.")
                }
                savedLocation = "Downloads/TelegramUploader/Joined/$outFileName"
                return@withContext JoinResult(
                    fileName = outFileName,
                    savedLocation = savedLocation,
                    totalBytes = totalBytes,
                    partsCount = ordered.size,
                    sha256 = finalSha,
                    verified = expectedSha.isNotEmpty(),
                    restoreInfoUsed = restoreInfoUri != null
                )
            } catch (e: Exception) {
                try { resolver.delete(outUri, null, null) } catch (_: Exception) {}
                throw e
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "TelegramUploader/Joined").apply { mkdirs() }
            val outFile = File(dir, outFileName)
            try {
                FileOutputStream(outFile).use { out ->
                    for ((_, _, partUri) in ordered) {
                        context.contentResolver.openInputStream(partUri)?.use { input ->
                            var n: Int
                            while (input.read(buf).also { n = it } != -1) {
                                out.write(buf, 0, n)
                                digest.update(buf, 0, n)
                                totalBytes += n
                            }
                        } ?: throw IllegalStateException("Could not read one of the selected part files.")
                    }
                }
                val finalSha = bytesToHex(digest.digest())
                if (expectedSha.isNotEmpty() && finalSha != expectedSha) {
                    outFile.delete()
                    throw IllegalStateException("SHA-256 mismatch! Rebuilt file removed to prevent corrupt output.")
                }
                savedLocation = outFile.absolutePath
                return@withContext JoinResult(
                    fileName = outFileName,
                    savedLocation = savedLocation,
                    totalBytes = totalBytes,
                    partsCount = ordered.size,
                    sha256 = finalSha,
                    verified = expectedSha.isNotEmpty(),
                    restoreInfoUsed = restoreInfoUri != null
                )
            } catch (e: Exception) {
                outFile.delete()
                throw e
            }
        }
    }
}
