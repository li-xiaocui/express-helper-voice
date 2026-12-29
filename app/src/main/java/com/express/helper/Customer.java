package com.express.helper;

public class Customer {
    /**
     * v1.28：稳定唯一身份 ID。运单号 id 会在多张卡片重复（同一包裹多次出现），
     * 姓名/房号也会漂移或重名，都不能当身份。取件码/勾选/手动小区一律按 uid 绑定，
     * 保证输入到哪一户就只写哪一户，绝不串户。
     */
    public String uid = "";
    public String id = "";
    public String community = "";
    public String rawCommunity = "";
    public boolean communityManual = false; // 用户手动归类后不再被自动覆盖
    /**
     * v2.07：本次解析用于归类的地址/备注/地址置信度（不落盘，仅供小区自动学习后重新归类）。
     */
    public transient String matchAddress = "";
    public transient String matchRemark = "";
    public transient int matchScore = 0;
    public String name = "";
    public int building = 9999;
    public int unit = 9999;
    public int room = 9999;
    public String roomLabel = "";
    public String pickupCode = "";
    /** 识别到的原文备注（来自行者卡片）。手动备注见 manualNote。 */
    public String note = "";
    /**
     * v1.33：用户在备注弹窗里手动输入的备注。
     * 与 note 分离、按 uid 独立存档（同取件码），逐字 commit 落盘，
     * 列表里有内容时优先显示它。重扫永不覆盖。
     */
    public String manualNote = "";
    public String rawText = "";
    public boolean done = false;
    /**
     * v1.23：上一轮扫描里有、本轮在行者里消失。
     * 这类订单通常是提前揽收但货还没取，绝不能自动删除；UI 用淡黄底色提示需人工核实。
     */
    public boolean vanished = false;
    public int count = 1; // 同一房号的件数，>1 时在姓名后显示数量

    /** v1.19：取件截止时间（毫秒时间戳）。0 表示无法解析，不显示倒计时。 */
    public long deadline = 0;
    /** v1.19：原始时段文字，如“今日18:00-20:00”或“剩余1小时27分钟”。 */
    public String slotText = "";

    /**
     * v1.47：房号回填显示。
     * 识别不出房号（roomLabel=—）时，只从【本客户自己的】备注里捞明确房号补显示。
     * 安全边界：
     *  - 只认完整房号格式 X-X-X / X-X（如 9-2-604、20-3-502），绝不接受“24号楼”这种
     *    只有楼栋的残缺写法（那是串卡高发区，v1.46 刚因它翻车）；
     *  - 只取“｜备注:”之后的部分，不碰地址原文（地址里数字多、易串卡）；
     *  - 手动备注优先，且只在本户字段里找，绝不跨户、绝不猜测。
     * 纯显示兜底：不写回 roomLabel、不改 building/unit/room、不落盘，UID 绑定与数据零改动。
     */
    private static final java.util.regex.Pattern ROOM_IN_NOTE =
            java.util.regex.Pattern.compile("(?<!\\d)(\\d{1,3})\\s*[-—－]\\s*(\\d{1,2})\\s*[-—－]\\s*(\\d{3,5})(?!\\d)|(?<![\\d-])(\\d{1,3})\\s*[-—－]\\s*(\\d{3,5})(?![\\d-])");

    private static String roomFromNoteText(String noteText) {
        if (noteText == null || noteText.length() == 0) return "";
        // 只要“备注:”之后的片段，绝不从地址里取
        String remark = noteText;
        int p = noteText.lastIndexOf("备注:");
        if (p < 0) p = noteText.lastIndexOf("备注：");
        if (p >= 0) remark = noteText.substring(p + 3);
        else return ""; // 没有明确的备注段就不猜
        java.util.regex.Matcher m = ROOM_IN_NOTE.matcher(remark);
        if (!m.find()) return "";
        if (m.group(1) != null) return m.group(1) + "-" + m.group(2) + "-" + m.group(3);
        return m.group(4) + "-" + m.group(5);
    }

    public String roomText() {
        if (roomLabel != null && roomLabel.length() > 0 && !"—".equals(roomLabel)) return roomLabel;
        // 手动备注优先，其次识别备注；都取不到明确房号才显示 —
        String r = roomFromNoteText(manualNote);
        if (r.length() == 0) r = roomFromNoteText(note);
        if (r.length() > 0) return r;
        if (building == 9999) return "—";
        return building + "-" + unit + "-" + room;
    }
}
