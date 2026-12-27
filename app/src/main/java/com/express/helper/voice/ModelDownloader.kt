package com.express.helper.voice

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * 模型下载器：把选中的模型下载到 filesDir/models/<id>/，带进度日志。
 * 使用 hf-mirror 镜像，国内可直连；单个下载任务互斥，避免重复下载。
 *
 * v1.72：下载状态（正在下载的模型 id / 进度 / 文案）集中保存在本单例，并通过
 * Listener 回调当前界面。界面重建（切页回来/返回再进入）后，renderModels() 可
 * 从 currentProgress() 恢复进度显示，不再出现“下载在跑但进度不见、再点又提示
 * 正在下载”的问题。
 *
 * v1.73/v1.74：大文件改为多线程分段并行下载（HTTP Range），并按 2MB 小块动态
 * 分配给 8 个 worker（谁下完谁抢下一块），避免个别慢连接拖住整体。
 * 服务器不支持 Range 时自动退回单连接下载。
 */
object ModelDownloader {
    interface Listener {
        fun onDownloadProgress(modelId: String, percent: Int, message: String)
        fun onDownloadDone(modelId: String, ok: Boolean, message: String)
    }

    private const val PARALLEL_CONNECTIONS = 16
    private const val MIN_PARALLEL_SIZE = 4L * 1024 * 1024  // 超过 4MB 才分段
    private const val BLOCK_SIZE = 2L * 1024 * 1024         // 每块 2MB，动态领取

    private val busy = AtomicBoolean(false)

    @Volatile private var activeModelId: String? = null
    @Volatile private var activePercent: Int = -1
    @Volatile private var activeMessage: String = ""

    /** 当前界面的回调；Activity 创建时设置、销毁时清除 */
    @Volatile var listener: Listener? = null

    fun isBusy(): Boolean = busy.get()

    /** 若该模型正在下载，返回 (percent, message)；否则返回 null。 */
    fun currentProgress(modelId: String): Pair<Int, String>? {
        if (!busy.get() || activeModelId != modelId) return null
        return activePercent to activeMessage
    }

    /** 返回是否成功启动；已有任务在跑时返回 false（不会打断现有下载）。 */
    fun download(context: Context, model: AsrModel): Boolean {
        if (!busy.compareAndSet(false, true)) return false
        activeModelId = model.id
        activePercent = 0
        activeMessage = "准备下载"
        val appContext = context.applicationContext
        Thread {
            var ok = false
            var msg = ""
            try {
                val dir = File(appContext.filesDir, "models/${model.id}")
                if (!dir.exists()) dir.mkdirs()
                val modelFile = File(dir, model.modelFileName)
                val tokensFile = File(dir, model.tokensFileName)

                if (!tokensFile.exists() || tokensFile.length() < 100) {
                    notifyProgress(model.id, -1, "下载词表 tokens.txt")
                    downloadFile(model.tokensUrl, tokensFile)
                }
                // 模型文件必须有实际体积才认为完整
                if (!modelFile.exists() || modelFile.length() < 1024L * 1024L) {
                    notifyProgress(model.id, 0, "开始下载模型 ${model.sizeText}，请保持网络畅通")
                    val tmp = File(dir, "model.tmp")
                    if (tmp.exists()) tmp.delete()
                    downloadFile(model.modelUrl, tmp) { percent, m -> notifyProgress(model.id, percent, m) }
                    if (!tmp.renameTo(modelFile)) {
                        tmp.copyTo(modelFile, overwrite = true)
                        tmp.delete()
                    }
                }
                notifyProgress(model.id, 100, "模型下载完成：${model.name}")
                ok = true
                msg = "已下载 ${model.name}，点击「使用此模型」启用"
            } catch (e: Exception) {
                ok = false
                msg = "下载失败：${e.message ?: e.javaClass.simpleName}"
            }
            activeModelId = null
            activePercent = -1
            activeMessage = ""
            busy.set(false)
            runCatching { listener?.onDownloadDone(model.id, ok, msg) }
        }.apply { isDaemon = true; name = "ModelDownload" }.start()
        return true
    }

    private fun notifyProgress(modelId: String, percent: Int, message: String) {
        activePercent = percent
        activeMessage = message
        runCatching { listener?.onDownloadProgress(modelId, percent, message) }
    }

    /**
     * 下载一个文件。带进度回调的大文件优先走多线程分段；失败则删除半成品、
     * 退回单连接完整下载。分段下载本身也用 onProgress 汇报聚合进度。
     */
    private fun downloadFile(urlText: String, dest: File, onProgress: ((Int, String) -> Unit)? = null) {
        if (onProgress != null) {
            val total = fetchTotalSize(urlText)
            if (total >= MIN_PARALLEL_SIZE) {
                try {
                    downloadParallel(urlText, dest, total, onProgress)
                    return
                } catch (e: Exception) {
                    // 分段失败（服务器不支持 Range / 某段出错）：记录原因并清掉半成品，退回单连接
                    onProgress(-1, "分段下载失败（${e.message ?: e.javaClass.simpleName}），改用单连接重试")
                    runCatching { if (dest.exists()) dest.delete() }
                }
            }
        }
        downloadSingle(urlText, dest, onProgress)
    }

