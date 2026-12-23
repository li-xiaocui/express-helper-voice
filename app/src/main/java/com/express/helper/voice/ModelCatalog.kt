package com.express.helper.voice

import android.content.Context
import java.io.File

/**
 * 可选语音识别模型目录。
 *
 * 每个模型都标注了体积与「四位数字识别率」——该数据来自本机实测：
 * 用 15 段标准/噪音数字语音（1234、2701、5021、9876、4567 各含 16k 与噪音版本）
 * 跑 sherpa-onnx 2.0.3 识别，整句结果正确数 / 15。
 *
 * 内置档随 APK 打包，其余档按需下载到 filesDir/models/，
 * 通过 OfflineRecognizer(null, config) 从文件系统加载。
 */
data class AsrModel(
    val id: String,
    val name: String,
    val sizeText: String,
    val accuracyText: String,
    val description: String,
    val builtIn: Boolean,
    val modelFileName: String,
    val tokensFileName: String,
    val modelUrl: String,
    val tokensUrl: String,
    /** paraformer / zipformerCtc / wenetCtc */
    val kind: String,
    val featureDim: Int = 80
) {
    fun installedDir(context: Context): File? {
        val dir = File(context.filesDir, "models/$id")
        val model = File(dir, modelFileName)
        val tokens = File(dir, tokensFileName)
        return if (model.exists() && tokens.exists() && model.length() > 1024 * 1024) dir else null
    }

    /** v3.6：从 filesDir 彻底删除已下载的模型目录，返回是否删掉了东西 */
    fun deleteDownloaded(context: Context): Boolean {
        if (builtIn) return false
        val dir = File(context.filesDir, "models/$id")
        if (!dir.exists()) return false
        return dir.deleteRecursively()
    }
}

object ModelCatalog {
    private const val HF = "https://hf-mirror.com/csukuangfj"

    /** 推荐档：Paraformer int8，速度与精度平衡。v3.6 起不再随包预装，需自行下载 */
    val PARAFORMER = AsrModel(
        id = "paraformer_int8",
        name = "Paraformer 中文（推荐）",
        sizeText = "217 MB",
        accuracyText = "数字识别率 100%（15/15，含噪音）",
        description = "非流式整句识别，无重复字问题。速度与精度平衡，需先下载。",
        builtIn = false,
        modelFileName = "model.int8.onnx",
        tokensFileName = "tokens.txt",
        modelUrl = "$HF/sherpa-onnx-paraformer-zh-2023-03-28/resolve/main/model.int8.onnx",
        tokensUrl = "$HF/sherpa-onnx-paraformer-zh-2023-03-28/resolve/main/tokens.txt",
        kind = "paraformer"
    )

    /** 高精度：2025 版 Zipformer CTC int8 */
    val ZIPFORMER_CTC = AsrModel(
        id = "zipformer_ctc_int8_2025",
        name = "Zipformer CTC 2025（高精度）",
        sizeText = "350 MB",
        accuracyText = "数字识别率 100%（15/15，含噪音）",
        description = "2025 年新模型，复杂噪音与口音场景更稳。体积较大，识别稍慢。",
        builtIn = false,
        modelFileName = "model.int8.onnx",
        tokensFileName = "tokens.txt",
        modelUrl = "$HF/sherpa-onnx-zipformer-ctc-zh-int8-2025-07-03/resolve/main/model.int8.onnx",
        tokensUrl = "$HF/sherpa-onnx-zipformer-ctc-zh-int8-2025-07-03/resolve/main/tokens.txt",
        kind = "zipformerCtc"
    )

    /**
     * v2.4 抗噪档：SenseVoice int8。第三方移动端中文 CER 11.24%，
     * 训练数据含大量真实噪声。本机实测：白噪声强扰下与 Paraformer 相当；
     * 人声背景中等强度 14/15 略优于 Paraformer 13/15。为噪音环境用户提供可选档。
     */
    val SENSEVOICE = AsrModel(
        id = "sensevoice_int8",
        name = "SenseVoice 抗噪版",
        sizeText = "227 MB",
        accuracyText = "数字识别率 93%（14/15，人声背景噪音）",
        description = "阿里 SenseVoice，训练含大量真实噪声，嘈杂环境略优于内置档；推理约 65ms。",
        builtIn = false,
        modelFileName = "model.int8.onnx",
        tokensFileName = "tokens.txt",
        modelUrl = "$HF/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09/resolve/main/model.int8.onnx",
        tokensUrl = "$HF/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09/resolve/main/tokens.txt",
        kind = "senseVoice"
    )

    /** 轻量化：Wenet AIShell2 int8，精度待测 */
    val WENET_LITE = AsrModel(
        id = "wenet_aishell2_int8",
        name = "Wenet 轻量版",
        sizeText = "48 MB",
        accuracyText = "数字识别率 87%（13/15，噪音下 2 位易错）",
        description = "体积最小的非流式模型，安静环境够用，嘈杂快递站不如前两档。",
        builtIn = false,
        modelFileName = "model.int8.onnx",
        tokensFileName = "tokens.txt",
        modelUrl = "$HF/sherpa-onnx-zh-wenet-aishell2/resolve/main/model.int8.onnx",
        tokensUrl = "$HF/sherpa-onnx-zh-wenet-aishell2/resolve/main/tokens.txt",
        kind = "wenetCtc"
    )

    val ALL = listOf(PARAFORMER, ZIPFORMER_CTC, SENSEVOICE, WENET_LITE)

    fun byId(id: String): AsrModel = ALL.firstOrNull { it.id == id } ?: PARAFORMER
}
