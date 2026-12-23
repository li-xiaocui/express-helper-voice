package com.express.helper.voice

import java.util.concurrent.atomic.AtomicInteger

/**
 * 播报与语音识别的互斥门闩。
 *
 * 播报（含两声蜂鸣）期间 isBusy == true，SpeechManager 会：
 * - 离线识别：丢弃这段麦克风数据并清空识别缓冲，不把软件自己的声音喂给模型；
 * - 系统识别：暂停发起新一轮识别，并忽略已返回的结果。
 *
 * v1.11 关键修复：旧版只依赖播报回调 release() 解锁，一旦 TTS/MediaPlayer 回调丢失，
 * 门闩会永久卡在 busy，导致识别线程每帧都 continue —— 表现就是"说话完全没反应"。
 * 现在门闩内置自保护：距离首次 acquire 超过 [MAX_BUSY_MS] 时，isBusy 读取时自动强制解锁。
 */
object AudioGate {
    private val depth = AtomicInteger(0)
    @Volatile private var acquiredAt = 0L

    /** 门闩最长占用时间，超时强制释放（播报片段最长也就几秒，8 秒足够） */
    private const val MAX_BUSY_MS = 8_000L

    /** 是否正在播报（含蜂鸣与回声尾音）。带超时自保护，杜绝永久卡死。 */
    val isBusy: Boolean get() {
        val d = depth.get()
        if (d > 0) {
            val at = acquiredAt
            if (at > 0L && System.currentTimeMillis() - at > MAX_BUSY_MS) {
                // 播报回调丢失，强制解锁，恢复识别
                depth.set(0)
                acquiredAt = 0L
                return false
            }
        }
        return d > 0
    }

    fun acquire() {
        if (depth.get() == 0) acquiredAt = System.currentTimeMillis()
        depth.incrementAndGet()
    }

    fun release() {
        while (true) {
            val current = depth.get()
            if (current <= 0) return
            if (depth.compareAndSet(current, current - 1)) {
                if (current == 1) acquiredAt = 0L
                return
            }
        }
    }
}
