package com.express.helper;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.MotionEvent;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioGroup;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.express.helper.voice.Theme;
import com.express.helper.voice.ThemeManager;

import java.util.ArrayList;
import java.util.List;

public class SettingsActivity extends Activity {

    /** 默认读取圆通“行者”。 */
    private static final String DEFAULT_TARGET_PACKAGE = "com.yto.receivesend";

    private Spinner spApp;
    private EditText etDelay, etTopWait, etMaxScroll, etCommLen, etCommunities;
    /** v2.01：设置分两栏（取件清单 / 语音打印），语音打印栏内容由 VoiceSettingsPanel 动态构建 */
    private LinearLayout panelSettingsList, panelSettingsVoice;
    private RadioGroup rgSettingsTab;
    private com.express.helper.voice.VoiceSettingsPanel voicePanel;
    private RadioGroup rgDateFilter;
    private Switch swFloatBall;
    private TextView tvFloatHint;
    /** v2.02：切换主题触发 recreate 前后，保留滚动位置与当前分栏 */
    private static int pendingScrollY = -1;
    /** v2.02：主题区块顶部相对 ScrollView 顶部的偏移（与滚动像素双保险，避免重建后回顶） */
    private static int pendingAnchorOffset = Integer.MIN_VALUE;
    private static boolean pendingVoiceTab = false;
    private static boolean pendingRestoreScroll = false;
    private android.widget.ScrollView settingsScroll;
    private View sectionTheme;
    private final List<String> pkgList = new ArrayList<>();
    private final List<String> appLabels = new ArrayList<>();

    @Override protected void onCreate(Bundle savedInstanceState) {
        Skin.apply(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        setTitle("设置");

        // v2.01：顶部两栏切换 —— 取件清单设置 / 语音打印设置
        rgSettingsTab = findViewById(R.id.rgSettingsTab);
        panelSettingsList = findViewById(R.id.panelSettingsList);
        panelSettingsVoice = findViewById(R.id.panelSettingsVoice);
        voicePanel = new com.express.helper.voice.VoiceSettingsPanel(this, panelSettingsVoice);
        boolean startVoiceTab = "voice".equals(getIntent().getStringExtra("tab"));
        if (pendingRestoreScroll) startVoiceTab = pendingVoiceTab;
        if (startVoiceTab) rgSettingsTab.check(R.id.rbSettingsVoice);
        applySettingsTab(startVoiceTab);
        rgSettingsTab.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(RadioGroup group, int checkedId) {
                applySettingsTab(checkedId == R.id.rbSettingsVoice);
            }
        });

