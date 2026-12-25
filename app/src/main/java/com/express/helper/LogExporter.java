package com.express.helper;

import android.app.Activity;
import android.content.ContentValues;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.widget.Toast;

import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * v1.96：调试日志一键导出。
 *
 * 日志平时不向用户展示（设置页与语音打印页的日志入口已移除），
 * 调试时长按取件助手首页标题「取件助手」即可把最近 5 天的
 * 「扫描清单日志」和「语音打印日志」合并成一个 txt 写入「下载」根目录。
 */
public final class LogExporter {

    private LogExporter() {}

    public static void exportAll(Activity a) {
        if (a == null) return;
        try {
            String scan = Store.loadLog(a, Store.LOG_SCAN);
            String voice = Store.loadLog(a, Store.LOG_VOICE);
            if (scan.length() == 0 && voice.length() == 0) {
                Toast.makeText(a, "暂无调试日志可导出", Toast.LENGTH_SHORT).show();
                return;
            }
            String exportTime = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
                    .format(new Date());
            StringBuilder sb = new StringBuilder();
            sb.append("取件助手调试日志\n导出时间：").append(exportTime).append("\n\n");
            sb.append("========== 一、扫描清单日志（最近 5 天）==========\n");
            sb.append(scan.length() == 0 ? "（暂无）\n" : scan);
            sb.append("\n\n========== 二、语音打印日志（最近 5 天）==========\n");
            sb.append(voice.length() == 0 ? "（暂无）\n" : voice);

            String name = "取件助手调试日志_"
                    + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.CHINA).format(new Date())
                    + ".txt";
            byte[] data = sb.toString().getBytes("UTF-8");
            Uri out = null;
            boolean needPending = false;
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                v.put(MediaStore.MediaColumns.IS_PENDING, 1);
                out = a.getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                needPending = out != null;
            } else {
                java.io.File f = new java.io.File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        name);
                out = Uri.fromFile(f);
            }
            if (out == null) {
                Toast.makeText(a, "导出失败：无法创建文件", Toast.LENGTH_SHORT).show();
                return;
            }
            OutputStream os = a.getContentResolver().openOutputStream(out);
            if (os == null) {
                Toast.makeText(a, "导出失败：无法写入", Toast.LENGTH_SHORT).show();
                return;
            }
            os.write(data);
            os.flush();
            os.close();
            if (needPending && Build.VERSION.SDK_INT >= 29) {
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                a.getContentResolver().update(out, done, null, null);
            }
            Toast.makeText(a, "已导出到「下载/" + name + "」", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(a, "导出失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }
}
