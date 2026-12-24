package com.express.helper.voice

import com.express.helper.R
import com.express.helper.Privacy

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.net.Uri
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.graphics.ColorUtils

class MainActivity : Activity() {

    private lateinit var statusText: TextView
    private lateinit var logText: TextView
    private lateinit var targetPackageInput: EditText
    private lateinit var inputIdInput: EditText
    private lateinit var searchTextInput: EditText
    private lateinit var printTextInput: EditText
    private lateinit var reprintTextInput: EditText
    private lateinit var delayInput: EditText
    private lateinit var speechRateInput: EditText
    private lateinit var testCodeInput: EditText

    private val settings by lazy { SettingsStore(this) }
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** v1.94：Android 11+ 用无障碍直截图，不再需要 MediaProjection 录屏授权；旧系统才走录屏授权。 */
    private val needsProjection: Boolean
        get() = Build.VERSION.SDK_INT < Build.VERSION_CODES.R

    /** v2.9：正在下载的模型 -> (进度条, 百分比文字, 下载按钮)，用于实时刷新 */
    private val downloadViews = mutableMapOf<String, Triple<ProgressBar, TextView, Button>>()

    /**
     * v1.72：模型下载进度回调。下载线程跑在 ModelDownloader 单例里，状态也存那儿；
     * 这里只在当前 Activity 存活时把进度画到“当前”视图上，界面重建后也能恢复显示。
     */
    private val downloadListener = object : ModelDownloader.Listener {
        override fun onDownloadProgress(modelId: String, percent: Int, message: String) {
            LogBus.log("模型下载：$message")
            runOnUiThread { updateDownloadViews(modelId, percent, message) }
        }

        override fun onDownloadDone(modelId: String, ok: Boolean, message: String) {
            LogBus.log("模型下载：$message")
            runOnUiThread {
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                if (ok) {
                    renderModels()
                } else {
                    val m = ModelCatalog.byId(modelId)
                    resetDownloadViews(modelId, "重新下载（${m.sizeText}）")
                }
            }
        }
    }

