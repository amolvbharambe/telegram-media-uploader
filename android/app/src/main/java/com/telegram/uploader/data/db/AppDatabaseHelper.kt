package com.telegram.uploader.data.db

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.telegram.uploader.data.model.TelegramDialog
import com.telegram.uploader.data.model.UploadTask

data class KnownFileSignature(
    val fileName: String,
    val fileSize: Long,
    val originalFileSize: Long? = null,
    val targetChat: String,
    val telegramMessageId: Long? = null
)

data class CloudDialogRecord(
    val id: String,
    val title: String,
    val type: String = "group",
    val updatedAt: Long,
    val username: String? = null
)

data class CloudHiddenRecord(
    val id: String,
    val updatedAt: Long
)

data class CloudMigrationRecord(
    val oldId: String,
    val newId: String,
    val title: String,
    val updatedAt: Long
)

data class CloudCompletedFileRecord(
    val fileName: String,
    val fileSize: Long,
    val originalFileSize: Long? = null,
    val targetChat: String,
    val messageId: Long? = null,
    val completedAt: String? = null
)

data class CloudSyncSnapshot(
    val dialogs: List<CloudDialogRecord>,
    val hiddenDialogs: List<CloudHiddenRecord>,
    val migrations: List<CloudMigrationRecord>,
    val completedFiles: List<CloudCompletedFileRecord>
)

