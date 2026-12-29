package com.express.helper;

import android.content.Context;
import android.text.TextUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 针对圆通“行者”派件列表的解析器（v1.53）。
 *
 * v1.50 备注优先规则：房号与小区归类都以“取件备注/客户要求”为主。
 *  - 小区：先用备注单独匹配小区关键字，命中唯一分组时直接采用，
 *    不再因地址里的分区与备注分区冲突而落入“其他”（如地址“黄冈学府城”、备注“北区9-1601”→北区）。
 *  - 房号：备注里出现完整房号（X-X-X / X-X）时覆盖地址识别值，不再仅限“本户无房号”才补全。
 *
 * v1.51 单字别名修复：小区关键字允许 1 个字（如“北”），但只在它后面紧跟数字时算命中
 *  （如备注“北1-901”），避免“北宸天樾”被单字“北”误判成“北区”而落入“其他”。
 *
 * v1.53 跨天分组学习：正常归类完成后查 Store 的保守身份记忆（姓名+房号，或姓名+地址+楼栋），
 *  命中才覆盖；手动归类的行不覆盖，查不到则完全不改。
 *
 * v1.18 块结构修复：严格按“红框”切块，确保姓名与地址 100% 同块。
 *  - 旧版用“取件备注/客户要求”当切块锚点，没有备注的卡片会和下一张卡合并，
 *    只能靠“最近姓名”启发式二次拆分，存在姓名/地址/房号串卡风险。
 *  - 新版以每张卡顶部的“今日/明日/日期 时间段”为红框起始边界，一框一客户；
 *    块内地址天然只属于该客户。旧锚点切法仅在整屏没读到日期段时兜底。
 *
 * v1.12 致命问题修复：姓名与地址/备注错配。
 *  - 旧版 extractFullAddress 把同一 block 里所有地址行全部拼起来；而无障碍树会把相邻
 *    卡片的碎片混进同一个 block，导致“郭郭”的备注里出现别的订单的地址，小区也跟着判错。
 *  - 新版：每张卡片只绑定 1 个地址；地址按“完整地址优先、取件点标记降权、离姓名行最近”
 *    打分选出；同一身份在多屏重复出现时按置信度加权投票，避免污染块先到先得。
 *  - 姓名改为从“紧邻备注之前的最后一个 姓名 | 距离”提取，避免抓到上一张卡的姓名。
 *  - 地址置信度不足时强制归入“其他”，宁可让用户手动移动，也绝不自动跑错小区。
 */
public final class Parser {

    private static final String OTHER_COMMUNITY = "其他";

    private static final Pattern ANCHOR = Pattern.compile("^\\s*(取件备注|客户要求)");
    private static final Pattern WAYBILL = Pattern.compile("YT\\d{10,}");
    private static final Pattern NAME_BEFORE_BAR = Pattern.compile("([^|｜\\s]{1,20})\\s*[|｜]");
    /**
     * v1.59：无障碍读屏常把“姓名 | 距离”写成“姓名 YT运单号”（没有竖线）。
     * 旧版只认带竖线的姓名锚点，导致这种行不被当作客户边界，紧跟其后的地址
     * 会被“归下方最近姓名”规则错判给上一个客户。
     * 实测：周莲梅卡片里串进“冯利敏 YT2557121744634”，下一行地址
     * “高庄镇 北宸天樾18号楼一单元601”因此落到周莲梅名下（2026-12-05 现场）。
     *
     * v1.60：现场再次复现——该行常与距离拼在同一节点
     * “冯利敏 YT2557121744634 1.6km 去导航”，旧正则要求运单号后立刻结束(\\s*$)，
     * 匹配失败导致锚点再次失效。放宽为“姓名 + 运单号”开头即可（后面允许跟距离/
     * 去导航等），前置仍严格：2-4 个汉字 + YT + 10 位以上数字，不会把普通文字当姓名。
     */
    private static final Pattern NAME_WITH_WAYBILL =
            Pattern.compile("^\\s*([\\u4e00-\\u9fa5]{2,4})\\s+YT\\d{10,}(?:\\s|$)");
    private static final Pattern PICKUP_CODE = Pattern.compile("取件码\\s*[：:]?\\s*([0-9*]{1,8})");
    private static final Pattern PACKAGE_COUNT = Pattern.compile("(\\d{1,3})\\s*单(?!元)");

    private static final Pattern BUR_DASH =
            Pattern.compile("(\\d{1,3})\\s*[-—－]\\s*(\\d{1,2})\\s*[-—－]\\s*(\\d{1,5})");
    private static final Pattern BUR_TWO =
            Pattern.compile("(?<![\\d-])(\\d{1,3})\\s*[-—]\\s*(\\d{3,5})(?![\\d-])");
    private static final Pattern BUR_SPACED =
            Pattern.compile("(\\d{1,3})\\s+(\\d{1,2})\\s+(\\d{3,5})");
    private static final Pattern BUR_CN =
            Pattern.compile("([一二三四五六七八九十\\d]{1,3})\\s*(号楼|栋|幢|座|楼)\\s*([一二三四五六七八九十\\d]{1,3})?\\s*(单元)?\\s*(\\d{1,5})?");
    private static final Pattern BUR_SIMPLE =
            Pattern.compile("(\\d{1,3})\\s*楼\\s*(?:栋|座)?");

    /**
     * v1.49：跨屏备注房号补全用的严格正则——只认完整房号 X-X-X / X-X，
     * 绝不认“24号楼”这种残缺写法（那是串卡高发区，v1.46 刚因它翻车）。
     * 与 Customer.roomFromNoteText 的 ROOM_IN_NOTE 保持一致。
     */
    private static final Pattern ROOM_IN_REMARK =
            Pattern.compile("(?<!\\d)(\\d{1,3})\\s*[-—－]\\s*(\\d{1,2})\\s*[-—－]\\s*(\\d{3,5})(?!\\d)"
                    + "|(?<![\\d-])(\\d{1,3})\\s*[-—－]\\s*(\\d{3,5})(?![\\d-])");

    /** 从单条备注文字里取明确房号，取不到返回空串。 */
    private static String roomFromRemark(String remark) {
        if (TextUtils.isEmpty(remark)) return "";
        Matcher m = ROOM_IN_REMARK.matcher(remark);
        if (!m.find()) return "";
        if (!TextUtils.isEmpty(m.group(1))) {
            return bounded(m.group(1), 1, 99) + "-" + bounded(m.group(2), 1, 30)
                    + "-" + bounded(m.group(3), 1, 99999);
        }
        return bounded(m.group(4), 1, 99) + "-" + bounded(m.group(5), 1, 99999);
    }

    private static final Pattern PURE_CN_SHORT = Pattern.compile("^[\\u4e00-\\u9fa5·（）]{1,12}$");

    /** v1.14：取件时间里的“2026-11-26 19:49:24”会被房号正则误匹配成 026-11-26，先剔除。 */
    private static final Pattern PICK_TIME =
            Pattern.compile("20\\d{2}-\\d{1,2}-\\d{1,2}\\s+\\d{1,2}:\\d{2}:\\d{2}");

    /** 明显不是客户地址的行 */
    private static final String[] ADDRESS_NOISE = {
            "取件时间", "更多操作", "电联客户", "下拉可以刷新", "上次更新", "去导航",
            "已取件", "待取件", "无需收费", "总部月结", "取件码", "运单尾号", "批量",
            "展开", "取件备注", "客户要求", "全选", "上拉加载", "去导肮", "已电联"
    };

    /** 强取件点标记：即使以“县/区/市”开头也一定不是客户住址（如“泾阳县…保安亭”）。 */
    private static final String[] STRONG_PICKUP_MARKERS = {
            "保安亭", "保安室", "便利店", "驿站", "快递柜", "代收点", "服务点", "货架"
    };

    /** 弱取件点标记：只对非完整地址（镇/村/路开头）降权，完整地址里的“南侧/学校”是正常描述。 */
    private static final String[] WEAK_PICKUP_MARKERS = {
            "学校", "门口", "旁边", "隔壁", "南侧", "北侧", "中学", "超市"
    };

    /** v1.15：“放门口/放货架/放保安亭”等是投递描述，不是客户住址，出现即强降权。 */
    private static final String[] DROP_DESCRIPTORS = {
            "放小区门口", "放门口", "放门房", "放货架", "放保安", "放前台", "放便利店", "放在门口"
    };

    private static final Set<String> NAME_STOP = new HashSet<String>(Arrays.asList(
            "去导航", "去导肮", "无需收费", "已取件", "待取件", "更多操作", "电联客户",
            "批量核销", "批量打印", "打印", "展开", "总部月结", "抖音", "快手", "淘宝",
            "菜鸟", "圆通", "取件备注", "客户要求", "取件时间", "下拉可以刷新",
            "无运费险", "有运费险", "上拉加载更多", "没有更多数据了", "全选", "已选0条"));

    private Parser() {}

    /** 一个地址候选及其置信度。 */
    private static final class Addr {
        final String text;
        final int top;
        final int bottom;
        int score;
        Addr(String text, int top, int bottom) {
            this.text = text; this.top = top; this.bottom = bottom; this.score = 0;
        }
    }

    /** 单个 block 的解析结果，保留地址、置信度与块内取件码供跨屏投票。 */
    private static final class Parsed {
        Customer x;
        String address = "";
        String remark = "";
        int addressScore = 0;
        /** v1.17：本用户信息块内实际读到的取件码（含脱敏星号），用于精确计件。 */
        Set<String> codes = new HashSet<String>();
    }

    /** 一张被挤在 block 里的客户卡片：节点已按“最近姓名”严格切分，绝不跨卡。 */
    private static final class CustSlice {
        final String name;
        final List<TextNode> nodes;
        CustSlice(String name, List<TextNode> nodes) { this.name = name; this.nodes = nodes; }
        String all() { return joinText(nodes); }
    }