    private val logListener: (String) -> Unit = { line ->
        runOnUiThread {
            logText.append("$line\n")
            if (line.contains("系统已停止屏幕捕捉授权")) updateStatus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // v1.81：未同意隐私政策不允许进入语音打印页（列表首页会先弹同意框）
        if (!Privacy.isAgreed(this)) {
            finish()
            return
        }
        setContentView(R.layout.voice_activity_main)

        statusText = findViewById(R.id.tvStatus)
        logText = findViewById(R.id.tvLog)
        targetPackageInput = findViewById(R.id.etTargetPackage)
        inputIdInput = findViewById(R.id.etInputId)
        searchTextInput = findViewById(R.id.etSearchText)
        printTextInput = findViewById(R.id.etPrintText)
        reprintTextInput = findViewById(R.id.etReprintText)
        delayInput = findViewById(R.id.etDelay)
        speechRateInput = findViewById(R.id.etSpeechRate)
        testCodeInput = findViewById(R.id.etTestCode)

        // 版本号从 build.gradle 自动读取，每次更新只需改 build.gradle 的 versionName
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Exception) {
            "未知版本"
        }
        findViewById<TextView>(R.id.tvTitle).text = "语音打印  v$version"
        LogBus.log("应用启动，版本 v$version")

        // v1.72：先挂上模型下载监听，再渲染界面——这样界面重建时能从单例恢复进度、
        // 也不会漏掉下载完成回调。
        ModelDownloader.listener = downloadListener
        loadSettings()
        applyTheme()
        switchTab(0)
        renderModels()
        logText.text = LogBus.snapshot()
        LogBus.register(logListener)

        // 底部 Tab 切换
        findViewById<View>(R.id.tabMonitor).setOnClickListener { switchTab(0) }
        findViewById<View>(R.id.tabModels).setOnClickListener { switchTab(1) }
        findViewById<View>(R.id.tabSettings).setOnClickListener { switchTab(2) }
        findViewById<View>(R.id.tabLog).setOnClickListener { switchTab(3) }

        // v1.95：界面主题只保留在取件助手「设置」里，语音打印页不再提供主题切换
        // v1.70：语音引擎选择，点击即保存并重绘说明/选中态
        findViewById<Button>(R.id.btnEngineOffline).setOnClickListener { selectEngine(ENGINE_OFFLINE) }
        findViewById<Button>(R.id.btnEngineSystem).setOnClickListener { selectEngine(ENGINE_SYSTEM) }

        // 返回取件助手首页：用 CLEAR_TOP 保证无论从哪进来都能回到首页，
        // 且复用栈中已有的首页实例，不产生重复页面。
        findViewById<Button>(R.id.btnBackToHelper).setOnClickListener {
            val back = Intent(this, com.express.helper.MainActivity::class.java)
            back.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            startActivity(back)
            finish()
        }
        findViewById<Button>(R.id.btnToggle).setOnClickListener { toggleService() }
        // v1.94：长按直接停止监听（录屏授权被系统收回、按钮变成“重新授权录屏”时也能停止）
        findViewById<Button>(R.id.btnToggle).setOnLongClickListener {
            if (isServiceRunning()) {
                stopService(Intent(this, ListenService::class.java))
                Toast.makeText(this, "已停止监听", Toast.LENGTH_SHORT).show()
                updateStatus()
                mainHandler.postDelayed({ if (!isFinishing && !isDestroyed) updateStatus() }, 450)
                true
            } else false
        }

        // v1.76：首页信息卡片交互——有问题的项点一下直接去处理
        findViewById<View>(R.id.btnGoSettings).setOnClickListener { switchTab(2) }
        findViewById<View>(R.id.chipAccess).setOnClickListener {
            if (isAccessibilityEnabled()) Toast.makeText(this, "无障碍权限已开启", Toast.LENGTH_SHORT).show()
            else startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<View>(R.id.chipProjection).setOnClickListener {
            when {
                !needsProjection -> Toast.makeText(
                    this, "Android 11+ 使用系统无障碍直接截图，无需录屏授权", Toast.LENGTH_SHORT
                ).show()
                isServiceRunning() && !ProjectionStore.authorized -> requestProjectionPermission()
                ProjectionStore.authorized -> Toast.makeText(this, "录屏授权正常", Toast.LENGTH_SHORT).show()
                else -> Toast.makeText(this, "开启语音监听时系统会自动弹出录屏授权", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<View>(R.id.chipMic).setOnClickListener {
            if (hasRuntimePermissions()) {
                Toast.makeText(this, "麦克风权限已开启", Toast.LENGTH_SHORT).show()
            } else {
                val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    permissions.add(Manifest.permission.POST_NOTIFICATIONS)
                }
                requestPermissions(permissions.toTypedArray(), REQ_PERMISSIONS)
            }
        }
        findViewById<View>(R.id.chipOverlay).setOnClickListener {
            if (Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "悬浮球权限已开启", Toast.LENGTH_SHORT).show()
            } else {
                startActivity(Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                ))
            }
        }
        findViewById<Button>(R.id.btnAccessibility).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        findViewById<Button>(R.id.btnCalibrate).setOnClickListener {
            startActivity(Intent(this, CalibrationActivity::class.java))
        }
        findViewById<Button>(R.id.btnDump).setOnClickListener {
            val service = PickAccessService.instance
            if (service == null) {
                Toast.makeText(this, "请先开启无障碍权限", Toast.LENGTH_SHORT).show()
            } else {
                service.dumpUi()
                Toast.makeText(this, "节点信息已写入日志", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<Button>(R.id.btnSave).setOnClickListener { saveSettings() }
        findViewById<Button>(R.id.btnTest).setOnClickListener { testOnce() }
        findViewById<Button>(R.id.btnDiag).setOnClickListener { showDiagnostics() }

        // v3.8：每个版本首次启动弹出「使用说明与注意事项」
        showWelcomeDialogIfNeeded()
    }

    /**
     * 使用说明弹窗：每个版本首次启动弹一次；勾选“永久关闭”后不再弹。
     * 内容按当前主题配色，红色提示固定用红字以引起注意。
     */
    private fun showWelcomeDialogIfNeeded() {
        if (settings.welcomeDisabled) return
        val versionCode = try {
            packageManager.getPackageInfo(packageName, 0).versionCode
        } catch (_: Exception) {
            return
        }
        if (settings.welcomeShownVersion == versionCode) return

        val theme = currentTheme
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ThemeManager.rounded(theme.surface, 20, theme.border)
            setPadding(22, 18, 22, 14)
        }

        root.addView(TextView(this).apply {
            text = "使用说明与注意事项"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(theme.textPrimary)
        })

        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun addLine(text: String, size: Float, color: Int, bold: Boolean = false, top: Int = 8) {
            body.addView(TextView(this).apply {
                this.text = text
                textSize = size
                setTextColor(color)
                setLineSpacing(2f, 1.1f)
                typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setPadding(0, top, 0, 0)
            })
        }
        addLine("一、软件功能", 14f, theme.primary, bold = true, top = 14)
        addLine(
            "• 说出 4 位取件码 → 自动填入圆通取件搜索框 → 下拉刷新 → 读取结果卡片\n" +
            "• 号码一致：自动点“打印”，并播报“取件码，打印”\n" +
            "• 出现两个相同取件码：只播报“取件码重复，请确认”，不打印\n" +
            "• 卡片标有“原单重打”：只播报，不点击\n" +
            "• 没搜到：播报“没有识别到取件码”",
            13f, theme.textSecondary
        )
        addLine("二、首次使用准备", 14f, theme.primary, bold = true, top = 14)
        addLine(
            "1. 无障碍权限与取件清单共用，只要取件清单那边已开启，这里无需再开\n" +
            "2. 到“设置”页选语音引擎：离线模型（推荐，需下载模型、不弹授权框）或系统引擎（小爱，首次要点授权同意）\n" +
            "3. 选离线模型时，到“模型”页下载一个模型；选系统引擎无需下载\n" +
            "4. " + (if (needsProjection) "点“开启语音监听”并在弹窗授予屏幕录制权限" else "点“开启语音监听”（Android 11+ 使用系统无障碍直接截图，无需录屏授权）") +
            "，说完 4 位数字稍停顿即可",
            13f, theme.textSecondary
        )
        addLine("三、注意事项", 14f, theme.primary, bold = true, top = 14)
        addLine(
            "• 只在圆通取件列表页自动操作，其他界面不会乱点\n" +
            "• 环境嘈杂时请靠近手机或提高音量；报码要完整、清晰\n" +
            "• 不使用时点“停止语音监听”释放麦克风\n" +
            "• 遇到问题可到“日志”页查看每一步的耗时与判读结果",
            13f, theme.textSecondary
        )
        addLine(
            "提示：本软件后台占用和耗电量极低，为了避免每次启动时都要重新授权无障碍权限，" +
            "建议将程序保留在后台不要清除，不使用时点击关闭监听即可。",
            13f, Color.parseColor("#D32F2F"), bold = true, top = 16
        )

        val scroll = ScrollView(this).apply { addView(body) }
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { topMargin = 10 }
        )

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val cb = CheckBox(this).apply {
            text = "永久关闭"
            textSize = 13f
            setTextColor(theme.textSecondary)
        }
        val ok = Button(this).apply {
            text = "知道了"
            textSize = 14f
            setTextColor(theme.onPrimary)
            background = ThemeManager.rounded(theme.primary, 12)
        }
        bottom.addView(cb, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bottom.addView(
            ok,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        root.addView(
            bottom,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 12 }
        )

        val dialog = Dialog(this).apply {
            setContentView(root)
            setCancelable(false)
            window?.setLayout(
                (resources.displayMetrics.widthPixels * 0.92).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        ok.setOnClickListener {
            settings.welcomeShownVersion = versionCode
            if (cb.isChecked) settings.welcomeDisabled = true
            dialog.dismiss()
        }
        dialog.show()
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    override fun onDestroy() {
        if (ModelDownloader.listener === downloadListener) ModelDownloader.listener = null
        LogBus.unregister(logListener)
        super.onDestroy()
    }

    private fun loadSettings() {
        targetPackageInput.setText(settings.targetPackage)
        inputIdInput.setText(settings.inputId)
        searchTextInput.setText(settings.searchText)
        printTextInput.setText(settings.printText)
        reprintTextInput.setText(settings.reprintText)
        delayInput.setText(settings.searchDelayMs.toString())
        speechRateInput.setText(settings.speechRate.toString())
    }

    private fun saveSettings() {
        settings.targetPackage = targetPackageInput.text.toString()
        settings.inputId = inputIdInput.text.toString()
        settings.searchText = searchTextInput.text.toString()
        settings.printText = printTextInput.text.toString()
        settings.reprintText = reprintTextInput.text.toString()
        settings.searchDelayMs = delayInput.text.toString().toLongOrNull() ?: 250L
        val rate = speechRateInput.text.toString().toFloatOrNull() ?: 1.5f
        settings.speechRate = rate.coerceIn(0.5f, 2.0f)
        Toast.makeText(this, "配置已保存", Toast.LENGTH_SHORT).show()
    }

    /**
     * v3.8.1：主动抓取识别诊断快照。只弹窗展示 + 可复制，不写进 LogBus，
     * 避免心跳信息冲掉真正有用的业务日志。
     */
    private fun showDiagnostics() {
        val theme = currentTheme
        val age = if (Diagnostics.updatedAt == 0L) "尚未采样"
            else "${(System.currentTimeMillis() - Diagnostics.updatedAt) / 1000} 秒前采样"
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22, 18, 22, 6)
            background = ThemeManager.rounded(theme.surface, 16, theme.border)
        }
        box.addView(TextView(this).apply {
            text = "识别诊断（$age）"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(theme.textPrimary)
        })
        box.addView(TextView(this).apply {
            text = Diagnostics.text
            textSize = 13f
            setTextColor(theme.textSecondary)
            setPadding(0, 10, 0, 0)
        })
        box.addView(TextView(this).apply {
            text = "说明：识别正常时这里持续更新；若长时间停在同一时间点，说明识别线程可能已停止。"
            textSize = 12f
            setTextColor(theme.textSecondary)
            setPadding(0, 10, 0, 0)
        })
        val dialog = Dialog(this).apply {
            setContentView(box)
            setCancelable(true)
            window?.setLayout(
                (resources.displayMetrics.widthPixels * 0.92).toInt(),
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        // 底部按钮：复制 + 关闭
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        val copy = Button(this).apply {
            text = "复制内容"
            textSize = 13f
            setTextColor(theme.primary)
            background = ThemeManager.rounded(theme.surfaceAlt, 12, theme.border)
        }
        val close = Button(this).apply {
            text = "关闭"
            textSize = 13f
            setTextColor(theme.onPrimary)
            background = ThemeManager.rounded(theme.primary, 12)
        }
        copy.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("识别诊断", Diagnostics.text))
            Toast.makeText(this, "已复制", Toast.LENGTH_SHORT).show()
        }
        close.setOnClickListener { dialog.dismiss() }
        row.addView(copy)
        row.addView(close, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = 8 })
        box.addView(row, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = 12 })
        dialog.show()
    }

    private fun testOnce() {
        saveSettings()
        val code = testCodeInput.text.toString().trim()
        if (code.length != 4 || code.any { !it.isDigit() }) {
            Toast.makeText(this, "请输入 4 位数字", Toast.LENGTH_SHORT).show()
            return
        }
        val controller = ListenService.runningAutomation
        if (controller == null) {
            Toast.makeText(this, "请先开启语音监听", Toast.LENGTH_SHORT).show()
            return
        }
        controller.handleCode(code)
    }

    private fun toggleService() {
        if (isServiceRunning()) {
            if (needsProjection && !ProjectionStore.authorized) {
                // 旧系统（Android 10 及以下）：服务还在但屏幕授权被系统收回，重新授权即可
                requestProjectionPermission()
                return
            }
            stopService(Intent(this, ListenService::class.java))
            Toast.makeText(this, "已停止监听", Toast.LENGTH_SHORT).show()
            updateStatus()
            // 服务 onDestroy 异步执行并释放录屏授权，稍后再刷一次状态，避免“录屏”chip 残留 ✓
            mainHandler.postDelayed({ if (!isFinishing && !isDestroyed) updateStatus() }, 450)
            return
        }
        if (!isAccessibilityEnabled()) {
            Toast.makeText(this, "请先开启无障碍权限", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }
        if (!hasRuntimePermissions()) {
            val permissions = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            requestPermissions(permissions.toTypedArray(), REQ_PERMISSIONS)
            return
        }
        // v1.70：按所选引擎分别检测。
        // 离线模型：必须先下载好所选模型，否则开启后也听不见，直接引导去模型页。
        // 系统引擎：小米等 ROM 首次调用会弹系统语音服务授权框（无法被 App 拦截），
        // 这里提前用文字说明，让用户知道需要点“同意”。
        if (settings.asrEngine != ENGINE_SYSTEM) {
            val selected = ModelCatalog.byId(settings.asrModelId)
            if (selected.installedDir(this) == null) {
                Toast.makeText(
                    this,
                    "离线引擎需要先下载模型「${selected.name}」，已跳转到「模型」页",
                    Toast.LENGTH_LONG
                ).show()
                switchTab(1)
                return
            }
        } else {
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                Toast.makeText(this, "本设备没有系统语音引擎，请改用离线模型", Toast.LENGTH_LONG).show()
                return
            }
            Toast.makeText(
                this,
                "系统引擎：若弹出「语音服务授权」请点同意，否则识别不到数字",
                Toast.LENGTH_LONG
            ).show()
        }
        if (needsProjection) {
            requestProjectionPermission()
        } else {
            // v1.94：Android 11+ 无需录屏授权，直接开启监听
            startListenService(null)
        }
    }

    /** v1.94：启动语音监听前台服务；旧系统把录屏授权结果一并交给服务创建 MediaProjection。 */
    private fun startListenService(projectionResult: Intent?) {
        saveSettings()
        val i = Intent(this, ListenService::class.java)
        if (projectionResult != null) i.putExtra(ListenService.EXTRA_PROJECTION_RESULT, projectionResult)
        startService(i)
        Toast.makeText(this, "正在开启监听…", Toast.LENGTH_SHORT).show()
        mainHandler.postDelayed({ if (!isFinishing && !isDestroyed) updateStatus() }, 500)
    }

    /** 渲染可选择的识别模型列表：每个条目标注体积与实测数字识别率 */
    @SuppressLint("SetTextI18n")
    private fun renderModels() {
        val container = findViewById<LinearLayout>(R.id.modelList)
        container.removeAllViews()
        downloadViews.clear()
        val currentId = settings.asrModelId
        val theme = currentTheme
        for (model in ModelCatalog.ALL) {
            // v3.6：不再有随包内置模型，一律看 filesDir 是否已下载
            val installed = model.installedDir(this) != null
            val selected = model.id == currentId

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(16, 14, 16, 14)
                background = ThemeManager.rounded(
                    theme.surface, 16,
                    if (selected) theme.primary else theme.border,
                    if (selected) 2 else 1
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = 10 }
            }
            val title = TextView(this).apply {
                text = "${model.name}    ${model.sizeText}"
                textSize = 15f
                setTextColor(theme.textPrimary)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            }
            val rate = TextView(this).apply {
                text = model.accuracyText
                textSize = 13f
                setTextColor(if (model.accuracyText.contains("100%")) theme.success else theme.warning)
                setPadding(0, 4, 0, 0)
            }
            val desc = TextView(this).apply {
                text = model.description
                textSize = 12f
                setTextColor(theme.textSecondary)
                setPadding(0, 4, 0, 0)
            }
            val status = if (selected && installed) "✓ 当前使用中"
                         else if (installed) "已下载"
                         else "未下载（需先下载后才能使用）"
            val state = TextView(this).apply {
                text = status
                textSize = 12f
                setTextColor(if (selected && installed) theme.success else theme.textSecondary)
                setPadding(0, 6, 0, 0)
            }
            card.addView(title); card.addView(rate); card.addView(desc); card.addView(state)

            if (installed) {
                // v3.6：已下载 → 「使用此模型」+「删除」，两个按钮并排
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = 8 }
                }
                val use = Button(this).apply {
                    text = if (selected) "使用中" else "使用此模型"
                    isEnabled = !selected
                    background = ThemeManager.rounded(
                        if (selected) theme.surfaceAlt else theme.primary, 12,
                        if (selected) theme.border else null
                    )
                    setTextColor(if (selected) theme.textSecondary else theme.onPrimary)
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    )
                    setOnClickListener {
                        settings.asrModelId = model.id
                        Toast.makeText(this@MainActivity, "已切换：${model.name}，请重新开启语音监听", Toast.LENGTH_LONG).show()
                        renderModels()
                    }
                }
                val del = Button(this).apply {
                    text = "删除已下载"
                    background = ThemeManager.rounded(theme.surfaceAlt, 12, theme.border)
                    setTextColor(theme.warning)
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    ).apply { leftMargin = 8 }
                    setOnClickListener {
                        val ok = model.deleteDownloaded(this@MainActivity)
                        if (ok) {
                            // 删掉的若是当前使用中的模型，回退到默认 id（仍未下载，会提示去下载）
                            if (settings.asrModelId == model.id) {
                                settings.asrModelId = ModelCatalog.PARAFORMER.id
                            }
                            Toast.makeText(this@MainActivity, "已删除 ${model.name}", Toast.LENGTH_SHORT).show()
                            renderModels()
                        } else {
                            Toast.makeText(this@MainActivity, "删除失败或文件不存在", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                row.addView(use); row.addView(del)
                card.addView(row)
            } else {
                // 未下载的第三方模型：下载按钮 + 下方的进度条（v2.9）
                val dl = Button(this).apply {
                    text = "下载模型（${model.sizeText}）"
                    background = ThemeManager.rounded(theme.surfaceAlt, 12, theme.border)
                    setTextColor(theme.primary)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = 8 }
                    setOnClickListener { downloadModel(model) }
                }
                card.addView(dl)

                val barHeight = (6 * resources.displayMetrics.density).toInt()
                val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    max = 100
                    progress = 0
                    isIndeterminate = false
                    progressTintList = ColorStateList.valueOf(theme.primary)
                    progressBackgroundTintList = ColorStateList.valueOf(theme.surfaceAlt)
                }
                val percentText = TextView(this).apply {
                    text = "准备下载"
                    textSize = 11f
                    setTextColor(theme.textSecondary)
                    setPadding(0, 3, 0, 0)
                }
                val progressRow = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    visibility = View.GONE
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = 6 }
                    addView(
                        bar,
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, barHeight)
                    )
                    addView(percentText)
                }
                card.addView(progressRow)
                downloadViews[model.id] = Triple(bar, percentText, dl)
                // v1.72：该模型若正在下载（切页回来 / 界面重建），恢复进度条和按钮状态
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

    @SuppressLint("SetTextI18n")
    private fun updateDownloadViews(modelId: String, percent: Int, message: String) {
        val (bar, label, dl) = downloadViews[modelId] ?: return
        (bar.parent as? View)?.visibility = View.VISIBLE
        if (percent >= 0) bar.progress = percent.coerceIn(0, 100)
        label.text = message
        dl.isEnabled = false
        dl.text = if (percent >= 0) "下载中… $percent%" else "下载中…"
    }

    @SuppressLint("SetTextI18n")
    private fun resetDownloadViews(modelId: String, buttonText: String) {
        val (bar, label, dl) = downloadViews[modelId] ?: return
        bar.progress = 0
        label.text = "下载失败，请重试"
        dl.isEnabled = true
        dl.text = buttonText
    }

    private fun downloadModel(model: AsrModel) {
        if (ModelDownloader.isBusy()) {
            // 若正是这个模型在下载，把进度条恢复显示出来，而不是只弹一句提示
            ModelDownloader.currentProgress(model.id)?.let { (pct, msg) ->
                updateDownloadViews(model.id, pct, msg)
            }
            Toast.makeText(this, "已有模型正在下载，请稍候", Toast.LENGTH_SHORT).show()
            return
        }
        updateDownloadViews(model.id, 0, "准备下载")
        Toast.makeText(this, "开始下载 ${model.name}（${model.sizeText}）", Toast.LENGTH_SHORT).show()
        if (!ModelDownloader.download(this, model)) {
            Toast.makeText(this, "已有模型正在下载，请稍候", Toast.LENGTH_SHORT).show()
        }
    }

    // ============ v2.5：主题与分区导航 ============

    private var currentTab = 0
    /** v1.95：首次布局完成前不播放切页动效；同时避免主题重绘时误触发动画 */
    private var tabInitialized = false
    /** v1.95：主按钮上次渲染的监听状态，用于检测状态翻转并播放切换动效 */
    private var toggleShownRunning: Boolean? = null
    private var toggleMorphAnimator: ValueAnimator? = null

    private val currentTheme: Theme
        get() = ThemeManager.byId(settings.themeId)

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    private fun applyTheme() {
        val theme = currentTheme
        // v1.77：状态栏/导航栏跟随主题，与取件助手保持一致的观感
        runCatching { window.statusBarColor = theme.statusBar }
        runCatching { window.navigationBarColor = theme.toolbar }
        ThemeManager.applyStatic(this, theme)
        // 状态灯按主题强调色
        findViewById<View>(R.id.statusDot).background = ThemeManager.rounded(theme.accent, 5)
        // 分区页背景
        for (id in listOf(R.id.pageMonitor, R.id.pageModels, R.id.pageSettings, R.id.pageLog)) {
            findViewById<View>(id).setBackgroundColor(theme.background)
        }
        // 主题按钮已移除（v1.95：主题统一在取件助手「设置」里切换），这里直接跳过
        // 引擎按钮选中态与优缺点说明
        applyEngineUI()
        // 动态视图（模型卡片）按主题重绘，Tab 选中态也要跟随新主题
        renderModels()
        switchTab(currentTab)
        updateStatus()
    }

    /**
     * v1.70：切换语音识别引擎，并把两种方式的优缺点清楚展示给用户。
     */
    private fun selectEngine(engine: String) {
        settings.asrEngine = engine
        applyTheme()
        if (isServiceRunning()) {
            Toast.makeText(this, "引擎已切换，请停止后重新开启语音监听", Toast.LENGTH_LONG).show()
        }
    }

    /** 引擎按钮选中态 + 优缺点说明文字，随主题重绘 */
    private fun applyEngineUI() {
        val theme = currentTheme
        val offline = settings.asrEngine != ENGINE_SYSTEM
        for ((id, on) in listOf(
            R.id.btnEngineOffline to offline,
            R.id.btnEngineSystem to !offline
        )) {
            val btn = findViewById<Button>(id)
            btn.background = ThemeManager.rounded(
                if (on) theme.primary else theme.surface,
                12,
                if (on) null else theme.border
            )
            btn.setTextColor(if (on) theme.onPrimary else theme.textSecondary)
        }
        findViewById<TextView>(R.id.tvEngineDesc).text = if (offline) {
            "离线模型（当前）：识别在本机完成，不弹系统授权框、不联网、\n" +
                "抗噪更好；首次需下载约 217MB 模型，下载一次长期可用。"
        } else {
            "系统引擎（小米=小爱同学）：无需下载模型，但首次会弹系统\n" +
                "语音服务授权框（须点同意才识别），且可能依赖网络、抗噪较差。"
        }
    }

    private fun switchTab(index: Int) {
        val prev = currentTab
        // v1.95：只有真正切换分区时才播动效（首次布局、主题重绘不播）
        val animate = tabInitialized && index != prev
        val dir = if (index > prev) 1f else -1f
        currentTab = index
        val pages = listOf(R.id.pageMonitor, R.id.pageModels, R.id.pageSettings, R.id.pageLog)
        val tabs = listOf(R.id.tabMonitor, R.id.tabModels, R.id.tabSettings, R.id.tabLog)
        for (i in pages.indices) {
            val page = findViewById<View>(pages[i])
            page.animate().cancel()
            if (i == index) {
                page.visibility = View.VISIBLE
                if (animate) {
                    page.translationX = dir * resources.displayMetrics.widthPixels * 0.14f
                    page.alpha = 0f
                    page.animate().translationX(0f).alpha(1f).setDuration(230)
                        .setInterpolator(DecelerateInterpolator(1.4f)).start()
                } else {
                    page.translationX = 0f
                    page.alpha = 1f
                }
            } else {
                page.visibility = View.GONE
                page.translationX = 0f
                page.alpha = 1f
            }
        }
        val theme = currentTheme
        for (i in tabs.indices) {
            val tab = findViewById<TextView>(tabs[i])
            tab.animate().cancel()
            if (i == index) {
                tab.setTextColor(theme.primary)
                tab.typeface = Typeface.DEFAULT_BOLD
                if (animate) {
                    tab.scaleX = 0.90f
                    tab.scaleY = 0.90f
                    tab.animate().scaleX(1f).scaleY(1f).setDuration(220)
                        .setInterpolator(OvershootInterpolator(2.2f)).start()
                } else {
                    tab.scaleX = 1f
                    tab.scaleY = 1f
                }
            } else {
                tab.setTextColor(theme.textSecondary)
                tab.typeface = Typeface.DEFAULT
                tab.scaleX = 1f
                tab.scaleY = 1f
            }
        }
        tabInitialized = true
        updateTabIndicator(index, animate)
    }

    /** v1.95：底部选中指示条水平滑动到目标标签下方 */
    private fun updateTabIndicator(index: Int, animate: Boolean) {
        val bar = findViewById<View>(R.id.tabBar) ?: return
        val ind = findViewById<View>(R.id.tabIndicator) ?: return
        if (bar.width == 0) {
            // 首次布局尚未完成，等一帧拿到栏宽后再定位
            bar.post { if (!isFinishing && !isDestroyed) updateTabIndicator(currentTab, false) }
            return
        }
        val theme = currentTheme
        val tabW = bar.width / 4f
        val indW = (tabW * 0.34f).toInt().coerceAtLeast(dp(24f).toInt())
        val lp = ind.layoutParams
        if (lp.width != indW) {
            lp.width = indW
            ind.layoutParams = lp
        }
        ind.background = ThemeManager.rounded(theme.primary, dp(2f).toInt())
        val target = tabW * index + (tabW - indW) / 2f
        ind.animate().cancel()
        if (animate && ind.isLaidOut) {
            ind.animate().translationX(target).setDuration(250)
                .setInterpolator(DecelerateInterpolator(1.6f)).start()
        } else {
            ind.translationX = target
        }
    }

    private fun hasRuntimePermissions(): Boolean {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        return true
    }

    private fun requestProjectionPermission() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(manager.createScreenCaptureIntent(), REQ_PROJECTION)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                if (needsProjection) requestProjectionPermission() else startListenService(null)
            } else {
                Toast.makeText(this, "需要麦克风和通知权限才能运行", Toast.LENGTH_LONG).show()
            }
        }
    }

    @Deprecated("Deprecated but kept for compatibility with plain Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                // 前台服务启动后才能创建 MediaProjection，因此把授权结果交给服务处理
                startListenService(data)
            } else {
                Toast.makeText(this, "未获得屏幕捕捉授权", Toast.LENGTH_LONG).show()
                updateStatus()
            }
        }
    }

    @SuppressLint("InflateParams")
    private fun isServiceRunning(): Boolean {
        val manager = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return manager.getRunningServices(Int.MAX_VALUE)
            .any { it.service.className == ListenService::class.java.name }
    }

    private fun isAccessibilityEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        // v1.67：两个工具共用取件清单的 CaptureService，检测它即可。
        // v1.69 修复：系统可能存简写（com.express.helper/.CaptureService）或
        // 全类名（com.express.helper/com.express.helper.CaptureService）两种格式。
        // 旧代码用全类名做 contains，遇到简写格式中间的 "/." 会匹配失败，
        // 导致明明开了无障碍却提示未开启。这里按前缀 + 后缀同时兼容两种格式。
        val cls = com.express.helper.CaptureService::class.java.name
        val simple = cls.substringAfterLast('.')
        return enabled.split(':').any { raw ->
            val c = raw.trim()
            c.startsWith(packageName, ignoreCase = true) &&
                (c.endsWith("/$cls", ignoreCase = true) ||
                    c.endsWith(".$simple", ignoreCase = true))
        }
    }

    /**
     * v1.76：首页状态总览。除了文字，还把主按钮、引擎徽标、四个准备项 chip、
     * 当前配置与步骤编号按当前主题重新上色，applyTheme() 末尾也会调用这里。
     */
    @SuppressLint("SetTextI18n")
    private fun updateStatus() {
        val theme = currentTheme
        val running = isServiceRunning()
        val access = isAccessibilityEnabled()
        // v1.94：Android 11+ 使用无障碍直截图，截图能力等同“无障碍已开”，不再依赖录屏授权
        val projection = if (needsProjection) ProjectionStore.authorized else access
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val overlay = Settings.canDrawOverlays(this)

        // 标题与副标题
        statusText.text = if (running) "正在监听" else "未启动"
        statusText.setTextColor(if (running) theme.success else theme.textPrimary)
        findViewById<TextView>(R.id.tvStatusSub).text = when {
            running && projection -> "正在听，请直接说出 4 位取件码"
            running -> if (needsProjection) "录屏授权被系统收回了，点下方按钮重新授权；长按按钮可停止"
                else "无障碍权限被关闭了，请重新开启；长按按钮可停止"
            else -> "点下方按钮开启，说取件码自动填码并打印"
        }

        // 引擎徽标
        val offline = settings.asrEngine != ENGINE_SYSTEM
        val model = ModelCatalog.byId(settings.asrModelId)
        val installed = offline && model.installedDir(this) != null
        val badge = findViewById<TextView>(R.id.tvEngineBadge)
        val badgeColor = if (offline && !installed) theme.warning else theme.accent
        val shortName = model.name.substringBefore("（").trim()
        badge.text = if (offline) "离线 · $shortName" else "系统引擎"
        badge.setTextColor(badgeColor)
        badge.background = ThemeManager.rounded(
            ColorUtils.blendARGB(theme.surface, badgeColor, 0.10f), 14,
            ColorUtils.blendARGB(theme.surface, badgeColor, 0.40f)
        )

        // 状态灯
        findViewById<View>(R.id.statusDot).background =
            ThemeManager.rounded(if (running) theme.success else theme.textSecondary, 100)

        // 准备项（v1.94：Android 11+ 用无障碍直截图，无需录屏授权，隐藏“录屏”chip）
        styleChip(R.id.chipAccess, "无障碍", access, theme)
        val chipProjection = findViewById<View>(R.id.chipProjection)
        if (chipProjection != null) {
            if (needsProjection) {
                chipProjection.visibility = View.VISIBLE
                styleChip(R.id.chipProjection, "录屏", projection, theme)
            } else {
                chipProjection.visibility = View.GONE
            }
        }
        styleChip(R.id.chipMic, "麦克风", mic, theme)
        styleChip(R.id.chipOverlay, "悬浮球", overlay, theme)

        // 引导第 1 步说明（Android 11+ 不再弹录屏授权，文案同步）
        findViewById<TextView>(R.id.tvStep1Hint)?.let { hint ->
            hint.text = if (needsProjection)
                "点上方按钮开启监听，系统弹窗里点“开始录制”"
            else
                "点上方按钮开启监听（Android 11+ 无需录屏授权）"
        }

        // 主按钮：未启动=渐变主色胶囊；监听中=柔和"停止"态
        // v1.94：录屏授权被收回时按钮文案改为“重新授权录屏”，与实际点击行为一致
        // v1.95：状态翻转时播放“缩放弹性 + 配色渐变 + 扩散光环”过渡动效
        val btn = findViewById<Button>(R.id.btnToggle)
        btn.text = when {
            !running -> "开启语音监听"
            needsProjection && !projection -> "重新授权录屏"
            else -> "停止语音监听"
        }
        btn.isEnabled = true
        val prevRunning = toggleShownRunning
        toggleShownRunning = running
        if (prevRunning != null && prevRunning != running) {
            animateToggleTransition(btn, prevRunning, running)
        } else {
            styleToggle(btn, theme, running)
        }

        // 当前配置
        findViewById<TextView>(R.id.tvCfgEngine).text =
            if (offline) "离线模型（本机识别）" else "系统语音引擎"
        findViewById<TextView>(R.id.tvCfgModel).apply {
            text = when {
                !offline -> "无需下载"
                installed -> "$shortName · ${model.sizeText} · 已就绪"
                else -> "$shortName · 未下载，点“修改”去下载"
            }
            setTextColor(if (offline && !installed) theme.warning else theme.textPrimary)
        }
        findViewById<TextView>(R.id.tvCfgRate).text = "${settings.speechRate}×"

        // 步骤编号圆点
        for (id in listOf(R.id.step1, R.id.step2, R.id.step3)) {
            findViewById<TextView>(id).apply {
                background = ThemeManager.rounded(theme.primary, 100)
                setTextColor(theme.onPrimary)
            }
        }
    }

    // ============ v1.95：主按钮外观与切换动效 ============

    /** 主按钮静态样式：未启动=左右渐变胶囊（主色→强调色）+ 麦克风图标；监听中=柔和描边胶囊 */
    private fun styleToggle(btn: Button, theme: Theme, running: Boolean) {
        val radius = dp(29f)
        val content: Drawable
        val tint: Int
        if (running) {
            val gd = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(theme.surfaceAlt, theme.surfaceAlt))
            gd.cornerRadius = radius
            gd.setStroke(dp(1.5f).toInt(), ColorUtils.blendARGB(theme.surface, theme.primary, 0.32f))
            content = gd
            tint = theme.primary
        } else {
            val gd = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(theme.primary, theme.accent))
            gd.cornerRadius = radius
            content = gd
            tint = theme.onPrimary
        }
        val mask = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = radius
        }
        val rippleColor = if (running) ColorUtils.blendARGB(theme.surfaceAlt, theme.primary, 0.16f)
            else Color.argb(72, 255, 255, 255)
        btn.background = RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
        btn.setTextColor(tint)
        btn.elevation = dp(if (running) 1f else 5f)
        btn.scaleX = 1f
        btn.scaleY = 1f
        applyToggleIcon(btn, tint)
    }

    /** 左侧小麦克风图标，色调跟随按钮文字 */
    private fun applyToggleIcon(btn: Button, tint: Int) {
        val d = getDrawable(R.drawable.ic_stat_mic)?.mutate()
        if (d != null) {
            d.setTint(tint)
            val s = dp(20f).toInt()
            d.setBounds(0, 0, s, s)
        }
        btn.setCompoundDrawables(d, null, null, null)
        btn.compoundDrawablePadding = dp(8f).toInt()
    }

    /** 点击后状态由 running 翻转为 !running 时的过渡动效：弹性缩放 + 配色渐变 + 扩散光环 */
    private fun animateToggleTransition(btn: Button, fromRunning: Boolean, toRunning: Boolean) {
        val theme = currentTheme
        // 1) 弹性缩放（1 → 0.92 → 1.05 → 1）
        btn.animate().cancel()
        btn.scaleX = 1f
        btn.scaleY = 1f
        btn.animate().scaleX(0.92f).scaleY(0.92f).setDuration(80)
            .setInterpolator(DecelerateInterpolator()).withEndAction {
                if (isFinishing || isDestroyed) return@withEndAction
                btn.animate().scaleX(1.05f).scaleY(1.05f).setDuration(170)
                    .setInterpolator(OvershootInterpolator(2.6f)).withEndAction {
                        if (isFinishing || isDestroyed) return@withEndAction
                        btn.animate().scaleX(1f).scaleY(1f).setDuration(140)
                            .setInterpolator(DecelerateInterpolator()).start()
                    }.start()
            }.start()

        // 2) 背景配色、文字色、阴影高度逐帧渐变
        toggleMorphAnimator?.cancel()
        val c0From = if (fromRunning) theme.surfaceAlt else theme.primary
        val c1From = if (fromRunning) theme.surfaceAlt else theme.accent
        val c0To = if (toRunning) theme.surfaceAlt else theme.primary
        val c1To = if (toRunning) theme.surfaceAlt else theme.accent
        val strokeCol = ColorUtils.blendARGB(theme.surface, theme.primary, 0.32f)
        val strokeFrom = if (fromRunning) strokeCol else Color.TRANSPARENT
        val strokeTo = if (toRunning) strokeCol else Color.TRANSPARENT
        val textFrom = if (fromRunning) theme.primary else theme.onPrimary
        val textTo = if (toRunning) theme.primary else theme.onPrimary
        val elevFrom = dp(if (fromRunning) 1f else 5f)
        val elevTo = dp(if (toRunning) 1f else 5f)
        val radius = dp(29f)
        val argb = ArgbEvaluator()
        toggleMorphAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 360
            interpolator = DecelerateInterpolator()
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                val gd = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(
                        argb.evaluate(f, c0From, c0To) as Int,
                        argb.evaluate(f, c1From, c1To) as Int
                    )
                )
                gd.cornerRadius = radius
                if (strokeFrom != Color.TRANSPARENT || strokeTo != Color.TRANSPARENT) {
                    gd.setStroke(dp(1.5f).toInt(), argb.evaluate(f, strokeFrom, strokeTo) as Int)
                }
                btn.background = gd
                val tint = argb.evaluate(f, textFrom, textTo) as Int
                btn.setTextColor(tint)
                applyToggleIcon(btn, tint)
                btn.elevation = elevFrom + (elevTo - elevFrom) * f
            }
            addListener(object : AnimatorListenerAdapter() {
                private var canceled = false
                override fun onAnimationCancel(animation: Animator) {
                    canceled = true
                }
                override fun onAnimationEnd(animation: Animator) {
                    // 结束后换回带水波纹的最终态（状态可能已被下一次点击改写，取最新值）
                    if (!canceled && !isFinishing && !isDestroyed) {
                        styleToggle(btn, currentTheme, toggleShownRunning ?: toRunning)
                    }
                }
            })
            start()
        }

        // 3) 光环从按钮中心向外扩散淡出
        pulseToggleRing(argb.evaluate(0.5f, c0From, c0To) as Int)
    }

    /** v1.95：按钮外圈扩散光环 */
    private fun pulseToggleRing(color: Int) {
        val ring = findViewById<View>(R.id.btnToggleRing) ?: return
        ring.animate().cancel()
        ring.background = ThemeManager.rounded(Color.TRANSPARENT, dp(29f).toInt(), color, dp(2f).toInt())
        ring.alpha = 0.55f
        ring.scaleX = 0.96f
        ring.scaleY = 0.96f
        ring.animate().scaleX(1.14f).scaleY(1.14f).alpha(0f).setDuration(520)
            .setInterpolator(DecelerateInterpolator()).start()
    }

    /** 准备项小药丸：✓ 绿色 / ✕ 橙色，底色取主题面色与状态色的混合 */
    @SuppressLint("SetTextI18n")
    private fun styleChip(id: Int, label: String, ok: Boolean, theme: Theme) {
        val v = findViewById<TextView>(id)
        val c = if (ok) theme.success else theme.warning
        v.text = (if (ok) "✓ " else "✕ ") + label
        v.setTextColor(c)
        v.background = ThemeManager.rounded(
            ColorUtils.blendARGB(theme.surface, c, 0.10f), 16,
            ColorUtils.blendARGB(theme.surface, c, 0.40f)
        )
    }

    private companion object {
        const val REQ_PERMISSIONS = 1001
        const val REQ_PROJECTION = 1002
    }
}
