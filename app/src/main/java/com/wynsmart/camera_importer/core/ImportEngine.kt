package com.wynsmart.camera_importer.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import com.wynsmart.camera_importer.data.AppConfig
import com.wynsmart.camera_importer.data.ConfigStore
import com.wynsmart.camera_importer.data.PostProcessConfig
import java.io.File
import java.io.FileOutputStream
import java.util.Date
import java.util.Locale
import java.text.SimpleDateFormat
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

enum class ImportMode { FULL, DIRECT }

data class ImportProgress(
    val stageNum: Int,
    val totalStages: Int,
    val stage: String,
    val message: String,
    val overallPercent: Double? = null,
    val filePercent: Double? = null,
    val currentFile: String? = null,
    val doneFiles: Int? = null,
    val totalFiles: Int? = null,
)

data class ImportFinished(
    val success: Boolean,
    val message: String,
    val cancelled: Boolean = false,
    val snapshotName: String? = null,
)

class ImportEngine(private val context: Context) {

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val store = SnapshotStore(context)
    private val runner = RsyncRunner(context)
    private val running = AtomicBoolean(false)

    @Volatile
    private var cancelled = false

    var onProgress: ((ImportProgress) -> Unit)? = null
    var onFinished: ((ImportFinished) -> Unit)? = null

    val isRunning: Boolean get() = running.get()

