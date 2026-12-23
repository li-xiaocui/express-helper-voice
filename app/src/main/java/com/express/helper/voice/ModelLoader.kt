package com.express.helper.voice

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineWenetCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineZipformerCtcModelConfig
import com.k2fsa.sherpa.onnx.QnnConfig
import java.io.File

/**
 * 统一构建非流式 sherpa-onnx 识别器。
 *
 * 原本这段配置写在 [SpeechManager.runOffline] 里，v3.2 抽出来供音频自检
 * （[AudioProbe]）复用，避免两处配置漂移导致"自检能识别、实际不能识别"。
 */
object ModelLoader {

    /** v3.6：模型缺失时抛出，由调用方提示用户去模型页下载 */
    class ModelMissingException(val model: AsrModel) :
        IllegalStateException("模型未下载：${model.name}")

    class Loaded(
        val recognizer: OfflineRecognizer,
        val modelName: String
    )

    fun create(context: Context, modelId: String): Loaded {
        val app = context.applicationContext
        val selected = ModelCatalog.byId(modelId)
        // v3.6：不再有随包内置模型，所有模型都必须先下载到 filesDir。
        val installedDir = selected.installedDir(app)
            ?: throw ModelMissingException(selected)
        val basePath = installedDir.absolutePath + File.separator
        val modelPath = basePath + selected.modelFileName
        val tokensPath = basePath + selected.tokensFileName

        val featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80)
        // 三个子配置都必须非空；未选中的传空对象（model 为空串）
        val paraformerCfg = if (selected.kind == "paraformer") {
            OfflineParaformerModelConfig(model = modelPath)
        } else {
            OfflineParaformerModelConfig()
        }
        val zipCfg = if (selected.kind == "zipformerCtc") {
            OfflineZipformerCtcModelConfig(model = modelPath)
        } else {
            OfflineZipformerCtcModelConfig()
        }
        val wenetCfg = if (selected.kind == "wenetCtc") {
            OfflineWenetCtcModelConfig(model = modelPath)
        } else {
            OfflineWenetCtcModelConfig()
        }
        val senseVoiceCfg = if (selected.kind == "senseVoice") {
            OfflineSenseVoiceModelConfig(
                model = modelPath,
                language = "zh",
                useInverseTextNormalization = true,
                qnnConfig = QnnConfig()
            )
        } else {
            OfflineSenseVoiceModelConfig()
        }

        val modelConfig = OfflineModelConfig(
            paraformer = paraformerCfg,
            zipformerCtc = zipCfg,
            wenetCtc = wenetCfg,
            senseVoice = senseVoiceCfg,
            tokens = tokensPath,
            numThreads = 4,
            debug = false
        )
        val config = OfflineRecognizerConfig(
            featConfig = featConfig,
            modelConfig = modelConfig,
            decodingMethod = "greedy_search"
        )

        val recognizer = OfflineRecognizer(null, config)
        return Loaded(recognizer = recognizer, modelName = selected.name)
    }
}
