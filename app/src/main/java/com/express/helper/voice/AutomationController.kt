package com.express.helper.voice

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 把「语音 → 输入 → 下拉刷新搜索 → 截图 OCR → 判定 → 播报/点击」串成一条流水线。
 *
 * v3.3 判定顺序（严格按业务要求，任何一步命中即结束，绝不多点一下）：
 *  1. 列表里“取件码：****”出现 2 处及以上 → 播报「取件码重复，请确认」，不点任何按钮；
 *  2. 只有 1 处，且四位数与语音/输入框一致 → 继续；
 *     读不到直接播报「没有识别到取件码」，数字不一致播报「取件码不一致」
 *     （v3.4.3：下拉只做一次并等到刷新结束，不再补刷）；
 *  3. 出现“原单重打” → 播报「原单重打」，不点打印；
 *  4. 否则点「打印」，并播报「1234，打印」。
 */
class AutomationController(context: Context) {

    private val app = context.applicationContext
    private val settings = SettingsStore(app)
    private val ocr = OcrEngine()
    private val feedback = Feedback(app) { settings.speechRate }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var busy = false

    /** 一轮判读结果。ocrResult 为 null 表示走的是"无截图读屏"降级路径。 */
    private data class Reading(
        val ocrResult: OcrResult?,
        /** “取件码：****”标签出现次数（OCR 与界面节点取较大值） */
        val labelCount: Int,
        /** 列表里那张卡片的四位数（优先取唯一标签的数字） */
        val cardCode: String?
    )

    fun handleCode(spokenCode: String) {
        if (busy) {
            LogBus.log("上一笔还在处理中，忽略 $spokenCode")
            return
        }
        busy = true
        scope.launch {
            try {
                runFlow(spokenCode)
            } catch (e: Exception) {
                LogBus.log("处理异常：${e.message}")
                feedback.speak("处理失败")
            } finally {
                busy = false
            }
        }
    }

    private suspend fun runFlow(spokenCode: String) {
        val t0 = android.os.SystemClock.uptimeMillis()
        var fillMs = 0L
        var readMs = 0L
        var clickMs = 0L
        fun logTiming(result: String) {
            val line = "语音耗时[$result]：填码搜索 ${fillMs}ms 等待 ${settings.searchDelayMs}ms" +
                " 判读 ${readMs}ms 点击 ${clickMs}ms 合计 ${android.os.SystemClock.uptimeMillis() - t0}ms"
            LogBus.log(line)
            runCatching { com.express.helper.Store.log(app, line) }
        }
        val service = PickAccessService.instance
        if (service == null) {
            LogBus.log("无障碍服务未开启，无法自动操作")
            feedback.speak("请先开启无障碍服务")
            return
        }

        // ① 填码 + 下拉刷新搜索（下拉是主路径，失败才退回键盘/按钮）
        var t = android.os.SystemClock.uptimeMillis()
        if (!service.fillAndSearch(
                spokenCode, settings.inputId, settings.searchText, settings.targetPackage
            )) {
            fillMs = android.os.SystemClock.uptimeMillis() - t
            logTiming("填码失败")
            feedback.speak("自动输入失败")
            return
        }
        fillMs = android.os.SystemClock.uptimeMillis() - t

        // ② 读屏判读一次。
        //    v3.4.3：下拉阶段已经等到“正在刷新”消失、结果落定，captureReading 内部
        //    还会在刷新态重截，所以读不到码就是真的没搜到，不必再补刷第二次。
        delay(settings.searchDelayMs)
        t = android.os.SystemClock.uptimeMillis()
        val r = captureReading(service) ?: run {
            readMs = android.os.SystemClock.uptimeMillis() - t
            logTiming("截图失败")
            feedback.speak("屏幕截图失败")
            return
        }
        readMs = android.os.SystemClock.uptimeMillis() - t

        // ③ 最高优先级安全判定：2 处及以上“取件码：****”= 搜出多张订单卡。
        //    只播报提醒，不做任何点击，播完自动恢复后台语音识别，由用户手动确认。
        if (r.labelCount >= 2) {
            logTiming("取件码重复")
            LogBus.log("检测到 ${r.labelCount} 处“取件码：****”，判定取件码重复，跳过所有点击")
            feedback.speak("取件码重复，请确认")
            return
        }

        val cardCode = r.cardCode
        if (cardCode == null) {
            logTiming("未读到取件码")
            LogBus.log("列表里没有读到“取件码：****”标签")
            feedback.speak("没有识别到取件码")
            return
        }
        LogBus.log("屏幕取件码 $cardCode / 语音取件码 $spokenCode")
        if (cardCode != spokenCode) {
            logTiming("取件码不一致")
            LogBus.log("取件码不一致：屏幕 $cardCode，语音 $spokenCode，不点击")
            feedback.speak("取件码不一致")
            return
        }

        // ④ 安全判定：只要界面出现“原单重打”，无论 OCR 结果如何都绝不点击“打印”。
        t = android.os.SystemClock.uptimeMillis()
        val reprintVisible = r.ocrResult?.isReprint == true ||
            service.hasButtonText(settings.reprintText, settings.targetPackage, exact = false)
        readMs += android.os.SystemClock.uptimeMillis() - t
        if (reprintVisible) {
            logTiming("原单重打")
            LogBus.log("识别为“${settings.reprintText}”，跳过点击")
            feedback.speakThenBeep(settings.reprintText)
            return
        }

        // ⑤ 正常出票：先点“打印”，紧接着播报「1234，打印」。
        //    点击在前、播报在后 —— 打印动作不用等语音播完，手感更快；
        //    播报本身会短暂关闭语音识别门闩，不会把自己念的数字听成取件码。
        t = android.os.SystemClock.uptimeMillis()
        val printed = service.clickButton(settings.printText, settings.targetPackage)
        clickMs = android.os.SystemClock.uptimeMillis() - t
        if (printed) {
            logTiming("已打印")
            feedback.speak("$cardCode，${settings.printText}")
        } else {
            logTiming("未找到打印按钮")
            LogBus.log("没有找到可点击的“${settings.printText}”按钮")
            feedback.speak("没有识别到打印按钮文字")
        }
    }

