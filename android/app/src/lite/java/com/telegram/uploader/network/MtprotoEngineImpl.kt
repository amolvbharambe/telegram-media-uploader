package com.telegram.uploader.network

import android.content.Context
import com.telegram.uploader.data.model.TelegramDialog
import com.telegram.uploader.data.model.UploadTask
import java.io.IOException

/**
 * Lite-flavor stub: keeps APK pure Kotlin/Java with zero native .so libraries.
 */
object MtprotoEngineImpl : MtprotoEngine {
    override val isBundled: Boolean = false

    private val unavailableError: IOException
        get() = IOException("Native MTProto (TDLib) is not included in the Lite APK. Install the Full (arm64-v8a) APK to use it.")

    override suspend fun getStatus(context: Context): MtprotoAuthStatus =
        MtprotoAuthStatus(isAvailable = false, authState = "unavailable", error = unavailableError.message)

    override suspend fun loginBot(context: Context, apiId: Int, apiHash: String, botToken: String): Result<MtprotoAuthStatus> =
        Result.failure(unavailableError)

    override suspend fun sendPhoneCode(context: Context, apiId: Int, apiHash: String, phone: String): Result<MtprotoAuthStatus> =
        Result.failure(unavailableError)

    override suspend fun verifyPhoneCode(context: Context, code: String): Result<MtprotoAuthStatus> =
        Result.failure(unavailableError)

    override suspend fun verifyPassword(context: Context, password: String): Result<MtprotoAuthStatus> =
        Result.failure(unavailableError)

    override suspend fun getChats(context: Context, limit: Int): Result<List<TelegramDialog>> =
        Result.failure(unavailableError)

    override suspend fun uploadFile(
        context: Context,
        task: UploadTask,
        onProgress: (Long, Long) -> Unit,
        isAborted: () -> Boolean
    ): Result<Long> = Result.failure(unavailableError)

    override suspend fun deleteMessage(context: Context, chatId: String, messageId: Long): Result<Boolean> =
        Result.failure(unavailableError)

    override suspend fun checkMessageExists(context: Context, chatId: String, messageId: Long): Result<Boolean?> =
        Result.success(null)

    override suspend fun logout(context: Context): Result<Unit> = Result.success(Unit)
}
