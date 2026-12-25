package com.express.helper.voice

import android.content.Context
import java.util.concurrent.CopyOnWriteArrayList

/**
 * v3.8.1：识别线程的实时诊断快照。
 * 只存在内存里，不进 [LogBus] 的常规日志——心跳原来每 5 秒一条、日志上限 200 条，
 * 16 分钟就把填码/下拉/判读/播报这些真正有用的业务记录全冲掉了。
 * 需要时在「日志」页点「抓取诊断」，或识别异常时由代码自动附上。
 */
object Diagnostics {
    @Volatile var text: String = "识别未启动"
    @Volatile var updatedAt: Long = 0L
}

object LogBus {
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val history = ArrayDeque<String>()

    /**
     * v1.94：内存日志同时落盘到当日日志文件（Store.log）。
     * 旧版只在内存里保留最近 200 条，进程被杀 / 重启后语音识别、播报的详细日志全丢，
     * 用户反馈“听不到说话 / 没反应”时无法事后排查（主日志里只有耗时摘要）。
     */
    @Volatile private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun log(message: String) {
        val line = "${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault()).format(java.util.Date())}  $message"
        synchronized(history) {
            history.addLast(line)
            while (history.size > 200) history.removeFirst()
        }
        listeners.forEach { runCatching { it(line) } }
        appContext?.let { ctx -> runCatching { com.express.helper.Store.vlog(ctx, message) } }
    }

    fun snapshot(): String = synchronized(history) { history.joinToString("\n") }

    fun register(listener: (String) -> Unit) {
        listeners.add(listener)
    }

    fun unregister(listener: (String) -> Unit) {
        listeners.remove(listener)
    }
}
