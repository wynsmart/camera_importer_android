package com.wynsmart.camera_importer.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

class ImportException(message: String) : Exception(message)

data class SourceEntry(
    val document: DocumentFile,
    val relativePath: String,
    val size: Long,
    val lastModified: Long,
)

data class SourceScan(
    val entries: List<SourceEntry>,
    val totalBytes: Long,
    val hasUnknownSizes: Boolean,
)

object SourceScanner {

    fun persistReadPermission(context: Context, uri: Uri) {
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        } catch (e: Exception) {
            AppLog.warn("无法持久化文件夹读取权限: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun displayName(context: Context, uriString: String): String {
        if (uriString.isBlank()) return ""
        return try {
            DocumentFile.fromTreeUri(context, Uri.parse(uriString))?.name
                ?.takeIf { it.isNotBlank() }
                ?: uriString
        } catch (e: Exception) {
            uriString
        }
    }

    fun scan(
        context: Context,
        treeUriString: String,
        isCancelled: () -> Boolean,
    ): SourceScan {
        if (treeUriString.isBlank()) throw ImportException("尚未选择相机来源文件夹")
        val uri = Uri.parse(treeUriString)
        val root = try {
            DocumentFile.fromTreeUri(context, uri)
        } catch (e: Exception) {
            throw ImportException("无法访问来源文件夹: ${e.message ?: e.javaClass.simpleName}")
        }
        if (root == null || !root.exists() || !root.isDirectory) {
            throw ImportException("来源文件夹不可访问，请重新选择（可能是 SD 卡已拔出或权限丢失）")
        }
        val result = mutableListOf<SourceEntry>()
        var unknown = false
        scanDirectory(root, "", result, isCancelled) { unknown = true }
        if (isCancelled()) throw ImportCancelledException()
        val ordered = result.sortedBy { it.relativePath }
        return SourceScan(
            entries = ordered,
            totalBytes = ordered.sumOf { it.size },
            hasUnknownSizes = unknown,
        )
    }

    private fun scanDirectory(
        directory: DocumentFile,
        prefix: String,
        output: MutableList<SourceEntry>,
        isCancelled: () -> Boolean,
        markUnknownSize: () -> Unit,
    ) {
        val children = directory.listFiles()
        for (child in children) {
            if (isCancelled()) throw ImportCancelledException()
            val name = child.name
            if (name.isNullOrBlank()) continue
            if (name == ".DS_Store" || name.startsWith("._")) continue
            if (child.isDirectory) {
                scanDirectory(child, "$prefix$name/", output, isCancelled, markUnknownSize)
            } else if (child.isFile) {
                val size = child.length().coerceAtLeast(0)
                if (size == 0L) markUnknownSize()
                output.add(
                    SourceEntry(
                        document = child,
                        relativePath = "$prefix$name",
                        size = size,
                        lastModified = child.lastModified(),
                    ),
                )
            }
        }
    }
}

class SnapshotStore(private val context: Context) {

    fun cacheRoot(): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val root = File(base, "camera_importer_cached")
        if (!root.exists() && !root.mkdirs()) {
            throw ImportException("无法创建本地缓存目录: ${root.absolutePath}")
        }
        if (!root.isDirectory) throw ImportException("本地缓存路径不是目录: ${root.absolutePath}")
        return root
    }

    fun cameraDir(cameraKey: String): File = File(cacheRoot(), cameraKey)

    fun snapshot(cameraKey: String, timestamp: String): File =
        File(cameraDir(cameraKey), timestamp)

    fun newTimestamp(cameraKey: String): String {
        val parent = cameraDir(cameraKey)
        parent.mkdirs()
        val format = SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US)
        val calendar = Calendar.getInstance()
        while (true) {
            val candidate = format.format(calendar.time)
            if (!File(parent, candidate).exists()) return candidate
            calendar.add(Calendar.SECOND, 1)
        }
    }

    fun list(cameraKey: String): List<SnapshotInfo> {
        val parent = cameraDir(cameraKey)
        if (!parent.isDirectory) return emptyList()
        val regex = Regex("^\\d{4}-\\d{2}-\\d{2}_\\d{6}$")
        return parent.listFiles()
            ?.filter { it.isDirectory && regex.matches(it.name) }
            ?.map { dir ->
                var count = 0
                var bytes = 0L
                dir.walkTopDown().forEach { file ->
                    if (file.isFile) {
                        count++
                        bytes += file.length()
                    }
                }
                SnapshotInfo(
                    name = dir.name,
                    timestamp = dir.name,
                    path = dir.absolutePath,
                    fileCount = count,
                    totalBytes = bytes,
                )
            }
            ?.sortedByDescending { it.name }
            ?: emptyList()
    }

    fun delete(snapshotPath: String): Boolean {
        val root = cacheRoot().canonicalFile
        val target = File(snapshotPath).canonicalFile
        if (!target.path.startsWith(root.path + File.separator)) {
            throw ImportException("拒绝删除缓存根目录之外的路径")
        }
        if (!target.isDirectory) return false
        return target.deleteRecursively()
    }
}

data class SnapshotInfo(
    val name: String,
    val timestamp: String,
    val path: String,
    val fileCount: Int,
    val totalBytes: Long,
)

class ImportCancelledException : Exception("任务已被取消")

object Format {
    fun size(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var index = -1
        while (value >= 1024.0 && index < units.size - 1) {
            value /= 1024.0
            index++
        }
        return String.format(Locale.US, "%.1f %s", value, units[index])
    }
}
