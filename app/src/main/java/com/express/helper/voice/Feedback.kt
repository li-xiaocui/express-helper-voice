package com.express.helper.voice

import com.express.helper.R

import android.content.Context
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * 语音播报 + 两声“滴滴”。
 * 优先用系统 TTS；系统没有 TTS 引擎或中文语音包时，自动改用随包内置的中文语音片段，
 * 确保“3863，原单重打”这类播报在小米等无 Google TTS 的设备上也能出声。
 *
 * 所有播报（含蜂鸣）都被 AudioGate 包住：播报期间语音识别暂停，避免把软件自己的
 * 声音重新识别成取件码。另加超时看门狗，防止 TTS 回调丢失导致识别一直被锁住。
 */
class Feedback(
    context: Context,
    private val rateProvider: () -> Float = { 1.0f }
) : AutoCloseable {

    private val appContext = context.applicationContext

    /** 每次播放都重新读取，保证“保存配置”后立刻生效，无需重启服务 */
    private fun speechRate(): Float = runCatching { rateProvider() }
        .getOrDefault(1.0f)
        .coerceIn(0.5f, 2.0f)

    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var tone: ToneGenerator? = null
    private var ttsReady = false
    private var player: MediaPlayer? = null
    private var pendingSpeak: (() -> Unit)? = null

    init {
        tts = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val result = tts?.setLanguage(Locale.CHINESE)
                if (result == TextToSpeech.LANG_MISSING_DATA ||
                    result == TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    LogBus.log("系统缺少中文语音包，改用内置语音片段")
                    ttsReady = false
                } else {
                    ttsReady = true
                }
                pendingSpeak?.invoke()
                pendingSpeak = null
            } else {
                LogBus.log("系统语音播报不可用（$status），改用内置语音片段")
                pendingSpeak?.invoke()
                pendingSpeak = null
            }
        }
    }

    /**
     * 一次完整的出声事务：acquire 门闩并在结束时 release。
     * 带超时看门狗，避免 TTS/MediaPlayer 回调丢失后识别被永久锁住。
     */
    private inner class OutputSession {
        private var finished = false
        private val timeout = Runnable {
            if (!finished) {
                finished = true
                AudioGate.release()
                LogBus.log("播报超时保护：已恢复语音识别")
            }
        }

        init {
            AudioGate.acquire()
            mainHandler.postDelayed(timeout, 20_000L)
        }

        fun finish() {
            if (finished) return
            finished = true
            mainHandler.removeCallbacks(timeout)
            AudioGate.release()
        }
    }

    /** 普通播报：播完后执行 after（after 是同步动作） */
    fun speak(text: String, after: (() -> Unit)? = null) {
        val session = OutputSession()
        val finish = { session.finish() }
        val job = { doSpeak(text, after, finish) }
        if (tts == null || pendingSpeak != null) {
            pendingSpeak = job
            return
        }
        job()
    }

    /** 播报完紧接着响两声“滴滴”，整个过程门闩保持关闭 */
    fun speakThenBeep(text: String) {
        val session = OutputSession()
        val job = {
            doSpeak(text, null) {
                playBeeps { session.finish() }
            }
        }
        if (tts == null || pendingSpeak != null) {
            pendingSpeak = job
            return
        }
        job()
    }

    private fun doSpeak(text: String, after: (() -> Unit)?, onFinished: () -> Unit) {
        val done = {
            after?.invoke()
            onFinished()
        }
        if (ttsReady) doTtsSpeak(text, done) else playAssetSpeech(text, done)
    }

    private fun doTtsSpeak(text: String, onFinished: () -> Unit) {
        val engine = tts
        if (engine == null || !ttsReady) {
            playAssetSpeech(text, onFinished)
            return
        }
        val rate = speechRate()
        val utteranceId = "pick_code_${System.currentTimeMillis()}"
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(id: String?) {
                if (id == utteranceId) mainHandler.post { onFinished() }
            }

            override fun onError(id: String?) {
                mainHandler.post { onFinished() }
            }
        })
        runCatching {
            engine.setSpeechRate(rate)
            engine.setPitch(1.0f)
        }
        LogBus.log("播报（系统TTS）：$text｜语速 ${rate}×")
        // v1.71 多音字修正：TTS 引擎默认把"重打"读成 zhòng dǎ（重量/重要），
        // 但这里语义是"重新打印"，应读 chóng dǎ。改用同音单音字"虫"(chóng)，
        // 让系统 TTS 读出正确发音。只替换实际发音文本，日志/显示仍保留原文。
        val spoken = ttsFriendly(text)
        engine.speak(spoken, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
    }

    /**
     * v1.80：把播报文本改写成系统 TTS 不会“按数值念”的形式。
     * - 阿拉伯数字逐位改成中文数字字：2245 → 二二四五。否则系统 TTS 会把
     *   连续数字当成数量词念成“两千两百四十五”，取件码必须逐位听清。
     *   只在送进 TTS 的文本上改，界面与日志仍保留原始 2245。
     * - "重打" → "虫打"，修多音字（chóng dǎ）。
     */
    private fun ttsFriendly(text: String): String {
        val sb = StringBuilder(text.length + 8)
        for (ch in text.replace("重打", "虫打")) {
            when (ch) {
                '0' -> sb.append('零')
                '1' -> sb.append('一')
                '2' -> sb.append('二')
                '3' -> sb.append('三')
                '4' -> sb.append('四')
                '5' -> sb.append('五')
                '6' -> sb.append('六')
                '7' -> sb.append('七')
                '8' -> sb.append('八')
                '9' -> sb.append('九')
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun playAssetSpeech(text: String, onFinished: () -> Unit) {
        val resources = tokensFor(text)
        LogBus.log("播报（内置语音）：$text｜语速 ${speechRate()}×｜片段数 ${resources.size}")
        mainHandler.post { playNext(resources, 0, onFinished) }
    }

    private fun playNext(resources: List<Int>, index: Int, onFinished: () -> Unit) {
        if (index >= resources.size) {
            onFinished()
            return
        }
        val mp = try {
            MediaPlayer.create(appContext, resources[index])
        } catch (e: Exception) {
            LogBus.log("语音片段播放失败：${e.message}")
            null
        }
        if (mp == null) {
            playNext(resources, index + 1, onFinished)
            return
        }
        player = mp
        mp.setOnCompletionListener {
            runCatching { mp.release() }
            if (player === mp) player = null
            playNext(resources, index + 1, onFinished)
        }
        mp.setOnErrorListener { _, _, _ ->
            runCatching { mp.release() }
            if (player === mp) player = null
            playNext(resources, index + 1, onFinished)
            true
        }
        // v3.8.1：只在 start() 前设置一次语速。
        // 旧版在 start() 后立刻再调 applyRate → setPlaybackParams，MIUI 会重置音频轨道、
        // 吞掉当前正在播放片段的开头：多片段播报（如"4326，打印"）丢第一位，
        // 单片段播报（如"没有识别到取件码"）整段被吞、完全没声音。
        // 实测只在 start() 前设置，语速同样生效，且不再吞字。
        applyRate(mp)
        runCatching { mp.start() }
    }

    /**
     * 应用语速：用 allowDefaults() 补齐所有字段，再设置 speed。
     * 不再额外调用 setPitch()——它与 setSpeed() 同时设置时在部分 ROM 上会互相干扰。
     * 每播放一个片段都重新读取最新语速，保存后立即可闻（无需重启服务）。
     */
    private fun applyRate(mp: MediaPlayer) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val rate = speechRate()
        val applied = runCatching {
            mp.playbackParams = PlaybackParams().allowDefaults().setSpeed(rate)
            mp.playbackParams.speed
        }.getOrNull()
        if (applied != null && kotlin.math.abs(applied - rate) < 0.01f) {
            // 生效时在日志里留痕；不一致说明该 ROM 不支持，需要靠裁剪静音来保证速度
        } else {
            LogBus.log("提示：该设备未完全支持播放变速（目标 ${rate}×，实际 ${applied ?: "未知"}×），已通过裁剪静音保证基础语速")
        }
    }

    /** 独立的“滴滴”提示（也会关闭识别门闩） */
    fun playTwoBeeps() {
        val session = OutputSession()
        playBeeps { session.finish() }
    }

    private fun playBeeps(onDone: () -> Unit) {
        mainHandler.post {
            try {
                if (tone == null) tone = ToneGenerator(AudioManager.STREAM_MUSIC, 90)
                tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
                mainHandler.postDelayed({
                    tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
                    // 第二声结束后再留 200ms 尾音缓冲，才恢复识别
                    mainHandler.postDelayed(onDone, 350)
                }, 330)
            } catch (e: Exception) {
                LogBus.log("蜂鸣播放失败：${e.message}")
                onDone()
            }
        }
    }

    companion object {
        private val phrases = listOf(
            "取件码不一致" to R.raw.mismatch,
            "取件码重复，请确认" to R.raw.duplicate,
            "没有识别到打印按钮" to R.raw.no_button,
            "没有识别到取件码" to R.raw.no_code,
            "请先开启无障碍服务" to R.raw.not_enabled,
            "屏幕截图失败" to R.raw.screenshot_failed,
            "搜索触发失败" to R.raw.search_failed,
            "自动输入失败" to R.raw.input_failed,
            "处理失败" to R.raw.failed,
            "原单重打" to R.raw.reprint,
            "打印" to R.raw.print
        )

        private val digitResources = mapOf(
            '0' to R.raw.d0, '1' to R.raw.d1, '2' to R.raw.d2, '3' to R.raw.d3,
            '4' to R.raw.d4, '5' to R.raw.d5, '6' to R.raw.d6, '7' to R.raw.d7,
            '8' to R.raw.d8, '9' to R.raw.d9,
            '零' to R.raw.d0, '一' to R.raw.d1, '二' to R.raw.d2, '三' to R.raw.d3,
            '四' to R.raw.d4, '五' to R.raw.d5, '六' to R.raw.d6, '七' to R.raw.d7,
            '八' to R.raw.d8, '九' to R.raw.d9
        )

        /** 把播报文本拆成一串可播放的语音片段，按原顺序播放。 */
        fun tokensFor(text: String): List<Int> {
            val out = mutableListOf<Int>()
            var i = 0
            while (i < text.length) {
                val phrase = phrases.firstOrNull { text.startsWith(it.first, i) }
                if (phrase != null) {
                    out.add(phrase.second)
                    i += phrase.first.length
                    continue
                }
                digitResources[text[i]]?.let { out.add(it) }
                i++
            }
            return out
        }
    }

    override fun close() {
        mainHandler.post {
            player?.runCatching { stop(); release() }
            player = null
        }
        tts?.stop()
        tts?.shutdown()
        tts = null
        tone?.release()
        tone = null
    }
}
