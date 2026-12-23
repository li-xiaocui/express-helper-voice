package com.express.helper;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.util.List;

public class RawActivity extends Activity {

    private LinearLayout tabs;
    private TextView tvRaw, tvHint;
    private List<String> days;
    private String currentDay;

    @Override protected void onCreate(Bundle savedInstanceState) {
        Skin.apply(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_raw);
        tabs = findViewById(R.id.logTabs);
        tvRaw = findViewById(R.id.tvRaw);
        tvHint = findViewById(R.id.tvLogHint);
        findViewById(R.id.btnExportLog).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { exportCurrent(); }
        });
        findViewById(R.id.btnShareLog).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { shareCurrent(); }
        });
    }

    /** 每次回到页面都重新读日志列表，抓取过程中也能随时刷新查看。 */
    @Override protected void onResume() {
        super.onResume();
        render();
    }

    private void render() {
        days = Store.listLogDays(this);
        tabs.removeAllViews();
        if (days.isEmpty()) {
            currentDay = null;
            tvRaw.setText("（暂无日志）\n完成一次识别后，这里会按天生成 txt 日志文件。");
            tvHint.setText("日志文件目录：数据目录 / files/（共 0 个）");
            return;
        }
        for (String day : days) {
            final String d = day;
            TextView tab = new TextView(this);
            tab.setText(day.substring(4, 6) + "-" + day.substring(6, 8));
            tab.setGravity(Gravity.CENTER);
            tab.setMinWidth(140);
            tab.setPadding(18, 12, 18, 12);
            tab.setTextSize(13);
            tab.setTextColor(Skin.color(this, R.attr.textSecondary));
            tab.setBackgroundResource(R.drawable.bg_field);
            tab.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { selectDay(d); }
            });
            tabs.addView(tab);
        }
        // 默认选中最新一天
        selectDay(days.get(0));
    }

    private void selectDay(String day) {
        currentDay = day;
        String content = Store.loadLogForDay(this, day);
        tvRaw.setText(content.length() == 0 ? "（当天暂无内容）" : content);
        String name = Store.logFileName(day);
        tvHint.setText("当前文件：" + name + "　·　共 " + days.size() + " 天日志");
        // 高亮选中的日期按钮
        for (int i = 0; i < tabs.getChildCount(); i++) {
            View v = tabs.getChildAt(i);
            boolean on = days.get(i).equals(day);
            v.setBackgroundColor(on
                    ? Skin.color(this, R.attr.accent)
                    : Skin.color(this, R.attr.fieldBg));
            if (v instanceof TextView) {
                ((TextView) v).setTextColor(on
                        ? Skin.color(this, R.attr.onPrimary)
                        : Skin.color(this, R.attr.textSecondary));
            }
        }
    }

    /** 导出用的可见文件名：取件助手日志_20261130.txt，放「下载」根目录，文件管理器一眼可见。 */
    private String exportFileName(String day) { return "取件助手日志_" + day + ".txt"; }

    /** 导出当前日志 txt 到手机「下载」根目录。 */
    private void exportCurrent() {
        if (currentDay == null) { toast("暂无日志可导出"); return; }
        String name = exportFileName(currentDay);
        String content = Store.loadLogForDay(this, currentDay);
        if (content.length() == 0) { toast("当天日志为空"); return; }
        try {
            byte[] data = content.getBytes("UTF-8");
            Uri out = null;
            boolean needPending = false;
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                // v1.40：放下载根目录，不再塞进中文子目录（部分国产 ROM 的文件管理器不显示）。
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                // 同名先删，避免重复导出后出现 (1) 副本让用户以为没成功。
                try {
                    getContentResolver().delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                            MediaStore.MediaColumns.DISPLAY_NAME + "=?", new String[]{name});
                } catch (Exception ignored) {}
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                out = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                needPending = out != null;
            } else {
                java.io.File f = new java.io.File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        name);
                out = Uri.fromFile(f);
            }
            if (out == null) { toast("导出失败：无法创建文件"); return; }
            OutputStream os = getContentResolver().openOutputStream(out);
            if (os == null) { toast("导出失败：无法写入"); return; }
            os.write(data);
            os.flush();
            os.close();
            if (needPending && Build.VERSION.SDK_INT >= 29) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                getContentResolver().update(out, done, null, null);
            }
            toast("已导出到「下载/" + name + "」");
        } catch (Exception e) {
            toast("导出失败：" + e.getMessage());
        }
    }

    /** 系统分享日志文件：分享文件 URI 而非超长纯文本，微信/网盘都能接收。 */
    private void shareCurrent() {
        if (currentDay == null) { toast("暂无日志可分享"); return; }
        String name = exportFileName(currentDay);
        String content = Store.loadLogForDay(this, currentDay);
        if (content.length() == 0) { toast("当天日志为空"); return; }
        try {
            Uri uri = LogFileProvider.stage(getCacheDir(), name, content);
            if (uri == null) { toast("分享失败：无法准备文件"); return; }
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_SUBJECT, "取件助手日志 " + name);
            i.putExtra(Intent.EXTRA_STREAM, uri);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(i, "保存或分享日志"));
        } catch (Exception e) {
            toast("无法分享：" + e.getMessage());
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
