package com.wynsmart.camera_importer

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

private data class ReleaseInfo(
    val version: String,
    val apkName: String,
    val apkUrl: String,
    val shaUrl: String,
)

class MainActivity : Activity() {

    companion object {
        private const val REPO = "wynsmart/camera_importer_android"
        private const val API_LATEST = "https://api.github.com/repos/$REPO/releases/latest"
        private const val USER_AGENT = "CameraImporter-Android"
    }

    private val executor = Executors.newSingleThreadExecutor()

    private lateinit var statusView: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var checkButton: Button
    private lateinit var installButton: Button

    private var pendingApk: File? = null
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        statusView.text = "正在检查更新…"
        checkForUpdate()
    }

    override fun onResume() {
        super.onResume()
        val prefs = getSharedPreferences(InstallResultReceiver.PREFS, MODE_PRIVATE)
        val message = prefs.getString(InstallResultReceiver.KEY_MESSAGE, null)
        if (message != null) {
            statusView.text = message
            prefs.edit().remove(InstallResultReceiver.KEY_MESSAGE).apply()
        }
    }

    private fun buildUi(): View {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(24), dp(24), dp(24))
            setBackgroundColor(Color.parseColor("#0F172A"))
        }

        val title = TextView(this).apply {
            text = "Camera Importer"
            textSize = 26f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }

        val versionView = TextView(this).apply {
            text = "版本 v${BuildConfig.VERSION_NAME}"
            textSize = 15f
            setTextColor(Color.parseColor("#94A3B8"))
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(28))
        }

        statusView = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.parseColor("#E2E8F0"))
            gravity = Gravity.CENTER
        }

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(8),
            ).apply { topMargin = dp(16) }
        }

        checkButton = Button(this).apply {
            text = "检查更新"
            setOnClickListener { checkForUpdate() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(28) }
        }

        installButton = Button(this).apply {
            text = "安装更新"
            isEnabled = false
            setOnClickListener { installPendingApk() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(12) }
        }

        content.addView(title)
        content.addView(versionView)
        content.addView(statusView)
        content.addView(progressBar)
        content.addView(checkButton)
        content.addView(installButton)

        return ScrollView(this).apply {
            fitsSystemWindows = true
            isFillViewport = true
            setBackgroundColor(Color.parseColor("#0F172A"))
            addView(content)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun checkForUpdate() {
        if (busy) return
        busy = true
        checkButton.isEnabled = false
        installButton.isEnabled = false
        pendingApk = null
        progressBar.visibility = View.GONE
        progressBar.progress = 0
        statusView.text = "正在检查更新…"

        executor.execute {
            try {
                val release = fetchLatestRelease()
                if (release == null) {
                    runOnUiThread {
                        statusView.text = "尚未发布任何 Release"
                        finishUpdateCheck()
                    }
                    return@execute
                }
                if (compareVersions(release.version, BuildConfig.VERSION_NAME) <= 0) {
                    runOnUiThread {
                        statusView.text = "已是最新版本 v${BuildConfig.VERSION_NAME}"
                        finishUpdateCheck()
                    }
                    return@execute
                }

                runOnUiThread {
                    statusView.text = "发现新版本 v${release.version}，正在下载…"
                    progressBar.visibility = View.VISIBLE
                }

                val apk = downloadAndVerify(release) { percent ->
                    runOnUiThread { progressBar.progress = percent }
                }

                runOnUiThread {
                    pendingApk = apk
                    progressBar.progress = 100
                    statusView.text = "v${release.version} 已下载并通过 SHA256 校验，点击「安装更新」"
                    installButton.isEnabled = true
                    busy = false
                    checkButton.isEnabled = true
                }
            } catch (e: Exception) {
                runOnUiThread {
                    statusView.text = "更新失败：${e.message ?: e.javaClass.simpleName}"
                    progressBar.visibility = View.GONE
                    finishUpdateCheck()
                }
            }
        }
    }

    private fun finishUpdateCheck() {
        busy = false
        checkButton.isEnabled = true
        if (pendingApk == null) installButton.isEnabled = false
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

        val directory = File(filesDir, "updates").apply { mkdirs() }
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

    private fun installPendingApk() {
        val apk = pendingApk
        if (apk == null || !apk.exists()) {
            statusView.text = "没有待安装的更新"
            installButton.isEnabled = false
            return
        }
        if (!packageManager.canRequestPackageInstalls()) {
            statusView.text = "请允许「Camera Importer」安装未知应用，然后返回重试"
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName"),
                ),
            )
            return
        }
        try {
            val installer = packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL,
            ).apply {
                setAppPackageName(packageName)
                setSize(apk.length())
            }
            val sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { output ->
                    apk.inputStream().use { it.copyTo(output) }
                    session.fsync(output)
                }
                val intent = Intent(this, InstallResultReceiver::class.java)
                val mutableFlag =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
                val pendingIntent = PendingIntent.getBroadcast(
                    this,
                    sessionId,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or mutableFlag,
                )
                session.commit(pendingIntent.intentSender)
            }
            statusView.text = "已提交安装，请在系统弹窗中确认"
            installButton.isEnabled = false
        } catch (e: Exception) {
            statusView.text = "启动安装失败：${e.message ?: e.javaClass.simpleName}"
        }
    }
}
