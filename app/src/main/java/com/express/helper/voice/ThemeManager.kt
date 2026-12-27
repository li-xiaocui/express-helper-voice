package com.express.helper.voice

import com.express.helper.R

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * v2.5：三套可运行时切换的界面主题。
 *
 * 设计目标：保留全部功能，只换视觉。配色集中在 [Theme] 数据类里，
 * 所有动态视图（模型卡片、按钮、日志）通过 [applyTo] 统一上色，
 * 静态视图在 activity_main.xml 里用 ?attr 引用不到的地方由 [applyStatic] 兜底。
 */
data class Theme(
    val id: String,
    val name: String,
    val background: Int,
    val surface: Int,
    val surfaceAlt: Int,
    val primary: Int,
    val onPrimary: Int,
    val accent: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val border: Int,
    val success: Int,
    val warning: Int,
    val toolbar: Int,
    /** 状态栏底色（与取件助手 XML 主题里的 statusBarColor 保持一致） */
    val statusBar: Int = toolbar
)

/**
 * v1.77：主题与取件助手完全统一。
 * 三套主题（fresh / hyper / dark）同时驱动语音页的动态视图（本文件）和
 * 取件助手的 XML 主题（styles.xml 的 AppTheme / AppTheme.Hyper / AppTheme.Dark），
 * 两边读同一个偏好 theme_id（见 Skin.java 与 SettingsStore.themeId），切换即同步。
 */
object ThemeManager {

    /** A · 暖橙：与桌面图标同款配色（奶油底 + 图标橙主色），默认主题 */
    val FRESH = Theme(
        id = "fresh",
        name = "暖橙",
        background = 0xFFFFF9EE.toInt(),
        surface = 0xFFFFFFFF.toInt(),
        surfaceAlt = 0xFFFFF1DB.toInt(),
        primary = 0xFFE87F0A.toInt(),
        onPrimary = 0xFFFFFFFF.toInt(),
        accent = 0xFFF29A25.toInt(),
        textPrimary = 0xFF2B1D0E.toInt(),
        textSecondary = 0xFF7A6248.toInt(),
        border = 0xFFF3E2C8.toInt(),
        success = 0xFF2E9E5B.toInt(),
        warning = 0xFFC2700A.toInt(),
        toolbar = 0xFFFFFFFF.toInt(),
        statusBar = 0xFFB85C00.toInt()
    )

    /** B · 焦糖暖棕：深一档的图标橙棕，沉稳些 */
    val HYPER = Theme(
        id = "hyper",
        name = "焦糖暖棕",
        background = 0xFFFBF5EC.toInt(),
        surface = 0xFFFFFFFF.toInt(),
        surfaceAlt = 0xFFF6E7D3.toInt(),
        primary = 0xFFB8611A.toInt(),
        onPrimary = 0xFFFFFFFF.toInt(),
        accent = 0xFFD9832F.toInt(),
        textPrimary = 0xFF2A1B10.toInt(),
        textSecondary = 0xFF6B5540.toInt(),
        border = 0xFFEBDAC6.toInt(),
        success = 0xFF2E9E5B.toInt(),
        warning = 0xFFB9760C.toInt(),
        toolbar = 0xFFFFFFFF.toInt(),
        statusBar = 0xFF8A4510.toInt()
    )

    /** C · 暖夜橙：深咖底 + 图标橙强调，夜间护眼 */
    val DARK = Theme(
        id = "dark",
        name = "暖夜橙",
        background = 0xFF17120E.toInt(),
        surface = 0xFF221A14.toInt(),
        surfaceAlt = 0xFF2E241B.toInt(),
        primary = 0xFFF2992A.toInt(),
        onPrimary = 0xFFFFFFFF.toInt(),
        accent = 0xFFFFB24D.toInt(),
        textPrimary = 0xFFF6EEE4.toInt(),
        textSecondary = 0xFFCDBBA6.toInt(),
        border = 0xFF3E3024.toInt(),
        success = 0xFF3DDC97.toInt(),
        warning = 0xFFFBBF24.toInt(),
        toolbar = 0xFF221A14.toInt(),
        statusBar = 0xFF2A1A0B.toInt()
    )

