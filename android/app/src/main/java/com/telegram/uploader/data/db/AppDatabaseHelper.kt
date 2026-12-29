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

data class CompletedSplitSetRecord(
    val targetChat: String,
    val parentSha256: String,
    val sourceName: String,
    val sourceSize: Long,
    val totalParts: Int,
    val firstMessageId: Long? = null,
    val completedAt: Long = 0L
)

data class NotificationRecord(
    val id: Long,
    val eventType: String,
    val title: String,
    val body: String,
    val level: String = "info",
    val telegramSent: Boolean = false,
    val isRead: Boolean = false,
    val createdAt: Long = 0L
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
    val completedFiles: List<CloudCompletedFileRecord>,
    val splitSets: List<CompletedSplitSetRecord> = emptyList()
)

class AppDatabaseHelper private constructor(context: Context) :
    SQLiteOpenHelper(context, DATABASE_NAME, null, DATABASE_VERSION) {

    companion object {
        private const val DATABASE_NAME = "telegram_uploader.db"
        private const val DATABASE_VERSION = 11

        const val TABLE_TASKS = "upload_tasks"
        const val TABLE_SETTINGS = "settings"
        const val TABLE_KNOWN_DIALOGS = "known_dialogs"
        const val TABLE_SYNCED_FILES = "synced_files"
        const val TABLE_COMPLETED_SPLIT_SETS = "completed_split_sets"
        const val TABLE_NOTIFICATIONS = "notifications"
        private val SENSITIVE_SETTING_KEYS = setOf("bot_token", "mtproto_api_hash", "tdlib_db_key")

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
                skip_order_hold INTEGER NOT NULL DEFAULT 0,
                parent_sha256 TEXT DEFAULT '',
                split_total_parts INTEGER NOT NULL DEFAULT 0,
                source_name TEXT DEFAULT '',
                source_size INTEGER NOT NULL DEFAULT 0,
                relayed_mac_task_id INTEGER NOT NULL DEFAULT 0,
                relayed_mac_url TEXT DEFAULT ''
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

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_COMPLETED_SPLIT_SETS (
                target_chat TEXT NOT NULL,
                parent_sha256 TEXT NOT NULL,
                source_name TEXT NOT NULL,
                source_size INTEGER NOT NULL,
                total_parts INTEGER NOT NULL,
                first_message_id INTEGER,
                completed_at INTEGER NOT NULL,
                PRIMARY KEY (target_chat, parent_sha256)
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TABLE_NOTIFICATIONS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                event_type TEXT NOT NULL,
                title TEXT NOT NULL,
                body TEXT NOT NULL,
                level TEXT NOT NULL DEFAULT 'info',
                telegram_sent INTEGER NOT NULL DEFAULT 0,
                is_read INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL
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
        if (oldVersion < 8) {
            try { db.execSQL("ALTER TABLE $TABLE_TASKS ADD COLUMN parent_sha256 TEXT DEFAULT ''") } catch (_: Exception) {}
            try { db.execSQL("ALTER TABLE $TABLE_TASKS ADD COLUMN split_total_parts INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { db.execSQL("ALTER TABLE $TABLE_TASKS ADD COLUMN source_name TEXT DEFAULT ''") } catch (_: Exception) {}
            try { db.execSQL("ALTER TABLE $TABLE_TASKS ADD COLUMN source_size INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $TABLE_COMPLETED_SPLIT_SETS (
                    target_chat TEXT NOT NULL,
                    parent_sha256 TEXT NOT NULL,
                    source_name TEXT NOT NULL,
                    source_size INTEGER NOT NULL,
                    total_parts INTEGER NOT NULL,
                    first_message_id INTEGER,
                    completed_at INTEGER NOT NULL,
                    PRIMARY KEY (target_chat, parent_sha256)
                )
                """.trimIndent()
            )
        }
        if (oldVersion < 9) {
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS $TABLE_NOTIFICATIONS (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    event_type TEXT NOT NULL,
                    title TEXT NOT NULL,
                    body TEXT NOT NULL,
                    level TEXT NOT NULL DEFAULT 'info',
                    telegram_sent INTEGER NOT NULL DEFAULT 0,
                    is_read INTEGER NOT NULL DEFAULT 0,
                    created_at INTEGER NOT NULL
                )
                """.trimIndent()
            )
        }
        if (oldVersion < 10) {
            try { db.execSQL("ALTER TABLE $TABLE_TASKS ADD COLUMN relayed_mac_task_id INTEGER NOT NULL DEFAULT 0") } catch (_: Exception) {}
            try { db.execSQL("ALTER TABLE $TABLE_TASKS ADD COLUMN relayed_mac_url TEXT DEFAULT ''") } catch (_: Exception) {}
        }
        if (oldVersion < 11) {
            // Normalize older TDLib (serverMsgId << 20) IDs to match Telegram's visible #msg IDs.
            try {
                db.execSQL("UPDATE $TABLE_TASKS SET telegram_message_id = (telegram_message_id >> 20) WHERE telegram_message_id >= 1048576 AND (telegram_message_id & 1048575) = 0")
            } catch (_: Exception) {}
            try {
                db.execSQL("UPDATE $TABLE_SYNCED_FILES SET telegram_message_id = (telegram_message_id >> 20) WHERE telegram_message_id >= 1048576 AND (telegram_message_id & 1048575) = 0")
            } catch (_: Exception) {}
            try {
                db.execSQL("UPDATE $TABLE_COMPLETED_SPLIT_SETS SET first_message_id = (first_message_id >> 20) WHERE first_message_id >= 1048576 AND (first_message_id & 1048575) = 0")
            } catch (_: Exception) {}
            // Backfill earlier completed rows that stayed at 0% before completion byte sync.
            try {
                db.execSQL("UPDATE $TABLE_TASKS SET bytes_uploaded = file_size WHERE status = 'completed' AND bytes_uploaded < file_size")
            } catch (_: Exception) {}
            // Remove retired Telegram Premium 4 GB toggle key.
            try {
                db.execSQL("DELETE FROM $TABLE_SETTINGS WHERE key = 'mtproto_premium_4gb'")
            } catch (_: Exception) {}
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
            put("parent_sha256", task.parentSha256)
            put("split_total_parts", task.splitTotalParts)
            put("source_name", task.sourceName)
            put("source_size", task.sourceSize)
            put("relayed_mac_task_id", task.relayedMacTaskId)
            put("relayed_mac_url", task.relayedMacUrl)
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
        if (status == "completed") {
            db.execSQL("UPDATE $TABLE_TASKS SET bytes_uploaded = file_size WHERE id = ? AND status = 'completed'", arrayOf(id))
        }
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

    fun updateRelayedTask(id: Long, macTaskId: Long, macUrl: String) {
        val cv = ContentValues().apply {
            put("status", "relayed")
            put("relayed_mac_task_id", macTaskId)
            put("relayed_mac_url", macUrl)
            put("error_message", "Relayed to Mac queue (Task #$macTaskId) — syncing final status...")
        }
        writableDatabase.update(TABLE_TASKS, cv, "id = ?", arrayOf(id.toString()))
    }

    fun getRelayedTasks(): List<UploadTask> {
        val list = mutableListOf<UploadTask>()
        readableDatabase.query(
            TABLE_TASKS, null, "status = 'relayed' AND relayed_mac_task_id > 0", null, null, null, "id ASC"
        ).use { c ->
            while (c.moveToNext()) list.add(cursorToTask(c))
        }
        return list
    }

    fun upsertCompletedSplitSets(items: List<CompletedSplitSetRecord>) {
        if (items.isEmpty()) return
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            items.forEach { s ->
                val cleanChat = s.targetChat.trim()
                val cleanHash = s.parentSha256.trim().lowercase()
                val cleanName = s.sourceName.trim()
                if (cleanChat.isEmpty() || cleanHash.isEmpty() || cleanName.isEmpty()) return@forEach
                var prevMsg: Long? = null
                var prevSize = 0L
                var prevParts = 0
                var prevComp = 0L
                db.rawQuery(
                    "SELECT source_size, total_parts, first_message_id, completed_at FROM $TABLE_COMPLETED_SPLIT_SETS WHERE target_chat = ? AND parent_sha256 = ?",
                    arrayOf(cleanChat, cleanHash)
                ).use { c ->
                    if (c.moveToFirst()) {
                        prevSize = c.getLong(0)
                        prevParts = c.getInt(1)
                        if (!c.isNull(2)) prevMsg = c.getLong(2)
                        prevComp = c.getLong(3)
                    }
                }
                val cv = ContentValues().apply {
                    put("target_chat", cleanChat)
                    put("parent_sha256", cleanHash)
                    put("source_name", cleanName)
                    put("source_size", maxOf(prevSize, s.sourceSize))
                    put("total_parts", maxOf(prevParts, s.totalParts))
                    val finalMsg = prevMsg ?: s.firstMessageId
                    if (finalMsg != null) put("first_message_id", finalMsg) else putNull("first_message_id")
                    put("completed_at", maxOf(prevComp, if (s.completedAt > 0L) s.completedAt else now))
                }
                db.insertWithOnConflict(TABLE_COMPLETED_SPLIT_SETS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getAllCompletedSplitSetsForSync(): List<CompletedSplitSetRecord> {
        val list = mutableListOf<CompletedSplitSetRecord>()
        readableDatabase.rawQuery(
            """
            SELECT target_chat, parent_sha256, source_name, source_size, total_parts, first_message_id, completed_at
            FROM $TABLE_COMPLETED_SPLIT_SETS
            ORDER BY completed_at DESC
            """.trimIndent(),
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    CompletedSplitSetRecord(
                        targetChat = c.getString(0),
                        parentSha256 = c.getString(1).lowercase(),
                        sourceName = c.getString(2),
                        sourceSize = c.getLong(3),
                        totalParts = c.getInt(4),
                        firstMessageId = if (c.isNull(5)) null else c.getLong(5),
                        completedAt = c.getLong(6)
                    )
                )
            }
        }
        return list
    }

    fun getCompletedSplitSetsByChat(targetChat: String): List<CompletedSplitSetRecord> {
        val cleanChat = targetChat.trim()
        if (cleanChat.isEmpty()) return emptyList()
        val db = readableDatabase
        val aliases = getChatAliases(db, cleanChat)
        val placeholders = aliases.joinToString(",") { "?" }
        val args = aliases.toTypedArray()
        val list = mutableListOf<CompletedSplitSetRecord>()
        db.rawQuery(
            """
            SELECT target_chat, parent_sha256, source_name, source_size, total_parts, first_message_id, completed_at
            FROM $TABLE_COMPLETED_SPLIT_SETS
            WHERE target_chat IN ($placeholders)
            ORDER BY completed_at DESC
            """.trimIndent(),
            args
        ).use { c ->
            while (c.moveToNext()) {
                val msgId = if (c.isNull(5)) null else c.getLong(5)
                list.add(
                    CompletedSplitSetRecord(
                        targetChat = c.getString(0),
                        parentSha256 = c.getString(1),
                        sourceName = c.getString(2),
                        sourceSize = c.getLong(3),
                        totalParts = c.getInt(4),
                        firstMessageId = msgId,
                        completedAt = c.getLong(6)
                    )
                )
            }
        }
        return list
    }

    fun findCompletedSplitSet(targetChat: String, parentSha256: String): CompletedSplitSetRecord? {
        val cleanChat = targetChat.trim()
        val cleanHash = parentSha256.trim().lowercase()
        if (cleanChat.isEmpty() || cleanHash.isEmpty()) return null
        val db = readableDatabase
        val aliases = getChatAliases(db, cleanChat)
        val placeholders = aliases.joinToString(",") { "?" }
        val args = aliases.toTypedArray() + cleanHash
        db.rawQuery(
            """
            SELECT target_chat, parent_sha256, source_name, source_size, total_parts, first_message_id, completed_at
            FROM $TABLE_COMPLETED_SPLIT_SETS
            WHERE target_chat IN ($placeholders) AND LOWER(parent_sha256) = ?
            ORDER BY completed_at DESC
            LIMIT 1
            """.trimIndent(),
            args
        ).use { c ->
            if (c.moveToFirst()) {
                val msgId = if (c.isNull(5)) null else c.getLong(5)
                return CompletedSplitSetRecord(
                    targetChat = c.getString(0),
                    parentSha256 = c.getString(1),
                    sourceName = c.getString(2),
                    sourceSize = c.getLong(3),
                    totalParts = c.getInt(4),
                    firstMessageId = msgId,
                    completedAt = c.getLong(6)
                )
            }
        }
        return null
    }

    fun recordSplitSetIfComplete(completedTask: UploadTask) {
        val cleanHash = completedTask.parentSha256.trim().lowercase()
        val cleanChat = completedTask.targetChat.trim()
        if (cleanHash.isEmpty() || cleanChat.isEmpty() || completedTask.splitTotalParts <= 0) return
        val db = writableDatabase
        val aliases = getChatAliases(db, cleanChat)
        val placeholders = aliases.joinToString(",") { "?" }
        val args = aliases.toTypedArray() + cleanHash

        val completedByName = linkedMapOf<String, Pair<Long, Long?>>()
        var requiredParts = completedTask.splitTotalParts
        var canonicalSourceName = completedTask.sourceName.trim()
        var canonicalSourceSize = completedTask.sourceSize

        db.rawQuery(
            """
            SELECT file_name, file_size, telegram_message_id, source_name, source_size, split_total_parts
            FROM $TABLE_TASKS
            WHERE target_chat IN ($placeholders)
              AND LOWER(parent_sha256) = ?
              AND status = 'completed'
              AND split_total_parts > 0
            ORDER BY id ASC
            """.trimIndent(),
            args
        ).use { c ->
            while (c.moveToNext()) {
                val fname = c.getString(0)?.trim().orEmpty()
                if (fname.isEmpty() || fname.endsWith(".RESTORE_INFO.txt", ignoreCase = true)) continue
                val fsize = c.getLong(1)
                val msgId = if (c.isNull(2)) null else c.getLong(2)
                val sName = c.getString(3)?.trim().orEmpty()
                val sSize = c.getLong(4)
                val totParts = c.getInt(5)
                if (totParts > requiredParts) requiredParts = totParts
                if (canonicalSourceName.isEmpty() && sName.isNotEmpty()) canonicalSourceName = sName
                if (canonicalSourceSize <= 0L && sSize > 0L) canonicalSourceSize = sSize
                val key = fname.lowercase()
                if (key !in completedByName) {
                    completedByName[key] = fsize to msgId
                } else {
                    val existingMsg = completedByName[key]?.second
                    if (existingMsg == null && msgId != null) {
                        completedByName[key] = fsize to msgId
                    }
                }
            }
        }

        if (completedByName.size < requiredParts) return

        val firstMsgId = completedByName.values.mapNotNull { it.second }.filter { it > 0L }.minOrNull()
        val finalSourceName = canonicalSourceName.ifEmpty { completedTask.fileName }
        val finalSourceSize = if (canonicalSourceSize > 0L) canonicalSourceSize else completedByName.values.sumOf { it.first }
        val cv = ContentValues().apply {
            put("target_chat", cleanChat)
            put("parent_sha256", cleanHash)
            put("source_name", finalSourceName)
            put("source_size", finalSourceSize)
            put("total_parts", requiredParts)
            if (firstMsgId != null) put("first_message_id", firstMsgId) else putNull("first_message_id")
            put("completed_at", System.currentTimeMillis())
        }
        db.insertWithOnConflict(TABLE_COMPLETED_SPLIT_SETS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    /**
     * Removes a completed upload record from local history (upload_tasks completed rows,
     * synced_files, and completed_split_sets) so the user can re-upload a file that was deleted
     * inside Telegram without disabling global duplicate protection. Never touches Telegram or phone files.
     */
    fun forgetCompletedRecord(
        targetChat: String,
        fileName: String,
        fileSize: Long,
        messageId: Long? = null,
        parentSha256: String = ""
    ): Int {
        val cleanChat = targetChat.trim()
        if (cleanChat.isEmpty()) return 0
        val db = writableDatabase
        val aliases = getChatAliases(db, cleanChat)
        val placeholders = aliases.joinToString(",") { "?" }
        val aliasArgs = aliases.toTypedArray()
        val normName = fileName.trim().lowercase()
        val normHash = parentSha256.trim().lowercase()
        var removed = 0

        if (normName.isNotEmpty() && fileSize > 0L) {
            removed += db.delete(
                TABLE_TASKS,
                "status = 'completed' AND target_chat IN ($placeholders) AND LOWER(file_name) = ? AND file_size = ?",
                aliasArgs + arrayOf(normName, fileSize.toString())
            )
            removed += db.delete(
                TABLE_SYNCED_FILES,
                "target_chat IN ($placeholders) AND LOWER(file_name) = ? AND (file_size = ? OR original_file_size = ?)",
                aliasArgs + arrayOf(normName, fileSize.toString(), fileSize.toString())
            )
        }
        if (messageId != null && messageId > 0L) {
            removed += db.delete(
                TABLE_TASKS,
                "status = 'completed' AND target_chat IN ($placeholders) AND telegram_message_id = ?",
                aliasArgs + arrayOf(messageId.toString())
            )
            removed += db.delete(
                TABLE_SYNCED_FILES,
                "target_chat IN ($placeholders) AND telegram_message_id = ?",
                aliasArgs + arrayOf(messageId.toString())
            )
        }
        if (normHash.isNotEmpty()) {
            removed += db.delete(
                TABLE_COMPLETED_SPLIT_SETS,
                "target_chat IN ($placeholders) AND LOWER(parent_sha256) = ?",
                aliasArgs + arrayOf(normHash)
            )
        } else if (normName.isNotEmpty() && fileSize > 0L) {
            removed += db.delete(
                TABLE_COMPLETED_SPLIT_SETS,
                "target_chat IN ($placeholders) AND LOWER(source_name) = ? AND source_size = ?",
                aliasArgs + arrayOf(normName, fileSize.toString())
            )
        }
        return removed
    }

    fun forgetSplitSet(targetChat: String, parentSha256: String): Int {
        val cleanChat = targetChat.trim()
        val normHash = parentSha256.trim().lowercase()
        if (cleanChat.isEmpty() || normHash.isEmpty()) return 0
        val db = writableDatabase
        val aliases = getChatAliases(db, cleanChat)
        val placeholders = aliases.joinToString(",") { "?" }
        return db.delete(
            TABLE_COMPLETED_SPLIT_SETS,
            "target_chat IN ($placeholders) AND LOWER(parent_sha256) = ?",
            aliases.toTypedArray() + arrayOf(normHash)
        )
    }

    fun findCompletedMessageId(targetChat: String, fileName: String, fileSize: Long): Long? {
        val cleanChat = targetChat.trim()
        val normName = fileName.trim().lowercase()
        if (cleanChat.isEmpty() || normName.isEmpty() || fileSize <= 0L) return null
        val db = readableDatabase
        val aliases = getChatAliases(db, cleanChat)
        val placeholders = aliases.joinToString(",") { "?" }
        db.rawQuery(
            """
            SELECT telegram_message_id FROM $TABLE_TASKS
            WHERE status = 'completed' AND target_chat IN ($placeholders)
              AND LOWER(file_name) = ? AND file_size = ? AND telegram_message_id IS NOT NULL
            ORDER BY id DESC LIMIT 1
            """.trimIndent(),
            aliases.toTypedArray() + arrayOf(normName, fileSize.toString())
        ).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0)
        }
        db.rawQuery(
            """
            SELECT telegram_message_id FROM $TABLE_SYNCED_FILES
            WHERE target_chat IN ($placeholders)
              AND LOWER(file_name) = ? AND (file_size = ? OR original_file_size = ?) AND telegram_message_id IS NOT NULL
            ORDER BY synced_at DESC LIMIT 1
            """.trimIndent(),
            aliases.toTypedArray() + arrayOf(normName, fileSize.toString(), fileSize.toString())
        ).use { c ->
            if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0)
        }
        return null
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
            skipOrderHold = c.getColumnIndex("skip_order_hold").takeIf { it != -1 }?.let { c.getInt(it) == 1 } ?: false,
            parentSha256 = c.getColumnIndex("parent_sha256").takeIf { it != -1 }?.let { c.getString(it) ?: "" } ?: "",
            splitTotalParts = c.getColumnIndex("split_total_parts").takeIf { it != -1 }?.let { c.getInt(it) } ?: 0,
            sourceName = c.getColumnIndex("source_name").takeIf { it != -1 }?.let { c.getString(it) ?: "" } ?: "",
            sourceSize = c.getColumnIndex("source_size").takeIf { it != -1 }?.let { c.getLong(it) } ?: 0L,
            relayedMacTaskId = c.getColumnIndex("relayed_mac_task_id").takeIf { it != -1 }?.let { c.getLong(it) } ?: 0L,
            relayedMacUrl = c.getColumnIndex("relayed_mac_url").takeIf { it != -1 }?.let { c.getString(it) ?: "" } ?: ""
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
            completedFiles = filesByKey.values.toList(),
            splitSets = getAllCompletedSplitSetsForSync().map { it.copy(targetChat = resolveTarget(it.targetChat)) }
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
        if (snapshot.splitSets.isNotEmpty()) {
            upsertCompletedSplitSets(snapshot.splitSets)
        }
    }

    // Notifications History (latest 500 redacted entries)
    fun insertNotification(
        eventType: String,
        title: String,
        body: String,
        level: String = "info",
        telegramSent: Boolean = false
    ): Long {
        val db = writableDatabase
        val cv = ContentValues().apply {
            put("event_type", eventType)
            put("title", title)
            put("body", body)
            put("level", level)
            put("telegram_sent", if (telegramSent) 1 else 0)
            put("is_read", 0)
            put("created_at", System.currentTimeMillis())
        }
        val id = db.insert(TABLE_NOTIFICATIONS, null, cv)
        try {
            db.execSQL(
                "DELETE FROM $TABLE_NOTIFICATIONS WHERE id NOT IN (SELECT id FROM $TABLE_NOTIFICATIONS ORDER BY id DESC LIMIT 500)"
            )
        } catch (_: Exception) {}
        return id
    }

    fun getNotifications(limit: Int = 150): List<NotificationRecord> {
        val list = mutableListOf<NotificationRecord>()
        readableDatabase.rawQuery(
            "SELECT id, event_type, title, body, level, telegram_sent, is_read, created_at FROM $TABLE_NOTIFICATIONS ORDER BY id DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 500).toString())
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    NotificationRecord(
                        id = c.getLong(0),
                        eventType = c.getString(1) ?: "",
                        title = c.getString(2) ?: "",
                        body = c.getString(3) ?: "",
                        level = c.getString(4) ?: "info",
                        telegramSent = c.getInt(5) == 1,
                        isRead = c.getInt(6) == 1,
                        createdAt = c.getLong(7)
                    )
                )
            }
        }
        return list
    }

    fun getUnreadNotificationsCount(): Int {
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM $TABLE_NOTIFICATIONS WHERE is_read = 0",
            null
        ).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun markAllNotificationsRead(): Int {
        val cv = ContentValues().apply { put("is_read", 1) }
        return writableDatabase.update(TABLE_NOTIFICATIONS, cv, "is_read = 0", null)
    }

    fun clearNotifications(): Int {
        return writableDatabase.delete(TABLE_NOTIFICATIONS, null, null)
    }

    fun getDatabaseDiskUsage(context: Context): Long {
        val baseFile = context.getDatabasePath(DATABASE_NAME)
        var total = 0L
        listOf("", "-wal", "-shm").forEach { suffix ->
            val f = java.io.File(baseFile.absolutePath + suffix)
            if (f.exists() && f.isFile) total += f.length()
        }
        return total
    }

    fun vacuumDatabase(context: Context): Long {
        val before = getDatabaseDiskUsage(context)
        try {
            writableDatabase.execSQL("VACUUM")
        } catch (_: Exception) {}
        val after = getDatabaseDiskUsage(context)
        return (before - after).coerceAtLeast(0L)
    }
}
