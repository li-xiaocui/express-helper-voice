package com.express.helper.voice

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Surface
import android.view.WindowManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 通过 MediaProjection 抓取当前屏幕的一帧。
 * 虚拟显示与 ImageReader 只创建一次并长期复用，避免 repeatedly createVirtualDisplay
 * 触发 Android 14+ 的“令牌已超时”错误。截图只在本机内存中处理。
 */
object ScreenCapture {

    private val thread = HandlerThread("PickCodeCapture").apply { start() }
    private val handler = Handler(thread.looper)

    private var reader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null

    /** 可在任意线程调用；实际抓图在专用线程完成。 */
    fun capture(context: Context): Bitmap? {
        // v1.94：Android 11+ 优先用无障碍服务直截图（系统 API），不依赖 MediaProjection
        // 录屏授权 —— 锁屏/解锁后录屏授权被系统收回也不会再导致截图失效，也无需弹授权框。
        // 旧系统（API<30）或无障碍截图失败时，回退 MediaProjection 方式。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val a11y = runCatching { PickAccessService.takeAccessibilityScreenshot() }.getOrNull()
            if (a11y != null) return a11y
        }
        val latch = CountDownLatch(1)
        var result: Bitmap? = null
        handler.post {
            try {
                result = captureOnWorker(context.applicationContext)
            } catch (e: Exception) {
                LogBus.log("截图失败：${e.message}")
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(5, TimeUnit.SECONDS)) {
            LogBus.log("截图超时")
            return null
        }
        return result
    }

    /** 授权失效时释放虚拟显示，下次截图会重新创建。 */
    fun reset() {
        handler.post {
            try {
                virtualDisplay?.release()
            } catch (_: Exception) {
            }
            try {
                reader?.close()
            } catch (_: Exception) {
            }
            virtualDisplay = null
            reader = null
        }
    }

    private fun captureOnWorker(context: Context): Bitmap? {
        val projection = ProjectionStore.get() ?: run {
            LogBus.log("尚未获得屏幕捕捉授权")
            return null
        }
        if (!ensureDisplay(context, projection)) return null
        val imageReader = reader ?: return null

        var image: Image? = null
        var attempts = 0
        while (image == null && attempts < 30) {
            image = imageReader.acquireLatestImage()
            if (image == null) SystemClock.sleep(80)
            attempts++
        }
        val frame = image ?: run {
            LogBus.log("没有拿到屏幕画面")
            return null
        }
        return try {
            val bitmap = imageToBitmap(frame)
            rotateToDisplay(bitmap, context)
        } finally {
            image.close()
        }
    }

    private fun ensureDisplay(context: Context, projection: android.media.projection.MediaProjection): Boolean {
        if (virtualDisplay != null && reader != null) return true
        releaseDisplay()

        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getMetrics(metrics)
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        if (width <= 0 || height <= 0) {
            LogBus.log("无法获取屏幕尺寸")
            return false
        }

        val newReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        val newDisplay = projection.createVirtualDisplay(
            "PickCodeVoiceCapture",
            width, height, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            newReader.surface, null, handler
        )
        reader = newReader
        virtualDisplay = newDisplay
        return true
    }

    private fun releaseDisplay() {
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {
        }
        try {
            reader?.close()
        } catch (_: Exception) {
        }
        virtualDisplay = null
        reader = null
    }

    private fun imageToBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer.apply { rewind() }
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val bufferWidth = image.width + rowPadding / pixelStride
        val full = Bitmap.createBitmap(bufferWidth, image.height, Bitmap.Config.ARGB_8888)
        full.copyPixelsFromBuffer(buffer)
        return Bitmap.createBitmap(full, 0, 0, image.width, image.height)
    }

    @Suppress("DEPRECATION")
    private fun rotateToDisplay(bitmap: Bitmap, context: Context): Bitmap {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val degrees = when (wm.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> 90f
            Surface.ROTATION_180 -> 180f
            Surface.ROTATION_270 -> 270f
            else -> 0f
        }
        if (degrees == 0f) return bitmap
        val matrix = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }
}
