package com.express.helper;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * v1.99：在线提交反馈与调试日志（无需服务器，直连 Gitee 开放接口）。
 *
 * 流程：用户在「问题反馈」页填写内容并选择是否附带最近 5 天调试日志 →
 * 以表单 POST 到 Gitee 开放接口（POST /v5/repos/{owner}/issues）→
 * 在开源仓库创建一条公开 Issue（标题以 [用户反馈] 开头，正文含反馈、
 * 机型版本信息与所选日志）→ 返回 Issue 链接。
 *
 * 安全说明：应用内只内置了一个权限仅勾选 issues 的 Gitee 私人令牌（只能在本仓库
 * 创建/管理 Issue，不能改代码、删除仓库、发版或改设置）；该令牌写在安装包内，
 * 理论上可被反编译提取并被用于发垃圾 Issue，所以只用于本仓库的在线反馈。
 * 如被滥用，开发者可在 Gitee 撤销并更换令牌后重新发版；旧版用户反馈会失败，直到更新。
 */
public final class FeedbackManager {

    private static final String GITEE_API = "https://gitee.com/api/v5/repos/geeksite_949/issues";
    private static final String GITEE_REPO = "express-helper-voice";
    /** 权限仅 issues 的 Gitee 私人令牌（简单异或 + Base64 存放，仅提高提取门槛，不等同于加密）。 */
    private static final String TOKEN_ENC = "bW0+Ym9vPms+PGo7a29sPjw8OWk8bjlvaGhuYmpvYmI=";
    private static final byte TOKEN_XOR = 0x5A;

    /** 反馈文字与日志长度上限（与 Gitee 单条 Issue 正文容量匹配）。 */
    private static final int MAX_CONTENT = 3000;
    private static final int MAX_LOGS = 40000;
    /** 实测 Gitee 单条 Issue 正文约 57KB（UTF-8 字节）可创建，超过会 500；留足余量按 52KB 截断。 */
    private static final int MAX_BODY_BYTES = 52000;
    private static final int CONNECT_TIMEOUT = 15000;
    private static final int READ_TIMEOUT = 30000;

    public interface Callback {
        /** 在主线程回调；ok 为 true 时 issueUrl 为新建 Issue 地址（可能为空），失败时 message 为原因。 */
        void onResult(boolean ok, String issueUrl, String message);
    }

    private FeedbackManager() {}

    /**
     * 读取最近 5 天调试日志（扫描清单 + 语音打印），与首页标题长按导出的内容一致；
     * 不做脱敏（用户要求原样上传），超长时保留最近的部分。
     */
    public static String buildLogs(Context ctx) {
        String scan = "";
        String voice = "";
        try { scan = Store.loadLog(ctx, Store.LOG_SCAN); } catch (Exception ignored) {}
        try { voice = Store.loadLog(ctx, Store.LOG_VOICE); } catch (Exception ignored) {}
        if (TextUtils.isEmpty(scan) && TextUtils.isEmpty(voice)) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("========== 扫描清单日志（最近 5 天）==========\n");
        sb.append(TextUtils.isEmpty(scan) ? "（暂无）\n" : scan);
        if (sb.charAt(sb.length() - 1) != '\n') sb.append('\n');
        sb.append("\n========== 语音打印日志（最近 5 天）==========\n");
        sb.append(TextUtils.isEmpty(voice) ? "（暂无）\n" : voice);
        String s = sb.toString();
        if (s.length() > MAX_LOGS) {
            s = "（日志较长，仅保留最近部分）\n" + s.substring(s.length() - MAX_LOGS);
        }
        return s;
    }