class AppDatabaseHelper private constructor(context: Context) :
    SQLiteOpenHelper(context, DATABASE_NAME, null, DATABASE_VERSION) {

    companion object {
        private const val DATABASE_NAME = "telegram_uploader.db"
        private const val DATABASE_VERSION = 7

        const val TABLE_TASKS = "upload_tasks"
        const val TABLE_SETTINGS = "settings"
        const val TABLE_KNOWN_DIALOGS = "known_dialogs"
        const val TABLE_SYNCED_FILES = "synced_files"
        private val SENSITIVE_SETTING_KEYS = setOf("bot_token")

        @Volatile
        private var instance: AppDatabaseHelper? = null

        fun getInstance(context: Context): AppDatabaseHelper {
            return instance ?: synchronized(this) {
                instance ?: AppDatabaseHelper(context.applicationContext).also { instance = it }
            }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_TASKS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                uri_string TEXT NOT NULL,
                file_name TEXT NOT NULL,
                file_size INTEGER NOT NULL,
                mime_type TEXT NOT NULL,
                media_type TEXT NOT NULL,
                force_document INTEGER NOT NULL DEFAULT 0,
                target_chat TEXT NOT NULL,
                chat_title TEXT DEFAULT '',
                caption TEXT DEFAULT '',
                status TEXT NOT NULL DEFAULT 'pending',
                bytes_uploaded INTEGER NOT NULL DEFAULT 0,
                error_message TEXT,
                retry_count INTEGER NOT NULL DEFAULT 0,
                max_retries INTEGER NOT NULL DEFAULT 10,
                telegram_message_id INTEGER,
                created_at INTEGER NOT NULL,
                completed_at INTEGER,
                session_id TEXT DEFAULT '',
                sequence_order INTEGER NOT NULL DEFAULT 0,
                skip_order_hold INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE $TABLE_SETTINGS (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_KNOWN_DIALOGS (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                type TEXT NOT NULL DEFAULT 'group',
                updated_at INTEGER NOT NULL,
                hidden INTEGER NOT NULL DEFAULT 0,
                migrated_to TEXT DEFAULT ''
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_SYNCED_FILES (
                target_chat TEXT NOT NULL,
                file_name TEXT NOT NULL,
                file_size INTEGER NOT NULL,
                original_file_size INTEGER,
                telegram_message_id INTEGER,
                synced_at INTEGER NOT NULL,
                PRIMARY KEY (target_chat, file_name, file_size)
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $TABLE_KNOWN_DIALOGS (
                    id TEXT PRIMARY KEY,
                    title TEXT NOT NULL,
                    type TEXT NOT NULL DEFAULT 'group',
                    updated_at INTEGER NOT NULL,
                    hidden INTEGER NOT NULL DEFAULT 0,
                    migrated_to TEXT DEFAULT ''
                )
                """.trimIndent()
            )
        }
        if (oldVersion < 3) {
            try {
                db.execSQL("ALTER TABLE $TABLE_KNOWN_DIALOGS ADD COLUMN hidden INTEGER NOT NULL DEFAULT 0")
            } catch (_: Exception) {}
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $TABLE_SYNCED_FILES (
                    target_chat TEXT NOT NULL,
                    file_name TEXT NOT NULL,
                    file_size INTEGER NOT NULL,
                    original_file_size INTEGER,
                    telegram_message_id INTEGER,
                    synced_at INTEGER NOT NULL,
                    PRIMARY KEY (target_chat, file_name, file_size)
                )
                """.trimIndent()
            )
        }
        if (oldVersion < 4) {
            try {
                db.execSQL("ALTER TABLE $TABLE_KNOWN_DIALOGS ADD COLUMN migrated_to TEXT DEFAULT ''")
            } catch (_: Exception) {}
        }
        if (oldVersion < 5) {
            try {
                db.execSQL(
                    """
                    UPDATE $TABLE_TASKS
                    SET status = 'pending', retry_count = 0, error_message = NULL
                    WHERE error_message LIKE '%PHOTO_INVALID_DIMENSIONS%'
                       OR error_message LIKE '%IMAGE_PROCESS_FAILED%'
                    """.trimIndent()
                )
            } catch (_: Exception) {}
        }
        if (oldVersion < 6) {
            try {
                db.execSQL(
                    """
                    UPDATE $TABLE_TASKS
                    SET status = 'pending', retry_count = 0, error_message = NULL
                    WHERE status = 'failed'
                      AND (
                          error_message LIKE '%Unable to resolve host%'
                          OR error_message LIKE '%UnknownHostException%'
                          OR error_message LIKE '%timeout%'
                      )
                    """.trimIndent()
                )
            } catch (_: Exception) {}
        }
        if (oldVersion < 7) {
            try { db.execSQL("ALTER TABLE $TABLE_TASKS ADD COLUMN session_id TEXT DEFAULT ''") } catch (_: Exception) {}
            try { db.execSQL("ALTER TABLE $TABLE_TASKS ADD COLUMN sequence_order INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { db.execSQL("ALTER TABLE $TABLE_TASKS ADD COLUMN skip_order_hold INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
        }
    }

    // Task Operations
    fun insertTask(task: UploadTask): Long {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("uri_string", task.uriString)
            put("file_name", task.fileName)
            put("file_size", task.fileSize)
            put("mime_type", task.mimeType)
            put("media_type", task.mediaType)
            put("force_document", if (task.forceDocument) 1 else 0)
            put("target_chat", task.targetChat)
            put("chat_title", task.chatTitle)
            put("caption", task.caption)
            put("status", task.status)
            put("bytes_uploaded", task.bytesUploaded)
            put("error_message", task.errorMessage)
            put("retry_count", task.retryCount)
            put("max_retries", task.maxRetries)
            put("created_at", task.createdAt)
            put("session_id", task.sessionId)
            put("sequence_order", task.sequenceOrder)
            put("skip_order_hold", if (task.skipOrderHold) 1 else 0)
        }
        return db.insert(TABLE_TASKS, null, values)
    }

    fun getTask(id: Long): UploadTask? {
        val db = readableDatabase
        val cursor = db.query(
            TABLE_TASKS,
            null,
            "id = ?",
            arrayOf(id.toString()),
            null,
            null,
            null
        )
        return cursor.use {
            if (it.moveToFirst()) cursorToTask(it) else null
        }
    }

    fun getAllTasks(): List<UploadTask> {
        val db = readableDatabase
        val list = mutableListOf<UploadTask>()
        val cursor = db.query(TABLE_TASKS, null, null, null, null, null, "id DESC")
        cursor.use {
            while (it.moveToNext()) {
                list.add(cursorToTask(it))
            }
        }
        return list
    }

    fun getActiveAndPendingTasks(): List<UploadTask> {
        val db = readableDatabase
        val list = mutableListOf<UploadTask>()
        val cursor = db.query(
            TABLE_TASKS,
            null,
            "status IN ('pending', 'uploading', 'retrying')",
            null,
            null,
            null,
            "id ASC"
        )
        cursor.use {
            while (it.moveToNext()) {
                list.add(cursorToTask(it))
            }
        }
        return list
    }

    fun getNextPendingTask(excludeIds: Set<Long> = emptySet()): UploadTask? {
        val db = readableDatabase
        val cursor = db.query(
            TABLE_TASKS,
            null,
            "status IN ('pending', 'retrying')",
            null,
            null,
            null,
            "CASE WHEN sequence_order > 0 THEN sequence_order ELSE id END ASC, id ASC"
        )
        return cursor.use {
            while (it.moveToNext()) {
                val task = cursorToTask(it)
                if (task.id !in excludeIds) {
                    return@use task
                }
            }
            null
        }
    }

    fun cancelQueuedTasks(): Int {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("status", "cancelled")
            put("error_message", "Cancelled by user")
        }
        return db.update(TABLE_TASKS, values, "status IN ('pending', 'retrying')", null)
    }

    fun setSkipOrderHold(id: Long, skip: Boolean) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("skip_order_hold", if (skip) 1 else 0)
        }
        db.update(TABLE_TASKS, values, "id = ?", arrayOf(id.toString()))
    }

    fun getTasksBySession(sessionId: String): List<UploadTask> {
        val db = readableDatabase
        val list = mutableListOf<UploadTask>()
        val cursor = db.query(
            TABLE_TASKS,
            null,
            "session_id = ?",
            arrayOf(sessionId),
            null,
            null,
            "sequence_order ASC, id ASC"
        )
        cursor.use {
            while (it.moveToNext()) list.add(cursorToTask(it))
        }
        return list
    }

    fun getLatestSessionId(): String {
        val db = readableDatabase
        db.rawQuery(
            "SELECT session_id FROM $TABLE_TASKS WHERE session_id IS NOT NULL AND session_id != '' ORDER BY id DESC LIMIT 1",
            null
        ).use { c ->
            if (c.moveToFirst()) return c.getString(0) ?: ""
        }
        return ""
    }

    fun updateTaskProgress(id: Long, bytesUploaded: Long) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("bytes_uploaded", bytesUploaded)
            put("status", "uploading")
        }
        db.update(TABLE_TASKS, values, "id = ? AND status != 'paused'", arrayOf(id.toString()))
    }

    fun updateTaskStatus(
        id: Long,
        status: String,
        errorMessage: String? = null,
        messageId: Long? = null
    ) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("status", status)
            if (errorMessage != null) put("error_message", errorMessage)
            if (messageId != null) put("telegram_message_id", messageId)
            if (status == "completed") put("completed_at", System.currentTimeMillis())
        }
        db.update(TABLE_TASKS, values, "id = ?", arrayOf(id.toString()))
    }

    fun pauseTask(id: Long) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("status", "paused")
            put("bytes_uploaded", 0L)
            put("retry_count", 0)
            putNull("error_message")
        }
        db.update(TABLE_TASKS, values, "id = ? AND status != 'completed'", arrayOf(id.toString()))
    }

    fun resumeTask(id: Long) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("status", "pending")
            put("retry_count", 0)
            putNull("error_message")
        }
        db.update(TABLE_TASKS, values, "id = ? AND status = 'paused'", arrayOf(id.toString()))
    }

    fun pauseAllActiveTasks(): Int {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("status", "paused")
            put("bytes_uploaded", 0L)
            put("retry_count", 0)
            putNull("error_message")
        }
        return db.update(TABLE_TASKS, values, "status IN ('pending', 'uploading', 'retrying')", null)
    }

    fun resumeAllPausedTasks(): Int {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("status", "pending")
            put("retry_count", 0)
            putNull("error_message")
        }
        return db.update(TABLE_TASKS, values, "status = 'paused'", null)
    }

    fun getPausedTasksCount(): Int {
        val db = readableDatabase
        db.rawQuery("SELECT COUNT(*) FROM $TABLE_TASKS WHERE status = 'paused'", null).use {
            return if (it.moveToFirst()) it.getInt(0) else 0
        }
    }

    fun getCompletedTasksCount(): Int {
        val db = readableDatabase
        db.rawQuery("SELECT COUNT(*) FROM $TABLE_TASKS WHERE status = 'completed'", null).use {
            return if (it.moveToFirst()) it.getInt(0) else 0
        }
    }

    fun getCompletedBytesTotal(): Long {
        val db = readableDatabase
        db.rawQuery("SELECT COALESCE(SUM(file_size), 0) FROM $TABLE_TASKS WHERE status = 'completed'", null).use {
            return if (it.moveToFirst()) it.getLong(0) else 0L
        }
    }

    fun retryAllFailedTasks(): Int {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("status", "pending")
            put("retry_count", 0)
            put("bytes_uploaded", 0L)
            putNull("error_message")
        }
        return db.update(TABLE_TASKS, values, "status = 'failed'", null)
    }

    fun incrementRetryCount(id: Long, error: String): Boolean {
        val task = getTask(id) ?: return false
        val newRetry = task.retryCount + 1
        val db = writableDatabase
        val values = ContentValues().apply {
            put("retry_count", newRetry)
            put("error_message", error)
            if (newRetry >= task.maxRetries) {
                put("status", "failed")
            } else {
                put("status", "retrying")
            }
        }
        db.update(TABLE_TASKS, values, "id = ?", arrayOf(id.toString()))
        return newRetry < task.maxRetries
    }

    fun deleteTask(id: Long) {
        writableDatabase.delete(TABLE_TASKS, "id = ?", arrayOf(id.toString()))
    }

    fun clearCompletedTasks() {
        writableDatabase.delete(TABLE_TASKS, "status = 'completed'", null)
    }

    fun getFailedTasks(): List<UploadTask> {
        val list = mutableListOf<UploadTask>()
        readableDatabase.query(TABLE_TASKS, null, "status = 'failed'", null, null, null, null).use {
            while (it.moveToNext()) list.add(cursorToTask(it))
        }
        return list
    }

    fun clearFailedTasks(): Int {
        return writableDatabase.delete(TABLE_TASKS, "status = 'failed'", null)
    }

    // Duplicate Checking: Query all completed uploads for a target chat
    fun getCompletedTasksByChat(targetChat: String): List<UploadTask> {
        val db = readableDatabase
        val list = mutableListOf<UploadTask>()
        val cursor = db.query(
            TABLE_TASKS,
            null,
            "target_chat = ? AND status = 'completed'",
            arrayOf(targetChat),
            null,
            null,
            "id DESC"
        )
        cursor.use {
            while (it.moveToNext()) {
                list.add(cursorToTask(it))
            }
        }
        return list
    }

    // Settings (sensitive keys such as bot_token are encrypted via Android Keystore AES-256-GCM)
    fun getSetting(key: String, defaultValue: String = ""): String {
        val db = readableDatabase
        val cursor = db.query(
            TABLE_SETTINGS,
            arrayOf("value"),
            "key = ?",
            arrayOf(key),
            null,
            null,
            null
        )
        val raw = cursor.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: return defaultValue

        if (key in SENSITIVE_SETTING_KEYS && raw.isNotEmpty()) {
            if (!com.telegram.uploader.utils.SecretStorage.isEncrypted(raw)) {
                // Transparently upgrade legacy plaintext tokens to Keystore encryption
                val encrypted = com.telegram.uploader.utils.SecretStorage.encrypt(raw)
                if (encrypted != raw) {
                    try {
                        val cv = ContentValues().apply {
                            put("key", key)
                            put("value", encrypted)
                        }
                        writableDatabase.insertWithOnConflict(TABLE_SETTINGS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                    } catch (_: Exception) {}
                }
                return raw
            }
            return com.telegram.uploader.utils.SecretStorage.decrypt(raw)
        }
        return raw
    }

    private fun getHiddenDialogIds(db: SQLiteDatabase): Set<String> {
        val hidden = mutableSetOf<String>()
        db.rawQuery("SELECT id FROM $TABLE_KNOWN_DIALOGS WHERE hidden = 1", null).use {
            while (it.moveToNext()) {
                val id = it.getString(0)
                if (!id.isNullOrEmpty()) hidden.add(id)
            }
        }
        return hidden
    }

    private fun getMigratedOldDialogIds(db: SQLiteDatabase): Set<String> {
        val migrated = mutableSetOf<String>()
        db.rawQuery("SELECT id FROM $TABLE_KNOWN_DIALOGS WHERE COALESCE(migrated_to, '') != ''", null).use {
            while (it.moveToNext()) {
                val id = it.getString(0)
                if (!id.isNullOrEmpty()) migrated.add(id)
            }
        }
        return migrated
    }

    fun getHiddenDialogsCount(): Int {
        val db = readableDatabase
        db.rawQuery(
            "SELECT COUNT(*) FROM $TABLE_KNOWN_DIALOGS WHERE hidden = 1 AND COALESCE(migrated_to, '') = ''",
            null
        ).use {
            return if (it.moveToFirst()) it.getInt(0) else 0
        }
    }

    fun unhideAllDialogs(): Int {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("hidden", 0)
            put("updated_at", System.currentTimeMillis())
        }
        return db.update(TABLE_KNOWN_DIALOGS, cv, "hidden = 1 AND COALESCE(migrated_to, '') = ''", null)
    }

    fun markDialogsMigrated(migrations: Map<String, String>) {
        if (migrations.isEmpty()) return
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            migrations.forEach { (rawOld, rawNew) ->
                val oldId = rawOld.trim()
                val newId = rawNew.trim()
                if (oldId.isEmpty() || newId.isEmpty() || oldId == newId) return@forEach

                val updateOld = ContentValues().apply {
                    put("migrated_to", newId)
                    put("updated_at", now)
                }
                val updated = db.update(TABLE_KNOWN_DIALOGS, updateOld, "id = ?", arrayOf(oldId))
                if (updated == 0) {
                    val insertOld = ContentValues().apply {
                        put("id", oldId)
                        put("title", oldId)
                        put("type", "group")
                        put("updated_at", now)
                        put("hidden", 0)
                        put("migrated_to", newId)
                    }
                    db.insertWithOnConflict(TABLE_KNOWN_DIALOGS, null, insertOld, SQLiteDatabase.CONFLICT_REPLACE)
                }

                // Clear any stale migrated_to pointer on the destination supergroup ID
                val clearNew = ContentValues().apply {
                    put("migrated_to", "")
                }
                db.update(TABLE_KNOWN_DIALOGS, clearNew, "id = ?", arrayOf(newId))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getRecentTargetChats(): List<String> {
        val list = linkedSetOf<String>()
        val db = readableDatabase
        val excludedIds = getHiddenDialogIds(db) + getMigratedOldDialogIds(db)
        db.rawQuery(
            "SELECT id FROM $TABLE_KNOWN_DIALOGS WHERE hidden = 0 AND COALESCE(migrated_to, '') = '' ORDER BY updated_at DESC",
            null
        ).use {
            while (it.moveToNext()) {
                val id = it.getString(0)
                if (!id.isNullOrEmpty() && id !in excludedIds) list.add(id)
            }
        }
        db.rawQuery("SELECT DISTINCT target_chat FROM $TABLE_TASKS WHERE target_chat != '' ORDER BY id DESC LIMIT 15", null).use {
            while (it.moveToNext()) {
                val chat = it.getString(0)
                if (!chat.isNullOrEmpty() && chat !in excludedIds) list.add(chat)
            }
        }
        return list.toList()
    }

    fun hideKnownDialog(id: String) {
        val cleanId = id.trim()
        if (cleanId.isEmpty()) return
        val db = writableDatabase
        val now = System.currentTimeMillis()
        val updated = ContentValues().apply {
            put("hidden", 1)
            put("updated_at", now)
        }
        val rows = db.update(TABLE_KNOWN_DIALOGS, updated, "id = ?", arrayOf(cleanId))
        if (rows == 0) {
            val cv = ContentValues().apply {
                put("id", cleanId)
                put("title", cleanId)
                put("type", "group")
                put("updated_at", now)
                put("hidden", 1)
                put("migrated_to", "")
            }
            db.insertWithOnConflict(TABLE_KNOWN_DIALOGS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun saveKnownDialogs(dialogs: List<TelegramDialog>, unhide: Boolean = false) {
        if (dialogs.isEmpty()) return
        val db = writableDatabase
        val hiddenIds = if (unhide) emptySet() else getHiddenDialogIds(db)
        val migratedOldIds = getMigratedOldDialogIds(db)
        val now = System.currentTimeMillis()
        dialogs.forEach { d ->
            val cleanId = d.id.trim()
            if (cleanId.isEmpty() || cleanId in hiddenIds || cleanId in migratedOldIds) return@forEach
            val cv = ContentValues().apply {
                put("id", cleanId)
                put("title", d.title.ifEmpty { cleanId })
                put("type", d.type.ifEmpty { "group" })
                put("updated_at", now)
                put("hidden", 0)
                put("migrated_to", "")
            }
            db.insertWithOnConflict(TABLE_KNOWN_DIALOGS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun getKnownDialogs(): List<TelegramDialog> {
        val list = mutableListOf<TelegramDialog>()
        val seen = mutableSetOf<String>()
        val db = readableDatabase
        seen.addAll(getHiddenDialogIds(db))
        seen.addAll(getMigratedOldDialogIds(db))
        db.rawQuery(
            "SELECT id, title, type FROM $TABLE_KNOWN_DIALOGS WHERE hidden = 0 AND COALESCE(migrated_to, '') = '' ORDER BY updated_at DESC",
            null
        ).use {
            while (it.moveToNext()) {
                val id = it.getString(0)
                val title = it.getString(1)
                val type = it.getString(2)
                if (seen.add(id)) {
                    list.add(TelegramDialog(id = id, title = title, type = type))
                }
            }
        }
        db.rawQuery(
            "SELECT DISTINCT target_chat, chat_title FROM $TABLE_TASKS WHERE target_chat != '' ORDER BY id DESC LIMIT 15",
            null
        ).use {
            while (it.moveToNext()) {
                val id = it.getString(0)
                val title = it.getString(1)?.takeIf { t -> t.isNotBlank() } ?: id
                if (seen.add(id)) {
                    list.add(TelegramDialog(id = id, title = title, type = "group"))
                }
            }
        }

        // Collapse legacy unlinked basic group row (-12345) when its migrated supergroup (-100...) with the same title is already present
        val supergroupTitles = list
            .filter { it.id.startsWith("-100") && it.title.isNotBlank() }
            .map { it.title.trim().lowercase() }
            .toSet()

        return list.filterNot { d ->
            d.id.startsWith("-") &&
                !d.id.startsWith("-100") &&
                d.type == "group" &&
                d.title.trim().lowercase() in supergroupTitles
        }
    }

    fun saveSyncedFiles(files: List<KnownFileSignature>) {
        if (files.isEmpty()) return
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            files.forEach { f ->
                val cleanChat = f.targetChat.trim()
                val cleanName = f.fileName.trim()
                if (cleanChat.isEmpty() || cleanName.isEmpty()) return@forEach
                val cv = ContentValues().apply {
                    put("target_chat", cleanChat)
                    put("file_name", cleanName)
                    put("file_size", f.fileSize)
                    if (f.originalFileSize != null) {
                        put("original_file_size", f.originalFileSize)
                    } else {
                        putNull("original_file_size")
                    }
                    if (f.telegramMessageId != null) {
                        put("telegram_message_id", f.telegramMessageId)
                    } else {
                        putNull("telegram_message_id")
                    }
                    put("synced_at", now)
                }
                db.insertWithOnConflict(TABLE_SYNCED_FILES, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun getChatAliases(db: SQLiteDatabase, targetChat: String): List<String> {
        val clean = targetChat.trim()
        val aliases = linkedSetOf(clean)
        db.rawQuery(
            "SELECT id, migrated_to FROM $TABLE_KNOWN_DIALOGS WHERE id = ? OR migrated_to = ?",
            arrayOf(clean, clean)
        ).use {
            while (it.moveToNext()) {
                val id = it.getString(0)?.trim().orEmpty()
                val mig = it.getString(1)?.trim().orEmpty()
                if (id.isNotEmpty()) aliases.add(id)
                if (mig.isNotEmpty()) aliases.add(mig)
            }
        }
        return aliases.toList()
    }

    fun getKnownSignaturesByChat(targetChat: String): List<KnownFileSignature> {
        val cleanChat = targetChat.trim()
        if (cleanChat.isEmpty()) return emptyList()
        val db = readableDatabase
        val aliases = getChatAliases(db, cleanChat)
        val placeholders = aliases.joinToString(",") { "?" }
        val args = aliases.toTypedArray()
        val list = mutableListOf<KnownFileSignature>()

        db.rawQuery(
            "SELECT file_name, file_size, telegram_message_id FROM $TABLE_TASKS WHERE target_chat IN ($placeholders) AND status = 'completed' ORDER BY id DESC",
            args
        ).use {
            while (it.moveToNext()) {
                val msgId = if (it.isNull(2)) null else it.getLong(2)
                list.add(
                    KnownFileSignature(
                        fileName = it.getString(0),
                        fileSize = it.getLong(1),
                        originalFileSize = it.getLong(1),
                        targetChat = cleanChat,
                        telegramMessageId = msgId
                    )
                )
            }
        }

        db.rawQuery(
            "SELECT file_name, file_size, original_file_size, telegram_message_id FROM $TABLE_SYNCED_FILES WHERE target_chat IN ($placeholders)",
            args
        ).use {
            while (it.moveToNext()) {
                val origSize = if (it.isNull(2)) null else it.getLong(2)
                val msgId = if (it.isNull(3)) null else it.getLong(3)
                list.add(
                    KnownFileSignature(
                        fileName = it.getString(0),
                        fileSize = it.getLong(1),
                        originalFileSize = origSize,
                        targetChat = cleanChat,
                        telegramMessageId = msgId
                    )
                )
            }
        }

        return list
    }

    fun recoverInterruptedTasks() {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("status", "pending")
            putNull("error_message")
        }
        db.update(TABLE_TASKS, cv, "status = ?", arrayOf("uploading"))
    }

    fun resetTaskForRetry(id: Long) {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("status", "pending")
            put("retry_count", 0)
            putNull("error_message")
        }
        db.update(TABLE_TASKS, cv, "id = ?", arrayOf(id.toString()))
    }

    fun saveSetting(key: String, value: String) {
        val storedValue = if (key in SENSITIVE_SETTING_KEYS && value.isNotEmpty()) {
            com.telegram.uploader.utils.SecretStorage.encrypt(value)
        } else {
            value
        }
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("key", key)
            put("value", storedValue)
        }
        db.insertWithOnConflict(TABLE_SETTINGS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun cursorToTask(c: Cursor): UploadTask {
        return UploadTask(
            id = c.getLong(c.getColumnIndexOrThrow("id")),
            uriString = c.getString(c.getColumnIndexOrThrow("uri_string")),
            fileName = c.getString(c.getColumnIndexOrThrow("file_name")),
            fileSize = c.getLong(c.getColumnIndexOrThrow("file_size")),
            mimeType = c.getString(c.getColumnIndexOrThrow("mime_type")),
            mediaType = c.getString(c.getColumnIndexOrThrow("media_type")),
            forceDocument = c.getInt(c.getColumnIndexOrThrow("force_document")) == 1,
            targetChat = c.getString(c.getColumnIndexOrThrow("target_chat")),
            chatTitle = c.getString(c.getColumnIndexOrThrow("chat_title")),
            caption = c.getString(c.getColumnIndexOrThrow("caption")),
            status = c.getString(c.getColumnIndexOrThrow("status")),
            bytesUploaded = c.getLong(c.getColumnIndexOrThrow("bytes_uploaded")),
            errorMessage = c.getString(c.getColumnIndexOrThrow("error_message")),
            retryCount = c.getInt(c.getColumnIndexOrThrow("retry_count")),
            maxRetries = c.getInt(c.getColumnIndexOrThrow("max_retries")),
            telegramMessageId = if (c.isNull(c.getColumnIndexOrThrow("telegram_message_id"))) null
            else c.getLong(c.getColumnIndexOrThrow("telegram_message_id")),
            createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
            completedAt = if (c.isNull(c.getColumnIndexOrThrow("completed_at"))) null
            else c.getLong(c.getColumnIndexOrThrow("completed_at")),
            sessionId = c.getColumnIndex("session_id").takeIf { it != -1 }?.let { c.getString(it) ?: "" } ?: "",
            sequenceOrder = c.getColumnIndex("sequence_order").takeIf { it != -1 }?.let { c.getInt(it) } ?: 0,
            skipOrderHold = c.getColumnIndex("skip_order_hold").takeIf { it != -1 }?.let { c.getInt(it) == 1 } ?: false
        )
    }

    fun getCloudSyncSnapshot(): CloudSyncSnapshot {
        val db = readableDatabase
        val dialogs = mutableListOf<CloudDialogRecord>()
        val hiddenDialogs = mutableListOf<CloudHiddenRecord>()
        val migrations = mutableListOf<CloudMigrationRecord>()
        val seenIds = mutableSetOf<String>()
        val migMap = mutableMapOf<String, String>()

        db.rawQuery(
            "SELECT id, title, type, updated_at, hidden, COALESCE(migrated_to, '') FROM $TABLE_KNOWN_DIALOGS",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)?.trim().orEmpty()
                if (id.isEmpty()) continue
                seenIds.add(id)
                val title = c.getString(1)?.trim().orEmpty().ifEmpty { id }
                val type = c.getString(2)?.trim().orEmpty().ifEmpty { "group" }
                val updatedAt = c.getLong(3)
                val hidden = c.getInt(4) == 1
                val migTo = c.getString(5)?.trim().orEmpty()
                when {
                    migTo.isNotEmpty() -> {
                        migMap[id] = migTo
                        migrations.add(CloudMigrationRecord(oldId = id, newId = migTo, title = title, updatedAt = updatedAt))
                    }
                    hidden -> hiddenDialogs.add(CloudHiddenRecord(id = id, updatedAt = updatedAt))
                    else -> dialogs.add(CloudDialogRecord(id = id, title = title, type = type, updatedAt = updatedAt))
                }
            }
        }

        val now = System.currentTimeMillis()
        db.rawQuery(
            "SELECT DISTINCT target_chat, chat_title FROM $TABLE_TASKS WHERE target_chat != '' ORDER BY id DESC LIMIT 25",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)?.trim().orEmpty()
                if (id.isEmpty() || !seenIds.add(id)) continue
                val title = c.getString(1)?.trim().orEmpty().ifEmpty { id }
                dialogs.add(CloudDialogRecord(id = id, title = title, type = "group", updatedAt = now))
            }
        }

        fun resolveTarget(raw: String): String {
            var cur = raw.trim()
            val visited = mutableSetOf<String>()
            while (cur in migMap && visited.add(cur)) {
                cur = migMap[cur] ?: break
            }
            return cur
        }

        val filesByKey = linkedMapOf<Triple<String, String, Long>, CloudCompletedFileRecord>()
        db.rawQuery(
            "SELECT file_name, file_size, target_chat, telegram_message_id, completed_at FROM $TABLE_TASKS WHERE status = 'completed' ORDER BY id DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0)?.trim().orEmpty()
                val rawChat = c.getString(2)?.trim().orEmpty()
                if (name.isEmpty() || rawChat.isEmpty()) continue
                val chat = resolveTarget(rawChat)
                val size = c.getLong(1)
                val msgId = if (c.isNull(3)) null else c.getLong(3)
                val compMs = if (c.isNull(4)) 0L else c.getLong(4)
                val compIso = if (compMs > 0L) java.time.Instant.ofEpochMilli(compMs).toString() else null
                val key = Triple(chat, name.lowercase(), size)
                if (key !in filesByKey) {
                    filesByKey[key] = CloudCompletedFileRecord(
                        fileName = name,
                        fileSize = size,
                        originalFileSize = size,
                        targetChat = chat,
                        messageId = msgId,
                        completedAt = compIso
                    )
                }
            }
        }

        db.rawQuery(
            "SELECT file_name, file_size, original_file_size, target_chat, telegram_message_id FROM $TABLE_SYNCED_FILES ORDER BY synced_at DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0)?.trim().orEmpty()
                val rawChat = c.getString(3)?.trim().orEmpty()
                if (name.isEmpty() || rawChat.isEmpty()) continue
                val chat = resolveTarget(rawChat)
                val size = c.getLong(1)
                val origSize = if (c.isNull(2)) null else c.getLong(2)
                val msgId = if (c.isNull(4)) null else c.getLong(4)
                val key = Triple(chat, name.lowercase(), size)
                val existing = filesByKey[key]
                if (existing == null) {
                    filesByKey[key] = CloudCompletedFileRecord(
                        fileName = name,
                        fileSize = size,
                        originalFileSize = origSize,
                        targetChat = chat,
                        messageId = msgId,
                        completedAt = null
                    )
                } else {
                    filesByKey[key] = existing.copy(
                        originalFileSize = existing.originalFileSize ?: origSize,
                        messageId = existing.messageId ?: msgId
                    )
                }
            }
        }

        return CloudSyncSnapshot(
            dialogs = dialogs,
            hiddenDialogs = hiddenDialogs,
            migrations = migrations,
            completedFiles = filesByKey.values.toList()
        )
    }

    fun applyCloudSyncSnapshot(snapshot: CloudSyncSnapshot) {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            snapshot.migrations.forEach { mig ->
                val oldId = mig.oldId.trim()
                val newId = mig.newId.trim()
                if (oldId.isEmpty() || newId.isEmpty() || oldId == newId) return@forEach
                var existingTs = 0L
                var existingTitle = ""
                db.rawQuery("SELECT updated_at, title FROM $TABLE_KNOWN_DIALOGS WHERE id = ?", arrayOf(oldId)).use { c ->
                    if (c.moveToFirst()) {
                        existingTs = c.getLong(0)
                        existingTitle = c.getString(1)?.trim().orEmpty()
                    }
                }
                val bestTitle = if (mig.title.isNotBlank() && mig.title != newId) mig.title else existingTitle.ifBlank { newId }
                val cv = ContentValues().apply {
                    put("id", oldId)
                    put("title", bestTitle)
                    put("type", "group")
                    put("updated_at", maxOf(existingTs, mig.updatedAt))
                    put("hidden", 0)
                    put("migrated_to", newId)
                }
                db.insertWithOnConflict(TABLE_KNOWN_DIALOGS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }

            snapshot.dialogs.forEach { dlg ->
                val cid = dlg.id.trim()
                if (cid.isEmpty()) return@forEach
                var existingTs = 0L
                var existingTitle = ""
                db.rawQuery("SELECT updated_at, title FROM $TABLE_KNOWN_DIALOGS WHERE id = ?", arrayOf(cid)).use { c ->
                    if (c.moveToFirst()) {
                        existingTs = c.getLong(0)
                        existingTitle = c.getString(1)?.trim().orEmpty()
                    }
                }
                val bestTitle = when {
                    dlg.title.isNotBlank() && dlg.title != cid -> dlg.title
                    existingTitle.isNotBlank() && existingTitle != cid -> existingTitle
                    else -> cid
                }
                val cv = ContentValues().apply {
                    put("id", cid)
                    put("title", bestTitle)
                    put("type", dlg.type.ifBlank { "group" })
                    put("updated_at", maxOf(existingTs, dlg.updatedAt))
                    put("hidden", 0)
                    put("migrated_to", "")
                }
                db.insertWithOnConflict(TABLE_KNOWN_DIALOGS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }

            snapshot.hiddenDialogs.forEach { hd ->
                val cid = hd.id.trim()
                if (cid.isEmpty()) return@forEach
                var existingTs = 0L
                var existingTitle = cid
                var existingType = "group"
                db.rawQuery("SELECT updated_at, title, type FROM $TABLE_KNOWN_DIALOGS WHERE id = ?", arrayOf(cid)).use { c ->
                    if (c.moveToFirst()) {
                        existingTs = c.getLong(0)
                        existingTitle = c.getString(1)?.trim().orEmpty().ifEmpty { cid }
                        existingType = c.getString(2)?.trim().orEmpty().ifEmpty { "group" }
                    }
                }
                val cv = ContentValues().apply {
                    put("id", cid)
                    put("title", existingTitle)
                    put("type", existingType)
                    put("updated_at", maxOf(existingTs, hd.updatedAt))
                    put("hidden", 1)
                    put("migrated_to", "")
                }
                db.insertWithOnConflict(TABLE_KNOWN_DIALOGS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }

            snapshot.completedFiles.forEach { f ->
                val cleanChat = f.targetChat.trim()
                val cleanName = f.fileName.trim()
                if (cleanChat.isEmpty() || cleanName.isEmpty()) return@forEach
                var prevOrig: Long? = null
                var prevMsgId: Long? = null
                db.rawQuery(
                    "SELECT original_file_size, telegram_message_id FROM $TABLE_SYNCED_FILES WHERE target_chat = ? AND file_name = ? AND file_size = ?",
                    arrayOf(cleanChat, cleanName, f.fileSize.toString())
                ).use { c ->
                    if (c.moveToFirst()) {
                        if (!c.isNull(0)) prevOrig = c.getLong(0)
                        if (!c.isNull(1)) prevMsgId = c.getLong(1)
                    }
                }
                val finalOrig = f.originalFileSize ?: prevOrig
                val finalMsg = f.messageId ?: prevMsgId
                val cv = ContentValues().apply {
                    put("target_chat", cleanChat)
                    put("file_name", cleanName)
                    put("file_size", f.fileSize)
                    if (finalOrig != null) put("original_file_size", finalOrig) else putNull("original_file_size")
                    if (finalMsg != null) put("telegram_message_id", finalMsg) else putNull("telegram_message_id")
                    put("synced_at", now)
                }
                db.insertWithOnConflict(TABLE_SYNCED_FILES, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }

            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }
}
