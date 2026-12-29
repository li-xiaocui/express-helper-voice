package com.express.helper.voice

import com.express.helper.FloatBall
import com.express.helper.R
import com.express.helper.Store

import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * 取件码自动操作能力：在目标 App 里填入取件码、点击搜索/打印。
 *
 * v1.67 合并版：本类不再是独立的 AccessibilityService，而是由取件清单的
 * [com.express.helper.CaptureService] 在连接时 attach 进来的委托对象。
 * 这样整个 App 只注册一个无障碍服务，用户只需授权一次；全部业务逻辑保持原样，
 * 只是把原先直接调用的服务上下文能力改为通过 svc（即 CaptureService）执行。
 */
class PickAccessService private constructor(private val svc: AccessibilityService) {

    companion object {
        @Volatile
        var instance: PickAccessService? = null

        /** 由 CaptureService.onServiceConnected 调用；重复连接幂等 */
        @JvmStatic
        fun attach(service: AccessibilityService) {
            val cur = instance
            if (cur != null && cur.svc === service) return
            if (cur != null) runCatching { cur.unregisterDebug() }
            val next = PickAccessService(service)
            instance = next
            next.onAttached()
        }

        /** 由 CaptureService.onDestroy 调用 */
        @JvmStatic
        fun detach(service: AccessibilityService) {
            val cur = instance ?: return
            if (cur.svc === service) {
                runCatching { cur.unregisterDebug() }
                instance = null
            }
        }

        /**
         * v1.83：悬浮球双击入口。把剪贴板内容清空并填入顶部搜索框；
         * autoSearch=true 时顺带触发搜索，false 只填好留给用户手动点搜索。
         * 返回：0=失败（无搜索框/剪贴板为空） 1=已填入待手动搜索 2=已填入且已触发搜索 3=已填入但自动搜索失败
         */
        /** v1.87：同一时间只允许一个双击粘贴流程在跑，防止连点/重复双击让两个线程互相抢输入框和键盘。 */
        private val floatPasteRunning = java.util.concurrent.atomic.AtomicBoolean(false)

        @JvmStatic
        fun pasteClipboardFromFloat(
            autoSearch: Boolean,
            inputId: String,
            searchText: String,
            targetPackage: String
        ): Int {
            if (!floatPasteRunning.compareAndSet(false, true)) return -1
            try {
                return instance?.fillClipboardToSearch(autoSearch, inputId, searchText, targetPackage) ?: 0
            } finally {
                floatPasteRunning.set(false)
            }
        }

        /** v1.94：当前是否可用无障碍直截图（Android 11+ 且无障碍服务已连接、声明 canTakeScreenshot）。 */
        @JvmStatic
        fun canTakeAccessibilityScreenshot(): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
            val inst = instance ?: return false
            return runCatching {
                (inst.svc.serviceInfo?.capabilities ?: 0) and
                    AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT != 0
            }.getOrDefault(false)
        }

