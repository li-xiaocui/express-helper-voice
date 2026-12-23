package com.express.helper;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

/**
 * v1.32：悬浮快速切换球。
 *
 * 常驻屏幕左右边缘，手指可拖动，松手自动吸附到最近一侧；位置记在本机。
 * 点击动作交给 CaptureService（无障碍服务）判断前台应用后切换。
 *
 * 这里只做「显示 / 拖动 / 吸附 / 点击上报」，不碰清单、取件码、历史等任何数据。
 */
public class FloatBall {

    public static final String PREF_ON = "floatBallOn";
    public static final String PREF_SIDE = "floatBallSide";
    public static final String PREF_Y = "floatBallY";
    /** v1.83：双击悬浮球后是否自动触发搜索（设置页开关，默认关=只粘贴）。 */
    public static final String PREF_DOUBLE_TAP_AUTO_SEARCH = "floatDoubleTapAutoSearch";
    /** v1.83：助手最近一次点姓名复制的内容，剪贴板读不到时作为兜底。 */
    public static final String PREF_LAST_COPY = "floatLastCopiedText";

    /** 双击判定窗口：两次轻点抬起间隔不超过该值算双击。 */
    private static final long DOUBLE_TAP_MS = 280L;

    private final Context ctx;
    private final WindowManager wm;
    private final Runnable onTap;
    private final Runnable onDoubleTap;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private View view;
    private WindowManager.LayoutParams lp;
    private final int size;

    private float downX, downY;
    private int startX, startY;
    private long downAt;
    private boolean dragged;
    /** 第一次轻点后等待第二次轻点的待执行单击。 */
    private Runnable pendingSingle;
    private long lastTapUpAt;

    public FloatBall(Context c, Runnable tap) {
        this(c, tap, null);
    }

