package com.express.helper;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.CompoundButton;
import android.widget.TextView;
import android.widget.Toast;
import android.net.Uri;
import android.provider.Settings;

import java.util.ArrayList;
import java.util.List;

public class SettingsActivity extends Activity {

    private Spinner spApp;
    private EditText etDelay, etTopWait, etMaxScroll, etCommLen, etCommunities;
    private RadioGroup rgDateFilter;
    private RadioGroup rgAnimSpeed;
    private RadioGroup rgCaptureSpeed;
    private Switch swFloatBall;
    private TextView tvFloatHint;
    private TextView tvLearnStatus;
    private boolean learnRegistered = false;
    private final android.content.BroadcastReceiver learnReceiver = new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            boolean ok = intent.getBooleanExtra("ok", false);
            toast(ok ? "界面学习成功" : "界面学习失败，请重试");
            refreshLearnStatus();
        }
    };
    private List<String> pkgList = new ArrayList<>();

    @Override protected void onCreate(Bundle savedInstanceState) {
        Skin.apply(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        setTitle("设置");

        spApp = findViewById(R.id.spApp);
        // v1.81：关于与合规入口（版本/开发者/备案号/隐私政策）
        try {
            String ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            TextView tvAboutVersion = findViewById(R.id.tvAboutVersion);
            TextView tvAboutInfo = findViewById(R.id.tvAboutInfo);
            if (tvAboutVersion != null) {
                tvAboutVersion.setText("版本 v" + ver + " · 开发者：" + getString(R.string.developer_name));
            }
            if (tvAboutInfo != null) {
                tvAboutInfo.setText("APP 备案号：" + getString(R.string.filing_no)
                        + "\n联系邮箱：" + getString(R.string.contact_email));
            }
            View btnPrivacy = findViewById(R.id.btnPrivacyPolicy);
            if (btnPrivacy != null) btnPrivacy.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    startActivity(new Intent(SettingsActivity.this, PrivacyActivity.class));
                }
            });
        } catch (Exception ignored) {}
        etDelay = findViewById(R.id.etDelay);
        etTopWait = findViewById(R.id.etTopWait);
        etMaxScroll = findViewById(R.id.etMaxScroll);
        etCommLen = findViewById(R.id.etCommLen);
        rgDateFilter = findViewById(R.id.rgDateFilter);
        rgAnimSpeed = findViewById(R.id.rgAnimSpeed);
        rgCaptureSpeed = findViewById(R.id.rgCaptureSpeed);
        etCommunities = findViewById(R.id.etCommunities);

        loadAppList();
        etDelay.setText(Store.getPref(this, "delaySec", "3"));
        etTopWait.setText(Store.getPref(this, "topWaitMs", "1500"));
        etMaxScroll.setText(Store.getPref(this, "maxScroll", "60"));
        etCommLen.setText(Store.getPref(this, "commLen", "6"));
        // v1.10：日期筛选取代旧排除词，默认“仅今日”。
        String dateMode = Store.getPref(this, "dateFilter", "today");
        if ("all".equals(dateMode)) rgDateFilter.check(R.id.rbDateAll);
        else rgDateFilter.check(R.id.rbDateToday);
        // v1.43：日期筛选选择即落盘，不必点“保存设置”。
        // 旧版只有点保存才写，用户选了“全部”没保存时识别仍按“仅今日”，会把明日卡片全过滤成0户。
        rgDateFilter.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(RadioGroup group, int checkedId) {
                Store.setPref(SettingsActivity.this, "dateFilter",
                        checkedId == R.id.rbDateAll ? "all" : "today");
            }
        });

        // v1.38：勾选下移动画速率。选择即落盘，回到清单立刻生效，不必点“保存设置”。
        String animSpeed = Store.getPref(this, "checkAnimSpeed", "0.5");
        if ("1".equals(animSpeed)) rgAnimSpeed.check(R.id.rbAnimNormal);
        else if ("1.5".equals(animSpeed)) rgAnimSpeed.check(R.id.rbAnimFast);
        else if ("0.75".equals(animSpeed)) rgAnimSpeed.check(R.id.rbAnimMid);
        else rgAnimSpeed.check(R.id.rbAnimSlow);
        rgAnimSpeed.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(RadioGroup group, int checkedId) {
                Store.setPref(SettingsActivity.this, "checkAnimSpeed", speedValueOf(checkedId));
            }
        });

        // v1.47：识别滑速。选择即落盘，下次抓取生效；标准＝旧版行为。
        String capSpeed = Store.getPref(this, "captureSpeed", "normal");
        if ("fast".equals(capSpeed)) rgCaptureSpeed.check(R.id.rbCapFast);
        else if ("steady".equals(capSpeed)) rgCaptureSpeed.check(R.id.rbCapSteady);
        else rgCaptureSpeed.check(R.id.rbCapNormal);
        rgCaptureSpeed.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(RadioGroup group, int checkedId) {
                Store.setPref(SettingsActivity.this, "captureSpeed", captureSpeedValueOf(checkedId));
            }
        });

        // 小区关键字：每行一个小区，逗号后的都是该小区的别名
        StringBuilder rules = new StringBuilder();
        for (String line : Store.loadCommunityRules(this)) rules.append(line).append('\n');
        etCommunities.setText(rules.toString());
        // 外层是 ScrollView：手指在多行输入框上滑动时，优先让输入框自己滚动，
        // 只有滚到顶/底才把事件交回外层，避免整页跟着滑动导致无法编辑下面的行。
        etCommunities.setOnTouchListener(new View.OnTouchListener() {
            private float startY = 0;
            @Override public boolean onTouch(View v, MotionEvent event) {
                int action = event.getAction() & MotionEvent.ACTION_MASK;
                switch (action) {
                    case MotionEvent.ACTION_DOWN:
                        startY = event.getY();
                        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(true);
                        break;
                    case MotionEvent.ACTION_MOVE:
                        float dy = event.getY() - startY;
                        // 手指上滑=看下面的行(canScrollVertically(1))；下滑=看上面的行(-1)。
                        // 内容还有得滚就拦住外层；滚到顶/底则把事件交回外层滚动整页。
                        boolean canScroll = (dy < 0 && v.canScrollVertically(1))
                                || (dy > 0 && v.canScrollVertically(-1));
                        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(canScroll);
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (v.getParent() != null) v.getParent().requestDisallowInterceptTouchEvent(false);
                        break;
                }
                return false;
            }
        });

        // ⑤ 皮肤选择：切换前先把本页当前输入落盘，避免重建页面后丢失
        final RadioGroup rgSkin = findViewById(R.id.rgSkin);
        final int[] skinIds = {R.id.rbSkinFresh, R.id.rbSkinHyper, R.id.rbSkinDark};
        int skinIndex = Skin.current(this);
        if (skinIndex >= 0 && skinIndex < skinIds.length) rgSkin.check(skinIds[skinIndex]);
        rgSkin.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(RadioGroup group, int checkedId) {
                for (int i = 0; i < skinIds.length; i++) {
                    if (skinIds[i] != checkedId) continue;
                    if (i == Skin.current(SettingsActivity.this)) return;
                    save();
                    Skin.set(SettingsActivity.this, i);
                    recreate();
                    return;
                }
            }
        });

        // ⑥ 悬浮切换球：开关 + 悬浮窗权限引导
        swFloatBall = findViewById(R.id.swFloatBall);
        tvFloatHint = findViewById(R.id.tvFloatHint);
        refreshFloatUi(); // 内部会绑定开关监听
        // v1.83：双击悬浮球粘贴后是否自动搜索
        Switch swDoubleTapSearch = findViewById(R.id.swDoubleTapSearch);
        if (swDoubleTapSearch != null) {
            swDoubleTapSearch.setChecked("1".equals(
                    Store.getPref(this, FloatBall.PREF_DOUBLE_TAP_AUTO_SEARCH, "0")));
            swDoubleTapSearch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                @Override public void onCheckedChanged(CompoundButton b, boolean checked) {
                    Store.setPref(SettingsActivity.this, FloatBall.PREF_DOUBLE_TAP_AUTO_SEARCH,
                            checked ? "1" : "0");
                    toast(checked ? "已开启：双击悬浮球后自动搜索" : "已关闭：双击悬浮球只粘贴，需手动点搜索");
                }
            });
        }
        findViewById(R.id.btnFloatPerm).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (FloatBall.hasPermission(SettingsActivity.this)) {
                    toast("悬浮窗权限已开启");
                } else {
                    requestOverlayPermission();
                }
            }
        });

        // ⑧ 学习待取件界面（非强制）
        tvLearnStatus = findViewById(R.id.tvLearnStatus);
        refreshLearnStatus();
        findViewById(R.id.btnLearnUi).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startLearnUi(); }
        });
        findViewById(R.id.btnClearLearn).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!Store.hasUiTemplate(SettingsActivity.this)) {
                    toast("当前没有学习状态");
                    return;
                }
                Store.clearUiTemplate(SettingsActivity.this);
                refreshLearnStatus();
                toast("已清除学习状态，识别时不再校验页面");
            }
        });

        findViewById(R.id.btnSave).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { save(); }
        });
        findViewById(R.id.btnAccessibility).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
            }
        });
        findViewById(R.id.btnShowIntro).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                MainActivity.showIntro(SettingsActivity.this, true);
            }
        });
        findViewById(R.id.btnRaw).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(SettingsActivity.this, RawActivity.class));
            }
        });
        findViewById(R.id.btnClearGroupLearn).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (Store.countGroupLearning(SettingsActivity.this) == 0) {
                    toast("当前没有分组学习记录");
                    return;
                }
                new AlertDialog.Builder(SettingsActivity.this)
                        .setTitle("清空分组学习记录？")
                        .setMessage("清空后再次遇到这些客户需要重新手动移动，清单数据不受影响。")
                        .setPositiveButton("确认清空", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int which) {
                                Store.clearGroupLearning(SettingsActivity.this);
                                refreshGroupLearnStatus();
                                toast("已清空分组学习记录");
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
            }
        });
        findViewById(R.id.tvClearAll).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { clearAllConfirm(); }
        });
        refreshGroupLearnStatus();
    }

    /** v1.53：分组学习状态（跨天记忆人数）。 */
    private void refreshGroupLearnStatus() {
        TextView tv = (TextView) findViewById(R.id.tvGroupLearnStatus);
        if (tv == null) return;
        int n = Store.countGroupLearning(this);
        tv.setText(n == 0 ? "已学习 0 人 — 手动移动客户后会自动记住"
                : "已学习 " + n + " 人（清除全部数据不会删除这些记录）");
    }

    @Override protected void onResume() {
        super.onResume();
        // 从系统权限页返回后刷新开关状态；已授权且偏好为开则补发一次显示指令
        refreshFloatUi();
        registerLearnReceiver();
        refreshLearnStatus();
        refreshGroupLearnStatus();
        if (FloatBall.hasPermission(this)
                && "1".equals(Store.getPref(this, FloatBall.PREF_ON, "0"))) {
            sendFloatToggle();
        }
    }

    @Override protected void onDestroy() {
        try { if (learnRegistered) unregisterReceiver(learnReceiver); } catch (Exception ignored) {}
        super.onDestroy();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private void refreshFloatUi() {
        if (swFloatBall == null || tvFloatHint == null) return;
        boolean perm = FloatBall.hasPermission(this);
        boolean on = perm && "1".equals(Store.getPref(this, FloatBall.PREF_ON, "0"));
        swFloatBall.setOnCheckedChangeListener(null);
        swFloatBall.setChecked(on);
        swFloatBall.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton b, boolean checked) {
                if (checked && !FloatBall.hasPermission(SettingsActivity.this)) {
                    swFloatBall.setOnCheckedChangeListener(null);
                    swFloatBall.setChecked(false);
                    swFloatBall.setOnCheckedChangeListener(this);
                    toast("请先开启“显示在其他应用上层”权限");
                    requestOverlayPermission();
                    return;
                }
                Store.setPref(SettingsActivity.this, FloatBall.PREF_ON, checked ? "1" : "0");
                sendFloatToggle();
                refreshFloatUi();
            }
        });
        tvFloatHint.setText(perm
                ? "权限已就绪；需保持无障碍服务开启，悬浮球才能判断当前在哪个APP。"
                : "尚未授予悬浮窗权限，点下方按钮到系统设置里开启。");
    }

    private void sendFloatToggle() {
        sendBroadcast(new Intent(CaptureService.ACTION_TOGGLE_FLOAT).setPackage(getPackageName()));
    }

    // ---------- v1.45：学习待取件界面 ----------
    private void refreshLearnStatus() {
        if (tvLearnStatus == null) return;
        if (Store.hasUiTemplate(this)) {
            String at = Store.getPref(this, "uiTemplateAt", "");
            String when = "";
            try {
                long ms = Long.parseLong(at);
                when = new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
                        .format(new java.util.Date(ms));
            } catch (Exception ignored) {}
            tvLearnStatus.setText("已学习页面（" + when + "）。若换了页面样式，可重新学习。");
        } else {
            tvLearnStatus.setText("尚未学习。学习后才会校验页面；不学习也能正常识别。");
        }
    }

    private void startLearnUi() {
        if (!Store.isServiceEnabled(this)) {
            toast("请先开启无障碍权限");
            return;
        }
        String pkg = Store.getPref(this, "targetPackage", "");
        if (android.text.TextUtils.isEmpty(pkg)) {
            toast("请先在上方选择要读取的快递APP");
            return;
        }
        final Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch == null) {
            toast("找不到该APP，请重新选择");
            return;
        }
        // 提示用户先把页面切到待取件列表，再点按钮；点击后跳过去读屏学习。
        new AlertDialog.Builder(this)
                .setTitle("学习待取件界面")
                .setMessage("请确认快递APP当前停在“待取件”列表页面（能看到顶部搜索框和“待取件 / 已取件 / 已取件跟踪”选项卡）。\n\n点“跳转并学习”后会自动切到该APP，读一次屏幕并记住这个页面。")
                .setPositiveButton("跳转并学习", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        Store.requestLearn(SettingsActivity.this);
                        sendBroadcast(new Intent(CaptureService.ACTION_LEARN).setPackage(getPackageName()));
                        startActivity(launch);
                        toast("正在跳转，请保持在待取件列表页面…");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void registerLearnReceiver() {
        if (learnRegistered) return;
        try {
            IntentFilter f = new IntentFilter(CaptureService.ACTION_LEARN_DONE);
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                registerReceiver(learnReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(learnReceiver, f);
            }
            learnRegistered = true;
        } catch (Exception ignored) {}
    }

    private void requestOverlayPermission() {
        if (android.os.Build.VERSION.SDK_INT < 23) return;
        try {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            toast("无法打开权限设置，请到系统设置中手动开启");
        }
    }

    private void loadAppList() {
        PackageManager pm = getPackageManager();
        List<android.content.pm.ResolveInfo> apps = pm.queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
        List<String> labels = new ArrayList<>();
        pkgList = new ArrayList<>();
        String target = Store.getPref(this, "targetPackage", "");
        int selected = 0;
        for (int i = 0; i < apps.size(); i++) {
            android.content.pm.ResolveInfo ri = apps.get(i);
            String pkg = ri.activityInfo.packageName;
            String label = ri.loadLabel(pm).toString();
            // 让圆通“行者”排在最前，方便选择
            boolean isYto = pkg.toLowerCase().contains("yto") || label.contains("行者") || label.contains("圆通");
            if (isYto && selected == 0 && !pkg.equals(target)) {
                labels.add(0, "★ " + label);
                pkgList.add(0, pkg);
                // 原有条目后移一位
                continue;
            }
            labels.add(label);
            pkgList.add(pkg);
            if (pkg.equals(target)) selected = pkgList.size() - 1;
        }
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spApp.setAdapter(adapter);
        spApp.setSelection(selected);
    }

    /** 动画速率单选转成持久化值；越小越慢。 */
    private static String speedValueOf(int checkedId) {
        if (checkedId == R.id.rbAnimFast) return "1.5";
        if (checkedId == R.id.rbAnimNormal) return "1";
        if (checkedId == R.id.rbAnimMid) return "0.75";
        return "0.5";
    }

    /** v1.47：识别滑速单选转成持久化值；默认 normal＝旧版行为。 */
    private static String captureSpeedValueOf(int checkedId) {
        if (checkedId == R.id.rbCapFast) return "fast";
        if (checkedId == R.id.rbCapSteady) return "steady";
        return "normal";
    }

    private void save() {
        if (spApp.getSelectedItemPosition() < 0 || pkgList.isEmpty()) return;
        Store.setPref(this, "targetPackage", pkgList.get(spApp.getSelectedItemPosition()));
        Store.setPref(this, "delaySec", etDelay.getText().toString().trim());
        String topWait = etTopWait.getText().toString().trim();
        try { if (Long.parseLong(topWait) < 1000) topWait = "1000"; } catch (Exception ignored) {}
        Store.setPref(this, "topWaitMs", topWait);
        Store.setPref(this, "maxScroll", etMaxScroll.getText().toString().trim());
        Store.setPref(this, "commLen", etCommLen.getText().toString().trim());
        Store.setPref(this, "dateFilter",
                rgDateFilter.getCheckedRadioButtonId() == R.id.rbDateAll ? "all" : "today");
        Store.setPref(this, "checkAnimSpeed", speedValueOf(rgAnimSpeed.getCheckedRadioButtonId()));
        Store.setPref(this, "captureSpeed", captureSpeedValueOf(rgCaptureSpeed.getCheckedRadioButtonId()));
        String[] lines = etCommunities.getText().toString().split("\\n");
        List<String> rules = new ArrayList<String>();
        for (String line : lines) {
            String s = line.trim();
            if (s.length() > 0) rules.add(s);
        }
        Store.saveCommunityRules(this, rules);
        Toast.makeText(this, "已保存，下次“开始识别”按新关键字归类", Toast.LENGTH_SHORT).show();
    }

    private void clearAllConfirm() {
        new AlertDialog.Builder(this)
                .setTitle("确认清除全部数据？")
                .setMessage("将删除本机保存的全部取件清单，包括已勾选记录、备注和取件码，且无法恢复。设置和小区关键字会保留。")
                .setPositiveButton("确认清除", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        Store.clearAllCustomers(SettingsActivity.this);
                        Toast.makeText(SettingsActivity.this, "已清除全部清单数据", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

}
