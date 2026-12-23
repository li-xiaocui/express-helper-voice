package com.express.helper;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/**
 * v1.93：图文功能导览（安装后首次打开、隐私政策之后展示）。
 * 用简洁卡片 + 矢量插图介绍主要功能与三步上手；卡片带轻量入场动画。
 * 也可从隐私政策页底部、设置页“使用说明”再次查看。
 */
public class GuideActivity extends Activity {

    @Override protected void onCreate(Bundle savedInstanceState) {
        Skin.apply(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_guide);
        setTitle("主要功能");

        // 首次进入即标记：只在“安装后首次打开”自动弹出一次
        Store.setPref(this, "featureGuideShown", "1");
        // 当天已看过图文导览，不再叠加每日文字说明弹窗
        String today = new java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.CHINA)
                .format(new java.util.Date());
        Store.setPref(this, "introShownDay", today);

        View back = findViewById(R.id.btnGuideBack);
        if (back != null) back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });
        View ok = findViewById(R.id.btnGuideOk);
        if (ok != null) ok.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });

        playEnterAnimations();
    }

    /** 卡片依次淡入上移，节奏轻快，总时长约 0.6s。 */
    private void playEnterAnimations() {
        float d = getResources().getDisplayMetrics().density;
        View lead = findViewById(R.id.tvGuideLead);
        int[] cards = {R.id.card1, R.id.card2, R.id.card3, R.id.card4};
        View stepsTitle = findViewById(R.id.tvStepsTitle);
        View steps = findViewById(R.id.stepsBox);
        View tip = findViewById(R.id.tvGuideTip);
        View ok = findViewById(R.id.btnGuideOk);

        fadeUp(lead, 0L, 0f, d);
        long delay = 60L;
        for (int id : cards) {
            fadeUp(findViewById(id), delay, 22f * d, d);
            delay += 70L;
        }
        fadeUp(stepsTitle, delay, 16f * d, d);
        fadeUp(steps, delay + 40L, 16f * d, d);
        fadeUp(tip, delay + 100L, 0f, d);
        fadeUp(ok, delay + 140L, 12f * d, d);
    }

    private static void fadeUp(View v, long startDelay, float fromY, float density) {
        if (v == null) return;
        if (fromY > 0f) v.setTranslationY(fromY);
        v.setAlpha(0f);
        v.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay(startDelay)
                .setDuration(280L)
                .setInterpolator(new DecelerateInterpolator(1.4f))
                .start();
    }
}