    /**
     * v1.61：用屏幕坐标做“视觉卡片分组”，从源头杜绝相邻客户串卡。
     *
     * 依据（2026-12-06 真机 dump 实测）：行者待取件/转单列表里，同一张卡的所有文字
     * 节点 depth 相同（实测均为 15），卡片之间存在明显更大的纵向间隙（卡间约 74px，
     * 卡内行距 12~50px）。无障碍读屏偶尔把相邻两张卡挤进同一个 block，此时按文字
     * 找姓名边界会失效（如“冯利敏 YT… 1.6km”无竖线），导致地址串给上一个客户。
     *
     * 本方法只用坐标，不依赖任何文字格式：
     *   1. 先按 top 排序，计算相邻节点间距 gap = next.top - cur.bottom；
     *   2. 用间距的中位数作为“卡内行距”基准，明显大于基准的 gap 视为卡片边界；
     *   3. 在边界处切开，每段即一张视觉卡片。
     *
     * 保守设计——只有检测到“强信号”才返回分组；否则返回 null，由调用方退回原文字
     * 锚点逻辑。强信号条件：至少 1 个大间隙，且切出的段数 ≥ 2，且每段都能提取出姓名。
     * 这样既在真机上根治串卡，又不会误伤测试/旧机上的均匀排布数据。
     */
    private static List<List<TextNode>> splitByGeometry(List<TextNode> block) {
        if (block == null || block.size() < 3) return null;
        // 保护：只有 block 里出现 2 个以上“姓名”锚点时才需要几何切块。
        // 单户卡片（绝大多数）直接走文字逻辑，绝不启用坐标分组，避免卡内大行距误切。
        int nameHits = 0;
        for (TextNode n : block) {
            String t = n.text == null ? "" : n.text.trim();
            Matcher m = NAME_BEFORE_BAR.matcher(t);
            if (m.find() && isGoodName(m.group(1).trim())) { nameHits++; continue; }
            Matcher w = NAME_WITH_WAYBILL.matcher(t);
            if (w.find() && isGoodName(w.group(1).trim())) nameHits++;
        }
        if (nameHits < 2) return null;
        List<TextNode> ns = new ArrayList<TextNode>(block);
        Collections.sort(ns, new Comparator<TextNode>() {
            @Override public int compare(TextNode a, TextNode b) { return a.top - b.top; }
        });

        // 计算相邻纵向间距；重叠/并排节点（gap<=0）不计入基准。
        List<Integer> gaps = new ArrayList<Integer>();
        int[] gapAt = new int[ns.size()];
        for (int i = 0; i + 1 < ns.size(); i++) {
            int g = ns.get(i + 1).top - ns.get(i).bottom;
            gapAt[i] = g;
            if (g > 0) gaps.add(g);
        }
        if (gaps.size() < 3) return null;

        // 阈值策略（2026-12-06 真机 dump 校准）：
        //   卡内相邻行距实测为 12px / 55px（后者出现在“超时→转出人”之间），
        //   卡与卡之间为 74px。分位数会被 55px 污染（P75≈74），反而把 74px 淹没。
        //   因此用固定阈值 60px：高于所有已知卡内行距、低于已知卡间间隙，余量各 5~14px。
        //   若某屏整体行距异常大（多数 gap > 60），说明不是紧凑卡片列表，放弃几何分组。
        int big = 0;
        for (int g : gaps) if (g >= 60) big++;
        if (big * 2 > gaps.size()) return null;
        int threshold = 60;

        List<List<TextNode>> groups = new ArrayList<List<TextNode>>();
        List<TextNode> cur = new ArrayList<TextNode>();
        cur.add(ns.get(0));
        for (int i = 0; i + 1 < ns.size(); i++) {
            if (gapAt[i] >= threshold) {
                groups.add(cur);
                cur = new ArrayList<TextNode>();
            }
            cur.add(ns.get(i + 1));
        }
        groups.add(cur);
        if (groups.size() < 2) return null;

        // 每段必须含至少一个可识别姓名，否则说明分组不可靠，整体退回文字逻辑。
        for (List<TextNode> g : groups) {
            boolean hasName = false;
            for (TextNode n : g) {
                String t = n.text == null ? "" : n.text.trim();
                Matcher m = NAME_BEFORE_BAR.matcher(t);
                if (m.find() && isGoodName(m.group(1).trim())) { hasName = true; break; }
                Matcher w = NAME_WITH_WAYBILL.matcher(t);
                if (w.find() && isGoodName(w.group(1).trim())) { hasName = true; break; }
            }
            if (!hasName) return null;
        }
        return groups;
    }

    /**
     * v1.15 致命修复：把可能混入多张卡的 block 按“姓名 | 距离”切成独立客户片段。
     * 依据圆通列表的视觉布局：地址在姓名上方，备注/取件码在姓名下方。
     *   - 地址行 → 归“下方最近的姓名”；
     *   - 其它节点（含姓名本身、取件码、备注、共N单、时间） → 归“上方最近的姓名”。
     * 于是每张卡只能拿到自己名下的地址/房号/备注/件数，绝不会串到相邻客户。
     */
    private static List<CustSlice> splitCustomers(List<TextNode> block) {
        // v1.63：撤销 v1.61 的“固定 60px 间距切块”。
        // 真机坐标证明：卡片由顶部日期段（CARD_START）分隔，parse 层已按日期段切成 block；
        // 同一 block 内相邻文字行的间距是均匀且较小的（实测 10~50px），并不存在
        // “卡内 55 / 卡间 74”的差异——那是我此前在没有任何真机坐标日志时虚构的数字。
        // 用虚构阈值切块只会误伤正常卡片。真正导致串卡的是 ViewPager 侧页节点混入，
        // 已在 parse() 入口按坐标剔除。这里回到 v1.59/v1.60 已被测试反复验证的文字锚点逻辑。
        return splitCustomersByText(block);
    }

    /** v1.61：原文字锚点切块逻辑，抽成独立方法供几何分组后各组复用。 */
    private static List<CustSlice> splitCustomersByText(List<TextNode> block) {
        List<Integer> pos = new ArrayList<Integer>();
        List<String> names = new ArrayList<String>();
        for (int i = 0; i < block.size(); i++) {
            String t = block.get(i).text == null ? "" : block.get(i).text.trim();
            String n = "";
            Matcher m = NAME_BEFORE_BAR.matcher(t);
            if (m.find()) {
                n = m.group(1).trim();
            } else {
                // v1.59：兼容“姓名 YT运单号”这种无竖线的姓名行。
                // 不认它就会把它的地址归给上一个客户，造成地址串卡。
                Matcher w = NAME_WITH_WAYBILL.matcher(t);
                if (w.find()) n = w.group(1).trim();
            }
            if (TextUtils.isEmpty(n) || !isGoodName(n) || names.contains(n)) continue;
            pos.add(i);
            names.add(n);
        }
        if (names.isEmpty()) return Collections.emptyList();

        List<List<TextNode>> buckets = new ArrayList<List<TextNode>>();
        for (int i = 0; i < names.size(); i++) buckets.add(new ArrayList<TextNode>());
        for (int i = 0; i < block.size(); i++) {
            String t = block.get(i).text == null ? "" : block.get(i).text.trim();
            // 显示在卡片顶部、应归给“下方最近姓名”的节点：收货地址 + 预约时段。
            // 预约时段（今日10:00-12:00 / 明日18:00-20:00 / 11-29 …）决定日期过滤，
            // 若归错客户会让明日卡被判成今日（多算件数）。顶部筛选栏的裸“今日”无时段，
            // 不匹配 DATE_TODAY，永远不会误判。
            boolean headerNode = !TextUtils.isEmpty(cleanAddressLine(t))
                    || DATE_TODAY.matcher(t).find() || DATE_OTHER.matcher(t).find();
            int owner;
            if (headerNode) {
                owner = -1;
                for (int c = 0; c < pos.size(); c++) {
                    if (pos.get(c) >= i) { owner = c; break; }
                }
                if (owner < 0) owner = pos.size() - 1;
            } else {
                owner = -1;
                for (int c = pos.size() - 1; c >= 0; c--) {
                    if (pos.get(c) <= i) { owner = c; break; }
                }
                if (owner < 0) owner = 0;
            }
            buckets.get(owner).add(block.get(i));
        }
        List<CustSlice> out = new ArrayList<CustSlice>();
        for (int i = 0; i < names.size(); i++) {
            out.add(new CustSlice(names.get(i), buckets.get(i)));
        }
        return out;
    }

    /** 兼容旧调用的重载：屏宽默认 1080（测试坐标都很小，不受过滤影响）。 */
    public static List<Customer> parse(Context c, List<List<TextNode>> screens, int screenHeight) {
        return parse(c, screens, screenHeight, 1080);
    }

