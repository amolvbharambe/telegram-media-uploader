package com.telegram.uploader.network

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import android.webkit.MimeTypeMap
import com.telegram.uploader.data.db.AppDatabaseHelper
import com.telegram.uploader.data.db.CloudCompletedFileRecord
import com.telegram.uploader.data.db.CloudDialogRecord
import com.telegram.uploader.data.db.CloudHiddenRecord
import com.telegram.uploader.data.db.CloudMigrationRecord
import com.telegram.uploader.data.db.CloudSyncSnapshot
import com.telegram.uploader.data.db.CompletedSplitSetRecord
import com.telegram.uploader.data.db.KnownFileSignature
import com.telegram.uploader.data.model.TelegramDialog
import com.telegram.uploader.data.model.UploadTask
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.coroutines.resume

data class DesktopSyncResult(
    val normalizedBaseUrl: String,
    val dialogs: List<TelegramDialog>,
    val completedFiles: List<KnownFileSignature>,
    val migrations: Map<String, String> = emptyMap(),
    val splitSets: List<CompletedSplitSetRecord> = emptyList()
)

data class DesktopTaskPollResult(
    val status: String,
    val messageId: Long?,
    val errorMessage: String?
)

data class CloudSyncResult(
    val channelId: String,
    val channelTitle: String,
    val uploaded: Boolean,
    val dialogsCount: Int,
    val hiddenCount: Int,
    val migrationsCount: Int,
    val completedFilesCount: Int,
    val message: String
)

class TelegramApiClient private constructor() {

    private val dohBootstrapClient = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(4, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var cachedTelegramAddrs: List<InetAddress> = emptyList()
    @Volatile
    private var cachedTelegramAddrsAtMs: Long = 0L

    private fun resolveViaDoh(hostname: String): List<InetAddress> {
        val now = System.currentTimeMillis()
        val cached = cachedTelegramAddrs
        if (cached.isNotEmpty() && (now - cachedTelegramAddrsAtMs) < 5 * 60 * 1000L) {
            return cached
        }
        val urls = listOf(
            "https://1.1.1.1/dns-query?name=${URLEncoder.encode(hostname, "UTF-8")}&type=A",
            "https://8.8.8.8/resolve?name=${URLEncoder.encode(hostname, "UTF-8")}&type=A"
        )
        for (url in urls) {
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("Accept", "application/dns-json")
                    .get()
                    .build()
                dohBootstrapClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val body = resp.body?.string() ?: return@use
                    val answers = JSONObject(body).optJSONArray("Answer") ?: return@use
                    val resolved = mutableListOf<InetAddress>()
                    for (i in 0 until answers.length()) {
                        val ans = answers.optJSONObject(i) ?: continue
                        if (ans.optInt("type", 0) == 1) {
                            val ipStr = ans.optString("data", "").trim()
                            if (ipStr.isNotEmpty()) {
                                val addr = InetAddress.getByName(ipStr)
                                resolved.add(InetAddress.getByAddress(hostname, addr.address))
                            }
                        }
                    }
                    if (resolved.isNotEmpty()) {
                        cachedTelegramAddrs = resolved
                        cachedTelegramAddrsAtMs = now
                        Log.i(TAG, "Resolved $hostname via DoH fallback: ${resolved.joinToString { it.hostAddress ?: "" }}")
                        return resolved
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "DoH lookup failed ($url): ${e.message}")
            }
        }
        return emptyList()
    }

