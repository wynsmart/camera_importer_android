package com.wynsmart.camera_importer.core

import android.content.Context
import com.wynsmart.camera_importer.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AppLog {

    data class Line(
        val time: String,
        val level: String,
        val message: String,
    )

    private const val MAIN_LOG_MAX_BYTES = 5L * 1024L * 1024L
    private const val RUN_LOG_MAX_BYTES = 64L * 1024L * 1024L
    private const val MEMORY_MAX_LINES = 2000
    private const val KEEP_RUNS = 10

    private val lock = Any()
    private val lines = ArrayDeque<Line>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val fullTimeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    private val stampFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    private var appContext: Context? = null
    private var mainLogFile: File? = null
    private var runDir: File? = null
    private var runLogFile: File? = null

    @Volatile
    var listener: ((Line) -> Unit)? = null

    fun init(context: Context) {
        synchronized(lock) {
            appContext = context.applicationContext
            mainLogFile = File(appContext!!.filesDir, "logs/app.log").also {
                it.parentFile?.mkdirs()
            }
            pruneRuns()
        }
    }

    fun info(message: String) = write("info", message)
    fun step(message: String) = write("step", message)
    fun warn(message: String) = write("warn", message)
    fun error(message: String) = write("error", message)
    fun success(message: String) = write("success", message)

    fun startRun(cameraKey: String, timestamp: String) {
        synchronized(lock) {
            val context = appContext ?: return
            endRunLocked()
            val safeKey = cameraKey.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "camera" }
            val dir = File(context.filesDir, "logs/runs/${timestamp}-${safeKey}")
            dir.mkdirs()
            runDir = dir
            runLogFile = File(dir, "run.log")
            pruneRuns()
            appendRunRaw(
                "run.log",
                "Camera Importer Android ${BuildConfig.VERSION_NAME}\n" +
                    "run=${timestamp} camera=${cameraKey} time=${fullTimeFormat.format(Date())}\n",
            )
        }
    }

    fun endRun() {
        synchronized(lock) { endRunLocked() }
    }

    private fun endRunLocked() {
        runDir = null
        runLogFile = null
    }

    fun appendRaw(name: String, text: String) {
        if (text.isEmpty()) return
        synchronized(lock) { appendRunRaw(name, text) }
    }

    private fun appendRunRaw(name: String, text: String) {
        val dir = runDir ?: return
        val file = File(dir, name)
        runCatching {
            if (file.exists() && file.length() > RUN_LOG_MAX_BYTES) return
            FileOutputStream(file, true).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        }
    }

    fun snapshot(): List<Line> = synchronized(lock) { lines.toList() }

    fun clearView() {
        synchronized(lock) { lines.clear() }
    }

    private fun write(level: String, message: String) {
        val now = Date()
        val line = Line(timeFormat.format(now), level, message)
        val full = "[${fullTimeFormat.format(now)}] [$level] $message\n"
        val target = synchronized(lock) {
            lines.addLast(line)
            while (lines.size > MEMORY_MAX_LINES) lines.removeFirst()
            mainLogFile?.let { logFile ->
                runCatching {
                    if (logFile.length() > MAIN_LOG_MAX_BYTES) rotateMainLog(logFile)
                    FileOutputStream(logFile, true).use { it.write(full.toByteArray(Charsets.UTF_8)) }
                }
            }
            runLogFile?.let { file ->
                runCatching { FileOutputStream(file, true).use { it.write(full.toByteArray(Charsets.UTF_8)) } }
            }
            listener
        }
        target?.invoke(line)
    }

    private fun rotateMainLog(file: File) {
        for (index in 3 downTo 1) {
            val source = File(file.parentFile, "${file.name}.$index")
            val destination = File(file.parentFile, "${file.name}.${index + 1}")
            if (source.exists()) {
                if (index == 3) source.delete()
                else source.renameTo(destination)
            }
        }
        file.renameTo(File(file.parentFile, "${file.name}.1"))
    }

    private fun pruneRuns() {
        val context = appContext ?: return
        val root = File(context.filesDir, "logs/runs")
        val dirs = root.listFiles()?.filter { it.isDirectory } ?: return
        dirs.sortedByDescending { it.name }.drop(KEEP_RUNS).forEach { old ->
            old.deleteRecursively()
        }
    }
}
