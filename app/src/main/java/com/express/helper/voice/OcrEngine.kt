package com.express.helper.voice

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.util.concurrent.TimeUnit

data class OcrResult(
    val rawText: String,
    val code: String?,
    val isReprint: Boolean,
    val isPrint: Boolean,
    /** 自动定位到的取件码区域（原图像素坐标），供校准界面可视化；未找到为 null */
    val codeRect: Rect? = null,
    /** 自动定位到的按钮区域（原图像素坐标） */
    val buttonRect: Rect? = null,
    /** 截图中“取件码：****”标签的出现次数（用于重复取件码检测） */
    val codeLabelCount: Int = 0,
    /**
     * v3.3：每一处“取件码：****”的数字与其所在行位置（原图像素坐标）。
     * 用于和三件事对齐：① 标签数量 ≥ 2 判重复；② 与语音/输入框的四位数比对；
     * ③ 把“打印”按钮锁定在同一张卡片上，不跨卡误点。
     */
    val codeLabels: List<Pair<String, Rect>> = emptyList()
)

/**
 * 使用随包打入的中文识别模型，整个过程完全离线。
 *
 * 支持“自动识别”：直接对整张截图做 OCR，借助每个文字块的位置信息，
 * 先找“取件码”标签，再取其附近（同一行/紧邻）的 4 位数字，
 * 从而避开顶部搜索框里那个由本软件自己输入、同样为 4 位的数字。
 */
class OcrEngine {

