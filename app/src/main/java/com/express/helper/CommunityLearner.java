package com.express.helper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v2.07 小区名智能学习（只依赖标准 Java，方便单测）。
 *
 * 思路：
 *  1. 从收货地址里剥离省/市/区/县/镇、道路名、楼栋房号、门/期/区等修饰，
 *     取出中间的小区名候选（如「陕西省咸阳市泾阳县高庄镇泾河湾路金地翰林艺境小区九号楼」
 *     → 金地翰林艺境 → 剥开发商前缀 → 翰林艺境）。
 *  2. 统计本次扫描各候选出现次数：出现 ≥2 次的 2 字以上都学；只出现 1 次的
 *     要求 ≥4 字或带常见小区后缀，避免把偶发碎片当小区。
 *  3. 合并近似写法：包含关系（南飞鸿云境澜湾 → 云境澜湾）与错别字（翰林艺境/翰林意境）；
 *  4. 与现有「小区关键字」规则合并：已有规则能命中的不重复添加；新写法追加为别名；
 *     没有对应规则的才新增一行。返回新规则列表（无变化时返回原列表对象）。
 */
public final class CommunityLearner {
    private CommunityLearner() {}

    /** 括号里的派送要求 */
    private static final Pattern BRACKETS = Pattern.compile("[（(【\\[].*?[）)】\\]]");

    /** 楼栋/房号/门牌边界：从这里往后都不是小区名 */
    private static final Pattern BUILDING_BOUNDARY = Pattern.compile(
            "\\d{1,5}\\s*[-—－]\\s*\\d{1,5}"
            + "|\\d{1,4}\\s*、\\s*\\d{1,4}"
            + "|(?:\\d{1,4}|[一二三四五六七八九十百]{1,4})\\s*(?:号楼|号院|号|栋|幢|座|单元|楼|层|室)"
            + "|(?:[A-Za-z]\\s*\\d{1,4}\\s*(?:栋|幢|号楼|座))");

    /** 道路/方位类边界：取最后一个之后的文字 */
    private static final Pattern ROAD_TOKEN = Pattern.compile(
            "大道|大街|东路|西路|南路|北路|中路|路|街|道|巷|弄|胡同|段|侧");

    /** 地址开头的行政区划（可连续多级，循环剥离）；含开发区“新城”前缀 */
    private static final Pattern ADMIN_HEAD = Pattern.compile(
            "^[\\u4e00-\\u9fa5A-Za-z]{2,8}?(?:自治区|自治州|省|市|区|县|旗|镇|乡|街道|村|新城)");

    /** 小区名尾部修饰（循环剥离） */
    private static final String[] TAIL_SUFFIXES = {
            "小区", "南门", "北门", "东门", "西门", "正门", "大门", "门口", "入口",
            "南区", "北区", "东区", "西区", "中区", "一期", "二期", "三期", "四期", "五期",
            "六期", "七期", "八期", "九期", "1期", "2期", "3期", "4期", "5期", "6期", "7期", "8期", "9期",
            "南侧", "北侧", "东侧", "西侧", "对面", "旁边", "附近", "楼下", "院内", "里面"
    };

    /** 不是小区的场所/描述词：取最后一个出现位置之后的部分作为候选 */
    private static final String[] BAD_WORDS = {
            "学校", "小学", "中学", "高中", "初中", "大学", "学院", "幼儿园", "教育局", "培训",
            "医院", "卫生院", "诊所", "卫生室", "药房", "药店", "疾控",
            "派出所", "公安局", "交警", "法院", "检察院", "政府", "街道办", "居委会", "村委会", "社区", "党群",
            "银行", "邮政", "电信", "营业厅", "供电", "供水", "燃气", "加油站", "充电站",
            "超市", "商店", "便利店", "小卖部", "菜市场", "农贸市场", "市场", "商场", "酒店", "宾馆", "旅馆",
            "饭店", "餐厅", "小吃", "火锅", "烧烤", "奶茶", "咖啡",
            "公司", "集团", "工厂", "厂区", "车间", "仓库", "库房", "物流", "快递", "驿站", "菜鸟", "丰巢",
            "自提", "代收", "网点", "产业园", "工业园", "科技园", "软件园", "创业园",
            "公园", "景区", "动物园", "植物园", "博物馆", "图书馆", "体育场", "体育馆", "党校", "驾校", "考场",
            "车站", "火车站", "汽车站", "高铁站", "地铁站", "公交站", "机场", "停车场", "收费站", "服务区",
            "工地", "项目部", "售楼部", "物业", "门卫", "保安亭", "岗亭", "快递柜",
            "交叉口", "路口", "十字", "红绿灯", "天桥", "送货上门", "送货", "上门", "自取", "放门口"
    };

