package com.telegram.uploader.network

import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.Log
import com.telegram.uploader.data.db.AppDatabaseHelper
import com.telegram.uploader.data.model.TelegramDialog
import com.telegram.uploader.data.model.UploadTask
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Full-flavor native TDLib (arm64-v8a) MTProto engine.
 * Supports up to 2 GB (1.9 GB safe cap) uploads directly from phone with Bot Token OR Phone OTP + 2FA login.
 * Local TDLib database key, api_hash, and bot_token are encrypted via Android Keystore (AES-256-GCM).
 */
object MtprotoEngineImpl : MtprotoEngine {
    private const val TAG = "MtprotoTdlib"
    override val isBundled: Boolean = true

    @Volatile
    private var client: Client? = null

    private val authStateRef = AtomicReference<String>("wait_credentials")
    private val lastErrorRef = AtomicReference<String?>(null)
    private val fileProgressListeners = ConcurrentHashMap<String, (Long, Long) -> Unit>()
    private val fileIdProgressListeners = ConcurrentHashMap<Int, (Long, Long) -> Unit>()
    private val pendingSends = ConcurrentHashMap<Long, CompletableDeferred<Result<Long>>>()

    private fun safeCanonicalPath(path: String): String {
        return try { File(path).canonicalPath } catch (_: Exception) { path }
    }

    private fun extractMessageFileId(content: TdApi.MessageContent?): Int? {
        return when (content) {
            is TdApi.MessageDocument -> content.document?.document?.id
            is TdApi.MessageVideo -> content.video?.video?.id
            is TdApi.MessageAudio -> content.audio?.audio?.id
            is TdApi.MessagePhoto -> content.photo?.sizes?.lastOrNull()?.photo?.id
            else -> null
        }?.takeIf { it > 0 }
    }

    @Synchronized
    private fun getOrCreateDbKey(db: AppDatabaseHelper): ByteArray {
        val existingHex = db.getSetting("tdlib_db_key", "").trim()
        if (existingHex.length == 64) {
            return existingHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        }
        val key = ByteArray(32)
        SecureRandom().nextBytes(key)
        val hex = key.joinToString("") { "%02x".format(it) }
        db.saveSetting("tdlib_db_key", hex)
        return key
    }

    private fun handleUpdate(obj: TdApi.Object) {
        when (obj) {
            is TdApi.UpdateAuthorizationState -> {
                val state = obj.authorizationState
                when (state) {
                    is TdApi.AuthorizationStateWaitTdlibParameters -> authStateRef.set("wait_params")
                    is TdApi.AuthorizationStateWaitPhoneNumber -> authStateRef.set("wait_phone_or_bot")
                    is TdApi.AuthorizationStateWaitCode -> authStateRef.set("wait_code")
                    is TdApi.AuthorizationStateWaitPassword -> authStateRef.set("wait_password")
                    is TdApi.AuthorizationStateReady -> {
                        authStateRef.set("ready")
                        lastErrorRef.set(null)
                    }
                    is TdApi.AuthorizationStateClosing, is TdApi.AuthorizationStateClosed -> {
                        authStateRef.set("closed")
                        client = null
                    }
                    else -> Unit
                }
            }
            is TdApi.UpdateFile -> {
                val localPath = obj.file.local?.path.orEmpty()
                val canonPath = if (localPath.isNotEmpty()) safeCanonicalPath(localPath) else ""
                val uploaded = obj.file.remote?.uploadedSize?.coerceAtLeast(0L) ?: 0L
                val expected = maxOf(obj.file.expectedSize, obj.file.size, uploaded)
                val listener = fileIdProgressListeners[obj.file.id]
                    ?: (if (canonPath.isNotEmpty()) fileProgressListeners[canonPath] else null)
                    ?: (if (localPath.isNotEmpty()) fileProgressListeners[localPath] else null)
                listener?.invoke(uploaded, expected)
            }
            is TdApi.UpdateMessageSendSucceeded -> {
                val key = obj.oldMessageId
                val rawId = obj.message.id
                // TDLib encodes server message IDs as (serverMsgId << 20); normalize for Telegram-matching #msg IDs.
                val displayMsgId = if (rawId >= (1L shl 20) && (rawId and ((1L shl 20) - 1L)) == 0L) (rawId shr 20) else rawId
                pendingSends.remove(key)?.complete(Result.success(displayMsgId))
            }
            is TdApi.UpdateMessageSendFailed -> {
                val key = obj.oldMessageId
                val msg = obj.error?.message ?: "TDLib send failed"
                pendingSends.remove(key)?.complete(Result.failure(IOException(msg)))
            }
            else -> Unit
        }
    }

