package com.wynsmart.camera_importer.core

import android.content.Context
import android.system.Os
import com.wynsmart.camera_importer.data.ConfigStore
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

class RsyncException(
    val exitCode: Int,
    val stderr: String,
    message: String,
) : Exception(message)

data class RsyncProgressUpdate(
    val filePercent: Double?,
    val currentFile: String?,
    val transferredIndex: Int?,
    val remaining: Int?,
    val total: Int?,
)

data class RsyncResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

class RsyncRunner(private val context: Context) {

    companion object {
        private val RETRYABLE_EXIT_CODES = setOf(10, 11, 12, 14, 18, 19, 30, 35)
        private val NETWORK_KEYWORDS = listOf(
            "resource temporarily unavailable",
            "broken pipe",
            "connection reset",
            "connection timed out",
            "operation timed out",
            "timed out",
            "connect timeout",
            "connect refused",
            "connection refused",
            "cannot connect to host",
            "network is unreachable",
            "no route to host",
            "host is down",
            "connection unexpectedly closed",
            "unexpected end of file",
            "io timeout",
        )
        private val NON_RETRYABLE_KEYWORDS = listOf(
            "no space left on device",
            "disk quota exceeded",
            "read-only file system",
            "permission denied",
            "operation not permitted",
            "auth failed",
            "authentication failed",
        )
        private const val OUTPUT_LIMIT = 4 * 1024 * 1024

        fun isNetworkError(stderr: String): Boolean {
            val text = stderr.lowercase()
            if (NON_RETRYABLE_KEYWORDS.any { text.contains(it) }) return false
            return NETWORK_KEYWORDS.any { text.contains(it) }
        }
    }

    @Volatile
    private var cancelled = false

    @Volatile
    private var activeProcess: Process? = null

    val binaryPath: String
        get() = File(context.applicationInfo.nativeLibraryDir, "librsync.so").absolutePath

    fun reset() {
        cancelled = false
        activeProcess = null
    }

    fun cancel() {
        cancelled = true
        activeProcess?.destroyForcibly()
    }

    fun isCancelled(): Boolean = cancelled

    fun version(): String {
        val result = executeRaw(listOf("--version"), collect = true)
        if (result.exitCode != 0) {
            throw RsyncException(result.exitCode, result.stderr, "内置 rsync 无法运行: ${result.stderr.take(300)}")
        }
        return result.stdout.lineSequence().firstOrNull { it.contains("rsync") }
            ?.trim()
            ?: "rsync (unknown version)"
    }

    fun runWithRetry(
        args: List<String>,
        maxAttempts: Int,
        onProgress: (RsyncProgressUpdate) -> Unit = {},
    ): RsyncResult {
        val perFileAttempts = maxAttempts.coerceIn(1, 5)
        var lastFailureFile: String? = null
        var failures = 0
        var attempt = 0

        while (true) {
            if (cancelled) throw ImportCancelledException()
            attempt++
            var currentFile: String? = null
            try {
                val result = executeRaw(args, onProgress = { update ->
                    if (!update.currentFile.isNullOrBlank()) currentFile = update.currentFile
                    onProgress(update)
                })
                if (result.exitCode != 0) {
                    throw RsyncException(
                        result.exitCode,
                        result.stderr,
                        buildErrorMessage(result.exitCode, result.stderr),
                    )
                }
                if (attempt > 1) AppLog.success("重试成功，同步继续完成")
                return result
            } catch (e: ImportCancelledException) {
                throw e
            } catch (e: RsyncException) {
                if (cancelled) throw ImportCancelledException()
                val networkByText = isNetworkError(e.stderr)
                val retryable = e.exitCode in RETRYABLE_EXIT_CODES || networkByText
                val failedFile = currentFile ?: lastFailureFile
                if (failedFile != null && failedFile != lastFailureFile) {
                    failures = 1
                } else {
                    failures++
                }
                lastFailureFile = failedFile
                if (!retryable) {
                    AppLog.error("传输失败且不可重试（退出码 ${e.exitCode}）")
                    throw e
                }
                if (failures >= perFileAttempts) {
                    AppLog.error("${failedFile ?: "传输任务"} 已连续失败 $failures 次，放弃")
                    throw e
                }
                val delayMs = (2000L shl (failures - 1)).coerceAtMost(16000L)
                AppLog.warn(
                    "${failedFile ?: "传输任务"} 第 $failures/$perFileAttempts 次失败" +
                        "（退出码 ${e.exitCode}），${delayMs / 1000}s 后重试，已完成文件会自动跳过",
                )
                sleepInterruptibly(delayMs)
            } catch (e: IOException) {
                throw e
            }
        }
    }

