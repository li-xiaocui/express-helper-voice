package com.express.helper.voice

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast

/**
 * v2.01：取件助手「设置 → 语音打印」页。
 * 把原语音打印页里的设置内容（识别引擎、模型下载、目标 App 配置、语速等）
 * 搬到这里，和取件清单设置用顶部两栏分开；首页「语音打印」按钮只作为开关。
 */
class VoiceSettingsPanel(private val activity: Activity, private val container: LinearLayout) {

    private val settings = SettingsStore(activity)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val theme: Theme get() = ThemeManager.byId(settings.themeId)
    private val density: Float get() = activity.resources.displayMetrics.density

    private lateinit var btnOffline: Button
    private lateinit var btnSystem: Button
    private lateinit var tvEngineDesc: TextView
    private lateinit var modelList: LinearLayout
    private lateinit var etTargetPackage: EditText
    private lateinit var etInputId: EditText
    private lateinit var etSearchText: EditText
    private lateinit var etPrintText: EditText
    private lateinit var etReprintText: EditText
    private lateinit var etDelay: EditText
    private lateinit var etSpeechRate: EditText

    private val downloadViews = mutableMapOf<String, Triple<ProgressBar, TextView, Button>>()

    private val downloadListener = object : ModelDownloader.Listener {
        override fun onDownloadProgress(modelId: String, percent: Int, message: String) {
            LogBus.log("模型下载：$message")
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                updateDownloadViews(modelId, percent, message)
            }
        }

