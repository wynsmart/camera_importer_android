package com.wynsmart.camera_importer.data

import android.content.Context
import com.wynsmart.camera_importer.core.AppLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class PostProcessConfig(
    val renameExtensions: LinkedHashMap<String, String> = linkedMapOf(),
    val skipFolders: List<String> = emptyList(),
)

data class CameraProfile(
    val key: String,
    val label: String,
    val sourceUri: String = "",
    val postProcess: PostProcessConfig = PostProcessConfig(),
)

data class AppConfig(
    val cameras: LinkedHashMap<String, CameraProfile> = linkedMapOf(),
    val nasRsyncUrl: String = DEFAULT_NAS_URL,
    val nasPassword: String = "",
    val retryCount: Int = 3,
    val rsyncTimeoutSec: Int = 60,
    val rsyncContimeoutSec: Int = 15,
) {
    fun directoryKey(cameraKey: String): String {
        val profileKey = cameras[cameraKey]?.key?.trim().orEmpty()
        return profileKey.ifEmpty { cameraKey }
    }

    fun sanitized(): AppConfig = copy(
        retryCount = retryCount.coerceIn(1, 5),
        rsyncTimeoutSec = rsyncTimeoutSec.coerceAtLeast(0),
        rsyncContimeoutSec = rsyncContimeoutSec.coerceAtLeast(0),
    )

    companion object {
        const val DEFAULT_NAS_URL = "rsync://wynsmart@FanNasMax.local/home/Photos"

        fun default(): AppConfig = AppConfig(
            cameras = linkedMapOf(
                "Pocket3" to CameraProfile(
                    key = "Pocket3",
                    label = "DJI Pocket 3",
                    postProcess = PostProcessConfig(
                        renameExtensions = linkedMapOf(".LRF" to ".MP4"),
                        skipFolders = listOf("/@eaDir/"),
                    ),
                ),
                "X2D" to CameraProfile(
                    key = "X2D",
                    label = "Hasselblad X2D",
                ),
            ),
        )
    }
}

class ConfigStore(private val context: Context) {

    private val file: File get() = File(context.filesDir, FILE_NAME)

    fun load(): AppConfig {
        val target = file
        if (!target.exists()) {
            val seed = AppConfig.default()
            runCatching { save(seed) }
            AppLog.info("已写入默认配置: ${target.absolutePath}")
            return seed
        }
        return try {
            val root = JSONObject(target.readText())
            parse(root).sanitized().also {
                AppLog.info("配置加载成功: ${target.absolutePath}")
            }
        } catch (e: Exception) {
            AppLog.error("配置解析失败，使用默认配置: ${e.message ?: e.javaClass.simpleName}")
            AppConfig.default()
        }
    }

    fun save(config: AppConfig) {
        val target = file
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, "$FILE_NAME.tmp")
        val json = toJson(config.sanitized()).toString(2)
        FileOutputStream(temp).use { output ->
            output.write(json.toByteArray(Charsets.UTF_8))
            output.flush()
            output.fd.sync()
        }
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
    }

    fun corruptBackup(): File? {
        val target = file
        if (!target.exists()) return null
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val backup = File(target.parentFile, "$FILE_NAME.corrupt-$stamp")
        return if (target.copyTo(backup, overwrite = true).exists()) backup else null
    }

    private fun parse(root: JSONObject): AppConfig {
        val cameras = linkedMapOf<String, CameraProfile>()
        val cameraObject = root.optJSONObject("cameras") ?: JSONObject()
        for (name in cameraObject.keys()) {
            val item = cameraObject.optJSONObject(name) ?: continue
            val post = item.optJSONObject("post_process") ?: JSONObject()
            val rename = linkedMapOf<String, String>()
            val renameObject = post.optJSONObject("rename_extensions") ?: JSONObject()
            for (ext in renameObject.keys()) {
                rename[ext] = renameObject.optString(ext)
            }
            val skip = mutableListOf<String>()
            val skipArray = post.optJSONArray("skip_folders") ?: JSONArray()
            for (i in 0 until skipArray.length()) {
                val value = skipArray.optString(i).trim()
                if (value.isNotEmpty()) skip.add(value)
            }
            val profile = CameraProfile(
                key = item.optString("key").trim().ifEmpty { name },
                label = item.optString("label").trim().ifEmpty { name },
                sourceUri = item.optString("source_uri").trim(),
                postProcess = PostProcessConfig(rename, skip.toList()),
            )
            cameras[profile.key] = profile
        }
        return AppConfig(
            cameras = cameras,
            nasRsyncUrl = root.optString("nas_rsync_url", AppConfig.DEFAULT_NAS_URL).trim(),
            nasPassword = root.optString("nas_rsync_password", ""),
            retryCount = root.optInt("retry_count", 3),
            rsyncTimeoutSec = root.optInt("rsync_timeout_sec", 60),
            rsyncContimeoutSec = root.optInt("rsync_contimeout_sec", 15),
        )
    }

    private fun toJson(config: AppConfig): JSONObject {
        val cameras = JSONObject()
        for ((name, profile) in config.cameras) {
            val item = JSONObject()
            item.put("key", profile.key)
            item.put("label", profile.label)
            item.put("source_uri", profile.sourceUri)
            val post = JSONObject()
            val rename = JSONObject()
            for ((from, to) in profile.postProcess.renameExtensions) rename.put(from, to)
            post.put("rename_extensions", rename)
            post.put("skip_folders", JSONArray(profile.postProcess.skipFolders))
            item.put("post_process", post)
            cameras.put(name, item)
        }
        return JSONObject().apply {
            put("cameras", cameras)
            put("nas_rsync_url", config.nasRsyncUrl)
            put("nas_rsync_password", config.nasPassword)
            put("retry_count", config.retryCount)
            put("rsync_timeout_sec", config.rsyncTimeoutSec)
            put("rsync_contimeout_sec", config.rsyncContimeoutSec)
        }
    }

    companion object {
        private const val FILE_NAME = "settings.json"
        val KEY_PATTERN = Regex("^[A-Za-z0-9._-]+$")
    }
}