    private fun buildErrorMessage(code: Int, stderr: String): String {
        val detail = stderr.trim().lineSequence().lastOrNull { it.isNotBlank() }?.take(400).orEmpty()
        val reason = when (code) {
            1 -> "语法或用法错误"
            2 -> "协议不兼容"
            3 -> "选择文件/目录时出错"
            4 -> "请求的动作不受支持"
            5 -> "启动连接出错（含鉴权失败）"
            10 -> "socket I/O 错误"
            11 -> "文件 I/O 错误"
            12 -> "rsync 数据流错误"
            14 -> "IPC 错误"
            18 -> "部分文件传输失败"
            19 -> "clone 相关错误"
            23 -> "部分文件未传输（权限等原因）"
            24 -> "部分源文件消失"
            30 -> "数据发送超时"
            35 -> "连接超时"
            else -> "未知错误"
        }
        return "rsync 失败（退出码 $code：$reason）${if (detail.isNotEmpty()) "：$detail" else ""}"
    }

    private fun sleepInterruptibly(millis: Long) {
        var remaining = millis
        while (remaining > 0) {
            if (cancelled) throw ImportCancelledException()
            val step = minOf(200L, remaining)
            try {
                Thread.sleep(step)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw ImportCancelledException()
            }
            remaining -= step
        }
    }

    private fun executeRaw(
        args: List<String>,
        collect: Boolean = true,
        onProgress: (RsyncProgressUpdate) -> Unit = {},
    ): RsyncResult {
        if (cancelled) throw ImportCancelledException()
        val binary = File(binaryPath)
        if (!binary.exists()) {
            throw IOException("找不到内置 rsync: ${binary.absolutePath}")
        }
        if (!binary.canExecute()) {
            throw IOException("内置 rsync 没有执行权限: ${binary.absolutePath}")
        }

        val processBuilder = ProcessBuilder(listOf(binary.absolutePath) + args).apply {
            directory(context.cacheDir)
            environment().keys.removeAll { key ->
                key.startsWith("RSYNC_") || key.startsWith("LD_")
            }
            environment()["HOME"] = context.filesDir.absolutePath
            environment()["TMPDIR"] = context.cacheDir.absolutePath
            environment()["PATH"] = "/system/bin:/system/xbin"
            environment()["LANG"] = "C"
            environment()["LC_ALL"] = "C"
            redirectErrorStream(false)
        }

        val process = try {
            processBuilder.start()
        } catch (e: IOException) {
            throw IOException("无法启动内置 rsync: ${e.message}", e)
        }
        activeProcess = process

        val stdout = OutputCollector(if (collect) OUTPUT_LIMIT else 256 * 1024)
        val stderr = OutputCollector(OUTPUT_LIMIT)
        val parser = RsyncParser(onProgress)

        val outThread = Thread {
            readStream(process.inputStream, stdout) { line -> parser.accept(line) }
        }.apply {
            name = "rsync-stdout"
            isDaemon = true
            start()
        }
        val errThread = Thread {
            readStream(process.errorStream, stderr) { }
        }.apply {
            name = "rsync-stderr"
            isDaemon = true
            start()
        }

        val exitCode = try {
            process.waitFor()
        } catch (e: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            throw ImportCancelledException()
        } finally {
            if (activeProcess === process) activeProcess = null
        }
        outThread.join()
        errThread.join()

        if (cancelled) throw ImportCancelledException()

        return RsyncResult(
            exitCode = exitCode,
            stdout = stdout.text,
            stderr = stderr.text,
        )
    }

    private fun readStream(input: InputStream, collector: OutputCollector, onLine: (String) -> Unit) {
        val reader = BufferedReader(InputStreamReader(input, Charsets.UTF_8), 8192)
        val line = StringBuilder()
        try {
            while (true) {
                val value = reader.read()
                if (value < 0) break
                val char = value.toChar()
                if (char == '\r' || char == '\n') {
                    if (line.isNotEmpty()) {
                        val text = line.toString()
                        collector.append(text)
                        collector.append("\n")
                        onLine(text)
                        line.setLength(0)
                    }
                } else {
                    line.append(char)
                }
            }
            if (line.isNotEmpty()) {
                val text = line.toString()
                collector.append(text)
                collector.append("\n")
                onLine(text)
            }
        } catch (e: IOException) {
            // 进程被取消或退出时读取流失败是正常现象
        } finally {
            runCatching { reader.close() }
        }
    }

