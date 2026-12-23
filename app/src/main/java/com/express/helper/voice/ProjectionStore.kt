package com.express.helper.voice

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper

/**
 * 屏幕录制授权。
 *
 * Android 14+ 规定：onActivityResult 返回的 resultData 令牌只能使用一次，
 * 而且必须在授权回调后立刻调用 getMediaProjection，否则令牌会超时。
 * 因此这里在收到授权结果时立即创建 MediaProjection，之后所有截图复用同一个实例，
 * 绝不再保存 / 重用 Intent。
 */
object ProjectionStore {
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var projection: MediaProjection? = null
        private set

    @Volatile
    var authorized: Boolean = false
        private set

    /** 必须在 onActivityResult 中立即调用。 */
    fun onActivityResult(context: Context, resultCode: Int, data: Intent?) {
        if (resultCode != Activity.RESULT_OK || data == null) {
            LogBus.log("未获得屏幕捕捉授权")
            release()
            return
        }
        release()
        try {
            val manager =
                context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mediaProjection = manager.getMediaProjection(Activity.RESULT_OK, data)
            mediaProjection.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    if (projection === mediaProjection) {
                        projection = null
                        authorized = false
                        ScreenCapture.reset()
                        LogBus.log("系统已停止屏幕捕捉授权，请重新点击“开启语音监听”授权")
                    }
                }
            }, mainHandler)
            projection = mediaProjection
            authorized = true
            LogBus.log("屏幕捕捉授权已生效")
        } catch (e: Exception) {
            projection = null
            authorized = false
            LogBus.log("创建 MediaProjection 失败：${e.message}")
        }
    }

    fun get(): MediaProjection? = if (authorized) projection else null

    fun release() {
        val old = projection
        projection = null
        authorized = false
        ScreenCapture.reset()
        try {
            old?.stop()
        } catch (_: Exception) {
        }
    }
}