    fun start(
        config: AppConfig,
        cameraKey: String,
        mode: ImportMode,
        snapshotName: String?,
        dryRun: Boolean,
    ) {
        if (!running.compareAndSet(false, true)) {
            mainHandler.post {
                onFinished?.invoke(ImportFinished(false, "已有导入任务正在运行"))
            }
            return
        }
        cancelled = false
        executor.execute {
            var snapshot: String? = null
            var success = false
            var message = ""
            var wasCancelled = false
            AppLog.startRun(
                cameraKey,
                SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()),
            )
            try {
                snapshot = execute(config, cameraKey, mode, snapshotName, dryRun)
                success = true
                message = "导入完成"
            } catch (e: ImportCancelledException) {
                wasCancelled = true
                message = "任务已取消"
                AppLog.warn("任务已被用户取消")
            } catch (e: Exception) {
                message = e.message ?: e.javaClass.simpleName
                AppLog.error("导入失败: $message")
            } finally {
                runner.reset()
                AppLog.endRun()
                running.set(false)
                val finalSnapshot = snapshot
                mainHandler.post {
                    onFinished?.invoke(
                        ImportFinished(success, message, wasCancelled, finalSnapshot),
                    )
                }
            }
        }
    }

    fun cancel() {
        cancelled = true
        runner.cancel()
    }

    fun shutdown() {
        cancel()
        executor.shutdown()
    }

    private fun execute(
        config: AppConfig,
        cameraKey: String,
        mode: ImportMode,
        snapshotName: String?,
        dryRun: Boolean,
    ): String {
        runner.reset()
        val camera = config.cameras[cameraKey]
            ?: throw ImportException("未找到相机配置: $cameraKey")
        val directoryKey = config.directoryKey(cameraKey)
        if (!ConfigStore.KEY_PATTERN.matches(directoryKey)) {
            throw ImportException("相机 Key 只能包含字母、数字、点、下划线和短横线: $directoryKey")
        }
        val totalStages = if (mode == ImportMode.FULL) 5 else 3
        val cacheRoot = store.cacheRoot()
        var stage = 1

        emit(stage, totalStages, "验证环境", "验证配置与路径…")
        AppLog.step("=== 第 1 阶段: 验证配置与路径 ===")

        if (mode == ImportMode.FULL && camera.sourceUri.isBlank()) {
            throw ImportException("相机「${camera.label}」尚未选择来源文件夹")
        }
        if (!dryRun) {
            if (NasService.parseUrl(config.nasRsyncUrl) == null) {
                throw ImportException("NAS 地址格式不正确，请先在设置页填写 rsync:// 地址")
            }
            try {
                val version = runner.version()
                AppLog.info("内置 rsync: $version")
            } catch (e: Exception) {
                throw ImportException("内置 rsync 不可用: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        AppLog.success("本地缓存路径正常: ${cacheRoot.absolutePath}")

        val timestamp: String
        val finalSnapshotDir: File
        if (mode == ImportMode.FULL) {
            timestamp = store.newTimestamp(directoryKey)
            finalSnapshotDir = store.snapshot(directoryKey, timestamp)
        } else {
            timestamp = snapshotName?.trim().orEmpty()
            if (!Regex("^\\d{4}-\\d{2}-\\d{2}_\\d{6}$").matches(timestamp)) {
                throw ImportException("请选择要直传的缓存快照")
            }
            finalSnapshotDir = store.snapshot(directoryKey, timestamp)
            if (!finalSnapshotDir.isDirectory) {
                throw ImportException("缓存快照不存在: ${finalSnapshotDir.absolutePath}")
            }
            val existingFiles = countFiles(finalSnapshotDir)
            if (existingFiles == 0) throw ImportException("缓存快照为空，无法直传")
            AppLog.info("使用已有缓存快照: ${finalSnapshotDir.absolutePath}（$existingFiles 个文件）")
        }
        AppLog.info("相机: ${camera.label}（key=${directoryKey}）")

        if (dryRun) {
            AppLog.info("[DRY RUN 预演] 不写入本地缓存，也不向 NAS 发送文件")
        } else {
            val parsed = NasService.parseUrl(config.nasRsyncUrl)
            if (parsed != null) {
                AppLog.info("NAS: ${config.nasRsyncUrl.trimEnd('/')}/$directoryKey/$timestamp")
            }
        }
        AppLog.success("配置与环境检查全部通过！")
        stage++

        var finalSnapshotName: String
        if (mode == ImportMode.FULL) {
            emit(stage, totalStages, "相机 → 本地缓存", "正在扫描来源文件夹…")
            AppLog.step("=== 第 $stage 阶段: 相机 -> 本地缓存 ===")
            val scan = SourceScanner.scan(context, camera.sourceUri) { cancelled }
            if (scan.entries.isEmpty()) {
                throw ImportException("来源文件夹中没有可导入的文件")
            }
            AppLog.info(
                "发现 ${scan.entries.size} 个文件，总计 ${Format.size(scan.totalBytes)}" +
                    if (scan.hasUnknownSizes) "（部分文件大小未知）" else "",
            )

            if (dryRun) {
                AppLog.info(
                    "[DRY RUN 预演] 将复制 ${scan.entries.size} 个文件（${Format.size(scan.totalBytes)}）到缓存，未实际写入",
                )
            } else {
                cleanupStaging(store.cameraDir(directoryKey))
                val available = StatFs(cacheRoot.absolutePath).availableBytes
                if (!scan.hasUnknownSizes && scan.totalBytes > available) {
                    throw ImportException(
                        "缓存空间不足：需要 ${Format.size(scan.totalBytes)}，可用 ${Format.size(available)}",
                    )
                }
                val stagingDir = File(store.cameraDir(directoryKey), ".${timestamp}.part")
                stagingDir.mkdirs()
                try {
                    copyFiles(scan, stagingDir, stage, totalStages)
                    verifyLocalCopy(scan, stagingDir)
                    if (!stagingDir.renameTo(finalSnapshotDir)) {
                        throw ImportException("无法将缓存临时目录重命名为快照目录: ${finalSnapshotDir.absolutePath}")
                    }
                } catch (e: Exception) {
                    stagingDir.deleteRecursively()
                    throw e
                }
                AppLog.success("相机至本地缓存同步完成！")
            }

            stage++
            emit(stage, totalStages, "缓存后处理", "正在处理重命名规则…")
            AppLog.step("=== 第 $stage 阶段: 缓存后处理 ===")
            if (dryRun) {
                planPostProcess(scan.entries, camera.postProcess)
                AppLog.info("[DRY RUN 预演] 后处理规则已预演，未实际重命名")
            } else {
                applyPostProcess(finalSnapshotDir, camera.postProcess)
            }
            finalSnapshotName = timestamp

            stage++
            if (dryRun) {
                emit(stage, totalStages, "本地缓存 → NAS", "预演模式，跳过 NAS 同步")
                AppLog.info("[DRY RUN 预演] 模拟同步至 NAS 及校验（不发送文件）")
                emit(stage + 1, totalStages, "NAS 数据比对校验", "预演模式，跳过 NAS 校验")
            } else {
                syncToNasAndVerify(
                    config,
                    directoryKey,
                    timestamp,
                    finalSnapshotDir,
                    stage,
                    totalStages,
                )
            }
        } else {
            finalSnapshotName = timestamp
            stage = 2
            if (dryRun) {
                emit(stage, totalStages, "本地缓存 → NAS", "预演模式，跳过 NAS 同步")
                AppLog.info("[DRY RUN 预演] 模拟同步至 NAS 及校验（不发送文件）")
                emit(stage + 1, totalStages, "NAS 数据比对校验", "预演模式，跳过 NAS 校验")
            } else {
                syncToNasAndVerify(
                    config,
                    directoryKey,
                    timestamp,
                    finalSnapshotDir,
                    stage,
                    totalStages,
                )
            }
        }

        emit(totalStages, totalStages, "完成", "导入完成", overallPercent = 100.0)
        AppLog.success("🎉 导入全流程顺利完成！")
        return finalSnapshotName
    }

    private fun emit(
        stageNum: Int,
        totalStages: Int,
        stage: String,
        message: String,
        overallPercent: Double? = null,
        filePercent: Double? = null,
        currentFile: String? = null,
        doneFiles: Int? = null,
        totalFiles: Int? = null,
    ) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            onProgress?.invoke(
                ImportProgress(
                    stageNum, totalStages, stage, message, overallPercent,
                    filePercent, currentFile, doneFiles, totalFiles,
                ),
            )
        } else {
            mainHandler.post {
                onProgress?.invoke(
                    ImportProgress(
                        stageNum, totalStages, stage, message, overallPercent,
                        filePercent, currentFile, doneFiles, totalFiles,
                    ),
                )
            }
        }
    }

    private fun cleanupStaging(cameraDir: File) {
        cameraDir.listFiles()
            ?.filter { it.isDirectory && it.name.startsWith(".") && it.name.endsWith(".part") }
            ?.forEach { stale ->
                AppLog.info("清理未完成的缓存临时目录: ${stale.name}")
                stale.deleteRecursively()
            }
    }

    private fun copyFiles(
        scan: SourceScan,
        stagingDir: File,
        stageNum: Int,
        totalStages: Int,
    ) {
        val totalBytes = scan.totalBytes
        var bytesDone = 0L
        val start = SystemClock.elapsedRealtime()
        var lastReport = 0L
        val totalFiles = scan.entries.size
        val stagingCanonical = stagingDir.canonicalFile

        scan.entries.forEachIndexed { index, entry ->
            if (cancelled) throw ImportCancelledException()
            val target = File(stagingDir, entry.relativePath).canonicalFile
            if (!target.path.startsWith(stagingCanonical.path + File.separator)) {
                throw ImportException("来源文件路径不安全: ${entry.relativePath}")
            }
            target.parentFile?.mkdirs()
            val temp = File(target.parentFile, ".${target.name}.part")
            temp.delete()
            var fileBytes = 0L
            try {
                val input = context.contentResolver.openInputStream(entry.document.uri)
                    ?: throw ImportException("无法打开来源文件: ${entry.relativePath}")
                input.use { source ->
                    FileOutputStream(temp).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (cancelled) throw ImportCancelledException()
                            val count = source.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            fileBytes += count
                            bytesDone += count
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastReport >= 120 || (entry.size > 0 && fileBytes >= entry.size)) {
                                lastReport = now
                                emitCopyProgress(
                                    stageNum, totalStages, entry, index, totalFiles,
                                    bytesDone, totalBytes, fileBytes, scan.hasUnknownSizes,
                                )
                            }
                        }
                    }
                }
                if (entry.lastModified > 0) temp.setLastModified(entry.lastModified)
                if (entry.size > 0 && fileBytes != entry.size) {
                    throw ImportException(
                        "文件复制大小不一致: ${entry.relativePath}（期望 ${entry.size}，实际 $fileBytes）",
                    )
                }
                if (!temp.renameTo(target)) {
                    throw ImportException("无法写入缓存文件: ${entry.relativePath}")
                }
                emitCopyProgress(
                    stageNum, totalStages, entry, index + 1, totalFiles,
                    bytesDone, totalBytes, fileBytes, scan.hasUnknownSizes,
                )
            } catch (e: Exception) {
                temp.delete()
                throw e
            }
        }
        val elapsed = ((SystemClock.elapsedRealtime() - start) / 1000.0).coerceAtLeast(0.1)
        AppLog.info(
            "缓存复制完成: $totalFiles 个文件，${Format.size(totalBytes)}，" +
                "${Format.size(bytesDone)}（${String.format(java.util.Locale.US, "%.1f", bytesDone / elapsed / 1024 / 1024)} MB/s）",
        )
    }

    private fun emitCopyProgress(
        stageNum: Int,
        totalStages: Int,
        entry: SourceEntry,
        doneFiles: Int,
        totalFiles: Int,
        bytesDone: Long,
        totalBytes: Long,
        fileBytes: Long,
        unknownSizes: Boolean,
    ) {
        val overall = when {
            totalBytes > 0 -> bytesDone * 100.0 / totalBytes
            else -> doneFiles * 100.0 / totalFiles
        }.coerceIn(0.0, 100.0)
        val filePercent = if (entry.size > 0) {
            (fileBytes * 100.0 / entry.size).coerceIn(0.0, 100.0)
        } else {
            null
        }
        emit(
            stageNum,
            totalStages,
            "相机 → 本地缓存",
            if (unknownSizes) "正在复制（部分文件大小未知）" else "正在复制到本地缓存…",
            overallPercent = overall,
            filePercent = filePercent,
            currentFile = entry.relativePath,
            doneFiles = doneFiles,
            totalFiles = totalFiles,
        )
    }

    private fun verifyLocalCopy(scan: SourceScan, stagingDir: File) {
        val copied = stagingDir.walkTopDown().filter { it.isFile && !it.name.endsWith(".part") }.toList()
        if (copied.size != scan.entries.size) {
            throw ImportException("本地缓存文件数量不一致：期望 ${scan.entries.size}，实际 ${copied.size}")
        }
        if (!scan.hasUnknownSizes) {
            val copiedBytes = copied.sumOf { it.length() }
            if (copiedBytes != scan.totalBytes) {
                throw ImportException(
                    "本地缓存大小不一致：期望 ${Format.size(scan.totalBytes)}，实际 ${Format.size(copiedBytes)}",
                )
            }
        }
        AppLog.success("本地缓存校验通过: ${copied.size} 个文件")
    }

    private fun planPostProcess(entries: List<SourceEntry>, rules: PostProcessConfig) {
        var renames = 0
        var skipped = 0
        for (entry in entries) {
            val path = "/${entry.relativePath}"
            if (rules.skipFolders.any { path.contains(it) }) {
                skipped++
                continue
            }
            val name = entry.relativePath.substringAfterLast('/')
            for ((from, to) in rules.renameExtensions) {
                if (name.endsWith(from)) {
                    if (from.isNotEmpty()) {
                        AppLog.info("[DRY RUN 预演] 计划重命名: $name -> $name$to")
                        renames++
                    }
                    break
                }
            }
        }
        AppLog.info("[DRY RUN 预演] 后处理完成，计划重命名 $renames 个文件，跳过 $skipped 个文件")
    }

    private fun applyPostProcess(snapshotDir: File, rules: PostProcessConfig) {
        AppLog.info("开始对缓存目录执行后处理: ${snapshotDir.absolutePath}")
        var renamed = 0
        var skipped = 0
        val files = snapshotDir.walkTopDown()
            .filter { file ->
                file.isFile && file.relativeTo(snapshotDir).path.split(File.separatorChar).none { it.startsWith(".") }
            }
            .toList()
        for (file in files) {
            if (cancelled) throw ImportCancelledException()
            val relative = file.relativeTo(snapshotDir).path.replace(File.separatorChar, '/')
            val path = "/$relative"
            if (rules.skipFolders.any { path.contains(it) }) {
                AppLog.info("跳过匹配目录的文件: $relative")
                skipped++
                continue
            }
            val name = file.name
            for ((from, to) in rules.renameExtensions) {
                if (name.endsWith(from)) {
                    val newName = name + to
                    val target = File(file.parentFile, newName)
                    if (target.exists()) {
                        AppLog.warn("目标文件已存在，跳过重命名: ${target.absolutePath}")
                        break
                    }
                    if (!file.renameTo(target)) {
                        throw ImportException("重命名失败: $relative -> $newName")
                    }
                    AppLog.info("已重命名: $name -> $newName")
                    renamed++
                    break
                }
            }
        }
        AppLog.success("后处理完成，已重命名 $renamed 个文件，跳过 $skipped 个文件")
    }

    private fun syncToNasAndVerify(
        config: AppConfig,
        directoryKey: String,
        timestamp: String,
        snapshotDir: File,
        syncStage: Int,
        totalStages: Int,
    ) {
        val destination = NasService.destinationUrl(config.nasRsyncUrl, directoryKey, timestamp)
        val passwordFile = NasService.passwordFile(context, config.nasPassword)
        val sourceArg = snapshotDir.absolutePath.trimEnd('/') + "/"
        val destinationArg = destination.trimEnd('/') + "/"

        emit(syncStage, totalStages, "本地缓存 → NAS", "正在同步到 NAS…")
        AppLog.step("=== 第 $syncStage 阶段: 本地缓存 -> NAS ===")
        AppLog.info("本地缓存: ${snapshotDir.absolutePath}")
        AppLog.info("NAS 地址: $destination")

        val syncArgs = mutableListOf(
            "-4", "-a", "--mkpath", "--no-owner", "--no-group", "--no-perms",
            "-vh", "--progress", "--stats",
            "--exclude", ".DS_Store",
            "--exclude", "._*",
        )
        if (config.rsyncTimeoutSec > 0) syncArgs.add("--timeout=${config.rsyncTimeoutSec}")
        if (config.rsyncContimeoutSec > 0) syncArgs.add("--contimeout=${config.rsyncContimeoutSec}")
        passwordFile?.let { syncArgs.add("--password-file=${it.absolutePath}") }
        syncArgs.add(sourceArg)
        syncArgs.add(destinationArg)
        AppLog.info("执行 rsync: ${syncArgs.joinToString(" ")}")

        val syncResult = try {
            runner.runWithRetry(syncArgs, config.retryCount) { update ->
                val overall = if (update.total != null && update.total > 0 && update.remaining != null) {
                    ((update.total - update.remaining) * 100.0 / update.total).coerceIn(0.0, 100.0)
                } else {
                    null
                }
                emit(
                    syncStage,
                    totalStages,
                    "本地缓存 → NAS",
                    "正在同步到 NAS…",
                    overallPercent = overall,
                    filePercent = update.filePercent,
                    currentFile = update.currentFile,
                )
            }
        } catch (e: ImportCancelledException) {
            throw e
        } catch (e: Exception) {
            AppLog.warn("NAS 同步中断。网络恢复后可在导入页选择「使用已有缓存快照」直传 ${timestamp} 续传，已完成文件会自动跳过。")
            throw e
        }

        AppLog.appendRaw(
            "rsync.stdout.log",
            "\n===== [${Date()}] sync ${syncArgs.joinToString(" ")} =====\n${syncResult.stdout}",
        )
        AppLog.appendRaw(
            "rsync.stderr.log",
            "\n===== [${Date()}] sync ${syncArgs.joinToString(" ")} =====\n${syncResult.stderr}",
        )
        logStats(syncResult.stdout)
        AppLog.success("本地缓存同步至 NAS 完成！")

        val verifyStage = syncStage + 1
        emit(verifyStage, totalStages, "NAS 数据比对校验", "正在比对 NAS 文件大小…")
        AppLog.step("=== 第 $verifyStage 阶段: NAS 数据比对校验 ===")

        val verifyArgs = mutableListOf(
            "-4", "-a", "-n", "-i", "--size-only",
            "--exclude", ".DS_Store",
            "--exclude", "._*",
        )
        if (config.rsyncTimeoutSec > 0) verifyArgs.add("--timeout=${config.rsyncTimeoutSec}")
        if (config.rsyncContimeoutSec > 0) verifyArgs.add("--contimeout=${config.rsyncContimeoutSec}")
        passwordFile?.let { verifyArgs.add("--password-file=${it.absolutePath}") }
        verifyArgs.add(sourceArg)
        verifyArgs.add(destinationArg)
        AppLog.info("执行 rsync 校验: ${verifyArgs.joinToString(" ")}")

        val verifyResult = try {
            runner.runWithRetry(verifyArgs, minOf(2, config.retryCount))
        } catch (e: ImportCancelledException) {
            throw e
        } catch (e: Exception) {
            AppLog.warn("NAS 校验中断。网络恢复后可在导入页选择「使用已有缓存快照」直传 ${timestamp} 继续校验。")
            throw e
        }
        AppLog.appendRaw(
            "rsync.stdout.log",
            "\n===== [${Date()}] verify ${verifyArgs.joinToString(" ")} =====\n${verifyResult.stdout}",
        )
        AppLog.appendRaw(
            "rsync.stderr.log",
            "\n===== [${Date()}] verify ${verifyArgs.joinToString(" ")} =====\n${verifyResult.stderr}",
        )
        val mismatches = parseMismatches(verifyResult.stdout)
        if (mismatches.isNotEmpty()) {
            val message = "校验失败: 发现 ${mismatches.size} 个文件在 NAS 上不匹配！"
            AppLog.error(message)
            mismatches.forEach { AppLog.error("差异文件: $it") }
            throw ImportException(message)
        }
        AppLog.success("NAS 比对校验通过: 所有文件大小一致！")
    }

    private fun logStats(stdout: String) {
        for (line in stdout.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith("Number of files:") ||
                trimmed.startsWith("Number of regular files transferred:") ||
                trimmed.startsWith("Total file size:") ||
                trimmed.startsWith("Total transferred file size:") ||
                trimmed.startsWith("sent ") ||
                trimmed.startsWith("total size is")
            ) {
                AppLog.info("rsync: $trimmed")
            }
        }
    }

    private fun parseMismatches(stdout: String): List<String> {
        val result = mutableListOf<String>()
        for (line in stdout.lineSequence()) {
            if (line.length < 3) continue
            if (line[0] != '<' && line[0] != '>') continue
            if (line[1] != 'f') continue
            val parts = line.split(" ", limit = 2)
            if (parts.size == 2) result.add(parts[1].trimStart())
        }
        return result
    }

    private fun countFiles(dir: File): Int =
        dir.walkTopDown().count { it.isFile }
}
