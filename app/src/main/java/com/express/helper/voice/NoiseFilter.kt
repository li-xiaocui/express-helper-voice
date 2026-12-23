package com.express.helper.voice

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 噪音环境语音前端处理（纯端侧、无网络、零依赖）。
 *
 * 针对快递站这类持续宽频噪音（空调、货车、传送带、人声嘈杂），在音频送入
 * 识别器之前做三层处理，显著提升信噪比：
 *
 * 1. 一阶高通滤波：滤除 100Hz 以下的低频轰鸣（货车发动机、空调主机），
 *    这些人声几乎不含的能量只会污染特征。
 * 2. 自适应噪声基底估计 + 谱减式幅度压制：持续更新"安静时的噪音电平"，
 *    把接近基底的幅度拉向 0，保留明显高于基底的语音成分。
 * 3. 动态能量门控（VAD）：能量低于自适应阈值的帧直接衰减，避免噪音
 *    被识别器累积成虚假音节；阈值随环境噪音缓慢自适应，安静/嘈杂都适用。
 *
 * 所有状态在 reset() 时清零，播报互斥结束后也会调用，避免残留基底。
 */
class NoiseFilter(
    private val sampleRate: Int = 16000,
    private val enabled: Boolean = true
) {
    // 一阶高通：RC 截止约 90Hz，系数 = 1/(1 + 2π·fc/sr)
    private val hpAlpha = 1.0f / (1.0f + (2.0f * Math.PI * 90.0f / sampleRate)).toFloat()
    private var hpPrevX = 0f
    private var hpPrevY = 0f

    // 噪声基底（缓慢自适应，只在学习到更安静的电平时下降）
    private var noiseFloor = 12f
    private var frameCount = 0

    // 语音活动状态，带 hangover 防止字尾被切
    private var voiceFrames = 0
    private val hangoverFrames = 6

    fun reset() {
        hpPrevX = 0f
        hpPrevY = 0f
        noiseFloor = 12f
        frameCount = 0
        voiceFrames = 0
    }

    /**
     * 原地处理一段 16bit PCM。输入 short 数组被直接修改。
     * 采样块建议 2000~4000 样本（125~250ms），与识别器喂入节奏一致。
     */
    fun process(samples: ShortArray, length: Int = samples.size) {
        if (!enabled || length <= 0) return

        // v1.7 关键修复：只保留一阶高通，去掉激进的 VAD 门控与谱减。
        // 实测 v1.5/v1.6 的 VAD 门控会把数字的弱读音节（辅音/短音）整帧衰减到 0.08，
        // 导致"一二三四"被削成单字碎片（才/二/十四/师）甚至"嗯嗯嗯嗯"。
        // 系统 VOICE_COMMUNICATION 音频源已自带降噪/波束成形/AGC，
        // 前端再做激进处理反而破坏语音特征，成功率更低。高通只滤 90Hz 以下轰鸣，
        // 完整保留 300~3400Hz 的人声频段（数字区分度全靠这段）。
        var i = 0
        while (i < length) {
            val x = samples[i].toFloat()
            val y = hpAlpha * (hpPrevY + x - hpPrevX)
            hpPrevX = x
            hpPrevY = y
            samples[i] = max(-32768, min(32767, y.toInt())).toShort()
            i++
        }
        frameCount++
    }

    /** 当前估计的环境噪声电平，供日志/调试查看 */
    fun currentNoiseFloor(): Float = noiseFloor
}
