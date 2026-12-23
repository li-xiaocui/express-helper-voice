package com.express.helper.voice

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * 显示截图，并把自动识别到的取件码 / 按钮区域用彩色框标出来。
 * 不再需要手动拖动框选——识别区域由 OcrEngine 根据“取件码”标签自动定位。
 */
class CalibrationView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var bitmap: Bitmap? = null
    private var codeRect: Rect? = null
    private var buttonRect: Rect? = null
    private var scale = 1f
    private var dx = 0f
    private var dy = 0f

    private val codeFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x3310B981.toInt()
        style = Paint.Style.FILL
    }
    private val codeBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#10B981")
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }
    private val buttonFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33F59E0B.toInt()
        style = Paint.Style.FILL
    }
    private val buttonBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F59E0B")
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun setImage(image: Bitmap, code: Rect?, button: Rect?) {
        bitmap = image
        codeRect = code
        buttonRect = button
        computeTransform()
        invalidate()
    }

    fun hasImage(): Boolean = bitmap != null

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        computeTransform()
    }

    private fun computeTransform() {
        val image = bitmap ?: return
        if (width == 0 || height == 0) return
        scale = min(width.toFloat() / image.width, height.toFloat() / image.height)
        dx = (width - image.width * scale) / 2f
        dy = (height - image.height * scale) / 2f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val image = bitmap ?: return
        canvas.save()
        canvas.translate(dx, dy)
        canvas.scale(scale, scale)
        canvas.drawBitmap(image, 0f, 0f, bitmapPaint)
        buttonRect?.let {
            val r = RectF(it)
            canvas.drawRect(r, buttonFill)
            canvas.drawRect(r, buttonBorder)
        }
        codeRect?.let {
            val r = RectF(it)
            canvas.drawRect(r, codeFill)
            canvas.drawRect(r, codeBorder)
        }
        canvas.restore()
    }
}