    /** 不是独立小区名的通用词（提取结果正好等于这些词时丢弃） */
    private static final Set<String> GENERIC_WORDS = new LinkedHashSet<String>();
    static {
        Collections.addAll(GENERIC_WORDS,
                "小区", "花园", "家园", "新村", "新苑", "佳苑", "广场", "公寓", "大厦", "中心",
                "菜市场", "市场", "商场", "学校", "医院", "超市", "商店", "公司", "工厂", "酒店", "宾馆",
                "服务区", "收费站", "停车场", "产业园", "工业园", "小区门口", "门口",
                "陕西省", "咸阳市", "泾阳县");
    }

    /** 常见开发商/品牌前缀：整体名 ≥5 字且剥掉后仍 ≥3 字才剥 */
    private static final String[] BRAND_PREFIXES = {
            "南飞鸿", "碧桂园", "雅居乐", "华侨城", "葛洲坝", "大悦城", "花样年", "佳兆业", "星河湾",
            "万科", "金地", "绿地", "保利", "融创", "龙湖", "中海", "华润", "恒大", "天地源", "金辉", "招商",
            "世茂", "旭辉", "正荣", "蓝光", "中梁", "新城", "绿城", "滨江", "华远", "金科", "远洋", "首创",
            "电建", "中铁", "中建", "中冶", "五矿", "合生", "珠江", "富力", "合景", "卓越", "美的", "金茂",
            "金融街", "陆家嘴", "华夏幸福", "荣盛", "祥生", "弘阳", "中骏", "禹洲", "建发", "联发", "国贸",
            "首开", "城建", "天房", "振业", "深业", "越秀", "时代", "龙光", "宝能", "泛海", "万达", "吾悦",
            "宝龙", "华发", "金隅", "中粮", "泰禾", "鑫苑", "朗诗", "九龙仓", "新世界", "凯德", "仁恒",
            "融信", "中信", "海亮", "蓝城", "宋都", "德信", "中天", "中交"
    };

    /** 常见小区名后缀（单次出现时用于置信判断） */
    private static final String[] NAME_SUFFIXES = {
            "小区", "花园", "家园", "佳苑", "新苑", "花苑", "华府", "名邸", "学府", "新村", "公馆", "国际",
            "广场", "大厦", "公寓", "中心", "山庄", "半岛", "绿洲", "水岸", "时代", "明珠", "豪庭", "御景",
            "澜庭", "悦府", "云著", "名都", "名城", "世家", "府邸", "美域", "壹号", "天玺", "印象", "小镇",
            "园", "苑", "府", "湾", "城", "院", "庭", "居", "邸", "轩", "阁", "台", "墅", "郡", "都", "汇",
            "坊", "里", "庄", "岸", "筑", "著", "樾", "悦", "峰", "湖", "岛", "源"
    };

    /** 做近似合并时，差异字如果是这些“通用字”就不合并（避免 金地花园 vs 金地华府 被当同音） */
    private static final String COMMON_CHARS =
            "花园苑府湾城院庭居邸轩阁台墅郡都汇坊里庄岸山水湖海天地人家佳新金龙凤锦翠华美丽景明光阳月星云风雨雪春秋东西南北中大高品御豪雅和福安康泰顺盛兴旺荣嘉瑞祥乐喜庆丰源泉溪江河桥路街巷门第号区期";