        spApp = findViewById(R.id.spApp);
        // v1.81：关于与合规入口（版本/开发者/备案号/隐私政策）
        TextView tvAboutVersion = null;
        try {
            String ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            tvAboutVersion = findViewById(R.id.tvAboutVersion);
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

        // v1.97：应用内一键检查更新（启动时也已每天自动检查一次）
        View btnCheckUpdate = findViewById(R.id.btnCheckUpdate);
        if (btnCheckUpdate != null) {
            btnCheckUpdate.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    UpdateManager.checkForUpdate(SettingsActivity.this, true);
                }
            });
        }

        // v1.99：问题反馈（填写反馈并可选附带最近 5 天调试日志，免登录提交到开源仓库 Issue）
        View btnFeedback = findViewById(R.id.btnFeedback);
        if (btnFeedback != null) {
            btnFeedback.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    startActivity(new Intent(SettingsActivity.this, FeedbackActivity.class));
                }
            });
        }

        etDelay = findViewById(R.id.etDelay);
        etTopWait = findViewById(R.id.etTopWait);
        etMaxScroll = findViewById(R.id.etMaxScroll);
        etCommLen = findViewById(R.id.etCommLen);
        rgDateFilter = findViewById(R.id.rgDateFilter);
        etCommunities = findViewById(R.id.etCommunities);

        // 01 选择要读取的 APP：默认行者，选择后自动保存，无需点保存按钮
        loadAppList();

        // 02 识别参数：逐项自动保存（输入合法数字即落盘）
        etDelay.setText(Store.getPref(this, "delaySec", "3"));
        etTopWait.setText(Store.getPref(this, "topWaitMs", "1500"));
        etMaxScroll.setText(Store.getMaxScroll(this));
        etCommLen.setText(Store.getPref(this, "commLen", "6"));
        bindAutoSave(etDelay, "delaySec", false);
        bindAutoSave(etTopWait, "topWaitMs", true);
        bindAutoSave(etMaxScroll, "maxScroll", false);
        bindAutoSave(etCommLen, "commLen", false);

        // 日期筛选：选择即落盘
        String dateMode = Store.getPref(this, "dateFilter", "today");
        if ("all".equals(dateMode)) rgDateFilter.check(R.id.rbDateAll);
        else rgDateFilter.check(R.id.rbDateToday);
        rgDateFilter.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(RadioGroup group, int checkedId) {
                Store.setPref(SettingsActivity.this, "dateFilter",
                        checkedId == R.id.rbDateAll ? "all" : "today");
            }
        });

        // 03 小区关键字：保留独立保存按钮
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
        findViewById(R.id.btnSave).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { saveCommunityRules(); }
        });

        // 04 界面主题：紧凑色卡，点选即切换并自动保存
        bindThemeCards();
        // v2.02：主题切换重建页面后，等布局完成再把滚动位置恢复到原来那一屏
        settingsScroll = findViewById(R.id.settingsScroll);
        sectionTheme = findViewById(R.id.sectionTheme);
        restorePendingScroll();

        // 05 悬浮切换球
        swFloatBall = findViewById(R.id.swFloatBall);
        tvFloatHint = findViewById(R.id.tvFloatHint);
        refreshFloatUi();
        findViewById(R.id.btnFloatPerm).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (FloatBall.hasPermission(SettingsActivity.this)) {
                    toast("悬浮窗权限已开启");
                } else {
                    requestOverlayPermission();
                }
            }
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
        findViewById(R.id.btnShowGuide).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(SettingsActivity.this, GuideActivity.class));
            }
        });
        // v1.96：日志不再对用户展示（原「日志文件」入口已移除）；
        // 调试时长按本页版本号文字即可一键导出日志。
        if (tvAboutVersion != null) {
            tvAboutVersion.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) {
                    LogExporter.exportAll(SettingsActivity.this);
                    return true;
                }
            });
        }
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

    /** 输入框逐字符自动保存：只在内容为合法正整数时落盘，避免输入中途写入半截值。 */
    private void bindAutoSave(final EditText et, final String key, final boolean topWait) {
        et.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                String v = s.toString().trim();
                if (!v.matches("\\d{1,6}")) return;
                long n;
                try { n = Long.parseLong(v); } catch (Exception e) { return; }
                if (n <= 0) return;
                if (topWait && n < 1000) return;
                Store.setPref(SettingsActivity.this, key, String.valueOf(n));
            }
        });
    }

    /** 04 界面主题（v2.02）：6 张整块主题色卡（3 列 × 2 行），文字直接在色块里；选中态加描边 + ✓。 */
    private void bindThemeCards() {
        final int[] cardIds = {
                R.id.cardThemeFresh, R.id.cardThemeDark, R.id.cardThemeMint,
                R.id.cardThemeNight, R.id.cardThemeSakura, R.id.cardThemeOcean
        };
        final int[] tvIds = {
                R.id.tvThemeFresh, R.id.tvThemeDark, R.id.tvThemeMint,
                R.id.tvThemeNight, R.id.tvThemeSakura, R.id.tvThemeOcean
        };
        final String[] names = Skin.NAMES;
        int cur = Skin.current(this);
        float density = getResources().getDisplayMetrics().density;
        int ringColor = Skin.color(this, R.attr.textPrimary);
        int radius = Math.round(12 * density);
        int ringW = Math.max(2, Math.round(2.5f * density));
        for (int i = 0; i < cardIds.length; i++) {
            final int index = i;
            View card = findViewById(cardIds[i]);
            TextView label = findViewById(tvIds[i]);
            if (card == null || label == null) continue;
            Theme t = ThemeManager.INSTANCE.getALL().get(i);
            GradientDrawable bg = new GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    new int[]{t.getPrimary(), t.getAccent()});
            bg.setCornerRadius(radius);
            boolean selected = (i == cur);
            if (selected) {
                bg.setStroke(ringW, ringColor);
                card.setElevation(3 * density);
            } else {
                card.setElevation(0f);
            }
            card.setBackground(bg);
            label.setTextColor(t.getOnPrimary());
            String name = i < names.length ? names[i] : t.getName();
            label.setText(selected ? name + " ✓" : name);
            card.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    if (index == Skin.current(SettingsActivity.this)) return;
                    // v2.02：切换主题需 recreate，重建前记下滚动位置与所在分栏，重建后恢复，
                    // 避免每点一次色卡整页跳回顶部。
                    pendingScrollY = settingsScroll != null ? settingsScroll.getScrollY() : 0;
                    pendingAnchorOffset = (sectionTheme != null && settingsScroll != null)
                            ? (sectionTheme.getTop() - settingsScroll.getScrollY())
                            : Integer.MIN_VALUE;
                    pendingVoiceTab = rgSettingsTab != null
                            && rgSettingsTab.getCheckedRadioButtonId() == R.id.rbSettingsVoice;
                    pendingRestoreScroll = true;
                    v.clearFocus();
                    Skin.set(SettingsActivity.this, index);
                    recreate();
                }
            });
        }
    }

    /** v2.02：主题切换 recreate 后恢复滚动位置（像素 + 主题区锚点双保险，布局后 900ms 内多次校准）。 */
    private void restorePendingScroll() {
        if (!pendingRestoreScroll || settingsScroll == null) return;
        pendingRestoreScroll = false;
        final int pixelTarget = Math.max(0, pendingScrollY);
        final int anchorOffset = pendingAnchorOffset;
        final int anchorId = (sectionTheme != null && anchorOffset != Integer.MIN_VALUE)
                ? R.id.sectionTheme : -1;
        pendingScrollY = -1;
        pendingAnchorOffset = Integer.MIN_VALUE;
        if (pixelTarget <= 0 && anchorId == -1) return;
        final long deadline = android.os.SystemClock.uptimeMillis() + 900;
        settingsScroll.getViewTreeObserver().addOnGlobalLayoutListener(
                new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
            @Override public void onGlobalLayout() {
                if (settingsScroll.getHeight() > 0) scrollSettingsTo(pixelTarget, anchorId, anchorOffset);
                if (android.os.SystemClock.uptimeMillis() >= deadline) {
                    try { settingsScroll.getViewTreeObserver().removeOnGlobalLayoutListener(this); } catch (Exception ignored) {}
                }
            }
        });
        long[] delays = {0, 50, 120, 250, 500, 800};
        for (long d : delays) {
            settingsScroll.postDelayed(new Runnable() {
                @Override public void run() { scrollSettingsTo(pixelTarget, anchorId, anchorOffset); }
            }, d);
        }
    }

    /** 布局完成后按锚点（或像素兜底）裁剪并滚动到原位置。 */
    private void scrollSettingsTo(int pixelTarget, int anchorId, int anchorOffset) {
        if (settingsScroll == null || settingsScroll.getChildCount() == 0
                || settingsScroll.getHeight() <= 0) return;
        int y = pixelTarget;
        if (anchorId != -1) {
            View anchor = findViewById(anchorId);
            // 布局完成前 getTop() 还是 0，必须等它测出来再用锚点计算
            if (anchor != null && anchor.getTop() > 0) {
                y = Math.max(0, anchor.getTop() - anchorOffset);
            }
        }
        int contentH = settingsScroll.getChildAt(0).getHeight();
        int maxY = Math.max(0, contentH - settingsScroll.getHeight()
                + settingsScroll.getPaddingTop() + settingsScroll.getPaddingBottom());
        settingsScroll.scrollTo(0, Math.min(Math.max(0, y), maxY));
    }

    /** 分组学习状态（跨天记忆人数）。 */
    private void refreshGroupLearnStatus() {
        TextView tv = findViewById(R.id.tvGroupLearnStatus);
        if (tv == null) return;
        int n = Store.countGroupLearning(this);
        tv.setText(n == 0 ? "已学习 0 人 — 手动移动客户后会自动记住"
                : "已学习 " + n + " 人（清除全部数据不会删除这些记录）");
    }

    private void applySettingsTab(boolean voice) {
        if (panelSettingsList != null) panelSettingsList.setVisibility(voice ? View.GONE : View.VISIBLE);
        if (panelSettingsVoice != null) panelSettingsVoice.setVisibility(voice ? View.VISIBLE : View.GONE);
        if (voice && voicePanel != null) voicePanel.onShown();
    }

    @Override protected void onResume() {
        super.onResume();
        if (voicePanel != null) voicePanel.refresh();
        // 从系统权限页返回后刷新开关状态；已授权且偏好为开则补发一次显示指令
        refreshFloatUi();
        refreshGroupLearnStatus();
        // v1.97：从「安装未知应用」授权页返回后自动继续安装已下载的新版本
        UpdateManager.promptInstallIfReady(this);
        if (FloatBall.hasPermission(this)
                && "1".equals(Store.getPref(this, FloatBall.PREF_ON, "0"))) {
            sendFloatToggle();
        }
    }

    @Override protected void onDestroy() {
        if (voicePanel != null) voicePanel.release();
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

    private void requestOverlayPermission() {
        if (android.os.Build.VERSION.SDK_INT < 23) return;
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            toast("无法打开权限设置，请到系统设置中手动开启");
        }
    }

    /** 加载应用列表：行者（默认目标包）排最前；默认选中行者，选择后自动保存。 */
    private void loadAppList() {
        PackageManager pm = getPackageManager();
        List<android.content.pm.ResolveInfo> apps = pm.queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
        List<String> ytoLabels = new ArrayList<>();
        List<String> ytoPkgs = new ArrayList<>();
        List<String> otherLabels = new ArrayList<>();
        List<String> otherPkgs = new ArrayList<>();
        for (android.content.pm.ResolveInfo ri : apps) {
            String pkg = ri.activityInfo.packageName;
            String label = ri.loadLabel(pm).toString();
            boolean isYto = pkg.equalsIgnoreCase(DEFAULT_TARGET_PACKAGE)
                    || pkg.toLowerCase().contains("yto")
                    || label.contains("行者") || label.contains("圆通");
            if (isYto) { ytoLabels.add(label); ytoPkgs.add(pkg); }
            else { otherLabels.add(label); otherPkgs.add(pkg); }
        }
        // 目标包（行者）置顶，其余行者/圆通应用紧随，其后是其他应用
        appLabels.clear();
        pkgList.clear();
        int defaultIdx = ytoPkgs.indexOf(DEFAULT_TARGET_PACKAGE);
        boolean defaultAdded = false;
        for (int i = 0; i < ytoPkgs.size(); i++) {
            String pkg = ytoPkgs.get(i);
            String label = ytoLabels.get(i);
            if (pkg.equalsIgnoreCase(DEFAULT_TARGET_PACKAGE)) {
                appLabels.add("★ " + label);
                pkgList.add(pkg);
                defaultAdded = true;
            }
        }
        if (!defaultAdded) {
            for (int i = 0; i < ytoPkgs.size(); i++) {
                appLabels.add("★ " + ytoLabels.get(i));
                pkgList.add(ytoPkgs.get(i));
            }
        } else {
            for (int i = 0; i < ytoPkgs.size(); i++) {
                if (i == defaultIdx) continue;
                appLabels.add("★ " + ytoLabels.get(i));
                pkgList.add(ytoPkgs.get(i));
            }
        }
        appLabels.addAll(otherLabels);
        pkgList.addAll(otherPkgs);

        String target = Store.getPref(this, "targetPackage", "");
        int selected = indexOfPkg(pkgList, target);
        if (selected < 0) {
            selected = indexOfPkg(pkgList, DEFAULT_TARGET_PACKAGE);
        }
        if (selected < 0) selected = 0;
        if (!pkgList.isEmpty()) {
            String chosen = pkgList.get(selected);
            if (!chosen.equals(target)) {
                Store.setPref(this, "targetPackage", chosen);
            }
        }

        ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_spinner_item, appLabels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spApp.setAdapter(adapter);
        if (!pkgList.isEmpty()) spApp.setSelection(selected, false);
        spApp.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position < 0 || position >= pkgList.size()) return;
                String pkg = pkgList.get(position);
                String old = Store.getPref(SettingsActivity.this, "targetPackage", "");
                if (pkg.equals(old)) return;
                Store.setPref(SettingsActivity.this, "targetPackage", pkg);
                toast("已切换为：" + appLabels.get(position) + "（已保存）");
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
    }

    private static int indexOfPkg(List<String> list, String value) {
        if (value == null || value.isEmpty()) return -1;
        for (int i = 0; i < list.size(); i++) {
            if (value.equalsIgnoreCase(list.get(i))) return i;
        }
        return -1;
    }

    /** 只保存小区关键字；其他设置均已自动保存。 */
    private void saveCommunityRules() {
        String[] lines = etCommunities.getText().toString().split("\\n");
        List<String> rules = new ArrayList<>();
        for (String line : lines) {
            String s = line.trim();
            if (s.length() > 0) rules.add(s);
        }
        Store.saveCommunityRules(this, rules);
        Toast.makeText(this, "已保存小区关键字，下次“扫描清单”按新关键字归类", Toast.LENGTH_SHORT).show();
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