    private class OutputCollector(private val limit: Int) {
        private val builder = StringBuilder()
        private var truncated = false

        @Synchronized
        fun append(text: String) {
            if (builder.length + text.length <= limit) {
                builder.append(text)
            } else {
                truncated = true
                val room = (limit - builder.length).coerceAtLeast(0)
                if (room > 0) builder.append(text, 0, room)
            }
        }

        @get:Synchronized
        val text: String
            get() = if (truncated) builder.toString() + "\n[输出已截断]" else builder.toString()
    }

    private class RsyncParser(private val onProgress: (RsyncProgressUpdate) -> Unit) {
        private val progressRegex = Regex(
            """^\s*([\d,]+)\s+(\d+(?:\.\d+)?)%\s+(\S+)\s+(\d+:\d+:\d+)(?:\s+\((.*)\))?\s*$""",
        )
        private val counterRegex = Regex("""(?:xfr|ir)#(\d+)""")
        private val checkRegex = Regex("""to-chk=(\d+)/(\d+)""")
        private var currentFile: String? = null

        fun accept(line: String) {
            val progress = progressRegex.matchEntire(line)
            if (progress != null) {
                val percent = progress.groupValues[2].toDoubleOrNull()
                val rest = progress.groupValues[5]
                val counters = counterRegex.find(line)
                val remaining = checkRegex.find(rest.ifEmpty { line })
                val total = remaining?.groupValues?.getOrNull(2)?.toIntOrNull()
                val left = remaining?.groupValues?.getOrNull(1)?.toIntOrNull()
                onProgress(
                    RsyncProgressUpdate(
                        filePercent = percent,
                        currentFile = currentFile,
                        transferredIndex = counters?.groupValues?.getOrNull(1)?.toIntOrNull(),
                        remaining = left,
                        total = total,
                    ),
                )
                return
            }
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return
            if (trimmed.startsWith("sending incremental file list") ||
                trimmed.startsWith("receiving incremental file list") ||
                trimmed.startsWith("created directory") ||
                trimmed.startsWith("Number of files") ||
                trimmed.startsWith("Number of created files") ||
                trimmed.startsWith("Number of deleted files") ||
                trimmed.startsWith("Number of regular files transferred") ||
                trimmed.startsWith("Total file size") ||
                trimmed.startsWith("Total transferred file size") ||
                trimmed.startsWith("Literal data") ||
                trimmed.startsWith("Matched data") ||
                trimmed.startsWith("File list size") ||
                trimmed.startsWith("File list generation time") ||
                trimmed.startsWith("File list transfer time") ||
                trimmed.startsWith("Total bytes sent") ||
                trimmed.startsWith("Total bytes received") ||
                trimmed.startsWith("sent ") ||
                trimmed.startsWith("total size is") ||
                trimmed.startsWith("speedup is") ||
                trimmed.startsWith("rsync error:") ||
                trimmed.startsWith("rsync warning:") ||
                trimmed.startsWith("rsync:")
            ) {
                return
            }
            if (trimmed.firstOrNull() == '>' || trimmed.firstOrNull() == '<') return
            if (trimmed.length <= 1024) currentFile = trimmed
        }
    }
}

data class RsyncUrl(
    val raw: String,
    val user: String?,
    val host: String,
    val port: Int,
    val module: String,
) {
    fun authUrl(): String {
        val userPart = if (user.isNullOrEmpty()) "" else "$user@"
        return "rsync://$userPart$host:$port/$module"
    }
}

object NasService {

