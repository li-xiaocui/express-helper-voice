package com.express.helper.voice

import com.express.helper.R

import android.content.Context

/** 语音识别引擎常量（v1.70） */
const val ENGINE_OFFLINE = "offline"
const val ENGINE_SYSTEM = "system"

/**
 * 所有配置都保存在本机 SharedPreferences，不上传任何数据。
 * crop 区域使用归一化坐标（0~1），原点为截图左上角。
 */
class SettingsStore(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("pick_code_settings", Context.MODE_PRIVATE)

    var targetPackage: String
        get() = sp.getString(KEY_TARGET_PACKAGE, "com.yto.receivesend")
            ?.takeIf { it.isNotBlank() } ?: "com.yto.receivesend"
        set(value) = sp.edit().putString(KEY_TARGET_PACKAGE, value.trim()).apply()

    var inputId: String
        get() = sp.getString(KEY_INPUT_ID, "") ?: ""
        set(value) = sp.edit().putString(KEY_INPUT_ID, value.trim()).apply()

    var searchText: String
        get() = sp.getString(KEY_SEARCH_TEXT, "搜索") ?: "搜索"
        set(value) = sp.edit().putString(KEY_SEARCH_TEXT, value.trim().ifEmpty { "搜索" }).apply()

    var printText: String
        get() = sp.getString(KEY_PRINT_TEXT, "打印") ?: "打印"
        set(value) = sp.edit().putString(KEY_PRINT_TEXT, value.trim().ifEmpty { "打印" }).apply()

    var reprintText: String
        get() = sp.getString(KEY_REPRINT_TEXT, "原单重打") ?: "原单重打"
        set(value) = sp.edit().putString(KEY_REPRINT_TEXT, value.trim().ifEmpty { "原单重打" }).apply()

    /**
     * 搜索成功后、截图前的等待时间。
     * v3.4：默认 1200 → 250ms。下拉刷新本身已经把“列表真的换了”确认过了，
     * 再干等 1.2 秒纯粹是白等，是“说完话半天没反应”的主要来源之一。
     */
    var searchDelayMs: Long
        get() {
            migrateOnce()
            migrateV37()
            return sp.getLong(KEY_SEARCH_DELAY, DEFAULT_SEARCH_DELAY).coerceIn(50L, 8000L)
        }
        set(value) = sp.edit().putLong(KEY_SEARCH_DELAY, value).apply()

    /** 语音播报语速倍数，0.5~2.0；v3.3 起 1.3，v3.4 起 1.5 */
    var speechRate: Float
        get() {
            migrateOnce()
            return sp.getFloat(KEY_SPEECH_RATE, DEFAULT_SPEECH_RATE).coerceIn(0.5f, 2.0f)
        }
        set(value) = sp.edit().putFloat(KEY_SPEECH_RATE, value.coerceIn(0.5f, 2.0f)).apply()

    /**
     * 一次性迁移老默认值（幂等，用 flag 记录）：
     * - 语速 1.0/1.3（旧默认值）→ 1.5，用户手动调过的不动；
     * - 截图等待 1200（旧默认值）→ 250。
     */
    private fun migrateOnce() {
        if (sp.getBoolean(KEY_MIGRATED, false)) return
        val rate = sp.getFloat(KEY_SPEECH_RATE, 1.0f)
        val delay = sp.getLong(KEY_SEARCH_DELAY, 1200L)
        sp.edit()
            .putFloat(KEY_SPEECH_RATE, if (rate <= 1.35f) DEFAULT_SPEECH_RATE else rate)
            .putLong(KEY_SEARCH_DELAY, if (delay >= 1200L) DEFAULT_SEARCH_DELAY else delay)
            .putBoolean(KEY_MIGRATED, true)
            .apply()
    }

    /**
     * v3.7：下拉刷新已确认结果落定，截图前的 250ms 属于纯等待，降到 120ms。
     * 只迁移"仍是旧默认 250"的值，用户手动调过的保留。
     */
    private fun migrateV37() {
        if (sp.getBoolean(KEY_MIGRATED_V37, false)) return
        val delay = sp.getLong(KEY_SEARCH_DELAY, DEFAULT_SEARCH_DELAY)
        sp.edit()
            .putLong(KEY_SEARCH_DELAY, if (delay == 250L) 120L else delay)
            .putBoolean(KEY_MIGRATED_V37, true)
            .apply()
    }

    /** 当前选用的语音识别模型 id（见 ModelCatalog） */
    var asrModelId: String
        get() = sp.getString(KEY_ASR_MODEL, ModelCatalog.PARAFORMER.id) ?: ModelCatalog.PARAFORMER.id
        set(value) = sp.edit().putString(KEY_ASR_MODEL, value).apply()

    /**
     * 语音识别引擎（v1.70）：
     * - "offline"：用下载的离线模型（sherpa-onnx），不依赖系统、不弹授权框、抗噪好；
     * - "system"：用系统引擎（小米上是小爱同学），首次会弹系统授权框、可能需联网。
     * 默认离线，避免国产 ROM 的系统语音服务授权弹窗。
     */
    var asrEngine: String
        get() = sp.getString(KEY_ASR_ENGINE, ENGINE_OFFLINE) ?: ENGINE_OFFLINE
        set(value) = sp.edit().putString(KEY_ASR_ENGINE, value).apply()

    /**
     * 当前界面主题 id（见 ThemeManager），默认 fresh 青绿清爽。
     * v1.77：与取件助手共用同一个偏好文件 pick_code_settings 的 theme_id，两边同步。
     */
    var themeId: String
        get() = sp.getString(KEY_THEME, "fresh") ?: "fresh"
        set(value) = sp.edit().putString(KEY_THEME, value).apply()

    /**
     * 使用说明弹窗：每个版本首次启动弹一次。
     * 勾选“永久关闭”后任何版本都不再弹。
     */
    var welcomeShownVersion: Int
        get() = sp.getInt(KEY_WELCOME_SHOWN_VERSION, 0)
        set(value) = sp.edit().putInt(KEY_WELCOME_SHOWN_VERSION, value).apply()

    var welcomeDisabled: Boolean
        get() = sp.getBoolean(KEY_WELCOME_DISABLED, false)
        set(value) = sp.edit().putBoolean(KEY_WELCOME_DISABLED, value).apply()

    /** left, top, right, bottom，均为相对于整张截图的比例 */
    var crop: FloatArray
        get() = floatArrayOf(
            sp.getFloat(KEY_CROP_L, 0.67f),
            sp.getFloat(KEY_CROP_T, 0.40f),
            sp.getFloat(KEY_CROP_R, 0.97f),
            sp.getFloat(KEY_CROP_B, 0.51f)
        )
        set(value) = sp.edit()
            .putFloat(KEY_CROP_L, value[0])
            .putFloat(KEY_CROP_T, value[1])
            .putFloat(KEY_CROP_R, value[2])
            .putFloat(KEY_CROP_B, value[3])
            .apply()

    fun normalizedInputId(): String {
        val id = inputId
        if (id.isEmpty()) return ""
        if (id.contains("/")) return id
        val pkg = targetPackage.ifEmpty { "android" }
        return "$pkg:id/$id"
    }

    private companion object {
        const val DEFAULT_SPEECH_RATE = 1.5f
        const val DEFAULT_SEARCH_DELAY = 250L
        const val KEY_TARGET_PACKAGE = "target_package"
        const val KEY_INPUT_ID = "input_id"
        const val KEY_SEARCH_TEXT = "search_text"
        const val KEY_PRINT_TEXT = "print_text"
        const val KEY_REPRINT_TEXT = "reprint_text"
        const val KEY_SEARCH_DELAY = "search_delay_ms"
        const val KEY_SPEECH_RATE = "speech_rate"
        const val KEY_MIGRATED = "defaults_migrated_v34"
        const val KEY_MIGRATED_V37 = "defaults_migrated_v37"
        const val KEY_ASR_MODEL = "asr_model_id"
        const val KEY_ASR_ENGINE = "asr_engine"
        const val KEY_THEME = "theme_id"
        const val KEY_WELCOME_SHOWN_VERSION = "welcome_shown_version"
        const val KEY_WELCOME_DISABLED = "welcome_disabled"
        const val KEY_CROP_L = "crop_left"
        const val KEY_CROP_T = "crop_top"
        const val KEY_CROP_R = "crop_right"
        const val KEY_CROP_B = "crop_bottom"
    }
}