    @Synchronized
    private fun ensureClient(context: Context): Result<Client> {
        val existing = client
        if (existing != null) return Result.success(existing)

        val db = AppDatabaseHelper.getInstance(context)
        val apiId = db.getSetting("mtproto_api_id", "").trim().toIntOrNull() ?: 0
        val apiHash = db.getSetting("mtproto_api_hash", "").trim()
        if (apiId <= 0 || apiHash.isEmpty()) {
            authStateRef.set("wait_credentials")
            return Result.failure(IOException("Enter your api_id and api_hash from my.telegram.org in Settings → Native MTProto Setup."))
        }

        return try {
            val c = Client.create({ obj -> handleUpdate(obj) }, null, null)
            client = c
            val tdDir = File(context.filesDir, "tdlib").apply { mkdirs() }
            val params = TdApi.SetTdlibParameters().apply {
                useTestDc = false
                databaseDirectory = File(tdDir, "db").apply { mkdirs() }.absolutePath
                filesDirectory = File(tdDir, "files").apply { mkdirs() }.absolutePath
                databaseEncryptionKey = getOrCreateDbKey(db)
                useFileDatabase = true
                useChatInfoDatabase = true
                useMessageDatabase = true
                useSecretChats = false
                this.apiId = apiId
                this.apiHash = apiHash
                systemLanguageCode = "en"
                deviceModel = Build.MODEL ?: "Android"
                systemVersion = Build.VERSION.RELEASE ?: "17"
                applicationVersion = "1.14.0"
            }
            c.send(params) { res ->
                if (res is TdApi.Error) {
                    lastErrorRef.set(res.message)
                    Log.w(TAG, "SetTdlibParameters error: ${res.message}")
                }
            }
            Result.success(c)
        } catch (t: Throwable) {
            Log.e(TAG, "TDLib init failed", t)
            lastErrorRef.set(t.message ?: t.javaClass.simpleName)
            Result.failure(IOException("TDLib failed to initialize: ${t.message ?: t.javaClass.simpleName}"))
        }
    }

    private suspend fun sendAwait(c: Client, req: TdApi.Function<*>, timeoutMs: Long = 30_000L): Result<TdApi.Object> {
        val deferred = CompletableDeferred<Result<TdApi.Object>>()
        c.send(req) { obj ->
            if (obj is TdApi.Error) {
                deferred.complete(Result.failure(IOException("${obj.code}: ${obj.message}")))
            } else {
                deferred.complete(Result.success(obj))
            }
        }
        return withTimeoutOrNull(timeoutMs) { deferred.await() }
            ?: Result.failure(IOException("TDLib request timed out after ${timeoutMs / 1000}s"))
    }