    /** 从地址里提取小区名候选；不确定时返回 "" */
    public static String extractCommunity(String address) {
        if (address == null) return "";
        String s = BRACKETS.matcher(address).replaceAll(" ");
        s = s.replace('\u3000', ' ').replaceAll("[·•・]", "").trim();
        if (s.length() < 2) return "";
        // 地址后面常跟“，陕西师范大学…”等地标：按逗号/分号分段，取第一段能提出小区名的
        String[] segs = s.split("[，,；;]");
        for (String seg : segs) {
            String c = extractFromSegment(seg.trim());
            if (c.length() > 0) return c;
        }
        return "";
    }

    private static String extractFromSegment(String s) {
        if (s.length() < 2) return "";

        // 1) 截到楼栋/房号/门牌之前
        int cut = s.length();
        Matcher bm = BUILDING_BOUNDARY.matcher(s);
        if (bm.find()) cut = bm.start();
        String head = s.substring(0, cut).trim();

        // 2) 去尾部修饰（先粗去一轮，路名/区划剥离后再去一轮）
        head = stripTail(head);

        // 3) 有路名就取最后一个路名之后的文字
        Matcher rm = ROAD_TOKEN.matcher(head);
        int roadEnd = -1;
        while (rm.find()) roadEnd = rm.end();
        if (roadEnd > 0 && roadEnd < head.length()) head = head.substring(roadEnd).trim();
        head = stripTail(head);

        // 4) 循环剥离开头的省市区县镇乡村
        while (true) {
            head = head.trim();
            Matcher am = ADMIN_HEAD.matcher(head);
            if (!am.find()) break;
            String rest = head.substring(am.end()).trim();
            if (rest.length() < 2) {
                // 整体就是“XX新城”时不当作行政区（如小区名“阳光新城”），其余视为纯行政区地址丢弃
                if (!head.endsWith("新城")) head = "";
                break;
            }
            if (rest.length() == 2) break;                 // 可能是误剥（如 阳光城市花园 → 花园），不剥
            head = rest;
        }
        if (head.length() < 2) return "";

        // 5) 场所/地标词：取最后一个出现位置之后（如 黄冈泾河学校翰林艺境 → 翰林艺境）
        int badEnd = -1;
        for (String bad : BAD_WORDS) {
            int idx = head.lastIndexOf(bad);
            if (idx >= 0) {
                int end = idx + bad.length();
                if (end > badEnd) badEnd = end;
            }
        }
        if (badEnd > 0) {
            if (badEnd >= head.length()) return "";
            head = head.substring(badEnd);
        }

        // 6) 再清理修饰、空格、首尾符号
        head = stripTail(head).replaceAll("\\s+", "");
        head = head.replaceAll("^[^\\u4e00-\\u9fa5A-Za-z]+|[^\\u4e00-\\u9fa5A-Za-z]+$", "");
        if (head.length() < 2) return "";

        // 7) 剥开发商/品牌前缀
        for (String p : BRAND_PREFIXES) {
            if (head.startsWith(p) && head.length() >= 5 && head.length() - p.length() >= 3) {
                head = head.substring(p.length());
                break;
            }
        }
        head = stripTail(head).replaceAll("^[^\\u4e00-\\u9fa5A-Za-z]+|[^\\u4e00-\\u9fa5A-Za-z]+$", "");
        if (head.length() < 2) return "";
        return validName(head) ? head : "";
    }

    private static String stripTail(String s) {
        if (s == null) return "";
        String head = s.trim();
        boolean changed = true;
        while (changed) {
            changed = false;
            for (String suf : TAIL_SUFFIXES) {
                if (head.endsWith(suf) && head.length() > suf.length()) {
                    head = head.substring(0, head.length() - suf.length()).trim();
                    changed = true;
                }
            }
        }
        return head;
    }

