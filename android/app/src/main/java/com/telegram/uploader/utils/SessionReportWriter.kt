package com.telegram.uploader.utils

import android.content.Context
import com.telegram.uploader.data.model.UploadTask
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SessionReportMeta(
    val sessionId: String,
    val txtFile: File,
    val csvFile: File,
    val summaryLine: String
)

object SessionReportWriter {
    private fun redactSecrets(raw: String): String {
        return raw
            .replace(Regex("\\b\\d{6,12}:[A-Za-z0-9_-]{20,}\\b"), "[REDACTED_TOKEN]")
            .replace(Regex("-100\\d{7,15}"), "[REDACTED_CHAT_ID]")
    }

    fun makeSessionId(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US)
        return "session_${fmt.format(Date())}"
    }

    fun getReportsDir(context: Context): File {
        val dir = File(context.filesDir, "reports")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun writeSessionReport(context: Context, sessionId: String, tasks: List<UploadTask>): SessionReportMeta {
        val safeId = sessionId.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.ifEmpty { makeSessionId() }
        val dir = getReportsDir(context)
        val ordered = tasks.sortedWith(compareBy({ if (it.sequenceOrder > 0) it.sequenceOrder else it.id.toInt() }, { it.id }))

        val done = ordered.count { it.status == "completed" }
        val failed = ordered.count { it.status == "failed" }
        val cancelled = ordered.count { it.status == "cancelled" }
        val paused = ordered.count { it.status == "paused" }
        val retries = ordered.sumOf { it.retryCount }
        val summary = "$done done • $failed failed • $cancelled cancelled • $paused paused • $retries retries"

        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val nowStr = fmt.format(Date())

        val txtLines = mutableListOf(
            "Telegram Media Uploader — Android Session Report ($safeId)",
            "Generated: $nowStr",
            "Summary: $summary",
            "------------------------------------------------------------"
        )
        val csvLines = mutableListOf("Seq,ID,FileName,SizeBytes,Status,Retries,MessageID,TargetChat,Error")
        val jsonArr = JSONArray()

        for (t in ordered) {
            val seq = if (t.sequenceOrder > 0) t.sequenceOrder else t.id.toInt()
            val safeErr = redactSecrets(t.errorMessage ?: "")
            val msgStr = t.telegramMessageId?.let { " | Msg #$it" } ?: ""
            val errStr = safeErr.takeIf { it.isNotBlank() }?.let { " | Error: $it" } ?: ""
            txtLines.add("#$seq [${t.status.uppercase()}] ${t.fileName} (${t.fileSize} B) | retries=${t.retryCount}$msgStr$errStr")

            val escName = "\"${t.fileName.replace("\"", "\"\"")}\""
            val escDest = "\"${t.chatTitle.ifBlank { t.targetChat }.replace("\"", "\"\"")}\""
            val escErr = "\"${safeErr.replace("\"", "\"\"")}\""
            csvLines.add("$seq,${t.id},$escName,${t.fileSize},${t.status},${t.retryCount},${t.telegramMessageId ?: ""},$escDest,$escErr")

            jsonArr.put(
                JSONObject().apply {
                    put("seq", seq)
                    put("id", t.id)
                    put("file_name", t.fileName)
                    put("file_size", t.fileSize)
                    put("status", t.status)
                    put("retry_count", t.retryCount)
                    put("message_id", t.telegramMessageId ?: JSONObject.NULL)
                    put("target_chat", t.chatTitle.ifBlank { t.targetChat })
                    put("error", safeErr)
                }
            )
        }

        val txtFile = File(dir, "$safeId.txt")
        val csvFile = File(dir, "$safeId.csv")
        val jsonFile = File(dir, "$safeId.json")
        txtFile.writeText(txtLines.joinToString("\n") + "\n")
        csvFile.writeText(csvLines.joinToString("\n") + "\n")
        jsonFile.writeText(
            JSONObject().apply {
                put("session_id", safeId)
                put("generated_at", nowStr)
                put("summary", summary)
                put("items", jsonArr)
            }.toString(2)
        )
        return SessionReportMeta(safeId, txtFile, csvFile, summary)
    }

    fun listReports(context: Context): List<SessionReportMeta> {
        val dir = getReportsDir(context)
        val txtFiles = dir.listFiles { f -> f.isFile && f.name.startsWith("session_") && f.name.endsWith(".txt") }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
        return txtFiles.map { txt ->
            val sid = txt.nameWithoutExtension
            val csv = File(dir, "$sid.csv")
            val summary = try {
                txt.useLines { lines -> lines.firstOrNull { it.startsWith("Summary:") }?.removePrefix("Summary:")?.trim() ?: "" }
            } catch (_: Exception) {
                ""
            }
            SessionReportMeta(sid, txt, csv, summary)
        }
    }
}
