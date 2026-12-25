package com.express.helper.voice

import android.content.Context
import java.io.File
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineZipformerCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineWenetCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineStream

/**
 * 持续监听麦克风。优先使用系统语音识别；如果设备没有系统引擎（常见于国产 ROM），
 * 自动切换到随包内置的 sherpa-onnx Zipformer 离线中文识别，全程不联网、不保存音频。
 *
 * v1.8 升级（换模型）：
 * - Zipformer 14M Transducer → Zipformer Small CTC int8（真机实测中文 CER 22.6%→16.6%，
 *   噪音环境 29.2%→19.5%，是噪音快递站场景的最优小模型，且体积从 25MB→26MB 几乎不变）
 * - CTC 是单文件模型，无需 encoder/decoder/joiner 三件套；numThreads=1（小模型多线程反而更慢）
 * - CTC 不支持 hotwords，去掉热词配置；数字映射全部在结果后处理层（DIGIT_MAP）完成
 *
 * v1.9 升级（识别确认 + 防误点）：
 * - 在线识别加二次确认：CTC 流式中间态会被后续音频改写，连续两轮都提到 4 位才触发，
 *   避免把"一二三酒"这类中间态当成最终码；700ms 超时兜底防漏识别。
 * - DIGIT_MAP 补近音字（另/要/腰/仨/事/市/漆/坝/旧），提高噪音下谐音容错。
 *
 * v1.10 升级（搜索防误点最终修复）：
 * - 真机截图确认圆通顶部无独立搜索按钮，搜索键=输入法键盘右下角蓝色"搜索"
 *   （输入框 IME action）。改为直接 ACTION_IME_ENTER，全程不点击任何节点，
 *   彻底杜绝 v1.9 误点 × 清除/退格键把 4 位码删成 3 位的问题。
 *
 * v1.11 升级（修复"说话完全没反应"）：
 * - 根因一：v1.9 引入的"二次确认"状态机（pendingCode）要求连续两轮都提到4位，
 *   CTC 流式文本会被后续音频改写，候选反复被覆盖导致识别不触发。回退到 v1.8
 *   已验证可用的即时触发（提取到4位立即执行，冷却 1.5s）。
 * - 根因二：AudioGate 门闩只靠播报回调 release，回调一旦丢失就永久 busy，
 *   识别线程每帧 continue 直接"失聪"。加入 8s 自保护超时强制解锁。
 * - 加入 5 秒识别心跳日志（含麦克风峰值/是否播报中），下次可一眼定位是
 *   "线程没启动"还是"没捕捉到声音"。
 *
 * v1.13 根因修复（"识别不到数字"，麦克风有声音但模型不出字）：
 * - sherpa-onnx 的 OnlineStream.acceptWaveform(FloatArray, Int) 第二个参数是
 *   sampleRate，不是样本数。此前传 read=4000，被当成 4kHz 音频重采样为 16kHz，
 *   声音被拉慢 4 倍，CTC 模型全程输出空文本。改为固定传 16000。
 * - 首次拿到非空识别文本时打印原始输出，便于当场确认识别链路是否真的在工作。
 */
