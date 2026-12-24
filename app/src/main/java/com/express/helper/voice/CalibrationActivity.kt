package com.express.helper.voice

import com.express.helper.R

import android.app.Activity
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 截图自动识别测试页：截图后由 OCR 自动定位取件码与按钮，无需手动框选。 */
class CalibrationActivity : Activity() {

    private lateinit var calibrationView: CalibrationView
    private lateinit var progress: ProgressBar
    private lateinit var resultText: TextView
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var currentBitmap: Bitmap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_calibration)

        calibrationView = findViewById(R.id.calibrationView)
        progress = findViewById(R.id.progress)
        resultText = findViewById(R.id.tvAutoResult)

        findViewById<Button>(R.id.btnRecapture).setOnClickListener { recapture() }
        findViewById<Button>(R.id.btnTestOcr).setOnClickListener { analyzeCurrent() }

        recapture()
    }

    private fun recapture() {
        // v1.94：Android 11+ 用无障碍直截图，不再依赖录屏授权
        val canShot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            PickAccessService.canTakeAccessibilityScreenshot()
        } else {
            ProjectionStore.authorized
        }
        if (!canShot) {
            Toast.makeText(
                this,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) "请先开启无障碍权限并保持语音监听页可用"
                else "请先在主界面开启语音监听并完成屏幕授权",
                Toast.LENGTH_LONG
            ).show()
            progress.visibility = View.GONE
            return
        }
        progress.visibility = View.VISIBLE
        resultText.text = "正在截图并自动识别…"
        Toast.makeText(this, "3 秒后自动截图，请立刻切到取件 App", Toast.LENGTH_LONG).show()
        mainHandler.postDelayed({
            moveTaskToBack(true)
            scope.launch {
                delay(1800)
                val bitmap = withContext(Dispatchers.IO) {
                    ScreenCapture.capture(this@CalibrationActivity)
                }
                withContext(Dispatchers.Main) {
                    progress.visibility = View.GONE
                    if (bitmap == null) {
                        resultText.text = "截图失败，请重试"
                        Toast.makeText(this@CalibrationActivity, "截图失败，请重试", Toast.LENGTH_SHORT).show()
                    } else {
                        currentBitmap = bitmap
                        analyzeCurrent()
                    }
                }
            }
        }, 3000)
    }

    private fun analyzeCurrent() {
        val bitmap = currentBitmap
        if (bitmap == null) {
            Toast.makeText(this, "请先重新截图", Toast.LENGTH_SHORT).show()
            return
        }
        progress.visibility = View.VISIBLE
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val engine = OcrEngine()
                try {
                    engine.analyze(bitmap)
                } catch (e: Exception) {
                    LogBus.log("自动识别失败：${e.message}")
                    null
                } finally {
                    engine.close()
                }
            }
            withContext(Dispatchers.Main) {
                progress.visibility = View.GONE
                if (result == null) {
                    resultText.text = "识别失败，请重新截图再试"
                    return@withContext
                }
                calibrationView.setImage(bitmap, result.codeRect, result.buttonRect)
                val mode = when {
                    result.isReprint -> "原单重打"
                    result.isPrint -> "打印"
                    else -> "未识别到按钮"
                }
                val msg = "自动识别结果：取件码=${result.code ?: "未找到"}｜按钮=$mode\n绿框=取件码位置，黄框=按钮位置"
                resultText.text = msg
                LogBus.log(msg)
                android.util.Log.d("PickCodeVoice", msg)
            }
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        scope.cancel()
        super.onDestroy()
    }
}
