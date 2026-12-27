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

    /** D · 薄荷绿：浅绿底 + 薄荷绿主色 */
    val MINT = Theme(
        id = "mint",
        name = "薄荷绿",
        background = 0xFFF1FBF6.toInt(),
        surface = 0xFFFFFFFF.toInt(),
        surfaceAlt = 0xFFDCF5EA.toInt(),
        primary = 0xFF12A574.toInt(),
        onPrimary = 0xFFFFFFFF.toInt(),
        accent = 0xFF16B884.toInt(),
        textPrimary = 0xFF10271F.toInt(),
        textSecondary = 0xFF3A5A4E.toInt(),
        border = 0xFFD2EFE2.toInt(),
        success = 0xFF2E9E5B.toInt(),
        warning = 0xFFC2700A.toInt(),
        toolbar = 0xFFFFFFFF.toInt(),
        statusBar = 0xFF0B7A55.toInt()
    )

    /** C · 樱花粉：浅粉底 + 樱花粉主色 */
    val SAKURA = Theme(
        id = "sakura",
        name = "樱花粉",
        background = 0xFFFFF4F7.toInt(),
        surface = 0xFFFFFFFF.toInt(),
        surfaceAlt = 0xFFFCE3EB.toInt(),
        primary = 0xFFD94A7C.toInt(),
        onPrimary = 0xFFFFFFFF.toInt(),
        accent = 0xFFEC6F96.toInt(),
        textPrimary = 0xFF33141F.toInt(),
        textSecondary = 0xFF6B3F4F.toInt(),
        border = 0xFFF7D9E3.toInt(),
        success = 0xFF2E9E5B.toInt(),
        warning = 0xFFC2700A.toInt(),
        toolbar = 0xFFFFFFFF.toInt(),
        statusBar = 0xFFB03260.toInt()
    )

    /** F · 深海蓝：深蓝底 + 亮蓝强调，夜间护眼 */
    val OCEAN = Theme(
        id = "ocean",
        name = "深海蓝",
        background = 0xFF0B1220.toInt(),
        surface = 0xFF111B2E.toInt(),
        surfaceAlt = 0xFF16243B.toInt(),
        primary = 0xFF3B82F6.toInt(),
        onPrimary = 0xFFFFFFFF.toInt(),
        accent = 0xFF60A5FA.toInt(),
        textPrimary = 0xFFE8F1FF.toInt(),
        textSecondary = 0xFFA9BEDB.toInt(),
        border = 0xFF24344D.toInt(),
        success = 0xFF3DDC97.toInt(),
        warning = 0xFFFBBF24.toInt(),
        toolbar = 0xFF111B2E.toInt(),
        statusBar = 0xFF070D18.toInt()
    )

    /** E · 暗夜紫：深紫底 + 薰衣草紫强调，夜间护眼 */
    val NIGHT = Theme(
        id = "night",
        name = "暗夜紫",
        background = 0xFF120F1C.toInt(),
        surface = 0xFF1B1629.toInt(),
        surfaceAlt = 0xFF241D38.toInt(),
        primary = 0xFF7C5CE0.toInt(),
        onPrimary = 0xFFFFFFFF.toInt(),
        accent = 0xFFC4B5FD.toInt(),
        textPrimary = 0xFFF0EBFF.toInt(),
        textSecondary = 0xFFBFB3DC.toInt(),
        border = 0xFF322A4A.toInt(),
        success = 0xFF3DDC97.toInt(),
        warning = 0xFFFBBF24.toInt(),
        toolbar = 0xFF1B1629.toInt(),
        statusBar = 0xFF0C0914.toInt()
    )

    /** 顺序必须与 Skin.IDS / Skin.NAMES 及设置页色卡一一对应 */
    val ALL = listOf(FRESH, DARK, MINT, NIGHT, SAKURA, OCEAN)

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