    fun parseUrl(raw: String): RsyncUrl? {
        val value = raw.trim()
        if (!value.startsWith("rsync://")) return null
        var rest = value.removePrefix("rsync://")
        var user: String? = null
        val at = rest.indexOf('@')
        if (at >= 0) {
            user = rest.substring(0, at)
            rest = rest.substring(at + 1)
        }
        val slash = rest.indexOf('/')
        if (slash < 0) return null
        val hostPort = rest.substring(0, slash)
        val path = rest.substring(slash + 1)
        if (hostPort.isEmpty() || path.isEmpty()) return null
        var host = hostPort
        var port = 873
        val colon = hostPort.lastIndexOf(':')
        if (colon > 0 && !hostPort.endsWith("]")) {
            val candidate = hostPort.substring(colon + 1)
            if (candidate.toIntOrNull()?.let { it in 1..65535 } == true) {
                host = hostPort.substring(0, colon)
                port = candidate.toInt()
            } else {
                return null
            }
        }
        if (host.isEmpty()) return null
        val module = path.substringBefore('/')
        if (module.isEmpty()) return null
        return RsyncUrl(value, user, host, port, module)
    }

    fun destinationUrl(base: String, cameraKey: String, timestamp: String): String {
        if (!ConfigStore.KEY_PATTERN.matches(cameraKey)) {
            throw ImportException("相机 Key 只能包含字母、数字、点、下划线和短横线: $cameraKey")
        }
        if (!Regex("^\\d{4}-\\d{2}-\\d{2}_\\d{6}$").matches(timestamp)) {
            throw ImportException("快照时间格式不正确: $timestamp")
        }
        val cleaned = base.trim().trimEnd('/')
        if (cleaned.isEmpty()) throw ImportException("尚未配置 NAS 地址")
        return "$cleaned/$cameraKey/$timestamp"
    }

    fun passwordFile(context: Context, password: String): File? {
        val dir = File(context.filesDir, "secrets").apply { mkdirs() }
        val file = File(dir, "rsync.pass")
        if (password.isEmpty()) {
            file.delete()
            return null
        }
        file.writeText(password + "\n", Charsets.UTF_8)
        try {
            Os.chmod(file.absolutePath, 384) // 0600
        } catch (e: Exception) {
            AppLog.warn("无法将 rsync 密码文件权限设为 0600: ${e.message}")
        }
        return file
    }

    data class CheckResult(
        val ok: Boolean,
        val message: String,
    )

    private fun tcpCheck(host: String, port: Int, timeoutMs: Int): Pair<Boolean, String> {
        return try {
            val start = System.nanoTime()
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
            }
            val elapsed = (System.nanoTime() - start) / 1_000_000
            true to "TCP $host:$port 可达（$elapsed ms）"
        } catch (e: Exception) {
            false to "TCP $host:$port 不可达: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    fun check(context: Context, config: com.wynsmart.camera_importer.data.AppConfig): CheckResult {
        val parsed = parseUrl(config.nasRsyncUrl)
            ?: return CheckResult(false, "NAS 地址格式不正确，应类似 rsync://user@host:873/module/path")
        val passwordFile = passwordFile(context, config.nasPassword)
        val (reachable, tcpMessage) = tcpCheck(parsed.host, parsed.port, 5000)
        if (!reachable) return CheckResult(false, tcpMessage)
        val runner = RsyncRunner(context)
        val args = mutableListOf(
            "--list-only",
            "-4",
            "--timeout=10",
            "--contimeout=10",
        )
        passwordFile?.let { args.add("--password-file=${it.absolutePath}") }
        args.add(parsed.authUrl())
        return try {
            val result = runner.runWithRetry(args, 1)
            if (result.exitCode == 0) {
                val count = result.stdout.lineSequence().count { it.isNotBlank() }
                CheckResult(true, "$tcpMessage\n认证通过，模块 ${parsed.module} 可见（$count 项）")
            } else {
                val detail = result.stderr.trim().take(500)
                CheckResult(false, "$tcpMessage\n认证失败（退出码 ${result.exitCode}）：$detail")
            }
        } catch (e: Exception) {
            val detail = e.message ?: e.javaClass.simpleName
            val lower = detail.lowercase()
            val suggestion = when {
                lower.contains("auth failed") || lower.contains("authentication failed") -> "请检查用户名和密码"
                lower.contains("unknown module") -> "请检查 NAS 地址中的模块名"
                lower.contains("strict mode") || lower.contains("ignoring password file") -> "NAS 拒绝了密码文件，请检查 daemon 配置"
                lower.contains("refused") -> "请检查 NAS 地址与端口"
                else -> "请检查 NAS 地址、端口、密码和 daemon 模块"
            }
            CheckResult(false, "$tcpMessage\n${detail}\n$suggestion")
        }
    }
}