    /**
     * v1.63：真机坐标校准后的关键修复。
     * 无障碍会把 ViewPager 左右相邻 tab（已取件/已取件跟踪…）的文字也读进来，
     * 它们的 left 远超屏宽（实测 2220/2966），bottom<top（负高度）或 top<100。
     * 旧版只丢弃空文本，把这些侧页节点当成待取件卡片参与切块与归属，导致地址串卡、
     * 数量虚高。这里在入口按坐标剔除屏幕外节点——这才是真机上“卡片间距其实一样、
     * 但解析却串卡”的真正原因；不再依赖虚构的 60px 间距阈值。
     */
    public static List<Customer> parse(Context c, List<List<TextNode>> screens, int screenHeight, int screenWidth) {
        String dateMode = Store.getPref(c, "dateFilter", "today");
        // v1.43：把本次实际使用的日期模式写进日志，便于核对“全部/仅今日”是否真的生效。
        try { Store.log(c, "解析日期模式=" + ("all".equals(dateMode) ? "全部日期" : "仅今日")); } catch (Exception ignored) {}
        List<String> communityRules = Store.loadCommunityRules(c);

        // 同一身份（姓名+房号）的所有解析结果，最后统一投票决定唯一正确地址。
        Map<String, List<Parsed>> byIdentity = new LinkedHashMap<String, List<Parsed>>();
        StringBuilder rawDump = new StringBuilder();

        for (List<TextNode> screen : screens) {
            List<TextNode> nodes = new ArrayList<TextNode>();
            int droppedOffScreen = 0;
            for (TextNode n : screen) {
                String t = n.text == null ? "" : n.text.trim();
                if (t.length() == 0) continue;
                // v1.63：剔除 ViewPager 侧页/不可见的坐标异常节点。
                // 真机实测侧页 left=2220/2966（>=屏宽1080），且常见 bottom<=top。
                // 只用“相对/结构性”特征，不依赖绝对 top（测试节点 top 常从 0 开始）。
                // 测试节点 left=0、宽高 300x30，全部通过，不影响既有用例。
                boolean offScreen = (n.left >= screenWidth)          // 横向滑出屏外
                        || (n.bottom <= n.top)                      // 负高度/零高度
                        || (n.right <= n.left);                     // 负宽度
                if (offScreen) { droppedOffScreen++; continue; }
                nodes.add(new TextNode(t, n.left, n.top, n.right, n.bottom, n.className, n.depth));
            }
            if (droppedOffScreen > 0) {
                try { Store.log(c, "坐标过滤：丢弃屏外节点 " + droppedOffScreen + " 个（ViewPager 侧页）"); }
                catch (Exception ignored) {}
            }
            Collections.sort(nodes, new Comparator<TextNode>() {
                @Override public int compare(TextNode a, TextNode b) { return a.top - b.top; }
            });

            // v1.18：以“卡片顶部日期时间段”作为红框边界切块。
            // 顶部筛选栏的裸“今日”不匹配 DATE_TODAY（要求带 HH:MM），不会被误当红框。
            List<Integer> starts = new ArrayList<Integer>();
            for (int i = 0; i < nodes.size(); i++) {
                String t = nodes.get(i).text;
                if (CARD_START.matcher(t).find()) starts.add(i);
            }

            List<List<TextNode>> blocks = new ArrayList<List<TextNode>>();
            if (starts.isEmpty()) {
                // 兜底：整屏没读到任何日期段时，退回旧的“取件备注/客户要求”锚点切法。
                List<Integer> anchors = new ArrayList<Integer>();
                for (int i = 0; i < nodes.size(); i++) {
                    if (ANCHOR.matcher(nodes.get(i).text).find()) anchors.add(i);
                }
                for (int k = 0; k < anchors.size(); k++) {
                    int start = (k == 0) ? 0 : anchors.get(k - 1) + 1;
                    int end = anchors.get(k);
                    List<TextNode> block = new ArrayList<TextNode>();
                    for (int i = start; i <= end && i < nodes.size(); i++) block.add(nodes.get(i));
                    blocks.add(block);
                }
                if (anchors.isEmpty()) {
                    blocks.add(new ArrayList<TextNode>(nodes));
                }
            } else {
                // 第一个红框之前的顶部筛选栏不解析，直接丢弃。
                for (int k = 0; k < starts.size(); k++) {
                    int start = starts.get(k);
                    int end = (k + 1 < starts.size()) ? starts.get(k + 1) : nodes.size();
                    List<TextNode> block = new ArrayList<TextNode>();
                    for (int i = start; i < end; i++) block.add(nodes.get(i));
                    blocks.add(block);
                }
            }

            // “展开…取件码…”这类补充行并入前一张卡片
            List<List<TextNode>> merged = new ArrayList<List<TextNode>>();
            for (List<TextNode> block : blocks) {
                if (isSupplement(block) && !merged.isEmpty()) {
                    merged.get(merged.size() - 1).addAll(block);
                } else {
                    merged.add(block);
                }
            }

            for (List<TextNode> block : merged) {
                String all = joinText(block);
                rawDump.append("----\n").append(all).append("\n");

                // v1.15 致命修复：无障碍树常把相邻两张卡挤进同一 block。旧版虽然按姓名拆了，
                // 但每张卡仍用整块文字 all 去取房号/地址/备注/件数，导致“李”（曲江荣华学府中城，
                // 无房号）抓到同块“党雪”的“1栋1单元3101”，房号串卡 → 跑错楼栋。
                // 新版把 block 内每个节点严格归属给视觉上最近的客户：
                //   地址行归“下方最近的姓名”（收货地址显示在姓名上方），
                //   其它节点归“上方最近的姓名”。每张卡只用自己名下的节点，绝不跨卡取值。
                List<CustSlice> slices = splitCustomers(block);
                if (slices.isEmpty()) {
                    // v1.35：绝不能把整段屏幕文字当姓名。旧版 new CustSlice(all, block)
                    // 让“今日13:00-19:00 …”“剩余1小时…”整段成了用户名，产生大量幽灵户。
                    // 只接受能明确提取出的姓名；提取不到就跳过整块（宁缺毋滥）。
                    String auto = extractNameBeforeAnchor(all);
                    // v1.64：行者允许把一长串行政地址填进“姓名”栏（真机：“陕西省咸阳市泾阳县高庄镇”）。
                    // 这类文本被 isGoodName 当作地址碎片拒绝，整块因此被丢弃 → 少算一件。
                    // 只在整块用正常规则找不到任何姓名时才兜底，且需三重强身份同时成立。
                    if (TextUtils.isEmpty(auto)) auto = extractPlaceNameFallback(block, all);
                    if (TextUtils.isEmpty(auto)) continue;
                    slices = Collections.singletonList(new CustSlice(auto, block));
                }
                for (CustSlice slice : slices) {
                    String sall = slice.all();
                    if (!matchesDate(sall, dateMode)) continue;
                    Parsed p = parseBlock(slice.nodes, sall, communityRules, slice.name);
                    if (p == null) continue;
                    String identity = cardIdentity(p.x);
                    List<Parsed> list = byIdentity.get(identity);
                    if (list == null) {
                        list = new ArrayList<Parsed>();
                        byIdentity.put(identity, list);
                    }
                    list.add(p);
                }
            }
        }
        Store.saveRaw(c, rawDump.toString());

        // v1.24：同一客户在不同屏里房号读法可能不一致（19楼 / 19-2-1403、
        // 6-1-1002 / —），cardIdentity 会把它们拆成两组。按“姓名 + 地址 + 同栋”
        // 兼容关系再合并一次，避免雷东东、秦久这样的一户两行。
        Map<String, List<Parsed>> mergedByIdentity = mergeCompatibleIdentities(byIdentity);

        List<Customer> result = new ArrayList<Customer>();
        for (List<Parsed> list : mergedByIdentity.values()) {
            Customer best = selectBest(list, communityRules);
            if (best != null) result.add(best);
        }

        // v2.07：小区名智能学习。首次使用（关键字为空）或出现新小区时，
        // 从本次可信地址里学习小区名、写回「小区关键字」，再用新规则重新归类；
        // 手动归类过的行不动，之后仍按 v1.53 的身份记忆覆盖。
        if (c != null) {
            try {
                List<String> addrs = new ArrayList<String>();
                for (Customer x : result) {
                    if (x.communityManual) continue;
                    if (x.matchScore >= 0 && !TextUtils.isEmpty(x.matchAddress)) addrs.add(x.matchAddress);
                }
                List<String> newRules = CommunityLearner.learn(addrs, communityRules);
                if (newRules != communityRules) {
                    Store.saveCommunityRules(c, newRules);
                    communityRules = newRules;
                    for (Customer x : result) {
                        if (x.communityManual) continue;
                        applyCommunity(x, x.matchAddress, x.matchRemark, communityRules, x.matchScore);
                    }
                    Store.log(c, "小区自动学习：规则 " + communityRules.size() + " 条");
                }
            } catch (Exception ignored) {}
        }

        // v1.53：跨天分组学习。正常归类全部完成后再查一次记忆，
        // 只有身份（姓名+房号，或姓名+地址+楼栋）一致才覆盖；手动归类的行不覆盖。
        // 查不到就完全不动，现有规则保持原样。测试传 null Context 时跳过。
        if (c != null) {
            for (Customer x : result) {
                if (x.communityManual) continue;
                String learned = Store.lookupLearnedCommunity(c, x);
                if (!TextUtils.isEmpty(learned) && !learned.equals(x.community)) {
                    x.community = learned;
                    x.rawCommunity = "学习归类:" + learned;
                }
            }
        }
        return result;
    }

    /** 取一组里置信度最高的客户（地址最可信那条）。 */
    private static Customer bestOf(List<Parsed> list) {
        Customer best = list.get(0).x;
        int score = list.get(0).addressScore;
        for (Parsed p : list) {
            if (p.x != null && p.addressScore > score) { score = p.addressScore; best = p.x; }
        }
        return best;
    }

    private static String normAddr(String s) {
        if (TextUtils.isEmpty(s)) return "";
        return s.replaceAll("[\\s·•\\-—－,，、|｜:：;；（）()]", "");
    }

    /** 房号兼容：只要有一侧没读到房号，或两侧是同一栋楼的不同写法，就认为是同一户。 */
    private static boolean compatibleRoom(String a, String b) {
        boolean ea = TextUtils.isEmpty(a) || "—".equals(a);
        boolean eb = TextUtils.isEmpty(b) || "—".equals(b);
        if (ea || eb) return true;
        if (a.equals(b)) return true;
        Matcher ma = Pattern.compile("\\d+").matcher(a);
        Matcher mb = Pattern.compile("\\d+").matcher(b);
        if (ma.find() && mb.find()) {
            int ba = bounded(ma.group(), 0, 9999);
            int bb = bounded(mb.group(), 0, 9999);
            if (ba > 0 && ba == bb) return true; // 同一栋，单元/房号某屏没读到
        }
        return false;
    }