class SpeechManager(
    private val context: Context,
    private val onDigits: (String) -> Unit
) : RecognitionListener {

    private val app = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var offlineThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    @Volatile private var running = false
    private var lastTriggerAt = 0L

    // v1.6：跨断句的数字片段累积。噪音环境下说数字会被停顿切成多段
    // （如"五…零二…一"），单段不足 4 位，需要暂存后拼接再触发。
    private val digitBuffer = StringBuilder()
    private var lastDigitAt = 0L

    // v1.9 二次确认状态机已在 v1.11 回退，保留字段仅为兼容引用，不再参与触发。
    private var pendingCode: String? = null
    private var pendingAt = 0L

    // v1.11：识别心跳诊断。识别线程持续更新峰值，独立定时器汇总。
    // v3.8.1：心跳不再写 LogBus（每 5 秒一条会把业务日志冲光），只更新内存快照，
    // 需要时由「日志」页的「抓取诊断」按钮主动写入，或异常时自动附上。
    @Volatile private var lastAudioPeak = 0
    @Volatile private var lastAudioRms = 0
    @Volatile private var lastAudioAt = 0L
    @Volatile private var lastVadProb = 0f   // v3.7：供诊断快照观察 VAD 是否在挡噪声
    private val heartbeat = object : Runnable {
        override fun run() {
            if (!running) return
            val idleMs = if (lastAudioAt == 0L) -1L else System.currentTimeMillis() - lastAudioAt
            Diagnostics.text =
                "识别心跳：峰值 $lastAudioPeak/RMS $lastAudioRms/VAD ${"%.2f".format(lastVadProb)}" +
                "｜${idleMs}ms 前有音频｜播报中=${AudioGate.isBusy}"
            Diagnostics.updatedAt = System.currentTimeMillis()
            mainHandler.postDelayed(this, 5000L)
        }
    }

    val isRunning: Boolean get() = running

    fun start() {
        if (running) return
        running = true
        // v1.70：按用户所选引擎走。离线模式优先（不弹系统语音授权框、不联网、抗噪好）；
        // 系统引擎模式才用 SpeechRecognizer（小米=小爱同学，首次会弹系统授权框）。
        val useSystem = SettingsStore(app).asrEngine == ENGINE_SYSTEM &&
            SpeechRecognizer.isRecognitionAvailable(app)
        if (useSystem) {
            LogBus.log("使用系统语音识别引擎")
            createRecognizer()
            startListening()
        } else {
            LogBus.log("使用内置 sherpa-onnx 离线识别")
            offlineThread = Thread { runOffline() }.apply {
                isDaemon = true
                name = "PickCodeOnlineAsr"
                start()
            }
        }
        LogBus.log("麦克风监听已开启")
        mainHandler.post(heartbeat)
    }

    fun stop() {
        running = false
        pendingCode = null
        digitBuffer.setLength(0)
        mainHandler.removeCallbacks(heartbeat)
        mainHandler.removeCallbacksAndMessages(null)
        recognizer?.stopListening()
        recognizer?.destroy()
        recognizer = null
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        audioRecord?.release()
        audioRecord = null
        offlineThread?.interrupt()
        offlineThread = null
        LogBus.log("麦克风监听已停止")
    }

    private fun createRecognizer() {
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(app).also {
            it.setRecognitionListener(this)
        }
    }

    private fun startListening() {
        if (!running) return
        // 播报期间不发起新的系统识别，等播报结束后再开始
        if (AudioGate.isBusy) {
            mainHandler.postDelayed({ startListening() }, 300)
            return
        }
        val r = recognizer ?: return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            // v3.4：900 → 650ms，说完了别让系统引擎再干等 0.25s
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 300)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 650)
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                650
            )
        }
        try {
            r.startListening(intent)
        } catch (e: Exception) {
            LogBus.log("启动识别失败：${e.message}")
            scheduleRestart(1500)
        }
    }

    /**
     * v2.0：非流式整句识别，彻底替换掉流式 CTC。
     *
     * 为什么要换：流式 CTC 边听边出字，同一段音频被反复解码覆盖，
     * 真机日志出现"八→八八""九→九九"的重复字，拼出来的取件码经常错。
     * 改为：自己用能量检测判断一句话的开始和结束，把整句音频攒够后
     * 一次性喂给 Paraformer 非流式模型解码 —— 一次成稿，不会重复。
     *
     * 端点策略（纯本地、零依赖）：
     * - 峰值 > [VOICE_ON_THRESHOLD] 视为开始说话，开始攒音频；
     * - 说话中连续 [SILENCE_END_MS] 毫秒低于 [VOICE_OFF_THRESHOLD] 视为说完；
     * - 说完立即整句识别；最长 [MAX_UTTERANCE_MS] 强制截断，防止一直说个不停。
     */
    private fun runOffline() {
        var recognizer: OfflineRecognizer? = null
        var vad: Vad? = null
        try {
            // v3.6：模型不再随包预装，统一由 ModelLoader 从 filesDir 加载；
            // 没下载就抛 ModelMissingException，提示用户去模型页下载。
            val selected = ModelCatalog.byId(SettingsStore(app).asrModelId)
            if (selected.installedDir(app) == null) {
                LogBus.log("语音模型「${selected.name}」尚未下载，请在「模型」页下载后再开启监听")
                LogBus.log("识别未启动：缺少模型")
                return
            }
            val loaded = ModelLoader.create(app, SettingsStore(app).asrModelId)
            recognizer = loaded.recognizer
            LogBus.log("非流式识别已就绪（${loaded.modelName}，整句一次识别）")

            // v3.7：Silero VAD。用神经网络判断"这帧是不是人声"，替代/旁挂纯能量门限。
            // 电视声、背景人声的能量和人声一样高，但 VAD 会判成非语音，从而挡掉
            // 凌晨日志里那种"每隔4秒把电视声识别成整句"的空转。
            // 模型 208KB 放 assets，失败时降级为原来的纯能量判断，不影响可用性。
            try {
                val silero = SileroVadModelConfig(
                    model = "vad/silero_vad.int8.onnx",
                    threshold = 0.5f,
                    minSilenceDuration = 0.25f,
                    minSpeechDuration = 0.1f,
                    windowSize = 512,
                    maxSpeechDuration = 5.0f
                )
                vad = Vad(
                    app.assets,
                    VadModelConfig(sileroVadModelConfig = silero, sampleRate = 16000, numThreads = 1)
                )
                LogBus.log("Silero VAD 已就绪（人声检测门控开启）")
            } catch (e: Exception) {
                LogBus.log("Silero VAD 加载失败，降级为能量门控：${e.message}")
                vad = null
            }

            val minBuffer = AudioRecord.getMinBufferSize(
                16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuffer <= 0) {
                LogBus.log("麦克风初始化失败")
                return
            }
            var record = createAudioRecord(minBuffer)
            audioRecord = record
            record.startRecording()
            LogBus.log("麦克风已开启（噪音环境增强模式）")

            // v3.7.1：锁屏自愈。MIUI/Android 锁屏后会把 AudioRecord 掐断，
            // read() 从此持续返回 -1/0，旧版线程就一直空转 —— 解锁后表现为
            // "识别失效，必须手动重开监听"。这里连续读不到数据超过阈值就
            // 释放并重建 AudioRecord，解锁后无需任何手动操作即可恢复。
            var badReads = 0
            var recoveryCount = 0

            val noiseFilter = NoiseFilter(sampleRate = 16000, enabled = true)
            val shortBuf = ShortArray(1600) // 100ms @16k
            var wasBusy = false

            // v2.10：自适应语音检测阈值。
            // 老机（如 Redmi Note 10 Pro / MIUI14）的 VOICE_COMMUNICATION 音频源
            // 带激进 AGC/降噪，实测人声峰值只有 50~300，固定 900 阈值几乎摸不到，
            // 导致"说话没反应"。改为按环境底噪动态校准，新老机型自动适配。
            // v3.5 底噪估计：用 2 秒窗口内的“最低峰值”作为环境底噪。
            // 之前在“没说话”时才学习，而噪声本身就高过阈值 → 永远处于“说话”状态 →
            // 底噪永远学不到（真机日志：底噪恒为 61，实测噪声 200~400）。
            // 改用窗口最低值后，无论当前是否在说话，都能拿到安静的间隙电平。
            var floorPeak = 60f
            var floorBootWindows = 0
            var winMin = Int.MAX_VALUE
            var winCount = 0
            var voiceOnThreshold = VOICE_ON_THRESHOLD
            var voiceOffThreshold = VOICE_OFF_THRESHOLD
            var framePeakMin = Int.MAX_VALUE
            var framePeakMax = 0

            // 一句语音的累积缓冲（Float，16kHz）
            var utterance = FloatArray(16000 * 6) // 初始 6 秒
            var utteranceLen = 0
            var speaking = false
            var lastVoiceAt = 0L
            var utteranceStartAt = 0L
            // v3.4：本轮是否已做过“提前判定”探测（每句只探一次，避免重复解码）
            var probed = false
            // v3.5：连续过门限的帧数 + 开口前的环形预录缓冲（补字头用）
            var loudFrames = 0
            // v1.96：预录从 1 帧扩到 4 帧（400ms）。用户反馈数字“5”在首位时
            // 有时识别不到：'wu' 是零声母轻起音，能量过门限时字头已过去 100ms 以上，
            // 旧的 100ms 预录 + 两帧起判会把第一个“五”切掉，整句少一位。
            val prerollRing = ArrayDeque<FloatArray>()
            // v3.7：VAD 连续判定为"人声"的帧数。开口必须同时满足能量门限和 VAD，
            // 双门限把电视/背景声挡在门外。vad==null 时视为全部通过（降级路径）。
            var vadVoiceFrames = 0
            // v3.7.1：VAD 连续判定为"非人声"的帧数。说话尾声 VAD 会比 RMS 更早落下来，
            // 用它把提前判定从 550ms 缩到 380ms；VAD 未加载或还在说话时不受影响。
            var vadSilenceFrames = 0

            fun appendSamples(data: FloatArray, count: Int) {
                if (utteranceLen + count > utterance.size) {
                    utterance = utterance.copyOf(utteranceLen + count + 16000 * 4)
                }
                System.arraycopy(data, 0, utterance, utteranceLen, count)
                utteranceLen += count
            }

            fun decodeUtterance() {
                if (utteranceLen < 16000 * 2 / 10) { // 少于 0.2 秒，当作噪声丢弃
                    utteranceLen = 0
                    return
                }
                val r = recognizer ?: return
                val stream = r.createStream()
                val decodeStart = System.currentTimeMillis()
                try {
                    // v2.3：裁掉尾部静音再送模型。实测 15 段音频裁剪后识别结果完全一致，
                    // 但送入的音频从约 2.0s 缩到 1.2s，推理量更少、响应更快。
                    val effectiveLen = trimTailSilence(utterance, utteranceLen)
                    // acceptWaveform(FloatArray, Int) 第二参数是 sampleRate，不是长度；
                    // 必须先裁掉尾部空白，只把真实音频送进去。
                    val audio = utterance.copyOf(effectiveLen)
                    // v3.2：峰值归一化。老机麦克风电平常常只有满量程的 1%~6%
                    // （实测峰值 0.012~0.06），模型对这么小的振幅特征区分度很差，
                    // 数字会被听成别的字。统一放大到 0.6 再送模型，不改变音色与信噪比。
                    val gain = normalizeInPlace(audio)
                    stream.acceptWaveform(audio, 16000)
                    r.decode(stream)
                    val text = r.getResult(stream).text.orEmpty().trim()
                    val cost = System.currentTimeMillis() - decodeStart
                    LogBus.log("整句识别：$text（音频 ${effectiveLen / 16}ms，增益 ${"%.1f".format(gain)}×，推理 ${cost}ms｜采集峰值 $framePeakMin~$framePeakMax｜RMS 门限 $voiceOnThreshold/底噪均值 ${floorPeak.toInt()}）")
                    framePeakMin = Int.MAX_VALUE
                    framePeakMax = 0
                    if (text.isNotBlank()) onRecognized(text, offline = true)
                } finally {
                    runCatching { stream.release() }
                    utteranceLen = 0
                    speaking = false
                    probed = false
                }
            }

            /**
             * v3.4：提前判定。收尾静音其实要等 [SILENCE_END_FAST_MS]（700ms），
             * 但 4 位数一般 1.2s 就说完了 —— 那 200~300ms 完全是白等。
             * 这里在静音满 [EARLY_PROBE_MS] 时先试解一次：只要能稳定解出 4 位，
             * 立刻出结果；解不出就继续攒到 700ms 走原流程，识别结果不受影响。
             *
             * 探测期间用户已经闭嘴了，就算解码占住 100ms 也不会丢有效音频。
             */
            fun probeAndMaybeFinish(): Boolean {
                val r = recognizer ?: return false
                if (utteranceLen < 16000 * 4 / 10) return false
                val stream = r.createStream()
                return try {
                    val effectiveLen = trimTailSilence(utterance, utteranceLen)
                    val probe = utterance.copyOf(effectiveLen)
                    normalizeInPlace(probe)
                    stream.acceptWaveform(probe, 16000)
                    r.decode(stream)
                    val text = r.getResult(stream).text.orEmpty().trim()
                    val code = extractFourDigits(text)
                    if (code == null) {
                        false
                    } else {
                        LogBus.log("提前判定：$text → $code（省掉收尾静音等待）")
                        utteranceLen = 0
                        speaking = false
                        onRecognized(text, offline = true)
                        true
                    }
                } catch (e: Exception) {
                    false
                } finally {
                    runCatching { stream.release() }
                }
            }

            while (running && !Thread.currentThread().isInterrupted) {
                val read = record.read(shortBuf, 0, shortBuf.size)
                if (read <= 0) {
                    // 连续读失败才计数，偶发 0 帧不动。每帧 100ms，60 帧 ≈ 6 秒。
                    badReads++
                    if (badReads >= BAD_READS_TO_RECOVER) {
                        badReads = 0
                        recoveryCount++
                        LogBus.log("麦克风连续 ${BAD_READS_TO_RECOVER * 100}ms 无数据（疑似锁屏被掐断），第 $recoveryCount 次自动重建")
                        try { record.stop() } catch (_: Exception) {}
                        runCatching { record.release() }
                        Thread.sleep(300)
                        if (!running) break
                        val replacement = createAudioRecord(minBuffer)
                        replacement.startRecording()
                        record = replacement
                        audioRecord = replacement
                        LogBus.log("麦克风已自动重建，监听恢复")
                    }
                    continue
                }
                badReads = 0

                var peak = 0
                var sumSq = 0.0
                var pi = 0
                while (pi < read) {
                    val v = shortBuf[pi].toInt()
                    val a = kotlin.math.abs(v)
                    if (a > peak) peak = a
                    sumSq += v.toDouble() * v.toDouble()
                    pi++
                }
                // v3.5：门限改用 RMS。峰值对敲桌子、开关门这类单点尖峰太敏感，
                // 真机上噪声峰值 200~700 却把阈值 444 顶破，于是一直判成"在说话"。
                // RMS 反映的是这一帧的能量，人声和噪声的区分度大得多。
                val rms = kotlin.math.sqrt(sumSq / read).toInt()
                lastAudioRms = rms
                lastAudioPeak = peak
                lastAudioAt = System.currentTimeMillis()
                if (peak < framePeakMin) framePeakMin = peak
                if (peak > framePeakMax) framePeakMax = peak

                // v3.5：底噪跟踪重写。旧实现只在 peak < voiceOffThreshold 时才按 2% 学习，
                // 底噪一旦被估低就再也涨不回来 —— 真机日志里底噪实测 200~320、
                // 估算值却卡在 62、阈值 249，于是噪声全程被当成"在说话"，
                // 一句攒到 8 秒被强制截断，识别出一堆"没有没有"。
                // 现在：低于估算值就快速下探（0.85/0.15），高于估算值则每帧只抬 0.2%，
                // 人声的短暂大峰值不会把门槛顶起来；且只在"没在说话"时学习。
                // 2 秒一个窗口，取窗口内最低峰值；开机头三个窗口直接采信（快速校准环境）
                winCount++
                if (rms < winMin) winMin = rms
                if (winCount >= 20) {
                    val wm = if (winMin == Int.MAX_VALUE) rms.toFloat() else winMin.toFloat()
                    when {
                        floorBootWindows < 3 -> { floorPeak = wm; floorBootWindows++ }
                        wm < floorPeak -> floorPeak = floorPeak * 0.6f + wm * 0.4f
                        // 没有更安静的间隙就不再下调，每秒最多上抬 0.2%，
                        // 防止一整段连续说话把门槛顶上去
                        else -> floorPeak *= 1.004f
                    }
                    floorPeak = floorPeak.coerceIn(20f, 4000f)
                    winMin = Int.MAX_VALUE
                    winCount = 0
                    voiceOnThreshold = (floorPeak * 3.0f).toInt()
                        .coerceIn(MIN_RMS_ON, MAX_RMS_ON)
                    voiceOffThreshold = (floorPeak * 1.8f).toInt()
                        .coerceIn(MIN_RMS_OFF, MAX_RMS_OFF)
                }

                // 播报期间彻底丢弃音频，避免把自身播报声当成取件码
                if (AudioGate.isBusy) {
                    if (!wasBusy) {
                        LogBus.log("播报中，已暂停语音识别（不采集自身声音）")
                        wasBusy = true
                    }
                    utteranceLen = 0
                    speaking = false
                    loudFrames = 0
                    vadVoiceFrames = 0
                    prerollRing.clear()
                    continue
                }
                if (wasBusy) {
                    LogBus.log("播报结束，已恢复语音识别")
                    wasBusy = false
                }

                noiseFilter.process(shortBuf, read)
                val chunk = FloatArray(read) { shortBuf[it] / 32768f }
                val now = System.currentTimeMillis()

                // v3.7：把这一帧切成 512 样本窗口送 VAD，取最大概率。
                // compute() 期望恰好 VAD_WINDOW 个样本，不足的尾巴跳过。
                // vad==null（加载失败降级）时概率视为 1，等效关掉 VAD 门控。
                var frameVadProb = 1f
                val v = vad
                if (v != null) {
                    frameVadProb = 0f
                    var off = 0
                    while (off + VAD_WINDOW <= read) {
                        val win = FloatArray(VAD_WINDOW) { chunk[off + it] }
                        runCatching { v.compute(win) }.getOrNull()?.let { p ->
                            if (p > frameVadProb) frameVadProb = p
                        }
                        off += VAD_WINDOW
                    }
                }
                lastVadProb = frameVadProb

                if (rms >= voiceOnThreshold) loudFrames++ else loudFrames = 0
                if (frameVadProb >= VAD_THRESHOLD) {
                    vadVoiceFrames++
                    vadSilenceFrames = 0
                } else {
                    vadVoiceFrames = 0
                    vadSilenceFrames++
                }

                if (!speaking) {
                    // v3.7：能量 + VAD 双门限。电视声/背景人声能量够但 VAD 判非人声，
                    // 被挡在这里，不再攒句、不再空转整句识别。
                    val vadOk = vad == null || vadVoiceFrames >= VAD_FRAMES_TO_START
                    // 连续两帧（约 200ms）过门槛才算"开口"，单帧尖峰（敲桌子、开关门）不算
                    if (loudFrames >= LOUD_FRAMES_TO_START && vadOk) {
                        speaking = true
                        utteranceStartAt = now
                        utteranceLen = 0
                        probed = false
                        framePeakMin = Int.MAX_VALUE
                        framePeakMax = 0
                        // v1.96：补上触发前最多 400ms 的音频，避免吞掉轻起音的字头（如“五”）
                        for (pc in prerollRing) appendSamples(pc, pc.size)
                        prerollRing.clear()
                        lastVoiceAt = now
                        LogBus.log("检测到语音开始，开始采集整句（能量阈值 $voiceOnThreshold，底噪 ${floorPeak.toInt()}，VAD 概率 ${"%.2f".format(frameVadProb)}）")
                        appendSamples(chunk, read)
                    }
                } else {
                    // 轻声尾音仍在说话区间内保留一小段，避免吞掉字尾
                    appendSamples(chunk, read)
                    if (rms >= voiceOffThreshold) lastVoiceAt = now
                    val silenceMs = now - lastVoiceAt
                    val spokenMs = now - utteranceStartAt
                    // v2.3 动态端点：四位码说完约 1.2s，已攒够语音时用短静音 450ms
                    // 快速触发；刚开始说话（<0.8s）仍用 900ms，避免字间停顿被误判成句尾。
                    val silenceNeeded =
                        if (spokenMs >= SHORT_UTTERANCE_MS) SILENCE_END_FAST_MS else SILENCE_END_MS
                    // 提前判定：静音刚满 EARLY_PROBE_MS 就先试解一次，
                    // 能解出完整四位码就直接结束，不必再等满 700ms。
                    // v3.7.1：VAD 比 RMS 更早察觉"说完了"，连续 N 帧非人声即可提前试解。
                    // 关键安全性质：probeAndMaybeFinish 解不出完整四位码就返回 false 继续采集，
                    // 所以提前只会让"已经说完整的码"更快出结果，不会切掉尾音或降低成功率。
                    val vadEarlyReady = vad != null &&
                        vadSilenceFrames >= VAD_SILENCE_FRAMES_TO_PROBE &&
                        silenceMs >= EARLY_PROBE_VAD_MS
                    if (!probed && spokenMs >= SHORT_UTTERANCE_MS &&
                        (silenceMs >= EARLY_PROBE_MS || vadEarlyReady)
                    ) {
                        probed = true
                        if (probeAndMaybeFinish()) continue
                    }
                    when {
                        silenceMs >= silenceNeeded -> {
                            LogBus.log("静音 ${silenceMs}ms（阈值 ${silenceNeeded}ms），判定说完，开始整句识别")
                            decodeUtterance()
                        }
                        spokenMs >= MAX_UTTERANCE_MS -> {
                            LogBus.log("语音超过 ${MAX_UTTERANCE_MS / 1000}s，强制截断识别")
                            decodeUtterance()
                        }
                    }
                }
                // v1.96：未开口时把本帧放进环形预录缓冲，供“开口”时补字头（最多 400ms）
                if (!speaking) {
                    prerollRing.addLast(chunk)
                    while (prerollRing.size > PREROLL_CHUNKS) prerollRing.removeFirst()
                } else {
                    prerollRing.clear()
                }
            }
        } catch (e: Throwable) {
            if (running) LogBus.log("离线识别异常：${e.message}｜现场：${Diagnostics.text}")
        } finally {
            try {
                audioRecord?.stop()
            } catch (_: Exception) {
            }
            audioRecord?.release()
            audioRecord = null
            runCatching { recognizer?.release() }
            runCatching { vad?.release() }
        }
    }

    /**
     * v3.2：音频源改为 VOICE_RECOGNITION 优先。
     *
     * 真机取证（Redmi M2007J17C / Android 12 / MIUI 14）：
     * 之前优先用 VOICE_COMMUNICATION（通话优化，自带 AEC+NS+AGC），
     * 这台机器的 AGC 把人声压到峰值 20~300（正常应在 2000 以上），
     * 模型收到的音频电平只有满量程的 1%，识别出来是"小姑娘""今年这个深夜是在"
     * 这类无关句子 —— 不是模型不行，是信号被系统降噪吃掉了。
     *
     * VOICE_RECOGNITION 按 Android 定义就是给语音识别用的，
     * 不做 AGC/降噪，保留原始动态范围；失败再回退 MIC，最后才用 VOICE_COMMUNICATION。
     */
    private fun createAudioRecord(minBuffer: Int): AudioRecord {
        val ordered = listOf(
            MediaRecorder.AudioSource.VOICE_RECOGNITION to "语音识别专用麦克风（保留原始动态）",
            MediaRecorder.AudioSource.MIC to "普通麦克风",
            MediaRecorder.AudioSource.VOICE_COMMUNICATION to "通讯级麦克风（系统降噪/AGC）"
        )
        for ((source, desc) in ordered) {
            val r = AudioRecord(
                source, 16000, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, minBuffer * 2
            )
            if (r.state == AudioRecord.STATE_INITIALIZED) {
                LogBus.log("麦克风音频源：$desc")
                return r
            }
            runCatching { r.release() }
        }
        throw IllegalStateException("无法初始化麦克风")
    }

    private fun scheduleRestart(delayMs: Long) {
        if (!running) return
        mainHandler.postDelayed({
            if (!running) return@postDelayed
            createRecognizer()
            startListening()
        }, delayMs)
    }

    private fun onRecognized(text: String, offline: Boolean) {
        // 播报期间到达的识别结果一律丢弃（可能是上一轮系统识别捕获的自身声音）
        if (AudioGate.isBusy) {
            LogBus.log("播报期间结果已丢弃：$text")
            return
        }
        val now = System.currentTimeMillis()

        // v1.6：先从整句里直接提取 4 位（最常见、最可靠）
        val digits = extractFourDigits(text)
        if (digits != null) {
            digitBuffer.setLength(0)
            LogBus.log("听到${if (offline) "（离线）" else ""}：$text → $digits")
            if (now - lastTriggerAt > 2500L) {
                lastTriggerAt = now
                pendingCode = null
                mainHandler.post { onDigits(digits) }
            }
            return
        }

        // v1.14 关键修复：杂字片段不再清空已累积的数字。
        // 旧版任何一段非纯数字（哪怕只是模型把"四"听成"是"）都会 setLength(0)，
        // 于是"五"+"零八"+"是"三段里最后一段把前两位直接抹掉，成功率大幅下降。
        // 现在只按时间窗判断新一轮，单个杂字片段一律跳过。
        val fragment = extractDigitFragment(text)
        if (fragment == null) {
            LogBus.log("忽略${if (offline) "（离线）" else ""}：$text（未提取到数字，保留已累积 ${digitBuffer.length} 位）")
            if (digitBuffer.isNotEmpty() && now - lastDigitAt > FRAGMENT_TIMEOUT_MS) {
                digitBuffer.setLength(0)
                LogBus.log("超过 ${FRAGMENT_TIMEOUT_MS / 1000} 秒无新数字片段，已清空缓冲")
            }
            return
        }
        // 距上一段超过 10 秒才视为新一轮：用户念取件码常常逐位停顿，3 秒太短会丢片段
        if (digitBuffer.isNotEmpty() && now - lastDigitAt > FRAGMENT_TIMEOUT_MS) digitBuffer.setLength(0)
        digitBuffer.append(fragment)
        lastDigitAt = now
        LogBus.log("数字片段${if (offline) "（离线）" else ""}：$text → $fragment（已累积 ${digitBuffer.length} 位）")

        if (digitBuffer.length >= 4) {
            val code = digitBuffer.substring(0, 4)
            digitBuffer.setLength(0)
            LogBus.log("片段拼成取件码：$code")
            if (now - lastTriggerAt > 2500L) {
                lastTriggerAt = now
                pendingCode = null
                mainHandler.post { onDigits(code) }
            }
        }
    }

    /**
     * 从片段中提取 1~3 位数字（用于跨断句拼接）。
     * v1.14：允许夹杂少量无法映射的杂字（如模型把"是""呢"误当成数字读音），
     * 只跳过它们而不整段作废；但数字必须占有效字符的一半以上，
     * 且全中文结果（如"打印""原单重打"）一个数字都映射不出，仍会被拒绝。
     */
    private fun extractDigitFragment(raw: String): String? {
        var s = raw.trim()
        var changed = true
        while (changed) {
            changed = false
            for (w in FILLER_WORDS) {
                if (s.startsWith(w)) { s = s.removePrefix(w).trim(); changed = true; break }
                if (s.endsWith(w)) { s = s.removeSuffix(w).trim(); changed = true; break }
            }
        }
        if (s.isEmpty() || s.length > 8) return null
        val digits = StringBuilder()
        var meaningful = 0
        for (ch in s) {
            if (ch.isWhitespace() || ch in "，,、。.-—_/\\'\"“”") continue
            meaningful++
            if (ch in '0'..'9') { digits.append(ch); continue }
            DIGIT_MAP[ch]?.let { digits.append(it) }
        }
        val value = digits.toString()
        if (value.length !in 1..3) return null
        if (meaningful == 0 || value.length.toFloat() / meaningful < 0.5f) return null
        return value
    }

    override fun onReadyForSpeech(params: Bundle?) {}
    override fun onBeginningOfSpeech() {}
    override fun onRmsChanged(rmsdB: Float) {}
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() {}

    override fun onError(error: Int) {
        if (!running) return
        if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
            LogBus.log("语音识别中断（${errorText(error)}），正在重启")
        }
        scheduleRestart(600)
    }

    override fun onResults(results: Bundle?) {
        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            ?.firstOrNull().orEmpty()
        if (text.isNotBlank()) onRecognized(text, offline = false)
        scheduleRestart(200)
    }

    override fun onPartialResults(partialResults: Bundle?) {}
    override fun onEvent(eventType: Int, params: Bundle?) {}

    companion object {
        /**
         * 语音端点阈值。快递站环境底噪较高，阈值取经验值：
         * 峰值超过 [VOICE_ON_THRESHOLD] 认为在说话；低于 [VOICE_OFF_THRESHOLD] 认为静音。
         */
        private const val VOICE_ON_THRESHOLD = 900      // 兼容旧引用（峰值时代的上限）
        private const val VOICE_OFF_THRESHOLD = 400
        // v3.5：改按 RMS 判门限。安静房间底噪 RMS 约 20~60，快递站 80~200，
        // 人声 RMS 通常在 800 以上，两者区分度远好于峰值。
        private const val MIN_RMS_ON = 160
        private const val MAX_RMS_ON = 2600
        private const val MIN_RMS_OFF = 90
        private const val MAX_RMS_OFF = 1400
        // v2.10：自适应下限。老机 VOICE_COMMUNICATION 峰值常年 50~300，
        // 阈值必须能降到这个区间，否则永远触发不了"语音开始"。
        private const val MIN_VOICE_ON = 180
        private const val MIN_VOICE_OFF = 80
        private const val SILENCE_END_MS = 900L         // 刚开始说话时：静音 0.9s 才算说完（防字间停顿误判）
        // v3.2：450ms → 700ms。真机日志里"一二三四"被 500ms 静音切成
        // "二三四"+"一"两段，拼接后变成 2341 —— 断句太早是数字错乱的主因之一。
        // 四位数字连读中间不会停顿 0.7s，提高后只多等 250ms，换来不切碎。
        private const val SILENCE_END_FAST_MS = 700L    // 已攒够语音时的收尾静音
        private const val SHORT_UTTERANCE_MS = 800L     // 不足 0.8s 的语音按长端点处理
        /**
         * v3.4：提前判定阈值。静音满 550ms 先试解一次，解出完整 4 位就立刻结束，
         * 解不出再继续攒到 [SILENCE_END_FAST_MS]，识别结果与原来完全一致。
         */
        private const val EARLY_PROBE_MS = 550L
        /**
         * v3.7.1：VAD 确认说完后的更早试解阈值。VAD 对"尾音结束"比能量静音敏感得多，
         * 连续 3 帧（约 300ms）判非人声 + 静音至少 340ms 就试解，比纯能量提前约 200ms。
         * 解不出四位码会继续采集，因此不影响成功率。
         */
        private const val VAD_SILENCE_FRAMES_TO_PROBE = 3
        private const val EARLY_PROBE_VAD_MS = 340L
        /** v3.7.1：连续多少帧（100ms/帧）读不到数据就重建麦克风（锁屏被掐断自愈） */
        private const val BAD_READS_TO_RECOVER = 60
        /** v3.5：连续多少帧（100ms/帧）超过出发阈值才算真的开口 */
        private const val LOUD_FRAMES_TO_START = 2
        /** v3.7：VAD 概率门限与连续帧数。开口要能量和 VAD 双门限同时满足。
         *  0.35 偏低是为了不漏掉轻声/老机弱音；连续 2 帧挡掉偶发噪声尖峰。 */
        private const val VAD_THRESHOLD = 0.35f
        private const val VAD_FRAMES_TO_START = 2
        private const val VAD_WINDOW = 512              // Silero VAD 输入窗口（样本数）
        /** v1.96：开口前最多保留 4 帧（400ms）预录音频，补齐数字首字轻起音（如“5”）。 */
        private const val PREROLL_CHUNKS = 4
        // v3.7.1：4s → 2.6s。四位码连读 1.2s、逐位停顿也不超过 2s，2.6s 留足余量；
        // 万一环境声漏过 VAD，推理音频从 4.4s 缩到 2.6s，推理耗时直接省约 40%。
        private const val MAX_UTTERANCE_MS = 2600L

        /**
         * v2.3：裁掉整句尾部静音，只把真实语音送进模型。
         * 从后往前找最后一个"有声音"的 10ms 帧，其后只保留 150ms 尾音余量。
         * 实测 15 段数字音频裁剪前后识别结果完全一致，但推理音频时长减半。
         */
        private fun trimTailSilence(data: FloatArray, len: Int): Int {
            val frame = 160                       // 10ms @16k
            // v2.10：从 0.012 降到 0.004。0.012 折算短整型峰值约 393，
            // 老机 AGC 压缩后的人声（峰值 200~300）会被整段裁掉，只剩 230ms 碎片。
            val threshold = 0.004f                // 保留老机的弱读音节
            val keepTail = 1600                   // 保留 100ms 尾音，防止吞掉字尾
            var lastVoiceSample = 0
            var start = 0
            while (start + frame <= len) {
                var peak = 0f
                var i = start
                while (i < start + frame) {
                    val a = kotlin.math.abs(data[i])
                    if (a > peak) peak = a
                    i++
                }
                if (peak >= threshold) lastVoiceSample = start + frame
                start += frame
            }
            return if (lastVoiceSample == 0) len
                   else kotlin.math.min(len, lastVoiceSample + keepTail)
        }

        /**
         * v3.2：把整句音频按峰值放大到 [TARGET_PEAK]，就地修改。
         *
         * 为什么需要：不同机型麦克风电平差异极大。新机说话峰值常在 0.2~0.6，
         * 而老机经过系统 AGC 后只有 0.01~0.06，模型对这么小的振幅几乎分辨不出
         * 声母差异，四位数字很容易听成完全无关的字。归一化只调整整体音量，
         * 不改变频谱形状与信噪比，对识别是纯收益。
         *
         * 已经够响（≥ 0.45）的音频不动，避免削顶失真。
         */
        private fun normalizeInPlace(data: FloatArray): Float {
            var peak = 0f
            var i = 0
            while (i < data.size) {
                val a = kotlin.math.abs(data[i])
                if (a > peak) peak = a
                i++
            }
            if (peak <= 0.0001f || peak >= 0.45f) return 1f
            val gain = TARGET_PEAK / peak
            i = 0
            while (i < data.size) {
                val v = data[i] * gain
                data[i] = if (v > 1f) 1f else if (v < -1f) -1f else v
                i++
            }
            return gain
        }

        private const val TARGET_PEAK = 0.6f

        /** 数字片段累积窗口：念四位码逐位停顿很常见，10 秒才不会把后半段当新一轮 */
        private const val FRAGMENT_TIMEOUT_MS = 10_000L

        /** 数字读音 → 阿拉伯数字。含用户口语中常见的同音/近音字。 */
        private val DIGIT_MAP = mapOf(
            '0' to '0', '〇' to '0', '洞' to '0', '领' to '0',
            '灵' to '0', '林' to '0', '临' to '0', '玲' to '0', '零' to '0',
            '动' to '0', '冻' to '0', '东' to '0', '岭' to '0', '另' to '0',
            '1' to '1', '幺' to '1', '妖' to '1', '一' to '1', '衣' to '1',
            '依' to '1', '医' to '1', '伊' to '1', '第' to '1', '地' to '1',
            '要' to '1', '腰' to '1',
            '2' to '2', '两' to '2', '尔' to '2', '二' to '2', '儿' to '2', '耳' to '2',
            '3' to '3', '三' to '3', '山' to '3', '伞' to '3', '散' to '3', '仨' to '3',
            '4' to '4', '四' to '4', '寺' to '4', '似' to '4', '次' to '4', '赐' to '4',
            '事' to '4', '市' to '4',
            // v1.6：噪音下"五"极易被识别成"无/武/雾/务"，此前直接丢弃导致说话没反应
            '5' to '5', '五' to '5', '舞' to '5', '无' to '5', '武' to '5',
            '雾' to '5', '务' to '5', '悟' to '5', '午' to '5', '伍' to '5',
            // v1.96：补齐“五(wu)”的近音字，模型在噪音下常输出这些字导致首位 5 丢失
            '吾' to '5', '吴' to '5', '乌' to '5', '屋' to '5', '污' to '5',
            '唔' to '5', '呜' to '5', '勿' to '5', '物' to '5', '误' to '5',
            '6' to '6', '六' to '6', '溜' to '6', '娄' to '6', '流' to '6', '留' to '6',
            '7' to '7', '拐' to '7', '七' to '7', '气' to '7', '汽' to '7', '器' to '7',
            '妻' to '7', '期' to '7', '漆' to '7',
            '8' to '8', '把' to '8', '八' to '8', '爸' to '8', '巴' to '8', '坝' to '8',
            '9' to '9', '勾' to '9', '酒' to '9', '九' to '9', '久' to '9', '就' to '9', '旧' to '9',
            // v1.15：用户日志实证——模型把"四"识别成"是"，而"是"当时在 FILLER_WORDS 里
            // 被整段剥掉，数字直接丢失。补上这些高频近音字与大写数字。
            '是' to '4', '时' to '4', '十' to '4', '实' to '4', '石' to '4', '识' to '4',
            '贰' to '2', '叁' to '3', '肆' to '4', '伍' to '5',
            '陆' to '6', '柒' to '7', '捌' to '8', '玖' to '9'
        )

        /**
         * 句首/句尾常见的语气词、填充词，忽略它们但不误伤数字本身。
         * v1.15：移除单字"是"和"看"——"是"(shì) 是"四"(sì) 在噪音下的头号误识别，
         * 留在填充词里会把识别出的数字 4 直接剥掉（用户日志实证）。
         * "就是""就是说"这类多字词组仍保留，不影响"是"作为数字映射。
         */
        private val FILLER_WORDS = listOf(
            "那个", "就是说", "然后", "就是", "嗯", "额", "呃", "哦", "啊",
            "这个", "一个", "请问", "取件码", "取件", "号码", "的", "了", "码",
            "个", "位"
        )

        /**
         * 只接受“整句都是数字（可带语气词/空格）”的结果，杜绝无关中文被当成数字触发。
         */
        fun extractFourDigits(raw: String): String? {
            var s = raw.trim()
            var changed = true
            while (changed) {
                changed = false
                for (w in FILLER_WORDS) {
                    if (s.startsWith(w)) { s = s.removePrefix(w).trim(); changed = true; break }
                    if (s.endsWith(w)) { s = s.removeSuffix(w).trim(); changed = true; break }
                }
            }
            if (s.isEmpty()) return null

            // 先把每个字符映射到数字（分隔符跳过），无法映射的记为 null
            val mapped = mutableListOf<Char?>()
            for (ch in s) {
                if (ch.isWhitespace() || ch in "，,、。.-—_/\\'\"“”") continue
                if (ch in '0'..'9') { mapped.add(ch); continue }
                mapped.add(DIGIT_MAP[ch])
            }
            val digitChars = mapped.filterNotNull()

            // 严格模式：整句都是数字（原来的行为，最可靠）
            if (mapped.all { it != null } && digitChars.size == 4) {
                return digitChars.joinToString("")
            }

            // v1.8 宽容模式：噪音下模型可能在数字串里夹杂个别近音杂字
            // （如"七二三次"其实是 7234、"第二三四"是 1234）。
            // 仅当数字字≥4 且占全部字符≥60% 时才启用，杜绝"打印/原单重打"这类纯中文误触发。
            val meaningful = mapped.size
            if (digitChars.size >= 4 && meaningful > 0 && digitChars.size.toFloat() / meaningful >= 0.6f) {
                return digitChars.take(4).joinToString("")
            }
            return null
        }

        private fun errorText(error: Int) = when (error) {
            SpeechRecognizer.ERROR_AUDIO -> "音频错误"
            SpeechRecognizer.ERROR_CLIENT -> "客户端错误"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "缺少麦克风权限"
            SpeechRecognizer.ERROR_NETWORK -> "网络错误"
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "网络超时"
            SpeechRecognizer.ERROR_NO_MATCH -> "未匹配"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "识别器繁忙"
            SpeechRecognizer.ERROR_SERVER -> "服务错误"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "未听到语音"
            else -> "未知错误 $error"
        }
    }
}