    private val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())

    /** 对整张截图自动识别取件码与按钮文字 */
    fun analyze(bitmap: Bitmap): OcrResult = analyzeInternal(bitmap)

    /**
     * v2.04：识别图片里的每一行文字与位置（原图像素坐标），供键盘搜索键定位等场景使用。
     * 仅返回带 boundingBox 的非空行；调用方负责回收 bitmap 与关闭本引擎。
     */
    fun recognizeLines(bitmap: Bitmap): List<Pair<String, Rect>> {
        val image = InputImage.fromBitmap(bitmap, 0)
        val visionText = Tasks.await(recognizer.process(image), 8, TimeUnit.SECONDS)
        val lines = mutableListOf<Pair<String, Rect>>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val r = line.boundingBox ?: continue
                val t = line.text
                if (t.isNotBlank()) lines.add(t to r)
            }
        }
        return lines
    }

    /**
     * 对任意区域识别（保留给校准界面做局部测试）。
     * @param preferLabelNearCenter 为 true 时，找不到“取件码”标签也可以接受任意 4 位数
     */
    fun analyzeRegion(bitmap: Bitmap, preferLabelNearCenter: Boolean = true): OcrResult =
        analyzeInternal(bitmap, allowBareCode = preferLabelNearCenter)

    private fun analyzeInternal(bitmap: Bitmap, allowBareCode: Boolean = false): OcrResult {
        val image = InputImage.fromBitmap(bitmap, 0)
        val visionText = Tasks.await(recognizer.process(image), 8, TimeUnit.SECONDS)

        // 收集所有文本行及其位置
        val lines = mutableListOf<Pair<String, Rect>>()
        // 只按“行”收集的一份，用于统计标签出现次数：
        // lines 里同时含有整块 text 与逐行 text，用它会重复计数。
        val textLines = mutableListOf<Pair<String, Rect>>()
        for (block in visionText.textBlocks) {
            val bounding = block.boundingBox
            if (bounding != null) {
                lines.add(block.text to bounding)
            }
            for (line in block.lines) {
                val rect = line.boundingBox ?: continue
                lines.add(line.text to rect)
                textLines.add(line.text to rect)
            }
        }

        val rawText = visionText.text
        val compact = rawText.replace(Regex("""\s+"""), "")

        // “原单重打”优先判断，避免被 “打印” 的模糊识别结果误伤
        val reprint = compact.contains("原单重打") || compact.contains("原单单重打") ||
            compact.contains("重打") || compact.contains("原单打印")
        val print = !reprint && compact.contains("打印")

        val buttonRect = lines.firstOrNull { (text, _) ->
            if (reprint) text.contains("重打") || text.contains("原单")
            else print && text.contains("打印")
        }?.second

        // v2.8：重复取件码只看小卡片右下角的“取件码：****”标签出现了几次。
        // 不按 YT 单号判断，也不按“不同数字”去重——两张卡即使是同一个四位数，
        // 只要标签出现两次就算重复。顶部搜索框只有四位数字、没有“取件码”标签，
        // 因此天然不会被计入。
        val labelRegex = Regex("""取件码[:：]?\s*(\d{3,4})""")
        val codeLabels = mutableListOf<Pair<String, Rect>>()
        for ((text, rect) in textLines) {
            val compactLine = text.replace(Regex("""\s+"""), "")
            labelRegex.findAll(compactLine).forEach { m ->
                codeLabels.add(m.groupValues[1] to rect)
            }
        }
        val codeLabelCount = codeLabels.size

        val result = locateCode(lines, allowBareCode)
        return OcrResult(
            rawText, result?.first, reprint, print, result?.second,
            buttonRect, codeLabelCount, codeLabels
        )
    }

    /**
     * 定位取件码：
     * 1) 优先找含“取件码”字样的行，取同一行或其正下方紧邻行里的 4 位数字；
     * 2) 找不到标签时（小区域裁剪场景），退化为任意独立 4 位数字。
     */
    private fun locateCode(
        lines: List<Pair<String, Rect>>,
        allowBareCode: Boolean
    ): Pair<String, Rect>? {
        // 独立 4 位数字：前面不能紧邻数字或连字符，后面不能紧邻数字。
        // 这样“11-21 19:38”（去空格后 11-2119:38）里的 2119 因前面是连字符而被排除；
        // 而冒号是“取件码:3863”的正常分隔，不排除。
        val codeRegex = Regex("""(?<![0-9—-])\d{4}(?![0-9])""")

        // 第一步：靠“取件码”标签定位（整图模式的关键，避免命中顶部搜索框）
        // 只在“取件码”三个字【之后】的子串里找数字——时间“11-21 19:38”在标签之前，天然被排除。
        val labelLines = lines.filter { (text, _) ->
            text.contains("取件码") || (text.contains("取件") && text.contains("码"))
        }
        for ((text, rect) in labelLines) {
            val compact = text.replace(Regex("""\s+"""), "")
            val labelEnd = maxOf(compact.lastIndexOf("取件码"), compact.lastIndexOf("取件码："))
            val after = if (labelEnd >= 0) compact.substring(labelEnd + "取件码".length) else compact
            codeRegex.find(after)?.let { return it.value to rect }
        }
        // 标签行本身没有数字时，取标签正下方紧邻行（水平有重叠）里的数字
        val label = labelLines.firstOrNull()
        if (label != null) {
            val labelRect = label.second
            val nearby = lines
                .filter { (text, rect) ->
                    text !== label.first &&
                        codeRegex.containsMatchIn(text.replace(Regex("""\s+"""), "")) &&
                        verticalGap(rect, labelRect) <= labelRect.height() * 2.5f &&
                        horizontalOverlap(rect, labelRect) > 0f
                }
                .sortedBy { verticalGap(it.second, labelRect) }
            nearby.firstOrNull()?.let { (text, rect) ->
                codeRegex.find(text.replace(Regex("""\s+"""), ""))?.let {
                    return it.value to rect
                }
            }
        }

        // 第二步：退化匹配任意独立 4 位数字（局部裁剪测试场景）
        if (allowBareCode) {
            lines.firstOrNull { (text, _) ->
                codeRegex.containsMatchIn(text.replace(Regex("""\s+"""), ""))
            }?.let { (text, rect) ->
                codeRegex.find(text.replace(Regex("""\s+"""), ""))?.let {
                    return it.value to rect
                }
            }
        }
        return null
    }

    private fun verticalGap(a: Rect, b: Rect): Float {
        return when {
            a.bottom < b.top -> (b.top - a.bottom).toFloat()
            b.bottom < a.top -> (a.top - b.bottom).toFloat()
            else -> 0f
        }
    }

    private fun horizontalOverlap(a: Rect, b: Rect): Int {
        return maxOf(0, minOf(a.right, b.right) - maxOf(a.left, b.left))
    }

    fun close() = recognizer.close()
}
