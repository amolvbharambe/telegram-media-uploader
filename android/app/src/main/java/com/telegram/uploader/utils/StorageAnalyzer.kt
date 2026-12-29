package com.telegram.uploader.utils

import android.content.Context
import android.net.Uri
import com.telegram.uploader.data.db.AppDatabaseHelper
import java.io.File

data class StorageCategoryInfo(
    val key: String,
    val label: String,
    val bytes: Long,
    val count: Int,
    val clearable: Boolean,
    val actionLabel: String = "Clear"
)

data class StorageBreakdownSnapshot(
    val categories: List<StorageCategoryInfo>,
    val reclaimableBytes: Long,
    val totalAppDataBytes: Long,
    val freeDiskBytes: Long
)

object StorageAnalyzer {

    private fun isInside(child: File, parent: File): Boolean {
        return try {
            child.canonicalPath.startsWith(parent.canonicalPath + File.separator) || child.canonicalPath == parent.canonicalPath
        } catch (_: Exception) {
            false
        }
    }

    private fun scanDir(dir: File?, filter: (File) -> Boolean = { true }): Pair<Long, Int> {
        if (dir == null || !dir.exists()) return 0L to 0
        var bytes = 0L
        var count = 0
        dir.walkTopDown().forEach { f ->
            if (f.isFile && filter(f)) {
                bytes += f.length()
                count++
            }
        }
        return bytes to count
    }

    fun analyze(context: Context, dbHelper: AppDatabaseHelper): StorageBreakdownSnapshot {
        val protectedUris = dbHelper.getAllTasks()
            .filter { it.status in setOf("pending", "uploading", "retrying", "paused") }
            .map { it.uriString }
            .toSet()

        val splitsDir = File(context.cacheDir, "splits")
        var splitsReclaimBytes = 0L
        var splitsReclaimCount = 0
        var splitsProtBytes = 0L
        var splitsProtCount = 0
        if (splitsDir.exists()) {
            splitsDir.walkTopDown().forEach { f ->
                if (!f.isFile) return@forEach
                if (Uri.fromFile(f).toString() in protectedUris) {
                    splitsProtBytes += f.length()
                    splitsProtCount++
                } else {
                    splitsReclaimBytes += f.length()
                    splitsReclaimCount++
                }
            }
        }

        var exportBytes = 0L
        var exportCount = 0
        var otherCacheBytes = 0L
        var otherCacheCount = 0
        context.cacheDir.listFiles()?.forEach { entry ->
            when {
                entry.name == "splits" -> Unit
                entry.isDirectory && entry.name.startsWith("export_tmp_") -> {
                    val (b, c) = scanDir(entry)
                    exportBytes += b
                    exportCount += c
                }
                else -> {
                    val (b, c) = if (entry.isDirectory) scanDir(entry) else (entry.length() to 1)
                    otherCacheBytes += b
                    otherCacheCount += c
                }
            }
        }

        val (extCacheBytes, extCacheCount) = scanDir(context.externalCacheDir)
        val reportsDir = File(context.filesDir, "reports")
        val (reportsBytes, reportsCount) = scanDir(reportsDir)
        val dbBytes = dbHelper.getDatabaseDiskUsage(context)
        val tdlibDir = File(context.filesDir, "tdlib")
        val (tdlibBytes, tdlibCount) = scanDir(tdlibDir)
        val prefsDir = File(context.applicationInfo.dataDir, "shared_prefs")
        val (prefsBytes, prefsCount) = scanDir(prefsDir)

        val reclaimable = splitsReclaimBytes + exportBytes + otherCacheBytes + extCacheBytes + reportsBytes
        val totalApp = splitsReclaimBytes + splitsProtBytes + exportBytes + otherCacheBytes + extCacheBytes + reportsBytes + dbBytes + tdlibBytes + prefsBytes

        val freeDisk = try {
            context.filesDir.usableSpace
        } catch (_: Exception) {
            0L
        }

        return StorageBreakdownSnapshot(
            categories = listOf(
                StorageCategoryInfo(
                    key = "splits",
                    label = "Temp Split / Staged Files",
                    bytes = splitsReclaimBytes,
                    count = splitsReclaimCount,
                    clearable = splitsReclaimBytes > 0L
                ),
                StorageCategoryInfo(
                    key = "splits_protected",
                    label = "Active / Paused Uploads (Protected)",
                    bytes = splitsProtBytes,
                    count = splitsProtCount,
                    clearable = false
                ),
                StorageCategoryInfo(
                    key = "export_tmp",
                    label = "1.9 GB Export Temp Buffers",
                    bytes = exportBytes,
                    count = exportCount,
                    clearable = exportBytes > 0L
                ),
                StorageCategoryInfo(
                    key = "other_cache",
                    label = "HTTP / App Temp Cache",
                    bytes = otherCacheBytes,
                    count = otherCacheCount,
                    clearable = otherCacheBytes > 0L
                ),
                StorageCategoryInfo(
                    key = "external_cache",
                    label = "External App Cache",
                    bytes = extCacheBytes,
                    count = extCacheCount,
                    clearable = extCacheBytes > 0L
                ),
                StorageCategoryInfo(
                    key = "reports",
                    label = "Session Reports (.txt/.csv/.json)",
                    bytes = reportsBytes,
                    count = reportsCount,
                    clearable = reportsBytes > 0L
                ),
                StorageCategoryInfo(
                    key = "database",
                    label = "SQLite Database & History",
                    bytes = dbBytes,
                    count = 1,
                    clearable = dbBytes > 0L,
                    actionLabel = "Vacuum DB"
                ),
                StorageCategoryInfo(
                    key = "tdlib",
                    label = "TDLib Encrypted DB & Session (Protected)",
                    bytes = tdlibBytes,
                    count = tdlibCount,
                    clearable = false
                ),
                StorageCategoryInfo(
                    key = "shared_prefs",
                    label = "Encrypted Prefs / Keystore Meta (Protected)",
                    bytes = prefsBytes,
                    count = prefsCount,
                    clearable = false
                )
            ),
            reclaimableBytes = reclaimable,
            totalAppDataBytes = totalApp,
            freeDiskBytes = freeDisk
        )
    }