        /** v1.94：无障碍直截图（不依赖 MediaProjection 录屏授权）；需在非主线程调用，失败返回 null。 */
        @JvmStatic
        fun takeAccessibilityScreenshot(): android.graphics.Bitmap? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
            val inst = instance ?: return null
            return inst.captureScreenshot()
        }

        /** v3.8.1：onServiceConnected 会被系统反复调用，用上次能力状态去重，避免刷屏 */
        @Volatile private var lastGestureCapability: Boolean? = null

        /** 刷新过程中的瞬时文案，不属于列表结果，不能算进结果签名 */
        private val TRANSIENT_TEXTS = listOf(
            "正在刷新", "释放立即刷新", "刷新完成", "上次更新", "加载中", "拼命加载"
        )

        /** 真正代表“还在转圈”的文案；"刷新完成"/"上次更新"是常驻状态，不算刷新中。 */
        private val ACTIVE_REFRESH_TEXTS = listOf(
            "正在刷新", "释放立即刷新", "加载中", "拼命加载"
        )

        /** 快速路径判断“正在刷新”的文案：不含“释放立即刷新”（那只是手势拖过了阈值，还没真正刷新）。 */
        private val QUICK_REFRESHING_TEXTS = listOf("正在刷新", "加载中", "拼命加载")

        /** 刷新跑完的文案：万一刷新极快、30ms 轮询没捕捉到“正在刷新”，看到这些也算刷新完成。 */
        private val QUICK_DONE_TEXTS = listOf("刷新完成", "上次更新", "刷新成功")
    }

    /** 对应原 onServiceConnected 的连接初始化逻辑 */
    private fun onAttached() {
        // v3.2.4：手势能力必须显式开启（accessibility_service_config 里的
        // canPerformGestures）。没开时 dispatchGesture 静默失败，表现就是
        // "填了码但点什么都不生效"，极难从现象反推，所以启动时先报出来。
        val canGesture = runCatching {
            val caps = svc.serviceInfo?.capabilities ?: 0
            (caps and android.accessibilityservice.AccessibilityServiceInfo
                .CAPABILITY_CAN_PERFORM_GESTURES) != 0
        }.getOrDefault(false)
        // v3.8.1：系统可能反复回调（真机 2 分钟 8 次），
        // 只在能力状态变化或首次连接时记一条，避免把业务日志冲掉。
        if (lastGestureCapability != canGesture) {
            lastGestureCapability = canGesture
            LogBus.log("无障碍服务已连接（手势点击能力${if (canGesture) "可用" else "不可用"}）")
        }
        registerDebug()
    }

    private fun registerDebug() {
        if (!isDebuggable()) return
        runCatching { svc.unregisterReceiver(debugReceiver) }
        val filter = android.content.IntentFilter("com.example.pickcodevoice.DEBUG")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            svc.registerReceiver(debugReceiver, filter, android.content.Context.RECEIVER_EXPORTED)
        } else {
            svc.registerReceiver(debugReceiver, filter)
        }
    }

    private fun unregisterDebug() {
        if (isDebuggable()) runCatching { svc.unregisterReceiver(debugReceiver) }
    }

    /** 调试包才开启 adb 诊断入口，正式包不会注册。 */
    private fun isDebuggable(): Boolean =
        (svc.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private val debugReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
            if (intent.getStringExtra("token") != "pcv-debug") return
            val code = intent.getStringExtra("code") ?: "1543"
            val cmd = intent.getStringExtra("cmd") ?: "fill"
            val pending = goAsync()
            Thread {
                try {
                    val result = when (cmd) {
                        "fill" -> {
                            val st = SettingsStore(svc)
                            fillAndSearch(code, st.inputId, st.searchText, st.targetPackage).toString()
                        }
                        "dump" -> {
                            dumpUi()
                            "dumped"
                        }
                        // 全量节点树落盘到 files/ui_dump.txt（仅调试包）：排查多标签页同名控件用
                        "dump2" -> {
                            val sb = StringBuilder()
                            val (sw, sh) = realScreenSize()
                            sb.append("screen=${sw}x${sh} ime=${imeWindow() != null}\n")
                            val nodes = mutableListOf<AccessibilityNodeInfo>()
                            allRoots().forEach { collect(it, nodes) }
                            for (n in nodes) {
                                val r = Rect().also { runCatching { n.getBoundsInScreen(it) } }
                                val rid = runCatching { n.viewIdResourceName }.getOrNull()?.substringAfterLast('/').orEmpty()
                                val tv = runCatching { n.text?.toString() }.getOrNull().orEmpty()
                                val vis = runCatching { n.isVisibleToUser }.getOrDefault(false)
                                val clk = runCatching { n.isClickable }.getOrDefault(false)
                                val ed = runCatching { n.isEditable }.getOrDefault(false)
                                val foc = runCatching { n.isFocused }.getOrDefault(false)
                                val scr = runCatching { n.isScrollable }.getOrDefault(false)
                                val cd = runCatching { n.contentDescription?.toString() }.getOrNull().orEmpty()
                                if (rid.isNotEmpty() || tv.isNotEmpty() || cd.isNotEmpty() || ed || scr) {
                                    sb.append("pkg=${n.packageName} id=$rid t='${tv.take(40)}' cd='${cd.take(20)}' b=(${r.left},${r.top},${r.right},${r.bottom}) vis=$vis clk=$clk ed=$ed foc=$foc scr=$scr\n")
                                }
                            }
                            runCatching { java.io.File(svc.filesDir, "ui_dump.txt").writeText(sb.toString()) }
                            "dump2:${nodes.size}"
                        }
                        // 只把当前日志落盘，便于自动化回归时随时抓现场
                        "log" -> "logged"
                        // 触发一次“扫描清单”（调试包验证扫描清单前的下拉刷新）
                        "capture" -> {
                            (svc as? com.express.helper.CaptureService)?.debugTriggerCapture()
                                ?: return@Thread
                            "capture-started"
                        }
                        // 诊断当前输入法窗口与节点（含当前算法算出的候选键位），写 files/ime_dump.txt
                        "ime" -> {
                            val sb = StringBuilder()
                            val (sw, sh) = realScreenSize()
                            val wins = runCatching { svc.windows }.getOrNull() ?: emptyList()
                            sb.append("screen=${sw}x${sh} windows=${wins.size}\n")
                            wins.forEach { w ->
                                val r = Rect().also { runCatching { w.getBoundsInScreen(it) } }
                                val t = when (w.type) {
                                    AccessibilityWindowInfo.TYPE_APPLICATION -> "APP"
                                    AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "IME"
                                    AccessibilityWindowInfo.TYPE_SYSTEM -> "SYSTEM"
                                    AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "A11Y_OVERLAY"
                                    else -> "T${w.type}"
                                }
                                sb.append("win type=$t title='${w.title}' bounds=$r active=${w.isActive} focused=${w.isFocused}\n")
                            }
                            val nodes = mutableListOf<AccessibilityNodeInfo>()
                            collectImeNodes(nodes)
                            val wr = imeRect()
                            sb.append("imeRect=$wr n=${nodes.size}\n")
                            for (n in nodes) {
                                val r = Rect().also { runCatching { n.getBoundsInScreen(it) } }
                                val cls = runCatching { n.className?.toString()?.substringAfterLast('.') }.getOrNull()
                                val txt = runCatching { n.text?.toString() }.getOrNull()
                                val cd = runCatching { n.contentDescription?.toString() }.getOrNull()
                                val clk = runCatching { n.isClickable }.getOrDefault(false)
                                val vis = runCatching { n.isVisibleToUser }.getOrDefault(false)
                                sb.append("  $cls t='$txt' cd='$cd' b=$r vis=$vis clk=$clk\n")
                            }
                            val cands = runCatching { findImeActionKeyCandidates(nodes) }.getOrElse { emptyList() }
                            sb.append("候选(当前算法)：\n")
                            cands.forEach { sb.append("  (${it.x},${it.y}) ${it.desc}\n") }
                            runCatching { nodes.forEach { it.recycle() } }
                            runCatching { java.io.File(svc.filesDir, "ime_dump.txt").writeText(sb.toString()) }
                            "ime:${cands.size}"
                        }
                        // 调试：按一次系统返回（用于收起键盘，构造冷键盘自动搜索测试条件）
                        "back" -> {
                            svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK).toString()
                        }
                        // v2.05：调试——清空已学习的搜索键位缓存
                        "clearkeys" -> {
                            keyCachePrefs().edit().clear().apply()
                            "keys-cleared"
                        }
                        // v2.04：调试——对当前键盘截屏 OCR 定位搜索键候选（只识别不点击）
                        "ocrkey" -> {
                            val ime = imeRect()
                            if (ime == null) "no-ime=null" else {
                                val ts = runCatching { ocrFindSearchKeyTargets(ime) }.getOrElse { emptyList() }
                                "ocrkey:${ts.size} " + ts.joinToString(";") {
                                    "(${it.x},${it.y})${it.desc}"
                                }
                            }
                        }
                        // v1.92：模拟一次悬浮球双击自动搜索（测键盘动画等待用，剪贴板空时回退最近复制）
                        "dbl" -> {
                            val st = SettingsStore(svc)
                            fillClipboardToSearch(true, st.inputId, st.searchText, st.targetPackage).toString()
                        }
                        // v1.94：调试驱动——无障碍手势点击坐标（adb input 被 MIUI 拦截时替代）
                        "tap" -> {
                            val x = intent.getIntExtra("x", -1)
                            val y = intent.getIntExtra("y", -1)
                            if (x < 0 || y < 0) "bad-xy" else "tap=$x,$y:${tapAt(x, y)}"
                        }
                        // v1.94：调试驱动——直接启停语音监听服务（无需 UI 点击）
                        "startlisten" -> {
                            runCatching {
                                svc.startService(android.content.Intent(svc, ListenService::class.java))
                            }.fold({ "started" }, { "err:${it.message}" })
                        }
                        "stoplisten" -> {
                            runCatching {
                                svc.stopService(android.content.Intent(svc, ListenService::class.java))
                            }.fold({ "stopped" }, { "err:${it.message}" })
                        }
                        // v1.94：调试驱动——锁定屏幕（测锁屏/解锁后截图是否仍可用）
                        "lockscreen" -> svc.performGlobalAction(
                            AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
                        ).toString()
                        // v1.94：测试无障碍服务截图（API 30+，不依赖 MediaProjection 录屏授权）
                        "shot" -> debugAccessibilityShot()
                        // 走一遍完整流水线（语音→填码→下拉→OCR→播报/点击），用于免语音自测
                        "run" -> {
                            val automation = ListenService.runningAutomation
                            if (automation == null) "no-automation"
                            else {
                                automation.handleCode(code)
                                // 流水线是异步的：16 秒后再落一次盘，日志才完整
                                Thread {
                                    runCatching { Thread.sleep(16_000) }
                                    runCatching {
                                        java.io.File(svc.filesDir, "pcv_debug.txt")
                                            .writeText("result=run-done\n\n" + LogBus.snapshot())
                                    }
                                }.apply { isDaemon = true; name = "PcvLogDump" }.start()
                                "run:$code"
                            }
                        }
                        else -> "unknown cmd"
                    }
                    val text = "result=$result\n\n" + LogBus.snapshot()
                    java.io.File(svc.filesDir, "pcv_debug.txt").writeText(text)
                } catch (e: Exception) {
                    java.io.File(svc.filesDir, "pcv_debug.txt").writeText("error: ${e.message}")
                } finally {
                    pending.finish()
                }
            }.apply { isDaemon = true; name = "PcvDebug" }.start()
        }
    }

    /**
     * v1.94：无障碍直截图（API 30+）。不依赖 MediaProjection 录屏授权，
     * 因此不会出现“锁屏解锁后录屏授权被系统收回、需要重新弹窗授权”的问题。
     * 必须在非主线程调用（内部把调用 post 到主线程并等待回调）。
     */
    private fun captureScreenshot(): android.graphics.Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val latch = java.util.concurrent.CountDownLatch(1)
        var out: android.graphics.Bitmap? = null
        val mainH = android.os.Handler(android.os.Looper.getMainLooper())
        mainH.post {
            try {
                svc.takeScreenshot(
                    android.view.Display.DEFAULT_DISPLAY,
                    svc.mainExecutor,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                            try {
                                val hw = screenshot.hardwareBuffer
                                try {
                                    val wrapped = android.graphics.Bitmap.wrapHardwareBuffer(
                                        hw, screenshot.colorSpace
                                    )
                                    if (wrapped != null) {
                                        out = wrapped.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                                        wrapped.recycle()
                                    }
                                } finally {
                                    runCatching { hw.close() }
                                }
                            } catch (e: Throwable) {
                                LogBus.log("无障碍截图解码失败：${e.message}")
                            } finally {
                                latch.countDown()
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            LogBus.log("无障碍截图失败：错误码 $errorCode")
                            latch.countDown()
                        }
                    }
                )
            } catch (e: Throwable) {
                LogBus.log("无障碍截图调用异常：${e.message}")
                latch.countDown()
            }
        }
        if (!latch.await(2, java.util.concurrent.TimeUnit.SECONDS)) {
            LogBus.log("无障碍截图超时")
            return null
        }
        return out
    }

    /** debug：验证无障碍截图能力（cmd=shot） */
    private fun debugAccessibilityShot(): String {
        val t0 = SystemClock.uptimeMillis()
        val caps = runCatching { svc.serviceInfo?.capabilities ?: 0 }.getOrDefault(0)
        val canCap = (caps and AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT) != 0
        val bmp = captureScreenshot()
        val ms = SystemClock.uptimeMillis() - t0
        val msg = "caps=$caps canCap=$canCap bitmap=${if (bmp == null) "null" else "${bmp.width}x${bmp.height}"} ${ms}ms"
        LogBus.log("无障碍截图测试：$msg")
        return msg
    }

    /** 填入 4 位数字并点击搜索按钮 */
    fun fillAndSearch(
        code: String,
        inputId: String,
        searchText: String,
        targetPackage: String
    ): Boolean {
        val t0 = SystemClock.uptimeMillis()
        val marks = StringBuilder()
        fun mark(label: String) {
            if (marks.isNotEmpty()) marks.append(' ')
            marks.append(label).append(SystemClock.uptimeMillis() - t0).append("ms")
        }
        fun flushMarks(result: String) {
            val line = "语音耗时[$result]：$marks"
            LogBus.log(line)
        }
        val roots = allRoots()
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        try {
            // v1.86：先用剪枝 BFS 找顶部搜索框（整树 collect 500+ 节点要几百毫秒，说完取件码
            // 后的第一段空白就是它）。找不到再退回原来的整树查找，保证页面结构特殊时行为不变。
            val input = findTopInput(inputId, targetPackage) ?: run {
                roots.forEach { collect(it, nodes) }
                findInput(nodes, roots, inputId, targetPackage)
            } ?: run {
                LogBus.log("没有找到可编辑的输入框，请检查“输入框ID”配置")
                return false
            }
            mark("找框")

            // 先聚焦并清空输入框已有内容，避免旧数字残留导致搜索错误
            try {
                input.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                val cleared = setText(input, "")
                LogBus.log(if (cleared) "已清空输入框原有内容" else "输入框清空未确认，仍继续写入")
            } catch (e: Exception) {
                LogBus.log("清空输入框异常：${e.message}，仍继续写入")
            }

            val filled = setText(input, code)
            if (!filled) {
                LogBus.log("输入框拒绝了自动填入，可尝试改用其他输入框ID")
                flushMarks("失败")
                return false
            }
            mark("填入")
            LogBus.log("已填入取件码 $code")

            // v1.12：恢复 v1.0 的“精确找到“搜索”节点再点击”。
            // v1.10/v1.11 只做 ACTION_IME_ENTER，在用户九宫格输入法上会把键盘的
            // “0”当成搜索动作输进输入框；节点点击才是唯一被真机验证有效的方案。
            val ok = triggerSearch(input, searchText, targetPackage, code, inputId, ::mark)
            mark("搜索结束")
            flushMarks(if (ok) "已提交" else "失败")
            return ok
        } catch (e: Exception) {
            LogBus.log("自动输入异常：${e.message}")
            flushMarks("异常")
            return false
        } finally {
            nodes.forEach { runCatching { it.recycle() } }
        }
    }

    /**
     * v1.83：双击悬浮球 —— 清空目标 App 顶部搜索框，把剪贴板内容粘进去。
     *
     * 先用真实触摸点一下输入框让输入法绑定（否则后续手动点“搜索”键不生效），
     * 再用 ACTION_SET_TEXT 清空，优先用系统 ACTION_PASTE（真正粘剪贴板，不受
     * Android 10+ 后台读剪贴板限制）；粘贴无效时才退回直接读剪贴板 / 助手最近复制的姓名。
     *
     * @return 0=失败 1=已填入待手动搜索 2=已填入且自动搜索已触发 3=已填入但自动搜索未触发
     */
    fun fillClipboardToSearch(
        autoSearch: Boolean,
        inputId: String,
        searchText: String,
        targetPackage: String
    ): Int {
        val t0 = SystemClock.uptimeMillis()
        val marks = StringBuilder()
        fun mark(label: String) {
            if (marks.isNotEmpty()) marks.append(' ')
            marks.append(label).append(SystemClock.uptimeMillis() - t0).append("ms")
        }
        fun flushMarks() {
            val line = "双击耗时${if (autoSearch) "[自动]" else "[手动]"}：$marks"
            LogBus.log(line)
        }
        try {
            val cur = findTopInput(inputId, targetPackage)
            if (cur == null) {
                LogBus.log("双击悬浮球：没有找到顶部搜索框（请回到行者待取件页面）")
                return 0
            }
            mark("找框")
            val r = Rect().also { cur.getBoundsInScreen(it) }
            // v1.88：键盘被收起后，无障碍里的输入法窗口并不会消失（bounds 还是旧值、节点仍在），
            // imeWindow() 区分不出键盘是否真的显示。旧逻辑“键盘已开且输入框有焦点就不点输入框”，
            // 在“收起键盘但输入框仍保留焦点”时误判成键盘已打开 → 粘贴了却不弹键盘、搜索键点空。
            // 所以每次双击都真实点一下输入框（即使已聚焦，点击也会把键盘重新拉起），
            // 并记下点击时刻，后面按它等完键盘入场动画。
            val tTap = SystemClock.uptimeMillis()
            if (!tapAt(r.centerX(), r.centerY())) {
                runCatching { cur.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
            }
            // 等输入框拿到焦点（已聚焦时立即通过，首次聚焦通常 100~200ms）
            val deadline = tTap + 700
            while (SystemClock.uptimeMillis() < deadline) {
                if (runCatching { cur.refresh() && cur.isFocused }.getOrDefault(false)) break
                Thread.sleep(25)
            }
            Thread.sleep(40)
            mark("聚焦就绪")

            // 复用刚才找到的节点：refresh() 只花一次跨进程调用，失效才重新找顶部搜索框。
            val curRefreshed = runCatching { cur.refresh() }.getOrDefault(false)
            val target: AccessibilityNodeInfo = if (curRefreshed) {
                cur
            } else {
                val again = findTopInput(inputId, targetPackage)
                if (again == null) {
                    LogBus.log("双击悬浮球：点击后找不到搜索框")
                    return 0
                }
                again
            }

            // 1) 清空原内容，避免旧关键字残留
            setText(target, "")
            Thread.sleep(40)

            // 2) 优先系统粘贴动作：读的就是系统剪贴板
            var pasted = ""
            val pasteTarget = if (runCatching { target.refresh() }.getOrDefault(false)) {
                target
            } else {
                findTopInput(inputId, targetPackage) ?: target
            }
            val pasteOk = runCatching {
                pasteTarget.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_PASTE.id)
            }.getOrDefault(false)
            if (pasteOk) {
                // 原来固定等 300ms 再整树重读；改为轮询同一个节点，通常 30~60ms 就能读到粘贴结果。
                pasted = waitPastedText(pasteTarget, inputId, targetPackage, 260)
            }
            mark("粘贴(${pasted.take(12)})")

            // 3) 粘贴动作无效：退回直接读剪贴板，再退回助手最近复制的姓名
            if (pasted.isEmpty()) {
                val fallback = clipboardText()?.trim().orEmpty().ifEmpty {
                    Store.getPref(svc, FloatBall.PREF_LAST_COPY, "").trim()
                }
                if (fallback.isNotEmpty()) {
                    val node = if (runCatching { pasteTarget.refresh() }.getOrDefault(false)) {
                        pasteTarget
                    } else {
                        findTopInput(inputId, targetPackage) ?: pasteTarget
                    }
                    if (setText(node, fallback)) pasted = fallback
                    LogBus.log(
                        if (pasted.isNotEmpty()) "双击悬浮球：粘贴动作不可用，已改用文本直接写入"
                        else "双击悬浮球：搜索框写入失败"
                    )
                }
            }
            if (pasted.isEmpty()) {
                LogBus.log("双击悬浮球：剪贴板为空，或搜索框拒绝写入")
                return 0
            }
            LogBus.log(
                "双击悬浮球：已清空并填入“${pasted.take(40)}”" +
                    if (autoSearch) "，接下来自动搜索" else "，等待手动点搜索"
            )

            if (!autoSearch) {
                flushMarks()
                return 1
            }

            // 自动搜索：点键盘右下角“搜索”键（与用户手动点完全一致）。
            // 不走“下拉刷新”那条路：实测下拉带着姓名时列表不变化，键盘动作键才真正提交。
            // v1.92：旧版从 tTap 起固定等 360ms 就点搜索，但手势派发 + 系统启动弹键盘要 60~270ms，
            // 实测冷键盘在 +420ms 时上升动画仍未结束：无障碍 IME 节点为空/不完整，键盘 bounds 还在变，
            // 导致「无搜索键」直接失败，或按动画中间的位置点到别的键。
            // 现在改为：最少等 420ms，并且持续轮询 IME 窗口 bounds，连续 70ms 不再变化（动画结束）才继续。
            val settledAt = waitImeSettled(tTap, 420L, 1400L)
            if (settledAt < 0) {
                if (imeRect() == null && imeWindow() == null) {
                    LogBus.log("双击悬浮球：键盘没有弹出，无法自动搜索")
                    mark("无键盘")
                    flushMarks()
                    return 3
                }
                LogBus.log("双击悬浮球：等待键盘停稳超时，按当前键盘区域继续")
            } else {
                LogBus.log("双击悬浮球：键盘动画结束 +${settledAt}ms 已停稳 ${imeRect()}")
            }
            mark("键盘就绪")
            // v2.05：先看这台手机/这个输入法是否已学习过搜索键位。
            // OCR 只需跑一次：OCR 点中后记下「相对键盘右下角的偏移」，下次直接点这里，
            // 点中即算再次确认（不再截屏 OCR）；连续确认后一直沿用，直到某次没触发搜索再清掉重学。
            val imePkg = imePackageName()
            val imeStart = imeRect()
            if (imeStart != null) {
                val lk = loadLearnedKey(imePkg, imeStart)
                val pt = lk?.let { learnedPoint(it, imeStart) }
                if (lk != null && pt != null) {
                    LogBus.log("双击悬浮球：尝试已学习键位(${pt.first},${pt.second})（已确认${lk.count}次）")
                    if (tapAt(pt.first, pt.second)) {
                        val verdict = verifyImeTap(pasteTarget, inputId, targetPackage, pasted, imeStart)
                        if (verdict == 1) {
                            val now = saveLearnedKey(imePkg, imeStart, pt.first, pt.second)
                            Store.vlog(svc, "自动搜索键位：学习键位(${pt.first},${pt.second}) 命中（第${now?.count ?: (lk.count + 1)}次确认）")
                            LogBus.log("双击悬浮球：学习键位(${pt.first},${pt.second}) 命中（累计确认${now?.count ?: (lk.count + 1)}次），未截屏 OCR")
                            mark("学习键位")
                            flushMarks()
                            return 2
                        }
                        LogBus.log("双击悬浮球：学习键位(${pt.first},${pt.second}) 未触发搜索，清除缓存重新 OCR 学习")
                        clearLearnedKey(imePkg, imeStart)
                    }
                }
            }
            // 最多尝试两轮：第一轮没点中（点到了别的键）会还原输入框，再重新读取键盘几何试一次；
            // 第二轮仍不行就停手，让用户手动点搜索，绝不盲点工具栏/其他区域。
            for (round in 0 until 2) {
                if (round > 0) {
                    if (imeRect() == null) break
                    Thread.sleep(180)
                    LogBus.log("双击悬浮球：重新读取键盘布局后再试一次")
                }
                var targets: List<ImeTarget> = emptyList()
                // v1.92：键盘刚停稳时无障碍节点树可能晚 1~2 帧才补齐，读不到键位时重读几次，不立刻放弃。
                for (readTry in 0 until 4) {
                    val imeNodes = mutableListOf<AccessibilityNodeInfo>()
                    try {
                        collectImeNodes(imeNodes)
                        if (isDebuggable() && round == 0 && readTry == 0) {
                            runCatching {
                                val sb = StringBuilder("IME诊断：")
                                val w0 = imeWindow()
                                val wr = Rect().also { w0?.getBoundsInScreen(it) }
                                val rr = Rect().also { w0?.root?.getBoundsInScreen(it) }
                                sb.append("win=$wr root=$rr n=${imeNodes.size}\n")
                                imeNodes.forEach { n ->
                                    val r = Rect().also { n.getBoundsInScreen(it) }
                                    sb.append("  ${n.className?.toString()?.substringAfterLast('.')} t='${n.text}' cd='${n.contentDescription}' b=$r vis=${n.isVisibleToUser} clk=${n.isClickable}\n")
                                }
                                Store.vlog(svc, sb.toString())
                            }
                        }
                        targets = findImeActionKeyCandidates(imeNodes)
                    } finally {
                        imeNodes.forEach { runCatching { it.recycle() } }
                    }
                    if (targets.isNotEmpty()) break
                    if (readTry < 3) {
                        LogBus.log("双击悬浮球：键盘节点未就绪（第${readTry + 1}次），90ms 后重读")
                        Thread.sleep(90)
                        if (imeRect() == null) break
                    }
                }
                // v2.05：没有任何键位候选，或只有「结构猜测」候选（无真实节点）时，
                // 先截屏 OCR 学习一次准确位置；OCR 成功会记下键位，之后双击直接点学习位置，不再 OCR。
                val structuralOnly = targets.isNotEmpty() && targets.all { isStructuralGuess(it.desc) }
                if (targets.isEmpty() || structuralOnly) {
                    if (round == 0) {
                        LogBus.log(
                            if (targets.isEmpty()) "双击悬浮球：没有识别到键盘上的搜索键位，尝试截屏 OCR 学习定位"
                            else "双击悬浮球：无障碍只有结构猜测键位，先截屏 OCR 学习准确位置"
                        )
                        mark(if (targets.isEmpty()) "无搜索键" else "结构猜测")
                    }
                    if (tryOcrSearchKeyFallback(pasteTarget, inputId, targetPackage, pasted) { label -> mark(label) }) {
                        mark("OCR确认")
                        flushMarks()
                        return 2
                    }
                    // OCR 没成功（无截屏权限/没读出键名等）：有结构猜测候选时仍按旧逻辑点一次试试
                    if (targets.isEmpty()) {
                        if (round == 0) flushMarks()
                        return 3
                    }
                }
                val cand = targets.first()
                LogBus.log("双击悬浮球：自动搜索键位(${cand.x},${cand.y}) ${cand.desc}")
                val kbBefore = imeRect()
                if (!tapAt(cand.x, cand.y)) {
                    LogBus.log("双击悬浮球：点搜索键的手势提交失败")
                    break
                }
                if (round == 0) mark("点搜索(${cand.desc.take(14)})")
                val verdict = verifyImeTap(pasteTarget, inputId, targetPackage, pasted, kbBefore)
                if (verdict == 1) {
                    mark(if (round == 0) "确认" else "重试确认")
                    flushMarks()
                    Store.vlog(svc, "自动搜索键位：${if (round == 0) "主选" else "重试"}(${cand.x},${cand.y}) ${cand.desc}")
                    LogBus.log("双击悬浮球：自动搜索成功（${if (round == 0) "主选" else "重试"} 键位 ${cand.desc}）")
                    return 2
                }
                LogBus.log("双击悬浮球：键位(${cand.x},${cand.y}) 点到了其他键，已还原输入框")
                if (isDebuggable()) Store.vlog(svc, "自动搜索未中：round=$round (${cand.x},${cand.y}) ${cand.desc} verdict=$verdict imeRectNow=${imeRect()}")
            }
            LogBus.log("双击悬浮球：按无障碍键位未触发搜索，尝试截屏 OCR 定位搜索键")
            if (tryOcrSearchKeyFallback(pasteTarget, inputId, targetPackage, pasted) { label -> mark(label) }) {
                mark("OCR确认")
                flushMarks()
                return 2
            }
            mark("确认失败")
            flushMarks()
            LogBus.log("双击悬浮球：自动搜索未成功，请手动点搜索")
            return 3
        } catch (e: Exception) {
            LogBus.log("双击悬浮球异常：${e.message}")
            return 0
        }
    }

    /**
     * v1.85：粘贴后轮询同一个输入框节点（每 30ms 一次 refresh），通常 30~60ms 就能读到内容；
     * 节点失效或读不到时才退回轻量重找，仍读不到再走原来的 readInputText。
     */
    private fun waitPastedText(
        node: AccessibilityNodeInfo,
        inputId: String,
        targetPackage: String,
        timeoutMs: Long
    ): String {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        var stillValid = true
        while (true) {
            if (runCatching { node.refresh() }.getOrDefault(false)) {
                val txt = runCatching { node.text?.toString() }.getOrNull()?.trim().orEmpty()
                if (txt.isNotEmpty()) return txt
            } else {
                stillValid = false
                break
            }
            if (SystemClock.uptimeMillis() >= deadline) break
            Thread.sleep(30)
        }
        val fresh = findTopInput(inputId, targetPackage)
        val txt = fresh?.let { runCatching { it.text?.toString() }.getOrNull()?.trim().orEmpty() }.orEmpty()
        if (txt.isNotEmpty()) return txt
        if (!stillValid || SystemClock.uptimeMillis() >= deadline) {
            return readInputText(inputId, targetPackage)?.trim().orEmpty()
        }
        return ""
    }

    /**
     * v1.87：点完搜索键位后复核输入框与键盘（每 35ms 采样一次）。
     *
     * 返回 1=键位有效（输入框内容仍等于关键词且键盘没有进入组合输入态）；
     * 返回 2=点到的是会改文本的键（如数字 0、空格、标点），已把输入框还原为关键词。
     *
     * 内容变化 / 键盘区域变化都必须“连续两次采样一致”才判定为误点：
     * 单次读到空值、或页面过渡瞬间的布局抖动不算，避免把已经成功的搜索误判成点错。
     */
    private fun verifyImeTap(
        node: AccessibilityNodeInfo?,
        inputId: String,
        targetPackage: String,
        keyword: String,
        kbBefore: Rect? = imeRect()
    ): Int {
        val t0 = SystemClock.uptimeMillis()
        var badTxt: String? = null
        var badKb: Rect? = null
        while (true) {
            Thread.sleep(35)
            val kb1 = imeRect()
            // 键盘反而消失（收起）的情况不算误点：有些 App 点搜索后会自动收键盘，按已提交处理。
            if (kbBefore != null && kb1 == null) return 1
            val txt = readInputTextReuse(node, inputId, targetPackage)
            if (txt != null && txt != keyword) {
                if (badTxt != null) {
                    LogBus.log("自动搜索：输入框被键位改成“${txt.take(30)}”，判定点到了别的键，正在还原")
                    if (isDebuggable()) Store.vlog(svc, "复核：输入框内容变了 “${txt.take(30)}”（关键词“$keyword”）")
                    val fixed = restoreInputText(node, inputId, targetPackage, keyword)
                    LogBus.log(if (fixed) "自动搜索：已把输入框还原为“$keyword”" else "自动搜索：输入框还原失败")
                    return 2
                }
                badTxt = txt
            } else {
                badTxt = null
            }
            // 九宫格点数字/字母时先进“组合输入态”：输入框节点文本不变，但键盘顶部会冒出
            // 候选栏、键盘区域整体变高。连续两次都读到同样的变化才确认是点到了普通键。
            val kbChanged = kbBefore != null && kb1 != null &&
                (kotlin.math.abs(kb1.top - kbBefore.top) > 12 || kotlin.math.abs(kb1.bottom - kbBefore.bottom) > 12)
            if (kbChanged && kb1 != null) {
                val prev = badKb
                if (prev != null &&
                    kotlin.math.abs(prev.top - kb1.top) <= 6 &&
                    kotlin.math.abs(prev.bottom - kb1.bottom) <= 6
                ) {
                    LogBus.log("自动搜索：点键后键盘区域变化（top ${kbBefore!!.top}→${kb1.top}），判定点到了数字/字母键，正在还原")
                    if (isDebuggable()) Store.vlog(svc, "复核：键盘区域变化 $kbBefore → $kb1")
                    val fixed = restoreInputText(node, inputId, targetPackage, keyword)
                    LogBus.log(if (fixed) "自动搜索：已把输入框还原为“$keyword”" else "自动搜索：输入框还原失败")
                    return 2
                }
                badKb = Rect(kb1)
            } else {
                badKb = null
            }
            val elapsed = SystemClock.uptimeMillis() - t0
            // v1.87：无障碍对组合态（键盘窗口变高）的反映有延迟，实测点完 260ms 时窗口 bounds 还没更新，
            // 所以要等到 520ms 没见到任何异常才判定“点中搜索键”。
            if (badTxt == null && badKb == null && elapsed >= 520) return 1
            // 异常状态持续到 700ms 仍未恢复：保守处理，还原输入框按点错算
            if (elapsed >= 700) {
                if (badTxt != null || badKb != null) {
                    LogBus.log("自动搜索：点键后状态持续异常，正在还原输入框")
                    val fixed = restoreInputText(node, inputId, targetPackage, keyword)
                    LogBus.log(if (fixed) "自动搜索：已把输入框还原为“$keyword”" else "自动搜索：输入框还原失败")
                    return 2
                }
                return 1
            }
        }
    }

    /** 当前输入法窗口在屏幕上的区域（拿不到时返回 null）。用于判断点键后键盘是否因组合态变高。 */
    private fun imeRect(): Rect? = runCatching {
        val w = imeWindow() ?: return null
        val r = Rect()
        w.getBoundsInScreen(r)
        if (r.width() > 0 && r.height() > 0) r else null
    }.getOrNull()

    /**
     * v1.92：等键盘拉起/收起动画真正结束。
     * 从点击输入框时刻 tTap 起至少等 minElapsedMs，并且持续 25ms 轮询 IME 窗口区域：
     * 区域高度足够（≥屏高 18%）且连续 70ms 不变，才认为动画结束并返回耗时(ms)；超时返回 -1。
     * 旧版固定 360ms 从 tTap 起算，但实际弹键盘在点击后 60~270ms 才开始，冷键盘动画结束时已 >420ms。
     */
    private fun waitImeSettled(tTap: Long, minElapsedMs: Long, timeoutMs: Long): Long {
        val deadline = tTap + timeoutMs
        val screenH = realScreenSize().second
        val minH = (screenH * 0.18f).toInt()
        val maxTop = (screenH * 0.82f).toInt()
        var last: Rect? = null
        var stableSince = 0L
        while (true) {
            val now = SystemClock.uptimeMillis()
            if (now >= deadline) return -1L
            val r = imeRect()
            // v1.92 实测：动画途中 IME 窗口 bounds 会滑到屏幕下方（如 top=2659、bottom=3610），
            // 不能只判断高度，必须确认键盘主体已经进入屏幕（top 在上部 82% 以内）。
            if (r != null && r.height() >= minH && r.top >= 0 && r.top <= maxTop) {
                val prev = last
                if (prev == null || kotlin.math.abs(r.top - prev.top) > 2 || kotlin.math.abs(r.bottom - prev.bottom) > 2) {
                    last = Rect(r)
                    stableSince = now
                } else if (now - tTap >= minElapsedMs && now - stableSince >= 70L) {
                    return now - tTap
                }
            } else {
                last = null
                stableSince = 0L
            }
            Thread.sleep(25)
        }
    }

    /** 点到错误键后把输入框内容写回关键词，并确认写入成功。 */
    private fun restoreInputText(
        node: AccessibilityNodeInfo?,
        inputId: String,
        targetPackage: String,
        keyword: String
    ): Boolean {
        var target: AccessibilityNodeInfo = node?.let {
            if (runCatching { it.refresh() }.getOrDefault(false)) it else null
        } ?: findTopInput(inputId, targetPackage) ?: return false
        for (round in 0 until 2) {
            // 先清空再写回：组合输入态（九宫格候选栏里的 0）靠一次 SET_TEXT 覆盖不干净
            setText(target, "")
            setText(target, keyword)
            if (runCatching { target.refresh() && target.text?.toString() == keyword }.getOrDefault(false)) return true
            target = findTopInput(inputId, targetPackage) ?: break
        }
        return runCatching { target.refresh() && target.text?.toString() == keyword }.getOrDefault(false)
    }

    /** 读输入框当前内容：优先节点 refresh（一次跨进程调用）；失效才走整树查找。null=输入框已消失。 */
    private fun readInputTextReuse(
        node: AccessibilityNodeInfo?,
        inputId: String,
        targetPackage: String
    ): String? {
        if (node != null && runCatching { node.refresh() }.getOrDefault(false)) {
            val t = runCatching { node.text?.toString() }.getOrNull()
            if (t != null) return t
        }
        return readInputText(inputId, targetPackage)
    }

    /**
     * 找顶部搜索框：配置了搜索框ID就按 ID 找；否则用 BFS 只扫屏幕顶部区域。
     *
     * v1.85：原来是“整树 collect 再筛”。行者页面 300+ 节点，每个节点的 getChild/getBounds
     * 都是跨进程调用，一次要扫好几百毫秒（键盘弹出后连输入法的树一起扫更慢）。
     * 现在边遍历边剪枝：列表 RecyclerView/ListView 整棵跳过、完全落在顶部 32% 屏高以下
     * 或横向出屏的子树也跳过，只扫顶栏几十个节点；快速扫描没命中再退回旧版整树查找兜底。
     */
    private fun findTopInput(inputId: String, targetPackage: String): AccessibilityNodeInfo? {
        val roots = allRoots()
        if (inputId.isNotBlank()) {
            for (root in roots) {
                val pkg = root.packageName?.toString().orEmpty()
                val fullId = if (inputId.contains("/")) inputId
                else "$pkg:id/${inputId.removePrefix("id/")}"
                val hits = runCatching { root.findAccessibilityNodeInfosByViewId(fullId) }.getOrNull()
                val found = hits?.firstOrNull { it.isEditable && visibleOnScreen(it) }
                    ?: hits?.firstOrNull { it.isEditable }
                if (found != null) return found
            }
        }
        val (screenW, screenH) = realScreenSize()
        val topLimit = (screenH * 0.32f).toInt()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        roots.forEach { queue.addLast(it) }
        val r = Rect()
        var visited = 0
        var candidate: AccessibilityNodeInfo? = null
        while (queue.isNotEmpty() && visited < 260) {
            val n = queue.removeFirst()
            visited++
            val cls = runCatching { n.className?.toString() }.getOrNull().orEmpty()
            // 订单列表整棵子树跳过（搜索框不可能在列表里）
            if (cls.contains("RecyclerView") || cls.contains("ListView")) continue
            runCatching { n.getBoundsInScreen(r) }
            // 整棵子树都在顶部搜索区下方 → 不再往里走
            if (r.height() > 0 && r.top >= topLimit) continue
            // 横向已经出屏的子树跳过
            if (r.width() > 0 && (r.left >= screenW || r.right <= 0)) continue
            if (runCatching { n.isEditable }.getOrDefault(false)
                && r.width() > 0 && r.height() > 0 && r.top < topLimit
                && runCatching { n.isEnabled && n.isVisibleToUser }.getOrDefault(false)
            ) {
                if (runCatching { n.isFocused }.getOrDefault(false)) return n
                if (candidate == null) candidate = n
                continue
            }
            val count = runCatching { n.childCount }.getOrDefault(0)
            for (i in 0 until count) {
                runCatching { n.getChild(i) }.getOrNull()?.let { queue.addLast(it) }
            }
        }
        if (candidate != null) {
            LogBus.log("搜索框快速命中（扫了 $visited 个节点）")
            return candidate
        }

        // 兜底：快速扫描没找到（页面结构特殊/输入框在别的位置）→ 按旧版整树查找，保证行为不变
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        roots.forEach { collect(it, nodes) }
        val found = findInput(nodes, roots, inputId, targetPackage) ?: return null
        if (inputId.isNotBlank()) return found
        val fr = Rect().also { found.getBoundsInScreen(it) }
        if (fr.width() > 0 && fr.top < topLimit) return found
        LogBus.log("输入框不在页面顶部（top=${fr.top}），不当作搜索框")
        return null
    }

    /** 直接读系统剪贴板（Android 10+ 非前台可能返回 null，由调用方兜底）。 */
    private fun clipboardText(): String? = runCatching {
        val cm = svc.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip ?: return@runCatching null
        if (clip.itemCount <= 0) return@runCatching null
        clip.getItemAt(0).coerceToText(svc)?.toString()
    }.getOrNull()

    /**
     * 提交搜索（v3.3 顺序：下拉刷新 → 键盘动作键 → App 搜索节点 → 回车）。
     *
     * 历史上的坑，逐条都踩过：
     * - v3.1 只认「text 精确 == 搜索 且 clickable」的节点，这台机器上一个都找不到；
     * - v3.2 把输入框右侧图标当搜索键，点到了“+”（圆通 ivMoreOp）；
     * - v3.2.2 靠键盘动作键的比例坐标，坐标算错 120px（用了可用高度而非物理屏）。
     *
     * 因此 v3.3 改成「先下拉刷新」：圆通列表是 SwipeRefreshLayout，在屏幕中部往下拉
     * 就会带着输入框里的四位数字重新拉取列表，效果等同搜索，且
     * 不依赖输入法、不点任何按钮、不需要猜坐标 —— 零误触，也适配不同机型。
     * 只有下拉没生效时，才退回键盘动作键 / App 搜索节点 / 回车，并逐个做结果复核。
     */
    private fun triggerSearch(
        input: AccessibilityNodeInfo,
        label: String,
        targetPackage: String,
        code: String,
        inputId: String,
        mark: (String) -> Unit = {}
    ): Boolean {
        // ---- 0. 主路径：下拉刷新 ----
        // v3.3 起把「下拉刷新」提到第一位。真机验证：圆通列表是 SwipeRefreshLayout，
        // 在屏幕中部往下拉就会带着输入框里的四位数字重新拉取列表，效果等同搜索；
        // 而键盘搜索键位置随机型/输入法而异，历史上点偏过“+”，回车又会收键盘不搜索。
        // 下拉不依赖输入法、不点任何按钮，零误触，因此作为首选。
        when (submitByPull(code, inputId, targetPackage, input, mark)) {
            1 -> {
                LogBus.log("已通过“下拉刷新”完成搜索，取件码 $code")
                return true
            }
            2 -> {
                // 手势发出去了，但列表文本没变化（常见于"同一个码连搜两次"，
                // 列表本来就还是这一张卡）。这里不再退回键盘，直接交给 OCR 复核：
                // 码对不上会被拦下，码对得上就是用户想要的重复打印。
                LogBus.log("下拉已执行但列表无变化，交给 OCR 复核，取件码 $code")
                return true
            }
        }

        for (attempt in 1..2) {
            // 0) 必须用「真实触摸」点一下输入框，这是搜索能否成功的关键。
            //
            // 真机实测（圆通 + 搜狗输入法小米版）：
            // - 用无障碍 ACTION_CLICK 或直接 SET_TEXT 填入数字时，输入法并没有
            //   真正绑定到这个输入框，键盘右下角显示的是普通回车「←」，
            //   点它只会收起键盘，永远不会触发搜索；
            // - 只有走真实触摸（dispatchGesture）点进输入框，输入法才算绑定，
            //   那颗键才会变成蓝色「搜索」，点下去才真的过滤列表。
            //   这一点用肉眼对比两张截图即可确认，也是"填了码却不搜索"的真凶。
            val ir = Rect().also { input.getBoundsInScreen(it) }
            if (ir.width() > 0 && ir.height() > 0) {
                if (!tapAt(ir.centerX(), ir.centerY())) {
                    runCatching { input.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                }
            } else {
                runCatching { input.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
            }
            Thread.sleep(if (attempt == 1) 700L else 500L)

            val roots = allRoots()
            val fresh = mutableListOf<AccessibilityNodeInfo>()
            val extras = mutableListOf<AccessibilityNodeInfo>()
            val imeNodes = mutableListOf<AccessibilityNodeInfo>()
            try {
                roots.forEach { collect(it, fresh) }
                collectImeNodes(imeNodes)
                val currentInput = findInput(fresh, roots, inputId, targetPackage) ?: input
                val pkg = resolvePackage(fresh, targetPackage)
                val inputRect = Rect().also { currentInput.getBoundsInScreen(it) }
                val before = resultSignature(inputRect, pkg)

                LogBus.log(
                    "第${attempt}次提交搜索｜目标包名=$pkg｜键盘=${if (imeWindow() != null) "已弹出" else "未弹出"}" +
                        "｜键盘节点=${imeNodes.size}"
                )

                // ---- A. 键盘动作键：真机验证唯一有效的提交方式 ----
                val kbdKey = findImeActionKey(imeNodes)
                if (kbdKey != null) {
                    LogBus.log("键盘动作键定位：(${kbdKey.x},${kbdKey.y}) ${kbdKey.desc}")
                    if (tapAt(kbdKey.x, kbdKey.y)) {
                        if (confirmSearch(inputRect, before, code, inputId, targetPackage, kbdKey.desc)) return true
                    }
                }

                // ---- A2. 下拉刷新（兜底路径里不再重复，已作为首选独立执行） ----

                // ---- B. 目标 App 内的搜索节点 / 输入框右侧图标按钮 ----
                val candidates = buildSearchCandidates(
                    fresh, imeNodes, currentInput, label, pkg, extras
                )
                if (candidates.isEmpty()) {
                    logNoCandidate(fresh, imeNodes, currentInput, label, pkg)
                } else {
                    LogBus.log("第${attempt}次搜索候选(${candidates.size})：" +
                        candidates.joinToString { "${it.name}[${it.source}/P${it.priority}]" })
                }
                for (cand in candidates) {
                    val clicked = runCatching {
                        cand.node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }.getOrDefault(false)
                    if (!clicked) {
                        LogBus.log("点击“${cand.name}”失败，换下一个候选")
                        continue
                    }
                    if (confirmSearch(inputRect, before, code, inputId, targetPackage, cand.name)) return true
                }

                // ---- C. 最后的兜底：输入框回车 ----
                // 注意：这台机器上回车只收起键盘、不触发搜索，
                // 所以放在所有点击之后，且同样要过搜索结果校验。
                if (submitByEnter(currentInput, inputRect, code, inputId, targetPackage, attempt)) return true
            } finally {
                fresh.forEach { runCatching { it.recycle() } }
                imeNodes.forEach { runCatching { it.recycle() } }
                extras.forEach { runCatching { it.recycle() } }
            }
            Thread.sleep(300)
        }
        LogBus.log("搜索触发失败：下拉刷新、键盘动作键、App按钮、回车均未使结果变化")
        return false
    }

    /**
     * 点击后确认「搜索结果区真的变了」。
     *
     * v3.1 的致命误判：只检查输入框数字没被改，就把"点了一下但什么都没发生"
     * 当成搜索成功，于是日志写着"已触发搜索"，用户看到的列表却纹丝不动。
     * 这里改为对比输入框以下区域的文本指纹 —— 圆通搜索命中/空结果都会刷新列表，
     * 而单纯收起键盘不会影响列表区文本。
     */
    private fun confirmSearch(
        inputRect: Rect,
        before: String,
        code: String,
        inputId: String,
        targetPackage: String,
        name: String
    ): Boolean {
        // 搜索是网络请求，先等 0.8s，没变化再补 0.7s
        for (wait in longArrayOf(800L, 700L)) {
            Thread.sleep(wait)
            val text = readInputText(inputId, targetPackage)
            if (text != null && text != code) {
                LogBus.log("点击“$name”后输入框变为“$text”，判定点错，回填 $code")
                refillInput(inputId, targetPackage, code)
                return false
            }
            val now = resultSignature(inputRect, targetPackage)
            if (now != before) {
                // 复核：再等 400ms 看结果是否仍然不同于搜索前。
                // 注意判断条件要跟"搜索前"比，不能跟中间某一次采样比 ——
                // 列表是逐条渲染的，卡片出现过程中间会有瞬时状态，
                // 要求两次采样完全相同会把"已经搜出来了"误判成抖动。
                Thread.sleep(400)
                val again = resultSignature(inputRect, targetPackage)
                if (again != before) {
                    LogBus.log("已通过“$name”触发搜索（结果已换成 $again），取件码 $code 保持正确")
                    return true
                }
                LogBus.log("“$name”后结果只是短暂抖动，继续等待")
            }
        }
        LogBus.log("点击“$name”后结果无变化，判定未触发搜索")
        return false
    }

    /**
     * 在输入法窗口里定位「搜索/发送」动作键。
     *
     * 优先按文字（搜索/查询/前往/完成…）找；搜狗这类键盘不暴露键位节点时，
     * 退回几何定位：取键盘主键区内「最靠下、再靠右」的键。
     *
     * 关键约束：排除键盘底部工具行（设置/剪贴板/收起键盘）。
     * v3.1 就是因为直接取"最右下角"，点到了剪贴板按钮，坐标 y=2265~2349
     * 其实是工具行，而真正的搜索键在 y≈2080~2205。
     */
    /** 键盘上一个可点的位置。节点可能为 null（该输入法不暴露键位，只能按比例点）。 */
    private data class ImeTarget(val x: Int, val y: Int, val desc: String)

    // ================= v2.05：搜索键位学习缓存 =================
    // 思路：OCR 只在「还没学过 / 学过的位置失效」时跑；学到的不是屏幕绝对坐标，
    // 而是「相对键盘窗口右下角的偏移(dx,dy) + 学习时的键盘宽度」。
    // 因为键盘顶部会随候选栏/九宫格/全键盘变化而上下移动，但右下角动作键相对
    // 键盘右下角基本不动；按宽度分桶（同一输入法不同宽度如悬浮键盘分开存），
    // 切换输入法按包名分开存，避免串位。
    private data class LearnedKey(val dx: Int, val dy: Int, val w: Int, val count: Int)

    private fun keyCachePrefs() =
        svc.getSharedPreferences("pick_key_cache", android.content.Context.MODE_PRIVATE)

    /** 当前输入法包名（取键盘窗口根节点包名；拿不到时退回默认输入法 ID 的包名部分）。 */
    private fun imePackageName(): String {
        runCatching {
            val root = imeWindow()?.root
            if (root != null) {
                val pkg = runCatching { root.packageName?.toString() }.getOrNull()
                runCatching { root.recycle() }
                if (!pkg.isNullOrBlank()) return pkg
            }
        }
        val def = runCatching {
            android.provider.Settings.Secure.getString(svc.contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD)
        }.getOrNull()
        return def?.substringBefore("/")?.takeIf { it.isNotBlank() } ?: "ime"
    }

    private fun learnedKeyName(pkg: String, ime: Rect): String =
        pkg + "#" + Math.round(ime.width() / 40f)

    private fun loadLearnedKey(pkg: String, ime: Rect): LearnedKey? {
        val raw = keyCachePrefs().getString(learnedKeyName(pkg, ime), null) ?: return null
        val p = raw.split(",")
        if (p.size < 4) return null
        val dx = p[0].toIntOrNull() ?: return null
        val dy = p[1].toIntOrNull() ?: return null
        val w = p[2].toIntOrNull() ?: return null
        val cnt = p[3].toIntOrNull() ?: return null
        if (w <= 0 || cnt <= 0) return null
        if (kotlin.math.abs(w - ime.width()) > ime.width() * 0.2f) return null
        return LearnedKey(dx, dy, w, cnt)
    }

    /** 把学习缓存换算回当前键盘的屏幕坐标；落在键盘外或不在右下动作键区域则视为无效。 */
    private fun learnedPoint(lk: LearnedKey, ime: Rect): Pair<Int, Int>? {
        if (ime.width() <= 0 || ime.height() <= 0) return null
        val scale = ime.width().toFloat() / lk.w
        val x = ime.right - Math.round(lk.dx * scale)
        val y = ime.bottom - Math.round(lk.dy * scale)
        if (x < ime.left + ime.width() * 0.5f || x > ime.right) return null
        if (y < ime.top + ime.height() * 0.35f || y > ime.bottom) return null
        return x to y
    }

    /** 记一次成功的键位；与已有点位一致则确认次数 +1（位置漂移超过 14px 视为新点位，从 1 重新计）。 */
    private fun saveLearnedKey(pkg: String, ime: Rect, x: Int, y: Int): LearnedKey? {
        val dx = ime.right - x
        val dy = ime.bottom - y
        if (dx < 0 || dy < 0 || dx > ime.width() || dy > ime.height()) return null
        val old = loadLearnedKey(pkg, ime)
        val same = old != null && old.w == ime.width() &&
            kotlin.math.abs(old.dx - dx) <= 14 && kotlin.math.abs(old.dy - dy) <= 14
        val cnt = if (same) old!!.count + 1 else 1
        keyCachePrefs().edit().putString(
            learnedKeyName(pkg, ime),
            "$dx,$dy,${ime.width()},$cnt,${System.currentTimeMillis()}"
        ).apply()
        return LearnedKey(dx, dy, ime.width(), cnt)
    }

    private fun clearLearnedKey(pkg: String, ime: Rect) {
        keyCachePrefs().edit().remove(learnedKeyName(pkg, ime)).apply()
    }

    /** 该候选是否只是按键盘结构猜的（没有真实无障碍节点支撑）。 */
    private fun isStructuralGuess(desc: String): Boolean =
        desc.contains("结构定位") || desc.contains("(主键区")

    /**
     * v2.04：无障碍键位点完仍未触发搜索时的兜底 —— 截屏，裁出键盘区域做 OCR，
     * 在键盘里找「搜索 / Search / 发送 / 前往 / 完成」等动作键位置并点击复核。
     *
     * 注意有些输入法用的是艺术字/图标字体，OCR 可能把「搜索」识别成错字或漏识：
     *  - 先按关键词模糊匹配（含「搜」「索」单字、常见误识字、英文 Search/Send/Go/Enter）；
     *  - 关键词都没命中时，退而取键盘主键区右下角最靠右下的那一行文字位置
     *    （多数中文输入法右下角就是动作键，字体再花哨也不影响位置）。
     * OCR 截图会先放大 2 倍再识别，提升艺术字/小字号的可读性；全部坐标换算回屏幕绝对坐标。
     */
    private fun tryOcrSearchKeyFallback(
        node: AccessibilityNodeInfo?,
        inputId: String,
        targetPackage: String,
        keyword: String,
        mark: (String) -> Unit
    ): Boolean {
        val ime = imeRect() ?: run {
            LogBus.log("截屏OCR定位：键盘已收起，跳过")
            return false
        }
        val targets = runCatching { ocrFindSearchKeyTargets(ime) }.getOrElse {
            LogBus.log("截屏OCR定位异常：${it.message}")
            emptyList()
        }
        if (targets.isEmpty()) {
            LogBus.log("截屏OCR定位：未找到键盘搜索键候选")
            return false
        }
        for ((idx, cand) in targets.take(3).withIndex()) {
            val kbBefore = imeRect()
            LogBus.log("截屏OCR定位：尝试候选${idx + 1} (${cand.x},${cand.y}) ${cand.desc}")
            if (!tapAt(cand.x, cand.y)) {
                LogBus.log("截屏OCR定位：候选点击手势提交失败")
                continue
            }
            if (idx == 0) mark("OCR点搜索")
            val verdict = verifyImeTap(node, inputId, targetPackage, keyword, kbBefore)
            if (verdict == 1) {
                Store.vlog(svc, "自动搜索键位：OCR截屏(${cand.x},${cand.y}) ${cand.desc}")
                LogBus.log("双击悬浮球：截屏 OCR 定位搜索键成功（${cand.x},${cand.y} ${cand.desc}）")
                // v2.05：点中即把相对键盘右下角的偏移记成学习键位，下次直接复用（不再 OCR）
                val refIme = kbBefore ?: imeRect()
                val learned = if (refIme != null) saveLearnedKey(imePackageName(), refIme, cand.x, cand.y) else null
                if (learned != null) {
                    LogBus.log("双击悬浮球：已记住搜索键位（相对键盘右下角 dx=${learned.dx} dy=${learned.dy}，键盘宽${learned.w}），下次直接复用")
                }
                return true
            }
            LogBus.log("截屏OCR定位：候选(${cand.x},${cand.y}) 未触发搜索，已还原输入框")
        }
        return false
    }

    /** 截屏 → 裁剪键盘区并放大 2 倍 → OCR → 返回按可信度排序的搜索键屏幕坐标候选。 */
    private fun ocrFindSearchKeyTargets(ime: Rect): List<ImeTarget> {
        val (screenW, screenH) = realScreenSize()
        if (ime.width() < screenW * 0.5f || ime.height() < screenH * 0.15f) {
            LogBus.log("截屏OCR定位：键盘区域异常 $ime")
            return emptyList()
        }
        val shot = ScreenCapture.capture(svc) ?: run {
            LogBus.log("截屏OCR定位：截屏失败（无截图权限或系统限制）")
            return emptyList()
        }
        var crop: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            val sx = shot.width.toFloat() / screenW
            val sy = shot.height.toFloat() / screenH
            val left = (ime.left * sx).toInt().coerceIn(0, shot.width - 1)
            val top = (ime.top * sy).toInt().coerceIn(0, shot.height - 1)
            val right = (ime.right * sx).toInt().coerceIn(left + 1, shot.width)
            val bottom = (ime.bottom * sy).toInt().coerceIn(top + 1, shot.height)
            val cw = right - left
            val ch = bottom - top
            crop = Bitmap.createBitmap(shot, left, top, cw, ch)
            // 2 倍放大：艺术字/非常规字体在小字号下更容易被 OCR 读出来
            val up = 2
            scaled = Bitmap.createScaledBitmap(crop, cw * up, ch * up, true)
            val engine = OcrEngine()
            val lines = try {
                engine.recognizeLines(scaled)
            } finally {
                runCatching { engine.close() }
            }
            if (isDebuggable()) {
                runCatching {
                    Store.vlog(
                        svc,
                        "截屏OCR键盘：ime=$ime crop=${cw}x$ch 行数=${lines.size}\n" +
                            lines.joinToString("\n") { "  '${it.first.take(20)}' ${it.second}" }
                    )
                }
            }
            LogBus.log("截屏OCR键盘：识别到 ${lines.size} 行文字")
            // OCR 坐标（放大后的裁剪图）换算回屏幕绝对坐标
            fun toScreenX(r: Rect): Int {
                val inShot = left + r.centerX().toFloat() / up
                return (inShot / sx).toInt()
            }
            fun toScreenY(r: Rect): Int {
                val inShot = top + r.centerY().toFloat() / up
                return (inShot / sy).toInt()
            }
            data class OcrKey(val raw: String, val norm: String, val r: Rect, val score: Int, val cx: Int, val cy: Int)
            val all = mutableListOf<OcrKey>()
            for ((raw, r) in lines) {
                val norm = raw.lowercase().filter { it.isLetterOrDigit() }
                if (norm.isEmpty()) continue
                val cx = toScreenX(r)
                val cy = toScreenY(r)
                if (cx !in ime.left..ime.right || cy !in ime.top..ime.bottom) continue
                all.add(OcrKey(raw, norm, r, 0, cx, cy))
            }
            val kh = ime.height().toFloat()
            val kw = ime.width().toFloat()
            fun relY(k: OcrKey) = (k.cy - ime.top) / kh
            fun relX(k: OcrKey) = (k.cx - ime.left) / kw
            val strongWords = listOf(
                "搜索", "搜素", "搜萦", "搜系", "搜繁", "拽索", "接索", "查询", "检索",
                "前往", "发送", "确认", "确定", "完成", "提交", "search", "send", "enter", "done"
            )
            val exactWords = setOf("搜", "索", "go", "sou")
            val toolbarWords = listOf("剪贴板", "输入法", "切换", "收起", "键盘", "表情", "符号", "空格", "数字")
            val scored = all.map { k ->
                var sc = 0
                if (strongWords.any { k.norm.contains(it) }) sc = 3
                else if (k.norm in exactWords) sc = 2
                // 艺术字常把「搜索」识别成带「搜/索」的 2~4 字错词
                else if (k.norm.length <= 4 && (k.norm.contains("搜") || k.norm.contains("索"))) sc = 2
                if (toolbarWords.any { k.norm.contains(it) }) sc = 0
                k.copy(score = sc)
            }
            val out = mutableListOf<ImeTarget>()
            fun addUnique(t: ImeTarget) {
                if (out.none { kotlin.math.abs(it.x - t.x) < 14 && kotlin.math.abs(it.y - t.y) < 14 }) out.add(t)
            }
            // 1) 关键词命中：只在键盘中下部找，避免命中候选栏/顶部粘贴条
            val keys = scored.filter { it.score > 0 && relY(it) >= 0.30f }
                .sortedWith(
                    compareByDescending<OcrKey> { it.score }
                        .thenByDescending { if (it.score >= 3) relX(it) >= 0.45f else true }
                        .thenByDescending { it.cy }
                        .thenByDescending { it.cx }
                )
            for (k in keys) {
                addUnique(ImeTarget(k.cx, k.cy, "OCR「${k.raw.trim().take(8)}」(${k.norm.take(8)})"))
                if (out.size >= 3) break
            }
            // 2) 特殊情况：整条底部按钮（横向较长、位于底部）
            if (out.isEmpty()) {
                val bottomBar = scored.filter {
                    it.score > 0 && relY(it) >= 0.55f && (it.r.right - it.r.left) >= kw * 0.25f
                }.sortedByDescending { it.cy }
                bottomBar.firstOrNull()?.let {
                    addUnique(ImeTarget(it.cx, it.cy, "OCR底栏「${it.raw.trim().take(8)}」"))
                }
            }
            // 3) 艺术字/图标键 OCR 没读出关键词：取主键区右下角最靠右下的文字位置
            if (out.isEmpty()) {
                val corner = scored.filter {
                    it.norm.length in 1..4 && relY(it) >= 0.55f && relX(it) >= 0.60f &&
                        toolbarWords.none { w -> it.norm.contains(w) } &&
                        it.norm.none { ch -> ch in '0'..'9' }
                }.sortedWith(compareByDescending<OcrKey> { it.cy }.thenByDescending { it.cx })
                corner.firstOrNull()?.let { k ->
                    addUnique(ImeTarget(k.cx, k.cy, "OCR右下角「${k.raw.trim().take(8)}」"))
                }
            }
            // 4) 键盘上啥字都没识别出来（纯图标键）：按键盘几何取右下角动作键区域中心
            if (out.isEmpty()) {
                val x = (ime.right - kw * 0.088f).toInt()
                val y = (ime.bottom - kh * 0.33f).toInt()
                addUnique(ImeTarget(x, y, "OCR无文字·键盘右下角结构位"))
            }
            return out
        } finally {
            runCatching { scaled?.recycle() }
            runCatching { crop?.recycle() }
            runCatching { shot.recycle() }
        }
    }

    /**
     * 物理屏幕尺寸。
     *
     * 不能用 resources.displayMetrics —— 它返回的是「应用可用区域」
     * （这台机 2264 高，已扣掉状态栏和导航栏），而 dispatchGesture 用的是
     * 屏幕绝对坐标。v3.2.1 就是拿 2264 去算 89%，点到了 2015，
     * 比真正的搜索键（2143）高出 120px，正好落在键盘上方的空白里。
     */
    private fun realScreenSize(): Pair<Int, Int> {
        return runCatching {
            val wm = svc.getSystemService(android.content.Context.WINDOW_SERVICE)
                as android.view.WindowManager
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            if (dm.heightPixels > 0) dm.widthPixels to dm.heightPixels else null
        }.getOrNull() ?: (svc.resources.displayMetrics.widthPixels to svc.resources.displayMetrics.heightPixels)
    }

    /**
     * v1.86：定位键盘上的「搜索/发送」动作键，按可信度返回多个候选键位。
     *
     * 踩过的坑：搜狗输入法小米版根本不在无障碍树里暴露键位（实测只有 19 个节点，全是容器和
     * 底部工具栏图标），旧版只能拿屏幕比例 (0.89W, 0.89H) 盲点：这台 1080x2400 上刚好落在
     * 搜索键上沿，换台手机/换个键盘布局（键盘矮一点、工具栏高度不同）就会点到它上面的「0」。
     *
     * 现在按三层定位，全部以 IME 窗口与节点实际坐标为基准，不再用屏幕比例：
     *  1) 键盘节点里带「搜索/search/发送/前往/完成…」标签的键（Gboard、讯飞、百度等会暴露键位）；
     *  2) 暴露了整格键位节点时：取最底一行最靠右的键；
     *  3) 只有容器/工具栏节点时（搜狗这类）：用底部工具栏（剪贴板/切换输入法那排）的上沿
     *     反推主键区底边，再取右下角键的中心；同时给一个「下一行」备选，点错时由调用方还原重试。
     */
    private fun findImeActionKeyCandidates(imeNodes: List<AccessibilityNodeInfo>): List<ImeTarget> {
        val out = mutableListOf<ImeTarget>()
        if (imeNodes.isEmpty()) return out
        val (screenW, screenH) = realScreenSize()
        val win = imeWindow() ?: return out
        val wb = Rect().also { runCatching { win.getBoundsInScreen(it) } }
        val kr = minOf(screenW, wb.right)
        val kb = minOf(screenH, wb.bottom)
        val kw = kr - maxOf(0, wb.left)

        data class KeyNode(val n: AccessibilityNodeInfo, val r: Rect, val labels: List<String>)
        val all = ArrayList<KeyNode>()
        for (n in imeNodes) {
            val r = Rect().also { runCatching { n.getBoundsInScreen(it) } }
            if (r.width() <= 0 || r.height() <= 0) continue
            all.add(KeyNode(n, r, searchLabelsOf(n)))
        }
        // 键盘可见区域上沿：IME 窗口 rect 在部分 ROM 上是整屏/带透明区，此时用窗口内
        // 最靠上的整宽容器（候选栏/主键区容器）的上沿兜底。
        var kt = maxOf(0, wb.top)
        if (kb - kt > screenH * 0.75f) {
            val contentTop = all.filter { it.r.width() >= kw * 0.8f && it.r.top >= screenH * 0.30f && it.r.bottom > screenH * 0.6f }
                .minOfOrNull { it.r.top }
            if (contentTop != null) kt = contentTop
        }
        val kh = kb - kt
        // 悬浮键盘/分屏等异常形状不做几何推算，只认带标签的键
        val normalKb = kw >= screenW * 0.6f && kh >= screenH * 0.2f
        val inKb = if (normalKb) all.filter { it.r.centerX() in 0..kr && it.r.centerY() in kt..kb } else all

        // ---- 1) 带动作标签的键 ----
        val actionKeys = listOf("搜索", "查询", "检索", "前往", "发送", "search", "send", "go", "enter")
        val lateKeys = listOf("完成", "确定", "done", "确认", "提交")
        fun labelHit(labels: List<String>, keys: List<String>): Boolean = labels.any { raw ->
            val s = raw.trim().lowercase()
            keys.any { k -> s == k || (k.length >= 2 && k.any { it.code > 127 } && s.contains(k)) }
        }
        if (normalKb) {
            val minY = kt + kh * 0.18f
            for (keys in listOf(actionKeys, lateKeys)) {
                val hits = inKb.filter { (_, r, labels) ->
                    labels.isNotEmpty() && !isDangerousLabel(labels) &&
                        r.centerY() >= minY && labelHit(labels, keys) &&
                        r.width() >= kw * 0.03f && r.height() >= kh * 0.025f
                }.sortedWith(
                    compareByDescending<KeyNode> { it.r.centerY() }.thenByDescending { it.r.centerX() }
                )
                for (h in hits) {
                    val pos = ImeTarget(h.r.centerX(), h.r.centerY(), "键盘「${h.labels.first().take(8)}」键")
                    if (out.none { kotlin.math.abs(it.x - pos.x) < 8 && kotlin.math.abs(it.y - pos.y) < 8 }) out.add(pos)
                }
                if (out.isNotEmpty()) break
            }
        }
        if (!normalKb) return out

        // ---- 2) 暴露了整格键位节点：取最底一行最靠右的键 ----
        val toolbarWords = listOf("剪贴板", "输入法", "切换", "收起", "键盘", "表情", "语音", "设置", "符号", "emoji")
        val keyLike = inKb.filter { (_, r, labels) ->
            val joined = labels.joinToString(" ").lowercase()
            val cy = r.centerY()
            cy >= kt + kh * 0.25f &&
                r.height() in (kh * 0.11f).toInt()..(kh * 0.22f).toInt() &&
                r.width() >= kw * 0.04f && r.width() <= kw * 0.30f &&
                !isDangerousLabel(labels) &&
                toolbarWords.none { joined.contains(it) }
        }
        if (keyLike.size >= 8) {
            val bottomY = keyLike.maxOf { it.r.centerY() }
            val tol = (kh * 0.045f).toInt().coerceAtLeast(12)
            val bottomRow = keyLike.filter { kotlin.math.abs(it.r.centerY() - bottomY) <= tol }
            val rightMost = bottomRow.maxByOrNull { it.r.centerX() }
            if (rightMost != null && rightMost.r.centerX() >= kr - kw * 0.28f) {
                val pos = ImeTarget(
                    rightMost.r.centerX(), rightMost.r.centerY(),
                    "键盘右下角键(${rightMost.labels.firstOrNull() ?: "无标签"})"
                )
                if (out.none { kotlin.math.abs(it.x - pos.x) < 8 && kotlin.math.abs(it.y - pos.y) < 8 }) out.add(pos)
                return out
            }
        }

        // ---- 3) 只有容器/工具栏节点：按键盘结构反推右下角键位 ----
        // 底部工具栏（剪贴板/切换输入法等小按钮）的上沿就是主键区的下沿
        val toolbarNodes = inKb.filter { (n, r, labels) ->
            val clickable = runCatching { n.isClickable }.getOrDefault(false)
            (labels.isNotEmpty() || clickable) &&
                r.top >= kt + kh * 0.5f &&
                r.height() <= kh * 0.17f && r.width() <= kw * 0.5f &&
                !labelHit(labels, actionKeys)
        }
        val toolbarTop = toolbarNodes.minOfOrNull { it.r.top }
        val keyAreaBottom = toolbarTop ?: (kb - (kh * 0.02f).toInt())
        // v1.87：优先在主键区容器上取“最下一行最右列”的中心（搜狗等会把整块主键区作为一个 View 暴露）。
        // 比用整个键盘高度按比例估算更准，键盘高度/工具栏高度变化时也不会算偏到上一行“0”。
        val keyAreaNode = inKb
            .filter { (_, r, _) ->
                r.width() >= kw * 0.85f &&
                    r.height() >= kh * 0.35f &&
                    r.top >= kt + (kh * 0.04f).toInt() &&
                    r.bottom <= keyAreaBottom + 4 &&
                    r.bottom >= keyAreaBottom - (kh * 0.04f).toInt()
            }
            .maxByOrNull { it.r.top }
        val cx = (kr - kw * 0.088f).toInt()
        val cy1: Int
        val keyDesc: String
        if (keyAreaNode != null) {
            val ar = keyAreaNode.r
            // 主键区一般是 4~5 行：底边往上 1/8 高度正好落在最下一行的中心
            cy1 = (ar.bottom - ar.height() * 0.125f).toInt()
            keyDesc = "键盘右下角(主键区${ar.top}~${ar.bottom} y$cy1)"
        } else {
            cy1 = (keyAreaBottom - kh * 0.095f).toInt()
            keyDesc = "键盘右下角(结构定位${if (toolbarTop != null) "" else "·无工具栏"} y$cy1)"
        }
        if (isDebuggable()) {
            Store.vlog(
                svc,
                "键盘定位：win=$wb kt=$kt kb=$kb kh=$kh kw=$kw toolbarTop=$toolbarTop " +
                    "keyArea=${keyAreaNode?.r} cx=$cx cy1=$cy1 toolbarNodes=${toolbarNodes.size}"
            )
        }
        out.add(ImeTarget(cx, cy1, keyDesc))
        // v1.87：不再给“下一行”备选——那一行已经落在键盘底部工具栏（剪贴板/切换输入法）上，
        // 点错后去点它只会误触工具栏按钮。点错时由调用方还原输入框、重新定位后在同一点重试。
        return out
    }

    /** 兼容旧调用（语音提交搜索）：取可信度最高的一个键位。 */
    private fun findImeActionKey(imeNodes: List<AccessibilityNodeInfo>): ImeTarget? =
        findImeActionKeyCandidates(imeNodes).firstOrNull()


    /**
     * A. 直接在输入框执行「回车 / IME 搜索动作」。
     * SET_TEXT 不会自动给焦点，MIUI 上没焦点时 ACTION_IME_ENTER 直接返回 false，
     * 所以先 FOCUS + CLICK 让键盘弹出并拿到焦点，再提交，并用界面指纹确认真的生效。
     */
    private fun submitByEnter(
        input: AccessibilityNodeInfo,
        inputRect: Rect,
        code: String,
        inputId: String,
        targetPackage: String,
        attempt: Int
    ): Boolean {
        val before = resultSignature(inputRect, targetPackage)
        val focusOk = runCatching {
            input.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        }.getOrDefault(false)
        val clickOk = runCatching {
            input.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }.getOrDefault(false)
        Thread.sleep(220)
        val entered = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                input.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            }.getOrDefault(false)
        } else {
            false
        }
        LogBus.log("第${attempt}次回车提交：focus=$focusOk click=$clickOk IME_ENTER=$entered")
        if (!entered) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                LogBus.log("系统版本过低，回车动作不可用")
            }
            return false
        }
        // 注意：这台机器上回车只收起键盘，列表不会刷新。
        // 所以必须看"结果区"是否变化，而不是看整个界面 —— 收键盘也会改变整屏节点，
        // v3.1 就是这样把失败误判成成功的。
        return confirmSearch(inputRect, before, code, inputId, targetPackage, "输入框回车")
    }

    /** 一次搜索尝试里用到的候选节点描述。 */
    private data class SearchCandidate(
        val node: AccessibilityNodeInfo,
        val name: String,
        val source: String,
        val priority: Int
    )

    /** C/D：App 内的搜索文字节点，以及输入框旁的图标按钮。 */
    private fun buildSearchCandidates(
        fresh: List<AccessibilityNodeInfo>,
        imeNodes: List<AccessibilityNodeInfo>,
        input: AccessibilityNodeInfo,
        label: String,
        targetPackage: String,
        extras: MutableList<AccessibilityNodeInfo>
    ): List<SearchCandidate> {
        val out = mutableListOf<SearchCandidate>()
        val inputRect = Rect()
        input.getBoundsInScreen(inputRect)

        // 键盘动作键已由 findImeActionKey 单独处理（需要几何约束排除底部工具行），
        // 这里不再重复产出，避免点两次键盘造成误触。

        // ---- C. 目标 App 内「搜索」文字节点（不可点则找可点击父容器）----
        val appNodes = fresh.filter {
            inTarget(it, targetPackage) && it.isVisibleToUser && !isEditableOrInput(it, input)
        }
        for (node in appNodes) {
            val labels = searchLabelsOf(node)
            if (labels.isEmpty() || isDangerousLabel(labels)) continue
            val exact = labels.any { it == label }
            val loose = labels.any { it.contains(label) && it != label }
            if (!exact && !loose) continue
            val prio = if (exact) 2 else 4
            if (node.isClickable) {
                out += SearchCandidate(node, labels.first(), "App节点", prio)
            } else {
                val ancestor = findClickableAncestor(node, extras)
                if (ancestor != null) {
                    out += SearchCandidate(ancestor, labels.first(), "App父容器", prio + 1)
                } else {
                    LogBus.log("“${labels.first()}”节点不可点击且没有可点击父容器")
                }
            }
        }

        // ---- D. 输入框右侧的图标按钮：已彻底移除 ----
        // v3.2.1 真机事故：圆通输入框右侧是"+"（更多操作 ivMoreOp），
        // 之前把它当成"搜索图标"点了进去，用户看到的就是"点到加号"。
        // 这类无文字图标的按钮语义不可判断，宁可搜索失败后播报，也绝不盲点。

        return out.distinctBy { it.node.hashCode() }.sortedBy { it.priority }
    }

    /**
     * v3.3 主提交方式：在屏幕中部做一次下拉，让列表带着输入框里的四位数字重新拉取。
     *
     * 判定「刷新生效」用两个独立证据，任一成立即算成功：
     *  1) 输入框以下的列表文本签名发生变化（换了一批卡片）；
     *  2) 列表里「取件码：****」恰好只剩 1 处，且数字等于输入框的码
     *     —— 这一条覆盖「同一个码连搜两次，签名不变」的情况。
     * 同时全程盯住输入框：如果下拉把输入内容弄丢或被改，立刻回填，绝不让错码去搜。
     */
    /**
     * 一次遍历拿齐四样东西：输入框内容、输入框位置、列表签名、列表里所有「取件码：****」。
     *
     * 为什么要合并（v3.4 实测）：无障碍读节点是跨进程调用，这个界面有 500+ 节点，
     * 一次遍历 1~2 秒。老实现"取输入框 → 取签名 → 取列表码"各走一遍，
     * 光判定就要 3~5 秒，用户感受就是"说完话半天才开始动"。
     *
     * @return 0=手势都没发出去；1=列表确实变了；2=手势已发出但列表文本无变化
     */
    private data class ScreenState(
        val inputText: String?,
        val inputRect: Rect,
        val signature: String,
        val codes: List<String>,
        val refreshing: Boolean = false,
        /** 列表明确显示“暂无数据/没有找到”——这也是一次有效搜索结果，不该再刷。 */
        val empty: Boolean = false
    )

    private fun screenState(
        inputId: String,
        targetPackage: String,
        inputHint: AccessibilityNodeInfo? = null
    ): ScreenState {
        val (screenW, screenH) = realScreenSize()
        val combined = Regex("""取件码\s*[:：]?\s*(\d{3,4})""")
        val bareCode = Regex("""^\d{3,4}$""")
        data class Item(val text: String, val rect: Rect)

        val nodes = mutableListOf<AccessibilityNodeInfo>()
        val roots = allRoots()
        val items = mutableListOf<Item>()
        var inputText: String? = null
        var inputRect: Rect? = null
        var refreshing = false
        val wanted = inputId.removePrefix("id/").takeIf { it.isNotBlank() }
        try {
            // v3.5：只遍历"列表容器"子树。整棵树 500+ 节点、每节点若干次跨进程调用，
            // 一次全遍历要 1.2 秒，用户感觉就是"说完话要愣两秒"。
            // RecyclerView 只持有屏幕上可见的几张卡（约 60 个节点），快了 4~6 倍。
            val listRoot = fastListContainer(roots, targetPackage) ?: findListContainer(roots, screenH)
            if (listRoot != null) collect(listRoot, nodes) else roots.forEach { collect(it, nodes) }
            for (n in nodes) {
                // v1.86：先读文本，没有文字的空容器直接跳过，省掉 isEditable/isVisible/package/bounds
                // 这几次跨进程调用（卡片里六成节点是没有文字的容器）。
                val t = textOf(n)
                if (t.isEmpty()) continue
                if (n.isEditable) continue
                if (!n.isVisibleToUser) continue
                // 记录"还在刷新"这一事实，但刷新文案本身不算结果：
                // 算进签名会把"正在刷新"当成"结果变了"，导致读到上一批旧卡片
                if (ACTIVE_REFRESH_TEXTS.any { t.contains(it) }) refreshing = true
                if (TRANSIENT_TEXTS.any { t.contains(it) }) continue
                val pkg = n.packageName?.toString()
                if (targetPackage.isNotBlank() && pkg != null && pkg != targetPackage) continue
                items.add(Item(t, Rect().also { n.getBoundsInScreen(it) }))
            }
        } finally {
            nodes.forEach { runCatching { it.recycle() } }
        }

        // 输入框通常在列表上方，不在列表子树里，单独定位一次。
        // v1.86：优先复用调用方给的输入框节点（refresh 一次跨进程调用即可），失效才 BFS 重找。
        val inputNode = inputHint?.takeIf { runCatching { it.refresh() }.getOrDefault(false) }
            ?: bfsFind(roots, 240) { it.isEditable && visibleOnScreen(it) }
        val rect = run {
            val r = Rect()
            if (inputNode != null) {
                inputNode.getBoundsInScreen(r)
                if (r.width() > 0 && r.height() > 0) {
                    inputText = inputNode.text?.toString()
                    return@run r
                }
            }
            Rect(0, 0, screenW, (screenH * 0.20f).toInt())
        }
        val found = LinkedHashMap<String, String>()      // "行/码" -> 码
        val sb = StringBuilder()
        val codeItems = mutableListOf<Pair<String, Int>>()
        for (item in items) {
            val cy = item.rect.centerY()
            if (cy <= rect.bottom + 8) continue
            sb.append(item.text).append('\u0001')
            // 屏幕外的卡片（bounds 右边界为负/超出屏幕）不参与取件码统计
            if (item.rect.height() > 0 && item.rect.top >= 0 && item.rect.bottom <= screenH) {
                combined.find(item.text)?.let { m ->
                    found.putIfAbsent("${cy / 40}:${m.groupValues[1]}", m.groupValues[1])
                }
                codeItems.add(item.text to cy)
            }
        }
        // 同行配对：标签节点（只含“取件码”、不含数字）+ 同一行（±30px）的独立 4 位数字。
        // 圆通卡片上「取件码」和「1543」就是两个相邻 TextView，正则匹配不到同一个节点里。
        for (lbl in codeItems.filter { it.first.contains("取件码") && it.first.none { c -> c.isDigit() } }) {
            for (d in codeItems) {
                if (d.second in (lbl.second - 30)..(lbl.second + 30) && bareCode.matches(d.first)) {
                    found.putIfAbsent("${lbl.second / 40}:${d.first}", d.first)
                }
            }
        }
        val all = sb.toString()
        val tracking = Regex("""YT\d{8,}""", RegexOption.IGNORE_CASE)
            .findAll(all).map { it.value.uppercase() }.toSortedSet()
        val empty = all.contains("暂无数据") || all.contains("没有找到")
        return ScreenState(
            inputText,
            rect,
            "T=$tracking|C=${found.values.toSortedSet()}|E=$empty",
            found.values.toList(),
            refreshing,
            empty
        )
    }

    private fun resultSignature(@Suppress("UNUSED_PARAMETER") inputRect: Rect, targetPackage: String): String =
        screenState("", targetPackage).signature

    /**
     * 主提交方式：在屏幕中部**只下拉一次**，让列表带着输入框里的四位数字重新拉取。
     *
     * v3.4.3：以前失败会“加大幅度再拉一次”、控制器读不到码还会再补刷一次，
     * 无结果时一共下拉 3 次。现在改成一次下拉 + 轮询等刷新真正结束：
     * 判定「刷新完成」的四个独立证据，任一成立即算成功：
     *  1) 不再显示“正在刷新”（force 刷新指示已收起）；
     *  2) 列表签名发生变化（换了一批卡片）；
     *  3) 列表里「取件码：****」恰好只剩 1 处，且数字等于输入框的码；
     *  4) 列表明确显示“暂无数据”——**无结果本身就是有效结果**，不必再刷。
     */
    private fun submitByPull(
        code: String,
        inputId: String,
        targetPackage: String,
        inputHint: AccessibilityNodeInfo?,
        mark: (String) -> Unit
    ): Int {
        // 注意：这里**不能**按返回键收键盘。
        // 真机实测：按一次 BACK 之后，圆通的搜索框会被清空，紧接着的下拉就变成
        // "无关键字刷新"，列表反而从 1 张卡扩成全量列表 —— 用户看到的就是"搜出来的东西不对"。
        // 键盘交给下拉手势自己收（实测下滑即收起）。

        // v1.86：先只确认输入框还是这四位（复用一个节点节点，1~2 次跨进程调用）。
        // 旧版这里要整棵列表树扫一遍拿 inputRect/before 签名，实测光这一步就 1.3 秒。
        if (inputHint != null && runCatching { inputHint.refresh() }.getOrDefault(false)) {
            val curText = runCatching { inputHint.text?.toString() }.getOrNull()
            if (curText != null && curText != code) {
                LogBus.log("下拉前输入框是“$curText”，先回填 $code")
                refillInput(inputId, targetPackage, code)
                Thread.sleep(150)
            }
        }
        val rectFromNode = inputHint?.let { n ->
            if (runCatching { n.refresh() }.getOrDefault(false)) {
                Rect().also { r -> runCatching { n.getBoundsInScreen(r) } }
                    .takeIf { it.width() > 0 && it.height() > 0 }
            } else null
        }
        mark("下拉前确认")

        // ---- 快速路径：行者列表是 SmartRefreshLayout，标题控件 srl_classics_title 的文案
        //      直接反映“正在刷新 / 刷新完成”，轮询它只要 1~2 次跨进程调用（几毫秒），
        //      不用再反复整树遍历。其它页面没有这个控件时退回下面的通用路径。 ----
        if (rectFromNode != null && refreshTitleText(targetPackage) != null) {
            // v1.86：先把列表滚回顶部。用户可能把列表滑到了很下面——这时下拉手势只会把列表往回滚、
            // 不会触发刷新，靠固定几次下拉根本追不回来。这里直接对 RecyclerView 连续发无障碍
            // “向后翻页”动作，一步一页直到滚不动（到顶）；列表本来就在顶部时 1 次调用就返回，几乎零开销。
            val topT0 = SystemClock.uptimeMillis()
            val topSteps = scrollListToTop(targetPackage)
            if (topSteps > 0) {
                LogBus.log("列表已滚回顶部（${topSteps} 步，${SystemClock.uptimeMillis() - topT0}ms）")
                if (isDebuggable()) Store.vlog(svc, "列表回顶：${topSteps} 步 ${SystemClock.uptimeMillis() - topT0}ms")
                // 等回顶动画停稳：动画没停就下拉，手势会被列表“吃掉”（实测 120ms 不够，首次下拉不触发刷新）
                Thread.sleep(260)
            }
            // 兜底：滚回顶部后第 1 次下拉通常就会进入“正在刷新”；没进入就加大幅度再拉，最多 3 次。
            val maxPulls = 3
            for (attempt in 0 until maxPulls) {
                // 刚滚过顶部的那次用大幅度（小幅度实测会被回顶惯性吃掉，不触发刷新）
                if (!pullToRefresh(rectFromNode, strong = attempt > 0 || topSteps > 0)) {
                    LogBus.log("下拉刷新：手势未能提交")
                    mark("手势失败")
                    return 0
                }
                mark(if (attempt == 0) "手势发出" else "回顶重拉$attempt")
                val start = SystemClock.uptimeMillis()
                var sawRefreshing = false
                var lastTitle = ""
                var tick = 0
                var nullTicks = 0
                var needMorePulls = false
                while (SystemClock.uptimeMillis() - start < 6500L && tick < 500) {
                    tick++
                    val el = SystemClock.uptimeMillis() - start
                    val title = refreshTitleText(targetPackage)
                    if (title == null) {
                        // 手势刚发出时标题节点偶尔读不到（界面在重排），连续两次都读不到才算指示器消失
                        nullTicks++
                        if (nullTicks >= 2 && el >= 150) {
                            LogBus.log("下拉后刷新指示器消失（${el}ms），按刷新结束处理")
                            mark("刷新落定")
                            return 1
                        }
                        Thread.sleep(30)
                        continue
                    }
                    nullTicks = 0
                    if (title != lastTitle) {
                        lastTitle = title
                        if (isDebuggable()) Store.vlog(svc, "下拉刷新探测：${el}ms 标题=“$title”")
                    }
                    // 只有真正在转圈（正在刷新/加载中）才算观察到刷新；“释放立即刷新”只是手势拖到了阈值
                    when {
                        QUICK_REFRESHING_TEXTS.any { title.contains(it) } -> {
                            if (!sawRefreshing) {
                                LogBus.log("下拉后列表正在刷新（${el}ms 观察到：$title）")
                            }
                            sawRefreshing = true
                        }
                        sawRefreshing -> {
                            // 刷新态已经结束：SmartRefresh 会切成“刷新完成/上次更新/下拉可以刷新”
                            LogBus.log("下拉刷新完成（${el}ms）｜指示器：$title")
                            mark("刷新落定")
                            return 1
                        }
                        QUICK_DONE_TEXTS.any { title.contains(it) } -> {
                            // 刷新极快、没轮到采样“正在刷新”，但指示器已显示“刷新完成/上次更新”
                            LogBus.log("下拉刷新完成（${el}ms）｜指示器：$title（未捕捉到刷新中）")
                            mark("刷新落定")
                            return 1
                        }
                        el >= 850 -> {
                            // 没进入刷新态：列表大概还没回到顶部，再拉一次（加大幅度）
                            if (isDebuggable()) Store.vlog(svc, "下拉刷新探测：${el}ms 未见刷新标题=“$title” 继续下拉")
                            if (attempt < maxPulls - 1) {
                                LogBus.log("下拉后 ${el}ms 未进入刷新（标题=“$title”），列表可能还没回到顶部，继续下拉")
                                needMorePulls = true
                                break
                            }
                            LogBus.log("下拉 ${attempt + 1} 次仍未见刷新中（标题=“$title”），交给 OCR 复核")
                            mark("未观察到刷新")
                            return 2
                        }
                    }
                    Thread.sleep(30)
                }
                if (needMorePulls) continue
                LogBus.log("下拉后 6.5 秒内刷新未结束，交给 OCR 复核")
                mark("刷新超时")
                return 2
            }
            mark("未观察到刷新")
            return 2
        }

        // ---- 通用路径（其它 App / 没有 SmartRefresh 标题控件）：整树状态轮询 ----
        var st = screenState(inputId, targetPackage, inputHint)
        if (st.inputText != null && st.inputText != code) {
            LogBus.log("下拉前输入框是“${st.inputText}”，先回填 $code")
            refillInput(inputId, targetPackage, code)
            Thread.sleep(250)
            st = screenState(inputId, targetPackage, inputHint)
        }
        mark("下拉前状态")
        val before = st.signature
        if (!pullToRefresh(st.inputRect, strong = false)) {
            LogBus.log("下拉刷新：手势未能提交")
            mark("手势失败")
            return 0
        }
        mark("手势发出")

        val start = SystemClock.uptimeMillis()
        val deadline = start + 6000L
        var tick = 0
        var refreshLogged = false
        var sawRefreshing = false
        var stableSame = 0
        Thread.sleep(100)
        while (SystemClock.uptimeMillis() < deadline && tick < 70) {
            val s = screenState(inputId, targetPackage, inputHint)
            tick++
            val elapsed = SystemClock.uptimeMillis() - start
            if (s.inputText != null && s.inputText != code) {
                LogBus.log("下拉后输入框变为“${s.inputText}”，回填 $code")
                refillInput(inputId, targetPackage, code)
            }
            if (s.refreshing) {
                sawRefreshing = true
                stableSame = 0
                if (!refreshLogged) {
                    LogBus.log("下拉后列表仍在刷新，等待结果落定（${elapsed}ms 观察到）")
                    refreshLogged = true
                }
                Thread.sleep(80)
                continue
            }
            // 还没观察到“正在刷新”：下拉手势本身约 320ms，期间键盘收起会让可见卡片变多、
            // 列表回顶会先停在旧画面（甚至是清空搜索后的“暂无数据”空态），这些都不是刷新结果。
            // 必须等满 1.8 秒仍没看到刷新态，才接受当前画面并按“刷新极快/未触发”交给 OCR 复核。
            if (!sawRefreshing && elapsed < 1800) {
                Thread.sleep(80)
                continue
            }
            if (!sawRefreshing) {
                LogBus.log("下拉后 ${elapsed}ms 未观察到刷新中，按已完成交给 OCR 复核")
                mark("刷新落定")
                return 1
            }
            // 刷新已结束：下面任一条成立都直接交付给 OCR，不再下拉第二次
            if (s.empty) {
                LogBus.log("下拉刷新完成（${elapsed}ms）｜列表显示暂无数据，判定无结果")
                mark("刷新落定")
                return 1
            }
            if (s.codes.size == 1 && s.codes[0] == code) {
                LogBus.log("下拉刷新完成（${elapsed}ms）｜列表只剩取件码 $code 一张卡")
                mark("刷新落定")
                return 1
            }
            if (s.signature != before) {
                LogBus.log("下拉刷新完成（${elapsed}ms）｜结果集 ${s.signature}")
                mark("刷新落定")
                return 1
            }
            // 结果与下拉前完全一致：已见“正在刷新”结束并连续两次采样稳定 → 同结果刷新完成
            stableSame++
            if (stableSame >= 2) {
                LogBus.log("下拉刷新完成（${elapsed}ms）｜结果与刷新前一致")
                mark("刷新落定")
                return 1
            }
            Thread.sleep(80)
        }
        // 超时仍未观察到刷新结束：手势已发出，交给 OCR 复核，不再补刷
        LogBus.log("下拉后 6 秒内未观察到刷新结束，交给 OCR 复核")
        mark("刷新超时")
        return 2
    }

    /**
     * 把列表滚回顶部：对 RecyclerView 节点（common_recycler）连续执行无障碍“向后翻页”动作，
     * 直到滚不动（已在顶部）或达到步数上限。
     * @return 实际滚动步数；-1 表示没找到可滚动的列表容器（页面不支持该动作，调用方照常下拉即可）
     */
    private fun scrollListToTop(targetPackage: String, maxSteps: Int = 20): Int {
        if (targetPackage.isBlank()) return -1
        val id = "$targetPackage:id/common_recycler"
        var steps = 0
        for (i in 0 until maxSteps) {
            val node = findVisibleById(targetPackage, id) ?: return if (steps > 0) steps else -1
            val ok = runCatching {
                node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            }.getOrDefault(false)
            if (!ok) return steps
            steps++
            Thread.sleep(150)
        }
        return steps
    }

    /**
     * 按资源 id 找当前可见页上的节点（行者 ViewPager 三页同名控件，只取屏幕上那一页的）。
     * @param accept 额外条件；默认接受可见节点
     */
    private fun findVisibleById(
        targetPackage: String,
        fullId: String,
        accept: (AccessibilityNodeInfo) -> Boolean = { true }
    ): AccessibilityNodeInfo? {
        if (targetPackage.isBlank()) return null
        for (r in allRoots()) {
            val pkg = runCatching { r.packageName?.toString() }.getOrNull()
            if (pkg != targetPackage) continue
            val hits = runCatching { r.findAccessibilityNodeInfosByViewId(fullId) }.getOrNull() ?: continue
            for (n in hits) {
                if (visibleOnScreen(n) && runCatching { accept(n) }.getOrDefault(false)) return n
            }
        }
        return null
    }

    /**
     * 读取下拉刷新指示器标题（SmartRefreshLayout 的 srl_classics_title）。
     * 返回 null 表示当前界面没有这个控件（非 SmartRefresh 页面）。
     */
    private fun refreshTitleText(targetPackage: String): String? {
        if (targetPackage.isBlank()) return null
        val id = "$targetPackage:id/srl_classics_title"
        val (sw, sh) = realScreenSize()
        var fallback: String? = null
        for (r in allRoots()) {
            val pkg = runCatching { r.packageName?.toString() }.getOrNull()
            if (pkg != targetPackage) continue
            val hits = runCatching { r.findAccessibilityNodeInfosByViewId(id) }.getOrNull() ?: continue
            for (hit in hits) {
                val text = runCatching { hit.text?.toString() }.getOrNull().orEmpty()
                val rc = Rect().also { runCatching { hit.getBoundsInScreen(it) } }
                // 行者三个标签页各有同名标题（页首 + 页脚）：页首标题平时是收起的（isVisibleToUser=false），
                // 没法用可见性判断，只能看 bounds —— 隐藏页横向出屏（右边界≤0 或左边界≥屏宽），
                // 页脚标题在屏幕下沿之外。只认当前可见页的页首标题。
                val headerOnScreen = rc.left >= 0 && rc.left < sw && rc.right > 0 &&
                    rc.top >= 0 && rc.top < sh - 80
                if (headerOnScreen) return text
                if (fallback == null) fallback = text
            }
        }
        return fallback
    }

    /** 键盘窗口的上沿（屏幕绝对坐标）；键盘没弹出或拿不到可信位置时返回 null。 */
    private fun keyboardTop(): Int? {
        val w = imeWindow() ?: return null
        val r = Rect().also { runCatching { w.getBoundsInScreen(it) } }
        val (_, screenH) = realScreenSize()
        // 只有落在屏幕下半部、且有正常高度时才可信（曾取到 top=91 的异常值）
        return if (r.height() > 200 && r.top > screenH / 2) r.top else null
    }

    /** 在列表区域做一次下拉刷新手势（起点在屏幕中部偏上，整条手势都在键盘上沿之上）。 */
    private fun pullToRefresh(inputRect: Rect, strong: Boolean = false): Boolean {
        val (screenW, screenH) = realScreenSize()
        val x = screenW / 2
        // 键盘弹着也没关系：手势只在键盘上方的列表区里走，键盘会被下滑自动收起。
        val kbdTop = keyboardTop()
        val areaBottom = (kbdTop ?: screenH) - 100
        // v3.5：起点必须落在列表正文里。
        // 原来取 0.30H，正好压在「待打印/待支付/今日」筛选条附近，
        // 用户实测下滑会把"待支付"点开 —— 筛选条会改变结果集，绝不能碰。
        // 现在抬到 0.34H 且至少在输入框下方 300px，同时避开顶部 22% 的标签/筛选区。
        val areaTop = maxOf(inputRect.bottom + 300, (screenH * 0.34f).toInt())
        val want = (screenH * if (strong) 0.50f else 0.35f).toInt()
        var startY = maxOf(areaTop, (screenH * 0.22f).toInt())
        var endY = minOf(startY + want, areaBottom)
        if (endY - startY < 300) {
            // 键盘占掉太多空间：起点下移到列表下部，凑够下拉距离
            startY = maxOf(startY, areaBottom - 560)
            endY = areaBottom
        }
        if (endY - startY < 240) {
            LogBus.log("下拉刷新可用高度不足（$startY→$endY，键盘上沿 $kbdTop），跳过")
            return false
        }
        val ok = runCatching {
            val path = Path().apply {
                moveTo(x.toFloat(), startY.toFloat())
                lineTo(x.toFloat(), endY.toFloat())
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 320L)
            val desc = GestureDescription.Builder().addStroke(stroke).build()
            svc.dispatchGesture(desc, null, null)
        }.getOrDefault(false)
        LogBus.log("下拉刷新手势：($x,$startY)→($x,$endY) 提交=${if (ok) "成功" else "失败"}")
        if (isDebuggable()) Store.vlog(svc, "下拉刷新手势：($x,$startY)→($x,$endY) 强拉=$strong 提交=${if (ok) "成功" else "失败"}")
        return ok
    }

    /** 在屏幕坐标处点一下（键盘按键常常不标记 clickable，只能按坐标点）。 */
    private fun tapAt(x: Int, y: Int): Boolean {
        val ok = runCatching {
            val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 80L)
            val desc = GestureDescription.Builder().addStroke(stroke).build()
            svc.dispatchGesture(desc, null, null)
        }.getOrDefault(false)
        if (!ok) LogBus.log("手势点击($x,$y)提交失败：无障碍手势能力不可用")
        return ok
    }

    private fun imeWindow(): AccessibilityWindowInfo? = runCatching {
        svc.windows.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
    }.getOrNull()

    /** 优先从输入法窗口的根节点取；MIUI 不暴露窗口时退回屏幕下半部的非目标包节点。 */
    private fun collectImeNodes(out: MutableList<AccessibilityNodeInfo>) {
        val root = imeWindow()?.root
        if (root != null) {
            collect(root, out)
            return
        }
        val minTop = (svc.resources.displayMetrics.heightPixels * 0.55f).toInt()
        val roots = allRoots()
        val all = mutableListOf<AccessibilityNodeInfo>()
        try {
            roots.forEach { collect(it, all) }
            for (node in all) {
                val pkg = node.packageName?.toString() ?: continue
                if (pkg == "com.express.helper" || pkg == "android") continue
                val r = Rect()
                node.getBoundsInScreen(r)
                if (r.top >= minTop && !node.isEditable) out.add(node) else runCatching { node.recycle() }
            }
        } finally {
            all.clear()
        }
    }

    private fun resolvePackage(nodes: List<AccessibilityNodeInfo>, configured: String): String {
        if (configured.isNotBlank() && nodes.any { it.packageName?.toString() == configured }) {
            return configured
        }
        val counts = nodes.mapNotNull { it.packageName?.toString() }
            .filter {
                it != "com.express.helper" && it != "android" &&
                    !it.contains("inputmethod") && !it.contains("sogou")
            }
            .groupingBy { it }.eachCount()
        return counts.maxByOrNull { it.value }?.key ?: configured
    }

    /** 同时读 text / contentDescription / hint，避免不同输入法只填其中一项。 */
    private fun searchLabelsOf(node: AccessibilityNodeInfo): List<String> {
        val labels = mutableListOf<String>()
        node.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { labels.add(it) }
        node.contentDescription?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { labels.add(it) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                node.hintText?.toString()?.trim()?.takeIf { it.isNotEmpty() }?.let { labels.add(it) }
            }
        }
        return labels.distinct()
    }

    /** 数字键、删除/清除/重输等一律不点，避免历史上的误触。 */
    private fun isDangerousLabel(labels: List<String>): Boolean {
        if (labels.isEmpty()) return false
        val joined = labels.joinToString(" ").lowercase()
        val dangerous = listOf(
            "删除", "清除", "清空", "取消", "关闭", "退格", "重输",
            "backspace", "delete", "×", "✕", "✖"
        )
        if (dangerous.any { joined.contains(it) }) return true
        return labels.all { it.length == 1 && it[0].isDigit() }
    }

    private fun isEditableOrInput(node: AccessibilityNodeInfo, input: AccessibilityNodeInfo): Boolean {
        if (node.isEditable || node == input) return true
        val id = node.viewIdResourceName
        if (id != null && id == input.viewIdResourceName) return true
        return node.className?.toString()?.contains("EditText", true) == true
    }

    private fun findClickableAncestor(
        node: AccessibilityNodeInfo,
        extras: MutableList<AccessibilityNodeInfo>
    ): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = runCatching { node.parent }.getOrNull()
        var depth = 0
        while (cur != null && depth < 4) {
            val c = cur
            extras.add(c)
            if (c.isClickable && c.isEnabled && !c.isEditable) return c
            cur = runCatching { c.parent }.getOrNull()
            depth++
        }
        return null
    }

    /** 找不到候选时把现场节点打进日志，方便下次一眼定位机型差异。 */
    private fun logNoCandidate(
        fresh: List<AccessibilityNodeInfo>,
        imeNodes: List<AccessibilityNodeInfo>,
        input: AccessibilityNodeInfo,
        label: String,
        pkg: String
    ) {
        val ir = Rect()
        input.getBoundsInScreen(ir)
        LogBus.log("未找到任何「$label」候选｜目标包名=$pkg｜输入框 bounds=$ir id=${input.viewIdResourceName}")
        val summary = fresh.filter { it.isVisibleToUser && (it.isClickable || textOf(it).isNotEmpty()) }
            .take(40)
            .joinToString("\n") { n ->
                val r = Rect()
                n.getBoundsInScreen(r)
                "  pkg=${n.packageName} text='${n.text}' cd='${n.contentDescription}' " +
                    "clickable=${n.isClickable} bounds=$r"
            }
        LogBus.log("当前可见节点（最多40）：\n$summary")
        LogBus.log("键盘节点数=${imeNodes.size}，键盘窗口=${if (imeWindow() != null) "存在" else "不存在"}")
    }

    /** 复核输入框内容；界面跳转后找不到输入框时返回 null（视为搜索已触发）。 */
    private fun readInputText(inputId: String, targetPackage: String): String? {
        val fresh = mutableListOf<AccessibilityNodeInfo>()
        val roots = allRoots()
        try {
            roots.forEach { collect(it, fresh) }
            val target = findInput(fresh, roots, inputId, targetPackage) ?: return null
            return target.text?.toString()
        } finally {
            fresh.forEach { runCatching { it.recycle() } }
        }
    }

    /** 误点后回填取件码，保证后续候选仍能搜到正确数字。 */
    private fun refillInput(inputId: String, targetPackage: String, code: String): Boolean {
        val fresh = mutableListOf<AccessibilityNodeInfo>()
        val roots = allRoots()
        try {
            roots.forEach { collect(it, fresh) }
            val target = findInput(fresh, roots, inputId, targetPackage) ?: return false
            return setText(target, code)
        } finally {
            fresh.forEach { runCatching { it.recycle() } }
        }
    }

    /**
     * 点击“打印”。label 精确匹配的节点优先。
     * v1.86：先用系统 findAccessibilityNodeInfosByText 直接按文字取节点（实测 45ms，
     * 原来整树 BFS 未命中要 2 秒多）；只有它一个都没查到时才退回 BFS 兜底（例如文字只写在 contentDescription）。
     */
    fun clickButton(label: String, targetPackage: String): Boolean {
        try {
            val hits = findNodesByText(label)
            val button = hits.firstOrNull { node ->
                node.isClickable && inTarget(node, targetPackage) && visibleOnScreen(node) && textOf(node) == label
            } ?: hits.firstOrNull { node ->
                node.isClickable && inTarget(node, targetPackage) && visibleOnScreen(node) && textOf(node).contains(label)
            } ?: bfsFind(allRoots(), 900) { node ->
                node.isClickable && inTarget(node, targetPackage) && visibleOnScreen(node) && textOf(node).contains(label)
            } ?: run {
                LogBus.log("没有找到可点击的“${label}”按钮")
                return false
            }
            val ok = button.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            LogBus.log(if (ok) "已点击“${label}”" else "“${label}”点击失败")
            return ok
        } catch (e: Exception) {
            LogBus.log("点击按钮异常：${e.message}")
            return false
        }
    }

    /** 按文字直接向系统查节点（一次跨进程调用，比整树遍历快 20 倍以上）。 */
    private fun findNodesByText(text: String): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        for (r in allRoots()) {
            runCatching { r.findAccessibilityNodeInfosByText(text) }.getOrNull()?.let { out.addAll(it) }
        }
        return out
    }

    /**
     * OCR 未读出取件码时的兜底：从界面节点里取“取件码：****”。
     * v3.4 同样改走 [pickupCodesBelow]（支持标签/数字分节点），只有唯一一处时才返回，
     * 多张卡时返回 null 交给重复判定处理，避免拿错卡上的码去比对。
     */
    fun readPickupCode(inputId: String, targetPackage: String): String? =
        screenState(inputId, targetPackage).codes.singleOrNull()

    /** OCR 未读出按钮文字时的兜底：先看有没有“原单重打”，其次才是“打印”。 */
    fun readButtonText(targetPackage: String, reprintText: String, printText: String): String? {
        val roots = allRoots()
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        try {
            roots.forEach { collect(it, nodes) }
            val visible = nodes.filter { it.isClickable && inTarget(it, targetPackage) && visibleOnScreen(it) }
            if (visible.any { textOf(it).contains(reprintText) }) return reprintText
            if (visible.any { textOf(it) == printText }) return printText
            return null
        } finally {
            nodes.forEach { runCatching { it.recycle() } }
        }
    }

    /**
     * v3.4：从无障碍节点交叉统计“取件码：****”的出现次数（只统计输入框以下、屏幕上可见的）。
     *
     * v2.8 的实现是“全树文本正则计数”，真机发现两个致命问题：
     * ① 圆通的标签与数字分属两个 TextView，全树正则一处也匹配不到（C 恒为空）；
     * ② RecyclerView 里屏幕外的卡片也在节点树上，会把看不见的卡片算成重复订单。
     * 现在统一走 [pickupCodesBelow]：可见性 + 边界过滤 + 同行标签配对。
     * 只做统计，绝不点击任何东西。
     */
    fun countPickupCodeLabels(inputId: String, targetPackage: String): Int {
        val count = screenState(inputId, targetPackage).codes.size
        if (count >= 2) LogBus.log("界面节点交叉验证：可见取件码标签 $count 处")
        return count
    }

    /**
     * 判断目标界面上是否出现了指定按钮文字，用于“原单重打优先”的安全判定。
     * v1.86：走 findAccessibilityNodeInfosByText 直接查（实测 45ms，原整树 BFS 要 0.8~1.1 秒）。
     * 行者界面的按钮文字都在 TextView 的 text 上；即便极端情况下某按钮只写了 contentDescription，
     * OCR 判读（isReprint）仍然是第一道防线，不会漏判“原单重打”。
     */
    fun hasButtonText(text: String, targetPackage: String, exact: Boolean): Boolean {
        if (text.isBlank()) return false
        return try {
            findNodesByText(text).any { node ->
                node.isClickable && inTarget(node, targetPackage) && visibleOnScreen(node) &&
                    run {
                        val value = textOf(node)
                        if (exact) value == text else value.contains(text)
                    }
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun inTarget(node: AccessibilityNodeInfo, targetPackage: String): Boolean {
        if (targetPackage.isBlank()) {
            return node.packageName?.toString() != "com.express.helper"
        }
        return node.packageName?.toString() == targetPackage
    }

    /**
     * 节点是否在当前屏幕可见页面上。
     * 行者「待取件 / 已取件 / 已取件跟踪」是 ViewPager，三页的控件 id 相同（edit_input、
     * common_recycler、srl_classics_title、卡片里的“原单重打/打印”……），隐藏页的节点也在无障碍树里，
     * 但横向出屏且 isVisibleToUser=false。按 id/文字取节点时必须过这一层，否则会操作/读到隐藏页，
     * 表现为“在已取件页填码没反应 / 误判原单重打 / 读到别的页的取件码”。
     */
    private fun visibleOnScreen(node: AccessibilityNodeInfo): Boolean {
        val (sw, sh) = realScreenSize()
        return runCatching {
            if (!node.isVisibleToUser) return@runCatching false
            val r = Rect(); node.getBoundsInScreen(r)
            r.left >= 0 && r.left < sw && r.right > 0 && r.top >= 0 && r.top < sh && r.bottom > 0
        }.getOrDefault(false)
    }

    private fun allRoots(): List<AccessibilityNodeInfo> {
        val result = mutableListOf<AccessibilityNodeInfo>()
        svc.rootInActiveWindow?.let { result.add(it) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            svc.windows.forEach { window: AccessibilityWindowInfo ->
                window.root?.let { result.add(it) }
            }
        }
        return result.distinctBy { it.hashCode() }
    }

    /** 广度优先找第一个满足条件的节点，最多访问 [maxVisit] 个，避免整树遍历。 */
    private fun bfsFind(
        roots: List<AccessibilityNodeInfo>,
        maxVisit: Int,
        pred: (AccessibilityNodeInfo) -> Boolean
    ): AccessibilityNodeInfo? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        roots.forEach { queue.addLast(it) }
        var visited = 0
        while (queue.isNotEmpty() && visited < maxVisit) {
            val n = queue.removeFirst()
            visited++
            if (runCatching { pred(n) }.getOrDefault(false)) return n
            for (i in 0 until n.childCount) {
                runCatching { n.getChild(i) }.getOrNull()?.let { queue.addLast(it) }
            }
        }
        return null
    }

    /** 快速拿列表容器：行者列表是 common_recycler（按 ID 直接取，1 次跨进程调用）；取不到返回 null 走 BFS。 */
    private fun fastListContainer(roots: List<AccessibilityNodeInfo>, targetPackage: String): AccessibilityNodeInfo? {
        if (targetPackage.isBlank()) return null
        val id = "$targetPackage:id/common_recycler"
        val (sw, _) = realScreenSize()
        for (r in roots) {
            if (runCatching { r.packageName?.toString() }.getOrNull() != targetPackage) continue
            val hits = runCatching { r.findAccessibilityNodeInfosByViewId(id) }.getOrNull() ?: continue
            // ViewPager 三页各有一个 common_recycler：只取当前可见页、横向占满屏宽的那一个
            val hit = hits.firstOrNull { n ->
                runCatching {
                    if (!n.isVisibleToUser) return@runCatching false
                    val rc = Rect(); n.getBoundsInScreen(rc)
                    rc.height() > 200 && rc.left >= 0 && rc.right <= sw + 80 && rc.width() >= sw * 0.5
                }.getOrDefault(false)
            } ?: continue
            return hit
        }
        return null
    }

    /**
     * 找到承载订单卡片的列表容器（RecyclerView/ListView）。
     *
     * 判据：位于屏幕中部以下、高度至少占屏幕 1/4；同一界面可能有多个 RecyclerView
     * （顶部筛选条就是），取面积最大的那个 —— 卡片列表一定最高。
     */
    private fun findListContainer(roots: List<AccessibilityNodeInfo>, screenH: Int): AccessibilityNodeInfo? {
        var best: AccessibilityNodeInfo? = null
        var bestHeight = 0
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        roots.forEach { queue.addLast(it) }
        var visited = 0
        while (queue.isNotEmpty() && visited < 260) {
            val n = queue.removeFirst()
            visited++
            val cn = runCatching { n.className?.toString() }.getOrNull().orEmpty()
            if (cn.contains("RecyclerView") || cn.contains("ListView")) {
                val r = Rect()
                runCatching { n.getBoundsInScreen(r) }
                val h = r.height()
                if (h > bestHeight && h > screenH / 4) {
                    best = n
                    bestHeight = h
                }
            }
            for (i in 0 until n.childCount) {
                runCatching { n.getChild(i) }.getOrNull()?.let { queue.addLast(it) }
            }
        }
        return best
    }

    private fun collect(root: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>) {
        out.add(root)
        for (i in 0 until root.childCount) {
            root.getChild(i)?.let { child ->
                collect(child, out)
            }
        }
    }

    /** 把当前界面节点写到日志，方便用户找到输入框 resource-id */
    fun dumpUi() {
        val roots = allRoots()
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        try {
            roots.forEach { collect(it, nodes) }
            val builder = StringBuilder("=== 当前界面节点（最多120个）===\n")
            builder.append("键盘窗口=${if (imeWindow() != null) "存在" else "不存在"}\n")
            nodes.take(120).forEach { node ->
                val r = Rect()
                node.getBoundsInScreen(r)
                val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    runCatching { node.hintText?.toString().orEmpty() }.getOrDefault("")
                } else ""
                builder.append("pkg=${node.packageName} ")
                    .append("id=${node.viewIdResourceName} ")
                    .append("cls=${node.className} ")
                    .append("text='${node.text}' cd='${node.contentDescription}' hint='$hint' ")
                    .append("clickable=${node.isClickable} editable=${node.isEditable} ")
                    .append("bounds=$r\n")
            }
            LogBus.log(builder.toString())
        } finally {
            nodes.forEach { runCatching { it.recycle() } }
        }
    }

    private fun findInput(
        nodes: MutableList<AccessibilityNodeInfo>,
        roots: List<AccessibilityNodeInfo>,
        inputId: String,
        targetPackage: String
    ): AccessibilityNodeInfo? {
        if (inputId.isNotBlank()) {
            for (root in roots) {
                val pkg = root.packageName?.toString().orEmpty()
                val fullId = if (inputId.contains("/")) {
                    inputId
                } else {
                    "$pkg:id/${inputId.removePrefix("id/")}"
                }
                val found = runCatching { root.findAccessibilityNodeInfosByViewId(fullId) }
                    .getOrNull()
                    ?.firstOrNull { it.isEditable }
                if (found != null) {
                    nodes.add(found)
                    return found
                }
            }
        }
        return nodes
            .filter { it.isEditable && it.isEnabled }
            .sortedWith(
                compareByDescending<AccessibilityNodeInfo> { it.isFocused }
                    .thenBy { if (it.packageName?.toString() == targetPackage) 0 else 1 }
            )
            .firstOrNull()
    }

    private fun setText(node: AccessibilityNodeInfo, value: String): Boolean = try {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_TEXT.id, args)
    } catch (e: Exception) {
        LogBus.log("写入输入框失败：${e.message}")
        false
    }

    private fun textOf(node: AccessibilityNodeInfo): String =
        (node.text?.toString() ?: node.contentDescription?.toString() ?: "").trim()
}
