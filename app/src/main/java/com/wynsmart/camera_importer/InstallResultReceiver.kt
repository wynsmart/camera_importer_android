package com.wynsmart.camera_importer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.widget.Toast

class InstallResultReceiver : BroadcastReceiver() {

    companion object {
        const val PREFS = "install"
        const val KEY_MESSAGE = "last_result"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val rawMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm == null) {
                    save(context, "系统未提供安装确认页面")
                } else {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        context.startActivity(confirm)
                    } catch (e: Exception) {
                        save(context, "无法启动安装确认：${e.message}")
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> save(context, "安装成功，应用将重启")
            else -> save(context, "安装失败（状态码 $status）：${rawMessage ?: "未知错误"}")
        }
    }

    private fun save(context: Context, message: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_MESSAGE, message)
            .apply()
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }
}