    override suspend fun getStatus(context: Context): MtprotoAuthStatus = withContext(Dispatchers.IO) {
        val db = AppDatabaseHelper.getInstance(context)
        val apiId = db.getSetting("mtproto_api_id", "").trim().toIntOrNull() ?: 0
        val apiHash = db.getSetting("mtproto_api_hash", "").trim()
        if (apiId <= 0 || apiHash.isEmpty()) {
            return@withContext MtprotoAuthStatus(true, "wait_credentials", error = "Missing api_id / api_hash")
        }
        val cRes = ensureClient(context)
        val c = cRes.getOrElse {
            return@withContext MtprotoAuthStatus(true, "error", error = it.message)
        }
        val state = authStateRef.get()
        if (state == "ready") {
            val meRes = sendAwait(c, TdApi.GetMe(), 10_000L)
            val user = meRes.getOrNull() as? TdApi.User
            if (user != null) {
                val name = listOf(user.firstName, user.lastName).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "Telegram User" }
                val uname = user.usernames?.activeUsernames?.firstOrNull().orEmpty()
                val isBot = user.type is TdApi.UserTypeBot
                return@withContext MtprotoAuthStatus(true, "ready", name, uname, isBot)
            }
        }
        MtprotoAuthStatus(true, state, error = lastErrorRef.get())
    }

    override suspend fun loginBot(context: Context, apiId: Int, apiHash: String, botToken: String): Result<MtprotoAuthStatus> =
        withContext(Dispatchers.IO) {
            val db = AppDatabaseHelper.getInstance(context)
            db.saveSetting("mtproto_api_id", apiId.toString())
            db.saveSetting("mtproto_api_hash", apiHash.trim())
            db.saveSetting("bot_token", botToken.trim())
            val c = ensureClient(context).getOrElse { return@withContext Result.failure(it) }
            waitForAuthPrompt(6000L)
            val res = sendAwait(c, TdApi.CheckAuthenticationBotToken(botToken.trim()), 25_000L)
            res.getOrElse { return@withContext Result.failure(it) }
            waitForState("ready", 8000L)
            Result.success(getStatus(context))
        }

    override suspend fun sendPhoneCode(context: Context, apiId: Int, apiHash: String, phone: String): Result<MtprotoAuthStatus> =
        withContext(Dispatchers.IO) {
            val db = AppDatabaseHelper.getInstance(context)
            db.saveSetting("mtproto_api_id", apiId.toString())
            db.saveSetting("mtproto_api_hash", apiHash.trim())
            val c = ensureClient(context).getOrElse { return@withContext Result.failure(it) }
            waitForAuthPrompt(6000L)
            val res = sendAwait(c, TdApi.SetAuthenticationPhoneNumber(phone.trim(), null), 25_000L)
            res.getOrElse { return@withContext Result.failure(it) }
            waitForState("wait_code", 6000L)
            Result.success(getStatus(context))
        }

    override suspend fun verifyPhoneCode(context: Context, code: String): Result<MtprotoAuthStatus> =
        withContext(Dispatchers.IO) {
            val c = ensureClient(context).getOrElse { return@withContext Result.failure(it) }
            val res = sendAwait(c, TdApi.CheckAuthenticationCode(code.trim()), 25_000L)
            res.getOrElse { return@withContext Result.failure(it) }
            delay(800)
            Result.success(getStatus(context))
        }

    override suspend fun verifyPassword(context: Context, password: String): Result<MtprotoAuthStatus> =
        withContext(Dispatchers.IO) {
            val c = ensureClient(context).getOrElse { return@withContext Result.failure(it) }
            val res = sendAwait(c, TdApi.CheckAuthenticationPassword(password), 25_000L)
            res.getOrElse { return@withContext Result.failure(it) }
            waitForState("ready", 8000L)
            Result.success(getStatus(context))
        }

    private suspend fun waitForAuthPrompt(timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (authStateRef.get() in setOf("wait_phone_or_bot", "ready")) return
            delay(200)
        }
    }

    private suspend fun waitForState(target: String, timeoutMs: Long) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (authStateRef.get() == target) return
            delay(200)
        }
    }

    private suspend fun waitUntilAuthSettled(timeoutMs: Long = 8_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val st = authStateRef.get()
            if (st == "ready" || st == "wait_phone_or_bot" || st == "wait_code" || st == "wait_password") {
                return
            }
            if (!lastErrorRef.get().isNullOrBlank()) return
            delay(200)
        }
    }

    override suspend fun getChats(context: Context, limit: Int): Result<List<TelegramDialog>> = withContext(Dispatchers.IO) {
        val c = ensureClient(context).getOrElse { return@withContext Result.failure(it) }
        waitUntilAuthSettled(6_000L)
        val chatsObj = sendAwait(c, TdApi.GetChats(TdApi.ChatListMain(), limit.coerceIn(1, 200)), 20_000L)
            .getOrElse { return@withContext Result.failure(it) } as? TdApi.Chats
            ?: return@withContext Result.success(emptyList())
        val out = mutableListOf<TelegramDialog>()
        for (chatId in chatsObj.chatIds) {
            val chat = sendAwait(c, TdApi.GetChat(chatId), 5_000L).getOrNull() as? TdApi.Chat ?: continue
            val typeStr = when (chat.type) {
                is TdApi.ChatTypeSupergroup -> if ((chat.type as TdApi.ChatTypeSupergroup).isChannel) "channel" else "group"
                is TdApi.ChatTypeBasicGroup -> "group"
                else -> "user"
            }
            out.add(TelegramDialog(id = chat.id.toString(), title = chat.title.ifBlank { chat.id.toString() }, type = typeStr))
        }
        Result.success(out)
    }

    private suspend fun resolveChatId(c: Client, rawTarget: String): Result<Long> {
        val clean = rawTarget.trim()
        if (clean.equals("me", true) || clean.equals("self", true) || clean.equals("Saved Messages", true)) {
            val me = sendAwait(c, TdApi.GetMe(), 10_000L).getOrElse { return Result.failure(it) } as? TdApi.User
                ?: return Result.failure(IOException("Could not resolve Saved Messages"))
            val priv = sendAwait(c, TdApi.CreatePrivateChat(me.id, false), 10_000L).getOrElse { return Result.failure(it) } as? TdApi.Chat
                ?: return Result.failure(IOException("Could not open Saved Messages chat"))
            return Result.success(priv.id)
        }
        clean.toLongOrNull()?.let { numericId ->
            // 1. Check TDLib's local DB cache first.
            val cached = sendAwait(c, TdApi.GetChat(numericId), 8_000L).getOrNull() as? TdApi.Chat
            if (cached != null) return Result.success(cached.id)

            // 2. Ask Telegram to load/create the known chat inside TDLib's DB.
            val loadRes: Result<TdApi.Object> = when {
                numericId < -1_000_000_000_000L -> {
                    val supergroupId = -numericId - 1_000_000_000_000L
                    sendAwait(c, TdApi.CreateSupergroupChat(supergroupId, false), 15_000L)
                }
                numericId < 0L -> {
                    sendAwait(c, TdApi.CreateBasicGroupChat(-numericId, false), 15_000L)
                }
                else -> {
                    sendAwait(c, TdApi.CreatePrivateChat(numericId, false), 15_000L)
                }
            }
            val loaded = loadRes.getOrNull() as? TdApi.Chat
            if (loaded != null) return Result.success(loaded.id)

            val err = loadRes.exceptionOrNull()?.message ?: "Chat not found"
            return Result.failure(
                IOException(
                    "TDLib cannot access chat $numericId yet ($err). If signed in as a Bot, send one message (e.g. 'hi') in that group while this app is open so TDLib caches it, confirm the bot is still Admin, or switch to Mac Relay / Public Bot API."
                )
            )
        }
        val username = clean.removePrefix("@")
        val pub = sendAwait(c, TdApi.SearchPublicChat(username), 15_000L).getOrElse { return Result.failure(it) } as? TdApi.Chat
            ?: return Result.failure(IOException("Could not resolve chat '$clean' via TDLib"))
        return Result.success(pub.id)
    }

    private fun ensureLocalFile(context: Context, task: UploadTask): Pair<File, Boolean> {
        val uri = Uri.parse(task.uriString)
        if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
            val existing = File(uri.path!!)
            if (existing.exists()) return existing to false
        }
        val stageDir = File(context.cacheDir, "tdlib_stage").apply { mkdirs() }
        val safeName = task.fileName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "upload.bin" }
        val dest = File(stageDir, "${System.currentTimeMillis()}_$safeName")
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(dest).use { out ->
                input.copyTo(out, bufferSize = 4 * 1024 * 1024)
            }
        } ?: throw IOException("Cannot open file stream for ${task.fileName}")
        return dest to true
    }

    override suspend fun uploadFile(
        context: Context,
        task: UploadTask,
        onProgress: (Long, Long) -> Unit,
        isAborted: () -> Boolean
    ): Result<Long> = withContext(Dispatchers.IO) {
        val c = ensureClient(context).getOrElse { return@withContext Result.failure(it) }
        waitUntilAuthSettled(8_000L)
        if (authStateRef.get() != "ready") {
            return@withContext Result.failure(IOException("Native MTProto (TDLib) is not signed in yet. Open Settings → Native MTProto Setup."))
        }
        val chatId = resolveChatId(c, task.targetChat).getOrElse { return@withContext Result.failure(it) }
        val (localFile, createdTemp) = try {
            ensureLocalFile(context, task)
        } catch (e: Exception) {
            return@withContext Result.failure(IOException(e.message ?: "Failed to stage local file for TDLib"))
        }
        val path = localFile.absolutePath
        val canonPath = safeCanonicalPath(path)
        val totalLen = localFile.length()
        val listener: (Long, Long) -> Unit = { up, tot ->
            if (!isAborted()) onProgress(up, tot.coerceAtLeast(totalLen))
        }
        fileProgressListeners[path] = listener
        fileProgressListeners[canonPath] = listener
        var trackedFileId: Int? = null

        try {
            val inputFile = TdApi.InputFileLocal(path)
            val includeFilename = AppDatabaseHelper.getInstance(context).getSetting("include_filename_in_caption", "true") == "true"
            val rawCap = task.caption.trim()
            val captionStr = if (includeFilename && task.fileName.isNotBlank()) {
                when {
                    rawCap.isEmpty() -> task.fileName
                    !rawCap.contains(task.fileName) -> "$rawCap\n📎 ${task.fileName}"
                    else -> rawCap
                }
            } else rawCap
            val caption = TdApi.FormattedText(captionStr.take(1024), emptyArray())
            val isDoc = task.forceDocument || task.mediaType == "document"

            val content: TdApi.InputMessageContent = when {
                isDoc -> TdApi.InputMessageDocument(TdApi.InputDocument(inputFile, null, true), caption)
                task.mediaType == "video" -> TdApi.InputMessageVideo(
                    TdApi.InputVideo(inputFile, null, null, 0, intArrayOf(), 0, 0, 0, true),
                    caption,
                    false,
                    null,
                    false
                )
                task.mediaType == "audio" -> TdApi.InputMessageAudio(
                    TdApi.InputAudio(inputFile, null, 0, task.fileName.substringBeforeLast('.'), ""),
                    caption
                )
                task.mediaType == "photo" && localFile.length() <= 10L * 1024L * 1024L ->
                    TdApi.InputMessagePhoto(
                        TdApi.InputPhoto(inputFile, null, null, intArrayOf(), 0, 0),
                        caption,
                        false,
                        null,
                        false
                    )
                else -> TdApi.InputMessageDocument(TdApi.InputDocument(inputFile, null, true), caption)
            }

            val sendReq = TdApi.SendMessage(chatId, null, null, null, null, content)
            val queuedObj = sendAwait(c, sendReq, 30_000L).getOrElse { return@withContext Result.failure(it) }
            val tempMsg = queuedObj as? TdApi.Message
                ?: return@withContext Result.failure(IOException("TDLib did not return queued message object"))

            trackedFileId = extractMessageFileId(tempMsg.content)
            trackedFileId?.let { fileIdProgressListeners[it] = listener }

            val completionDeferred = CompletableDeferred<Result<Long>>()
            pendingSends[tempMsg.id] = completionDeferred

            while (!completionDeferred.isCompleted) {
                if (isAborted()) {
                    pendingSends.remove(tempMsg.id)
                    c.send(TdApi.DeleteMessages(chatId, longArrayOf(tempMsg.id), true)) {}
                    return@withContext Result.failure(IOException("Upload paused by user"))
                }
                delay(250)
            }
            val finalRes = completionDeferred.await()
            if (finalRes.isSuccess && !isAborted()) {
                onProgress(totalLen, totalLen)
            }
            finalRes
        } catch (e: Exception) {
            Result.failure(IOException(e.message ?: "TDLib upload error"))
        } finally {
            trackedFileId?.let { fileIdProgressListeners.remove(it) }
            fileProgressListeners.remove(path)
            fileProgressListeners.remove(canonPath)
            if (createdTemp && localFile.exists()) {
                localFile.delete()
            }
        }
    }

    override suspend fun deleteMessage(context: Context, chatId: String, messageId: Long): Result<Boolean> =
        withContext(Dispatchers.IO) {
            val c = ensureClient(context).getOrElse { return@withContext Result.failure(it) }
            val cid = resolveChatId(c, chatId).getOrElse { return@withContext Result.failure(it) }
            val tdlibMsgId = if (messageId in 1L until (1L shl 20)) (messageId shl 20) else messageId
            sendAwait(c, TdApi.DeleteMessages(cid, longArrayOf(tdlibMsgId), true), 15_000L)
                .map { true }
        }

    override suspend fun checkMessageExists(context: Context, chatId: String, messageId: Long): Result<Boolean?> =
        withContext(Dispatchers.IO) {
            if (messageId <= 0L) return@withContext Result.success(null)
            val c = ensureClient(context).getOrElse { return@withContext Result.success(null) }
            waitUntilAuthSettled(4_000L)
            if (authStateRef.get() != "ready") return@withContext Result.success(null)
            val cid = resolveChatId(c, chatId).getOrElse { return@withContext Result.success(null) }
            val tdlibMsgId = if (messageId in 1L until (1L shl 20)) (messageId shl 20) else messageId
            val res = sendAwait(c, TdApi.GetMessage(cid, tdlibMsgId), 10_000L)
            if (res.isSuccess) {
                Result.success(res.getOrNull() is TdApi.Message)
            } else {
                val msg = res.exceptionOrNull()?.message.orEmpty().lowercase()
                val confirmedGone = msg.startsWith("404:") ||
                    msg.contains("message not found") ||
                    msg.contains("message_id_invalid") ||
                    msg.contains("not found") && !msg.contains("chat not found") && !msg.contains("supergroup not found")
                Result.success(if (confirmedGone) false else null)
            }
        }

    override suspend fun logout(context: Context): Result<Unit> = withContext(Dispatchers.IO) {
        val c = client
        if (c != null) {
            sendAwait(c, TdApi.LogOut(), 15_000L)
        }
        client = null
        authStateRef.set("wait_phone_or_bot")
        try {
            File(context.filesDir, "tdlib").deleteRecursively()
        } catch (_: Exception) {}
        Result.success(Unit)
    }
}