    private static boolean validName(String name) {
        if (name == null) return false;
        int len = name.length();
        if (len < 2 || len > 12) return false;
        if (GENERIC_WORDS.contains(name)) return false;
        for (String bad : BAD_WORDS) if (name.contains(bad)) return false;
        // 不能以地址/道路/门牌的后缀结尾
        for (String bad : new String[]{"省", "市", "区", "县", "镇", "乡", "村", "街道", "路", "街", "巷", "弄", "号", "室", "单元", "楼", "栋", "幢", "层"}) {
            if (name.endsWith(bad) && name.length() > bad.length()) return false;
        }
        int han = 0;
        for (int i = 0; i < len; i++) {
            char ch = name.charAt(i);
            if (ch >= '\u4e00' && ch <= '\u9fa5') han++;
            else if (Character.isDigit(ch)) return false;   // 含数字的多半是地址残片
        }
        return han >= 2;
    }

    private static boolean endsWithNameSuffix(String name) {
        for (String suf : NAME_SUFFIXES) {
            if (name.endsWith(suf)) return true;
        }
        return false;
    }

    private static boolean qualifies(String name, int freq) {
        int len = name.length();
        if (freq >= 2) return len >= 2;
        if (len >= 4) return true;
        if (len == 3) return endsWithNameSuffix(name);
        return false;   // 2 字只出现一次：不学
    }

    /** 两个小区名是否很可能是同一小区的不同写法 */
    private static boolean sameish(String a, String b) {
        if (a.equals(b)) return true;
        if (a.length() != b.length() || a.length() < 4) return false;
        int len = a.length();
        int diff = 0;
        for (int i = 0; i < len; i++) {
            char ca = a.charAt(i), cb = b.charAt(i);
            if (ca != cb) {
                diff++;
                if (diff > 2) return false;
                // 差异字是通用字（花/园/府/城/湾…）时不合并，避免 金地花园 vs 金地华府 误合
                if (COMMON_CHARS.indexOf(ca) >= 0 || COMMON_CHARS.indexOf(cb) >= 0) return false;
            }
        }
        if (diff == 0) return true;
        if (diff == 1) return true;
        // diff == 2 且两位不同的字都不是通用字：只接受 4 字及以上且有 2 个及以上同位置字相同
        int same = len - 2;
        return same >= 2;
    }

    /** 一个学习到的小区组（主名 + 其它写法），freq 为组内出现次数合计 */
    private static final class Group {
        String main;
        final List<String> words = new ArrayList<String>();
        int freq;

        Group(String main) { this.main = main; words.add(main); }

        void addWord(String w) { if (!words.contains(w)) words.add(w); }

        void absorb(Group other) {
            for (String w : other.words) addWord(w);
            freq += other.freq;
        }
    }

