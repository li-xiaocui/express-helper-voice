package com.express.helper;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * v1.97：应用内检查更新（无需自建服务器 / 无需单独 update.json）。
 *
 * 发布新版本时只需在 Gitee（或 GitHub）创建 Release 并上传 APK 附件：
 *   - 启动时每天最多自动检查一次（静默，失败不打扰用户）；
 *   - 设置页「检查更新」按钮手动检查；
 *   - 发现新版本：弹窗展示版本号与发布说明 → 点击「立即更新」后台下载（带进度、可取消）
 *     → 校验包名、版本号、签名证书与本机一致 → 调起系统安装器（首次需允许“安装未知应用”）。
 * 两个源依次回退：Gitee（国内直连稳定，主源）→ GitHub（备用）。
 */
public class UpdateManager {

    private static final String API_GITEE =
            "https://gitee.com/api/v5/repos/geeksite_949/express-helper-voice/releases/latest";
    private static final String API_GITHUB =
            "https://api.github.com/repos/li-xiaocui/express-helper-voice/releases/latest";

    private static final String PREF_LAST_AUTO_DAY = "updateLastAutoDay";
    private static final String PREF_READY_APK = "updateReadyApk";

    private static final String UA = "Mozilla/5.0 (Linux; Android) express-helper";
    private static final int CONNECT_TIMEOUT = 12000;
    private static final int READ_TIMEOUT = 30000;

    private static boolean checking = false;
    private static boolean downloading = false;
    private static boolean dialogShowing = false;

    private static class ReleaseInfo {
        String version;   // 如 1.97（去掉前缀 v）
        String notes;     // 发布说明（markdown 原文）
        String apkUrl;    // APK 下载地址
        long size;        // 字节数，0 表示未知
    }

    private UpdateManager() {}

    /** 启动时自动检查：每天最多一次，静默失败。 */
    public static void autoCheck(final Activity act) {
        if (act == null || act.isFinishing() || checking || downloading || dialogShowing) return;
        String today = new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
        if (today.equals(Store.getPref(act, PREF_LAST_AUTO_DAY, ""))) return;
        Store.setPref(act, PREF_LAST_AUTO_DAY, today);
        checkForUpdate(act, false);
    }

    /** 检查更新；manual=true 时用户主动触发，会给出“已是最新 / 检查失败”的提示。 */
    public static void checkForUpdate(final Activity act, final boolean manual) {
        if (act == null || act.isFinishing()) return;
        if (checking || downloading || dialogShowing) return;
        if (manual) Toast.makeText(act, "正在检查更新…", Toast.LENGTH_SHORT).show();
        checking = true;
        new Thread(new Runnable() {
            @Override public void run() {
                ReleaseInfo info = null;
                try {
                    info = fetchLatest();
                } catch (Exception ignored) {}
                checking = false;
                final ReleaseInfo fi = info;
                if (act.isFinishing() || act.isDestroyed()) return;
                act.runOnUiThread(new Runnable() {
                    @Override public void run() {
                        if (act.isFinishing() || act.isDestroyed()) return;
                        if (fi == null) {
                            if (manual) {
                                Toast.makeText(act, "检查更新失败，请检查网络后重试",
                                        Toast.LENGTH_LONG).show();
                            }
                            return;
                        }
                        String cur = currentVersionName(act);
                        if (compareVersion(fi.version, cur) <= 0) {
                            if (manual) {
                                Toast.makeText(act, "当前已是最新版本 v" + cur,
                                        Toast.LENGTH_SHORT).show();
                            }
                            return;
                        }
                        showUpdateDialog(act, fi);
                    }
                });
            }
        }, "update-check").start();
    }

