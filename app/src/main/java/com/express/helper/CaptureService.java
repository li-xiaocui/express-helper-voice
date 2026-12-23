package com.express.helper;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/** 核心服务：点“开始识别”后，读屏 → 上滑 → 重复，直到列表刷完。 */
public class CaptureService extends AccessibilityService {

    public static final String ACTION_START = "com.express.helper.START_CAPTURE";
    public static final String ACTION_DONE = "com.express.helper.CAPTURE_DONE";
    public static final String ACTION_TOGGLE_FLOAT = "com.express.helper.TOGGLE_FLOAT";
    // v1.45：学习待取件界面 / 学习完成 / 页面不匹配提示
    public static final String ACTION_LEARN = "com.express.helper.LEARN_UI";
    public static final String ACTION_LEARN_DONE = "com.express.helper.LEARN_UI_DONE";
    public static final String ACTION_WRONG_PAGE = "com.express.helper.WRONG_PAGE";
    // v1.62：诊断用——把当前一屏文字节点的真实坐标/gap 写到外部文件，供校准几何切块阈值。
    public static final String ACTION_DUMP_COORDS = "com.express.helper.DUMP_COORDS";

    /** v1.32：最近一次窗口切换的前台包名，供悬浮球判断助手是否在前台。 */
    private String foregroundPkg = "";
    private FloatBall floatBall;
    /** v1.56：识别期间临时收起悬浮球；只记"本次是否收起"，不改持久开关。 */
    private boolean floatHiddenByCapture = false;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final List<List<TextNode>> screens = new ArrayList<>();
    private boolean capturing = false;
    private boolean gestureInFlight = false;
    private int scrollIndex = 0;

    /** 连续“成功上滑后屏幕无变化”的次数；只有成功手势才计数，避免手势取消误判到底。 */
    private int noChangeCount = 0;
    private String lastSignature = "";
    /** 每次手势递增；过期回调一律忽略，防止乱序读屏。 */
    private int gestureSeq = 0;
    private int retryCount = 0;
    private String topLastSig = "";
    private int waitCount = 0;

    /** v1.24：看门狗。系统回收手势回调或无障碍服务重启时，捕获可能永久卡住。 */
    private long lastProgressMs = 0;
    private long captureStartMs = 0;
    private static final long STALL_MS = 30000L;   // 30 秒没有任何屏幕/手势进展就强制收尾
    private static final long STUCK_MS = 60000L;   // 上一轮超过 60 秒还没结束，视为卡死可重置

    private static final int STABLE_LIMIT = 3;   // 连续 3 次成功上滑无变化才判定到底

    /** 每 5 秒检查一次抓取是否还有进展，防止一次手势回调丢失就永远不再滑动。 */
    private final Runnable watchdog = new Runnable() {
        @Override public void run() {
            if (!capturing) return;
            long now = System.currentTimeMillis();
            if (lastProgressMs > 0 && now - lastProgressMs >= STALL_MS) {
                Store.log(CaptureService.this,
                        "抓取看门狗：连续30秒无进展，强制结束并保留已读到的 "
                                + screens.size() + " 屏");
                finishCapture(screens.size());
                return;
            }
            handler.postDelayed(this, 5000);
        }
    };

    /** 手势成功完成后的读屏（计入到底判定）。 */
    private final Runnable captureAfterSwipe = new Runnable() {
        @Override public void run() { captureOneScreen(true); }
    };
    /** 手势取消/超时后的兜底读屏（保留内容，但不计入到底判定）。 */
    private final Runnable captureAfterRetry = new Runnable() {
        @Override public void run() { captureOneScreen(false); }
    };

