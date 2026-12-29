package com.telegram.uploader.network

import android.content.Context
import com.telegram.uploader.data.model.TelegramDialog
import com.telegram.uploader.data.model.UploadTask

data class MtprotoAuthStatus(
    val isAvailable: Boolean,
    val authState: String, // "ready", "wait_credentials", "wait_phone_or_bot", "wait_code", "wait_password", "unavailable", "error"
    val displayName: String = "",
    val username: String = "",
    val isBot: Boolean = false,
    val error: String? = null
)

interface MtprotoEngine {
    val isBundled: Boolean
    suspend fun getStatus(context: Context): MtprotoAuthStatus
    suspend fun loginBot(context: Context, apiId: Int, apiHash: String, botToken: String): Result<MtprotoAuthStatus>
    suspend fun sendPhoneCode(context: Context, apiId: Int, apiHash: String, phone: String): Result<MtprotoAuthStatus>
    suspend fun verifyPhoneCode(context: Context, code: String): Result<MtprotoAuthStatus>
    suspend fun verifyPassword(context: Context, password: String): Result<MtprotoAuthStatus>
    suspend fun getChats(context: Context, limit: Int = 100): Result<List<TelegramDialog>>
    suspend fun uploadFile(
        context: Context,
        task: UploadTask,
        onProgress: (uploadedBytes: Long, totalBytes: Long) -> Unit,
        isAborted: () -> Boolean
    ): Result<Long>
    suspend fun deleteMessage(context: Context, chatId: String, messageId: Long): Result<Boolean>
    /**
     * Checks whether a message still exists on Telegram via TDLib.
     * Returns true if present, false ONLY when confirmed deleted/not found (404),
     * or null when unknown (offline, not signed in, chat inaccessible, or Lite stub).
     */
    suspend fun checkMessageExists(context: Context, chatId: String, messageId: Long): Result<Boolean?>
    suspend fun logout(context: Context): Result<Unit>
}

object MtprotoProvider {
    fun get(): MtprotoEngine = MtprotoEngineImpl
}