    public FloatBall(Context c, Runnable tap, Runnable doubleTap) {
        ctx = c.getApplicationContext();
        wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        onTap = tap;
        onDoubleTap = doubleTap;
        size = dp(54);
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                ctx.getResources().getDisplayMetrics()));
    }

    /** 是否已授予「显示在其他应用上层」权限。 */
    public static boolean hasPermission(Context c) {
        if (Build.VERSION.SDK_INT < 23) return true;
        try { return Settings.canDrawOverlays(c); } catch (Exception e) { return false; }
    }

    public boolean isShowing() { return view != null; }

    /**
     * v1.44：屏幕旋转/分辨率变化后，按新屏幕尺寸重新吸附到最近边缘。
     * 位置仍按已保存的比例换算，不会跑出屏幕。
     */
    public void reposition() {
        if (view == null || wm == null || lp == null) return;
        try {
            int w = ctx.getResources().getDisplayMetrics().widthPixels;
            int h = ctx.getResources().getDisplayMetrics().heightPixels;
            lp.y = clampY(lp.y);
            int targetX = (lp.x + size / 2) < w / 2 ? 0 : (w - size);
            lp.x = clampX(targetX);
            wm.updateViewLayout(view, lp);
        } catch (Exception e) {
            Store.log(ctx, "悬浮球重新定位失败: " + e.getMessage());
        }
    }

    public void show() {
        if (view != null || wm == null || !hasPermission(ctx)) return;
        try {
            TextView tv = new TextView(ctx);
            tv.setText("⇄");
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 25);
            tv.setTextColor(0xFFFFFFFF);
            tv.setGravity(Gravity.CENTER);
            tv.setContentDescription("快速切换：助手 / 行者");

            // v1.77：悬浮球颜色跟随当前主题（与语音页 / 取件助手共用同一主题）
            com.express.helper.voice.Theme theme = com.express.helper.voice.ThemeManager.INSTANCE
                    .byId(Skin.currentId(ctx));
            GradientDrawable bg = new GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    new int[]{theme.getPrimary(), theme.getAccent()});
            bg.setShape(GradientDrawable.OVAL);
            bg.setStroke(dp(2), 0x66FFFFFF);
            tv.setBackground(bg);

            int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;
            int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
            lp = new WindowManager.LayoutParams(size, size, type, flags, PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            int[] pos = restorePos();
            lp.x = pos[0];
            lp.y = pos[1];

            tv.setOnTouchListener(new View.OnTouchListener() {
                @Override public boolean onTouch(View v, MotionEvent e) {
                    switch (e.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            downX = e.getRawX();
                            downY = e.getRawY();
                            startX = lp.x;
                            startY = lp.y;
                            downAt = System.currentTimeMillis();
                            dragged = false;
                            return true;
                        case MotionEvent.ACTION_MOVE:
                            float dx = e.getRawX() - downX;
                            float dy = e.getRawY() - downY;
                            if (!dragged && Math.abs(dx) + Math.abs(dy) > dp(8)) {
                                dragged = true;
                                cancelPendingSingle();
                            }
                            if (dragged) {
                                lp.x = clampX((int) (startX + dx));
                                lp.y = clampY((int) (startY + dy));
                                try { wm.updateViewLayout(v, lp); } catch (Exception ignored) {}
                            }
                            return true;
                        case MotionEvent.ACTION_UP:
                            if (!dragged && System.currentTimeMillis() - downAt < 600) {
                                long now = System.currentTimeMillis();
                                if (onDoubleTap != null) {
                                    if (pendingSingle != null && now - lastTapUpAt <= DOUBLE_TAP_MS) {
                                        // 第二次轻点：取消待执行的单击，改为双击动作
                                        cancelPendingSingle();
                                        lastTapUpAt = 0;
                                        onDoubleTap.run();
                                    } else {
                                        // 第一次轻点：稍等片刻，确认没有第二下再按单击处理
                                        lastTapUpAt = now;
                                        pendingSingle = new Runnable() {
                                            @Override public void run() {
                                                pendingSingle = null;
                                                if (onTap != null) onTap.run();
                                            }
                                        };
                                        handler.postDelayed(pendingSingle, DOUBLE_TAP_MS);
                                    }
                                } else if (onTap != null) {
                                    onTap.run();
                                }
                            } else {
                                cancelPendingSingle();
                                snapToEdge(v);
                            }
                            return true;
                        case MotionEvent.ACTION_CANCEL:
                            if (dragged) snapToEdge(v);
                            return true;
                    }
                    return false;
                }
            });

            wm.addView(tv, lp);
            view = tv;
        } catch (Exception e) {
            Store.log(ctx, "悬浮球显示失败: " + e.getMessage());
        }
    }

    private void cancelPendingSingle() {
        if (pendingSingle != null) {
            handler.removeCallbacks(pendingSingle);
            pendingSingle = null;
        }
    }

    public void hide() {
        cancelPendingSingle();
        if (view == null) return;
        try { wm.removeView(view); } catch (Exception ignored) {}
        view = null;
        lp = null;
    }

    private int[] restorePos() {
        int w = ctx.getResources().getDisplayMetrics().widthPixels;
        int h = ctx.getResources().getDisplayMetrics().heightPixels;
        // v1.44：位置按屏幕比例保存，换分辨率/旋转后按比例换算，不再用绝对像素导致跑偏。
        String saved = Store.getPref(ctx, PREF_Y, "");
        int y;
        if (saved.indexOf(':') >= 0) {
            // 新格式“比例:绝对px”，比例是相对于保存时屏高的 0~1。
            try {
                String[] parts = saved.split(":");
                float ratio = Float.parseFloat(parts[0]);
                y = (int) (h * ratio);
            } catch (Exception e) {
                y = h / 3;
            }
        } else if (saved.length() > 0) {
            // 旧格式：绝对像素。它本身就是按当时屏高存的，直接沿用当前屏高比例换算。
            // 老数据没有记录当时屏高，无法精确换算，居中兜底更安全。
            y = h / 3;
        } else {
            y = h / 3;
        }
        if (y < 0 || y > h - size) y = h / 3;
        String side = Store.getPref(ctx, PREF_SIDE, "R");
        int x = "L".equals(side) ? dp(4) : (w - size - dp(4));
        return new int[]{clampX(x), clampY(y)};
    }

    private int clampX(int x) {
        int w = ctx.getResources().getDisplayMetrics().widthPixels;
        if (x < 0) return 0;
        if (x > w - size) return w - size;
        return x;
    }

    private int clampY(int y) {
        int h = ctx.getResources().getDisplayMetrics().heightPixels;
        if (y < 0) return 0;
        if (y > h - size) return h - size;
        return y;
    }

    /** 松手后滑到最近的左右边缘，并记住边与高度。 */
    private void snapToEdge(final View v) {
        int w = ctx.getResources().getDisplayMetrics().widthPixels;
        final boolean toLeft = (lp.x + size / 2) < w / 2;
        final int target = toLeft ? 0 : (w - size);
        lp.y = clampY(lp.y);
        try {
            ValueAnimator anim = ValueAnimator.ofInt(lp.x, target);
            anim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override public void onAnimationUpdate(ValueAnimator a) {
                    lp.x = (Integer) a.getAnimatedValue();
                    try { wm.updateViewLayout(v, lp); } catch (Exception ignored) {}
                }
            });
            anim.setDuration(180);
            anim.start();
        } catch (Exception e) {
            lp.x = target;
            try { wm.updateViewLayout(v, lp); } catch (Exception ignored) {}
        }
        Store.setPref(ctx, PREF_SIDE, toLeft ? "L" : "R");
        // v1.44：同时存比例与绝对像素。比例用于跨分辨率/旋转换算。
        int h = ctx.getResources().getDisplayMetrics().heightPixels;
        float ratio = h > 0 ? (float) lp.y / h : 1f / 3f;
        Store.setPref(ctx, PREF_Y, String.valueOf(ratio) + ":" + lp.y);
    }
}