    /** 用 Range: bytes=0-0 探测文件总大小；不支持分段则返回 -1。 */
    private fun fetchTotalSize(urlText: String): Long {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(urlText).openConnection() as HttpURLConnection
            conn.connectTimeout = 20000
            conn.readTimeout = 60000
            conn.instanceFollowRedirects = true
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            conn.setRequestProperty("Accept-Encoding", "identity")
            conn.setRequestProperty("Range", "bytes=0-0")
            if (conn.responseCode == 206) {
                val cr = conn.getHeaderField("Content-Range")  // 形如 bytes 0-0/217789123
                cr?.substringAfterLast('/')?.trim()?.toLongOrNull() ?: -1L
            } else -1L
        } catch (e: Exception) {
            -1L
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /**
     * 多线程分段下载到 dest：按 BLOCK_SIZE 切块，worker 动态领取（谁先完成谁领下一块），
     * 避免某条连接被限速时拖住整体进度。任一块失败即抛异常（每块允许重试 2 次）。
     */
    private fun downloadParallel(
        urlText: String,
        dest: File,
        total: Long,
        onProgress: (Int, String) -> Unit
    ) {
        val blocks = ((total + BLOCK_SIZE - 1) / BLOCK_SIZE).toInt()
        RandomAccessFile(dest, "rw").use { it.setLength(total) }
        val nextBlock = AtomicInteger(0)
        val done = AtomicLong(0)
        val lastReported = AtomicInteger(-1)
        val error = AtomicReference<Throwable?>(null)
        val workerCount = minOf(PARALLEL_CONNECTIONS, blocks)
        val threads = ArrayList<Thread>()

        fun reportPercent() {
            val percent = (done.get() * 100 / total).toInt().coerceIn(0, 100)
            val prev = lastReported.get()
            if (percent != prev && lastReported.compareAndSet(prev, percent)) {
                onProgress(percent, "已下载 $percent%")
            }
        }

        for (w in 0 until workerCount) {
            val t = Thread {
                var raf: RandomAccessFile? = null
                try {
                    raf = RandomAccessFile(dest, "rw")
                    while (error.get() == null) {
                        val b = nextBlock.getAndIncrement()
                        if (b >= blocks) break
                        val start = b * BLOCK_SIZE
                        val end = minOf(total - 1, start + BLOCK_SIZE - 1)
                        var attempt = 0
                        while (true) {
                            var local = 0L
                            try {
                                downloadBlock(urlText, raf, start, end) { r ->
                                    local += r
                                    done.addAndGet(r.toLong())
                                    reportPercent()
                                }
                                break
                            } catch (e: Exception) {
                                // 回退这一块已计的字节，重试不重复计
                                if (local > 0) done.addAndGet(-local)
                                if (++attempt >= 3) throw e
                            }
                        }
                    }
                } catch (t: Throwable) {
                    error.compareAndSet(null, t)
                } finally {
                    runCatching { raf?.close() }
                }
            }.apply { isDaemon = true; name = "ModelWorker$w" }
            threads.add(t)
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        error.get()?.let { throw IllegalStateException(it.message ?: "分段下载失败", it) }
    }

    /** 下载单块 [start, end] 并写到 raf 对应位置；必须收到完整字节数才算成功。 */
    private fun downloadBlock(
        urlText: String,
        raf: RandomAccessFile,
        start: Long,
        end: Long,
        onBytes: (Int) -> Unit
    ) {
        var conn: HttpURLConnection? = null
        try {
            conn = URL(urlText).openConnection() as HttpURLConnection
            conn.connectTimeout = 20000
            conn.readTimeout = 30000
            conn.instanceFollowRedirects = true
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            conn.setRequestProperty("Accept-Encoding", "identity")
            conn.setRequestProperty("Range", "bytes=$start-$end")
            val code = conn.responseCode
            if (code != 206) throw IllegalStateException("服务器不支持分段下载（HTTP $code）")
            raf.seek(start)
            val expect = end - start + 1
            var written = 0L
            conn.inputStream.use { input ->
                val buf = ByteArray(64 * 1024)
                while (written < expect) {
                    val r = input.read(buf)
                    if (r <= 0) break
                    raf.write(buf, 0, r)
                    written += r
                    onBytes(r)
                }
            }
            if (written < expect) throw IllegalStateException("分段数据不完整（$written/$expect）")
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    /** 单连接下载（小文件或服务器不支持分段时的回退路径）。 */
    private fun downloadSingle(urlText: String, dest: File, onProgress: ((Int, String) -> Unit)? = null) {
        var conn: HttpURLConnection? = null
        try {
            conn = URL(urlText).openConnection() as HttpURLConnection
            conn.connectTimeout = 20000
            conn.readTimeout = 60000
            conn.instanceFollowRedirects = true
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "Mozilla/5.0")
            conn.setRequestProperty("Accept-Encoding", "identity")
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val total = conn.contentLength
            val input = conn.inputStream
            val out = FileOutputStream(dest)
            val buf = ByteArray(64 * 1024)
            var read: Int
            var done = 0L
            var lastPercent = -1
            while (input.read(buf).also { read = it } > 0) {
                out.write(buf, 0, read)
                done += read
                if (total > 0 && onProgress != null) {
                    val percent = (done * 100 / total).toInt().coerceIn(0, 100)
                    if (percent != lastPercent) {
                        lastPercent = percent
                        onProgress(percent, "已下载 $percent%")
                    }
                }
            }
            out.flush(); out.close(); input.close()
        } finally {
            conn?.disconnect()
        }
    }
}