        override fun onDownloadDone(modelId: String, ok: Boolean, message: String) {
            LogBus.log("模型下载：$message")
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                if (ok) {
                    renderModels()
                } else {
                    val m = ModelCatalog.byId(modelId)
                    resetDownloadViews(modelId, "重新下载（${m.sizeText}）")
                }
            }
        }
    }

    init {
        ModelDownloader.listener = downloadListener
        build()
    }

    private fun dp(v: Int): Int = (v * density).toInt()

    private fun lp(w: Int, h: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(w, h)

    private fun card(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = ThemeManager.rounded(theme.surface, 16, theme.border)
        setPadding(dp(16), dp(16), dp(16), dp(16))
        layoutParams = lp(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(14) }
    }

    private fun sectionTitle(text: String): TextView = TextView(activity).apply {
        this.text = text
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(theme.primary)
    }

    private fun build() {
        container.removeAllViews()

        // ---------- 1. 语音识别引擎 ----------
        val engineCard = card()
        engineCard.addView(sectionTitle("语音识别引擎"))
        val engineRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = lp(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        btnOffline = Button(activity).apply {
            text = "离线模型（推荐）"
            isAllCaps = false
            textSize = 13f
            layoutParams = lp(0, dp(42)).apply { weight = 1f }
            setOnClickListener { selectEngine(ENGINE_OFFLINE) }
        }
        btnSystem = Button(activity).apply {
            text = "系统引擎（小爱）"
            isAllCaps = false
            textSize = 13f
            layoutParams = lp(0, dp(42)).apply { weight = 1f; leftMargin = dp(8) }
            setOnClickListener { selectEngine(ENGINE_SYSTEM) }
        }
        engineRow.addView(btnOffline)
        engineRow.addView(btnSystem)
        engineCard.addView(engineRow)
        tvEngineDesc = TextView(activity).apply {
            textSize = 12f
            setLineSpacing(dp(2).toFloat(), 1f)
            layoutParams = lp(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        engineCard.addView(tvEngineDesc)
        container.addView(engineCard)

        // ---------- 2. 识别模型 ----------
        val modelCard = card()
        modelCard.addView(sectionTitle("识别模型（体积 / 数字识别率）"))
        modelCard.addView(TextView(activity).apply {
            text = "首次使用需下载所选模型（约 48~350 MB），下载一次长期可用；升级 App 不会重新下载。切换模型后请重新开启语音监听。"
            textSize = 11f
            setTextColor(theme.textSecondary)
            setPadding(0, dp(6), 0, dp(2))
        })
        modelList = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        modelCard.addView(modelList)
        container.addView(modelCard)

        // ---------- 3. 目标 App 配置 ----------
        val cfgCard = card()
        cfgCard.addView(sectionTitle("目标 App 配置（留空则自动查找）"))
        etTargetPackage = makeEditText(InputType.TYPE_CLASS_TEXT)
        etInputId = makeEditText(InputType.TYPE_CLASS_TEXT)
        etSearchText = makeEditText(InputType.TYPE_CLASS_TEXT)
        etPrintText = makeEditText(InputType.TYPE_CLASS_TEXT)
        etReprintText = makeEditText(InputType.TYPE_CLASS_TEXT)
        etDelay = makeEditText(InputType.TYPE_CLASS_NUMBER)
        etSpeechRate = makeEditText(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        cfgCard.addView(fieldRow("目标App包名", etTargetPackage, "只在这个App里操作"))
        cfgCard.addView(fieldRow("搜索框ID", etInputId, "留空自动找"))
        cfgCard.addView(fieldRow("搜索按钮文字", etSearchText, "默认：搜索"))
        cfgCard.addView(fieldRow("打印按钮文字", etPrintText, "默认：打印"))
        cfgCard.addView(fieldRow("原单重打文字", etReprintText, "默认：原单重打"))
        cfgCard.addView(fieldRow("截图等待(ms)", etDelay, "默认 250"))
        cfgCard.addView(fieldRow("播报语速倍数", etSpeechRate, "默认 1.5"))

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = lp(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        val btnSave = Button(activity).apply {
            text = "保存配置"
            isAllCaps = false
            textSize = 14f
            setTextColor(theme.onPrimary)
            background = ThemeManager.rounded(theme.primary, 12)
            layoutParams = lp(0, dp(42)).apply { weight = 1f }
            setOnClickListener { saveFields() }
        }
        val btnDump = Button(activity).apply {
            text = "查看界面节点"
            isAllCaps = false
            textSize = 14f
            setTextColor(theme.primary)
            background = ThemeManager.rounded(theme.surfaceAlt, 12, theme.border)
            layoutParams = lp(0, dp(42)).apply { weight = 1f; leftMargin = dp(8) }
            setOnClickListener {
                val service = PickAccessService.instance
                if (service == null) {
                    Toast.makeText(activity, "请先开启无障碍权限", Toast.LENGTH_SHORT).show()
                } else {
                    service.dumpUi()
                    Toast.makeText(activity, "节点信息已写入日志", Toast.LENGTH_SHORT).show()
                }
            }
        }
        btnRow.addView(btnSave)
        btnRow.addView(btnDump)
        cfgCard.addView(btnRow)
        container.addView(cfgCard)
    }

    private fun makeEditText(inputTypeValue: Int): EditText = EditText(activity).apply {
        inputType = inputTypeValue
        isSingleLine = true
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(theme.textPrimary)
        setHintTextColor(theme.textSecondary)
        background = ThemeManager.rounded(theme.surfaceAlt, 12, theme.border)
        setPadding(dp(10), 0, dp(10), 0)
        layoutParams = lp(0, dp(40)).apply { weight = 1f }
    }

    private fun fieldRow(label: String, et: EditText, hint: String): LinearLayout {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = lp(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        row.addView(TextView(activity).apply {
            text = label
            textSize = 13f
            setTextColor(theme.textSecondary)
            layoutParams = lp(dp(104), LinearLayout.LayoutParams.WRAP_CONTENT)
        })
        et.hint = hint
        row.addView(et)
        return row
    }

    /** 设置页显示语音打印栏时调用：读取当前值并重绘模型列表。 */
    fun onShown() {
        ModelDownloader.listener = downloadListener
        loadFields()
        applyEngineUI()
        renderModels()
    }

    /** 返回设置页时刷新（模型可能下载完成）。 */
    fun refresh() {
        if (container.visibility != View.VISIBLE) return
        applyEngineUI()
        renderModels()
    }

    /** 页面销毁时解除下载监听。 */
    fun release() {
        if (ModelDownloader.listener === downloadListener) ModelDownloader.listener = null
    }

    private fun loadFields() {
        etTargetPackage.setText(settings.targetPackage)
        etInputId.setText(settings.inputId)
        etSearchText.setText(settings.searchText)
        etPrintText.setText(settings.printText)
        etReprintText.setText(settings.reprintText)
        etDelay.setText(settings.searchDelayMs.toString())
        etSpeechRate.setText(settings.speechRate.toString())
    }

    private fun saveFields() {
        settings.targetPackage = etTargetPackage.text.toString()
        settings.inputId = etInputId.text.toString()
        settings.searchText = etSearchText.text.toString()
        settings.printText = etPrintText.text.toString()
        settings.reprintText = etReprintText.text.toString()
        settings.searchDelayMs = etDelay.text.toString().toLongOrNull() ?: 250L
        settings.speechRate = (etSpeechRate.text.toString().toFloatOrNull() ?: 1.5f).coerceIn(0.5f, 2.0f)
        Toast.makeText(activity, "配置已保存", Toast.LENGTH_SHORT).show()
    }

    private fun selectEngine(engine: String) {
        settings.asrEngine = engine
        applyEngineUI()
        if (VoiceQuickToggle.isRunning(activity)) {
            Toast.makeText(activity, "引擎已切换，请停止后重新开启语音监听", Toast.LENGTH_LONG).show()
        }
    }

    private fun applyEngineUI() {
        val offline = settings.asrEngine != ENGINE_SYSTEM
        for ((btn, on) in listOf(btnOffline to offline, btnSystem to !offline)) {
            btn.background = ThemeManager.rounded(
                if (on) theme.primary else theme.surface,
                12,
                if (on) null else theme.border
            )
            btn.setTextColor(if (on) theme.onPrimary else theme.textSecondary)
        }
        tvEngineDesc.text = if (offline) {
            "离线模型（当前）：识别在本机完成，不弹系统授权框、不联网、抗噪更好；首次需下载模型，下载一次长期可用。"
        } else {
            "系统引擎（小米=小爱同学）：无需下载模型，但首次会弹系统语音服务授权框（须点同意才识别），且可能依赖网络、抗噪较差。"
        }
        tvEngineDesc.setTextColor(theme.textSecondary)
    }

    private fun renderModels() {
        val container = modelList
        container.removeAllViews()
        downloadViews.clear()
        val currentId = settings.asrModelId
        val t = theme
        for (model in ModelCatalog.ALL) {
            val installed = model.installedDir(activity) != null
            val selected = model.id == currentId

            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = ThemeManager.rounded(
                    t.surfaceAlt, 14,
                    if (selected) t.primary else t.border,
                    if (selected) 2 else 1
                )
                layoutParams = lp(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            }
            card.addView(TextView(activity).apply {
                text = "${model.name}    ${model.sizeText}"
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(t.textPrimary)
            })
            card.addView(TextView(activity).apply {
                text = model.accuracyText
                textSize = 12f
                setTextColor(if (model.accuracyText.contains("100%")) t.success else t.warning)
                setPadding(0, dp(3), 0, 0)
            })
            card.addView(TextView(activity).apply {
                text = model.description
                textSize = 11f
                setTextColor(t.textSecondary)
                setPadding(0, dp(3), 0, 0)
            })
            val status = if (selected && installed) "✓ 当前使用中"
            else if (installed) "已下载"
            else "未下载（需先下载后才能使用）"
            card.addView(TextView(activity).apply {
                text = status
                textSize = 11f
                setTextColor(if (selected && installed) t.success else t.textSecondary)
                setPadding(0, dp(5), 0, 0)
            })

            if (installed) {
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = lp(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(8) }
                }
                val use = Button(activity).apply {
                    text = if (selected) "使用中" else "使用此模型"
                    isAllCaps = false
                    textSize = 12f
                    isEnabled = !selected
                    background = ThemeManager.rounded(
                        if (selected) t.surface else t.primary, 12,
                        if (selected) t.border else null
                    )
                    setTextColor(if (selected) t.textSecondary else t.onPrimary)
                    layoutParams = lp(0, dp(38)).apply { weight = 1f }
                    setOnClickListener {
                        settings.asrModelId = model.id
                        Toast.makeText(activity, "已切换：${model.name}，请重新开启语音监听", Toast.LENGTH_LONG).show()
                        renderModels()
                    }
                }
                val del = Button(activity).apply {
                    text = "删除已下载"
                    isAllCaps = false
                    textSize = 12f
                    background = ThemeManager.rounded(t.surface, 12, t.border)
                    setTextColor(t.warning)
                    layoutParams = lp(0, dp(38)).apply { weight = 1f; leftMargin = dp(8) }
                    setOnClickListener {
                        val ok = model.deleteDownloaded(activity)
                        if (ok) {
                            if (settings.asrModelId == model.id) {
                                settings.asrModelId = ModelCatalog.PARAFORMER.id
                            }
                            Toast.makeText(activity, "已删除 ${model.name}", Toast.LENGTH_SHORT).show()
                            renderModels()
                        } else {
                            Toast.makeText(activity, "删除失败或文件不存在", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                row.addView(use)
                row.addView(del)
                card.addView(row)
            } else {
                val dl = Button(activity).apply {
                    text = "下载模型（${model.sizeText}）"
                    isAllCaps = false
                    textSize = 12f
                    background = ThemeManager.rounded(t.surface, 12, t.border)
                    setTextColor(t.primary)
                    layoutParams = lp(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        dp(38)
                    ).apply { topMargin = dp(8) }
                    setOnClickListener { downloadModel(model) }
                }
                card.addView(dl)

                val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100
                    progress = 0
                    progressTintList = ColorStateList.valueOf(t.primary)
                    progressBackgroundTintList = ColorStateList.valueOf(t.surfaceAlt)
                }
                val percentText = TextView(activity).apply {
                    text = "准备下载"
                    textSize = 11f
                    setTextColor(t.textSecondary)
                    setPadding(0, dp(3), 0, 0)
                }
                val progressRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    visibility = View.GONE
                    layoutParams = lp(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(6) }
                    addView(bar, lp(LinearLayout.LayoutParams.MATCH_PARENT, dp(6)))
                    addView(percentText)
                }
                card.addView(progressRow)
                downloadViews[model.id] = Triple(bar, percentText, dl)
                ModelDownloader.currentProgress(model.id)?.let { (pct, msg) ->
                    progressRow.visibility = View.VISIBLE
                    if (pct >= 0) bar.progress = pct.coerceIn(0, 100)
                    percentText.text = msg
                    dl.isEnabled = false
                    dl.text = if (pct >= 0) "下载中… $pct%" else "下载中…"
                }
            }
            container.addView(card)
        }
    }

    private fun updateDownloadViews(modelId: String, percent: Int, message: String) {
        val (bar, label, dl) = downloadViews[modelId] ?: return
        (bar.parent as? View)?.visibility = View.VISIBLE
        if (percent >= 0) bar.progress = percent.coerceIn(0, 100)
        label.text = message
        dl.isEnabled = false
        dl.text = if (percent >= 0) "下载中… $percent%" else "下载中…"
    }

    private fun resetDownloadViews(modelId: String, buttonText: String) {
        val (bar, label, dl) = downloadViews[modelId] ?: return
        bar.progress = 0
        label.text = "下载失败，请重试"
        dl.isEnabled = true
        dl.text = buttonText
    }

    private fun downloadModel(model: AsrModel) {
        if (ModelDownloader.isBusy()) {
            ModelDownloader.currentProgress(model.id)?.let { (pct, msg) ->
                updateDownloadViews(model.id, pct, msg)
            }
            Toast.makeText(activity, "已有模型正在下载，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        updateDownloadViews(model.id, 0, "准备下载")
        Toast.makeText(activity, "开始下载 ${model.name}（${model.sizeText}）", Toast.LENGTH_SHORT).show()
        if (!ModelDownloader.download(activity, model)) {
            Toast.makeText(activity, "已有模型正在下载，请稍候", Toast.LENGTH_SHORT).show()
        }
    }
}
