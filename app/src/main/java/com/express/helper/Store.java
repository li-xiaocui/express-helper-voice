package com.express.helper;

import android.content.Context;
import android.content.SharedPreferences;
import android.provider.Settings;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class Store {
    private static final String PREFS = "express_helper_settings";
    private static final String CUST_FILE = "customers.json";
    private static final String RAW_FILE = "raw_capture.txt";
    private static final String LOG_FILE = "capture_log.txt";
    private static final String HISTORY_FILE = "history.json";
    /**
     * v1.25：手输取件码【独立存档】。
     * 取件码是找货凭据，绝不能跟着 customers.json 被重扫重写。这里用单独一个
     * SharedPreferences 文件 + commit() 同步落盘，输入每 characters 立即写入，
     * 即使进程被系统立刻冻结也不会丢。键为“姓名+地址”，房号读法漂移也不影响。
     */
    private static final String PICKUP_PREFS = "express_helper_pickup";
    private static final String PICKUP_KEY = "codes";

    /**
     * v1.33：手动备注【独立存档】，与取件码完全同构。
     * 用户在备注弹窗里的手动输入按 uid 存单独文件、commit() 同步落盘，
     * 逐字保存、不串户、重扫不覆盖；列表里有内容时优先显示。
     */
    private static final String NOTE_PREFS = "express_helper_manualnote";
    private static final String NOTE_KEY = "notes";

    /**
     * 默认小区关键字：v2.07 起为空。
     * 旧版内置的是开发者当地小区，分发给别人反而一个也匹配不上；
     * 现在由 Parser 在每次扫描结束后从收货地址自动学习小区名并保存（CommunityLearner）。
     * 已手动保存过关键字的老用户数据保存在 communityRules 里，不受默认值影响。
     */
    private static final String DEFAULT_COMMUNITIES = "";

    private Store() {}

    /**
     * v1.96：日志按「扫描清单」与「语音打印」分开、每天各一个 txt：
     *   扫描清单：scan_yyyyMMdd.txt（CaptureService / Parser / 首页操作等）
     *   语音打印：voice_yyyyMMdd.txt（LogBus / SpeechManager / PickAccessService 等）
     * 只保留最近 5 天，仅调试时通过长按首页标题一键导出，正常界面不再向用户展示日志。
     */
    private static final String LOG_SUFFIX = ".txt";
    private static final int LOG_KEEP_DAYS = 5;
    public static final String LOG_SCAN = "scan_";
    public static final String LOG_VOICE = "voice_";

    /** 当日日期 key，如 20261205。 */
    private static String todayKey() {
        return new java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.CHINA)
                .format(new java.util.Date());
    }

    /** v1.58：历史只保留当天；用 yyyyMMdd 比较，跨天自动作废旧记录。 */
    private static boolean isToday(long t) {
        String day = new java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.CHINA)
                .format(new java.util.Date(t));
        return day.equals(todayKey());
    }

    /**
     * 日志文件名 → 日期 key（yyyyMMdd）；非日志文件返回 null。
     * 新格式：scan_20261225.txt / voice_20261225.txt；
     * 旧格式：20261225.txt、log_2026-12-25.txt 也认，升级后历史不丢且会一并清理。
     */
    private static String logDayOf(String name) {
        if (TextUtils.isEmpty(name) || !name.endsWith(LOG_SUFFIX)) return null;
        String stem = name.substring(0, name.length() - LOG_SUFFIX.length());
        if (stem.matches("\\d{8}")) return stem;
        if (stem.startsWith(LOG_SCAN)) {
            String d = stem.substring(LOG_SCAN.length());
            return d.matches("\\d{8}") ? d : null;
        }
        if (stem.startsWith(LOG_VOICE)) {
            String d = stem.substring(LOG_VOICE.length());
            return d.matches("\\d{8}") ? d : null;
        }
        if (stem.startsWith("log_")) {
            String d = stem.substring(4).replace("-", "");
            if (d.matches("\\d{8}")) return d;
        }
        return null;
    }

    /**
     * v1.78：日志改为后台单线程异步批量写盘。
     * 调用方只入队，后台线程按类型（扫描 / 语音）分别合并成一批写盘；
     * 旧日志清理每天最多做一次（按当天日期缓存）。
     */
    private static final java.util.concurrent.ExecutorService LOG_EXEC =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private static final java.util.ArrayList<LogItem> LOG_QUEUE = new java.util.ArrayList<LogItem>();
    private static volatile String lastPrunedDay = "";

    private static final class LogItem {
        final String prefix;
        final String line;
        LogItem(String prefix, String line) { this.prefix = prefix; this.line = line; }
    }

    /** 追加一行到「扫描清单」当日日志（异步入队，后台批量落盘）。 */
    public static void log(Context c, String msg) { enqueueLog(c, LOG_SCAN, msg); }

    /** v1.96：追加一行到「语音打印」当日日志（与扫描清单日志分开保存）。 */
    public static void vlog(Context c, String msg) { enqueueLog(c, LOG_VOICE, msg); }

    private static void enqueueLog(Context c, final String prefix, String msg) {
        try {
            final String line = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.CHINA)
                    .format(new java.util.Date()) + " " + msg;
            synchronized (LOG_QUEUE) { LOG_QUEUE.add(new LogItem(prefix, line)); }
            final Context app = c.getApplicationContext();
            LOG_EXEC.execute(new Runnable() {
                @Override public void run() {
                    StringBuilder scanBatch = new StringBuilder();
                    StringBuilder voiceBatch = new StringBuilder();
                    synchronized (LOG_QUEUE) {
                        if (LOG_QUEUE.isEmpty()) return;
                        for (int i = 0; i < LOG_QUEUE.size(); i++) {
                            LogItem it = LOG_QUEUE.get(i);
                            if (LOG_VOICE.equals(it.prefix)) voiceBatch.append(it.line).append('\n');
                            else scanBatch.append(it.line).append('\n');
                        }
                        LOG_QUEUE.clear();
                    }
                    String day = todayKey();
                    writeLogBatch(app, LOG_SCAN + day + LOG_SUFFIX, scanBatch);
                    writeLogBatch(app, LOG_VOICE + day + LOG_SUFFIX, voiceBatch);
                    if (!day.equals(lastPrunedDay)) {
                        lastPrunedDay = day;
                        pruneOldLogs(app);
                    }
                }
            });
        } catch (Exception ignored) {}
    }

    private static void writeLogBatch(Context app, String fileName, StringBuilder batch) {
        if (batch.length() == 0) return;
        try {
            OutputStreamWriter w = new OutputStreamWriter(
                    app.openFileOutput(fileName, Context.MODE_APPEND), "UTF-8");
            w.write(batch.toString());
            w.close();
        } catch (Exception ignored) {}
    }

    /** 删除超过 5 天的日志文件（scan/voice/旧版，按文件名里的日期判断，不依赖文件修改时间）。 */
    private static void pruneOldLogs(Context c) {
        try {
            String[] files = c.fileList();
            long cutoff = System.currentTimeMillis() - LOG_KEEP_DAYS * 24L * 60 * 60 * 1000;
            java.text.SimpleDateFormat df =
                    new java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.CHINA);
            for (String f : files) {
                String day = logDayOf(f);
                if (day == null) continue;
                try {
                    if (df.parse(day).getTime() < cutoff) c.deleteFile(f);
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    /** 清空全部按日日志（扫描 + 语音 + 旧格式），兼容旧版单文件。 */
    public static void clearLog(Context c) {
        try {
            synchronized (LOG_QUEUE) { LOG_QUEUE.clear(); }
            String[] files = c.fileList();
            for (String f : files) {
                if (logDayOf(f) != null) c.deleteFile(f);
            }
        } catch (Exception ignored) {}
        writeFile(c, LOG_FILE, "");
    }

    /** 某类日志某一天的文件名：scan_20261225.txt / voice_20261225.txt。 */
    public static String logFileName(String prefix, String day) { return prefix + day + LOG_SUFFIX; }

    /** 列出某类日志有内容的日期（yyyyMMdd），从新到旧。扫描类型兼容旧版日志文件。 */
    public static List<String> listLogDays(Context c, String prefix) {
        List<String> days = new ArrayList<String>();
        try {
            java.util.Set<String> set = new java.util.HashSet<String>();
            for (String f : c.fileList()) {
                String d = logDayOf(f);
                if (d == null) continue;
                if (f.startsWith(prefix)) set.add(d);
                else if (LOG_SCAN.equals(prefix) && !f.startsWith(LOG_VOICE)
                        && !f.startsWith(LOG_SCAN)) set.add(d);
            }
            days.addAll(set);
            java.util.Collections.sort(days);
            java.util.Collections.reverse(days);
        } catch (Exception ignored) {}
        return days;
    }

    /** 读取某类日志指定日期的内容；扫描类型合并旧格式历史，升级不丢。 */
    public static String loadLogForDay(Context c, String prefix, String day) {
        String s = readFile(c, logFileName(prefix, day));
        if (day != null && day.length() == 8 && LOG_SCAN.equals(prefix)) {
            // 同日旧文件（yyyyMMdd.txt / log_yyyy-MM-dd.txt）在升级当天可能仍有内容，拼在新文件后面
            String legacyDay = readFile(c, day + LOG_SUFFIX);
            String oldName = "log_" + day.substring(0, 4) + "-" + day.substring(4, 6)
                    + "-" + day.substring(6, 8) + LOG_SUFFIX;
            String legacyOld = readFile(c, oldName);
            if (!TextUtils.isEmpty(legacyDay)) s = s + legacyDay;
            if (!TextUtils.isEmpty(legacyOld)) s = s + legacyOld;
        }
        return s;
    }

    /** 读取最近 5 天某类全部日志（按日期从旧到新），每段带日期标题；扫描类型兼容旧版单文件。 */
    public static String loadLog(Context c, String prefix) {
        StringBuilder sb = new StringBuilder();
        List<String> days = listLogDays(c, prefix);
        java.util.Collections.sort(days); // 旧→新
        for (String d : days) {
            String content = loadLogForDay(c, prefix, d);
            if (content.length() == 0) continue;
            if (sb.length() > 0) sb.append("\n");
            sb.append("===== ").append(d).append(" =====\n").append(content);
        }
        if (LOG_SCAN.equals(prefix)) {
            String legacy = readFile(c, LOG_FILE);
            if (!TextUtils.isEmpty(legacy)) {
                if (sb.length() > 0) sb.append("\n");
                sb.append("===== 旧日志 =====\n").append(legacy);
            }
        }
        return sb.toString();
    }

    /** 兼容旧调用：默认读取扫描清单日志。 */
    public static List<String> listLogDays(Context c) { return listLogDays(c, LOG_SCAN); }
    public static String logFileName(String day) { return logFileName(LOG_SCAN, day); }
    public static String loadLogForDay(Context c, String day) { return loadLogForDay(c, LOG_SCAN, day); }
    public static String loadLog(Context c) { return loadLog(c, LOG_SCAN); }

    public static String getPref(Context c, String key, String def) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        return p.getString(key, def);
    }

    public static void setPref(Context c, String key, String value) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(key, value).apply();
    }

    /** v1.91：默认最多滑动次数。按当前行者列表实测约 1 单/次（38% 屏高上滑），200 次可覆盖 180 单以上。 */
    public static final String DEFAULT_MAX_SCROLL = "200";
    /** 旧版默认最多滑动次数；仅当存储值仍等于该默认值时才迁移，尊重用户自定义值。 */
    private static final String LEGACY_DEFAULT_MAX_SCROLL = "60";

    /** 读取最多滑动次数；空值或仍是旧默认 60 时升级为 200 并落盘。 */
    public static String getMaxScroll(Context c) {
        String v = getPref(c, "maxScroll", DEFAULT_MAX_SCROLL);
        String t = v == null ? "" : v.trim();
        if (t.length() == 0 || LEGACY_DEFAULT_MAX_SCROLL.equals(t)) {
            try { setPref(c, "maxScroll", DEFAULT_MAX_SCROLL); } catch (Exception ignored) {}
            return DEFAULT_MAX_SCROLL;
        }
        return t;
    }

    public static boolean isServiceEnabled(Context c) {
        try {
            String flat = Settings.Secure.getString(c.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (TextUtils.isEmpty(flat)) return false;
            // v1.94：兼容不同 ROM 的写法（全类名 / 简写 .CaptureService / 大小写差异），
            // 与语音页 isAccessibilityEnabled 的匹配口径保持一致，避免明明已开启却判定未开启。
            String pkg = c.getPackageName();
            String full = CaptureService.class.getName();
            for (String raw : flat.split(":")) {
                String p = raw.trim();
                if (p.length() == 0) continue;
                if (!p.toLowerCase(java.util.Locale.ROOT).startsWith(pkg.toLowerCase(java.util.Locale.ROOT))) continue;
                if (p.endsWith("/" + full) || p.endsWith(".CaptureService")) return true;
            }
        } catch (Throwable t) {
            return false;
        }
        return false;
    }

    /** 写入“待抓取”请求标志：即使广播丢失，服务下次收到无障碍事件也能补上。 */
    public static void requestCapture(Context c) {
        setPref(c, "captureRequested", String.valueOf(System.currentTimeMillis()));
    }

    public static boolean hasCaptureRequest(Context c) {
        String v = getPref(c, "captureRequested", "0");
        return !TextUtils.isEmpty(v) && !"0".equals(v);
    }

    /** 消费请求标志，防止广播和事件兜底重复触发。 */
    public static boolean consumeCaptureRequest(Context c) {
        if (!hasCaptureRequest(c)) return false;
        setPref(c, "captureRequested", "0");
        return true;
    }

    // ---------- v1.45：待取件界面学习模板 ----------
    private static final String UI_TEMPLATE_KEY = "uiTemplateMarkers";
    private static final String LEARN_REQUEST_KEY = "learnRequested";

    /** 保存学习到的界面标记词（用 | 分隔），并记下学习时间。 */
    public static void saveUiTemplate(Context c, String markers) {
        setPref(c, UI_TEMPLATE_KEY, markers == null ? "" : markers);
        setPref(c, "uiTemplateAt", String.valueOf(System.currentTimeMillis()));
    }

    /** 读取已学习的界面标记词；空串表示从未学习过。 */
    public static String loadUiTemplate(Context c) {
        return getPref(c, UI_TEMPLATE_KEY, "");
    }

    public static boolean hasUiTemplate(Context c) {
        String s = loadUiTemplate(c);
        return !TextUtils.isEmpty(s);
    }

    /** 清除学习模板（设置页"清除学习状态"用），同时清掉时间戳与残留请求。 */
    public static void clearUiTemplate(Context c) {
        setPref(c, UI_TEMPLATE_KEY, "");
        setPref(c, "uiTemplateAt", "");
        setPref(c, LEARN_REQUEST_KEY, "0");
    }

    /** 写入学习请求标志，供服务在读屏流程中消费。 */
    public static void requestLearn(Context c) {
        setPref(c, LEARN_REQUEST_KEY, String.valueOf(System.currentTimeMillis()));
    }

    public static boolean hasLearnRequest(Context c) {
        String v = getPref(c, LEARN_REQUEST_KEY, "0");
        return !TextUtils.isEmpty(v) && !"0".equals(v);
    }

    public static boolean consumeLearnRequest(Context c) {
        if (!hasLearnRequest(c)) return false;
        setPref(c, LEARN_REQUEST_KEY, "0");
        return true;
    }

    // ---------- 小区关键字规则 ----------

    /** 每行一个小区：小区名,别名1,别名2…（逗号/空格/顿号均可分隔） */
    public static List<String> loadCommunityRules(Context c) {
        String raw = getPref(c, "communityRules", DEFAULT_COMMUNITIES);
        List<String> out = new ArrayList<String>();
        if (TextUtils.isEmpty(raw)) return out;
        String[] lines = raw.split("\\n");
        for (String line : lines) {
            String s = line.trim();
            if (s.length() > 0) out.add(s);
        }
        return out;
    }

    public static void saveCommunityRules(Context c, List<String> rules) {
        StringBuilder sb = new StringBuilder();
        if (rules != null) {
            for (String r : rules) {
                String s = r == null ? "" : r.trim();
                if (s.length() > 0) sb.append(s).append('\n');
            }
        }
        setPref(c, "communityRules", sb.toString());
    }

    /** 小区显示名列表（每行第一个词），供“移动到小区”用。 */
    public static List<String> loadCommunityNames(Context c) {
        List<String> out = new ArrayList<String>();
        for (String rule : loadCommunityRules(c)) {
            String[] parts = rule.split("[,，、\\s]+");
            if (parts.length > 0 && parts[0].trim().length() > 0) out.add(parts[0].trim());
        }
        return out;
    }

    // ---------- 手输取件码：独立存档，逐字同步落盘 ----------

    /**
     * v1.28：取件码存档键只认 uid —— 每行唯一、永不重复、跨重扫保持稳定。
     * 之前用运单号/姓名/房号拼键都会撞：运单号在多张卡片重复、姓名会重名、
     * 房号会漂移。任何基于“内容”的键都无法保证唯一，只有专门的身份 ID 才行。
     */
    private static String codeKeyOf(Customer x) {
        return "u:" + ensureUid(x);
    }

    /**
     * 为没有 uid 的客户生成稳定唯一 ID。
     * 格式：时间戳(hex) + 计数器 + 随机数，碰撞概率可忽略。
     * 注意：调用方必须在“认领旧行”之后再调用，才能继承旧行的 uid。
     */
    private static long uidCounter = 0;
    static String ensureUid(Customer x) {
        if (x == null) return "";
        if (TextUtils.isEmpty(x.uid)) {
            x.uid = Long.toHexString(System.currentTimeMillis())
                    + Long.toHexString(++uidCounter)
                    + Long.toHexString((long) (Math.random() * 0xFFFFFF));
        }
        return x.uid;
    }

    private static Map<String, String> loadPickupCodes(Context c) {
        Map<String, String> map = new HashMap<String, String>();
        try {
            SharedPreferences p = c.getSharedPreferences(PICKUP_PREFS, Context.MODE_PRIVATE);
            String json = p.getString(PICKUP_KEY, "");
            if (TextUtils.isEmpty(json)) return map;
            JSONObject o = new JSONObject(json);
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                map.put(k, o.optString(k, ""));
            }
        } catch (Exception ignored) {}
        return map;
    }

    /**
     * 逐字保存单个取件码。用 commit() 而不是 apply()：同步写磁盘，
     * 用户输完立刻切后台/系统杀进程也不会丢这一位。
     */
    public static void savePickupCode(Context c, Customer x, String code) {
        if (x == null) return;
        try {
            String k = codeKeyOf(x);
            Map<String, String> map = loadPickupCodes(c);
            map.put(k, code == null ? "" : code);
            JSONObject o = new JSONObject();
            for (Map.Entry<String, String> e : map.entrySet()) o.put(e.getKey(), e.getValue());
            SharedPreferences p = c.getSharedPreferences(PICKUP_PREFS, Context.MODE_PRIVATE);
            p.edit().putString(PICKUP_KEY, o.toString()).commit();
        } catch (Exception ignored) {}
    }

    /** 读取某户的手输取件码；只认这一行自己的唯一键，绝不串到别的客户。 */
    public static String getPickupCode(Context c, Customer x) {
        if (x == null) return "";
        try {
            Map<String, String> map = loadPickupCodes(c);
            String v = map.get(codeKeyOf(x));
            return v == null ? "" : v;
        } catch (Exception ignored) {}
        return "";
    }

    /**
     * v1.28：取件码按 uid 绑定。旧存档的键（id:/nr:/ck:）无法可靠归属到某一行，
     * 一次性迁移时全部丢弃，以清单里“跟着这一行”的 pickupCode 为准重建 u:uid 存档。
     * 历史串码：同一码出现在不同 uid 上判定为串码，清空（宁可补录也不串户）。
     */
    private static void applyPickupCodes(Context c, List<Customer> list) {
        // 1) 每行先确保有 uid（loadCustomers 阶段还没有 uid 的老数据在这里补）
        for (Customer x : list) ensureUid(x);

        if (!"1".equals(getPref(c, "pickupFixV128", "0"))) {
            // 清掉历史串码：不同 uid 出现相同码
            Map<String, String> owner = new HashMap<String, String>();
            Set<String> crossed = new HashSet<String>();
            for (Customer x : list) {
                String code = x.pickupCode == null ? "" : x.pickupCode.trim();
                if (code.length() < 3) continue;
                String prev = owner.get(code);
                if (prev == null) owner.put(code, x.uid);
                else if (!prev.equals(x.uid)) crossed.add(code);
            }
            for (Customer x : list) {
                if (crossed.contains(x.pickupCode == null ? "" : x.pickupCode.trim())) {
                    x.pickupCode = "";
                }
            }
            // 丢弃所有旧键，以清单为准重建 uid 存档
            Map<String, String> fresh = new HashMap<String, String>();
            for (Customer x : list) {
                if (!TextUtils.isEmpty(x.pickupCode)) fresh.put(codeKeyOf(x), x.pickupCode);
            }
            writePickupCodes(c, fresh);
            saveCustomers(c, list);
            setPref(c, "pickupFixV128", "1");
            setPref(c, "pickupFixV127", "1"); // 让 v1.27 的旧迁移不再执行
        }

        // 2) 清单里跟行的码是权威；独立存档只在清单为空时兜底恢复
        Map<String, String> map = loadPickupCodes(c);
        for (Customer x : list) {
            if (!TextUtils.isEmpty(x.pickupCode)) continue;
            String saved = map.get(codeKeyOf(x));
            if (!TextUtils.isEmpty(saved)) x.pickupCode = saved;
        }
    }

    /** 整表写入取件码存档（同步落盘）。 */
    private static void writePickupCodes(Context c, Map<String, String> map) {
        try {
            JSONObject o = new JSONObject();
            for (Map.Entry<String, String> e : map.entrySet()) o.put(e.getKey(), e.getValue());
            SharedPreferences p = c.getSharedPreferences(PICKUP_PREFS, Context.MODE_PRIVATE);
            p.edit().putString(PICKUP_KEY, o.toString()).commit();
        } catch (Exception ignored) {}
    }

    // ---------- 手动备注：独立存档，逐字同步落盘（与取件码同构） ----------

    /** 手动备注存档键只认 uid：每行唯一、跨重扫稳定，绝不用姓名/房号等会重复的内容。 */
    private static String noteKeyOf(Customer x) {
        return "u:" + ensureUid(x);
    }

    private static Map<String, String> loadManualNotes(Context c) {
        Map<String, String> map = new HashMap<String, String>();
        try {
            SharedPreferences p = c.getSharedPreferences(NOTE_PREFS, Context.MODE_PRIVATE);
            String json = p.getString(NOTE_KEY, "");
            if (TextUtils.isEmpty(json)) return map;
            JSONObject o = new JSONObject(json);
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                map.put(k, o.optString(k, ""));
            }
        } catch (Exception ignored) {}
        return map;
    }

    /** 逐字保存单个手动备注。commit() 同步写磁盘，切后台/杀进程都不丢。 */
    public static void saveManualNote(Context c, Customer x, String text) {
        if (x == null) return;
        try {
            String k = noteKeyOf(x);
            Map<String, String> map = loadManualNotes(c);
            map.put(k, text == null ? "" : text);
            JSONObject o = new JSONObject();
            for (Map.Entry<String, String> e : map.entrySet()) o.put(e.getKey(), e.getValue());
            SharedPreferences p = c.getSharedPreferences(NOTE_PREFS, Context.MODE_PRIVATE);
            p.edit().putString(NOTE_KEY, o.toString()).commit();
        } catch (Exception ignored) {}
    }

    /** 读取某户的手动备注；只认这一行自己的唯一键，绝不串到别的客户。 */
    public static String getManualNote(Context c, Customer x) {
        if (x == null) return "";
        try {
            Map<String, String> map = loadManualNotes(c);
            String v = map.get(noteKeyOf(x));
            return v == null ? "" : v;
        } catch (Exception ignored) {}
        return "";
    }

    /** 清单里跟行的备注为空时，用独立存档按 uid 兜底恢复。 */
    private static void applyManualNotes(Context c, List<Customer> list) {
        for (Customer x : list) ensureUid(x);
        Map<String, String> map = loadManualNotes(c);
        for (Customer x : list) {
            if (!TextUtils.isEmpty(x.manualNote)) continue;
            String saved = map.get(noteKeyOf(x));
            if (!TextUtils.isEmpty(saved)) x.manualNote = saved;
        }
    }

    // ---------- 文件读写 ----------

    private static String readFile(Context c, String name) {
        StringBuilder sb = new StringBuilder();
        try {
            FileInputStream in = c.openFileInput(name);
            BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            r.close();
        } catch (Exception ignored) {}
        return sb.toString();
    }

    private static void writeFile(Context c, String name, String content) {
        try {
            OutputStreamWriter w = new OutputStreamWriter(c.openFileOutput(name, Context.MODE_PRIVATE), "UTF-8");
            w.write(content);
            w.close();
        } catch (Exception ignored) {}
    }

    public static List<Customer> loadCustomers(Context c) {
        List<Customer> list = new ArrayList<Customer>();
        String json = readFile(c, CUST_FILE);
        if (json.length() == 0) return list;
        // v1.8 一次性修正：旧版把同一张卡重复读到的次数累加成件数（如 ×5）。
        // 按原文“共 N单”重新计算，没有该标记就恢复为 1 件。
        boolean fixCount = !"1".equals(getPref(c, "countFixV18", "0"));
        try {
            JSONArray arr = new JSONArray(json);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Customer x = new Customer();
                x.uid = o.optString("uid", "");
                x.id = o.optString("id", "");
                x.community = o.optString("community", "");
                x.rawCommunity = o.optString("rawCommunity", "");
                x.communityManual = o.optBoolean("communityManual", false);
                x.name = o.optString("name", "");
                x.building = o.optInt("building", 9999);
                x.unit = o.optInt("unit", 9999);
                x.room = o.optInt("room", 9999);
                x.roomLabel = o.optString("roomLabel", "");
                // v1.24：这里【绝不能】再用 validPickup 过滤。用户手输的取件码可能带空格、
                // 短横线或来自短信的分隔符，旧版读取时一律清成空串，退后台再进来就“丢失”。
                // 解析器写入的码本身已保证 4 位纯数字，存档里是什么就原样读什么。
                x.pickupCode = o.optString("pickupCode", "");
                x.note = o.optString("note", "");
                x.manualNote = o.optString("manualNote", "");
                x.rawText = o.optString("rawText", "");
                x.done = o.optBoolean("done", false);
                x.count = o.optInt("count", 1);
                // v1.23：行者里消失、需要人工核实是否已取货（淡黄底色）
                x.vanished = o.optBoolean("vanished", false);
                // v1.19：截止时间与原始时段
                x.deadline = o.optLong("deadline", 0);
                x.slotText = o.optString("slotText", "");
                if (fixCount) x.count = Parser.countFromRaw(x.rawText);
                list.add(x);
            }
            // v1.25：独立存档覆盖，手输取件码永远优先于清单里的内容
            applyPickupCodes(c, list);
            // v1.33：手动备注同样按 uid 从独立存档兜底恢复
            applyManualNotes(c, list);
            if (fixCount) {
                setPref(c, "countFixV18", "1");
                saveCustomers(c, list);
            }
        } catch (Exception ignored) {}
        return list;
    }

    public static void saveCustomers(Context c, List<Customer> list) {
        try {
            JSONArray arr = new JSONArray();
            for (Customer x : list) {
                JSONObject o = new JSONObject();
                ensureUid(x);
                o.put("uid", x.uid);
                o.put("id", x.id);
                o.put("community", x.community);
                o.put("rawCommunity", x.rawCommunity);
                o.put("communityManual", x.communityManual);
                o.put("name", x.name);
                o.put("building", x.building);
                o.put("unit", x.unit);
                o.put("room", x.room);
                o.put("roomLabel", x.roomLabel);
                o.put("pickupCode", x.pickupCode);
                o.put("note", x.note);
                o.put("manualNote", x.manualNote);
                o.put("rawText", x.rawText);
            o.put("done", x.done);
            o.put("count", x.count);
            o.put("vanished", x.vanished);
            o.put("deadline", x.deadline);
            o.put("slotText", x.slotText == null ? "" : x.slotText);
            arr.put(o);
            }
            writeFile(c, CUST_FILE, arr.toString());
            // v1.26：不再把清单里的取件码反向写回独立存档，
            // 避免折叠/展开时未填值的内存对象把手输码冲掉。
        } catch (Exception ignored) {}
    }

    /**
     * 合并键：楼栋房号 + 姓名，两者都一致才算同一客户（多件）。
     * 缺姓名或缺房号时不用房号单独配对，退回运单号，避免把不同客户误并。
     */
    private static String keyOf(Customer x) {
        String nm = TextUtils.isEmpty(x.name) ? "" : x.name.trim();
        String room;
        if (x.building != 9999 && x.room != 9999) {
            room = x.building + "-" + x.unit + "-" + x.room;
        } else {
            room = TextUtils.isEmpty(x.roomLabel) ? "" : x.roomLabel.trim();
        }
        if (!TextUtils.isEmpty(nm) && !TextUtils.isEmpty(room) && !"—".equals(room)) {
            return room + "|" + nm;
        }
        // v1.14：无房号同名客户先比对收货地址，地址一致才算同一客户；
        // 与 Parser.cardIdentity 保持同一规则，避免新旧数据键不一致而重复累积。
        if (!TextUtils.isEmpty(nm)) {
            String addr = Parser.addressOf(x).replaceAll("[\\s·•\\-—－,，、|｜:：;；（）()]", "");
            return "nm:" + nm + "|" + addr;
        }
        return TextUtils.isEmpty(x.id) ? x.rawText : x.id;
    }

    /** 一键清空：清清单 + 取件码/手动备注独立存档，保留设置、小区关键字和日志。
     *  v1.53：跨天分组学习存档 LEARN_PREFS 也刻意不在这里清——它的意义就是跨天记忆。 */
    public static void clearAllCustomers(Context c) {
        writeFile(c, CUST_FILE, "[]");
        try {
            SharedPreferences p = c.getSharedPreferences(PICKUP_PREFS, Context.MODE_PRIVATE);
            p.edit().putString(PICKUP_KEY, "{}").commit();
            SharedPreferences np = c.getSharedPreferences(NOTE_PREFS, Context.MODE_PRIVATE);
            np.edit().putString(NOTE_KEY, "{}").commit();
        } catch (Exception ignored) {}
    }

    /* ============ v1.53：跨天分组学习（保守身份键，宁可漏学也不串户） ============
     * 结构：{"m":{身份键→小区}, "alias":{宽松键→精确键}}
     * 身份键两层：
     *   精确 = 姓名 + 去掉符号的房号（如 张某|1901，来自 1-901）
     *   宽松 = 姓名 + 只保留汉字/字母的地址（+ 楼栋号），房号/房间号写法漂移时兜底
     * 绝不只用姓名，避免同名不同户被错误记忆。
     */
    private static final String LEARN_PREFS = "express_helper_grouplearn";
    private static final String LEARN_KEY = "map";

    private static String learnName(Customer x) {
        String nm = TextUtils.isEmpty(x.name) ? "" : x.name.trim();
        return nm.replaceAll("[\\s·•\\-—－,，、|｜:：]", "");
    }

    private static String learnRoom(Customer x) {
        String r = TextUtils.isEmpty(x.roomLabel) ? x.roomText() : x.roomLabel;
        if (TextUtils.isEmpty(r)) return "";
        return r.replaceAll("[^0-9]", "");
    }

    /** 宽松键：姓名 + 纯汉字/字母地址（去掉门牌数字），不带楼栋号，房号变化也能认出。 */
    private static String aliasLearnKey(Customer x) {
        String nm = learnName(x);
        String addr = TextUtils.isEmpty(Parser.addressOf(x)) ? ""
                : Parser.addressOf(x).replaceAll("[^\\u4e00-\\u9fa5a-zA-Z]", "");
        if (nm.length() == 0 || addr.length() == 0) return "";
        return "a:" + nm + "|" + addr;
    }

    /** 带楼栋号的宽松键：同小区同名但不同楼栋不会误认。 */
    private static String aliasWithBuilding(Customer x) {
        String base = aliasLearnKey(x);
        if (base.length() == 0) return "";
        return x.building > 0 ? base + "|b" + x.building : base;
    }

    private static String primaryLearnKey(Customer x) {
        String nm = learnName(x);
        if (nm.length() == 0) return "";
        String room = learnRoom(x);
        if (room.length() > 0) return "r:" + nm + "|" + room;
        return aliasLearnKey(x);
    }

    private static JSONObject learnRoot(Context c) {
        try {
            String s = c.getSharedPreferences(LEARN_PREFS, Context.MODE_PRIVATE)
                    .getString(LEARN_KEY, "");
            if (!TextUtils.isEmpty(s)) return new JSONObject(s);
        } catch (Exception ignored) {}
        return new JSONObject();
    }

    private static JSONObject learnChild(JSONObject root, String name) {
        JSONObject o = root.optJSONObject(name);
        if (o == null) {
            o = new JSONObject();
            try { root.put(name, o); } catch (Exception ignored) {}
        }
        return o;
    }

    private static void saveLearn(Context c, JSONObject root) {
        try {
            c.getSharedPreferences(LEARN_PREFS, Context.MODE_PRIVATE)
                    .edit().putString(LEARN_KEY, root.toString()).commit();
        } catch (Exception ignored) {}
    }

    /** 用户手动移动后记一笔：同一身份下次出现时自动归到这个小区。 */
    public static void recordLearnedCommunity(Context c, Customer x, String community) {
        if (c == null || x == null || TextUtils.isEmpty(community)) return;
        String primary = primaryLearnKey(x);
        String alias = aliasLearnKey(x);
        if (primary.length() == 0) return;
        JSONObject root = learnRoot(c);
        JSONObject m = learnChild(root, "m");
        JSONObject aliases = learnChild(root, "alias");
        try {
            m.put(primary, community);
            if (alias.length() > 0 && !alias.equals(primary)) aliases.put(alias, primary);
            String withB = aliasWithBuilding(x);
            if (withB.length() > 0 && !withB.equals(primary) && !withB.equals(alias)) {
                aliases.put(withB, primary);
            }
            saveLearn(c, root);
        } catch (Exception ignored) {}
    }

    /** 查学习结果：精确键优先，再走宽松别名；认不出就返回空，绝不猜。 */
    public static String lookupLearnedCommunity(Context c, Customer x) {
        if (c == null || x == null) return "";
        JSONObject root = learnRoot(c);
        JSONObject m = root.optJSONObject("m");
        JSONObject aliases = root.optJSONObject("alias");
        if (m == null) return "";
        try {
            String primary = primaryLearnKey(x);
            String got = primary.length() == 0 ? "" : m.optString(primary, "");
            if (TextUtils.isEmpty(got)) {
                // 先直接按地址键找（第一天没房号时就是这么存的），再走别名表。
                String base = aliasLearnKey(x);
                String withB = aliasWithBuilding(x);
                if (base.length() > 0) got = m.optString(base, "");
                if (TextUtils.isEmpty(got) && aliases != null) {
                    String real = withB.length() == 0 ? "" : aliases.optString(withB, "");
                    if (TextUtils.isEmpty(real)) real = aliases.optString(base, "");
                    if (real.length() > 0) got = m.optString(real, "");
                }
            }
            return TextUtils.isEmpty(got) ? "" : got;
        } catch (Exception ignored) { return ""; }
    }

    public static boolean hasLearnedCommunity(Context c, Customer x) {
        return !TextUtils.isEmpty(lookupLearnedCommunity(c, x));
    }

    /** 忘掉某一个人的学习记录（误移后可在备注弹窗里撤销）。 */
    public static void forgetLearnedCommunity(Context c, Customer x) {
        if (c == null || x == null) return;
        JSONObject root = learnRoot(c);
        JSONObject m = root.optJSONObject("m");
        JSONObject aliases = root.optJSONObject("alias");
        if (m == null) return;
        try {
            String primary = primaryLearnKey(x);
            m.remove(primary);
            if (aliases != null) {
                Iterator<String> it = aliases.keys();
                List<String> drop = new ArrayList<String>();
                while (it.hasNext()) {
                    String k = it.next();
                    if (primary.equals(aliases.optString(k, ""))) drop.add(k);
                }
                for (String k : drop) aliases.remove(k);
            }
            saveLearn(c, root);
        } catch (Exception ignored) {}
    }

    /** 清空全部分组学习记录（设置页单独入口，与“清除全部数据”无关）。 */
    public static void clearGroupLearning(Context c) {
        if (c == null) return;
        try {
            c.getSharedPreferences(LEARN_PREFS, Context.MODE_PRIVATE)
                    .edit().remove(LEARN_KEY).commit();
        } catch (Exception ignored) {}
    }

    /** 已学习人数（按精确键计数，不含别名）。 */
    public static int countGroupLearning(Context c) {
        if (c == null) return 0;
        JSONObject m = learnRoot(c).optJSONObject("m");
        return m == null ? 0 : m.length();
    }

    /**
     * 回退身份键：姓名 + 归一化收货地址。
     * v1.24：同一个客户在不同屏里房号读法可能不同（如“19楼”与“19-2-1403”、、
     * “6-1-1002”与“—”），严格键对不上时用它把旧行的手输取件码接过来，
     * 同时避免同一客户被拆成两行。
     */
    private static String fallbackKeyOf(Customer x) {
        String nm = TextUtils.isEmpty(x.name) ? "" : x.name.trim();
        if (TextUtils.isEmpty(nm)) return "";
        String addr = Parser.addressOf(x).replaceAll("[\\s·•\\-—－,，、|｜:：;；（）()]", "");
        return "nm:" + nm + "|" + addr;
    }

    /** 把用户填写过的信息（uid/取件码/勾选/手动小区/备注）从旧行继承到新行。 */
    private static void inheritUserFields(Context c, Customer old, Customer fresh,
                                          boolean resetPickup, boolean resetNote) {
        // v1.28：uid 是身份本身，必须首先继承。否则重扫后 uid 全变，码就“丢”了。
        if (!TextUtils.isEmpty(old.uid)) fresh.uid = old.uid;
        // 取件码是找货凭据，用户填过就绝不能被重扫覆盖。
        // resetPickup 是 v1.6 的一次性迁移（清掉旧版错码），只有那一次允许覆盖。
        if (!resetPickup && !TextUtils.isEmpty(old.pickupCode)) {
            fresh.pickupCode = old.pickupCode;
        }
        if (old.done) fresh.done = true;
        if (old.communityManual) {
            fresh.communityManual = true;
            fresh.community = old.community;
        }
        if (resetNote || TextUtils.isEmpty(fresh.note)) fresh.note = old.note;
        // v1.33：手动备注是用户手写内容，重扫绝不覆盖；独立存档再按 uid 兜底。
        if (!TextUtils.isEmpty(old.manualNote)) {
            fresh.manualNote = old.manualNote;
        } else {
            String saved = getManualNote(c, fresh);
            if (!TextUtils.isEmpty(saved)) fresh.manualNote = saved;
        }
    }

    /**
     * 合并新抓取的数据：
     * - 同一“房号+姓名”合并成一行，件数取本次值（不累加）；
     * - 用户手动移动过的小区、填写的取件码/备注/勾选都保留；
     * - v1.23 起【永不自动删除】本次没扫到的条目，只标记 vanished=true 供 UI 标淡黄；
     * - v1.24 起严格键对不上时再按“姓名+地址”回退匹配，防止房号读法漂移导致
     *   取件码丢失、同一客户出现两行。
     */
    public static void mergeCaptured(Context c, List<Customer> captured) {
        List<Customer> old = loadCustomers(c);
        boolean resetNote = !"1".equals(getPref(c, "noteResetV15", "0"));
        // v1.6 一次性修正：旧版把“运单尾号”当取件码，升级后按新规则刷新（含清空错的）
        boolean resetPickup = !"1".equals(getPref(c, "pickupFixV16", "0"));

        // 1) 本次扫描结果先按严格身份键去重，件数取最大值不累加。
        LinkedHashMap<String, Customer> scanned = new LinkedHashMap<String, Customer>();
        for (Customer n : captured) {
            String k = keyOf(n);
            if (TextUtils.isEmpty(k)) continue;
            Customer s = scanned.get(k);
            if (s == null) {
                scanned.put(k, n);
            } else {
                // 同一客户多件是“共 N单”这类同一批抓取里的重复描述，
                // 不是多次扫描累加。取最大值，避免越抓越多。
                s.count = Math.max(s.count, n.count);
            }
        }

        // 2) 回退索引：姓名 + 地址，供房号读法不一致时认领旧行。
        Map<String, Customer> byFallback = new HashMap<String, Customer>();
        for (Customer n : scanned.values()) {
            String fk = fallbackKeyOf(n);
            if (!TextUtils.isEmpty(fk) && !byFallback.containsKey(fk)) byFallback.put(fk, n);
        }

        // v1.46：姓名兜底索引。v1.40 后读屏串卡会让同一客户房号在多次识别间漂移，
        // 严格键(房号|姓名)与回退键(姓名|地址)都可能对不上，旧行就被当成“行者已消失”
        // 残留成淡黄待核行，越积越多（实测界面 64 件 >> 单次识别 52 件）。
        // Parser 已保证单次结果里同名只有一户，这里再按姓名认领，消除跨轮累积。
        Map<String, Customer> byName = new HashMap<String, Customer>();
        for (Customer n : scanned.values()) {
            String nm = TextUtils.isEmpty(n.name) ? "" : n.name.trim();
            if (!TextUtils.isEmpty(nm) && !byName.containsKey(nm)) byName.put(nm, n);
        }

        // 3) 旧清单逐条认领：严格键 → 回退键 → 姓名；认领成功就把用户信息并进新行，
        //    旧行不再单独保留（否则就是用户看到的“雷东东/秦久重复”）。
        LinkedHashMap<String, Customer> map = new LinkedHashMap<String, Customer>();
        for (Customer e : old) {
            String k = keyOf(e);
            if (TextUtils.isEmpty(k)) continue;
            Customer target = scanned.get(k);
            if (target == null) {
                target = byFallback.get(fallbackKeyOf(e));
            }
            if (target == null) {
                String nm = TextUtils.isEmpty(e.name) ? "" : e.name.trim();
                if (!TextUtils.isEmpty(nm)) target = byName.get(nm);
            }
            if (target != null) {
                inheritUserFields(c, e, target, resetPickup, resetNote);
            } else {
                map.put(k, e);
            }
        }
        for (Map.Entry<String, Customer> en : scanned.entrySet()) {
            map.put(en.getKey(), en.getValue());
        }

        // v1.23：不再自动删除任何条目。
        // 这个助手是用来记录“哪些订单还没取货”的；行者里的订单提前揽收/完结后，
        // 货可能还没取，一旦被当残留清掉就会漏取，后果比多显示一条严重得多。
        // 多重冗余：① 永不自动删除；② 本次没扫到的自动标记 vanished，UI 标淡黄提醒核实；
        //          ③ 填过取件码的订单本身就有可见凭据；④ 勾选完成的只排到末尾、不自动清。
        // 真正要删除时由用户手动点“清除勾选记录”。
        for (Map.Entry<String, Customer> en : map.entrySet()) {
            Customer e = en.getValue();
            if (e == null) continue;
            e.vanished = !scanned.containsKey(en.getKey());
        }

        saveCustomers(c, new ArrayList<Customer>(map.values()));
        if (resetNote) setPref(c, "noteResetV15", "1");
        if (resetPickup) setPref(c, "pickupFixV16", "1");
    }

    /** 取件码只保留恰好 4 位纯数字；旧的 1 位遮挡码在这里一并清理。 */
    private static String validPickup(String s) {
        if (TextUtils.isEmpty(s)) return "";
        String t = s.trim();
        if (t.length() != 4) return "";
        for (int i = 0; i < 4; i++) {
            char ch = t.charAt(i);
            if (ch < '0' || ch > '9') return "";
        }
        return t;
    }

    // ---------- 已取件历史（v1.58：只保留当天，可手动删除） ----------

    private static JSONObject customerToJson(Customer x) {
        JSONObject o = new JSONObject();
        try {
            ensureUid(x);
            o.put("uid", x.uid);
            o.put("id", x.id);
            o.put("community", x.community);
            o.put("rawCommunity", x.rawCommunity);
            o.put("communityManual", x.communityManual);
            o.put("name", x.name);
            o.put("building", x.building);
            o.put("unit", x.unit);
            o.put("room", x.room);
            o.put("roomLabel", x.roomLabel);
            o.put("pickupCode", x.pickupCode);
            o.put("note", x.note);
            o.put("manualNote", x.manualNote);
            o.put("rawText", x.rawText);
            o.put("done", x.done);
            o.put("count", x.count);
            o.put("vanished", x.vanished);
            o.put("deadline", x.deadline);
            o.put("slotText", x.slotText == null ? "" : x.slotText);
        } catch (Exception ignored) {}
        return o;
    }

    private static Customer customerFromJson(JSONObject o) {
        Customer x = new Customer();
        x.uid = o.optString("uid", "");
        x.id = o.optString("id", "");
        x.community = o.optString("community", "");
        x.rawCommunity = o.optString("rawCommunity", "");
        x.communityManual = o.optBoolean("communityManual", false);
        x.name = o.optString("name", "");
        x.building = o.optInt("building", 9999);
        x.unit = o.optInt("unit", 9999);
        x.room = o.optInt("room", 9999);
        x.roomLabel = o.optString("roomLabel", "");
        // v1.24：历史快照同样原样读取，避免用户手输码在历史里显示为空。
        x.pickupCode = o.optString("pickupCode", "");
        x.note = o.optString("note", "");
        x.manualNote = o.optString("manualNote", "");
        x.rawText = o.optString("rawText", "");
        x.done = o.optBoolean("done", false);
        x.count = o.optInt("count", 1);
        x.vanished = o.optBoolean("vanished", false);
        x.deadline = o.optLong("deadline", 0);
        x.slotText = o.optString("slotText", "");
        return x;
    }

    /**
     * v1.57：历史只记录“清除已勾选”的已取件，抓取快照不再写入。
     * 保留此重载仅为兼容旧调用点，实际不落盘。
     */
    public static void appendHistory(Context c, List<Customer> snapshot) { }

    /**
     * v1.57：只保留 kind="done"（点“清除已勾选”取走的货）；抓取快照不记历史。
     * 这样连续扫描同一户不会在历史里堆重复记录，清完仍可查到取件码和备注。
     */
    public static void appendHistory(Context c, List<Customer> snapshot, String kind) {
        if (!"done".equals(kind)) return;
        if (snapshot == null || snapshot.isEmpty()) return;
        try {
            // v1.30：历史文件第一次不存在时 readFile 返回 ""，
            // new JSONArray("") 会抛异常并被外层 catch 吞掉，导致历史永远写不进去。
            String histJson = readFile(c, HISTORY_FILE);
            JSONArray arr = TextUtils.isEmpty(histJson) ? new JSONArray() : new JSONArray(histJson);
            long now = System.currentTimeMillis();
            JSONArray kept = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject h = arr.getJSONObject(i);
                long t = h.optLong("id", 0);
                if (isToday(t)) kept.put(h); // v1.58：只留当天
            }
            JSONObject entry = new JSONObject();
            entry.put("id", now);
            entry.put("day", todayKey());
            entry.put("timeLabel", new java.text.SimpleDateFormat(
                    "MM-dd HH:mm", java.util.Locale.CHINA).format(new java.util.Date(now)));
            entry.put("kind", TextUtils.isEmpty(kind) ? "capture" : kind);
            JSONArray cs = new JSONArray();
            for (Customer x : snapshot) cs.put(customerToJson(x));
            entry.put("customers", cs);
            entry.put("count", cs.length());

            JSONArray out = new JSONArray();
            out.put(entry); // 最新放最前
            for (int i = 0; i < kept.length(); i++) out.put(kept.get(i));
            writeFile(c, HISTORY_FILE, out.toString());
        } catch (Exception ignored) {}
    }

    /** v1.58：只读取当天的已取件历史；顺带把跨天/旧记录清掉。 */
    public static List<History> loadHistory(Context c) {
        List<History> out = new ArrayList<History>();
        try {
            String json = readFile(c, HISTORY_FILE);
            if (json.length() == 0) return out;
            JSONArray arr = new JSONArray(json);
            JSONArray kept = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject h = arr.getJSONObject(i);
                long t = h.optLong("id", 0);
                if (!isToday(t)) continue; // v1.58：昨天的记录不再展示，直接清掉
                // v1.57：旧版本留下的抓取快照一律不再展示，并从历史文件里清掉。
                if (!"done".equals(h.optString("kind", "capture"))) continue;
                kept.put(h);
                History item = new History();
                item.id = t;
                item.timeLabel = h.optString("timeLabel", "");
                item.kind = h.optString("kind", "capture");
                item.count = h.optInt("count", 0);
                JSONArray cs = h.optJSONArray("customers");
                if (cs != null) {
                    for (int j = 0; j < cs.length(); j++) {
                        item.customers.add(customerFromJson(cs.getJSONObject(j)));
                    }
                }
                out.add(item);
            }
            if (kept.length() != arr.length()) writeFile(c, HISTORY_FILE, kept.toString());
        } catch (Exception ignored) {}
        return out;
    }

    public static void deleteHistory(Context c, long id) {
        try {
            String histJson = readFile(c, HISTORY_FILE);
            JSONArray arr = TextUtils.isEmpty(histJson) ? new JSONArray() : new JSONArray(histJson);
            JSONArray out = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject h = arr.getJSONObject(i);
                if (h.optLong("id", 0) != id) out.put(h);
            }
            writeFile(c, HISTORY_FILE, out.toString());
        } catch (Exception ignored) {}
    }

    /** 删除历史里某小区的所有客户记录（历史按小区归类展示，长按小区即删这批）。 */
    public static void deleteHistoryByCommunity(Context c, String community) {
        try {
            String histJson = readFile(c, HISTORY_FILE);
            JSONArray arr = TextUtils.isEmpty(histJson) ? new JSONArray() : new JSONArray(histJson);
            JSONArray out = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject h = arr.getJSONObject(i);
                JSONArray cs = h.optJSONArray("customers");
                JSONArray keep = new JSONArray();
                if (cs != null) {
                    for (int j = 0; j < cs.length(); j++) {
                        JSONObject o = cs.getJSONObject(j);
                        String com = o.optString("community", "");
                        if (android.text.TextUtils.isEmpty(com)) com = "未分类小区";
                        if (!com.equals(community)) keep.put(o);
                    }
                }
                if (keep.length() > 0) {
                    h.put("customers", keep);
                    h.put("count", keep.length());
                    out.put(h);
                }
            }
            writeFile(c, HISTORY_FILE, out.toString());
        } catch (Exception ignored) {}
    }

    public static void clearHistory(Context c) {
        writeFile(c, HISTORY_FILE, "[]");
    }

    public static String loadRaw(Context c) { return readFile(c, RAW_FILE); }
    public static void saveRaw(Context c, String s) {
        writeFile(c, RAW_FILE, s);
        // v1.35：屏幕原文同步写进当日完整日志，导出的 txt 同时含日志与原文。
        if (!TextUtils.isEmpty(s)) {
            log(c, "===== 读到的屏幕原文 =====\n" + s);
        }
    }
}