    /** 后台线程提交反馈；结果在主线程通过 cb 返回。 */
    public static void submit(final Context ctx, String content, boolean withLogs, final Callback cb) {
        final Handler ui = new Handler(Looper.getMainLooper());
        String c = content == null ? "" : content.trim();
        if (c.length() > MAX_CONTENT) c = c.substring(0, MAX_CONTENT);
        final String finalContent = c;
        final String logs = withLogs ? buildLogs(ctx) : "";

        String vName = "";
        long vCode = 0;
        try {
            PackageManager pm = ctx.getPackageManager();
            PackageInfo pi = pm.getPackageInfo(ctx.getPackageName(), 0);
            vName = pi.versionName == null ? "" : pi.versionName;
            vCode = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
        } catch (Exception ignored) {}
        final String versionName = vName;
        final long versionCode = vCode;
        final String device = ((Build.MANUFACTURER == null ? "" : Build.MANUFACTURER) + " "
                + (Build.MODEL == null ? "" : Build.MODEL)).trim();
        final String android = Build.VERSION.RELEASE == null ? "" : Build.VERSION.RELEASE;
        final int sdk = Build.VERSION.SDK_INT;

        new Thread(new Runnable() {
            @Override public void run() {
                HttpURLConnection conn = null;
                OutputStream out = null;
                InputStream in = null;
                boolean ok = false;
                String url = null;
                String msg = "网络异常，请检查网络后重试";
                try {
                    String title = buildTitle(finalContent, versionName);
                    String issueBody = buildIssueBody(finalContent, versionName, versionCode,
                            device, android, sdk, logs);

                    String form = "repo=" + enc(GITEE_REPO)
                            + "&title=" + enc(title)
                            + "&body=" + enc(issueBody);
                    byte[] data = form.getBytes(StandardCharsets.UTF_8);

                    conn = (HttpURLConnection) new URL(GITEE_API).openConnection();
                    conn.setRequestMethod("POST");
                    conn.setConnectTimeout(CONNECT_TIMEOUT);
                    conn.setReadTimeout(READ_TIMEOUT);
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8");
                    conn.setRequestProperty("Accept", "application/json");
                    conn.setRequestProperty("Authorization", "token " + token());
                    conn.setFixedLengthStreamingMode(data.length);
                    out = conn.getOutputStream();
                    out.write(data);
                    out.flush();
                    out.close();
                    out = null;

                    int code = conn.getResponseCode();
                    InputStream ris = (code >= 200 && code < 300)
                            ? conn.getInputStream() : conn.getErrorStream();
                    String text = "";
                    if (ris != null) {
                        in = ris;
                        ByteArrayOutputStream bos = new ByteArrayOutputStream();
                        byte[] buf = new byte[4096];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            bos.write(buf, 0, n);
                            if (bos.size() > 128 * 1024) break;
                        }
                        text = new String(bos.toByteArray(), StandardCharsets.UTF_8);
                    }
                    JSONObject res = null;
                    try {
                        if (!TextUtils.isEmpty(text)) res = new JSONObject(text);
                    } catch (Exception ignored) {}

                    if (code == 201 && res != null) {
                        url = res.optString("html_url", "");
                        if (TextUtils.isEmpty(url)) url = null;
                        ok = true;
                    } else if (res != null) {
                        String m = res.optString("message", "");
                        msg = "提交失败：" + (TextUtils.isEmpty(m) ? ("HTTP " + code) : m);
                    } else {
                        msg = "提交失败（HTTP " + code + "）";
                    }
                } catch (Exception e) {
                    msg = "网络异常，请检查网络后重试";
                } finally {
                    if (out != null) try { out.close(); } catch (Exception ignored) {}
                    if (in != null) try { in.close(); } catch (Exception ignored) {}
                    if (conn != null) conn.disconnect();
                }
                final boolean fOk = ok;
                final String fUrl = url;
                final String fMsg = msg;
                ui.post(new Runnable() {
                    @Override public void run() { cb.onResult(fOk, fUrl, fMsg); }
                });
            }
        }, "feedback-submit").start();
    }

    private static String buildTitle(String content, String versionName) {
        String first = "";
        String[] lines = content.split("\\r?\\n");
        for (String l : lines) {
            if (!TextUtils.isEmpty(l.trim())) { first = l.trim(); break; }
        }
        if (TextUtils.isEmpty(first)) first = "用户反馈";
        if (first.length() > 28) first = first.substring(0, 28) + "…";
        String t = "[用户反馈] " + first + (TextUtils.isEmpty(versionName) ? "" : " · v" + versionName);
        return t.length() > 100 ? t.substring(0, 100) : t;
    }

    private static String buildIssueBody(String content, String versionName, long versionCode,
                                         String device, String android, int sdk, String logs) {
        String ver = TextUtils.isEmpty(versionName) ? "未知"
                : "v" + versionName + (versionCode > 0 ? "（versionCode " + versionCode + "）" : "");
        String head = "### 用户反馈\n\n" + content + "\n\n---\n\n**运行环境**\n\n"
                + "- App 版本：" + ver + "\n"
                + "- 设备：" + (TextUtils.isEmpty(device) ? "未知" : device) + "\n"
                + "- 系统：" + (TextUtils.isEmpty(android) ? "未知" : "Android " + android)
                + "（API " + sdk + "）\n"
                + "- 提交时间：" + now() + "\n\n";

        String tail;
        if (!TextUtils.isEmpty(logs)) {
            String lg = logs.trim();
            if (lg.length() > MAX_LOGS) {
                lg = "（日志较长，仅保留最近部分）\n" + lg.substring(lg.length() - MAX_LOGS);
            }
            lg = lg.replace("```", "'''");
            String open = "<details>\n<summary>调试日志（最近 5 天，点击展开）</summary>\n\n```text\n";
            String close = "\n```\n\n</details>\n";
            // 按 UTF-8 字节数控制总长度，超出时保留日志尾部（最新部分）
            int budget = MAX_BODY_BYTES - utf8Len(head) - utf8Len(open) - utf8Len(close);
            if (budget < 1024) budget = 1024;
            if (utf8Len(lg) > budget) {
                String note = "（日志较长，仅保留最近部分）\n";
                int tailBudget = budget - utf8Len(note);
                lg = note + tailByBytes(lg, Math.max(0, tailBudget));
            }
            tail = open + lg + close;
        } else {
            tail = "（未附带调试日志）\n";
        }
        return head + tail;
    }

    private static String token() {
        try {
            byte[] raw = android.util.Base64.decode(TOKEN_ENC, android.util.Base64.DEFAULT);
            for (int i = 0; i < raw.length; i++) raw[i] = (byte) (raw[i] ^ TOKEN_XOR);
            return new String(raw, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s == null ? "" : s, "UTF-8");
    }

    private static int utf8Len(String s) {
        return s == null ? 0 : s.getBytes(StandardCharsets.UTF_8).length;
    }

    /** 取字符串末尾不超过 maxBytes 个 UTF-8 字节的部分，且不切断字符。 */
    private static String tailByBytes(String s, int maxBytes) {
        if (s == null) return "";
        int bytes = 0;
        int i = s.length();
        while (i > 0) {
            int cp = s.codePointBefore(i);
            int n = Character.charCount(cp);
            int bl = utf8Len(s.substring(i - n, i));
            if (bytes + bl > maxBytes) break;
            bytes += bl;
            i -= n;
        }
        return s.substring(i);
    }

    private static String now() {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA);
        f.setTimeZone(TimeZone.getTimeZone("GMT+8"));
        return f.format(new Date()) + "（北京时间）";
    }
}