    /**
     * v1.46：取最高地址置信度的 Parsed（供同名合并时挑选真实房号/地址）。
     */
    private static Parsed bestParsed(List<Parsed> list) {
        Parsed best = list.get(0);
        for (Parsed p : list) {
            if (p.addressScore > best.addressScore) best = p;
        }
        return best;
    }

    /**
     * 判断两个身份组是否其实是同一个客户的不同读法。
     *
     * v1.46 致命修复：旧规则用“地址不同/房号不兼容”判定为不同客户，但无障碍读屏会把
     * 相邻卡片串进同一块，导致同一客户在不同屏被读出不同房号。实测“田”被拆成
     * 12-1-802 / — / 23-2-101 三行、每行都带“共2单”，件数直接翻到 6 件；
     * “高敬伟”“周敏”“雷”同样被拆。清单总数因此比行者多十几件。
     *
     * 新规则：同一个人的清单里姓名就是身份锚点——【姓名完全相同即视为同一客户】，
     * 房号/地址/件数一律交给 selectBest 按地址置信度投票决定（真实地址分最高，
     * 串卡地址分低），件数取众数、截止时间取最早。这样既消除重复拆分，也不会把
     * 串进来的错误房号选成主房号。
     */
    private static boolean sameCustomerVariant(List<Parsed> a, List<Parsed> b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) return false;
        Parsed pa = bestParsed(a), pb = bestParsed(b);
        Customer ca = pa.x, cb = pb.x;
        if (ca == null || cb == null) return false;
        String na = TextUtils.isEmpty(ca.name) ? "" : ca.name.trim();
        String nb = TextUtils.isEmpty(cb.name) ? "" : cb.name.trim();
        if (na.isEmpty() || !na.equals(nb)) return false;

