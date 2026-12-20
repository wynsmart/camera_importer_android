package com.wynsmart.camera_importer.core

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.wynsmart.camera_importer.BuildConfig
import com.wynsmart.camera_importer.InstallResultReceiver
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

data class UpdateState(
    val status: String = "尚未检查更新",
    val progress: Int? = null,
    val progressVisible: Boolean = false,
    val installReady: Boolean = false,
    val updateVersion: String? = null,
    val busy: Boolean = false,
)

private data class ReleaseInfo(
    val version: String,
    val apkName: String,
    val apkUrl: String,
    val shaUrl: String,
)

class UpdateManager(private val activity: Activity) {

    companion object {
        private const val REPO = "wynsmart/camera_importer_android"
        private const val API_LATEST = "https://api.github.com/repos/$REPO/releases/latest"
        private const val USER_AGENT = "CameraImporter-Android"
    }

    private val appContext = activity.applicationContext
    private val executor = Executors.newSingleThreadExecutor()
    private var pendingApk: File? = null
    private var busy = false

    private var state = UpdateState()

    var listener: ((UpdateState) -> Unit)? = null

    fun currentState(): UpdateState = state

    fun checkForUpdate() {
        if (busy) return
        busy = true
        pendingApk = null
        publish(
            UpdateState(
                status = "正在检查更新…",
                progress = null,
                progressVisible = false,
                installReady = false,
                busy = true,
            ),
        )
        executor.execute {
            try {
                val release = fetchLatestRelease()
                if (release == null) {
                    busy = false
                    publish(UpdateState(status = "尚未发布任何 Release", installReady = false))
                    return@execute
                }
                if (compareVersions(release.version, BuildConfig.VERSION_NAME) <= 0) {
                    busy = false
                    publish(
                        UpdateState(
                            status = "已是最新版本 v${BuildConfig.VERSION_NAME}",
                            installReady = false,
                        ),
                    )
                    return@execute
                }
                publish(
                    UpdateState(
                        status = "发现新版本 v${release.version}，正在下载…",
                        progress = 0,
                        progressVisible = true,
                        updateVersion = release.version,
                        busy = true,
                    ),
                )
                val apk = downloadAndVerify(release) { percent ->
                    publish(
                        UpdateState(
                            status = "发现新版本 v${release.version}，正在下载…",
                            progress = percent,
                            progressVisible = true,
                            updateVersion = release.version,
                            busy = true,
                        ),
                    )
                }
                pendingApk = apk
                busy = false
                publish(
                    UpdateState(
                        status = "v${release.version} 已下载并通过 SHA256 校验，点击「安装更新」",
                        progress = 100,
                        progressVisible = true,
                        installReady = true,
                        updateVersion = release.version,
                        busy = false,
                    ),
                )
            } catch (e: Exception) {
                busy = false
                publish(
                    UpdateState(
                        status = "更新失败：${e.message ?: e.javaClass.simpleName}",
                        progressVisible = false,
                        installReady = false,
                    ),
                )
            }
        }
    }

    fun install() {
        val apk = pendingApk
        if (apk == null || !apk.exists()) {
            publish(state.copy(status = "没有待安装的更新", installReady = false))
            return
        }
        if (!activity.packageManager.canRequestPackageInstalls()) {
            publish(
                state.copy(
                    status = "请允许「Camera Importer」安装未知应用，然后返回重试",
                    installReady = true,
                ),
            )
            activity.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${activity.packageName}"),
                ),
            )
            return
        }
        try {
            val installer = activity.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL,
            ).apply {
                setAppPackageName(activity.packageName)
                setSize(apk.length())
            }
            val sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { output ->
                    apk.inputStream().use { it.copyTo(output) }
                    session.fsync(output)
                }
                val intent = Intent(activity, InstallResultReceiver::class.java)
                val mutableFlag =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val pendingIntent = PendingIntent.getBroadcast(
                    activity,
                    sessionId,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag,
                )
                session.commit(pendingIntent.intentSender)
            }
            publish(
                state.copy(
                    status = "已提交安装，请在系统弹窗中确认",
                    installReady = false,
                ),
            )
        } catch (e: Exception) {
            publish(
                state.copy(
                    status = "启动安装失败：${e.message ?: e.javaClass.simpleName}",
                    installReady = false,
                ),
            )
        }
    }

    fun showInstallMessage(message: String) {
        publish(
            UpdateState(
                status = message,
                progressVisible = false,
                installReady = false,
                busy = busy,
            ),
        )
    }

    fun shutdown() {
        executor.shutdownNow()
    }

    private fun publish(next: UpdateState) {
        state = next
        activity.runOnUiThread { listener?.invoke(next) }
    }

    private fun fetchLatestRelease(): ReleaseInfo? {
        val connection = (URL(API_LATEST).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        try {
            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_NOT_FOUND) return null
            if (code !in 200..299) {
                val detail = connection.errorStream?.bufferedReader()?.use { it.readText() }
                    ?.take(200)?.let { "：$it" } ?: ""
                throw IOException("GitHub API HTTP $code$detail")
            }
            val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            val version = json.getString("tag_name").trim().removePrefix("v")
            val assets = json.optJSONArray("assets") ?: throw IOException("Release 没有资产")
            val urls = LinkedHashMap<String, String>()
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                urls[asset.getString("name")] = asset.getString("browser_download_url")
            }
            val apkName = urls.keys.firstOrNull { it.endsWith(".apk") }
                ?: throw IOException("Release 中找不到 APK")
            val apkUrl = urls.getValue(apkName)
            val shaUrl = urls["$apkName.sha256"]
                ?: throw IOException("Release 中找不到 $apkName.sha256")
            return ReleaseInfo(version, apkName, apkUrl, shaUrl)
        } finally {
            connection.disconnect()
        }
    }

    private fun downloadAndVerify(release: ReleaseInfo, onProgress: (Int) -> Unit): File {
        val shaConnection = (URL(release.shaUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
        }
        val shaText = try {
            if (shaConnection.responseCode !in 200..299) {
                throw IOException("下载 SHA256 失败 HTTP ${shaConnection.responseCode}")
            }
            shaConnection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            shaConnection.disconnect()
        }
        val expected = Regex("[0-9a-fA-F]{64}").find(shaText)?.value?.lowercase()
            ?: throw IOException("SHA256 文件格式不正确")

        val directory = File(appContext.filesDir, "updates").apply { mkdirs() }
        directory.listFiles()?.forEach { it.delete() }
        val apk = File(directory, release.apkName)
        downloadFile(release.apkUrl, apk, onProgress)

        val actual = sha256(apk)
        if (actual != expected) {
            apk.delete()
            throw IOException("APK SHA256 校验失败")
        }
        return apk
    }

    private fun downloadFile(url: String, destination: File, onProgress: (Int) -> Unit) {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("下载 APK 失败 HTTP $code")
            val total = connection.contentLengthLong
            connection.inputStream.use { input ->
                FileOutputStream(destination).use { output ->
                    val buffer = ByteArray(8192)
                    var downloaded = 0L
                    var lastPercent = -1
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        downloaded += count
                        if (total > 0) {
                            val percent = ((downloaded * 100) / total).toInt()
                            if (percent != lastPercent) {
                                lastPercent = percent
                                onProgress(percent)
                            }
                        }
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun compareVersions(left: String, right: String): Int {
        fun parts(value: String): List<Int> =
            value.trim().removePrefix("v").split('.', '-', '+').mapNotNull { it.toIntOrNull() }
        val a = parts(left)
        val b = parts(right)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }
}