    /** 应用回到前台时调用：若已下载完成且权限已授予，自动继续调起安装器。 */
    public static void promptInstallIfReady(final Activity act) {
        if (act == null || act.isFinishing()) return;
        String path = Store.getPref(act, PREF_READY_APK, "");
        if (TextUtils.isEmpty(path)) return;
        File f = new File(path);
        if (!f.exists() || f.length() <= 0) {
            Store.setPref(act, PREF_READY_APK, "");
            return;
        }
        PackageManager pm = act.getPackageManager();
        if (Build.VERSION.SDK_INT >= 26 && !pm.canRequestPackageInstalls()) {
            // 返回时仍未授权：清掉待安装标记，避免每次回前台都弹提示；
            // 已下载好的包保留在缓存里，重新点“检查更新 → 立即更新”可直接调起授权。
            Store.setPref(act, PREF_READY_APK, "");
            Toast.makeText(act, "尚未允许安装未知应用，更新未完成；请重新点击“检查更新”",
                    Toast.LENGTH_LONG).show();
            return;
        }
        Store.setPref(act, PREF_READY_APK, "");
        launchInstaller(act, f);
    }

    // ---------------- 查询与解析 ----------------

    private static ReleaseInfo fetchLatest() throws Exception {
        Exception last = null;
        for (String api : new String[]{API_GITEE, API_GITHUB}) {
            try {
                ReleaseInfo info = fetchFrom(api);
                if (info != null && !TextUtils.isEmpty(info.apkUrl)) return info;
            } catch (Exception e) {
                last = e;
            }
        }
        throw last != null ? last : new Exception("no update source");
    }

    private static ReleaseInfo fetchFrom(String api) throws Exception {
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            URL url = new URL(api);
            int redirects = 0;
            while (true) {
                conn = (HttpURLConnection) url.openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(CONNECT_TIMEOUT);
                conn.setReadTimeout(CONNECT_TIMEOUT);
                conn.setRequestProperty("User-Agent", UA);
                conn.setRequestProperty("Accept", "application/json");
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    conn.disconnect();
                    if (loc == null || ++redirects > 4) throw new Exception("redirect");
                    url = new URL(url, loc);
                    continue;
                }
                if (code != 200) throw new Exception("http " + code);
                break;
            }
            in = conn.getInputStream();
            String body = readAll(in);
            JSONObject root = new JSONObject(body);
            String tag = root.optString("tag_name", "").trim();
            if (tag.startsWith("v") || tag.startsWith("V")) tag = tag.substring(1);
            if (TextUtils.isEmpty(tag)) throw new Exception("no tag");