    val ALL = listOf(FRESH, HYPER, DARK)

    fun byId(id: String): Theme = ALL.firstOrNull { it.id == id } ?: FRESH

    /** 圆角矩形背景 */
    fun rounded(color: Int, radius: Int = 16, borderColor: Int? = null, borderWidth: Int = 1): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = radius.toFloat()
            if (borderColor != null) setStroke(borderWidth, borderColor)
        }
    }

    /** 把主题应用到整个 Activity 的静态视图树（递归上色） */
    fun applyStatic(activity: Activity, theme: Theme) {
        activity.window.decorView.setBackgroundColor(theme.background)
        val root = activity.findViewById<View>(android.R.id.content) as? ViewGroup ?: return
        applyViewTree(root, theme)
    }

    private fun applyViewTree(view: View, theme: Theme) {
        // 注意：Button/EditText 都是 TextView 子类，必须先匹配，否则会被 TextView 分支抢走
        when (view) {
            is EditText -> {
                view.setTextColor(theme.textPrimary)
                view.setHintTextColor(theme.textSecondary)
                view.background = rounded(theme.surface, 12, theme.border)
                view.setPadding(view.paddingLeft, 14, view.paddingRight, 14)
            }
            is Button -> {
                val tag = view.tag as? String
                val isPrimary = tag == "primary"
                val isThemeSwitch = tag == "themeSwitch"
                if (isThemeSwitch) {
                    // 主题按钮选中态由 MainActivity.applyTheme 单独处理
                } else if (isPrimary) {
                    view.setTextColor(theme.onPrimary)
                    view.background = rounded(theme.primary, 28)
                } else {
                    view.setTextColor(theme.primary)
                    view.background = rounded(theme.surfaceAlt, 12, theme.border)
                }
            }
            is TextView -> {
                if (view.tag as? String == "tab") {
                    // tab 由 MainActivity 按选中态单独上色
                } else {
                    when (view.tag as? String) {
                        "secondary" -> view.setTextColor(theme.textSecondary)
                        "accent" -> view.setTextColor(theme.accent)
                        "logCard" -> {
                            view.setTextColor(theme.textPrimary)
                            view.background = rounded(theme.surface, 12, theme.border)
                        }
                        else -> view.setTextColor(theme.textPrimary)
                    }
                }
            }
            is LinearLayout -> {
                val tag = view.tag as? String
                // v2.6：状态卡片曾因 XML 漏写 tag 而保留写死的浅紫底色，
                // 深色主题下近白色文字落在该浅底上完全看不清。
                // 这里同时按 tag 和控件 ID 兜底，并强制重刷子文字颜色，杜绝同类遗漏。
                when {
                    tag == "statusCard" || view.id == R.id.statusCard -> {
                        view.background = rounded(theme.surfaceAlt, 16, theme.border)
                        for (i in 0 until view.childCount) {
                            val child = view.getChildAt(i)
                            if (child is TextView) child.setTextColor(theme.textPrimary)
                        }
                    }
                    tag == "card" -> {
                        view.background = rounded(theme.surface, 16, theme.border)
                    }
                    tag == "tabBar" || tag == "toolbar" ||
                        view.id == R.id.tabBar || view.id == R.id.topBar -> {
                        view.setBackgroundColor(theme.toolbar)
                    }
                }
            }
            // v1.95：底部 tab 栏改为 FrameLayout（内嵌 Tab 行 + 滑动指示条）
            is FrameLayout -> {
                val tag = view.tag as? String
                if (tag == "tabBar" || tag == "toolbar" || view.id == R.id.tabBar) {
                    view.setBackgroundColor(theme.toolbar)
                }
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) applyViewTree(view.getChildAt(i), theme)
        }
    }
}
