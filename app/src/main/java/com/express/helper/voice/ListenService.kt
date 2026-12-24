package com.express.helper.voice

import com.express.helper.R

import android.app.Activity
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.ServiceCompat

/** 常驻前台服务：持有麦克风监听、屏幕捕捉授权和自动化控制器。 */
class ListenService : Service() {

    private var speech: SpeechManager? = null
    private var automation: AutomationController? = null
    private var wakeLock: PowerManager.WakeLock? = null

    companion object {
        const val EXTRA_PROJECTION_RESULT = "projection_result"

        @Volatile
        var runningAutomation: AutomationController? = null
    }

    override fun onCreate() {
        super.onCreate()
        try {
            // v1.94：Android 11+ 用无障碍直截图，不再需要录屏授权，前台服务不再声明录屏类型；
            // 旧系统（API<30）仍走 MediaProjection 截图，保留 mediaProjection 类型。
            val fgsTypes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            ServiceCompat.startForeground(
                this,
                1001,
                buildNotification(),
                fgsTypes
            )
        } catch (e: Exception) {
            LogBus.log("启动前台服务失败：${e.message}")
            stopSelf()
            return
        }

        val power = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PickCodeVoice::Listen")
            .apply { runCatching { acquire() } }

        automation = AutomationController(this)
        runningAutomation = automation
        speech = SpeechManager(this) { code ->
            LogBus.log("语音触发：$code")
            automation?.handleCode(code)
        }
        speech?.start()
        LogBus.log("监听服务已启动")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 14+ 要求前台服务已处于 mediaProjection 类型，才能用授权令牌创建 MediaProjection，
        // 所以必须在这里（startForeground 之后）创建，而不是在 Activity 里。
        val result = intent?.let {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                it.getParcelableExtra(EXTRA_PROJECTION_RESULT, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                it.getParcelableExtra(EXTRA_PROJECTION_RESULT) as? Intent
            }
        }
        if (result != null) ProjectionStore.onActivityResult(this, Activity.RESULT_OK, result)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Exception) {
            ""
        }
        return Notification.Builder(this, App.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_mic)
            .setContentTitle("取件码语音助手正在监听")
            .setContentText("v$version · 说出四位数字即可自动搜索并识别")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    override fun onDestroy() {
        speech?.stop()
        automation?.close()
        speech = null
        automation = null
        runningAutomation = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        ProjectionStore.release()
        LogBus.log("监听服务已停止")
        super.onDestroy()
    }
}