    /**
     * 根据本次扫描的地址学习小区名，并与现有规则合并。
     * 返回合并后的规则列表；无变化时返回现有列表本身（引用相等）。
     */
    public static List<String> learn(List<String> addresses, List<String> existingRules) {
        List<String> rules = existingRules == null ? new ArrayList<String>() : existingRules;
        if (addresses == null || addresses.isEmpty()) return rules;

        // 1) 提取 + 计数
        Map<String, Integer> freq = new LinkedHashMap<String, Integer>();
        for (String a : addresses) {
            String c = extractCommunity(a);
            if (c.length() == 0) continue;
            Integer n = freq.get(c);
            freq.put(c, n == null ? 1 : n + 1);
        }
        if (freq.isEmpty()) return rules;

        // 2) 置信过滤
        List<String> cands = new ArrayList<String>();
        for (Map.Entry<String, Integer> e : freq.entrySet()) {
            if (qualifies(e.getKey(), e.getValue())) cands.add(e.getKey());
        }
        if (cands.isEmpty()) return rules;

        // 3) 包含合并：候选包含另一个达标候选（≥3 字）时，以更短的那个为主名
        Map<String, String> primary = new LinkedHashMap<String, String>();
        for (String c : cands) {
            String p = c;
            // 优先选择“结尾相同”的短名（阳光城市花园 → 城市花园，而不是阳光城）
            for (String d : cands) {
                if (d.equals(c) || d.length() < 3) continue;
                if (c.endsWith(d) && d.length() < p.length()) p = d;
            }
            // 没有结尾包含关系时，再看普通包含（南飞鸿云境澜湾 → 云境澜湾）
            if (p.equals(c)) {
                for (String d : cands) {
                    if (d.equals(c) || d.length() < 3) continue;
                    if (c.contains(d) && d.length() < p.length()) p = d;
                }
            }
            primary.put(c, p);
        }
        Map<String, Group> groupMap = new LinkedHashMap<String, Group>();
        for (String c : cands) {
            String p = primary.get(c);
            Group g = groupMap.get(p);
            if (g == null) { g = new Group(p); groupMap.put(p, g); }
            g.addWord(c);
            g.freq += freq.get(c);
        }

        // 4) 近似合并：按频次高的优先做主名
        List<Group> list = new ArrayList<Group>(groupMap.values());
        Collections.sort(list, new Comparator<Group>() {
            @Override public int compare(Group a, Group b) {
                if (a.freq != b.freq) return b.freq - a.freq;
                if (a.main.length() != b.main.length()) return a.main.length() - b.main.length();
                return a.main.compareTo(b.main);
            }
        });
        List<Group> merged = new ArrayList<Group>();
        for (Group g : list) {
            Group target = null;
            for (Group m : merged) {
                // 主名之间是近似写法，或组内任一写法与主名近似
                if (sameish(g.main, m.main)) { target = m; break; }
            }
            if (target != null) target.absorb(g);
            else merged.add(g);
        }

        // 5) 与现有规则合并（只看原有的规则，避免新组之间互相吞并成别名）
        List<String> result = new ArrayList<String>(rules);
        int origCount = rules.size();
        boolean changed = false;
        for (Group g : merged) {
            int idx = findRuleIndex(result, origCount, g);
            if (idx >= 0) {
                String line = result.get(idx);
                String[] parts = line.split("[,，、\\s]+");
                List<String> add = new ArrayList<String>();
                for (String w : g.words) {
                    if (!ruleCovers(parts, w)) add.add(w);
                }
                if (!add.isEmpty()) {
                    StringBuilder sb = new StringBuilder(line);
                    for (String w : add) sb.append(',').append(w);
                    result.set(idx, sb.toString());
                    changed = true;
                }
            } else {
                StringBuilder sb = new StringBuilder(g.main);
                for (String w : g.words) {
                    if (!w.equals(g.main)) sb.append(',').append(w);
                }
                result.add(sb.toString());
                changed = true;
            }
        }
        return changed ? result : rules;
    }

    /** 现有规则行里是否有能覆盖写法 w 的词（相等或 w 包含该词，≥2 字） */
    private static boolean ruleCovers(String[] parts, String w) {
        for (String kw : parts) {
            String k = kw.trim();
            if (k.length() == 0) continue;
            if (k.equals(w)) return true;
            if (k.length() >= 2 && w.contains(k)) return true;
        }
        return false;
    }

    /** 为新小区组找到对应的现有规则行：先按主名，再按别名，依次做精确/包含/近似匹配 */
    private static int findRuleIndex(List<String> rules, int limit, Group g) {
        List<String> probes = new ArrayList<String>();
        probes.add(g.main);
        for (String w : g.words) if (!w.equals(g.main)) probes.add(w);
        for (String p : probes) {
            for (int i = 0; i < limit; i++) {
                String[] parts = rules.get(i).split("[,，、\\s]+");
                for (String kw : parts) {
                    String k = kw.trim();
                    if (k.length() == 0) continue;
                    if (k.equals(p)) return i;
                    if (k.length() >= 2 && p.contains(k)) return i;
                    if (p.length() >= 3 && k.contains(p)) return i;
                    if (sameish(k, p)) return i;
                }
            }
        }
        return -1;
    }
}