    private final BroadcastReceiver trigger = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            if (ACTION_TOGGLE_FLOAT.equals(intent.getAction())) {
                syncFloatBall();
                return;
            }
            if (ACTION_LEARN.equals(intent.getAction())) {
                Store.log(CaptureService.this, "收到学习界面指令（动态广播）");
                scheduleLearn();
                return;
            }
            if (ACTION_DUMP_COORDS.equals(intent.getAction())) {
                dumpCoords();
                return;
            }
            handleStartCommand("动态广播");
        }
    };

    /** 悬浮球：跟随开关与权限显示/隐藏。只有无障碍服务在，球才有意义。 */
    private void syncFloatBall() { syncFloatBall(false); }

    /**
     * v1.56：识别期间即使用户切了开关，也不把球显示出来（避免遮挡读屏/手势）；
     * force=true 只在识别结束后的恢复路径使用，仍受偏好开关与权限约束。
     */
    private void syncFloatBall(boolean force) {
        boolean on = "1".equals(Store.getPref(this, FloatBall.PREF_ON, "0"));
        if (capturing && !force) {
            if (floatBall != null && floatBall.isShowing()) {
                floatBall.hide();
                Store.log(this, "识别中：悬浮球保持隐藏");
            }
            return;
        }
        if (on && FloatBall.hasPermission(this)) {
            if (floatBall == null) {
                floatBall = new FloatBall(this, new Runnable() {
                    @Override public void run() { onFloatTap(); }
                }, new Runnable() {
                    @Override public void run() { onFloatDoubleTap(); }
                });
            }
            floatBall.show();
            Store.log(this, "悬浮球已显示");
        } else {
            if (floatBall != null) { floatBall.hide(); Store.log(this, "悬浮球已隐藏"); }
        }
    }

    /** 识别开始：只在球本来就显示时临时收起；偏好开关保持原样。 */
    private void hideFloatForCapture() {
        // 上一轮若被判定卡死而没走正常收尾，先把球归位，再按本轮状态重新收起。
        if (floatHiddenByCapture) { floatHiddenByCapture = false; syncFloatBall(true); }
        if (floatBall != null && floatBall.isShowing()) {
            floatBall.hide();
            floatHiddenByCapture = true;
            Store.log(this, "识别开始：临时隐藏悬浮球（开关保持原状）");
        }
    }

    /** 识别结束（正常完成/页面校验失败/看门狗）：按原开关恢复悬浮球。 */
    private void restoreFloatAfterCapture() {
        if (!floatHiddenByCapture) return;
        floatHiddenByCapture = false;
        syncFloatBall(true);
        Store.log(this, "识别结束：恢复悬浮球");
    }

    /**
     * 悬浮球点击：助手在前台 → 切到目标APP（行者）；其它情况 → 把助手拉回前台。
     * 抓取过程中拒绝切换，避免读屏中切走导致手势/数据错乱。
     */
    private void onFloatTap() {
        if (capturing) {
            showToast("正在识别屏幕，稍后再切换");
            return;
        }
        String fg = foregroundPkg;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null && root.getPackageName() != null) fg = root.getPackageName().toString();
        String self = getPackageName();
        if (self.equals(fg)) {
            String target = Store.getPref(this, "targetPackage", "");
            if (android.text.TextUtils.isEmpty(target)) {
                showToast("请先在设置里选择圆通行者APP");
                return;
            }
            Intent i = getPackageManager().getLaunchIntentForPackage(target);
            if (i == null) {
                showToast("无法打开目标APP，请检查设置里的选择");
                return;
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try { startActivity(i); Store.log(this, "悬浮球：助手→行者(" + target + ")"); }
            catch (Exception e) { showToast("打开行者失败：" + e.getMessage()); }
        } else {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            try { startActivity(i); Store.log(this, "悬浮球：" + fg + "→助手"); }
            catch (Exception e) { showToast("打开助手失败：" + e.getMessage()); }
        }
    }

    /**
     * v1.83：双击悬浮球 —— 仅在行者（目标APP）前台时生效：
     * 清空顶部搜索框并把剪贴板内容粘进去；是否自动触发搜索由设置页开关决定。
     */
    private void onFloatDoubleTap() {
        if (capturing) {
            showToast("正在识别屏幕，稍后再试");
            return;
        }
        String fg = foregroundPkg;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null && root.getPackageName() != null) fg = root.getPackageName().toString();
        String self = getPackageName();
        final String target = Store.getPref(this, "targetPackage", "");
        if (TextUtils.isEmpty(target)) {
            showToast("请先在设置里选择圆通行者APP");
            return;
        }
        if (self.equals(fg)) {
            showToast("请先切到行者待取件页面，再双击悬浮球");
            return;
        }
        if (!target.equals(fg)) {
            showToast("当前不在行者，双击悬浮球无效");
            return;
        }
        // 双击粘贴后自动搜索为固定行为（原设置开关已移除）
        final boolean autoSearch = true;
        final com.express.helper.voice.SettingsStore st =
                new com.express.helper.voice.SettingsStore(this);
        final String inputId = st.getInputId();
        final String searchText = st.getSearchText();
        Store.log(this, "悬浮球双击：开始粘贴剪贴板（" + (autoSearch ? "自动搜索" : "手动搜索") + "）");
        new Thread(new Runnable() {
            @Override public void run() {
                int r;
                try {
                    r = com.express.helper.voice.PickAccessService.pasteClipboardFromFloat(
                            autoSearch, inputId, searchText, target);
                } catch (Throwable t) {
                    r = 0;
                    Store.log(CaptureService.this, "悬浮球双击异常: " + t.getMessage());
                }
                switch (r) {
                    case -1: showToast("上一次双击操作还在进行，请稍候"); break;
                    case 2: showToast("已粘贴并自动搜索"); break;
                    case 1: showToast("已粘贴到搜索框，请手动点搜索"); break;
                    case 3: showToast("已粘贴，但自动搜索未触发，请手动点搜索"); break;
                    default: showToast("粘贴失败：请确认在行者待取件页面且剪贴板有内容");
                }
                Store.log(CaptureService.this, "悬浮球双击结果码=" + r);
            }
        }, "FloatDoubleTap").start();
    }

    /** 仅调试包使用：通过调试广播手动触发一次“开始识别”。 */
    public void debugTriggerCapture() {
        handleStartCommand("debug");
    }

    /** 所有触发入口（广播 / 服务刚连上 / 无障碍事件兜底）都走这里。 */
    private void handleStartCommand(String source) {
        Store.log(this, "收到开始识别指令（" + source + "）");
        // v1.62：每轮识别开始前清空坐标诊断文件，只留本轮真实坐标。
        try {
            java.io.File dir = getExternalFilesDir(null);
            if (dir != null) { java.io.File f = new java.io.File(dir, "coords_dump.txt"); if (f.exists()) f.delete(); }
        } catch (Exception ignored) {}
        boolean hadFlag = Store.consumeCaptureRequest(this);
        if (!hadFlag) Store.log(this, "请求标志为空，按本次指令继续");
        long delay = parseLong(Store.getPref(this, "delaySec", "3"), 3) * 1000L;
        scheduleCapture(delay);
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        Store.log(this, "无障碍服务已连接");
        try {
            IntentFilter f = new IntentFilter(ACTION_START);
            f.addAction(ACTION_TOGGLE_FLOAT);
            f.addAction(ACTION_LEARN);
            f.addAction(ACTION_DUMP_COORDS);
            // Android 14（targetSdk 34）要求动态注册非系统广播必须显式指定导出标志，
            // 否则抛 "One of RECEIVER_EXPORTED or RECEIVER_NOT_EXPORTED..."，
            // 导致开始识别指令收不到。本广播只在本 App 内部使用，不导出。
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                registerReceiver(trigger, f, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(trigger, f);
            }
            Store.log(this, "广播接收器已注册");
        } catch (Exception e) {
            Store.log(this, "广播注册失败: " + e.getMessage());
        }
        if (Store.hasCaptureRequest(this)) {
            handleStartCommand("服务连接时发现了待处理请求");
        }
        if (Store.hasLearnRequest(this)) {
            Store.log(this, "服务连接时发现了待处理的学习请求");
            scheduleLearn();
        }
        // 悬浮球跟随偏好显示（服务重连/重启后也要恢复）
        syncFloatBall();
        // v1.67：语音打印与本服务共用同一个无障碍授权，挂载语音的自动操作能力。
        // 语音模块本身不再是独立的 AccessibilityService，全部委托给本服务执行。
        try {
            com.express.helper.voice.PickAccessService.attach(this);
            Store.log(this, "语音打印能力已挂载到本服务");
        } catch (Throwable t) {
            Store.log(this, "语音打印能力挂载失败: " + t.getMessage());
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // v1.44：屏幕旋转/分辨率变化后，把悬浮球重新吸附到新屏幕边缘，避免跑到屏外。
        if (floatBall != null && floatBall.isShowing()) {
            floatBall.reposition();
            Store.log(this, "屏幕配置变化，悬浮球已重新定位");
        }
    }

    @Override
    public void onDestroy() {
        capturing = false; // v1.24：服务被系统重建后不能留下卡住的旧状态
        floatHiddenByCapture = false; // v1.56：服务重建后由 syncFloatBall 按偏好重新决定
        if (floatBall != null) { floatBall.hide(); floatBall = null; } // v1.32：服务销毁一并移除悬浮球
        try { unregisterReceiver(trigger); } catch (Exception ignored) {}
        try { com.express.helper.voice.PickAccessService.detach(this); } catch (Throwable ignored) {}
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // v1.32：无论是否在抓取，都记下当前前台包名，供悬浮球判断“助手是否在前台”。
        String pkgNow = event.getPackageName() == null ? "" : event.getPackageName().toString();
        if (!android.text.TextUtils.isEmpty(pkgNow)) foregroundPkg = pkgNow;
        // v1.45：学习请求兜底——广播丢失时靠这个触发（与抓取标志互斥处理）。
        if (!capturing && Store.hasLearnRequest(this)) {
            String targetPkg = Store.getPref(this, "targetPackage", "");
            if (!TextUtils.isEmpty(targetPkg) && targetPkg.equals(pkgNow)) {
                scheduleLearn();
                return;
            }
        }
        if (capturing || !Store.hasCaptureRequest(this)) return;
        String pkg = pkgNow;
        String target = Store.getPref(this, "targetPackage", "");
        if (TextUtils.isEmpty(target) || target.equals(pkg) || TextUtils.isEmpty(pkg)) {
            handleStartCommand("无障碍事件兜底（当前=" + pkg + "）");
        }
    }

    @Override public void onInterrupt() {
        // 系统打断手势时记一笔；真正的收尾交给看门狗，避免半途卡死。
        if (capturing) Store.log(this, "手势被系统打断，等待看门狗或手势回调继续");
    }

    private static long parseLong(String s, long def) {
        try { return Long.parseLong(s.trim()); } catch (Exception e) { return def; }
    }

    // ============ v1.45：学习待取件界面 / 页面校验 ============

    /** 学习请求轮询次数与间隔（最多等约6秒让行者到前台）。 */
    private int learnWaitCount = 0;
    private final Runnable learnWait = new Runnable() {
        @Override public void run() {
            String target = Store.getPref(CaptureService.this, "targetPackage", "");
            AccessibilityNodeInfo root = getRootInActiveWindow();
            CharSequence fg = root == null ? null : root.getPackageName();
            boolean ready = TextUtils.isEmpty(target)
                    || fg == null || TextUtils.isEmpty(fg.toString())
                    || target.equals(fg.toString());
            if (!ready && learnWaitCount < 20) {
                learnWaitCount++;
                if (learnWaitCount == 1) {
                    Store.log(CaptureService.this, "学习：等待行者到前台, 当前=" + fg);
                }
                handler.postDelayed(this, 300);
                return;
            }
            Store.log(CaptureService.this, "学习：前台确认通过，开始读屏提取界面标记");
            doLearn();
        }
    };

    /** 启动学习流程：消费请求标志，等目标App到前台后读屏。 */
    private void scheduleLearn() {
        Store.consumeLearnRequest(this);
        learnWaitCount = 0;
        if (capturing) {
            Store.log(this, "正在识别中，暂不学习，请稍后再试");
            showToast("正在识别中，识别完成后再学习界面");
            return;
        }
        showToast("请在行者的“待取件”列表页面稍候，正在学习…");
        handler.removeCallbacks(learnWait);
        handler.postDelayed(learnWait, 800);
    }

    /** 读一屏，提取页面标记词（搜索框/三个选项卡等关键文字）保存为模板。 */
    private void doLearn() {
        try {
            List<TextNode> nodes = readNodes();
            if (nodes.isEmpty()) {
                Store.log(this, "学习失败：未读到任何文字，请确保在待取件列表页");
                showToast("学习失败：没读到页面内容，请在待取件列表重试");
                sendBroadcast(new Intent(ACTION_LEARN_DONE).putExtra("ok", false));
                return;
            }
            String markers = extractMarkers(nodes);
            if (TextUtils.isEmpty(markers)) {
                Store.log(this, "学习失败：未提取到有效标记词");
                showToast("学习失败：这个页面没有可识别的选项文字");
                sendBroadcast(new Intent(ACTION_LEARN_DONE).putExtra("ok", false));
                return;
            }
            Store.saveUiTemplate(this, markers);
            Store.log(this, "学习完成，标记词=" + markers);
            showToast("已记住当前页面，之后识别会先在同页面校验");
            sendBroadcast(new Intent(ACTION_LEARN_DONE).putExtra("ok", true));
        } catch (Exception e) {
            Store.log(this, "学习异常: " + e.getMessage());
            showToast("学习失败，请重试");
            sendBroadcast(new Intent(ACTION_LEARN_DONE).putExtra("ok", false));
        }
    }

    /**
     * 从读到的文字里挑"页面标记词"：短的、稳定的界面文字，
     * 如"待取件""已取件""已取件跟踪""搜索"这类，排除长句、数字、倒计时。
     * 只取前若干个短词，按出现顺序拼接，作为页面指纹。
     */
    private String extractMarkers(List<TextNode> nodes) {
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (TextNode n : nodes) {
            String t = n.text == null ? "" : n.text.trim();
            if (t.length() < 2 || t.length() > 8) continue;
            // 排除纯数字、含冒号时间、含"剩余/分钟/小时"等动态内容
            if (t.matches(".*\\d.*")) continue;
            if (t.contains("剩余") || t.contains("分钟") || t.contains("小时")) continue;
            if (t.indexOf(':') >= 0 || t.indexOf('：') >= 0) continue;
            // 排除空白与纯符号
            boolean hasCn = false;
            for (int i = 0; i < t.length(); i++) {
                char ch = t.charAt(i);
                if (ch >= 0x4e00 && ch <= 0x9fff) { hasCn = true; break; }
            }
            if (!hasCn) continue;
            if (sb.length() > 0) sb.append('|');
            sb.append(t);
            count++;
            if (count >= 24) break;
        }
        return sb.toString();
    }

    /**
     * 校验当前页面是否就是学习过的待取件列表。
     * 命中任一标记词即视为同一页面（宽松匹配，避免列表刷新导致个别词变化误判）；
     * 一个都没命中才判定"页面不对"。
     */
    private boolean pageMatches(String template, List<TextNode> nodes) {
        if (TextUtils.isEmpty(template)) return true; // 没学习过，不校验
        String[] marks = template.split("\\|");
        StringBuilder cur = new StringBuilder();
        for (TextNode n : nodes) {
            String t = n.text == null ? "" : n.text.trim();
            cur.append('|').append(t);
        }
        String all = cur.toString();
        for (String m : marks) {
            if (m.length() >= 2 && all.indexOf('|' + m + '|') >= 0) return true;
        }
        return false;
    }

    /** 页面不对：停止抓取（不下拉、不上滑）、消费请求、发广播让界面弹提示。 */
    private void abortWrongPage() {
        capturing = false;
        restoreFloatAfterCapture();
        gestureInFlight = false;
        gestureSeq++;
        handler.removeCallbacksAndMessages(null);
        Store.consumeCaptureRequest(this);
        Store.log(this, "页面校验失败：当前不是学习过的待取件列表，已停止识别（未滑动）");
        // 先把助手拉回前台，再让它在前台弹窗（后台 Activity 直接弹窗会不可见/抛异常）。
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        i.putExtra("show_wrong_page", true);
        try { startActivity(i); } catch (Exception e) { Store.log(this, "拉回助手失败: " + e.getMessage()); }
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                sendBroadcast(new Intent(ACTION_WRONG_PAGE));
            }
        }, 500);
    }

    private void scheduleCapture(long delayMs) {
        if (capturing) {
            // v1.24：频繁前后台切换可能让上一轮手势回调永久丢失、capturing 卡在 true，
            // 之后每次点“开始识别”都被“已在抓取中”挡掉，看起来就是不滑动。
            // 超过 60 秒无结束的轮次直接判定为卡死，重置状态后重新抓。
            if (System.currentTimeMillis() - captureStartMs < STUCK_MS) {
                Store.log(this, "已在抓取中，忽略本次指令");
                return;
            }
            Store.log(this, "上一轮抓取超过60秒未结束，判定为卡死并重新开始");
            capturing = false;
        }
        capturing = true;
        hideFloatForCapture(); // v1.56：识别期间收起悬浮球，结束后按原开关恢复
        captureStartMs = System.currentTimeMillis();
        lastProgressMs = captureStartMs;
        screens.clear();
        scrollIndex = 0;
        noChangeCount = 0;
        lastSignature = "";
        topLastSig = "";
        retryCount = 0;
        gestureInFlight = false;
        gestureSeq++; // 让上一轮遗留的手势回调全部失效
        waitCount = 0;
        handler.removeCallbacksAndMessages(null);
        Store.log(this, "计划 " + delayMs + "ms 后开始抓取");
        showToast("正在准备读取屏幕…");
        handler.postDelayed(waitAndCapture, Math.max(0, delayMs));
        handler.postDelayed(watchdog, 5000);
    }

    /** 抓取前确认目标APP已到前台；最多再等约6秒，超时也强制抓。 */
    private final Runnable waitAndCapture = new Runnable() {
        @Override public void run() {
            String target = Store.getPref(CaptureService.this, "targetPackage", "");
            AccessibilityNodeInfo root = getRootInActiveWindow();
            CharSequence fg = root == null ? null : root.getPackageName();
            boolean ready = TextUtils.isEmpty(target)
                    || fg == null || TextUtils.isEmpty(fg.toString())
                    || target.equals(fg.toString());
            if (!ready && waitCount < 20) {
                waitCount++;
                if (waitCount == 1) Store.log(CaptureService.this, "等待目标APP到前台, 当前=" + fg + ", 目标=" + target);
                handler.postDelayed(this, 300);
                return;
            }
            Store.log(CaptureService.this, "前台确认通过(root=" + (root != null) + ", fg=" + fg + ")");

            // v1.45：若学习过界面模板，先读一屏校验是否就在待取件列表。
            // 不匹配就不下拉、不上滑，直接中止并弹窗提示；没学习过则照常识别（功能非强制）。
            String template = Store.loadUiTemplate(CaptureService.this);
            if (!TextUtils.isEmpty(template)) {
                List<TextNode> nowNodes = readNodes();
                boolean match = pageMatches(template, nowNodes);
                Store.log(CaptureService.this, "页面校验：模板标记数=" + template.split("\\|").length
                        + "，当前读到" + nowNodes.size() + "个文字，匹配=" + match);
                if (!match) {
                    abortWrongPage();
                    return;
                }
            }

            showToast("开始读取屏幕，请勿操作手机…");
            // v1.43：置顶改由用户手动完成（跳转前有提示），不再自动点时钟/连续下滑。
            // 保留下拉刷新：刷新完成、列表稳定后才开始读屏上滑。
            Store.log(CaptureService.this, "步骤1：准备回顶并下拉刷新");
            pullToRefresh(new Runnable() {
                @Override public void run() {
                    Store.log(CaptureService.this, "步骤2：刷新等待完成，开始读屏识别");
                    captureOneScreen(false);
                }
            });
        }
    };

    /**
     * countStable=true：这次读屏发生在手势“成功完成”之后，可以用于判定是否到底。
     * countStable=false：手势取消/超时兜底，或刚开始抓取，只收集内容，不判定到底。
     */
    private void captureOneScreen(boolean countStable) {
        if (!capturing) {
            Store.log(this, "抓取已结束，忽略迟到的读屏回调");
            return;
        }
        lastProgressMs = System.currentTimeMillis(); // 看门狗：有进展
        captureScreenNodes(countStable, readNodes());
    }

    /**
     * v1.78：把“读屏”和“处理一屏”拆开。停稳检测本身就拿着最新的节点，
     * 直接复用，省掉一次整树遍历；原 captureOneScreen 行为保持不变。
     */
    private void captureScreenNodes(boolean countStable, List<TextNode> nodes) {
        if (!capturing) return;
        if (nodes == null || nodes.isEmpty()) {
            Store.log(this, "第" + (screens.size() + 1) + "屏：未读到任何文字，结束");
            finishCapture(screens.size());
            return;
        }

        screens.add(nodes);
        // v1.62：识别时把本屏真实坐标追加到诊断文件（校准切块阈值用）。
        // v1.78：默认不再每屏写盘（主线程 IO 拖慢识别），仅当开关 dumpScreenCoords=1 时才写。
        if ("1".equals(Store.getPref(this, "dumpScreenCoords", "0"))) {
            appendScreenCoords(screens.size(), nodes);
        }
        String sig = signature(nodes);
        if (countStable) {
            if (sig.equals(lastSignature)) noChangeCount++;
            else noChangeCount = 0;
        } else if (!sig.equals(lastSignature)) {
            noChangeCount = 0; // 有变化说明列表确实动了，清空误判
        }
        lastSignature = sig;

        Store.log(this, "第" + screens.size() + "屏：读到" + nodes.size() + "个文字（读屏" + lastReadCostMs
                + "ms），首个='" + nodes.get(0).text
                + "'，连续无变化=" + noChangeCount + (countStable ? "" : "（本次不计入到底判定）"));

        int maxScroll = (int) parseLong(Store.getPref(this, "maxScroll", "60"), 60);
        if (noChangeCount >= STABLE_LIMIT) {
            Store.log(this, "已自动识别列表到底：连续" + noChangeCount + "次成功上滑后屏幕内容无变化，停止滑动");
            finishCapture(screens.size());
            return;
        }
        if (scrollIndex >= maxScroll) {
            Store.log(this, "抓取结束：达到设置的最多滑动次数 " + maxScroll + "，scrollIndex=" + scrollIndex);
            finishCapture(screens.size());
            return;
        }

        scrollIndex++;
        retryCount = 0;
        Store.log(this, "准备第" + scrollIndex + "次上滑");
        swipeUp();
    }

    private void finishCapture(int count) {
        if (!capturing) return; // 幂等：只完成一次
        capturing = false;
        restoreFloatAfterCapture();
        gestureInFlight = false;
        gestureSeq++;
        handler.removeCallbacksAndMessages(null);
        Store.consumeCaptureRequest(this);
        List<Customer> found = Parser.parse(this, screens, getScreenHeight(), getScreenWidth());
        Store.mergeCaptured(this, found);
        // v1.57：历史只记“清除已勾选”的已取件，抓取快照不再写入。
        // v1.23：本次没扫到但仍保留的订单数（淡黄待核），写进日志方便核对漏取风险。
        int warnCount = 0;
        for (Customer x : Store.loadCustomers(this)) if (x.vanished && !x.done) warnCount++;
        int totalPieces = 0;
        StringBuilder detail = new StringBuilder();
        StringBuilder allDetail = new StringBuilder();
        for (Customer x : found) {
            int c = Math.max(1, x.count);
            totalPieces += c;
            if (c > 1) detail.append(x.name).append("×").append(c).append(' ');
            allDetail.append(x.name).append("×").append(c).append('[')
                    .append(x.roomLabel == null ? "-" : x.roomLabel).append("] ");
        }
        Store.log(this, "完成：共" + count + "屏，解析" + found.size() + "户，合计" + totalPieces
                + "件；多件明细：" + (detail.length() == 0 ? "无" : detail.toString()));
        // v1.16：输出每户明细（姓名×件数[房号]），件数再有出入可直接定位到户。
        Store.log(this, "逐户明细：" + (allDetail.length() == 0 ? "无" : allDetail.toString()));
        Store.log(this, "淡黄待核（行者已消失、保留在清单）：" + warnCount + "户");
        showToast("识别完成：" + found.size() + " 户 / " + totalPieces + " 件"
                + (warnCount > 0 ? "，淡黄 " + warnCount + " 条" : ""));
        sendBroadcast(new Intent(ACTION_DONE));
    }

    private void showToast(final String msg) {
        handler.post(new Runnable() {
            @Override public void run() {
                Toast.makeText(CaptureService.this, msg, Toast.LENGTH_SHORT).show();
            }
        });
    }

    private String signature(List<TextNode> nodes) {
        StringBuilder sb = new StringBuilder();
        for (TextNode n : nodes) sb.append(n.text).append('|');
        return sb.toString();
    }

    /** v1.79：最近一次 readNodes() 耗时（毫秒），写进每屏日志便于观察。 */
    private long lastReadCostMs = 0;
    private int readScreenW = 1080;
    private int readScreenH = 2000;

    private List<TextNode> readNodes() {
        long t0 = System.currentTimeMillis();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        List<TextNode> nodes = new ArrayList<>();
        if (root != null) {
            readScreenW = getScreenWidth();
            readScreenH = getScreenHeight();
            collectText(root, 0, nodes);
        }
        lastReadCostMs = System.currentTimeMillis() - t0;
        return nodes;
    }

    /**
     * v1.62 诊断：把当前屏幕所有文字节点的真实坐标、相邻 gap、depth 写到外部文件。
     * 用识别时同一种 readNodes() 数据，避免 uiautomator 被倒计时动画卡住拿不到。
     * 输出：/sdcard/Android/data/com.express.helper/files/coords_dump.txt（adb 可直接 pull）。
     */
    private void dumpCoords() {
        try {
            List<TextNode> ns = readNodes();
            StringBuilder sb = new StringBuilder();
            sb.append("==== DUMP (broadcast) ====\n");
            sb.append(formatCoords(ns));
            writeCoordsFile(sb.toString(), false);
            Store.log(this, "dumpCoords 完成: " + ns.size() + " 节点");
        } catch (Exception e) {
            Store.log(this, "dumpCoords 失败: " + e.getMessage());
        }
    }

    /** v1.62：识别读屏时追加一屏坐标（不覆盖之前识别进程写的坐标）。 */
    private void appendScreenCoords(int screenNo, List<TextNode> ns) {
        try {
            StringBuilder sb = new StringBuilder();
            sb.append("==== SCREEN ").append(screenNo).append(" ====\n");
            sb.append(formatCoords(ns));
            writeCoordsFile(sb.toString(), true);
        } catch (Exception ignored) {}
    }

    /** v1.62：把节点按 top 排序，输出 top/bottom/height/left/right/gap/depth/text。 */
    private String formatCoords(List<TextNode> ns) {
        java.util.Collections.sort(ns, new java.util.Comparator<TextNode>() {
            @Override public int compare(TextNode a, TextNode b) { return a.top - b.top; }
        });
        StringBuilder sb = new StringBuilder();
        sb.append("VIEW ").append(getResources().getDisplayMetrics().widthPixels)
          .append("x").append(getResources().getDisplayMetrics().heightPixels)
          .append(" pkg=").append(foregroundPkg)
          .append(" nodes=").append(ns.size()).append("\n");
        sb.append("#|top|bottom|h|left|right|gap|depth|text\n");
        int prevBottom = -1;
        for (int i = 0; i < ns.size(); i++) {
            TextNode n = ns.get(i);
            int gap = prevBottom < 0 ? -1 : (n.top - prevBottom);
            sb.append(i).append('|').append(n.top).append('|').append(n.bottom)
              .append('|').append(n.bottom - n.top).append('|').append(n.left)
              .append('|').append(n.right).append('|').append(gap)
              .append('|').append(n.depth).append('|')
              .append(n.text.replace('\n', ' ')).append('\n');
            if (n.bottom > prevBottom) prevBottom = n.bottom;
        }
        return sb.toString();
    }

    private void writeCoordsFile(String content, boolean append) {
        try {
            java.io.File dir = getExternalFilesDir(null);
            if (dir == null) return;
            java.io.File f = new java.io.File(dir, "coords_dump.txt");
            java.io.FileWriter w = new java.io.FileWriter(f, append);
            w.write(content);
            w.close();
        } catch (Exception ignored) {}
    }

    private void collectText(AccessibilityNodeInfo node, int depth, List<TextNode> out) {
        if (node == null || depth > 28 || out.size() > 2500) return;
        try {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            // v1.79：横向完全在屏外的子树（行者列表 ViewPager 的左右侧页）整棵跳过。
            // 旧版会一路 getChild 遍历侧页里 100 多个节点、读完再在解析阶段丢弃，
            // 这些跨进程调用占了读屏耗时的大头。左右侧页最终不会进入结果，跳过不影响解析。
            if (r.left >= readScreenW || r.right <= 0) return;
            CharSequence t = node.getText();
            if (t != null && t.length() > 0) {
                String cls = node.getClassName() == null ? "" : node.getClassName().toString();
                out.add(new TextNode(t.toString().trim(), r.left, r.top, r.right, r.bottom, cls, depth));
            }
            int count = node.getChildCount();
            for (int i = 0; i < count; i++) {
                collectText(node.getChild(i), depth + 1, out);
            }
        } catch (Exception ignored) {}
    }

    /** 下拉刷新后再确认屏幕稳定（最多再等2秒），避免动画未结束就滑动。 */
    private void waitListStable(final int seq, final Runnable next, final int waited) {
        if (seq != gestureSeq || !capturing) return;
        String sig = signature(readNodes());
        if (sig.equals(topLastSig)) {
            Store.log(this, "列表已回顶并稳定，开始读屏（额外等待 " + waited + "ms）");
            next.run();
            return;
        }
        topLastSig = sig;
        if (waited >= 2000) {
            Store.log(this, "回顶稳定检查超时，开始读屏");
            next.run();
            return;
        }
        handler.postDelayed(new Runnable() {
            @Override public void run() { waitListStable(seq, next, waited + 300); }
        }, 300);
    }

    /**
     * v1.90：开始识别前的下拉刷新改为「先把列表滚回顶部 → 在列表正文区真实下拉 → 轮询刷新标题」。
     * 旧版从 y=0.22H 起手，正好卡在列表最上沿（搜索框/标签/筛选条边界），下拉会被顶部区域吃掉，
     * 实际不会触发刷新；且只是盲等固定毫秒，等完了刷新可能还没开始。
     */
    private static final int PULL_MAX_ATTEMPTS = 3;
    private static final long PULL_REFRESH_TIMEOUT_MS = 6000L;
    private static final long PULL_FALLBACK_WAIT_MS = 2200L;
    private static final String[] PULL_REFRESHING_TEXTS = {"正在刷新", "加载中", "拼命加载"};
    private static final String[] PULL_DONE_TEXTS = {"刷新完成", "上次更新", "刷新成功"};

    private void pullToRefresh(final Runnable next) {
        final int seq = gestureSeq;
        Store.log(this, "步骤1：列表回顶后下拉刷新（滑速=" + captureSpeed() + "）");
        scrollListToTopThen(seq, next, 0, "");
    }

    /**
     * 用无障碍“向后翻页”把列表滚回顶部，直到可见项签名不再变化（到顶）或没有列表节点。
     * 注意：RecyclerView 即使已在顶部，performAction 也可能返回 true，所以必须用“滚动前后内容是否变化”判断到顶。
     */
    private void scrollListToTopThen(final int seq, final Runnable next, final int steps, final String prevSig) {
        if (seq != gestureSeq || !capturing) return;
        if (steps >= 80) {
            Store.log(this, "列表回顶步数达上限(" + steps + ")，直接下拉");
            pullAfterTop(seq, next, steps);
            return;
        }
        AccessibilityNodeInfo list = findVisibleList();
        if (list == null) {
            if (steps > 0) Store.log(this, "找不到可见列表节点，按已回顶处理（" + steps + " 步）");
            pullAfterTop(seq, next, steps);
            return;
        }
        String sig = listVisibleSignature(list);
        if (steps > 0 && !sig.isEmpty() && sig.equals(prevSig)) {
            Store.log(this, "列表已回顶（" + steps + " 步）");
            pullAfterTop(seq, next, steps);
            return;
        }
        boolean moved = false;
        try { moved = list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD); } catch (Exception ignored) {}
        if (!moved) {
            Store.log(this, "列表无法继续向后翻页，按已回顶处理（" + steps + " 步）");
            pullAfterTop(seq, next, steps);
            return;
        }
        handler.postDelayed(new Runnable() {
            @Override public void run() { scrollListToTopThen(seq, next, steps + 1, sig); }
        }, 140);
    }

    /** 当前可见列表项的签名（位置 + 文本），用于判断一次“向后翻页”是否真的滚动了。 */
    private String listVisibleSignature(AccessibilityNodeInfo list) {
        try {
            int n = list.getChildCount();
            if (n <= 0) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < n && i < 8; i++) {
                AccessibilityNodeInfo c = list.getChild(i);
                if (c == null) continue;
                Rect r = new Rect();
                c.getBoundsInScreen(r);
                sb.append(r.top).append(',').append(r.bottom).append(';');
                CharSequence t = c.getText();
                if (t != null && t.length() > 0) sb.append(t.subSequence(0, Math.min(12, t.length())));
                sb.append('|');
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 回顶后稍等惯性停稳（有滚动过必须等 260ms，否则下拉会被列表吃掉）。 */
    private void pullAfterTop(final int seq, final Runnable next, final int topSteps) {
        if (seq != gestureSeq || !capturing) return;
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                if (seq != gestureSeq || !capturing) return;
                doPullRefresh(seq, next, 1, topSteps);
            }
        }, topSteps > 0 ? 260L : 0L);
    }

    /** 在列表正文区下拉一次；起手 0.34H 避开顶部标签/筛选条，回顶后或重试用更大幅度。 */
    private void doPullRefresh(final int seq, final Runnable next, final int attempt, final int topSteps) {
        if (seq != gestureSeq || !capturing) return;
        try {
            int w = getScreenWidth();
            int h = getScreenHeight();
            int x = w / 2;
            int startY = (int) (h * 0.34f);
            float distance = (attempt == 1 && topSteps == 0) ? 0.35f : 0.50f;
            int endY = Math.min(h - 240, startY + (int) (h * distance));
            if (endY - startY < 240) endY = Math.min(h - 80, startY + 300);
            Path path = new Path();
            path.moveTo(x, startY);
            path.lineTo(x, endY);
            GestureDescription.StrokeDescription stroke =
                    new GestureDescription.StrokeDescription(path, 0, 320);
            GestureDescription gesture = new GestureDescription.Builder().addStroke(stroke).build();
            final long startedAt = System.currentTimeMillis();
            boolean ok = dispatchGesture(gesture, new AccessibilityService.GestureResultCallback() {
                @Override public void onCompleted(GestureDescription gd) {
                    handler.postDelayed(new Runnable() {
                        @Override public void run() {
                            watchPullRefresh(seq, next, attempt, topSteps, startedAt, false, "");
                        }
                    }, 60);
                }
                @Override public void onCancelled(GestureDescription gd) {
                    Store.log(CaptureService.this, "下拉刷新手势被取消（第" + attempt + "次）");
                    handler.postDelayed(new Runnable() {
                        @Override public void run() {
                            watchPullRefresh(seq, next, attempt, topSteps, startedAt, false, "");
                        }
                    }, 60);
                }
            }, handler);
            Store.log(this, "下拉刷新手势（第" + attempt + "次）分发=" + ok + " (" + x + "," + startY + ")->(" + x + "," + endY + ") 回顶步数=" + topSteps);
            if (!ok) finishRefreshPhase(seq, next);
        } catch (Exception e) {
            Store.log(this, "下拉刷新异常: " + e.getMessage());
            finishRefreshPhase(seq, next);
        }
    }

    /** 轮询 srl_classics_title：等出现“正在刷新/加载中”，再等它消失或变“刷新完成”；没触发就重拉。 */
    private void watchPullRefresh(final int seq, final Runnable next, final int attempt,
                                  final int topSteps, final long startedAt,
                                  final boolean sawRefreshing, final String lastTitle) {
        if (seq != gestureSeq || !capturing) return;
        long elapsed = System.currentTimeMillis() - startedAt;
        String title = refreshTitleText();
        if (title == null) {
            long wait = Math.max(0L, PULL_FALLBACK_WAIT_MS - elapsed);
            Store.log(this, "未找到刷新标题控件，按固定等待 " + wait + "ms 后读屏");
            handler.postDelayed(new Runnable() {
                @Override public void run() { finishRefreshPhase(seq, next); }
            }, wait);
            return;
        }
        if (!title.equals(lastTitle)) {
            Store.log(this, "刷新检测：+" + elapsed + "ms 标题=“" + title + "”");
        }
        boolean refreshing = containsAny(title, PULL_REFRESHING_TEXTS);
        boolean done = containsAny(title, PULL_DONE_TEXTS);
        if (refreshing) {
            if (!sawRefreshing) {
                Store.log(this, "下拉刷新已触发（+" + elapsed + "ms，标题=“" + title + "”），等待刷新完成");
            }
            if (elapsed >= PULL_REFRESH_TIMEOUT_MS) {
                Store.log(this, "下拉刷新等待超时（" + elapsed + "ms），开始读屏");
                finishRefreshPhase(seq, next);
                return;
            }
            handler.postDelayed(new Runnable() {
                @Override public void run() {
                    watchPullRefresh(seq, next, attempt, topSteps, startedAt, true, title);
                }
            }, 80);
            return;
        }
        if (sawRefreshing || done) {
            Store.log(this, "下拉刷新完成（+" + elapsed + "ms 观察到“" + title + "”），稍等列表落定");
            handler.postDelayed(new Runnable() {
                @Override public void run() { finishRefreshPhase(seq, next); }
            }, 180);
            return;
        }
        // 标题还停在“下拉可以刷新”之类的静止文案：没进入刷新态
        if (elapsed >= 850 && attempt < PULL_MAX_ATTEMPTS) {
            Store.log(this, "下拉后 " + elapsed + "ms 仍未进入刷新态（标题=“" + title + "”），再拉一次");
            doPullRefresh(seq, next, attempt + 1, topSteps);
            return;
        }
        if (elapsed >= 1000 && attempt >= PULL_MAX_ATTEMPTS) {
            Store.log(this, "下拉 " + attempt + " 次仍未进入刷新态，按固定等待结束");
            finishRefreshPhase(seq, next);
            return;
        }
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                watchPullRefresh(seq, next, attempt, topSteps, startedAt, sawRefreshing, title);
            }
        }, 70);
    }

    /** 刷新结束：重置列表稳定基准，确认停稳后再开始读屏。 */
    private void finishRefreshPhase(final int seq, final Runnable next) {
        if (seq != gestureSeq || !capturing) return;
        topLastSig = "";
        waitListStable(seq, next, 0);
    }

    private static boolean containsAny(String text, String[] keys) {
        if (text == null) return false;
        for (String k : keys) if (text.contains(k)) return true;
        return false;
    }

    /** 当前屏可见的列表容器（行者 ViewPager 三个同名 common_recycler，只取在屏幕内的那个）。 */
    private AccessibilityNodeInfo findVisibleList() {
        String target = Store.getPref(this, "targetPackage", "");
        if (TextUtils.isEmpty(target)) return null;
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null || root.getPackageName() == null) return null;
            if (!target.equals(root.getPackageName().toString())) return null;
            List<AccessibilityNodeInfo> hits = root.findAccessibilityNodeInfosByViewId(target + ":id/common_recycler");
            if (hits == null || hits.isEmpty()) return null;
            int sw = getScreenWidth();
            int sh = getScreenHeight();
            AccessibilityNodeInfo best = null;
            int bestArea = 0;
            for (AccessibilityNodeInfo n : hits) {
                if (!n.isVisibleToUser()) continue;
                Rect r = new Rect();
                n.getBoundsInScreen(r);
                if (r.width() <= 0 || r.height() <= 300) continue;
                if (r.right <= 0 || r.left >= sw || r.bottom <= 0 || r.top >= sh) continue;
                int area = r.width() * r.height();
                if (area > bestArea) { bestArea = area; best = n; }
            }
            return best;
        } catch (Exception e) {
            return null;
        }
    }

    /** 读取下拉刷新指示器标题（SmartRefreshLayout 的 srl_classics_title）；当前页首标题优先，没有该控件返回 null。 */
    private String refreshTitleText() {
        String target = Store.getPref(this, "targetPackage", "");
        if (TextUtils.isEmpty(target)) return null;
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null || root.getPackageName() == null) return null;
            if (!target.equals(root.getPackageName().toString())) return null;
            List<AccessibilityNodeInfo> hits = root.findAccessibilityNodeInfosByViewId(target + ":id/srl_classics_title");
            if (hits == null || hits.isEmpty()) return null;
            int sw = getScreenWidth();
            int sh = getScreenHeight();
            String fallback = null;
            for (AccessibilityNodeInfo n : hits) {
                String t = n.getText() == null ? "" : n.getText().toString();
                Rect r = new Rect();
                n.getBoundsInScreen(r);
                boolean onScreenHeader = r.left >= 0 && r.left < sw && r.right > 0
                        && r.top >= 0 && r.top < sh - 80;
                if (onScreenHeader) return t;
                if (fallback == null) fallback = t;
            }
            return fallback;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * v1.47：识别滑速档位。
     * 只调整“等待时长”，不改手势本身（stroke 450/600ms 不动）与滑动步长，
     * 因此不影响识别内容，只影响快慢。默认 normal＝旧版行为。
     *  - fast：下拉等待 ×0.55，上滑后等待 ×0.5（旧机提速）
     *  - steady：下拉等待 ×1.45，上滑后等待 ×1.5（慢机更稳）
     */
    private String captureSpeed() {
        // 识别滑速固定为快速档（原设置选项已移除）
        return "fast";
    }

    /**
     * v1.79：手势末尾已带 100ms 原地静止段（continueStroke），松手速度≈0，不会 fling；
     * 手势完成回调时列表已经停稳，只需要极短缓冲等最后一帧绘制/布局落下。
     * 旧版 v1.78 的“反复读屏探测停稳”不划算：每次 readNodes() 是整棵无障碍树跨进程遍历，
     * 一次就要几百毫秒，探两三次比原来的固定等待还慢。
     */
    private long afterSwipeDelayMs() {
        String sp = captureSpeed();
        if ("fast".equals(sp)) return 50;
        if ("steady".equals(sp)) return 180;
        return 90;
    }

    /** 上滑：用较长时长和中间区域，等待手势完成回调后再抓下一屏。 */
    private void swipeUp() {
        final int seq = ++gestureSeq;
        lastProgressMs = System.currentTimeMillis(); // 看门狗：已发出手势
        try {
            int w = getResources().getDisplayMetrics().widthPixels;
            int h = getResources().getDisplayMetrics().heightPixels;
            // v1.14：步长从 50% 屏高缩到约 38%，相邻两屏保留更多重叠，
            // 避免卡片正好夹在两屏之间被漏读（用户反馈少算 5 件）。
            int startY = (int)(h * 0.78f);
            int endY = (int)(h * 0.40f);

            Path path = new Path();
            path.moveTo(w * 0.5f, startY);
            path.lineTo(w * 0.5f, startY - (startY - endY) / 3);
            path.lineTo(w * 0.5f, endY + (startY - endY) / 3);
            path.lineTo(w * 0.5f, endY);

            // v1.78：手势时长 450ms -> 300ms 提速；末尾用 continueStroke 在同一位置
            // 静止约 100ms 再抬手，让松手速度接近 0，避免快速拖动触发惯性 fling 冲过头漏屏。
            GestureDescription.StrokeDescription stroke =
                    new GestureDescription.StrokeDescription(path, 0, 300, true);
            Path hold = new Path();
            hold.moveTo(w * 0.5f, endY);
            hold.lineTo(w * 0.5f, endY - 1);
            // 注意：continueStroke 的 startTime 是相对手势起点的绝对时间，
            // 必须从上一段结束的 300ms 开始；写 0 会让手势 100ms 就结束（屏幕几乎不动）。
            GestureDescription.StrokeDescription settle =
                    stroke.continueStroke(hold, 300, 100, false);
            GestureDescription gesture = new GestureDescription.Builder()
                    .addStroke(stroke).addStroke(settle).build();

            gestureInFlight = true;
            boolean dispatched = dispatchGesture(gesture, new AccessibilityService.GestureResultCallback() {
                @Override public void onCompleted(GestureDescription gd) {
                    if (seq != gestureSeq || !capturing) {
                        Store.log(CaptureService.this, "上滑完成回调已过期，忽略");
                        return;
                    }
                    gestureInFlight = false;
                    retryCount = 0;
                    Store.log(CaptureService.this, "上滑完成（计入到底判定）");
                    handler.postDelayed(captureAfterSwipe, afterSwipeDelayMs());
                }
                @Override public void onCancelled(GestureDescription gd) {
                    if (seq != gestureSeq || !capturing) {
                        Store.log(CaptureService.this, "上滑取消回调已过期，忽略");
                        return;
                    }
                    gestureInFlight = false;
                    retryCount++;
                    Store.log(CaptureService.this, "上滑被取消（第" + retryCount + "次），本次读屏不计入到底判定");
                    handler.postDelayed(captureAfterRetry, 300);
                }
            }, handler);

            Store.log(this, "第" + scrollIndex + "次上滑分发结果=" + dispatched + " (startY=" + startY + ",endY=" + endY + ")");
            if (!dispatched) {
                gestureInFlight = false;
                retryCount++;
                Store.log(this, "上滑分发失败，兜底读屏（不计入到底判定）");
                handler.postDelayed(captureAfterRetry, 400);
            } else {
                handler.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (seq != gestureSeq || !capturing) return;
                        if (gestureInFlight) {
                            gestureInFlight = false;
                            retryCount++;
                            Store.log(CaptureService.this, "上滑回调超时，兜底读屏（不计入到底判定）");
                            handler.postDelayed(captureAfterRetry, 200);
                        }
                    }
                }, 3000);
            }
        } catch (Exception e) {
            Store.log(this, "上滑异常: " + e.getMessage());
            gestureInFlight = false;
            handler.postDelayed(captureAfterRetry, 400);
        }
    }

    private int getScreenHeight() {
        try {
            return getResources().getDisplayMetrics().heightPixels;
        } catch (Exception e) {
            return 0;
        }
    }

    private int getScreenWidth() {
        try {
            return getResources().getDisplayMetrics().widthPixels;
        } catch (Exception e) {
            return 1080;
        }
    }
}
