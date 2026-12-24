package com.express.helper.voice

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // v1.94：语音详细日志也落盘到当日日志，方便事后排查“听不到/没反应”等问题
        LogBus.init(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "语音监听状态",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "显示取件码语音监听是否正在运行" }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_ID = "pick_code_listen"
    }
}
