package com.express.helper.voice

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.provider.Settings
import android.speech.SpeechRecognizer
import android.widget.Toast

/**
 * v2.01：首页「语音打印」大按钮只作为开关。
 * 点一下直接开启/停止语音监听（与语音页的原逻辑一致：无障碍、麦克风/通知权限、
 * 离线模型是否已下载、旧系统录屏授权），所有配置项挪到「取件助手 → 设置 → 语音打印」。
 */
object VoiceQuickToggle {
    const val REQ_PERMISSIONS = 9201
    const val REQ_PROJECTION = 9202

    @JvmStatic
    fun isRunning(context: Context): Boolean {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return try {
            manager.getRunningServices(Int.MAX_VALUE)
                .any { it.service.className == ListenService::class.java.name }
        } catch (e: Exception) {
            false
        }
    }

    private fun isAccessibilityEnabled(context: Context): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val cls = com.express.helper.CaptureService::class.java.name
        val simple = cls.substringAfterLast('.')
        return enabled.split(':').any { raw ->
            val c = raw.trim()
            c.startsWith(context.packageName, ignoreCase = true) &&
                (c.endsWith("/$cls", ignoreCase = true) || c.endsWith(".$simple", ignoreCase = true))
        }
    }

    private fun needsProjection(): Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.R

    private fun hasRuntimePermissions(a: Activity): Boolean {
        if (a.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            a.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return true
    }

    private fun requestRuntimePermissions(a: Activity) {
        val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        a.requestPermissions(permissions.toTypedArray(), REQ_PERMISSIONS)
    }

    private fun openVoiceSettings(a: Activity) {
        try {
            val i = Intent(a, com.express.helper.SettingsActivity::class.java)
            i.putExtra("tab", "voice")
            a.startActivity(i)
        } catch (_: Exception) {
        }
    }

    /** 首页按钮点击：开着就停，关着就按前置条件依次检查后开启。 */
    @JvmStatic
    fun toggle(a: Activity) {
        val settings = SettingsStore(a)
        if (isRunning(a)) {
            a.stopService(Intent(a, ListenService::class.java))
            Toast.makeText(a, "已停止语音监听", Toast.LENGTH_SHORT).show()
            return
        }
        if (!isAccessibilityEnabled(a)) {
            Toast.makeText(a, "请先开启无障碍权限", Toast.LENGTH_LONG).show()
            a.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        if (!hasRuntimePermissions(a)) {
            requestRuntimePermissions(a)
            return
        }
        if (settings.asrEngine != ENGINE_SYSTEM) {
            val selected = ModelCatalog.byId(settings.asrModelId)
            if (selected.installedDir(a) == null) {
                Toast.makeText(
                    a,
                    "请先到「设置 → 语音打印」下载模型「${selected.name}」",
                    Toast.LENGTH_LONG
                ).show()
                openVoiceSettings(a)
                return
            }
        } else {
            if (!SpeechRecognizer.isRecognitionAvailable(a)) {
                Toast.makeText(a, "本设备没有系统语音引擎，请到「设置 → 语音打印」改用离线模型", Toast.LENGTH_LONG).show()
                return
            }
            Toast.makeText(a, "系统引擎：若弹出「语音服务授权」请点同意，否则识别不到数字", Toast.LENGTH_LONG).show()
        }
        if (needsProjection()) {
            val manager = a.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            a.startActivityForResult(manager.createScreenCaptureIntent(), REQ_PROJECTION)
        } else {
            startService(a, null)
        }
    }

    @JvmStatic
    fun startService(a: Activity, projectionResult: Intent?) {
        val i = Intent(a, ListenService::class.java)
        if (projectionResult != null) i.putExtra(ListenService.EXTRA_PROJECTION_RESULT, projectionResult)
        a.startService(i)
        Toast.makeText(a, "正在开启语音监听…", Toast.LENGTH_SHORT).show()
    }

    /** 权限请求结果：返回 true 表示已处理。 */
    @JvmStatic
    fun onRequestPermissionsResult(a: Activity, requestCode: Int, grantResults: IntArray): Boolean {
        if (requestCode != REQ_PERMISSIONS) return false
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            val settings = SettingsStore(a)
            if (settings.asrEngine != ENGINE_SYSTEM) {
                val selected = ModelCatalog.byId(settings.asrModelId)
                if (selected.installedDir(a) == null) {
                    Toast.makeText(a, "请先到「设置 → 语音打印」下载模型", Toast.LENGTH_LONG).show()
                    openVoiceSettings(a)
                    return true
                }
            }
            if (needsProjection()) {
                val manager = a.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                a.startActivityForResult(manager.createScreenCaptureIntent(), REQ_PROJECTION)
            } else {
                startService(a, null)
            }
        } else {
            Toast.makeText(a, "需要麦克风和通知权限才能运行语音打印", Toast.LENGTH_LONG).show()
        }
        return true
    }

    /** 录屏授权结果：返回 true 表示已处理。 */
    @JvmStatic
    fun onActivityResult(a: Activity, requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQ_PROJECTION) return false
        if (resultCode == Activity.RESULT_OK && data != null) {
            startService(a, data)
        } else {
            Toast.makeText(a, "未获得屏幕捕捉授权", Toast.LENGTH_LONG).show()
        }
        return true
    }
}
