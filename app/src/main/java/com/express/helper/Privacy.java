package com.express.helper;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

/**
 * v1.81：隐私政策同意管理。
 * 首次启动（含从旧版本升级后的首次启动）先弹出隐私政策同意框；
 * 用户点击“同意并继续”前，不加载清单数据、不申请任何敏感权限。
 * 同意版本号存在独立偏好 privacy_consent 中，以后政策有重大变更时递增 POLICY_VERSION 即可重新征求同意。
 */
public final class Privacy {
    /** 当前隐私政策版本；重大修改时 +1 */
    public static final int POLICY_VERSION = 1;

    private static final String PREF = "privacy_consent";
    private static final String KEY_AGREED = "agreed_version";

    private Privacy() {}

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREF, Context.MODE_PRIVATE);
    }

    public static boolean isAgreed(Context c) {
        return sp(c).getInt(KEY_AGREED, 0) >= POLICY_VERSION;
    }

    public static void agree(Context c) {
        sp(c).edit().putInt(KEY_AGREED, POLICY_VERSION).apply();
    }

    /** 撤回同意（诊断/测试用）：下次启动会重新弹出同意框。 */
    public static void reset(Context c) {
        sp(c).edit().remove(KEY_AGREED).apply();
    }

    /** 打开应用内完整隐私政策页。 */
    public static void openPolicy(Context c) {
        c.startActivity(new Intent(c, PrivacyActivity.class));
    }

    /**
     * 显示隐私政策同意弹窗。已同意则立刻回调 onAgreed。
     * 弹窗不可点外部/返回键取消；不同意则退出应用。
     */
    public static void showConsentDialog(final Activity a, final Runnable onAgreed) {
        if (a == null || a.isFinishing()) return;
        if (isAgreed(a)) {
            if (onAgreed != null) onAgreed.run();
            return;
        }
        final Dialog dlg = new Dialog(a);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dlg.setContentView(R.layout.dialog_privacy_consent);
        dlg.setCancelable(false);
        dlg.setCanceledOnTouchOutside(false);
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
            WindowManager.LayoutParams lp = dlg.getWindow().getAttributes();
            float density = a.getResources().getDisplayMetrics().density;
            int margin = (int) (24 * density);
            DisplayMetrics dm = a.getResources().getDisplayMetrics();
            lp.width = Math.min(dm.widthPixels - margin * 2, (int) (560 * density));
            lp.height = (int) (dm.heightPixels * 0.78f);
            lp.gravity = Gravity.CENTER;
            dlg.getWindow().setAttributes(lp);
        }
        View btnView = dlg.findViewById(R.id.btnPrivacyView);
        if (btnView != null) btnView.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                openPolicy(a);
            }
        });
        View btnAgree = dlg.findViewById(R.id.btnPrivacyAgree);
        if (btnAgree != null) btnAgree.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                agree(a);
                dlg.dismiss();
                if (onAgreed != null) onAgreed.run();
            }
        });
        View btnDisagree = dlg.findViewById(R.id.btnPrivacyDisagree);
        if (btnDisagree != null) btnDisagree.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                dlg.dismiss();
                a.finishAffinity();
            }
        });
        dlg.show();
    }
}