    /** 截一张图并判读：标签几处、卡片上的四位数是多少。 */
    private fun captureReading(service: PickAccessService): Reading? {
        var result: OcrResult? = null
        // 截图时若列表还在"正在刷新…"，看到的可能是上一批卡片（实测 100+ 单的
        // 列表要转 2~3 秒，曾把 3 张旧卡误判成"取件码重复"）。这里最多等约 1.6 秒。
        // v1.86：重试间隔 400ms → 120ms，刷新一结束就能马上读到结果。
        for (tryIdx in 0 until 12) {
            val screen = ScreenCapture.capture(app)
            if (screen == null) {
                // v3.7.1：锁屏后系统会收回 MediaProjection 截图授权（onStop），
                // 截图不可用但无障碍读屏仍然好使。旧版在这里直接判失败播报"屏幕截图失败"，
                // 表现就是"锁屏再打开识别失效"——其实识别没坏，只是截图这条路断了。
                // 现在降级到纯节点判读，用户不必手动重新开启监听。
                LogBus.log("截图不可用（多为锁屏后授权被收回），改用无障碍读屏判读")
                return readByNodes(service)
            }
            result = try {
                ocr.analyze(screen)
            } catch (e: Exception) {
                LogBus.log("识别屏幕文字失败：${e.message}")
                null
            }
            val text = result?.rawText.orEmpty()
            val loading = text.contains("正在刷新") || text.contains("加载中") ||
                text.contains("释放立即刷新") || text.contains("拼命加载")
            if (!loading) break
            if (tryIdx == 0) LogBus.log("截图时列表仍在刷新，等待结果落定后再判读")
            Thread.sleep(120)
        }
        LogBus.log("屏幕文字：${result?.rawText?.replace("\n", " ") ?: "（无）"}")

        val ocrCodes = result?.codeLabels?.map { it.first } ?: emptyList()
        // 节点交叉验证只在 OCR 一条标签都没读到时才做：
        // 读一次节点树要 0.4~1s，放在必经路径上会明显拖慢响应。
        val nodeCount = if (ocrCodes.isEmpty()) {
            runCatching {
                service.countPickupCodeLabels(settings.inputId, settings.targetPackage)
            }.getOrDefault(0)
        } else 0
        val labelCount = maxOf(ocrCodes.size, nodeCount)
        // 只有一处标签时，那个数字就是这张卡的取件码；多处时上面的重复判定会先拦下
        val cardCode = ocrCodes.singleOrNull()
            ?: result?.code
            ?: service.readPickupCode(settings.inputId, settings.targetPackage)
        LogBus.log(
            "本轮判读：标签 $labelCount 处（OCR ${ocrCodes.size} / 节点 $nodeCount）｜" +
                "卡片取件码 ${cardCode ?: "无"}"
        )
        return Reading(result, labelCount, cardCode)
    }

    /** 无截图降级判读：完全用无障碍节点数标签、读码，不依赖 MediaProjection。 */
    private fun readByNodes(service: PickAccessService): Reading {
        val labelCount = runCatching {
            service.countPickupCodeLabels(settings.inputId, settings.targetPackage)
        }.getOrDefault(0)
        val cardCode = runCatching {
            service.readPickupCode(settings.inputId, settings.targetPackage)
        }.getOrNull()
        LogBus.log("无截图读屏：取件码标签 $labelCount 处｜卡片码 ${cardCode ?: "无"}")
        return Reading(null, labelCount, cardCode)
    }

    fun close() {
        scope.cancel()
        ocr.close()
        feedback.close()
    }
}
