package com.express.helper;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.util.TypedValue;

/**
 * 皮肤（主题）管理。
 *
 * v2.01：三套主题统一改为与桌面图标同款的暖橙配色系。
 * - 主题只有三套：fresh（青绿清爽）/ hyper（柔和紫）/ dark（深色控制台），
 *   与 ThemeManager.kt 里的配色完全一致，并分别对应 styles.xml 的
 *   AppTheme / AppTheme.Hyper / AppTheme.Dark。
 * - 主题 id 存在共享偏好 pick_code_settings 的 theme_id 里，
 *   语音页（SettingsStore.themeId）与取件助手（本类）读写同一个值，
 *   任意一边切换主题，另一边回到前台时自动重建并同步。
 * - 旧版的 skinIndex（4 套皮肤）只在首次升级时读取一次做迁移。
 */
public final class Skin {
    /** 旧版皮肤偏好键（仅用于升级迁移） */
    public static final String PREF_SKIN = "skinIndex";

    private static final String VOICE_PREFS = "pick_code_settings";
    private static final String KEY_THEME = "theme_id";

    public static final String ID_FRESH = "fresh";
    public static final String ID_DARK = "dark";

    public static final String[] IDS = {ID_FRESH, ID_DARK, "mint", "night", "sakura", "ocean"};
    public static final String[] NAMES = {"暖橙", "暖夜橙", "薄荷绿", "暗夜紫", "樱花粉", "深海蓝"};
    public static final String[] DESCS = {
            "奶油底 + 图标同款暖橙，明亮温暖（默认）",
            "深咖底 + 暖橙强调，夜间护眼",
            "浅绿底 + 薄荷绿，清新护眼",
            "深紫底 + 薰衣草紫强调，夜间个性",
            "浅粉底 + 樱花粉，柔和活泼",
            "深蓝底 + 亮蓝强调，沉静助眠"
    };

    /** 顺序必须与 ThemeManager.ALL 及设置页色卡一一对应 */
    private static final int[] THEMES = {
            R.style.AppTheme,
            R.style.AppTheme_Dark,
            R.style.AppTheme_Mint,
            R.style.AppTheme_Night,
            R.style.AppTheme_Sakura,
            R.style.AppTheme_Ocean
    };

    private Skin() {}

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(VOICE_PREFS, Context.MODE_PRIVATE);
    }

    /**
     * 当前主题 id。若共享偏好里还没有 theme_id，则尝试从旧版 skinIndex 迁移：
     * 0 清翠→fresh，1 靛蓝(旧 hyper 已下线)→fresh，2 夜影→dark，3 纯黑→dark；都没有则默认 fresh。
     */
    public static String currentId(Context c) {
        SharedPreferences p = sp(c);
        String id = p.getString(KEY_THEME, null);
        if (id != null && indexOfId(id) >= 0) return id;

        // v2.02：旧主题 hyper（焦糖暖棕）已下线，跟随回到默认暖橙
        String migrated = ID_FRESH;
        String legacy = Store.getPref(c, PREF_SKIN, null);
        if (legacy != null) {
            try {
                int i = Integer.parseInt(legacy.trim());
                if (i == 2 || i == 3) migrated = ID_DARK;
            } catch (Exception ignored) {}
        }
        p.edit().putString(KEY_THEME, migrated).apply();
        return migrated;
    }

    /** 当前主题序号（0 fresh / 1 hyper / 2 dark）。 */
    public static int current(Context c) {
        int i = indexOfId(currentId(c));
        return i >= 0 ? i : 0;
    }

    public static int indexOfId(String id) {
        if (id == null) return -1;
        for (int i = 0; i < IDS.length; i++) if (IDS[i].equals(id)) return i;
        return -1;
    }

    /** 按序号切换主题（写共享偏好，语音页同步生效）。 */
    public static void set(Context c, int index) {
        if (index < 0 || index >= IDS.length) index = 0;
        sp(c).edit().putString(KEY_THEME, IDS[index]).apply();
        // 同步写一份旧键，兼容可能还读它的历史代码
        Store.setPref(c, PREF_SKIN, String.valueOf(index));
    }

    /** 必须在 super.onCreate / setContentView 之前调用。 */
    public static void apply(Activity a) {
        a.setTheme(THEMES[current(a)]);
    }

    public static boolean isDark(Context c) {
        return ID_DARK.equals(currentId(c));
    }

    /** 读取当前主题下某个颜色属性的实际值。 */
    public static int color(Context c, int attrRes) {
        TypedValue tv = new TypedValue();
        try {
            if (c.getTheme().resolveAttribute(attrRes, tv, true)) return tv.data;
        } catch (Exception ignored) {}
        return 0xFF9E9E9E;
    }
}