    // Prefer IPv4 first and fall back to DoH for api.telegram.org if Private DNS hiccups
    private val ipv4FirstDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            return try {
                val all = Dns.SYSTEM.lookup(hostname)
                val (v4, v6) = all.partition { it is Inet4Address }
                (v4 + v6).ifEmpty { throw UnknownHostException(hostname) }
            } catch (e: UnknownHostException) {
                if (hostname.equals("api.telegram.org", ignoreCase = true)) {
                    val fallback = resolveViaDoh(hostname)
                    if (fallback.isNotEmpty()) return fallback
                }
                throw e
            }
        }
    }

    private val httpClient = OkHttpClient.Builder()
        .dns(ipv4FirstDns)
        .connectionPool(okhttp3.ConnectionPool(8, 5, TimeUnit.MINUTES))
        .dispatcher(okhttp3.Dispatcher().apply {
            maxRequests = 12
            maxRequestsPerHost = 6
        })
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(240, TimeUnit.SECONDS)
        .writeTimeout(180, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    // Fast metadata/discovery client so group refresh never hangs when offline
    private val fastHttpClient = httpClient.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .build()

    private val cloudHttpClient = httpClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    private val cloudSyncMutex = Mutex()

    companion object {
        private const val TAG = "TelegramApiClient"
        const val BASE_URL = "https://api.telegram.org/bot"

        @Volatile
        private var instance: TelegramApiClient? = null

        fun getInstance(): TelegramApiClient {
            return instance ?: synchronized(this) {
                instance ?: TelegramApiClient().also { instance = it }
            }
        }

        /**
         * Allows plain HTTP strictly for private LAN (RFC1918), Tailscale CGNAT (100.64/10),
         * localhost, and .local Bonjour names; upgrades public hosts to HTTPS.
         */
        fun isAllowedCleartextHost(host: String): Boolean {
            val h = host.trim().lowercase().trim('[', ']')
            if (h.isEmpty()) return false
            if (h == "localhost" || h == "::1" || h.endsWith(".local")) return true
            val parts = h.split(".")
            if (parts.size == 4) {
                val nums = parts.map { it.toIntOrNull() }
                if (nums.all { it != null && it in 0..255 }) {
                    val a = nums[0]!!
                    val b = nums[1]!!
                    return a == 127 || a == 10 || (a == 192 && b == 168) ||
                        (a == 172 && b in 16..31) || (a == 100 && b in 64..127)
                }
            }
            return false
        }

        fun enforceLanCleartextPolicy(rawUrl: String): String {
            val clean = rawUrl.trim().trimEnd('/')
            if (clean.isEmpty()) return clean
            val hasHttp = clean.startsWith("http://", true)
            val hasHttps = clean.startsWith("https://", true)
            if (hasHttps) return clean
            val candidate = if (hasHttp) clean else "http://$clean"
            val host = try {
                java.net.URI(candidate).host.orEmpty()
            } catch (_: Exception) {
                ""
            }
            return if (isAllowedCleartextHost(host)) {
                candidate
            } else if (hasHttp) {
                clean.replaceFirst(Regex("^http://", RegexOption.IGNORE_CASE), "https://")
            } else {
                "https://$clean"
            }
        }

        fun getEffectiveBotApiBase(db: AppDatabaseHelper): String {
            val mode = db.getSetting("upload_transport_mode", "bot_public")
            if (mode == "bot_local_server") {
                val custom = db.getSetting("local_bot_api_url", "").trim().trimEnd('/')
                if (custom.isNotEmpty()) {
                    val withScheme = enforceLanCleartextPolicy(custom)
                    return if (withScheme.endsWith("/bot", ignoreCase = true)) withScheme else "$withScheme/bot"
                }
            }
            return BASE_URL
        }

        fun getEffectiveUploadMaxBytes(db: AppDatabaseHelper): Long {
            return when (db.getSetting("upload_transport_mode", com.telegram.uploader.BuildConfig.DEFAULT_TRANSPORT)) {
                "native_mtproto", "bot_local_server", "mac_relay" -> 1900L * 1024L * 1024L
                else -> 48L * 1024L * 1024L
            }
        }
    }

    private fun normalizeToken(rawToken: String): String {
        return rawToken.replace(Regex("\\s+"), "")
    }

    private fun formatError(t: Throwable): IOException {
        if (t is IOException && !t.message.isNullOrBlank()) return t
        val type = t.javaClass.simpleName.ifBlank { "Error" }
        val msg = t.message?.takeIf { it.isNotBlank() }
            ?: t.cause?.message?.takeIf { it.isNotBlank() }
            ?: "No details"
        return IOException("$type: $msg", t)
    }

    private fun parseDialogFromChatObj(chatObj: JSONObject): TelegramDialog {
        val chatId = chatObj.optLong("id").toString()
        val username = chatObj.optString("username", "")
        val title = chatObj.optString("title").ifEmpty {
            val first = chatObj.optString("first_name", "")
            val last = chatObj.optString("last_name", "")
            "$first $last".trim().ifEmpty {
                if (username.isNotEmpty()) "@$username" else chatId
            }
        }
        val type = chatObj.optString("type", "group")
        return TelegramDialog(id = chatId, title = title, type = type)
    }

    suspend fun getMe(botToken: String): Result<JSONObject> = withContext(Dispatchers.IO) {
        val token = normalizeToken(botToken)
        if (token.isEmpty()) {
            return@withContext Result.failure(IOException("Bot token is empty"))
        }
        try {
            val url = "$BASE_URL$token/getMe"
            val request = Request.Builder().url(url).get().build()
            fastHttpClient.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: ""

                if (!response.isSuccessful) {
                    val desc = try {
                        JSONObject(body).optString("description", "")
                    } catch (_: Exception) {
                        ""
                    }
                    val detail = if (desc.isNotEmpty()) "HTTP ${response.code}: $desc" else "Telegram HTTP ${response.code}: $body"
                    return@withContext Result.failure(IOException(detail))
                }

                val json = JSONObject(body)
                if (json.optBoolean("ok")) {
                    Result.success(json.getJSONObject("result"))
                } else {
                    Result.failure(IOException(json.optString("description", "Unknown error")))
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "getMe failed", e)
            Result.failure(formatError(e))
        }
    }

    suspend fun resolveChat(botToken: String, chatIdOrUsername: String): Result<TelegramDialog> = withContext(Dispatchers.IO) {
        val token = normalizeToken(botToken)
        val cleanChat = chatIdOrUsername.trim()
        if (token.isEmpty() || cleanChat.isEmpty()) {
            return@withContext Result.failure(IOException("Bot token and chat target are required"))
        }
        try {
            val encodedChat = URLEncoder.encode(cleanChat, "UTF-8")
            val url = "$BASE_URL$token/getChat?chat_id=$encodedChat"
            val request = Request.Builder().url(url).get().build()
            fastHttpClient.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: ""
                if (!response.isSuccessful) {
                    val desc = try {
                        JSONObject(body).optString("description", "HTTP ${response.code}")
                    } catch (_: Exception) {
                        "HTTP ${response.code}"
                    }
                    return@withContext Result.failure(IOException(desc))
                }
                val json = JSONObject(body)
                if (json.optBoolean("ok")) {
                    Result.success(parseDialogFromChatObj(json.getJSONObject("result")))
                } else {
                    Result.failure(IOException(json.optString("description", "Could not resolve chat")))
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "resolveChat failed for $cleanChat", e)
            Result.failure(formatError(e))
        }
    }

    suspend fun deleteMessage(botToken: String, chatId: String, messageId: Long): Result<Boolean> = withContext(Dispatchers.IO) {
        val token = normalizeToken(botToken)
        val cleanChat = chatId.trim()
        if (token.isEmpty() || cleanChat.isEmpty() || messageId <= 0L) {
            return@withContext Result.failure(IOException("Bot token, chat ID, and valid message ID are required"))
        }
        try {
            val payload = JSONObject()
                .put("chat_id", cleanChat)
                .put("message_id", messageId)
                .toString()
            val req = Request.Builder()
                .url("$BASE_URL$token/deleteMessage")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            fastHttpClient.newCall(req).execute().use { response ->
                val body = response.body?.string() ?: "{}"
                val json = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
                if (response.isSuccessful && json.optBoolean("ok", false)) {
                    Result.success(true)
                } else {
                    val desc = json.optString("description", "HTTP ${response.code}")
                    Result.failure(IOException(desc))
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "deleteMessage failed for chat=$cleanChat msg=$messageId", e)
            Result.failure(formatError(e))
        }
    }

    suspend fun getRecentDialogs(
        botToken: String,
        fallbackChatIds: List<String> = emptyList(),
        onMigrationsDiscovered: ((Map<String, String>) -> Unit)? = null
    ): Result<List<TelegramDialog>> = withContext(Dispatchers.IO) {
        val token = normalizeToken(botToken)
        if (token.isEmpty()) {
            return@withContext Result.failure(IOException("Bot token not configured"))
        }
        try {
            val dialogsMap = linkedMapOf<String, TelegramDialog>()
            val discoveredMigrations = linkedMapOf<String, String>()
            var updatesError: Exception? = null

            try {
                val allowedJson = JSONArray(
                    listOf(
                        "message",
                        "edited_message",
                        "channel_post",
                        "edited_channel_post",
                        "my_chat_member",
                        "chat_member",
                        "chat_join_request"
                    )
                ).toString()
                val encodedAllowed = URLEncoder.encode(allowedJson, "UTF-8")
                var nextOffset: Long? = null

                for (page in 0 until 5) {
                    val offsetPart = if (nextOffset != null) "&offset=$nextOffset" else ""
                    val url = "$BASE_URL$token/getUpdates?limit=100&allowed_updates=$encodedAllowed$offsetPart"
                    val request = Request.Builder().url(url).get().build()
                    var pageCount = 0
                    var maxUpdateId: Long? = null

                    fastHttpClient.newCall(request).execute().use { response ->
                        val body = response.body?.string() ?: ""
                        if (response.isSuccessful) {
                            val json = JSONObject(body)
                            if (json.optBoolean("ok")) {
                                val updates = json.getJSONArray("result")
                                pageCount = updates.length()
                                for (i in 0 until updates.length()) {
                                    val update = updates.getJSONObject(i)
                                    val uid = update.optLong("update_id", -1L)
                                    if (uid >= 0L) {
                                        maxUpdateId = if (maxUpdateId == null) uid else maxOf(maxUpdateId!!, uid)
                                    }
                                    val myMember = update.optJSONObject("my_chat_member")
                                    if (myMember != null) {
                                        val newStatus = myMember.optJSONObject("new_chat_member")?.optString("status", "") ?: ""
                                        if (newStatus == "left" || newStatus == "kicked") {
                                            continue
                                        }
                                    }
                                    val msgObj = update.optJSONObject("message")
                                        ?: update.optJSONObject("edited_message")
                                    val containerObj = myMember
                                        ?: msgObj
                                        ?: update.optJSONObject("channel_post")
                                        ?: update.optJSONObject("edited_channel_post")
                                        ?: update.optJSONObject("chat_member")
                                        ?: update.optJSONObject("chat_join_request")
                                    val chatObj = containerObj?.optJSONObject("chat")

                                    if (chatObj != null && chatObj.optString("type", "") != "private") {
                                        val dialog = parseDialogFromChatObj(chatObj)
                                        val migTo = msgObj?.optLong("migrate_to_chat_id", 0L) ?: 0L
                                        val migFrom = msgObj?.optLong("migrate_from_chat_id", 0L) ?: 0L
                                        if (migTo != 0L) {
                                            val oldId = dialog.id
                                            val newId = migTo.toString()
                                            discoveredMigrations[oldId] = newId
                                            dialogsMap.remove(oldId)
                                            dialogsMap[newId] = dialog.copy(id = newId, type = "supergroup")
                                        } else {
                                            if (migFrom != 0L) {
                                                val oldId = migFrom.toString()
                                                discoveredMigrations[oldId] = dialog.id
                                                dialogsMap.remove(oldId)
                                            }
                                            if (!discoveredMigrations.containsKey(dialog.id)) {
                                                dialogsMap[dialog.id] = dialog
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            val desc = try {
                                JSONObject(body).optString("description", "HTTP ${response.code}")
                            } catch (_: Exception) {
                                "HTTP ${response.code}"
                            }
                            updatesError = IOException(desc)
                        }
                    }

                    // Advance offset only if 100-item page cap is reached so Mac app still receives recent updates
                    if (pageCount < 100 || maxUpdateId == null) break
                    nextOffset = maxUpdateId + 1
                }
            } catch (e: Exception) {
                Log.w(TAG, "getUpdates lookup failed: ${e.message}")
                updatesError = formatError(e)
            }

            if (discoveredMigrations.isNotEmpty()) {
                onMigrationsDiscovered?.invoke(discoveredMigrations.toMap())
            }

            // Refresh all previously known/cached target chats concurrently via getChat
            val toResolve = fallbackChatIds
                .map { it.trim() }
                .filter { it.isNotEmpty() && !dialogsMap.containsKey(it) && !discoveredMigrations.containsKey(it) }
                .distinct()
            if (toResolve.isNotEmpty()) {
                val resolvedList = coroutineScope {
                    toResolve.map { cid ->
                        async { resolveChat(token, cid).getOrNull() }
                    }.awaitAll()
                }
                resolvedList.filterNotNull().forEach { dialog ->
                    if (!discoveredMigrations.containsKey(dialog.id)) {
                        dialogsMap[dialog.id] = dialog
                    }
                }
            }

            if (dialogsMap.isEmpty() && updatesError != null && fallbackChatIds.isEmpty()) {
                Result.failure(updatesError!!)
            } else {
                Result.success(dialogsMap.values.toList())
            }
        } catch (e: Exception) {
            Log.e(TAG, "getRecentDialogs failed", e)
            Result.failure(formatError(e))
        }
    }

    private fun ensureFileExtension(fileName: String, mimeType: String): String {
        if (fileName.contains('.') && fileName.substringAfterLast('.').length in 1..6) {
            return fileName
        }
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)?.lowercase()
        return if (!ext.isNullOrBlank()) "$fileName.$ext" else fileName
    }

    /**
     * Checks Telegram Bot API sendPhoto limits:
     * - <= 10 MB file size
     * - Standard web format (JPEG, PNG, GIF, WEBP — not HEIC/HEIF/DNG/RAW)
     * - width + height <= 10,000 px and aspect ratio <= 20:1 (high-res 50MP+ photos can exceed 10,000 px!)
     * Returns true when the image must be sent via sendDocument instead to avoid PHOTO_INVALID_DIMENSIONS.
     */
    private fun shouldSendPhotoAsDocument(
        context: Context,
        uri: Uri,
        fileName: String,
        mimeType: String,
        fileSize: Long
    ): Boolean {
        if (fileSize > 10L * 1024L * 1024L) {
            Log.i(TAG, "Routing >10MB image '$fileName' ($fileSize bytes) to sendDocument.")
            return true
        }
        val lowerMime = mimeType.lowercase()
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val allowedMimes = setOf("image/jpeg", "image/jpg", "image/png", "image/gif", "image/webp")
        val allowedExts = setOf("", "jpg", "jpeg", "png", "gif", "webp")
        if ((lowerMime.startsWith("image/") && lowerMime !in allowedMimes) || ext !in allowedExts) {
            Log.i(TAG, "Routing non-JPEG/PNG/WEBP image '$fileName' ($mimeType) to sendDocument.")
            return true
        }
        return try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, opts)
            }
            val w = opts.outWidth
            val h = opts.outHeight
            if (w <= 0 || h <= 0) {
                Log.i(TAG, "Could not decode image bounds for '$fileName'; routing to sendDocument.")
                true
            } else {
                val sum = w + h
                val maxDim = maxOf(w, h)
                val minDim = maxOf(1, minOf(w, h))
                val invalid = sum > 10000 || (maxDim.toDouble() / minDim.toDouble()) > 20.0
                if (invalid) {
                    Log.i(TAG, "Image '$fileName' (${w}x${h}, sum=$sum) exceeds sendPhoto limits; routing to sendDocument.")
                }
                invalid
            }
        } catch (e: Exception) {
            Log.w(TAG, "Image dimension probe failed for '$fileName': ${e.message}")
            false
        }
    }

    private fun audioMimeForName(fileName: String, fallback: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "mp3" -> "audio/mpeg"
            "m4a", "alac" -> "audio/mp4"
            "aac" -> "audio/aac"
            "flac" -> "audio/flac"
            "wav" -> "audio/wav"
            "ogg" -> "audio/ogg"
            "opus" -> "audio/opus"
            "wma" -> "audio/x-ms-wma"
            "aiff", "aif" -> "audio/aiff"
            "ape" -> "audio/x-ape"
            "wv" -> "audio/wavpack"
            else -> fallback.ifBlank { "audio/mpeg" }
        }
    }

    suspend fun sendTextMessage(
        botToken: String,
        chatId: String,
        text: String,
        apiBaseUrl: String = BASE_URL
    ): Result<Long> = withContext(Dispatchers.IO) {
        val token = normalizeToken(botToken)
        val cleanChat = chatId.trim()
        if (token.isEmpty() || cleanChat.isEmpty()) {
            return@withContext Result.failure(IOException("Bot token and notification chat ID are required"))
        }
        try {
            val safeText = text.replace(Regex("\\b\\d{6,12}:[A-Za-z0-9_-]{20,}\\b"), "[REDACTED_TOKEN]")
                .take(3900)
            val payload = JSONObject()
                .put("chat_id", cleanChat)
                .put("text", safeText)
                .put("disable_web_page_preview", true)
                .toString()
            val req = Request.Builder()
                .url("$apiBaseUrl$token/sendMessage")
                .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            fastHttpClient.newCall(req).execute().use { response ->
                val body = response.body?.string() ?: "{}"
                val json = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
                if (response.isSuccessful && json.optBoolean("ok", false)) {
                    Result.success(json.optJSONObject("result")?.optLong("message_id", 0L) ?: 0L)
                } else {
                    Result.failure(IOException(json.optString("description", "HTTP ${response.code}")))
                }
            }
        } catch (e: Exception) {
            Result.failure(formatError(e))
        }
    }

    suspend fun pollDesktopTaskStatus(serverUrl: String, taskId: Long): Result<DesktopTaskPollResult> = withContext(Dispatchers.IO) {
        if (serverUrl.isBlank() || taskId <= 0L) {
            return@withContext Result.failure(IOException("Missing Mac URL or task ID"))
        }
        try {
            val base = normalizeDesktopUrl(serverUrl)
            val req = Request.Builder().url("$base/api/tasks/$taskId").get().build()
            fastHttpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IOException("HTTP ${resp.code}"))
                }
                val json = JSONObject(resp.body?.string() ?: "{}")
                val taskObj = json.optJSONObject("task") ?: return@withContext Result.failure(IOException("Missing task payload"))
                val status = taskObj.optString("status", "")
                val msgId = if (taskObj.isNull("message_id")) null else taskObj.optLong("message_id").takeIf { it > 0L }
                val err = if (taskObj.isNull("error_message")) null else taskObj.optString("error_message").takeIf { it.isNotBlank() }
                Result.success(DesktopTaskPollResult(status, msgId, err))
            }
        } catch (e: Exception) {
            Result.failure(formatError(e))
        }
    }

    suspend fun relayFileToDesktopServer(
        context: Context,
        serverUrl: String,
        task: UploadTask,
        onProgress: (bytesUploaded: Long, totalBytes: Long) -> Unit,
        onCallCreated: ((okhttp3.Call) -> Unit)? = null,
        isAborted: (() -> Boolean)? = null
    ): Result<Long> = withContext(Dispatchers.IO) {
        val raw = serverUrl.trim().trimEnd('/')
        if (raw.isEmpty()) {
            return@withContext Result.failure(IOException("Mac Uploader URL is empty — set it in Settings or enable Wi-Fi auto-discovery."))
        }
        try {
            val base = normalizeDesktopUrl(raw)
            val uri = Uri.parse(task.uriString)
            val safeName = ensureFileExtension(task.fileName, task.mimeType)
            val qs = buildString {
                append("file_name=").append(URLEncoder.encode(safeName, "UTF-8"))
                append("&file_size=").append(task.fileSize)
                append("&target_chat=").append(URLEncoder.encode(task.targetChat, "UTF-8"))
                if (task.chatTitle.isNotBlank()) append("&chat_title=").append(URLEncoder.encode(task.chatTitle, "UTF-8"))
                if (task.caption.isNotBlank()) append("&caption=").append(URLEncoder.encode(task.caption, "UTF-8"))
                append("&media_type=").append(URLEncoder.encode(task.mediaType, "UTF-8"))
                append("&force_document=").append(task.forceDocument)
                append("&skip_duplicates=true")
                append("&auto_split=true")
                append("&split_size_mb=1900")
                if (task.sessionId.isNotBlank()) append("&session_id=").append(URLEncoder.encode(task.sessionId, "UTF-8"))
                append("&sequence_order=").append(task.sequenceOrder)
            }
            val body = ProgressRequestBody(
                context = context,
                uri = uri,
                mimeType = "application/octet-stream",
                totalBytes = task.fileSize,
                onProgress = onProgress,
                isAborted = isAborted
            )
            val req = Request.Builder()
                .url("$base/api/upload-stream?$qs")
                .post(body)
                .build()
            val call = httpClient.newCall(req)
            onCallCreated?.invoke(call)
            call.execute().use { resp ->
                val respBody = resp.body?.string() ?: "{}"
                val json = try { JSONObject(respBody) } catch (_: Exception) { JSONObject() }
                if (!resp.isSuccessful) {
                    val detail = json.optString("detail", "Mac Relay failed: HTTP ${resp.code}")
                    return@withContext Result.failure(IOException(detail))
                }
                val macTaskId = json.optLong("task_id", 0L)
                Result.success(macTaskId)
            }
        } catch (se: SecurityException) {
            Result.failure(IOException("Media access expired — please re-pick and upload.", se))
        } catch (e: Exception) {
            Result.failure(formatError(e))
        }
    }

    suspend fun uploadMedia(
        context: Context,
        botToken: String,
        task: UploadTask,
        onProgress: (bytesUploaded: Long, totalBytes: Long) -> Unit,
        onCallCreated: ((okhttp3.Call) -> Unit)? = null,
        isAborted: (() -> Boolean)? = null,
        apiBaseUrl: String = BASE_URL
    ): Result<Long> = withContext(Dispatchers.IO) {
        val token = normalizeToken(botToken)
        try {
            val uri = Uri.parse(task.uriString)
            val safeUploadName = ensureFileExtension(task.fileName, task.mimeType)
            val isDoc = task.forceDocument || task.mediaType == "document"
            var activeEndpoint = when {
                isDoc -> "sendDocument"
                task.mediaType == "video" -> "sendVideo"
                task.mediaType == "audio" -> "sendAudio"
                task.mediaType == "photo" -> {
                    if (shouldSendPhotoAsDocument(context, uri, safeUploadName, task.mimeType, task.fileSize)) {
                        "sendDocument"
                    } else {
                        "sendPhoto"
                    }
                }
                else -> "sendDocument"
            }

            fun buildMultipart(targetChatId: String, endpoint: String): MultipartBody {
                val fileParamName = when (endpoint) {
                    "sendVideo" -> "video"
                    "sendPhoto" -> "photo"
                    "sendAudio" -> "audio"
                    else -> "document"
                }

                val effectiveMime = if (endpoint == "sendAudio") {
                    audioMimeForName(safeUploadName, task.mimeType)
                } else {
                    task.mimeType
                }
                val progressBody = ProgressRequestBody(
                    context = context,
                    uri = uri,
                    mimeType = effectiveMime,
                    totalBytes = task.fileSize,
                    onProgress = onProgress,
                    isAborted = isAborted
                )

                val multipartBuilder = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("chat_id", targetChatId)

                val includeFilename = com.telegram.uploader.data.db.AppDatabaseHelper
                    .getInstance(context)
                    .getSetting("include_filename_in_caption", "true") == "true"
                val rawCaption = task.caption.trim()
                val rawFinalCaption = if (includeFilename && task.fileName.isNotBlank()) {
                    when {
                        rawCaption.isEmpty() -> task.fileName
                        !rawCaption.contains(task.fileName) -> "$rawCaption\n📎 ${task.fileName}"
                        else -> rawCaption
                    }
                } else {
                    rawCaption
                }
                // Telegram Bot API caps media captions at 1024 characters
                val finalCaption = if (rawFinalCaption.length > 1024) {
                    rawFinalCaption.take(1021) + "..."
                } else {
                    rawFinalCaption
                }
                if (finalCaption.isNotEmpty()) {
                    multipartBuilder.addFormDataPart("caption", finalCaption)
                }

                // STREAMING ATTRIBUTE: Enable Telegram inline progressive player streaming for video
                if (endpoint == "sendVideo" && !task.forceDocument) {
                    multipartBuilder.addFormDataPart("supports_streaming", "true")
                }

                multipartBuilder.addFormDataPart(fileParamName, safeUploadName, progressBody)
                return multipartBuilder.build()
            }

            var activeChatId = task.targetChat
            var retriedMigration = false
            var fellBackToDocument = false
            var rateLimitRetries = 0
            while (true) {
                if (isAborted?.invoke() == true) {
                    return@withContext Result.failure(IOException("Upload paused by user"))
                }
                val request = Request.Builder()
                    .url("$apiBaseUrl$token/$activeEndpoint")
                    .post(buildMultipart(activeChatId, activeEndpoint))
                    .build()

                val call = httpClient.newCall(request)
                onCallCreated?.invoke(call)
                call.execute().use { response ->
                    val responseBody = response.body?.string() ?: ""

                    if (!response.isSuccessful) {
                        val errJson = try { JSONObject(responseBody) } catch (_: Exception) { null }
                        val paramsObj = errJson?.optJSONObject("parameters")
                        val migratedId = paramsObj?.optLong("migrate_to_chat_id", 0L) ?: 0L
                        if (!retriedMigration && migratedId != 0L) {
                            retriedMigration = true
                            activeChatId = migratedId.toString()
                            Log.i(TAG, "Chat ${task.targetChat} migrated to supergroup $activeChatId; retrying upload.")
                            return@use
                        }

                        if (response.code == 429 && rateLimitRetries < 3) {
                            val retryAfter = (paramsObj?.optInt("retry_after", 5) ?: 5).coerceIn(1, 60)
                            rateLimitRetries++
                            Log.w(TAG, "Telegram 429 FloodWait (${retryAfter}s) on ${task.fileName}; waiting...")
                            delay((retryAfter + 1) * 1000L)
                            return@use
                        }

                        val errorMsg = errJson?.optString("description", "HTTP ${response.code}")
                            ?: "HTTP ${response.code}: $responseBody"

                        if (!fellBackToDocument && activeEndpoint == "sendPhoto" &&
                            (response.code == 400 || response.code == 413)
                        ) {
                            fellBackToDocument = true
                            activeEndpoint = "sendDocument"
                            Log.w(TAG, "sendPhoto rejected '${task.fileName}' ($errorMsg); falling back to sendDocument.")
                            return@use
                        }

                        return@withContext Result.failure(IOException(errorMsg))
                    }

                    val json = JSONObject(responseBody)
                    if (json.optBoolean("ok")) {
                        val resultObj = json.getJSONObject("result")
                        val messageId = resultObj.optLong("message_id", 0L)
                        return@withContext Result.success(messageId)
                    } else {
                        val desc = json.optString("description", "Upload failed")
                        return@withContext Result.failure(IOException(desc))
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            Result.failure(IOException("Upload failed"))
        } catch (se: SecurityException) {
            Log.e(TAG, "Permission lost for ${task.uriString}", se)
            Result.failure(IOException("Media access expired — please re-pick and upload.", se))
        } catch (e: Exception) {
            Log.e(TAG, "uploadMedia failed", e)
            Result.failure(formatError(e))
        }
    }

    private fun normalizeDesktopUrl(serverUrl: String): String {
        val withScheme = enforceLanCleartextPolicy(serverUrl)
        val parsed = Uri.parse(withScheme)
        return if (
            parsed.scheme.equals("http", ignoreCase = true) &&
            parsed.port == -1 &&
            !parsed.host.isNullOrBlank() &&
            parsed.path.isNullOrEmpty()
        ) {
            "http://${parsed.host}:8080"
        } else {
            withScheme.trimEnd('/')
        }
    }

    private fun parseDesktopSyncResponse(normalizedBase: String, body: String): DesktopSyncResult {
        val json = JSONObject(body)
        val dialogsJson = json.optJSONArray("dialogs")
        val dialogs = mutableListOf<TelegramDialog>()
        if (dialogsJson != null) {
            for (i in 0 until dialogsJson.length()) {
                val obj = dialogsJson.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                if (id.isEmpty()) continue
                dialogs.add(
                    TelegramDialog(
                        id = id,
                        title = obj.optString("title", id).ifBlank { id },
                        type = obj.optString("type", "group").ifBlank { "group" }
                    )
                )
            }
        }

        val filesJson = json.optJSONArray("completed_files")
        val completedFiles = mutableListOf<KnownFileSignature>()
        if (filesJson != null) {
            for (i in 0 until filesJson.length()) {
                val obj = filesJson.optJSONObject(i) ?: continue
                val name = obj.optString("file_name", "").trim()
                val chat = obj.optString("target_chat", "").trim()
                if (name.isEmpty() || chat.isEmpty()) continue
                val origSize = if (obj.isNull("original_file_size")) null else obj.optLong("original_file_size")
                val msgId = if (obj.isNull("message_id")) null else obj.optLong("message_id")
                completedFiles.add(
                    KnownFileSignature(
                        fileName = name,
                        fileSize = obj.optLong("file_size", 0L),
                        originalFileSize = origSize,
                        targetChat = chat,
                        telegramMessageId = msgId
                    )
                )
            }
        }

        val migrationsMap = linkedMapOf<String, String>()
        val migJson = json.optJSONArray("migrations")
        if (migJson != null) {
            for (i in 0 until migJson.length()) {
                val obj = migJson.optJSONObject(i) ?: continue
                val oldId = obj.optString("old_id", "").trim()
                val newId = obj.optString("new_id", "").trim()
                if (oldId.isNotEmpty() && newId.isNotEmpty() && oldId != newId) {
                    migrationsMap[oldId] = newId
                }
            }
        }

        val splitSets = mutableListOf<CompletedSplitSetRecord>()
        val sArr = json.optJSONArray("split_sets")
        if (sArr != null) {
            for (i in 0 until sArr.length()) {
                val obj = sArr.optJSONObject(i) ?: continue
                val chat = obj.optString("target_chat", "").trim()
                val hash = obj.optString("parent_sha256", "").trim().lowercase()
                val sName = obj.optString("source_name", "").trim()
                if (chat.isEmpty() || hash.isEmpty() || sName.isEmpty()) continue
                splitSets.add(
                    CompletedSplitSetRecord(
                        targetChat = chat,
                        parentSha256 = hash,
                        sourceName = sName,
                        sourceSize = obj.optLong("source_size", 0L),
                        totalParts = obj.optInt("total_parts", 0),
                        firstMessageId = if (obj.isNull("first_message_id")) null else obj.optLong("first_message_id"),
                        completedAt = normalizeSyncTsMs(obj.opt("completed_at"))
                    )
                )
            }
        }

        return DesktopSyncResult(
            normalizedBaseUrl = normalizedBase,
            dialogs = dialogs,
            completedFiles = completedFiles,
            migrations = migrationsMap,
            splitSets = splitSets
        )
    }

    suspend fun discoverDesktopServer(context: Context, timeoutMs: Long = 1800L): String? = withContext(Dispatchers.IO) {
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val nsdManager = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
                if (nsdManager == null) {
                    cont.resume(null)
                    return@suspendCancellableCoroutine
                }

                val finished = java.util.concurrent.atomic.AtomicBoolean(false)
                var discoveryListener: NsdManager.DiscoveryListener? = null

                fun stopSafely() {
                    val listener = discoveryListener ?: return
                    try {
                        nsdManager.stopServiceDiscovery(listener)
                    } catch (_: Exception) {}
                }

                fun completeWith(url: String?) {
                    if (finished.compareAndSet(false, true)) {
                        stopSafely()
                        if (cont.isActive) cont.resume(url)
                    }
                }

                val listener = object : NsdManager.DiscoveryListener {
                    override fun onDiscoveryStarted(regType: String) {}

                    override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                        if (finished.get()) return
                        @Suppress("DEPRECATION")
                        nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                                Log.d(TAG, "mDNS resolve failed: $errorCode")
                            }

                            override fun onServiceResolved(resolved: NsdServiceInfo) {
                                @Suppress("DEPRECATION")
                                val addr: InetAddress? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                    resolved.hostAddresses.firstOrNull { it is Inet4Address }
                                        ?: resolved.hostAddresses.firstOrNull()
                                        ?: resolved.host
                                } else {
                                    resolved.host
                                }
                                val rawHost = addr?.hostAddress?.substringBefore('%')?.trim().orEmpty()
                                val port = resolved.port
                                if (rawHost.isNotEmpty() && port > 0) {
                                    val formattedHost = if (rawHost.contains(":") && !rawHost.startsWith("[")) "[$rawHost]" else rawHost
                                    completeWith("http://$formattedHost:$port")
                                }
                            }
                        })
                    }

                    override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
                    override fun onDiscoveryStopped(serviceType: String) {}
                    override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                        completeWith(null)
                    }

                    override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                }

                discoveryListener = listener
                cont.invokeOnCancellation { stopSafely() }

                try {
                    nsdManager.discoverServices("_telegramuploader._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
                } catch (e: Exception) {
                    Log.d(TAG, "mDNS discovery unavailable: ${e.message}")
                    completeWith(null)
                }
            }
        }
    }

    suspend fun syncFromDesktopServer(serverUrl: String): Result<DesktopSyncResult> =
        syncWithDesktopServer(serverUrl, emptyList())

    suspend fun syncWithDesktopServer(
        serverUrl: String,
        localDialogs: List<TelegramDialog> = emptyList(),
        localSplitSets: List<CompletedSplitSetRecord> = emptyList()
    ): Result<DesktopSyncResult> = withContext(Dispatchers.IO) {
        val raw = serverUrl.trim().trimEnd('/')
        if (raw.isEmpty()) {
            return@withContext Result.failure(IOException("Enter your Mac app server address (e.g. http://<mac-ip>:8080)"))
        }
        try {
            val normalizedBase = normalizeDesktopUrl(raw)
            val syncClient = fastHttpClient.newBuilder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(6, TimeUnit.SECONDS)
                .build()

            val request = if (localDialogs.isEmpty() && localSplitSets.isEmpty()) {
                Request.Builder()
                    .url("$normalizedBase/api/mobile/sync")
                    .get()
                    .build()
            } else {
                val arr = JSONArray()
                localDialogs.forEach { d ->
                    arr.put(
                        JSONObject().apply {
                            put("id", d.id)
                            put("title", d.title)
                            put("type", d.type)
                        }
                    )
                }
                val sArr = JSONArray()
                localSplitSets.forEach { s ->
                    sArr.put(
                        JSONObject().apply {
                            put("target_chat", s.targetChat)
                            put("parent_sha256", s.parentSha256)
                            put("source_name", s.sourceName)
                            put("source_size", s.sourceSize)
                            put("total_parts", s.totalParts)
                            if (s.firstMessageId != null) put("first_message_id", s.firstMessageId) else put("first_message_id", JSONObject.NULL)
                            put("completed_at", s.completedAt)
                        }
                    )
                }
                val payload = JSONObject()
                    .put("dialogs", arr)
                    .put("split_sets", sArr)
                    .toString()
                val body = payload.toRequestBody("application/json; charset=utf-8".toMediaType())
                Request.Builder()
                    .url("$normalizedBase/api/dialogs/sync")
                    .post(body)
                    .build()
            }

            syncClient.newCall(request).execute().use { response ->
                val body = response.body?.string() ?: ""
                if (!response.isSuccessful) {
                    return@withContext Result.failure(IOException("Mac sync failed: HTTP ${response.code}"))
                }
                Result.success(parseDesktopSyncResponse(normalizedBase, body))
            }
        } catch (e: Exception) {
            Log.e(TAG, "syncWithDesktopServer failed for $raw", e)
            Result.failure(formatError(e))
        }
    }

    private fun normalizeSyncTsMs(raw: Any?): Long {
        if (raw == null || raw === JSONObject.NULL) return 0L
        val num = when (raw) {
            is Number -> raw.toDouble()
            is String -> raw.trim().toDoubleOrNull() ?: 0.0
            else -> 0.0
        }
        if (num <= 0.0) return 0L
        return if (num < 1_000_000_000_000.0) kotlin.math.round(num * 1000.0).toLong() else kotlin.math.round(num).toLong()
    }

    private fun resolveMigrationTarget(rawId: String, migMap: Map<String, String>): String {
        var cur = rawId.trim()
        val seen = mutableSetOf<String>()
        while (cur in migMap && seen.add(cur)) {
            cur = migMap[cur] ?: break
        }
        return cur
    }

    private fun parseCloudSnapshotFromJson(json: JSONObject): CloudSyncSnapshot {
        val dialogs = mutableListOf<CloudDialogRecord>()
        val dArr = json.optJSONArray("dialogs")
        if (dArr != null) {
            for (i in 0 until dArr.length()) {
                val obj = dArr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                if (id.isEmpty()) continue
                dialogs.add(
                    CloudDialogRecord(
                        id = id,
                        title = obj.optString("title", id).trim().ifEmpty { id },
                        type = obj.optString("type", "group").trim().ifEmpty { "group" },
                        updatedAt = normalizeSyncTsMs(obj.opt("updated_at")),
                        username = obj.optString("username", "").trim().takeIf { it.isNotEmpty() && it != "null" }
                    )
                )
            }
        }

        val hidden = mutableListOf<CloudHiddenRecord>()
        val hArr = json.optJSONArray("hidden_dialogs")
        if (hArr != null) {
            for (i in 0 until hArr.length()) {
                val obj = hArr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                if (id.isEmpty()) continue
                hidden.add(CloudHiddenRecord(id = id, updatedAt = normalizeSyncTsMs(obj.opt("updated_at"))))
            }
        }

        val migrations = mutableListOf<CloudMigrationRecord>()
        val mArr = json.optJSONArray("migrations")
        if (mArr != null) {
            for (i in 0 until mArr.length()) {
                val obj = mArr.optJSONObject(i) ?: continue
                val oldId = obj.optString("old_id", "").trim()
                val newId = obj.optString("new_id", "").trim()
                if (oldId.isEmpty() || newId.isEmpty() || oldId == newId) continue
                migrations.add(
                    CloudMigrationRecord(
                        oldId = oldId,
                        newId = newId,
                        title = obj.optString("title", newId).trim().ifEmpty { newId },
                        updatedAt = normalizeSyncTsMs(obj.opt("updated_at"))
                    )
                )
            }
        }

        val files = mutableListOf<CloudCompletedFileRecord>()
        val fArr = json.optJSONArray("completed_files")
        if (fArr != null) {
            for (i in 0 until fArr.length()) {
                val obj = fArr.optJSONObject(i) ?: continue
                val fname = obj.optString("file_name", "").trim()
                val chat = obj.optString("target_chat", "").trim()
                if (fname.isEmpty() || chat.isEmpty()) continue
                val orig = if (obj.isNull("original_file_size")) null else obj.optLong("original_file_size")
                val msgId = if (obj.isNull("message_id")) null else obj.optLong("message_id")
                val compAt = obj.optString("completed_at", "").trim().takeIf { it.isNotEmpty() && it != "null" }
                files.add(
                    CloudCompletedFileRecord(
                        fileName = fname,
                        fileSize = obj.optLong("file_size", 0L),
                        originalFileSize = orig,
                        targetChat = chat,
                        messageId = msgId,
                        completedAt = compAt
                    )
                )
            }
        }

        val splitSets = mutableListOf<CompletedSplitSetRecord>()
        val sArr = json.optJSONArray("split_sets")
        if (sArr != null) {
            for (i in 0 until sArr.length()) {
                val obj = sArr.optJSONObject(i) ?: continue
                val chat = obj.optString("target_chat", "").trim()
                val hash = obj.optString("parent_sha256", "").trim().lowercase()
                val sName = obj.optString("source_name", "").trim()
                if (chat.isEmpty() || hash.isEmpty() || sName.isEmpty()) continue
                splitSets.add(
                    CompletedSplitSetRecord(
                        targetChat = chat,
                        parentSha256 = hash,
                        sourceName = sName,
                        sourceSize = obj.optLong("source_size", 0L),
                        totalParts = obj.optInt("total_parts", 0),
                        firstMessageId = if (obj.isNull("first_message_id")) null else obj.optLong("first_message_id"),
                        completedAt = normalizeSyncTsMs(obj.opt("completed_at"))
                    )
                )
            }
        }

        return CloudSyncSnapshot(dialogs, hidden, migrations, files, splitSets)
    }

    private fun canonicalCloudSignature(snap: CloudSyncSnapshot?): String {
        if (snap == null) return ""
        val dPart = snap.dialogs
            .map { "${it.id}|${it.title}|${it.username.orEmpty()}|${it.type}" }
            .sorted()
            .joinToString(";")
        val hPart = snap.hiddenDialogs
            .map { it.id }
            .sorted()
            .joinToString(";")
        val mPart = snap.migrations
            .map { "${it.oldId}->${it.newId}" }
            .sorted()
            .joinToString(";")
        val fPart = snap.completedFiles
            .map { "${it.targetChat}|${it.fileName.lowercase()}|${it.fileSize}|${it.originalFileSize ?: -1}|${it.messageId ?: -1}" }
            .sorted()
            .joinToString(";")
        val sPart = snap.splitSets
            .map { "${it.targetChat}|${it.parentSha256.lowercase()}|${it.sourceName.lowercase()}|${it.sourceSize}|${it.totalParts}|${it.firstMessageId ?: -1}" }
            .sorted()
            .joinToString(";")
        return "$dPart##$hPart##$mPart##$fPart##$sPart"
    }

    private fun mergeCloudSnapshots(
        local: CloudSyncSnapshot,
        remote: CloudSyncSnapshot?
    ): Pair<CloudSyncSnapshot, Boolean> {
        val remoteMissing = remote == null
        val sources = listOfNotNull(remote, local)

        val migRecords = linkedMapOf<String, CloudMigrationRecord>()
        for (src in sources) {
            for (m in src.migrations) {
                val oldId = m.oldId.trim()
                val newId = m.newId.trim()
                if (oldId.isEmpty() || newId.isEmpty() || oldId == newId) continue
                val prev = migRecords[oldId]
                if (prev == null || m.updatedAt > prev.updatedAt) {
                    val bestTitle = if (m.title != newId || prev == null) m.title else prev.title
                    migRecords[oldId] = m.copy(oldId = oldId, newId = newId, title = bestTitle)
                } else if (prev.title == newId && m.title != newId) {
                    migRecords[oldId] = prev.copy(title = m.title)
                }
            }
        }
        var migMap = migRecords.mapValues { it.value.newId }
        for ((k, rec) in migRecords.entries.toList()) {
            migRecords[k] = rec.copy(newId = resolveMigrationTarget(rec.newId, migMap))
        }
        migMap = migRecords.mapValues { it.value.newId }

        val activeById = linkedMapOf<String, CloudDialogRecord>()
        val hiddenById = linkedMapOf<String, CloudHiddenRecord>()

        for (src in sources) {
            for (d in src.dialogs) {
                val rawId = d.id.trim()
                if (rawId.isEmpty()) continue
                val cid = resolveMigrationTarget(rawId, migMap)
                val title = d.title.trim().ifEmpty { cid }
                val prev = activeById[cid]
                if (prev == null) {
                    activeById[cid] = d.copy(id = cid, title = title)
                } else if (d.updatedAt > prev.updatedAt) {
                    val bestTitle = if (title != cid || prev.title == cid) title else prev.title
                    activeById[cid] = d.copy(
                        id = cid,
                        title = bestTitle,
                        username = d.username ?: prev.username,
                        type = d.type.ifBlank { prev.type }
                    )
                } else {
                    val fixedTitle = if (prev.title == cid && title != cid) title else prev.title
                    val fixedUser = prev.username ?: d.username
                    if (fixedTitle != prev.title || fixedUser != prev.username) {
                        activeById[cid] = prev.copy(title = fixedTitle, username = fixedUser)
                    }
                }
            }

            for (h in src.hiddenDialogs) {
                val rawId = h.id.trim()
                if (rawId.isEmpty()) continue
                val cid = resolveMigrationTarget(rawId, migMap)
                val prev = hiddenById[cid]
                if (prev == null || h.updatedAt > prev.updatedAt) {
                    hiddenById[cid] = h.copy(id = cid)
                }
            }
        }

        val mergedDialogs = mutableListOf<CloudDialogRecord>()
        val mergedHidden = mutableListOf<CloudHiddenRecord>()
        val allIds = (activeById.keys + hiddenById.keys).sorted()
        for (cid in allIds) {
            val hRec = hiddenById[cid]
            val aRec = activeById[cid]
            if (hRec != null && (aRec == null || hRec.updatedAt >= aRec.updatedAt)) {
                mergedHidden.add(hRec)
            } else if (aRec != null) {
                mergedDialogs.add(aRec)
            }
        }

        val filesByKey = linkedMapOf<Triple<String, String, Long>, CloudCompletedFileRecord>()
        for (src in sources) {
            for (f in src.completedFiles) {
                val fname = f.fileName.trim()
                val rawChat = f.targetChat.trim()
                if (fname.isEmpty() || rawChat.isEmpty()) continue
                val chat = resolveMigrationTarget(rawChat, migMap)
                val key = Triple(chat, fname.lowercase(), f.fileSize)
                val prev = filesByKey[key]
                if (prev == null) {
                    filesByKey[key] = f.copy(fileName = fname, targetChat = chat)
                } else {
                    val bestComp = when {
                        f.completedAt != null && (prev.completedAt == null || f.completedAt > prev.completedAt) -> f.completedAt
                        else -> prev.completedAt
                    }
                    filesByKey[key] = prev.copy(
                        originalFileSize = prev.originalFileSize ?: f.originalFileSize,
                        messageId = prev.messageId ?: f.messageId,
                        completedAt = bestComp
                    )
                }
            }
        }

        val splitByKey = linkedMapOf<Pair<String, String>, CompletedSplitSetRecord>()
        for (src in sources) {
            for (s in src.splitSets) {
                val rawChat = s.targetChat.trim()
                val hash = s.parentSha256.trim().lowercase()
                val sName = s.sourceName.trim()
                if (rawChat.isEmpty() || hash.isEmpty() || sName.isEmpty()) continue
                val chat = resolveMigrationTarget(rawChat, migMap)
                val key = chat to hash
                val prev = splitByKey[key]
                if (prev == null) {
                    splitByKey[key] = s.copy(targetChat = chat, parentSha256 = hash, sourceName = sName)
                } else {
                    splitByKey[key] = prev.copy(
                        sourceSize = maxOf(prev.sourceSize, s.sourceSize),
                        totalParts = maxOf(prev.totalParts, s.totalParts),
                        firstMessageId = prev.firstMessageId ?: s.firstMessageId,
                        completedAt = maxOf(prev.completedAt, s.completedAt)
                    )
                }
            }
        }

        val merged = CloudSyncSnapshot(
            dialogs = mergedDialogs.sortedWith(compareByDescending<CloudDialogRecord> { it.updatedAt }.thenBy { it.id }),
            hiddenDialogs = mergedHidden.sortedBy { it.id },
            migrations = migRecords.values.sortedBy { it.oldId },
            completedFiles = filesByKey.values.sortedWith(
                compareByDescending<CloudCompletedFileRecord> { it.completedAt ?: "" }
                    .thenByDescending { it.targetChat }
                    .thenBy { it.fileName.lowercase() }
            ),
            splitSets = splitByKey.values.sortedWith(
                compareByDescending<CompletedSplitSetRecord> { it.completedAt }
                    .thenBy { it.targetChat }
            )
        )
        val needsUpload = remoteMissing || (canonicalCloudSignature(merged) != canonicalCloudSignature(remote))
        return merged to needsUpload
    }

    private fun serializeCloudSnapshotGzip(snapshot: CloudSyncSnapshot): ByteArray {
        val root = JSONObject().apply {
            put("version", 1)
            put("updated_at", System.currentTimeMillis())
            put("dialogs", JSONArray().apply {
                snapshot.dialogs.forEach { d ->
                    put(JSONObject().apply {
                        put("id", d.id)
                        put("title", d.title)
                        if (d.username != null) put("username", d.username) else put("username", JSONObject.NULL)
                        put("type", d.type)
                        put("updated_at", d.updatedAt)
                    })
                }
            })
            put("hidden_dialogs", JSONArray().apply {
                snapshot.hiddenDialogs.forEach { h ->
                    put(JSONObject().apply {
                        put("id", h.id)
                        put("updated_at", h.updatedAt)
                    })
                }
            })
            put("migrations", JSONArray().apply {
                snapshot.migrations.forEach { m ->
                    put(JSONObject().apply {
                        put("old_id", m.oldId)
                        put("new_id", m.newId)
                        put("title", m.title)
                        put("updated_at", m.updatedAt)
                    })
                }
            })
            put("completed_files", JSONArray().apply {
                snapshot.completedFiles.forEach { f ->
                    put(JSONObject().apply {
                        put("file_name", f.fileName)
                        put("file_size", f.fileSize)
                        if (f.originalFileSize != null) put("original_file_size", f.originalFileSize) else put("original_file_size", JSONObject.NULL)
                        put("target_chat", f.targetChat)
                        if (f.messageId != null) put("message_id", f.messageId) else put("message_id", JSONObject.NULL)
                        if (f.completedAt != null) put("completed_at", f.completedAt) else put("completed_at", JSONObject.NULL)
                    })
                }
            })
            put("split_sets", JSONArray().apply {
                snapshot.splitSets.forEach { s ->
                    put(JSONObject().apply {
                        put("target_chat", s.targetChat)
                        put("parent_sha256", s.parentSha256)
                        put("source_name", s.sourceName)
                        put("source_size", s.sourceSize)
                        put("total_parts", s.totalParts)
                        if (s.firstMessageId != null) put("first_message_id", s.firstMessageId) else put("first_message_id", JSONObject.NULL)
                        put("completed_at", s.completedAt)
                    })
                }
            })
        }
        val baos = ByteArrayOutputStream()
        GZIPOutputStream(baos).use { gz ->
            gz.write(root.toString().toByteArray(Charsets.UTF_8))
        }
        return baos.toByteArray()
    }

    suspend fun syncWithTelegramCloud(
        botToken: String,
        channelId: String,
        dbHelper: AppDatabaseHelper
    ): Result<CloudSyncResult> = cloudSyncMutex.withLock {
        withContext(Dispatchers.IO) {
            val cleanToken = botToken.trim()
            val target = channelId.trim()
            if (cleanToken.isEmpty()) {
                return@withContext Result.failure(IOException("Connect your Bot Token first."))
            }
            if (target.isEmpty()) {
                return@withContext Result.failure(IOException("Enter your Private Sync Channel/Group ID first."))
            }
            try {
                fun fetchGetChat(cid: String): JSONObject {
                    val encoded = URLEncoder.encode(cid, "UTF-8")
                    val req = Request.Builder()
                        .url("${BASE_URL}$cleanToken/getChat?chat_id=$encoded")
                        .get()
                        .build()
                    cloudHttpClient.newCall(req).execute().use { resp ->
                        val body = resp.body?.string() ?: "{}"
                        return JSONObject(body)
                    }
                }

                var chatJson = fetchGetChat(target)
                if (!chatJson.optBoolean("ok", false)) {
                    val migId = chatJson.optJSONObject("parameters")?.optLong("migrate_to_chat_id", 0L) ?: 0L
                    if (migId != 0L) {
                        chatJson = fetchGetChat(migId.toString())
                    }
                }
                if (!chatJson.optBoolean("ok", false)) {
                    val desc = chatJson.optString("description", "Could not access Sync Channel '$target'")
                    return@withContext Result.failure(IOException("Cloud sync error: $desc"))
                }

                val chatObj = chatJson.optJSONObject("result") ?: JSONObject()
                val resolvedChatId = chatObj.opt("id")?.toString()?.takeIf { it.isNotBlank() } ?: target
                val channelTitle = chatObj.optString("title", "").ifBlank {
                    chatObj.optString("username", "").ifBlank { resolvedChatId }
                }

                var remoteSnapshot: CloudSyncSnapshot? = null
                val pinnedDoc = chatObj.optJSONObject("pinned_message")?.optJSONObject("document")
                val docName = pinnedDoc?.optString("file_name", "")?.trim().orEmpty()
                val docFileId = pinnedDoc?.optString("file_id", "")?.trim().orEmpty()
                if (docFileId.isNotEmpty() && (docName.startsWith("telegram_uploader_sync") || docName.endsWith(".json.gz"))) {
                    val gfReq = Request.Builder()
                        .url("${BASE_URL}$cleanToken/getFile?file_id=${URLEncoder.encode(docFileId, "UTF-8")}")
                        .get()
                        .build()
                    val filePath = cloudHttpClient.newCall(gfReq).execute().use { gfResp ->
                        val gfJson = JSONObject(gfResp.body?.string() ?: "{}")
                        if (!gfJson.optBoolean("ok", false)) {
                            throw IOException(gfJson.optString("description", "Failed to read pinned sync file metadata"))
                        }
                        gfJson.optJSONObject("result")?.optString("file_path", "")?.trim().orEmpty()
                    }
                    if (filePath.isEmpty()) {
                        throw IOException("Telegram did not return a file_path for pinned sync file")
                    }
                    val dlReq = Request.Builder()
                        .url("https://api.telegram.org/file/bot$cleanToken/$filePath")
                        .get()
                        .build()
                    val dlBytes = cloudHttpClient.newCall(dlReq).execute().use { dlResp ->
                        if (!dlResp.isSuccessful) {
                            throw IOException("Failed to download pinned sync file: HTTP ${dlResp.code}")
                        }
                        dlResp.body?.bytes() ?: throw IOException("Empty pinned sync file")
                    }
                    val rawJson = GZIPInputStream(ByteArrayInputStream(dlBytes)).use { gz ->
                        gz.readBytes().toString(Charsets.UTF_8)
                    }
                    remoteSnapshot = parseCloudSnapshotFromJson(JSONObject(rawJson))
                }

                val localSnapshot = dbHelper.getCloudSyncSnapshot()
                val (merged, needsUpload) = mergeCloudSnapshots(localSnapshot, remoteSnapshot)
                dbHelper.applyCloudSyncSnapshot(merged)

                var uploaded = false
                if (needsUpload) {
                    val gzBytes = serializeCloudSnapshotGzip(merged)
                    val sendBody = MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart("chat_id", resolvedChatId)
                        .addFormDataPart("disable_notification", "true")
                        .addFormDataPart("caption", "Telegram Uploader Cloud Sync Index (auto-managed)")
                        .addFormDataPart(
                            "document",
                            "telegram_uploader_sync.json.gz",
                            gzBytes.toRequestBody("application/gzip".toMediaType())
                        )
                        .build()
                    val sendReq = Request.Builder()
                        .url("${BASE_URL}$cleanToken/sendDocument")
                        .post(sendBody)
                        .build()
                    val sentMsgId = cloudHttpClient.newCall(sendReq).execute().use { sendResp ->
                        val sJson = JSONObject(sendResp.body?.string() ?: "{}")
                        if (!sJson.optBoolean("ok", false)) {
                            throw IOException(sJson.optString("description", "Failed to post sync index: HTTP ${sendResp.code}"))
                        }
                        sJson.optJSONObject("result")?.optLong("message_id", 0L) ?: 0L
                    }
                    if (sentMsgId <= 0L) {
                        throw IOException("Telegram did not return message_id for posted sync file")
                    }
                    val pinPayload = JSONObject()
                        .put("chat_id", resolvedChatId)
                        .put("message_id", sentMsgId)
                        .put("disable_notification", true)
                        .toString()
                    val pinReq = Request.Builder()
                        .url("${BASE_URL}$cleanToken/pinChatMessage")
                        .post(pinPayload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                        .build()
                    cloudHttpClient.newCall(pinReq).execute().use { pinResp ->
                        val pJson = JSONObject(pinResp.body?.string() ?: "{}")
                        if (!pJson.optBoolean("ok", false)) {
                            throw IOException(
                                "Uploaded sync index, but pinning failed (grant Bot Pin Messages admin permission): " +
                                    pJson.optString("description", "HTTP ${pinResp.code}")
                            )
                        }
                    }
                    uploaded = true
                }

                val actionText = if (uploaded) "Cloud synced & pinned" else "Cloud already up to date"
                Result.success(
                    CloudSyncResult(
                        channelId = resolvedChatId,
                        channelTitle = channelTitle,
                        uploaded = uploaded,
                        dialogsCount = merged.dialogs.size,
                        hiddenCount = merged.hiddenDialogs.size,
                        migrationsCount = merged.migrations.size,
                        completedFilesCount = merged.completedFiles.size,
                        message = "$actionText: ${merged.dialogs.size} group(s), ${merged.completedFiles.size} file record(s)"
                    )
                )
            } catch (e: Exception) {
                Log.e(TAG, "syncWithTelegramCloud failed for $target", e)
                Result.failure(formatError(e))
            }
        }
    }
}
