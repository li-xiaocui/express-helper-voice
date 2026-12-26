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
import java.nio.charset.StandardCharsets;

/**
 * v1.99：在线提交反馈与调试日志。
 *
 * 流程：用户在「问题反馈」页填写内容并选择是否附带最近 5 天调试日志 →
 * 以 JSON POST 到腾讯云函数（在线反馈中转）→ 中转使用只保存在云函数环境变量里的
 * 仓库令牌，在 GitHub 开源仓库创建一个 Issue（标题以 [用户反馈] 开头，正文含反馈、
 * 机型版本信息与所选日志）。
 *
 * 安全说明：可写仓库的令牌只保存在云函数环境变量中，绝不随 APK 分发；
 * 这里内置的 ENDPOINT 只是一个收件地址，拿到它也无法读取或改写仓库。
 */
public final class FeedbackManager {

    /** 腾讯云函数（API 网关）HTTPS 访问地址；部署在线反馈中转后填入。为空表示尚未配置。 */
    public static final String ENDPOINT = "";

    /** 反馈文字与日志长度上限（与云函数端限制一致，避免被拒或截断）。 */
    private static final int MAX_CONTENT = 3000;
    private static final int MAX_LOGS = 40000;
    private static final int CONNECT_TIMEOUT = 15000;
    private static final int READ_TIMEOUT = 25000;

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
        if (TextUtils.isEmpty(ENDPOINT)) {
            ui.post(new Runnable() {
                @Override public void run() {
                    cb.onResult(false, null, "在线反馈服务尚未配置，请通过开发者邮箱反馈");
                }
            });
            return;
        }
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
                String msg = "网络异常，请稍后重试";
                try {
                    JSONObject body = new JSONObject();
                    body.put("content", finalContent);
                    body.put("version", versionName);
                    body.put("versionCode", versionCode);
                    body.put("device", device);
                    body.put("android", android);
                    body.put("sdk", sdk);
                    if (!TextUtils.isEmpty(logs)) body.put("logs", logs);
                    byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);

                    conn = (HttpURLConnection) new URL(ENDPOINT).openConnection();
                    conn.setRequestMethod("POST");
                    conn.setConnectTimeout(CONNECT_TIMEOUT);
                    conn.setReadTimeout(READ_TIMEOUT);
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    conn.setRequestProperty("Accept", "application/json");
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
                            if (bos.size() > 64 * 1024) break;
                        }
                        text = new String(bos.toByteArray(), StandardCharsets.UTF_8);
                    }
                    JSONObject res = parseResponse(text);
                    if (res != null) {
                        ok = res.optBoolean("ok", false);
                        url = res.optString("url", "");
                        if (TextUtils.isEmpty(url)) url = null;
                        String err = res.optString("error", "");
                        if (!ok) msg = TextUtils.isEmpty(err) ? ("提交失败（HTTP " + code + "）") : err;
                    } else {
                        msg = "服务返回异常（HTTP " + code + "）";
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

    /** 兼容：云函数可能直接返回业务 JSON，也可能被网关再包一层 {statusCode, headers, body:"…"}。 */
    private static JSONObject parseResponse(String text) {
        if (TextUtils.isEmpty(text)) return null;
        try {
            JSONObject o = new JSONObject(text);
            if (!o.has("ok") && o.has("body")) {
                String inner = o.optString("body", "");
                if (!TextUtils.isEmpty(inner)) {
                    try {
                        JSONObject o2 = new JSONObject(inner);
                        if (o2.has("ok")) return o2;
                    } catch (Exception ignored) {}
                }
            }
            return o;
        } catch (Exception e) {
            return null;
        }
    }
}
