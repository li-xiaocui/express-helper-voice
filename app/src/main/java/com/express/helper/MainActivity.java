package com.express.helper;

import android.view.animation.DecelerateInterpolator;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.app.ExpandableListActivity;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableString;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.method.LinkMovementMethod;
import android.text.style.ClickableSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.BaseExpandableListAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ExpandableListView;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.Switch;
import android.widget.CompoundButton;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends ExpandableListActivity {

    private List<String> groups = new ArrayList<>();
    private LinkedHashMap<String, List<Customer>> children = new LinkedHashMap<>();
    private List<Customer> allCustomers = new ArrayList<>();
    private MyAdapter adapter;
    private TextView tvStatus;
    private TextView tvSubtitle;
    private TextView tvCommunitySummary;
    private HorizontalScrollView hsCommunitySummary;
    /** v2.08：信息卡内小区名行的分隔线、空清单引导卡 */
    private View communityDivider;
    private View emptyState;
    private View btnEmptyGuide;
    /** v2.08：今日历史件数缓存，避免每次勾选都重读 history.json */
    private int cachedHistoryItems = -1;
    /** v2.08：customers.json 时间戳签名，用于 onResume 按需刷新 */
    private long lastCustomersStamp = Long.MIN_VALUE;

    /** 当前已应用的皮肤；设置页切换后返回时据此重建页面。 */
    private String appliedSkinId = null;

    /** v2.02：主题切换导致 recreate 前后，保留清单列表的滚动位置与展开的小区（避免回到顶部）。 */
    private static boolean pendingListRestore = false;
    private static int pendingListPos = -1;
    private static int pendingListTop = 0;
    private static final java.util.ArrayList<String> pendingExpandedGroups = new java.util.ArrayList<>();

    // v1.37：勾选后的过渡节奏：先变灰 → 再画删除线 → 最后平滑下移。
    // 总时长约 0.7 秒，避免一点勾选就瞬间跳到底部，用户更容易确认自己点中了。
    private final Handler animHandler = new Handler(Looper.getMainLooper());
    private boolean checkAnimating = false;
    private View animatingRow = null;
    /** v1.58：勾选行下移时，中间被挤掉一行位置的可见行同步上移补位。 */
    private final List<View> fillingRows = new ArrayList<View>();
    private int animToken = 0;
    private static final long STRIKE_DELAY = 170L;
    private static final long MOVE_DELAY = 340L;
    /** v1.38：基准下移时长；实际时长按设置里的速率换算，默认 0.5×（比 v1.37 再慢一半）。 */
    private static final long BASE_MOVE_DURATION = 360L;
    /** 勾选后下移动画固定按 1.5× 快速节奏（设置项已移除，默认更快）。 */
    private static final float FIXED_ANIM_SPEED = 1.5f;

    /** 勾选后下移动画的实际时长：固定快速档，约 240ms。 */
    private long moveDurationMs() {
        return Math.max(120L, (long) (BASE_MOVE_DURATION / FIXED_ANIM_SPEED));
    }

    // v1.19：倒计时前台轮询。只在本 Activity 可见时运行，退后台立即停止，不耗电。
    private final Handler countdownHandler = new Handler(Looper.getMainLooper());
    private boolean countdownRunning = false;
    private static final long SEC = 1000L;
    private static final long MIN = 60L * SEC;
    private static final long HOUR = 60L * MIN;
    private static final long DAY = 24L * HOUR;

    /** v1.96：取件倒计时改为常开（顶部开关已移除）。 */
    private boolean countdownEnabled() {
        return true;
    }

    /**
     * 剩余时间下的刷新间隔：
     *   >2h → 10分钟；1~2h → 3分钟；30分~1h → 1分钟；<30分 → 5秒。
     */
    private static long refreshInterval(long remain) {
        if (remain > 2L * HOUR) return 10L * MIN;
        if (remain > HOUR) return 3L * MIN;
        if (remain > 30L * MIN) return MIN;
        if (remain > 0) return 5L * SEC;
        return MIN; // 已超时无需频繁刷新
    }

    /**
     * 倒计时五级颜色全部取自当前皮肤的主题属性，所以四套皮肤都保留
     * 绿 → 橙 → 橙红 → 红 → 深红 的紧急度分级；深色皮肤用提亮版保证可读。
     */
    private int countdownColor(long remain) {
        if (remain <= 0) return Skin.color(this, R.attr.cdOverdue);
        if (remain > 2L * HOUR) return Skin.color(this, R.attr.cdSafe);
        if (remain > HOUR) return Skin.color(this, R.attr.cdOrange);
        if (remain > 30L * MIN) return Skin.color(this, R.attr.cdOrangeRed);
        return Skin.color(this, R.attr.cdRed);
    }

    /** 格式化到分钟：超过1天显示“X天Y时”，否则“X时Y分”或“Y分”。 */
    private static String countdownText(long remain) {
        if (remain <= 0) return "已超时";
        if (remain >= DAY) {
            long d = remain / DAY;
            long h = (remain % DAY) / HOUR;
            return d + "天" + (h > 0 ? h + "时" : "");
        }
        if (remain >= HOUR) {
            long h = remain / HOUR;
            long m = (remain % HOUR) / MIN;
            return h + "时" + (m > 0 ? m + "分" : "");
        }
        long m = remain / MIN;
        return m + "分";
    }

    private final BroadcastReceiver doneReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            if (CaptureService.ACTION_WRONG_PAGE.equals(intent.getAction())) {
                showWrongPageDialog();
                return;
            }
            reload();
        }
    };

    /** v1.45：页面不匹配提示——不在学习过的待取件列表，停止识别。 */
    private long lastWrongPageMs = 0;
    private void showWrongPageDialog() {
        if (isFinishing() || isDestroyed()) return;
        // 拉回前台的 extra 与广播两条路径都会触发，2秒内只弹一次
        long now = System.currentTimeMillis();
        if (now - lastWrongPageMs < 2000) return;
        lastWrongPageMs = now;
        try {
            new AlertDialog.Builder(this)
                    .setTitle("未识别到正确的页面")
                    .setMessage("当前不是学习过的“待取件”列表页面，已停止识别，没有滑动屏幕。\n\n请先在快递APP里切换到待取件列表页面，再回到本软件点“扫描清单”。")
                    .setPositiveButton("知道了", null)
                    .show();
        } catch (Exception e) {
            Store.log(this, "页面提示弹窗异常（已忽略）: " + e.getMessage());
        }
    }

    /**
     * v1.11：状态栏同时显示“客户数”和“件数合计”。
     * 行者的“待取件 57”是件数，清单按姓名+房号去重后是“客户数”（如 39 位），
     * 每个客户的 ×N 件加起来才是件数合计，两者口径不同但都对，避免误以为漏识别。
     */
    private int totalItems() {
        int sum = 0;
        for (Customer x : allCustomers) sum += Math.max(1, x.count);
        return sum;
    }

    private String statusText() {
        int warn = 0;
        for (Customer x : allCustomers) if (x.vanished && !x.done) warn++;
        String s = "共 " + groups.size() + " 个小区 / " + allCustomers.size()
                + " 位客户 · " + totalItems() + " 件";
        if (warn > 0) s += " · 淡黄 " + warn + " 条待核";
        return s;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        appliedSkinId = Skin.currentId(this);
        Skin.apply(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvStatus = findViewById(R.id.tvStatus);
        tvCommunitySummary = findViewById(R.id.tvCommunitySummary);
        hsCommunitySummary = findViewById(R.id.hsCommunitySummary);
        communityDivider = findViewById(R.id.communityDivider);
        emptyState = findViewById(R.id.emptyState);
        btnEmptyGuide = findViewById(R.id.btnEmptyGuide);
        if (tvCommunitySummary != null) {
            // 小区名为可点击文本：点击后展开对应分组并滚动到该小区
            tvCommunitySummary.setMovementMethod(LinkMovementMethod.getInstance());
            tvCommunitySummary.setHighlightColor(Color.TRANSPARENT);
        }
        // 首页标题右侧显示版本号（小字），标题下方显示今日已取数量（由 reload 刷新）。
        tvSubtitle = findViewById(R.id.tvSubtitle);
        TextView tvVersion = findViewById(R.id.tvVersion);
        if (tvVersion != null) {
            String ver = "";
            try {
                ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            } catch (Exception ignored) {}
            if (!TextUtils.isEmpty(ver)) {
                tvVersion.setText("v" + ver);
            }
        }
        View btnStart = findViewById(R.id.btnStart);
        View btnHistory = findViewById(R.id.btnHistory);
        View btnSettings = findViewById(R.id.btnSettings);
        View btnClear = findViewById(R.id.btnClearDone);
        View btnRaw = findViewById(R.id.btnRaw);
        // v2.08：统一的按下缩放反馈；返回 false 不消费事件，点击/长按逻辑不受影响
        applyPressScale(btnStart);
        applyPressScale(btnRaw);
        applyPressScale(btnHistory);
        applyPressScale(btnSettings);
        applyPressScale(btnClear);
        applyPressScale(btnEmptyGuide);

        adapter = new MyAdapter();
        setListAdapter(adapter);
        getExpandableListView().setGroupIndicator(null);
        expandAllGroups();

        btnStart.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { startRecognize(); }
        });
        btnHistory.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, HistoryActivity.class));
            }
        });
        btnSettings.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, SettingsActivity.class));
            }
        });
        // v2.01：首页「语音打印」大按钮只作为开关：点一下开启/停止语音监听；
        // 语音引擎、模型与目标App等配置统一在「设置 → 语音打印」里。长按打开语音打印设置。
        btnRaw.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (!Privacy.isAgreed(MainActivity.this)) return;
                com.express.helper.voice.VoiceQuickToggle.toggle(MainActivity.this);
                refreshVoiceTile();
                animHandler.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (!isFinishing() && !isDestroyed()) refreshVoiceTile();
                    }
                }, 650);
            }
        });
        btnRaw.setOnLongClickListener(new View.OnLongClickListener() {
            @Override public boolean onLongClick(View v) {
                Intent i = new Intent(MainActivity.this, SettingsActivity.class);
                i.putExtra("tab", "voice");
                startActivity(i);
                return true;
            }
        });
        refreshVoiceTile();
        btnClear.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { clearDone(); }
        });
        // v2.08：空清单时给一条明确的上手路径
        if (btnEmptyGuide != null) {
            btnEmptyGuide.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    try { startActivity(new Intent(MainActivity.this, GuideActivity.class)); }
                    catch (Exception ignored) {}
                }
            });
        }

        // v1.96：日志不再对用户展示；调试时长按首页标题「取件助手」一键导出
        // 最近 5 天的扫描清单日志 + 语音打印日志（合并为一个 txt 存到「下载」）。
        View tvTitle = findViewById(R.id.tvTitle);
        if (tvTitle != null) {
            tvTitle.setOnLongClickListener(new View.OnLongClickListener() {
                @Override public boolean onLongClick(View v) {
                    LogExporter.exportAll(MainActivity.this);
                    return true;
                }
            });
        }

        // v1.81：首次启动（含从旧版升级后首次启动）先征得隐私政策同意，
        // 同意前不加载本地清单、不弹无障碍等权限提示。
        if (!Privacy.isAgreed(this)) {
            Privacy.showConsentDialog(this, new Runnable() {
                @Override public void run() { loadAfterConsent(); }
            });
            return;
        }
        loadAfterConsent();
    }

    /** v1.81：隐私政策同意后（或已同意用户）才加载清单与引导弹窗。 */
    private static final int REQ_FEATURE_GUIDE = 1001;

    private void loadAfterConsent() {
        registerDone();
        reload();
        // v1.93：安装后首次打开先展示图文功能导览（隐私政策之后），当天不再叠每日文字说明。
        // v1.94：启动时不再自动弹“需要先开启无障碍权限”，统一在点“扫描清单”时检测。
        if (!"1".equals(Store.getPref(this, "featureGuideShown", "0"))) {
            introDialogShowing = true;
            try {
                startActivityForResult(new Intent(this, GuideActivity.class), REQ_FEATURE_GUIDE);
            } catch (Exception e) {
                introDialogShowing = false;
                Store.log(this, "打开功能导览失败: " + e.getMessage());
            }
            if (countdownEnabled()) startCountdown();
            return;
        }
        showIntro(this, false);
        if (countdownEnabled()) startCountdown();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (com.express.helper.voice.VoiceQuickToggle.onActivityResult(this, requestCode, resultCode, data)) {
            refreshVoiceTile();
            return;
        }
        if (requestCode == REQ_FEATURE_GUIDE) {
            // 导览结束（无障碍提示改为在点“扫描清单”时按需弹出，返回时不再主动弹窗）
            introDialogShowing = false;
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (com.express.helper.voice.VoiceQuickToggle.onRequestPermissionsResult(this, requestCode, grantResults)) {
            refreshVoiceTile();
        }
    }

    /** 每天首次启动弹出说明；永久关闭后直到卸载重装才再弹；force=true 为设置页手动查看。 */
    public static void showIntro(final Activity a, boolean force) {
        if (a == null || a.isFinishing()) return;
        introDialogShowing = false;
        String today = new java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.CHINA)
                .format(new java.util.Date());
        if (!force) {
            if ("1".equals(Store.getPref(a, "introDisabled", "0"))) return;
            if (today.equals(Store.getPref(a, "introShownDay", ""))) return;
        }
        final String shownDay = today;

        final View box = a.getLayoutInflater().inflate(R.layout.dialog_intro, null);
        final CheckBox cb = (CheckBox) box.findViewById(R.id.cbIntroDisable);
        final Dialog dlg = new Dialog(a);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dlg.setContentView(box);
        dlg.setCancelable(false);
        dlg.setCanceledOnTouchOutside(false);
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
            WindowManager.LayoutParams lp = dlg.getWindow().getAttributes();
            float density = a.getResources().getDisplayMetrics().density;
            int margin = (int) (24 * density);
            lp.width = Math.min(a.getResources().getDisplayMetrics().widthPixels - margin * 2,
                    (int) (560 * density));
            lp.height = (int) (a.getResources().getDisplayMetrics().heightPixels * 0.82f);
            lp.gravity = Gravity.CENTER;
            dlg.getWindow().setAttributes(lp);
        }
        box.findViewById(R.id.btnIntroKnow).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (cb.isChecked()) Store.setPref(a, "introDisabled", "1");
                Store.setPref(a, "introShownDay", shownDay);
                introDialogShowing = false;
                dlg.dismiss();
            }
        });
        introDialogShowing = true;
        dlg.show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 设置页切换皮肤后返回，重建当前页让 ?attr 颜色全部按新主题解析
        if (!Skin.currentId(this).equals(appliedSkinId)) {
            saveListStateForThemeRecreate();
            recreate();
            return;
        }
        // v1.81：未同意隐私政策前不加载清单、不申请权限
        if (!Privacy.isAgreed(this)) return;
        registerDone();
        // v2.08：历史页可能清空/删除过记录，回到首页重算一次历史件数；
        // 清单文件没变时不再全量重载，避免每次前后台切换都读 JSON + 全表刷新。
        invalidateHistoryCache();
        if (customersStamp() != lastCustomersStamp) reload();
        else updateTakenToday();
        restoreListStateAfterThemeRecreate();
        refreshVoiceTile();
        // v1.97：若更新包已下载且安装权限已授予，返回前台后自动继续调起系统安装器；
        // 并每天自动静默检查一次新版本（发现新版才弹窗，失败不打扰）。
        UpdateManager.promptInstallIfReady(this);
        if (!introDialogShowing) UpdateManager.autoCheck(this);
        // v1.94：不在启动/每次 onResume 自动弹“需要先开启无障碍权限”——
        // 统一改为点“扫描清单”时检测：未开启则弹说明弹窗（点击“去开启”即关闭并跳转设置）。
        if (countdownEnabled()) startCountdown();
        // v1.45：页面校验失败后服务会把本页拉回前台，这里弹"页面不对"提示。
        Intent in = getIntent();
        if (in != null && in.getBooleanExtra("show_wrong_page", false)) {
            in.putExtra("show_wrong_page", false); // 消费一次，避免旋转重建后重复弹
            animHandler.postDelayed(new Runnable() {
                @Override public void run() { showWrongPageDialog(); }
            }, 300);
        }
    }

    /** v1.54：说明弹窗显示期间先不弹权限提示，避免两个弹窗叠在一起。 */
    private static boolean introDialogShowing = false;
    /** v1.94：当前正在显示的无障碍权限弹窗，防止重复叠加。 */
    private AlertDialog accessibilityDialog;

    void checkAccessibility() {
        if (introDialogShowing) return;
        if (Store.isServiceEnabled(this)) return;
        // v1.24：频繁前后台切换时，onResume 可能在 Activity 正在结束时才回调；
        // 此时 show() 会抛 BadTokenException 直接把 App 弄崩（设置页显示“无法运行”）。
        if (isFinishing() || isDestroyed()) return;
        if (accessibilityDialog != null && accessibilityDialog.isShowing()) return;
        try {
            accessibilityDialog = new AlertDialog.Builder(this)
                    .setTitle("需要先开启无障碍权限")
                    .setMessage("软件要靠这个权限读取圆通“行者”APP的屏幕并自动上滑。请在接下来的系统设置里找到“取件助手”，把它打开。\n\n这是本地功能，不会上传任何数据。")
                    .setPositiveButton("去开启", new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface d, int which) {
                            // v1.94：点击后立即关闭弹窗，从系统设置返回时不再残留/重复弹出
                            d.dismiss();
                            startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
                        }
                    })
                    .setNegativeButton("稍后", null)
                    .show();
        } catch (Exception e) {
            Store.log(this, "权限提示弹窗异常（已忽略）: " + e.getMessage());
        }
    }

    private void startRecognize() {
        String pkg = Store.getPref(this, "targetPackage", "");
        if (TextUtils.isEmpty(pkg)) {
            Toast.makeText(this, "请先在“设置”里选择圆通“行者”APP", Toast.LENGTH_LONG).show();
            startActivity(new Intent(this, SettingsActivity.class));
            return;
        }
        if (!Store.isServiceEnabled(this)) {
            // v1.94：点“扫描清单”时再检查无障碍；未开启则弹出可跳转设置的说明弹窗
            checkAccessibility();
            return;
        }
        final Intent launch = getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch == null) {
            Toast.makeText(this, "找不到该APP，请在设置里重新选择", Toast.LENGTH_LONG).show();
            return;
        }
        // v1.44：取消跳转前的手动置顶提示弹窗，点“扫描清单”直接跳转，
        // 减少一次点击。下拉刷新仍会保留，置顶由用户自行决定是否需要。
        doLaunchAndCapture(launch);
    }

    /** 真正发出抓取指令并跳转到行者。 */
    private void doLaunchAndCapture(Intent launch) {
        // 通知服务：写持久化请求标志 + 双路广播（动态接收器 + 静态接收器）
        // 这样即使无障碍服务的接收器还没注册/广播丢失，服务也能靠事件兜底补触发。
        // v1.35：不再清空日志。按日日志要保留最近 5 天供追溯，
        // 每次抓取只追加一条分隔行，旧日志由 Store 按日期自动清理。
        Store.log(this, "===== 新一轮识别开始 =====");
        Store.log(this, "点击扫描清单：已写入请求标志");
        Store.requestCapture(this);
        sendBroadcast(new Intent(CaptureService.ACTION_START).setPackage(getPackageName()));
        sendBroadcast(new Intent(CaptureService.ACTION_START)
                .setComponent(new ComponentName(this, StartReceiver.class)));
        startActivity(launch);
        tvStatus.setText("已发送抓取指令，正在等待服务响应…");
    }

    /** v2.01：根据语音监听是否在运行，刷新首页「语音打印」方形按钮的选中态与文案。 */
    private void refreshVoiceTile() {
        View tile = findViewById(R.id.btnRaw);
        if (tile == null) return;
        boolean running = com.express.helper.voice.VoiceQuickToggle.isRunning(this);
        tile.setSelected(running);
        int onPrimary = Skin.color(this, R.attr.onPrimary);
        int accent = Skin.color(this, R.attr.accent);
        int muted = Skin.color(this, R.attr.textMuted);
        int fg = running ? onPrimary : accent;
        ImageView icon = findViewById(R.id.ivVoiceIcon);
        TextView title = findViewById(R.id.tvVoiceTitle);
        TextView state = findViewById(R.id.tvVoiceState);
        View halo = findViewById(R.id.haloVoice);
        // v2.08：按钮变橙色渐变后，图标底换成半透明白，保证白图标仍有对比
        if (halo != null) halo.setBackgroundResource(
                running ? R.drawable.bg_icon_halo_on : R.drawable.bg_icon_halo);
        if (icon != null) icon.setColorFilter(fg);
        if (title != null) title.setTextColor(fg);
        if (state != null) {
            state.setText(running ? "监听中 · 点按停止" : "已关闭 · 点按开启");
            state.setTextColor(running ? onPrimary : muted);
        }
    }

    private void clearDone() {
        List<Customer> keep = new ArrayList<>();
        List<Customer> taken = new ArrayList<>();
        for (Customer x : allCustomers) {
            if (x.done) taken.add(x); else keep.add(x);
        }
        if (taken.isEmpty()) {
            Toast.makeText(this, "还没有勾选的记录", Toast.LENGTH_SHORT).show();
            return;
        }
        // v1.29：清掉的货必须留档——它们已经取走，是用户查“这户取件码是多少”的依据。
        // 按原始小区分组保存，历史页会按小区归类显示。
        Store.appendHistory(this, taken, "done");
        invalidateHistoryCache(); // v2.08：历史变化后「今日已取」要用新缓存重算
        Store.saveCustomers(this, keep);
        reload();
        Toast.makeText(this, "已取走 " + taken.size() + " 户，已存入历史", Toast.LENGTH_SHORT).show();
    }

    /** v2.02：记录当前列表首行位置与已展开的小区，供主题切换重建后恢复。 */
    private void saveListStateForThemeRecreate() {
        pendingListRestore = false;
        pendingListPos = -1;
        pendingExpandedGroups.clear();
        try {
            ExpandableListView lv = getExpandableListView();
            if (lv == null || adapter == null || groups.isEmpty()) return;
            pendingListPos = lv.getFirstVisiblePosition();
            View first = lv.getChildAt(0);
            pendingListTop = first == null ? 0 : first.getTop();
            for (int i = 0; i < groups.size(); i++) {
                if (lv.isGroupExpanded(i)) pendingExpandedGroups.add(groups.get(i));
            }
            pendingListRestore = true;
        } catch (Exception ignored) {}
    }

    /** v2.02：主题切换重建后恢复列表展开的小区与滚动位置（布局完成后多次校准）。 */
    private void restoreListStateAfterThemeRecreate() {
        if (!pendingListRestore) return;
        pendingListRestore = false;
        final ExpandableListView lv = getExpandableListView();
        if (lv == null || groups.isEmpty()) {
            pendingListPos = -1;
            pendingExpandedGroups.clear();
            return;
        }
        for (int i = 0; i < groups.size(); i++) {
            if (pendingExpandedGroups.contains(groups.get(i))) {
                try { lv.expandGroup(i); } catch (Exception ignored) {}
            }
        }
        pendingExpandedGroups.clear();
        final int pos = pendingListPos;
        final int top = pendingListTop;
        pendingListPos = -1;
        if (pos <= 0) return;
        final Runnable force = new Runnable() {
            @Override public void run() {
                try {
                    if (adapter != null && lv.getAdapter() != null) lv.setSelectionFromTop(pos, top);
                } catch (Exception ignored) {}
            }
        };
        lv.post(force);
        long[] delays = {60, 150, 300, 600};
        for (long d : delays) lv.postDelayed(force, d);
    }

    private void reload() {
        allCustomers = Store.loadCustomers(this);
        groups = new ArrayList<>();
        children = new LinkedHashMap<>();
        for (Customer x : allCustomers) {
            String g = TextUtils.isEmpty(x.community) ? "未分类小区" : x.community;
            if (!children.containsKey(g)) {
                children.put(g, new ArrayList<Customer>());
                groups.add(g);
            }
            children.get(g).add(x);
        }
        // 小区按首个客户楼栋排序；组内按楼栋-单元-房号，已勾选的排最后
        Collections.sort(groups, new Comparator<String>() {
            @Override public int compare(String a, String b) {
                return firstSortKey(a).compareTo(firstSortKey(b));
            }
        });
        // v1.37：排序规则抽出来，勾选动画也要用同一套规则计算目标行，避免两处不一致。
        for (String g : groups) sortCustomerList(children.get(g));
        if (adapter != null) adapter.notifyDataSetChanged();
        if (tvStatus != null) {
            tvStatus.setText(groups.isEmpty()
                    ? "还没有清单 · 点上方「扫描清单」开始" : statusText());
        }
        updateCommunitySummary();
        updateTakenToday();
        updateEmptyState();
        lastCustomersStamp = customersStamp();
    }

    /**
     * 今日已取数量 = 今日已归档到历史的已取件 + 当前清单中已勾选（已取）的件数。
     * 勾选时实时增加；点“清除已勾选”转入历史后总数保持不变；清空/删除历史后随之减少。
     */
    private int todayTakenItems() {
        int items = todayHistoryItems();
        if (allCustomers != null) {
            for (Customer x : allCustomers) {
                if (x.done) items += Math.max(1, x.count);
            }
        }
        return items;
    }

    /** v2.08：历史件数只在必要时读一次文件，勾选时不再重复解析 history.json。 */
    private int todayHistoryItems() {
        if (cachedHistoryItems < 0) {
            int items = 0;
            for (History h : Store.loadHistory(this)) {
                if (h.customers == null) continue;
                for (Customer x : h.customers) items += Math.max(1, x.count);
            }
            cachedHistoryItems = items;
        }
        return cachedHistoryItems;
    }

    private void invalidateHistoryCache() { cachedHistoryItems = -1; }

    /** v2.08：把数字放大加粗高亮，顶栏副标题从一行小字变成一眼能看到的数据。 */
    private void updateTakenToday() {
        if (tvSubtitle == null) return;
        String prefix = "今日已取 ";
        String num = String.valueOf(todayTakenItems());
        SpannableString ss = new SpannableString(prefix + num + " 件");
        int from = prefix.length();
        int to = from + num.length();
        ss.setSpan(new StyleSpan(Typeface.BOLD), from, to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        ss.setSpan(new RelativeSizeSpan(1.3f), from, to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        ss.setSpan(new ForegroundColorSpan(Skin.color(this, R.attr.onPrimary)),
                from, to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        tvSubtitle.setText(ss);
    }

    /** v2.08：按下缩放反馈，不消费触摸事件，点击与长按照常生效。 */
    private void applyPressScale(View v) {
        if (v == null) return;
        v.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View view, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        view.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start();
                        break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        view.animate().scaleX(1f).scaleY(1f).setDuration(140).start();
                        break;
                }
                return false;
            }
        });
    }

    /** v2.08：空清单时显示引导卡，避免首页一大片空白让人以为软件失灵。 */
    private void updateEmptyState() {
        boolean empty = groups.isEmpty();
        if (emptyState != null) emptyState.setVisibility(empty ? View.VISIBLE : View.GONE);
        View lv = getExpandableListView();
        if (lv != null) lv.setVisibility(empty ? View.GONE : View.VISIBLE);
        if (empty && emptyState != null) {
            emptyState.setAlpha(0f);
            emptyState.animate().alpha(1f).setDuration(220).start();
        }
    }

    /** v2.08：customers.json 的轻量签名；内容没变就不必在 onResume 全量重载。 */
    private long customersStamp() {
        try {
            java.io.File f = new java.io.File(getFilesDir(), "customers.json");
            return f.lastModified() ^ (f.length() << 12);
        } catch (Exception e) {
            return -1L;
        }
    }

    /** v1.97：列表顶部直接显示本次识别到有数据的小区名（单行，放不下可左右滑动）；每个小区名可点击，展开并跳到该小区。 */
    private void updateCommunitySummary() {
        if (tvCommunitySummary == null) return;
        SpannableStringBuilder sb = new SpannableStringBuilder();
        final int accent = Skin.color(this, R.attr.accent);
        for (int i = 0; i < groups.size(); i++) {
            final String g = groups.get(i);
            if (g == null) continue;
            if ("其他".equals(g) || "未分类小区".equals(g)) continue;
            List<Customer> cs = children.get(g);
            if (cs == null || cs.isEmpty()) continue;
            if (sb.length() > 0) sb.append("   ");
            int start = sb.length();
            sb.append(g);
            sb.setSpan(new ClickableSpan() {
                @Override public void onClick(View widget) { jumpToCommunity(g); }
                @Override public void updateDrawState(TextPaint ds) {
                    ds.setColor(accent);
                    ds.setFakeBoldText(true);
                    ds.setUnderlineText(false);
                }
            }, start, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        if (sb.length() == 0) {
            tvCommunitySummary.setVisibility(View.GONE);
            if (hsCommunitySummary != null) hsCommunitySummary.setVisibility(View.GONE);
            if (communityDivider != null) communityDivider.setVisibility(View.GONE);
        } else {
            tvCommunitySummary.setText(sb);
            tvCommunitySummary.setVisibility(View.VISIBLE);
            if (hsCommunitySummary != null) {
                hsCommunitySummary.setVisibility(View.VISIBLE);
                hsCommunitySummary.scrollTo(0, 0);
            }
            // v2.08：合并进同一张信息卡后，用一条细分隔线区分统计行与小区名行
            if (communityDivider != null) communityDivider.setVisibility(View.VISIBLE);
        }
    }

    /** 点击顶部小区名：若该分组折叠则先展开，再把列表滚动到该小区所在分组位置。 */
    private void jumpToCommunity(String groupName) {
        ExpandableListView lv = getExpandableListView();
        if (lv == null || groupName == null) return;
        final int idx = groups.indexOf(groupName);
        if (idx < 0) return;
        if (!lv.isGroupExpanded(idx)) lv.expandGroup(idx);
        final int flat = lv.getFlatListPosition(ExpandableListView.getPackedPositionForGroup(idx));
        lv.post(new Runnable() {
            @Override public void run() {
                lv.smoothScrollToPositionFromTop(flat, 0);
            }
        });
    }

    /** 组内排序：未勾在上、已勾在下；再按楼栋-单元-房号。 */
    private void sortCustomerList(List<Customer> list) {
        Collections.sort(list, new Comparator<Customer>() {
            @Override public int compare(Customer a, Customer b) {
                if (a.done != b.done) return a.done ? 1 : -1;
                if (a.building != b.building) return a.building - b.building;
                if (a.unit != b.unit) return a.unit - b.unit;
                return a.room - b.room;
            }
        });
    }

    private String firstSortKey(String group) {
        List<Customer> list = children.get(group);
        if (list == null || list.isEmpty()) return "9999-9999-9999";
        int b = 9999, u = 9999, r = 9999;
        for (Customer x : list) {
            if (x.building < b) { b = x.building; u = x.unit; r = x.room; }
            else if (x.building == b && x.unit < u) { u = x.unit; r = x.room; }
            else if (x.building == b && x.unit == u && x.room < r) { r = x.room; }
        }
        return String.format("%04d-%04d-%04d", b, u, r);
    }

    private void expandAllGroups() {
        ExpandableListView lv = getExpandableListView();
        for (int i = 0; i < groups.size(); i++) lv.expandGroup(i);
    }

    @Override
    protected void onPause() {
        stopCountdown();
        // v1.24：退后台是一次“落盘检查点”。输入框的 watcher 已经逐字保存，
        // 这里再兜一次底，确保进程被系统冻结/回收前取件码一定写进文件。
        try { Store.saveCustomers(this, allCustomers); } catch (Exception ignored) {}
        if (doneRegistered) {
            try { unregisterReceiver(doneReceiver); } catch (Exception ignored) {}
            doneRegistered = false;
        }
        super.onPause();
    }

    /**
     * 前台分级刷新：每次 tick 只更新当前可见行的倒计时，并按“最紧急”的那条决定
     * 下次 tick 间隔。App 退到后台立即停止，不设 AlarmManager / 后台服务，几乎不耗电。
     */
    private void startCountdown() {
        if (countdownRunning) return;
        countdownRunning = true;
        countdownHandler.post(countdownTick);
    }

    private void stopCountdown() {
        countdownRunning = false;
        countdownHandler.removeCallbacks(countdownTick);
    }

    private final Runnable countdownTick = new Runnable() {
        @Override public void run() {
            if (!countdownRunning || !countdownEnabled()) return;
            long now = System.currentTimeMillis();
            long minInterval = Long.MAX_VALUE;
            ExpandableListView lv = getExpandableListView();
            // 只刷新可见行：ExpandableListView 的 child 位置是扁平的。
            for (int i = 0; i < lv.getChildCount(); i++) {
                View row = lv.getChildAt(i);
                if (row == null) continue;
                TextView tv = row.findViewById(R.id.tvCountdown);
                if (tv == null) continue;
                Customer x = (Customer) tv.getTag();
                if (x == null || x.deadline <= 0) {
                    // v1.45：开关开着时保持占位，避免轮询把无倒计时的行收起导致备注框变宽。
                    tv.setVisibility(View.INVISIBLE);
                    continue;
                }
                long remain = x.deadline - now;
                tv.setVisibility(View.VISIBLE);
                tv.setText(countdownText(remain));
                if (x.done) {
                    tv.setTextColor(Skin.color(MainActivity.this, R.attr.doneGray));
                    tv.setPaintFlags(tv.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
                } else {
                    tv.setTextColor(countdownColor(remain));
                    tv.setPaintFlags(tv.getPaintFlags() & ~Paint.STRIKE_THRU_TEXT_FLAG);
                }
                long iv = refreshInterval(remain);
                if (iv < minInterval) minInterval = iv;
            }
            if (minInterval == Long.MAX_VALUE) minInterval = 10L * MIN;
            countdownHandler.postDelayed(this, minInterval);
        }
    };

    private boolean doneRegistered = false;

    private void registerDone() {
        if (doneRegistered) return; // v1.24：避免反复前后台切换导致重复注册
        try {
            IntentFilter f = new IntentFilter(CaptureService.ACTION_DONE);
            f.addAction(CaptureService.ACTION_WRONG_PAGE);
            // Android 14 动态广播必须显式声明导出标志，否则注册失败、收不到完成通知
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                registerReceiver(doneReceiver, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(doneReceiver, f);
            }
            doneRegistered = true;
        } catch (Exception ignored) {}
    }

    /** v2.08：列表行控件缓存。普通 tag 已被勾选动画用来存 Customer，
     *  因此 holder 用带 key 的 tag（R.id.tag_viewholder）单独保存。 */
    private static class ChildHolder {
        CheckBox cb;
        TextView room, name, countdown;
        EditText pickup, note;
    }

    private static class GroupHolder {
        TextView arrow, name, count;
    }

    private class MyAdapter extends BaseExpandableListAdapter {
        private final LayoutInflater inflater = LayoutInflater.from(MainActivity.this);

        @Override public int getGroupCount() { return groups.size(); }
        @Override public int getChildrenCount(int g) {
            return children.get(groups.get(g)).size();
        }
        @Override public Object getGroup(int g) { return groups.get(g); }
        @Override public Object getChild(int g, int c) { return children.get(groups.get(g)).get(c); }
        @Override public long getGroupId(int g) { return g; }
        @Override public long getChildId(int g, int c) { return c; }
        @Override public boolean hasStableIds() { return false; }
        @Override public boolean isChildSelectable(int g, int c) { return false; }

        @Override public View getGroupView(final int g, boolean expanded, View convertView, ViewGroup parent) {
            View v = convertView;
            GroupHolder h = v == null ? null : (GroupHolder) v.getTag(R.id.tag_viewholder);
            if (v == null) v = inflater.inflate(R.layout.list_group, parent, false);
            if (h == null) {
                h = new GroupHolder();
                h.arrow = v.findViewById(R.id.tvArrow);
                h.name = v.findViewById(R.id.tvCommunity);
                h.count = v.findViewById(R.id.tvCount);
                v.setTag(R.id.tag_viewholder, h);
            }
            TextView arrow = h.arrow;
            TextView name = h.name;
            TextView count = h.count;
            arrow.setText(expanded ? "▼" : "▶");
            name.setText(groups.get(g));
            List<Customer> cs = children.get(groups.get(g));
            int items = 0;
            for (Customer cx : cs) items += Math.max(1, cx.count);
            count.setText(cs.size() + "户·" + items + "件");
            v.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) {
                    ExpandableListView lv = getExpandableListView();
                    if (lv.isGroupExpanded(g)) lv.collapseGroup(g); else lv.expandGroup(g);
                }
            });
            return v;
        }

        @Override public View getChildView(final int g, final int c, boolean isLast,
                                           View convertView, ViewGroup parent) {
            View v = convertView;
            ChildHolder h = v == null ? null : (ChildHolder) v.getTag(R.id.tag_viewholder);
            if (v == null) v = inflater.inflate(R.layout.list_child, parent, false);
            if (h == null) {
                h = new ChildHolder();
                h.cb = v.findViewById(R.id.cbDone);
                h.room = v.findViewById(R.id.tvRoom);
                h.name = v.findViewById(R.id.tvName);
                h.countdown = v.findViewById(R.id.tvCountdown);
                h.pickup = v.findViewById(R.id.etPickup);
                h.note = v.findViewById(R.id.etNote);
                v.setTag(R.id.tag_viewholder, h);
            }
            final Customer x = (Customer) getChild(g, c);
            // v1.28：绑定这一行时就把 uid 固定下来，之后取件码的读写都按它走。
            Store.ensureUid(x);
            // v1.37：行复用时用来确认延时动画仍作用在原来的客户上。
            v.setTag(x);

            // v1.23：行者里消失但仍在助手中的订单标淡黄，提醒“货可能还没取、需核实”。
            // 每次绑定都设置，避免列表行复用后残留上一次的底色。
            v.setBackgroundResource(x.vanished && !x.done
                    ? R.drawable.bg_card_vanished : R.drawable.bg_card);
            // v1.37/1.38：行会被复用，动画中的位移/透明度/前景层级必须在绑定时清掉。
            v.setTranslationY(0f);
            v.setAlpha(1f);
            v.setTranslationZ(0f);

            final CheckBox cb = h.cb;
            final TextView tvRoom = h.room;
            final TextView tvName = h.name;
            final TextView tvCountdown = h.countdown;
            final EditText etPickup = h.pickup;
            final EditText etNote = h.note;

            tvRoom.setText(x.roomText());
            String nameText = TextUtils.isEmpty(x.name) ? "—" : x.name;
            // v1.25：多件客户在姓名后标 (xN)，数字用更小字号、灰色，
            // 不额外占一列，避免把右侧备注框挤到显示不下 3 个汉字。
            if (x.count > 1) {
                String badge = "(x" + x.count + ")";
                SpannableString ss = new SpannableString(nameText + badge);
                int from = nameText.length();
                int to = from + badge.length();
                ss.setSpan(new RelativeSizeSpan(0.72f), from, to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                ss.setSpan(new ForegroundColorSpan(Skin.color(MainActivity.this, R.attr.countText)), from, to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                tvName.setText(ss);
            } else {
                tvName.setText(nameText);
            }

            // v1.45：倒计时列统一占位，避免备注框忽长忽短。
            // 开关开启时，即使这一行没有倒计时也用 INVISIBLE 保留 48dp 宽度，
            // 使所有行的备注框等宽；只有开关整体关闭时才 GONE 收起整列。
            if (countdownEnabled()) {
                if (x.deadline > 0) {
                    long remain = x.deadline - System.currentTimeMillis();
                    tvCountdown.setText(countdownText(remain));
                    tvCountdown.setTextColor(countdownColor(remain));
                    tvCountdown.setVisibility(View.VISIBLE);
                    tvCountdown.setTag(x);
                } else {
                    tvCountdown.setText("");
                    tvCountdown.setVisibility(View.INVISIBLE);
                    tvCountdown.setTag(null);
                }
            } else {
                tvCountdown.setVisibility(View.GONE);
                tvCountdown.setTag(null);
            }

            // 点名字复制纯姓名，不带末尾的 ×N 件数
            tvName.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) { copyName(x); }
            });

            // 备注栏点击后弹出完整内容（可滚动、可修改），避免单行显示不全
            etNote.setFocusable(false);
            etNote.setFocusableInTouchMode(false);
            etNote.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View view) { editNote(x); }
            });

            // 取件码/备注：内容变化即时保存。
            // 列表行会复用，必须先移除上一次绑定的监听器，否则每滚动一次就叠加一个，
            // 输入框一动就会触发多次保存并反复刷新界面，输入法面板会跟着异常抖动。
            TextWatcher oldPw = (TextWatcher) etPickup.getTag();
            if (oldPw != null) etPickup.removeTextChangedListener(oldPw);

            // v1.28：取件码按 uid 强绑定。加载清单时已按 uid 恢复，这里直接显示；
            // 仅当本行为空时用独立存档按 uid 兜底。绝不用运单号/姓名等会重复的内容取值。
            String code = x.pickupCode;
            if (TextUtils.isEmpty(code)) {
                code = Store.getPickupCode(MainActivity.this, x);
                if (!TextUtils.isEmpty(code)) x.pickupCode = code;
            }
            etPickup.setText(code);
            // v1.33：备注栏优先显示手动输入的内容；没有手动内容才显示识别原文。
            etNote.setText(TextUtils.isEmpty(x.manualNote) ? x.note : x.manualNote);

            TextWatcher pw = new SimpleWatcher() {
                @Override public void afterTextChanged(Editable s) {
                    // 只写视图绑定的这一个 x（uid 唯一），绝不用 findCurrent 猜对象：
                    // 旧版用会重复的运单号猜，把码写到别的客户上造成串户。
                    String code = s.toString();
                    x.pickupCode = code;
                    Store.savePickupCode(MainActivity.this, x, code);
                    Store.saveCustomers(MainActivity.this, allCustomers);
                }
            };
            etPickup.addTextChangedListener(pw);
            etPickup.setTag(pw);
            // v1.33：备注只在弹窗里编辑并落盘，这里不再挂行内 watcher，
            // 避免 etNote.setText(manualNote) 时把手动内容错写回识别原文 note。

            // 失去焦点（切后台、点别的行、折叠小区、按回车）兜底再存一次，仍只写本行 x
            etPickup.setOnFocusChangeListener(new View.OnFocusChangeListener() {
                @Override public void onFocusChange(View v, boolean hasFocus) {
                    if (hasFocus) return;
                    String code = etPickup.getText().toString();
                    x.pickupCode = code;
                    Store.savePickupCode(MainActivity.this, x, code);
                    Store.saveCustomers(MainActivity.this, allCustomers);
                }
            });

            // 勾选后的状态：已完成的直接灰+删除线；未完成的保持原样。
            // v1.37：新勾选时由 CompoundButtonListener 分三段播放过渡。
            cb.setOnCheckedChangeListener(null);
            cb.setChecked(x.done);
            applyStyle(tvRoom, tvName, etPickup, etNote, x.done);
            applyCountdownDone(tvCountdown, x, x.done, x.done);
            cb.setOnCheckedChangeListener(new CompoundButtonListener(
                    g, c, v, x, tvRoom, tvName, etPickup, etNote, tvCountdown));
            return v;
        }

        private class CompoundButtonListener implements android.widget.CompoundButton.OnCheckedChangeListener {
            private final int g, c;
            private final View row;
            private final Customer x;
            private final TextView room, name, countdown;
            private final EditText pickup, note;

            CompoundButtonListener(int g, int c, View row, Customer x,
                                   TextView room, TextView name, EditText pickup,
                                   EditText note, TextView countdown) {
                this.g = g; this.c = c; this.row = row; this.x = x;
                this.room = room; this.name = name; this.pickup = pickup;
                this.note = note; this.countdown = countdown;
            }

            @Override public void onCheckedChanged(android.widget.CompoundButton b, boolean checked) {
                x.done = checked;
                updateTakenToday(); // 勾选/取消勾选立即刷新首页“今日已取”数量
                // 任何新的勾选/取消都先作废上一段动画，避免延时回调画错行。
                cancelDoneAnimation();
                final int token = animToken;

                // 取消勾选：不需要下移动画，直接恢复原样并回到原位。
                if (!checked) {
                    applyStyle(room, name, pickup, note, false);
                    applyCountdownDone(countdown, x, false, false);
                    Store.saveCustomers(MainActivity.this, allCustomers);
                    reload();
                    return;
                }

                checkAnimating = true;
                animatingRow = row;
                // v1.39：只用 Z 层级让这一行浮到前景。
                // 不能用 bringToFront()：它会请求 ExpandableListView 重新布局并打乱行复用，
                // 动画途中这一行会被绑到别的位置，出现一路滑出屏幕甚至闪退。
                row.setTranslationZ(16f);
                // 第一段：立刻变灰，先不画删除线，让用户明确看到“我点到了”。
                applyGrayOnly(room, name, pickup, note, true);
                applyCountdownDone(countdown, x, true, false);
                row.setAlpha(0.86f);
                Store.saveCustomers(MainActivity.this, allCustomers);

                // 第二段：170ms 后补上删除线。
                animHandler.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (token != animToken || isFinishing() || isDestroyed()) return;
                        if (row.getTag() != x) return; // 行已被复用，别把线画到别人身上
                        applyStrikeOnly(room, name, true);
                        applyCountdownDone(countdown, x, true, true);
                    }
                }, STRIKE_DELAY);

                // 第三段：340ms 后整行平滑下移到本小区的“已取”区，再统一排序刷新。
                animHandler.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (token == animToken) playDoneMove(token, g, c, row, x);
                    }
                }, MOVE_DELAY);
            }
        }

        /** 让已勾选的行滑到排序后的目标位置；动画结束才真正重排列表。 */
        private void playDoneMove(int token, int g, int c, View row, Customer x) {
            try {
                if (token != animToken) return; // 已被新的勾选/取消作废
                if (isFinishing() || isDestroyed() || row.getTag() != x) {
                    finishDoneAnimation();
                    return;
                }
                ExpandableListView lv = getExpandableListView();
                List<Customer> list = children.get(groups.get(g));
                if (list == null) {
                    finishDoneAnimation();
                    return;
                }
                int fromFlat = lv.getFlatListPosition(ExpandableListView.getPackedPositionForChild(g, c));
                List<Customer> sorted = new ArrayList<Customer>(list);
                sortCustomerList(sorted);
                int targetC = 0;
                for (int i = 0; i < sorted.size(); i++) {
                    if (sorted.get(i) == x) { targetC = i; break; }
                }
                int toFlat = lv.getFlatListPosition(ExpandableListView.getPackedPositionForChild(g, targetC));
                int steps = toFlat - fromFlat;
                int rowHeight = row.getHeight();
                if (fromFlat < 0 || toFlat < 0 || steps <= 0 || rowHeight <= 0
                        || steps > list.size()) {
                    // v1.39：扁平位置异常或步数超过本组户数时宁可不播，也不能让行滑出屏幕。
                    finishDoneAnimation();
                    return;
                }
                float distance = steps * rowHeight;
                int maxDistance = getResources().getDisplayMetrics().heightPixels;
                if (distance > maxDistance) distance = maxDistance;
                long duration = moveDurationMs();
                // v1.58：中间的行同步上移补位，避免下移后靠整表重排“硬跳”。
                animateFillRows(lv, fromFlat, toFlat, rowHeight, duration);
                row.animate().cancel();
                row.setTranslationY(0f);
                row.animate()
                        .translationY(distance)
                        .setDuration(duration)
                        .setInterpolator(new DecelerateInterpolator(1.5f))
                        .withEndAction(new Runnable() {
                            @Override public void run() {
                                if (token == animToken) finishDoneAnimation();
                            }
                        });
            } catch (Exception e) {
                if (token == animToken) finishDoneAnimation();
            }
        }

        /** v1.58：让勾选行与目标行之间的可见行同步上移一行，形成自然补位。 */
        private void animateFillRows(ExpandableListView lv, int fromFlat, int toFlat,
                                     int rowHeight, long duration) {
            fillingRows.clear();
            if (rowHeight <= 0 || toFlat <= fromFlat + 1) return;
            int first = lv.getFirstVisiblePosition();
            int last = lv.getLastVisiblePosition();
            for (int flat = fromFlat + 1; flat <= toFlat; flat++) {
                if (flat < first || flat > last) continue;
                View v = lv.getChildAt(flat - first);
                if (v == null) continue;
                v.animate().cancel();
                v.setTranslationY(0f);
                fillingRows.add(v);
                v.animate()
                        .translationY(-(float) rowHeight)
                        .setDuration(duration)
                        .setInterpolator(new DecelerateInterpolator(1.5f));
            }
        }

        private void resetFillingRows() {
            for (View v : fillingRows) {
                v.animate().cancel();
                v.setTranslationY(0f);
            }
            fillingRows.clear();
        }

        /** 新操作到来时取消旧动画：清延时回调、复位行、令牌自增。 */
        private void cancelDoneAnimation() {
            animToken++;
            animHandler.removeCallbacksAndMessages(null);
            if (animatingRow != null) {
                animatingRow.animate().cancel();
                animatingRow.setTranslationY(0f);
                animatingRow.setAlpha(1f);
                animatingRow.setTranslationZ(0f);
                animatingRow = null;
            }
            resetFillingRows(); // v1.58：补位行也要复位，否则行复用时会错位
            checkAnimating = false;
        }

        private void finishDoneAnimation() {
            if (animatingRow != null) animatingRow.setTranslationZ(0f);
            animatingRow = null;
            resetFillingRows();
            checkAnimating = false;
            if (!isFinishing() && !isDestroyed()) reload();
        }

        /** 只改颜色，不动删除线——用于过渡的第一段。 */
        private void applyGrayOnly(TextView room, TextView name, EditText pickup, EditText note, boolean gray) {
            int color = Skin.color(MainActivity.this, gray ? R.attr.doneGray : R.attr.textPrimary);
            room.setTextColor(color);
            name.setTextColor(color);
            pickup.setTextColor(color);
            note.setTextColor(color);
        }

        /** 只增删删除线——用于过渡的第二段。 */
        private void applyStrikeOnly(TextView room, TextView name, boolean struck) {
            if (struck) {
                room.setPaintFlags(room.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
                name.setPaintFlags(name.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
            } else {
                room.setPaintFlags(room.getPaintFlags() & ~Paint.STRIKE_THRU_TEXT_FLAG);
                name.setPaintFlags(name.getPaintFlags() & ~Paint.STRIKE_THRU_TEXT_FLAG);
            }
        }

        /** 倒计时单独处理：灰色/删除线可分段添加，取消勾选时恢复分级颜色。 */
        private void applyCountdownDone(TextView tv, Customer x, boolean gray, boolean struck) {
            if (tv == null) return;
            if (struck) {
                tv.setPaintFlags(tv.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
            } else {
                tv.setPaintFlags(tv.getPaintFlags() & ~Paint.STRIKE_THRU_TEXT_FLAG);
            }
            if (gray) {
                tv.setTextColor(Skin.color(MainActivity.this, R.attr.doneGray));
            } else if (tv.getVisibility() == View.VISIBLE && x != null && x.deadline > 0) {
                tv.setTextColor(countdownColor(x.deadline - System.currentTimeMillis()));
            }
        }

        private void applyStyle(TextView room, TextView name, EditText pickup, EditText note, boolean done) {
            applyGrayOnly(room, name, pickup, note, done);
            applyStrikeOnly(room, name, done);
        }
    }

    private abstract class SimpleWatcher implements TextWatcher {
        @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
        @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
    }

    /** 点名字只复制纯姓名，不复制末尾的 ×N 件数 */
    private void copyName(Customer x) {
        if (TextUtils.isEmpty(x.name)) {
            Toast.makeText(this, "这一行没有姓名", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("客户姓名", x.name));
            // v1.83：记一份最近复制的姓名，双击悬浮球时即使系统限制读剪贴板也能兜底填入
            Store.setPref(this, FloatBall.PREF_LAST_COPY, x.name);
            Toast.makeText(this, "已复制姓名：" + x.name, Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, "复制失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    /** 备注弹窗落盘：识别原文 + 手动备注，只写当前列表里的这个对象。 */
    private void commitNote(Customer x, EditText input, EditText manual) {
        x.note = input.getText().toString();
        x.manualNote = manual.getText().toString();
        Store.saveManualNote(this, x, x.manualNote);
        Store.saveCustomers(this, allCustomers);
    }

    /** 点备注弹出：上半是识别原文，下半是用户手动输入框（逐字按 uid 落盘，列表优先显示） */
    private void editNote(final Customer x) {
        Store.ensureUid(x); // 绑定身份后才能读写独立存档

        final View box = LayoutInflater.from(this).inflate(R.layout.dialog_note, null);
        final EditText input = (EditText) box.findViewById(R.id.etNoteOriginal);
        final EditText manual = (EditText) box.findViewById(R.id.etNoteManual);
        input.setText(TextUtils.isEmpty(x.note) ? "" : x.note);

        String saved = Store.getManualNote(this, x);
        if (TextUtils.isEmpty(saved)) saved = x.manualNote;
        manual.setText(TextUtils.isEmpty(saved) ? "" : saved);
        x.manualNote = manual.getText().toString();

        // v1.82：常用备注胶囊，点击直接替换填入手动输入框（逐字保存监听会立即落盘）
        final int[] presetChipIds = {
                R.id.chipNote1, R.id.chipNote2, R.id.chipNote3, R.id.chipNote4, R.id.chipNote5
        };
        for (int chipId : presetChipIds) {
            final TextView chip = (TextView) box.findViewById(chipId);
            chip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    manual.setText(chip.getText().toString());
                    manual.setSelection(manual.getText().length());
                }
            });
        }

        // v1.52：移动控件直接嵌在备注弹窗里，选中后点“移动”一步完成，不再二次弹窗。
        final List<String> noteGroups = new ArrayList<String>();
        for (String g : groups) if (!noteGroups.contains(g)) noteGroups.add(g);
        for (String n : Store.loadCommunityNames(this)) if (!noteGroups.contains(n)) noteGroups.add(n);
        if (!noteGroups.contains("其他")) noteGroups.add("其他");
        noteGroups.add("自定义…");
        final Spinner spNote = (Spinner) box.findViewById(R.id.spNoteCommunity);
        ArrayAdapter<String> noteAd = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, noteGroups);
        noteAd.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spNote.setAdapter(noteAd);
        String curGroup = TextUtils.isEmpty(x.community) ? "其他" : x.community;
        int curIdx = noteGroups.indexOf(curGroup);
        if (curIdx >= 0) spNote.setSelection(curIdx);
        final EditText custom = (EditText) box.findViewById(R.id.etNoteCustomCommunity);
        spNote.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                custom.setVisibility("自定义…".equals(noteGroups.get(pos)) ? View.VISIBLE : View.GONE);
            }
            @Override public void onNothingSelected(AdapterView<?> p) { }
        });

        // v1.53：有学习记录时给出“忘记此人”入口，误移后可以单条撤销。
        final TextView forgetLearn = (TextView) box.findViewById(R.id.btnNoteForgetLearn);
        if (Store.hasLearnedCommunity(this, x)) {
            forgetLearn.setVisibility(View.VISIBLE);
            forgetLearn.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    Store.forgetLearnedCommunity(MainActivity.this, x);
                    forgetLearn.setVisibility(View.GONE);
                    Toast.makeText(MainActivity.this, "已忘记此人的分组学习记录", Toast.LENGTH_SHORT).show();
                }
            });
        } else {
            forgetLearn.setVisibility(View.GONE);
        }

        // 逐字保存：每输入一个字立刻 commit 到独立存档，切后台/杀进程都不丢，且只写本户 uid。
        manual.addTextChangedListener(new SimpleWatcher() {
            @Override public void afterTextChanged(Editable s) {
                String t = s.toString();
                x.manualNote = t;
                Store.saveManualNote(MainActivity.this, x, t);
            }
        });

        final Dialog dlg = new Dialog(this);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dlg.setContentView(box);
        dlg.setCanceledOnTouchOutside(true);
        if (dlg.getWindow() != null) {
            dlg.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
            WindowManager.LayoutParams lp = dlg.getWindow().getAttributes();
            float density = getResources().getDisplayMetrics().density;
            int margin = (int) (24 * density);
            lp.width = Math.min(getResources().getDisplayMetrics().widthPixels - margin * 2,
                    (int) (560 * density));
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            lp.gravity = Gravity.CENTER;
            dlg.getWindow().setAttributes(lp);
        }
        box.findViewById(R.id.btnNoteClose).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { dlg.dismiss(); }
        });
        // v1.52：弹窗内选好小区直接点“移动”生效。注意不能在移动前 reload()——
        // reload 会把 allCustomers 换成新对象，旧引用 x 改了也存不回去（v1.51 的 bug）。
        box.findViewById(R.id.btnNoteApplyMove).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String picked = noteGroups.get(spNote.getSelectedItemPosition());
                String target = "自定义…".equals(picked)
                        ? custom.getText().toString().trim() : picked;
                if (TextUtils.isEmpty(target)) {
                    Toast.makeText(MainActivity.this, "请先输入小区名称", Toast.LENGTH_SHORT).show();
                    return;
                }
                commitNote(x, input, manual);
                moveOneCustomer(x, target); // 保存 allCustomers + reload + 提示
                dlg.dismiss();
            }
        });
        box.findViewById(R.id.btnNoteDone).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                commitNote(x, input, manual);
                dlg.dismiss();
                reload();
            }
        });
        dlg.show();
    }

    /** 单条移动到指定小区（手动归类后自动抓取不再覆盖；同时记入跨天学习） */
    private void moveOneCustomer(Customer x, String community) {
        x.community = community;
        x.communityManual = true;
        // v1.53：保守身份键记一笔，清除全部数据后次日再出现也能自动归到这个小区。
        Store.recordLearnedCommunity(this, x, community);
        Store.saveCustomers(this, allCustomers);
        reload();
        Toast.makeText(this, "已移动到“" + community + "”，以后同户自动归类", Toast.LENGTH_SHORT).show();
    }

}