    private fun deleteFilesPreserving(dir: File?, protectedUris: Set<String>, skipTopNames: Set<String> = emptySet()): Pair<Long, Int> {
        if (dir == null || !dir.exists()) return 0L to 0
        var freed = 0L
        var deleted = 0
        dir.walkBottomUp().forEach { entry ->
            if (entry == dir) return@forEach
            val relTop = entry.relativeToOrNull(dir)?.path?.substringBefore(File.separator).orEmpty()
            if (relTop in skipTopNames) return@forEach
            if (entry.isFile) {
                if (Uri.fromFile(entry).toString() !in protectedUris) {
                    freed += entry.length()
                    if (entry.delete()) deleted++
                }
            } else if (entry.isDirectory && (entry.listFiles()?.isEmpty() == true)) {
                entry.delete()
            }
        }
        return freed to deleted
    }

    fun clearCategory(context: Context, dbHelper: AppDatabaseHelper, category: String): Pair<Long, Int> {
        val protectedUris = dbHelper.getAllTasks()
            .filter { it.status in setOf("pending", "uploading", "retrying", "paused") }
            .map { it.uriString }
            .toSet()

        return when (category) {
            "splits" -> deleteFilesPreserving(File(context.cacheDir, "splits"), protectedUris)
            "export_tmp" -> {
                var freed = 0L
                var deleted = 0
                context.cacheDir.listFiles()?.forEach { child ->
                    if (child.isDirectory && child.name.startsWith("export_tmp_")) {
                        val (b, c) = deleteFilesPreserving(child, emptySet())
                        freed += b
                        deleted += c
                        if (child.listFiles()?.isEmpty() == true) child.delete()
                    }
                }
                freed to deleted
            }
            "other_cache" -> {
                var ef = 0L
                var ed = 0
                context.cacheDir.listFiles()?.forEach { child ->
                    if (child.name == "splits" || (child.isDirectory && child.name.startsWith("export_tmp_"))) {
                        return@forEach
                    }
                    if (child.isFile) {
                        ef += child.length()
                        if (child.delete()) ed++
                    } else if (child.isDirectory && isInside(child, context.cacheDir)) {
                        val (b, c) = deleteFilesPreserving(child, protectedUris)
                        ef += b
                        ed += c
                    }
                }
                ef to ed
            }
            "external_cache" -> deleteFilesPreserving(context.externalCacheDir, protectedUris)
            "reports" -> deleteFilesPreserving(File(context.filesDir, "reports"), emptySet())
            "database" -> dbHelper.vacuumDatabase(context) to 1
            "all_caches" -> sweepAllReclaimableCaches(context, protectedUris)
            else -> 0L to 0
        }
    }

    fun sweepAllReclaimableCaches(context: Context, protectedUris: Set<String>): Pair<Long, Int> {
        val (f1, d1) = deleteFilesPreserving(context.cacheDir, protectedUris)
        val (f2, d2) = deleteFilesPreserving(context.externalCacheDir, protectedUris)
        return (f1 + f2) to (d1 + d2)
    }
}