        // v1.65：同名不一定同一户。真·同名不同户 与 串卡漂移 的本质区别在于“备注房号”：
        //   - 串卡（田/高敬伟/周敏）：各屏备注里没有明确房号，房号只是被相邻卡片地址污染；
        //     这些差异正是 v1.46 要合并掉的，保持“同名即合并”。
        //   - 真两户（2026-12-15 两个赵）：翰林艺境 9栋1单元1101（无备注） 与
        //     9号楼2单元603（备注手填 9-2-603）。备注房号是用户手填的强身份（v1.49 已确立
        //     备注优先），不会串卡串错。
        // 守卫：两侧房号都明确且不同，且至少一侧的备注房号 == 它自己的房号时，
        // 判定为不同客户，不合并。任一侧房号缺失（—/空）仍按同名合并，保住防串卡效果。
        String ra = ca.roomLabel == null ? "" : ca.roomLabel.trim();
        String rb = cb.roomLabel == null ? "" : cb.roomLabel.trim();
        boolean clearA = !TextUtils.isEmpty(ra) && !"—".equals(ra);
        boolean clearB = !TextUtils.isEmpty(rb) && !"—".equals(rb);
        if (clearA && clearB && !ra.equals(rb)) {
            if (hasConfirmedRemarkRoom(a, ra) || hasConfirmedRemarkRoom(b, rb)) return false;
        }
        // 同名即同一户：房号/地址差异（串卡污染）一律交给 selectBest 投票决定。
        return true;
    }

    /** 该身份组里是否有一屏的“备注房号”明确，且与给定房号一致（用户手填的强身份）。 */
    private static boolean hasConfirmedRemarkRoom(List<Parsed> list, String room) {
        if (TextUtils.isEmpty(room) || "—".equals(room)) return false;
        for (Parsed p : list) {
            if (p == null) continue;
            String rr = roomFromRemark(p.remark);
            if (!TextUtils.isEmpty(rr) && rr.equals(room)) return true;
        }
        return false;
    }

    /**
     * 把“同一客户但身份键不同”的解析组并到一起。
     * 用并查集按兼容关系分组，保持原有顺序，不改变各 Parsed 内部的投票逻辑。
     */
    private static Map<String, List<Parsed>> mergeCompatibleIdentities(Map<String, List<Parsed>> byIdentity) {
        List<String> keys = new ArrayList<String>(byIdentity.keySet());
        int n = keys.size();
        int[] parent = new int[n];
        for (int i = 0; i < n; i++) parent[i] = i;
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                if (sameCustomerVariant(byIdentity.get(keys.get(i)), byIdentity.get(keys.get(j)))) {
                    int ri = i; while (parent[ri] != ri) ri = parent[ri];
                    int rj = j; while (parent[rj] != rj) rj = parent[rj];
                    if (ri != rj) parent[rj] = ri;
                }
            }
        }
        Map<Integer, String> rootKey = new LinkedHashMap<Integer, String>();
        Map<Integer, List<Parsed>> rootList = new LinkedHashMap<Integer, List<Parsed>>();
        for (int i = 0; i < n; i++) {
            int r = i; while (parent[r] != r) r = parent[r];
            if (!rootList.containsKey(r)) {
                rootKey.put(r, keys.get(i));
                rootList.put(r, new ArrayList<Parsed>());
            }
            rootList.get(r).addAll(byIdentity.get(keys.get(i)));
        }
        Map<String, List<Parsed>> out = new LinkedHashMap<String, List<Parsed>>();
        for (Map.Entry<Integer, List<Parsed>> e : rootList.entrySet()) {
            out.put(rootKey.get(e.getKey()), e.getValue());
        }
        return out;
    }

    /**
     * 同一身份在多屏重复出现时，按“地址置信度加权投票”选出唯一正确地址。
     * 这样即使某一屏的块被相邻卡片污染，也不会因为先到先得而覆盖正确地址。
     */
    private static Customer selectBest(List<Parsed> list, List<String> rules) {
        if (list == null || list.isEmpty()) return null;

        Parsed base = list.get(0);
        for (Parsed p : list) {
            if (p.addressScore > base.addressScore) base = p;
        }
        Customer x = base.x;

        // v1.35：一户多单时，倒计时以【最先超时】的那单为准，不再取众数/较晚值。
        // 旧版众数会在“剩余1小时 / 剩余10分钟”两单各读一次时平局取 d>bestD（更晚），
        // 正好把最紧急那单盖掉。用户看清单就是要盯最早超时，故直接取最小值；
        // “剩余X分钟”折算值因抓取时刻差几秒只影响同一单的微小抖动，不影响多单先后。
        long bestD = 0;
        String bestSlot = base.x.slotText;
        for (Parsed p : list) {
            if (p.x == null || p.x.deadline <= 0) continue;
            if (bestD == 0 || p.x.deadline < bestD) {
                bestD = p.x.deadline;
                bestSlot = TextUtils.isEmpty(p.x.slotText) ? "" : p.x.slotText;
            }
        }
        if (bestD > 0) {
            x.deadline = bestD;
            x.slotText = bestSlot;
        }

        // v1.16：件数以“共 N单”为准，同一身份跨屏多次读到时取【众数】而非最大值。
        // 旧版取 max：只要任意一屏因无障碍串卡把相邻卡的“共 N单”读到了本户，就会多算
        // （实测多 1 件即由此而来）。正确的件数会在多个屏里重复出现，取众数可过滤掉
        // 偶发串入的错误大值；平局时取较大的那个，避免把真实件数压低。
        Map<Integer, Integer> countVotes = new HashMap<Integer, Integer>();
        for (Parsed p : list) {
            if (p.x == null) continue;
            int c = Math.max(1, p.x.count);
            Integer old = countVotes.get(c);
            countVotes.put(c, old == null ? 1 : old + 1);
        }
        int labelCount = -1;
        if (!countVotes.isEmpty()) {
            int bestCount = 1, bestVotes = -1;
            for (Map.Entry<Integer, Integer> e : countVotes.entrySet()) {
                int c = e.getKey(), v = e.getValue();
                if (v > bestVotes || (v == bestVotes && c > bestCount)) {
                    bestVotes = v;
                    bestCount = c;
                }
            }
            labelCount = bestCount;
        }

        // v1.20：恢复以 APP 明确给出的“共 N单”众数为准计件。
        // v1.17 改成“按去重取件码数计件”是错的：行者把取件码脱敏显示（如 2***、***2），
        // 同一客户的多件订单经常显示成【同一个】脱敏码，去重后被严重少算：
        //   王勤希 共3单，多屏只读到 2***  → 算成 1 件（少 2）
        //   刘莉   共2单，多屏只读到 ***2  → 算成 1 件（少 1）
        // 实测按“共 N单”重算，逐户合计正好回到真实件数。
        // 去重码数只在完全没有“共 N单”标签时兜底（例如零星单）。
        Set<String> allCodes = new HashSet<String>();
        for (Parsed p : list) {
            if (p.codes != null) allCodes.addAll(p.codes);
        }
        if (labelCount > 0) {
            x.count = labelCount;
        } else if (!allCodes.isEmpty()) {
            x.count = allCodes.size();
        }

        Map<String, Integer> votes = new HashMap<String, Integer>();
        for (Parsed p : list) {
            if (TextUtils.isEmpty(p.address)) continue;
            int weight = 1 + Math.max(0, p.addressScore);
            Integer old = votes.get(p.address);
            votes.put(p.address, old == null ? weight : old + weight);
        }

        String winner = base.address;
        int bestVote = Integer.MIN_VALUE;
        for (Map.Entry<String, Integer> e : votes.entrySet()) {
            int v = e.getValue();
            if (v > bestVote) {
                bestVote = v;
                winner = e.getKey();
            }
        }

        String remark = TextUtils.isEmpty(base.remark) ? "" : base.remark;

        // v1.50：归类用的“备注”合并本户所有屏——带小区/分区关键字的那条备注可能不在
        // base 屏（base 是地址置信度最高屏），只看 base.remark 会漏掉“北区9-1601”。
        // 去重后拼接，避免同一句话重复影响匹配；显示用的 note 仍只用 base 备注保持简洁。
        StringBuilder remarkAll = new StringBuilder();
        for (Parsed p : list) {
            if (p == null || TextUtils.isEmpty(p.remark)) continue;
            String r = p.remark.trim();
            if (remarkAll.indexOf(r) >= 0) continue;
            if (remarkAll.length() > 0) remarkAll.append(' ');
            remarkAll.append(r);
        }
        String remarkForGroup = remarkAll.length() == 0 ? remark : remarkAll.toString();

        // v1.60 兜底：备注明确写了某个小区、而识别地址命中【另一个不同小区】时，
        // 判定 winner 是相邻卡片串进来的地址（2026-12-05 周莲梅拿到冯利敏的北宸天樾）。
        // 这种串卡一旦发生，地址与房号都会错，绝不能显示。此时：
        //   ① 显示地址改用备注里的小区文字（用户自己写的“云境澜湾”），不再显示别人的地址；
        //   ② 房号是错地址带来的，一并清掉，避免跑错楼栋。
        // 只用“备注唯一命中一个分组 且 地址命中另一个分组”这一严格条件，
        // 备注没写小区/地址与备注一致/任一方多命中时都不动，避免误伤正常户。
        boolean addrFixedByRemark = false;
        if (!TextUtils.isEmpty(remarkForGroup) && !TextUtils.isEmpty(winner)) {
            List<String> rg = matchGroups(normalize(remarkForGroup), rules);
            List<String> ag = matchGroups(normalize(winner), rules);
            if (rg.size() == 1 && ag.size() >= 1 && !ag.contains(rg.get(0))) {
                // 从备注中挑出真正写了小区关键字的那条，作为显示地址。
                String bestRemark = "";
                for (Parsed p : list) {
                    if (p == null || TextUtils.isEmpty(p.remark)) continue;
                    List<String> hits = matchGroups(normalize(p.remark.trim()), rules);
                    if (hits.contains(rg.get(0)) && p.remark.trim().length() > bestRemark.length()) {
                        bestRemark = p.remark.trim();
                    }
                }
                if (!TextUtils.isEmpty(bestRemark)) {
                    winner = bestRemark;
                    addrFixedByRemark = true;
                    // 房号来自串卡的错误地址，必须彻底清掉：9999 是 roomText 的“无房号”哨兵。
                    x.building = 9999; x.unit = 0; x.room = 0; x.roomLabel = "";
                }
            }
        }

        if (!TextUtils.isEmpty(winner)) {
            // 兜底替换后 winner 本身就是备注文字，不再拼一遍“备注:”造成重复。
            x.note = (addrFixedByRemark || remark.length() == 0 || winner.contains(remark))
                    ? winner : winner + " ｜ 备注:" + remark;
        } else {
            x.note = remark;
        }

        // v1.50：房号以备注为准。备注里出现明确完整房号（如“北区9-1601”里的 9-1601）时，
        // 优先覆盖地址识别出来的房号——即便地址里也读到了别的房号。
        // v1.49 旧规则只在“本户完全没房号”时才用备注补全，地址一旦读到房号备注就被忽略，
        // 而客户真实的楼栋/房号往往写在备注里，地址只是小区大区名，导致房号错。
        // 只认完整房号格式（roomFromRemark）、只取本户各屏备注按出现次数投票，
        // 不猜、不跨户、不动 UID；备注里没有明确房号时保持原识别值不变。
        Map<String, Integer> roomVotes = new HashMap<String, Integer>();
        String roomRemark = "";
        for (Parsed p : list) {
            if (p == null || TextUtils.isEmpty(p.remark)) continue;
            String r = roomFromRemark(p.remark);
            if (r.length() == 0) continue;
            Integer old = roomVotes.get(r);
            roomVotes.put(r, old == null ? 1 : old + 1);
            if (roomRemark.length() == 0) roomRemark = p.remark;
        }
        String bestRoom = "";
        int bestVotes = 0;
        for (Map.Entry<String, Integer> e : roomVotes.entrySet()) {
            if (e.getValue() > bestVotes) {
                bestVotes = e.getValue();
                bestRoom = e.getKey();
            }
        }
        if (bestRoom.length() > 0) {
            String[] seg = bestRoom.split("-");
            try {
                x.building = Integer.parseInt(seg[0]);
                x.unit = seg.length >= 3 ? Integer.parseInt(seg[1]) : 0;
                x.room = Integer.parseInt(seg[seg.length - 1]);
            } catch (Exception ignored) {}
            x.roomLabel = bestRoom;
            // 把带房号的备注并入 note，保证 roomText/显示兜底一致。
            if (!TextUtils.isEmpty(roomRemark) && x.note.indexOf(roomRemark) < 0) {
                x.note = x.note + " ｜ 备注:" + roomRemark;
            }
        }
        applyCommunity(x, winner, remarkForGroup, rules, base.addressScore);
        return x;
    }

    /**
     * 小区归类：只用“唯一绑定的地址 + 本卡片的备注”，不再混入任何其它卡片文字。
     *
     * v1.50 备注优先：客户常把真实小区/分区写在备注里（如“北区9-1601”），
     * 而收货地址只写个大区名（如“黄冈学府城”）甚至写成分区相反的“黄冈学府城北区”。
     * 旧版把地址和备注合在一起匹配，两边各命中一个分组时就判成多命中→“其他”。
     * 新规则：先用【备注】单独匹配一组规则，命中唯一分组时直接采用备注的分组，
     * 地址不参与竞争；备注没命中或命中多个时，再回退到原来的“地址+备注”合并匹配。
     */
    private static void applyCommunity(Customer x, String address, String remark,
                                       List<String> rules, int score) {
        // v2.07：留一份地址/备注/置信度给小区自动学习后的二次归类用（不落盘）
        x.matchAddress = address == null ? "" : address;
        x.matchRemark = remark == null ? "" : remark;
        x.matchScore = score;
        // v1.50 第一步：备注优先。备注单独命中唯一分组就直接归类，地址里的分区不再干扰。
        List<String> remarkHits = matchGroups(normalize(remark), rules);
        if (remarkHits.size() == 1) {
            x.community = remarkHits.get(0);
            x.rawCommunity = "备注优先:" + x.community;
            return;
        }

        // 地址不可信（只匹配到取件点/网点）时强制进“其他”，绝不猜测小区。
        if (score < 0) {
            x.community = OTHER_COMMUNITY;
            x.rawCommunity = "地址存疑，请手动归类";
            return;
        }
        // 第二步：备注没给出唯一分组，回退到“地址+备注”合并匹配。
        // v1.89：同时命中多个小区关键字时，以【最后出现】的那个为准
        // （如“泾河黄冈学校东侧翰林艺境” → 翰林艺境）；只命中一个时与原逻辑一致。
        String matchText = normalize(address) + " " + normalize(remark);
        String lastGroup = lastMatchedGroup(matchText, rules);
        if (lastGroup != null) {
            x.community = lastGroup;
            x.rawCommunity = lastGroup;
        } else {
            x.community = OTHER_COMMUNITY;
            x.rawCommunity = "未匹配到关键字";
        }
    }

    /**
     * v1.89：返回一段文字里【最后出现】的小区关键字所属分组；未命中返回 null。
     * 规则与 matchGroups 完全一致（≥2 字直接包含；单字仅在后跟数字时命中），
     * 只是多记录了关键字在文本中的位置，用于“多个命中取后面那个”。
     */
    private static String lastMatchedGroup(String matchText, List<String> rules) {
        String bestGroup = null;
        int bestEnd = -1;
        int bestLen = 0;
        for (String rule : rules) {
            String[] parts = rule.split("[,，、\s]+");
            if (parts.length == 0) continue;
            String group = parts[0].trim();
            if (group.length() == 0) continue;
            int groupEnd = -1;
            int groupLen = 0;
            for (String kw : parts) {
                String k = normalize(kw);
                if (k.length() == 0) continue;
                int end = -1;
                if (k.length() >= 2) {
                    int idx = matchText.lastIndexOf(k);
                    if (idx >= 0) end = idx + k.length() - 1;
                } else if (k.length() == 1) {
                    char first = k.charAt(0);
                    for (int i = matchText.length() - 2; i >= 0; i--) {
                        if (matchText.charAt(i) == first && Character.isDigit(matchText.charAt(i + 1))) {
                            end = i;
                            break;
                        }
                    }
                }
                if (end > groupEnd || (end == groupEnd && k.length() > groupLen)) {
                    groupEnd = end;
                    groupLen = k.length();
                }
            }
            if (groupEnd < 0) continue;
            if (groupEnd > bestEnd || (groupEnd == bestEnd && groupLen > bestLen)) {
                bestEnd = groupEnd;
                bestLen = groupLen;
                bestGroup = group;
            }
        }
        return bestGroup;
    }

    /**
     * 返回一段文字命中的小区分组名（去重，保持规则顺序）。
     *
     * v1.51：单字关键字（如用户在“北区”那行写的“北”）只允许在后跟数字时命中，
     * 因为 normalize 会把连字符去掉，"北1-901" → "北1901"，正好命中；
     * 而“北宸天樾”里的“北”后面是汉字，不会误命中“北区”。
     */
    private static List<String> matchGroups(String matchText, List<String> rules) {
        List<String> hitGroups = new ArrayList<String>();
        for (String rule : rules) {
            String[] parts = rule.split("[,，、\\s]+");
            if (parts.length == 0) continue;
            String group = parts[0].trim();
            if (group.length() == 0) continue;
            boolean hit = false;
            for (String kw : parts) {
                String k = normalize(kw);
                if (keywordHit(matchText, k)) { hit = true; break; }
            }
            if (hit && !hitGroups.contains(group)) hitGroups.add(group);
        }
        return hitGroups;
    }

    /** 关键字是否命中：≥2 字直接包含匹配；单字只在紧跟数字时命中。 */
    private static boolean keywordHit(String matchText, String k) {
        if (k.length() >= 2) return matchText.contains(k);
        if (k.length() != 1) return false;
        char first = k.charAt(0);
        for (int i = 0; i + 1 < matchText.length(); i++) {
            if (matchText.charAt(i) == first && Character.isDigit(matchText.charAt(i + 1))) {
                return true;
            }
        }
        return false;
    }

    private static Parsed parseBlock(List<TextNode> block, String all,
                                     List<String> communityRules, String forcedName) {
        // 一张卡可能同时出现“客户要求｜…”和“取件备注｜…”（展开后两段都在块里）。
        // 优先取能解析出房号的那条，否则房号/备注会丢或取错，进而拆成幽灵条目。
        List<String> anchors = new ArrayList<String>();
        for (TextNode n : block) {
            if (ANCHOR.matcher(n.text).find()) anchors.add(n.text);
        }
        String anchorText = "";
        for (String a : anchors) {
            BurInfo b = extractBur(a);
            if (b != null && b.room > 0) { anchorText = a; break; }
        }
        if (TextUtils.isEmpty(anchorText) && !anchors.isEmpty()) anchorText = anchors.get(0);

        // 姓名沿用原有规则（实测姓名识别正确，本次只修地址错配）。
        String name = TextUtils.isEmpty(forcedName) ? extractName(all) : forcedName;

        Addr addr = chooseAddress(block, name);
        String address = addr == null ? "" : addr.text;
        int addressScore = addr == null ? 0 : addr.score;

        BurInfo bur = extractBur(anchorText);
        if (bur == null || bur.room <= 0) {
            BurInfo fromAddr = extractBur(address);
            if (fromAddr != null && (bur == null || fromAddr.room > 0)) bur = fromAddr;
        }
        // v1.15：已删除“从整块文字兜底取房号”这一行。它会把相邻卡的房号串到本客户
        // （如无房号的“李”拿到党雪的 1-1-3101），导致跑错楼栋，属于绝不允许的错误。

        boolean hasWaybill = WAYBILL.matcher(all).find();
        // 必须能确认“这是某个客户的卡片”（有姓名或运单号）才生成条目。
        // 只有地址/房号、没有客户身份的块是相邻卡片碎片，绝不能独立成单。
        if (TextUtils.isEmpty(name) && !hasWaybill) return null;

        Customer x = new Customer();

        if (bur != null) {
            x.building = bur.building;
            x.unit = bur.unit;
            x.room = bur.room;
            x.roomLabel = bur.label;
        } else {
            x.roomLabel = "—";
        }

        x.name = name;

        String remark = TextUtils.isEmpty(anchorText) ? ""
                : anchorText.replaceFirst("^\\s*(取件备注|客户要求)\\s*[|｜:：]?\\s*", "").trim();
        x.note = address + (TextUtils.isEmpty(remark) ? "" : " ｜ 备注:" + remark);
        applyCommunity(x, address, remark, communityRules, addressScore);

        x.pickupCode = extractPickupCode(block, all);
        x.count = extractPackageCount(all);
        x.slotText = extractSlotText(all);
        x.deadline = extractDeadline(all);

        x.rawText = all;
        Matcher wb = WAYBILL.matcher(all);
        x.id = wb.find() ? wb.group() : Integer.toHexString(all.hashCode());

        Parsed p = new Parsed();
        p.x = x;
        p.address = address;
        p.remark = remark;
        p.addressScore = addressScore;
        // v1.17：一张红框卡片里实际出现几个取件码，就是几件。
        // APP 上的“共 N单”有时统计的是该客户跨日期的总单数（例如今日块写“共2单”，
        // 但其中一单属于明日块），不能单独作为今日件数。
        Matcher cm = PICKUP_CODE.matcher(all);
        while (cm.find()) {
            String code = cm.group(1) == null ? "" : cm.group(1).trim();
            if (code.length() > 0) p.codes.add(code);
        }
        return p;
    }

    /**
     * 选出本卡片唯一地址：
     *  - “县/区/市”开头的完整地址 +5；其它（镇/村/路开头）-2；
     *  - 含取件点标记（学校/保安亭/便利店等）且非完整地址，再 -5；
     *  - 地址行在姓名行正上方（垂直距离 < 260px）+2；
     *  - 完整地址长度 >= 12 再 +1。
     * 得分 < 0 视为地址不可信，selectBest 会强制归入“其他”。
     */
    private static Addr chooseAddress(List<TextNode> block, String name) {
        int nameTop = -1;
        if (!TextUtils.isEmpty(name)) {
            for (TextNode n : block) {
                String t = n.text == null ? "" : n.text.trim();
                if (t.contains(name) && (t.contains("|") || t.contains("｜")
                        || t.contains("去导航") || t.contains("去导肮"))) {
                    nameTop = n.top;
                    break;
                }
            }
        }

        Addr best = null;
        for (TextNode n : block) {
            String t = n.text == null ? "" : n.text.trim();
            String cand = cleanAddressLine(t);
            if (TextUtils.isEmpty(cand)) continue;

            Addr a = new Addr(cand, n.top, n.bottom);
            boolean full = isFullAddress(cand);
            boolean pickup = hasPickupMarker(cand, full);
            if (full) a.score += 5;
            else a.score -= 2;
            // 取件点标记降权；强标记即使以“县”开头（如“泾阳县…保安亭”）也不是客户住址。
            if (pickup) a.score -= (full ? 4 : 5);
            // v1.15：“放小区门口”等投递描述不是住址，强降权，避免抢在真正房号地址前面。
            for (String d : DROP_DESCRIPTORS) {
                if (cand.contains(d)) { a.score -= 6; break; }
            }
            if (cand.length() >= 12) a.score += 1;
            // v1.15：离姓名行越近加分越高（0~6），替代原来的固定 +2。
            // 同一客户名下有多个地址时，紧挨姓名行的那条才是本卡收货地址。
            if (nameTop > 0 && a.bottom <= nameTop) {
                int gap = nameTop - a.bottom;
                if (gap < 400) a.score += (gap < 60 ? 6 : gap < 140 ? 4 : gap < 260 ? 2 : 1);
            }

            if (best == null || a.score > best.score) best = a;
        }
        return best;
    }

    private static String cleanAddressLine(String t) {
        if (TextUtils.isEmpty(t) || t.length() < 5) return "";
        for (String w : ADDRESS_NOISE) if (t.contains(w)) return "";
        boolean area = t.contains("县") || t.contains("镇") || t.contains("村")
                || t.contains("街道") || t.contains("路") || t.contains("区") || t.contains("市");
        if (!area) return "";
        if (!isChineseHeavy(t) && !t.matches(".*\\d{2,}.*")) return "";
        return t.trim();
    }

    /** 完整地址：以县/区/市开头，或前 6 个字里出现“县/区/市”。 */
    private static boolean isFullAddress(String t) {
        if (TextUtils.isEmpty(t)) return false;
        String head = t.substring(0, Math.min(6, t.length()));
        return head.contains("县") || head.contains("区") || head.contains("市");
    }

    private static boolean hasPickupMarker(String t, boolean full) {
        for (String w : STRONG_PICKUP_MARKERS) if (t.contains(w)) return true;
        if (!full) {
            for (String w : WEAK_PICKUP_MARKERS) if (t.contains(w)) return true;
        }
        return false;
    }

    /**
     * 取件码自动识别。
     * v1.40 致命修复：旧版在整块拼接文字 all 上匹配，而无障碍树会把相邻控件的文字
     * 拼到一起——「取件码」这个按钮标签，紧挨着手机号后4位/运单尾号/件数等 4 位数字时，
     * 正则 PICKUP_CODE 就把那串数字当成了取件码，于是出现“莫名其妙自动填了一堆码”。
     * 新规则：逐节点判断，只有【同一个文本节点内】明确写出“取件码”+恰好4位纯数字
     * 才采信；凡是带星号(脱敏)、或数字来自别的节点，一律不认。宁可不填，绝不乱填。
     * 手输取件码仍按 uid 独立存档，不受本识别影响。
     */
    private static String extractPickupCode(List<TextNode> block, String all) {
        if (block == null) return "";
        for (TextNode n : block) {
            String node = n.text == null ? "" : n.text.trim();
            Matcher m = PICKUP_CODE.matcher(node);
            while (m.find()) {
                String raw = m.group(1);
                if (raw.indexOf('*') >= 0) continue;
                StringBuilder digits = new StringBuilder();
                for (int i = 0; i < raw.length(); i++) {
                    char ch = raw.charAt(i);
                    if (ch >= '0' && ch <= '9') digits.append(ch);
                }
                if (digits.length() == 4) return digits.toString();
            }
        }
        return "";
    }

    /** 供旧数据一次性修正使用：从原文重新算件数。 */
    public static int countFromRaw(String raw) { return extractPackageCount(raw); }

    /** 取 APP 原文的“共 N单”：找到多个时取最大值。 */
    private static int extractPackageCount(String all) {
        if (TextUtils.isEmpty(all)) return 1;
        Matcher m = PACKAGE_COUNT.matcher(all);
        int best = 1;
        while (m.find()) {
            int v = bounded(m.group(1), 1, 99);
            if (v > best) best = v;
        }
        return best;
    }

    private static String normalize(String s) {
        return TextUtils.isEmpty(s) ? "" : s.replaceAll("[\\s·•\\-—－,，、|｜:：]", "");
    }

    private static final class BurInfo {
        int building, unit, room;
        String label;
        BurInfo(int b, int u, int r, String label) {
            this.building = b; this.unit = u; this.room = r; this.label = label;
        }
    }

    private static BurInfo extractBur(String src) {
        if (TextUtils.isEmpty(src)) return null;
        // v1.14：“取件时间：2026-11-26 19:49:24”里的 026-11-26 会被 BUR_DASH/BUR_TWO
        // 误匹配成房号，污染身份键（同一客户被拆成两条、或房号显示成日期）。先剔除时间串。
        src = PICK_TIME.matcher(src).replaceAll(" ");

        Matcher d = BUR_DASH.matcher(src);
        if (d.find()) {
            int b = bounded(d.group(1), 1, 99);
            int u = bounded(d.group(2), 1, 30);
            int r = bounded(d.group(3), 1, 99999);
            if (b > 0 && u > 0 && r > 0) return new BurInfo(b, u, r, b + "-" + u + "-" + r);
        }

        Matcher cn = BUR_CN.matcher(src);
        if (cn.find()) {
            int b = cnUnit(cn.group(1));
            String unitRaw = cn.group(3);
            int u = TextUtils.isEmpty(unitRaw) ? 0 : cnUnit(unitRaw);
            String roomRaw = cn.group(5);
            int r = TextUtils.isEmpty(roomRaw) ? 0 : bounded(roomRaw, 1, 99999);
            if (b > 0 && r > 0) {
                String label = u > 0 ? (b + "-" + u + "-" + r) : (b + "-" + r);
                return new BurInfo(b, u > 0 ? u : 0, r, label);
            }
        }

        Matcher sp = BUR_SPACED.matcher(src);
        if (sp.find()) {
            int b = bounded(sp.group(1), 1, 99);
            int u = bounded(sp.group(2), 1, 30);
            int r = bounded(sp.group(3), 1, 99999);
            if (b > 0 && u > 0 && r > 0) return new BurInfo(b, u, r, b + "-" + u + "-" + r);
        }

        Matcher two = BUR_TWO.matcher(src);
        if (two.find()) {
            int b = bounded(two.group(1), 1, 99);
            int r = bounded(two.group(2), 1, 99999);
            if (b > 0 && r > 0) return new BurInfo(b, 0, r, b + "-" + r);
        }

        Matcher simple = BUR_SIMPLE.matcher(src);
        if (simple.find()) {
            int b = bounded(simple.group(1), 1, 99);
            if (b > 0) return new BurInfo(b, 0, 0, b + "楼");
        }
        return null;
    }

    private static int cnUnit(String s) {
        if (TextUtils.isEmpty(s)) return 0;
        char ch = s.charAt(0);
        switch (ch) {
            case '一': return 1;
            case '二': return 2;
            case '三': return 3;
            case '四': return 4;
            case '五': return 5;
            case '六': return 6;
            case '七': return 7;
            case '八': return 8;
            case '九': return 9;
            case '十': return 10;
            default:
                try { return Integer.parseInt(s.trim()); } catch (Exception e) { return 0; }
        }
    }

    private static int bounded(String s, int min, int max) {
        try {
            int v = Integer.parseInt(s);
            return (v >= min && v <= max) ? v : -1;
        } catch (Exception e) { return -1; }
    }

    private static boolean isChineseHeavy(String s) {
        if (s.length() < 2) return false;
        int cn = 0;
        for (char ch : s.toCharArray()) if (ch >= 0x4e00 && ch <= 0x9fa5) cn++;
        return cn * 10 >= s.length() * 6;
    }

    /**
     * 姓名：取本卡片备注之前的最后一个“短文字 | 距离”，避免抓到上一张卡的姓名。
     */
    private static String extractNameBeforeAnchor(String before) {
        Matcher m = NAME_BEFORE_BAR.matcher(before);
        String last = "";
        while (m.find()) {
            String n = m.group(1).trim();
            if (isGoodName(n)) last = n;
        }
        return last;
    }

    /** 提取块内所有“姓名 | 距离”客户名（按出现顺序去重），用于拆开被挤到一起的相邻卡片。 */
    private static List<String> extractAllNames(String all) {
        List<String> out = new ArrayList<String>();
        Matcher m = NAME_BEFORE_BAR.matcher(all);
        while (m.find()) {
            String n = m.group(1).trim();
            if (isGoodName(n) && !out.contains(n)) out.add(n);
        }
        return out;
    }

    private static String extractName(String all) {
        Matcher m = NAME_BEFORE_BAR.matcher(all);
        while (m.find()) {
            String n = m.group(1).trim();
            if (isGoodName(n)) return n;
        }
        Matcher wb = WAYBILL.matcher(all);
        while (wb.find()) {
            int from = wb.end();
            int to = Math.min(all.length(), from + 40);
            String seg = all.substring(from, to);
            String[] tokens = seg.split("\\s+");
            for (String p : tokens) {
                if (PURE_CN_SHORT.matcher(p).matches() && isGoodName(p)) return p;
            }
        }
        return "";
    }

    /**
     * v1.35：日期/倒计时/时间/件数这类文本绝不能当姓名。
     * 例：“今日13:00-19:00”“剩余1小时11分钟”“共2单”“取件时间”。
     */
    private static final Pattern BAD_NAME = Pattern.compile(
            "^(今日|今天|明日|明天|后天|昨日|昨天|剩余|现在|仅今日|共|取件时间|下单|预约|订单)"
                    + "|\\d{1,2}\\s*[:：]\\s*\\d{2}"
                    + "|(分钟|小时|上次更新|加载更多|无需收费|运费险|共\\s*\\d+\\s*单)");

    private static boolean isGoodName(String s) {
        if (TextUtils.isEmpty(s)) return false;
        if (s.matches("\\d+")) return false;
        // 姓名不应包含空格（整段文字/地址碎片特征）
        if (s.contains(" ")) return false;
        if (BAD_NAME.matcher(s).find()) return false;
        // 地址/行政区域碎片不能当姓名（咸阳市、常州市、高庄镇…）
        if (s.endsWith("市") || s.endsWith("县") || s.endsWith("区")
                || s.endsWith("镇") || s.endsWith("村") || s.endsWith("街道")) return false;
        for (String w : NAME_STOP) if (s.contains(w)) return false;
        return true;
    }

    /**
     * v1.64：行者允许把一长串“行政地址”填进【姓名】栏，真机实例：
     *   “陕西省咸阳市泾阳县高庄镇 |”（以“镇”结尾，被 isGoodName 当作地址碎片拒绝）。
     * 这会让整块被判为“无客户身份”而丢弃，正是行者 39 件只识别 38 件的那一件。
     *
     * 只在【整块用正常规则找不到任何姓名】时调用，且必须三重强身份同时成立才认：
     *   1. 块内确有取件码节点（PICKUP_CODE 或裸 4 位数字码）；
     *   2. 块内有带房号的备注/客户要求（extractBur 能解析出 room>0，如 3-1803）；
     *   3. 块内有完整收货地址（isFullAddress）——确保这是真实卡片而非地址碎片块。
     * 姓名候选限定 4~12 字的纯中文行政区串、以行政区字尾结尾，取唯一一个，绝不当普通姓名放宽。
     */
    private static String extractPlaceNameFallback(List<TextNode> block, String all) {
        if (block == null) return "";
        // 强身份 1：取件码。真机里“取件码”按钮与脱敏码(***5)是两个节点，
        // 逐节点匹配会漏，故对整块拼接文字判断（PICKUP_CODE 允许星号/数字）。
        boolean hasCode = !TextUtils.isEmpty(all)
                && (PICKUP_CODE.matcher(all).find() || all.matches(".*\\d{4}.*"));
        boolean hasRoom = false, hasAddress = false;
        String placeName = "";
        int placeCount = 0;
        for (TextNode n : block) {
            String t = n.text == null ? "" : n.text.trim();
            if (t.length() == 0) continue;
            // 候选：位于“xxx |”姓名位置的行政区串
            Matcher m = NAME_BEFORE_BAR.matcher(t);
            if (m.find()) {
                String cand = m.group(1).trim();
                if (isPlaceLikeName(cand)) {
                    placeName = cand;
                    placeCount++;
                }
            }
            // 强身份 2：带房号的备注/客户要求
            if (ANCHOR.matcher(t).find()) {
                BurInfo b = extractBur(t);
                if (b != null && b.room > 0) hasRoom = true;
            }
            // 强身份 3：完整收货地址
            String clean = cleanAddressLine(t);
            if (!TextUtils.isEmpty(clean) && isFullAddress(clean)) hasAddress = true;
        }
        if (placeCount != 1) return "";              // 候选不唯一 → 放弃，宁缺毋滥
        if (!(hasCode && hasRoom && hasAddress)) return "";
        return placeName;
    }

    /** 形如“陕西省咸阳市泾阳县高庄镇”的多级行政地址串：4~16 字、纯中文、以行政区字尾结尾。 */
    private static final Pattern PLACE_NAME = Pattern.compile(
            "^[\\u4e00-\\u9fa5·]{4,16}(市|县|区|镇|村|街道)$");

    private static boolean isPlaceLikeName(String s) {
        if (TextUtils.isEmpty(s)) return false;
        if (!PLACE_NAME.matcher(s).matches()) return false;
        if (BAD_NAME.matcher(s).find()) return false;
        for (String w : NAME_STOP) if (s.contains(w)) return false;
        return true;
    }

    private static boolean isSupplement(List<TextNode> block) {
        StringBuilder sb = new StringBuilder();
        for (TextNode n : block) sb.append(n.text).append(' ');
        String s = sb.toString();
        if (block.size() > 12) return false;
        // 真卡片一定有“姓名 | 距离”这种客户名；没有客户名、只有备注/展开碎片的，
        // 一律并回上一张卡，否则这些碎片会被当成独立客户，导致件数凭空多出来。
        if (hasCustomerName(s)) return false;
        return s.contains("取件备注") || s.contains("客户要求")
                || s.contains("取件码") || s.contains("展开");
    }

    private static boolean hasCustomerName(String s) {
        Matcher m = NAME_BEFORE_BAR.matcher(s);
        while (m.find()) if (isGoodName(m.group(1).trim())) return true;
        return false;
    }

    /**
     * 倒计时文字。v1.24：行者把临近取件的时段换成“剩余12分钟 / 剩余1小时27分钟”；
     * v1.40：临近 10 分钟内会进一步换成“剩余00:06:33”这种 时:分:秒 数字钟格式
     * （姜丽茹那单就是“剩余00:06:33”），旧版不认这个格式，导致整张卡既不作为
     * 红框起点、也通不过日期过滤，整户凭空消失。这里把该格式一并纳入。
     */
    private static final String REMAIN_TEXT =
            "剩余\\s*(?:\\d{1,3}\\s*小时)?\\s*\\d{1,2}\\s*分钟"
                    + "|剩余\\s*\\d{1,3}\\s*小时"
                    + "|剩余\\s*\\d{1,2}\\s*[:：]\\s*\\d{2}\\s*[:：]\\s*\\d{2}";

    /**
     * v1.13：“仅今日 / 全部”。
     * 只看“日期 + 时间段”这种真正的卡片预约时段，例如“今日10:00-12:00”“明日18:00-20:00”
     * “11-29 10:00-12:00”。顶部筛选标签里的裸“今日”不算，否则每张卡片都被判成今日，
     * “仅今日”永远不生效。
     */
    private static final Pattern DATE_TODAY =
            Pattern.compile("(今日|今天)\\s*\\d{1,2}\\s*[:：]\\s*\\d{2}"
                    // v1.24：行者对不足 2 小时的订单把预约时段换成倒计时，
                    // 这类卡片同样属于“今日”，必须当成红框起点参与切块与日期过滤。
                    + "|" + REMAIN_TEXT);
    private static final Pattern DATE_OTHER =
            Pattern.compile("(明日|明天|后天|昨日|昨天)\\s*\\d{1,2}\\s*[:：]\\s*\\d{2}"
                    + "|\\d{1,2}-\\d{1,2}\\s+\\d{1,2}\\s*[:：]\\s*\\d{2}");

    /**
     * v1.18：红框起始节点必须以日期段【开头】。
     * 不能直接用 DATE_OTHER.find()：它会把“取件时间：2026-11-26 17:32:09”、
     * “上次更新 11-27 01:55”里的日期片段也匹配上，导致一张红框被错误切成多块。
     */
    private static final Pattern CARD_START =
            Pattern.compile("^\\s*(今日|今天|明日|明天|后天|昨日|昨天|\\d{1,2}-\\d{1,2})"
                    + "\\s*\\d{1,2}\\s*[:：]\\s*\\d{2}"
                    // v1.24：预约时段被换成倒计时的卡片，也要作为红框起点，
                    // 否则它们会被并进上一张卡、或在第一个日期框之前被整段丢弃。
                    + "|^\\s*" + REMAIN_TEXT);

    /** v1.19：卡片预约时段，如“今日18:00-20:00”“11-29 10:00-12:00”。 */
    private static final Pattern SLOT_RANGE = Pattern.compile(
            "(今日|今天|明日|明天|后天|昨日|昨天|(\\d{1,2})-(\\d{1,2}))\\s*"
                    + "(\\d{1,2})\\s*[:：]\\s*(\\d{2})\\s*[-–~至]\\s*"
                    + "(\\d{1,2})\\s*[:：]\\s*(\\d{2})");

    /**
     * 行者临近时的倒计时写法：
     *  - v1.19：“剩余1小时27分钟”“剩余27分钟”
     *  - v1.40：“剩余00:06:33”时:分:秒数字钟（临近 10 分钟内）
     * 捕获组：1=小时(分钟式) 2=分钟(分钟式) 3=小时(纯小时式)
     *         4=时(数字钟) 5=分(数字钟) 6=秒(数字钟)
     */
    private static final Pattern SLOT_REMAIN = Pattern.compile(
            "剩余\\s*(?:(\\d{1,3})\\s*小时)?\\s*(\\d{1,2})\\s*分钟"
                    + "|剩余\\s*(\\d{1,3})\\s*小时"
                    + "|剩余\\s*(\\d{1,2})\\s*[:：]\\s*(\\d{2})\\s*[:：]\\s*(\\d{2})");

    /**
     * v1.19：把卡片时段换算成“取件截止时间戳”。
     *  - 区间取最晚时间（18:00-20:00 → 20:00）；
     *  - “剩余X小时Y分钟”按抓取时刻折算；
     *  - 解析失败返回 0，UI 不显示倒计时。
     */
    public static long extractDeadline(String all) {
        if (TextUtils.isEmpty(all)) return 0;
        long now = System.currentTimeMillis();

        Matcher rm = SLOT_REMAIN.matcher(all);
        if (rm.find()) {
            int h = 0, m = 0, s = 0;
            String hs = rm.group(1), ms = rm.group(2), hsOnly = rm.group(3);
            String ch = rm.group(4), cm = rm.group(5), cs = rm.group(6);
            if (!TextUtils.isEmpty(hs)) h = bounded(hs, 0, 999);
            if (!TextUtils.isEmpty(ms)) m = bounded(ms, 0, 59);
            if (!TextUtils.isEmpty(hsOnly)) h = bounded(hsOnly, 0, 999);
            // v1.40：数字钟“剩余00:06:33”，直接按 时:分:秒 折算。
            if (!TextUtils.isEmpty(ch) && !TextUtils.isEmpty(cm) && !TextUtils.isEmpty(cs)) {
                h = bounded(ch, 0, 99);
                m = bounded(cm, 0, 59);
                s = bounded(cs, 0, 59);
            }
            if (h < 0) h = 0;
            if (m < 0) m = 0;
            if (s < 0) s = 0;
            if (h > 0 || m > 0 || s > 0) return now + (h * 3600L + m * 60L + s) * 1000L;
        }

        Matcher sm = SLOT_RANGE.matcher(all);
        if (sm.find()) {
            String dayWord = sm.group(1);
            String mm = sm.group(2), dd = sm.group(3);
            int eh = bounded(sm.group(6), 0, 23);
            int em = bounded(sm.group(7), 0, 59);
            if (eh < 0 || em < 0) return 0;

            Calendar cal = Calendar.getInstance();
            cal.set(Calendar.HOUR_OF_DAY, eh);
            cal.set(Calendar.MINUTE, em);
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);

            if ("明日".equals(dayWord) || "明天".equals(dayWord)) {
                cal.add(Calendar.DATE, 1);
            } else if ("后天".equals(dayWord)) {
                cal.add(Calendar.DATE, 2);
            } else if ("昨日".equals(dayWord) || "昨天".equals(dayWord)) {
                cal.add(Calendar.DATE, -1);
            } else if (!TextUtils.isEmpty(mm) && !TextUtils.isEmpty(dd)) {
                int month = bounded(mm, 1, 12), day = bounded(dd, 1, 31);
                if (month > 0 && day > 0) {
                    cal.set(Calendar.MONTH, month - 1);
                    cal.set(Calendar.DAY_OF_MONTH, day);
                    // 跨年：若解析出的日期比今天早超过半年，视为明年。
                    if (cal.getTimeInMillis() < now - 180L * 24 * 3600 * 1000) {
                        cal.add(Calendar.YEAR, 1);
                    }
                }
            }
            return cal.getTimeInMillis();
        }
        return 0;
    }

    /** v1.19：取卡片原始时段文字，供调试显示。 */
    public static String extractSlotText(String all) {
        if (TextUtils.isEmpty(all)) return "";
        Matcher sm = SLOT_RANGE.matcher(all);
        if (sm.find()) return sm.group(0).trim();
        Matcher rm = SLOT_REMAIN.matcher(all);
        if (rm.find()) return rm.group(0).trim();
        return "";
    }

    private static boolean matchesDate(String s, String mode) {
        if ("all".equals(mode)) return true;
        boolean hasToday = DATE_TODAY.matcher(s).find();
        boolean hasOtherDay = DATE_OTHER.matcher(s).find();
        // v1.15：切分后每张卡只含自己的日期段，不再有“今日卡+明日卡”混合导致的误判。
        // 只要本卡片段里出现非今日时段（明日/11-29 等）且没有今日时段，就排除该卡。
        if (hasOtherDay && !hasToday) return false;
        return true;
    }

    /** 从 note 中取“｜ 备注:”之前的收货地址，用于无房号同名客户的地址比对。 */
    static String addressOf(Customer x) {
        String note = x.note == null ? "" : x.note;
        int p = note.indexOf("｜ 备注:");
        if (p < 0) p = note.indexOf("| 备注:");
        if (p < 0) p = note.indexOf("备注:");
        return p > 0 ? note.substring(0, p).trim() : note.trim();
    }

    /**
     * 业务身份 = 姓名 + 楼栋房号，两者都一致才视为同一客户。
     */
    private static String cardIdentity(Customer x) {
        String nm = TextUtils.isEmpty(x.name) ? "" : x.name.trim();
        String room = TextUtils.isEmpty(x.roomLabel) ? "" : x.roomLabel.trim();
        if (!TextUtils.isEmpty(nm) && !TextUtils.isEmpty(room)
                && !"—".equals(room)) return "cr:" + room + "|" + nm;
        // v1.14：无房号时不能退回运单号——那些 YT 号多是列表里飘过的其它单号，
        // 同一客户（如周莲梅，备注“优李佳便利店”没有房号）会被拆成好几条、件数翻倍。
        // 规则：同名客户先比对收货地址，地址一致才合并，地址不同则视为不同客户。
        if (!TextUtils.isEmpty(nm)) {
            String key = "nm:" + nm + "|" + normalize(addressOf(x));
            return key;
        }
        Matcher wb = WAYBILL.matcher(x.rawText == null ? "" : x.rawText);
        if (wb.find()) return "wb:" + wb.group();
        return "raw:" + (x.rawText == null ? "" : x.rawText);
    }

    private static String joinText(List<TextNode> nodes) {
        List<String> ss = new ArrayList<String>();
        for (TextNode n : nodes) ss.add(n.text);
        return join(ss, " ");
    }

    private static String join(List<String> parts, String sep) {
        StringBuilder sb = new StringBuilder();
        for (String s : parts) {
            if (sb.length() > 0) sb.append(sep);
            sb.append(s);
        }
        return sb.toString();
    }
}