            String apkUrl = null;
            long size = 0;
            JSONArray assets = root.optJSONArray("assets");
            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject a = assets.optJSONObject(i);
                    if (a == null) continue;
                    String name = a.optString("name", "");
                    String u = a.optString("browser_download_url", "");
                    if (name.toLowerCase(Locale.US).endsWith(".apk")
                            && u.startsWith("https://")) {
                        apkUrl = u;
                        size = a.optLong("size", 0);
                        // 优先带中文名的正式包
                        if (name.contains("取件助手")) break;
                    }
                }
            }
            if (apkUrl == null) throw new Exception("no apk asset");

            ReleaseInfo info = new ReleaseInfo();
            info.version = tag;
            info.notes = root.optString("body", "");
            info.apkUrl = apkUrl;
            info.size = size;
            return info;
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
            if (conn != null) conn.disconnect();
        }
    }

    private static String readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) {
            bos.write(buf, 0, n);
            if (bos.size() > 1024 * 1024) break; // 清单 JSON 不应超过 1MB
        }
        return new String(bos.toByteArray(), "UTF-8");
    }

    // ---------------- 弹窗与下载 ----------------

    private static void showUpdateDialog(final Activity act, final ReleaseInfo info) {
        String cur = currentVersionName(act);
        StringBuilder msg = new StringBuilder();
        msg.append("当前版本 v").append(cur).append("  →  新版本 v").append(info.version);
        if (info.size > 0) {
            msg.append("（约 ").append(String.format(Locale.US, "%.1f", info.size / 1048576.0))
                    .append(" MB）");
        }
        String notes = cleanNotes(info.notes);
        if (!TextUtils.isEmpty(notes)) {
            msg.append("\n\n更新内容：\n").append(notes);
        }
        dialogShowing = true;
        AlertDialog dlg = new AlertDialog.Builder(act)
                .setTitle("发现新版本 v" + info.version)
                .setMessage(msg.toString())
                .setPositiveButton("立即更新", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        startUpdate(act, info);
                    }
                })
                .setNegativeButton("稍后", null)
                .setOnDismissListener(new DialogInterface.OnDismissListener() {
                    @Override public void onDismiss(DialogInterface d) { dialogShowing = false; }
                })
                .show();
        dlg.setCanceledOnTouchOutside(false);
    }

    /** 已下载并校验过当前版本时直接调起安装，否则开始下载。 */
    private static void startUpdate(final Activity act, final ReleaseInfo info) {
        File dir = new File(act.getCacheDir(), "update");
        File apk = new File(dir, "update.apk");
        if (apk.exists() && apk.length() > 0 && verifyPackage(act, apk)) {
            requestInstall(act, apk);
            return;
        }
        startDownload(act, info);
    }

    private static void startDownload(final Activity act, final ReleaseInfo info) {
        if (downloading) return;
        downloading = true;
        final File dir = new File(act.getCacheDir(), "update");
        if (!dir.exists()) dir.mkdirs();
        final File tmp = new File(dir, "update.apk.part");
        final File target = new File(dir, "update.apk");
        if (tmp.exists()) tmp.delete();

        final AtomicBoolean cancel = new AtomicBoolean(false);
        final Handler ui = new Handler(Looper.getMainLooper());

        // 进度弹窗
        final LinearLayout box = new LinearLayout(act);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * act.getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        final TextView tv = new TextView(act);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setText("正在连接下载服务器…");
        final ProgressBar bar = new ProgressBar(act, null,
                android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        bar.setIndeterminate(true);
        box.addView(tv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = pad / 2;
        box.addView(bar, blp);

        final AlertDialog dlg = new AlertDialog.Builder(act)
                .setTitle("正在下载更新 v" + info.version)
                .setView(box)
                .setNegativeButton("取消下载", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        cancel.set(true);
                    }
                })
                .setCancelable(false)
                .show();

        new Thread(new Runnable() {
            @Override public void run() {
                HttpURLConnection conn = null;
                InputStream in = null;
                FileOutputStream out = null;
                String failReason = null;
                boolean cancelled = false;
                boolean ok = false;
                try {
                    URL url = new URL(info.apkUrl);
                    int redirects = 0;
                    while (true) {
                        if (cancel.get()) throw new java.io.IOException("cancelled");
                        conn = (HttpURLConnection) url.openConnection();
                        conn.setInstanceFollowRedirects(false);
                        conn.setConnectTimeout(CONNECT_TIMEOUT);
                        conn.setReadTimeout(READ_TIMEOUT);
                        conn.setRequestProperty("User-Agent", UA);
                        conn.setRequestProperty("Accept", "*/*");
                        int code = conn.getResponseCode();
                        if (code == 301 || code == 302 || code == 303 || code == 307
                                || code == 308) {
                            String loc = conn.getHeaderField("Location");
                            conn.disconnect();
                            if (loc == null || ++redirects > 6) {
                                throw new java.io.IOException("redirect");
                            }
                            url = new URL(url, loc);
                            continue;
                        }
                        if (code != 200) throw new java.io.IOException("http " + code);
                        break;
                    }
                    long total = info.size > 0 ? info.size : conn.getContentLengthLong();
                    if (total > 0) {
                        long free = dir.getUsableSpace();
                        if (free > 0 && free < total + 8L * 1024 * 1024) {
                            throw new java.io.IOException("存储空间不足");
                        }
                    }
                    final long fTotal = total;
                    ui.post(new Runnable() {
                        @Override public void run() {
                            if (dlg.isShowing()) {
                                bar.setIndeterminate(false);
                                tv.setText("正在下载 0%");
                            }
                        }
                    });
                    in = conn.getInputStream();
                    out = new FileOutputStream(tmp);
                    byte[] buf = new byte[32 * 1024];
                    long done = 0;
                    long lastUi = 0;
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (cancel.get()) throw new java.io.IOException("cancelled");
                        out.write(buf, 0, n);
                        done += n;
                        long now = System.currentTimeMillis();
                        if (now - lastUi >= 150 || (fTotal > 0 && done >= fTotal)) {
                            lastUi = now;
                            final long fDone = done;
                            ui.post(new Runnable() {
                                @Override public void run() {
                                    if (!dlg.isShowing()) return;
                                    if (fTotal > 0) {
                                        int pct = (int) Math.min(100, fDone * 100 / fTotal);
                                        bar.setIndeterminate(false);
                                        bar.setProgress(pct);
                                        tv.setText(String.format(Locale.US,
                                                "正在下载 %d%%（%.1f / %.1f MB）",
                                                pct, fDone / 1048576.0, fTotal / 1048576.0));
                                    } else {
                                        tv.setText(String.format(Locale.US,
                                                "正在下载 %.1f MB", fDone / 1048576.0));
                                    }
                                }
                            });
                        }
                    }
                    out.flush();
                    out.close();
                    out = null;
                    if (fTotal > 0 && done != fTotal) {
                        throw new java.io.IOException("下载不完整");
                    }
                    if (target.exists()) target.delete();
                    if (!tmp.renameTo(target)) throw new java.io.IOException("写入失败");
                    ok = true;
                } catch (Exception e) {
                    cancelled = cancel.get();
                    if (!cancelled) {
                        failReason = e.getMessage();
                        if (failReason != null && failReason.contains("存储空间")) {
                            // 保留原样中文提示
                        } else if (failReason != null && failReason.startsWith("http")) {
                            failReason = "服务器返回 " + failReason;
                        } else if (failReason != null && failReason.contains("cancelled")) {
                            cancelled = true;
                        } else {
                            failReason = "网络异常";
                        }
                    }
                    if (tmp.exists()) tmp.delete();
                } finally {
                    if (out != null) try { out.close(); } catch (Exception ignored) {}
                    if (in != null) try { in.close(); } catch (Exception ignored) {}
                    if (conn != null) conn.disconnect();
                }
                downloading = false;
                final boolean fOk = ok;
                final boolean fCancelled = cancelled;
                final String fReason = failReason;
                ui.post(new Runnable() {
                    @Override public void run() {
                        try { if (dlg.isShowing()) dlg.dismiss(); } catch (Exception ignored) {}
                        if (act.isFinishing() || act.isDestroyed()) return;
                        if (!fOk) {
                            Toast.makeText(act, fCancelled ? "已取消更新下载"
                                            : "下载失败（" + (fReason == null ? "网络异常" : fReason) + "），请稍后重试",
                                    Toast.LENGTH_LONG).show();
                            return;
                        }
                        if (!verifyPackage(act, target)) {
                            target.delete();
                            Toast.makeText(act, "更新包校验失败（签名或版本不一致），请稍后重试",
                                    Toast.LENGTH_LONG).show();
                            return;
                        }
                        requestInstall(act, target);
                    }
                });
            }
        }, "update-download").start();
    }

    // ---------------- 校验与安装 ----------------

    /** 校验下载的 APK：包名一致、版本号高于本机、签名证书与本机一致。 */
    private static boolean verifyPackage(Activity act, File apk) {
        try {
            PackageManager pm = act.getPackageManager();
            int flags = (Build.VERSION.SDK_INT >= 28)
                    ? PackageManager.GET_SIGNING_CERTIFICATES
                    : PackageManager.GET_SIGNATURES;
            PackageInfo archive = pm.getPackageArchiveInfo(apk.getAbsolutePath(), flags);
            if (archive == null || !act.getPackageName().equals(archive.packageName)) return false;

            PackageInfo cur = pm.getPackageInfo(act.getPackageName(), flags);
            if (versionCodeOf(archive) <= versionCodeOf(cur)) return false;

            Set<String> s1 = signerDigests(archive);
            Set<String> s2 = signerDigests(cur);
            return !s1.isEmpty() && s1.equals(s2);
        } catch (Exception e) {
            return false;
        }
    }

    private static long versionCodeOf(PackageInfo pi) {
        if (Build.VERSION.SDK_INT >= 28) return versionCode28(pi);
        return pi.versionCode;
    }

    private static long versionCode28(PackageInfo pi) {
        return pi.getLongVersionCode();
    }

    private static Set<String> signerDigests(PackageInfo pi) {
        return Build.VERSION.SDK_INT >= 28 ? signerDigests28(pi) : signerDigestsOld(pi);
    }

    private static Set<String> signerDigests28(PackageInfo pi) {
        SigningInfo si = pi.signingInfo;
        return digestsOf(si != null ? si.getApkContentsSigners() : null);
    }

    @SuppressWarnings("deprecation")
    private static Set<String> signerDigestsOld(PackageInfo pi) {
        return digestsOf(pi.signatures);
    }

    private static Set<String> digestsOf(Signature[] sigs) {
        Set<String> out = new HashSet<>();
        if (sigs != null) {
            for (Signature s : sigs) {
                try {
                    MessageDigest md = MessageDigest.getInstance("SHA-256");
                    byte[] d = md.digest(s.toByteArray());
                    StringBuilder sb = new StringBuilder(d.length * 2);
                    for (byte b : d) sb.append(String.format(Locale.US, "%02x", b));
                    out.add(sb.toString());
                } catch (Exception ignored) {}
            }
        }
        return out;
    }

    /** 调起系统安装器；若未开启“安装未知应用”，先把待安装文件记下并跳到授权页，返回后自动继续。 */
    private static void requestInstall(final Activity act, final File apk) {
        PackageManager pm = act.getPackageManager();
        if (Build.VERSION.SDK_INT >= 26 && !pm.canRequestPackageInstalls()) {
            Store.setPref(act, PREF_READY_APK, apk.getAbsolutePath());
            Toast.makeText(act, "请在系统设置中允许「取件助手」安装未知应用，返回后自动继续",
                    Toast.LENGTH_LONG).show();
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + act.getPackageName()));
                act.startActivity(i);
            } catch (Exception e) {
                Toast.makeText(act, "无法打开安装权限页面，请到系统设置中开启",
                        Toast.LENGTH_LONG).show();
            }
            return;
        }
        Store.setPref(act, PREF_READY_APK, "");
        launchInstaller(act, apk);
    }

    private static void launchInstaller(final Activity act, File apk) {
        try {
            Uri uri = LogFileProvider.uriForUpdate(apk.getName());
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
        } catch (Exception e) {
            Toast.makeText(act, "无法调起系统安装器，请检查系统权限后重试",
                    Toast.LENGTH_LONG).show();
        }
    }

    // ---------------- 工具方法 ----------------

    private static String currentVersionName(Activity act) {
        try {
            return act.getPackageManager().getPackageInfo(act.getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "0";
        }
    }

    /** 比较点分版本号：a>b 返回正数，相等 0，小于负数。 */
    private static int compareVersion(String a, String b) {
        int[] va = parseVersion(a);
        int[] vb = parseVersion(b);
        for (int i = 0; i < 3; i++) {
            if (va[i] != vb[i]) return va[i] - vb[i];
        }
        return 0;
    }

    private static int[] parseVersion(String s) {
        int[] out = new int[]{0, 0, 0};
        if (s == null) return out;
        s = s.trim();
        if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
        String[] parts = s.split("\\.");
        for (int i = 0; i < out.length && i < parts.length; i++) {
            String p = parts[i].replaceAll("[^0-9].*$", "");
            try { out[i] = Integer.parseInt(p); } catch (Exception ignored) {}
        }
        return out;
    }

    /** 把 Release 的 markdown 说明整理成弹窗可读的纯文本。 */
    private static String cleanNotes(String raw) {
        if (TextUtils.isEmpty(raw)) return "";
        StringBuilder sb = new StringBuilder();
        for (String line : raw.split("\\r?\\n")) {
            String t = line.trim();
            if (t.startsWith("```")) continue;
            if (t.startsWith("#")) {
                t = t.replaceFirst("^#+\\s*", "");
                if (t.isEmpty()) continue;
                sb.append("【").append(t).append("】\n");
                continue;
            }
            t = t.replace("**", "").replace("`", "");
            if (t.startsWith("- ")) t = "· " + t.substring(2);
            t = t.replaceFirst("^\\*\\s+", "· ");
            sb.append(t).append('\n');
        }
        String s = sb.toString().trim();
        while (s.contains("\n\n\n")) s = s.replace("\n\n\n", "\n\n");
        if (s.length() > 1200) s = s.substring(0, 1200) + "…";
        return s;
    }
}
