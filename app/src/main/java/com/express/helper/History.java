package com.express.helper;

import java.util.ArrayList;
import java.util.List;

/** 一次抓取的历史快照。 */
public class History {
    public long id = 0;              // 毫秒时间戳，作为唯一 id
    public String timeLabel = "";    // 显示用的时间
    public int count = 0;            // 本次识别条数
    /** v1.57：历史只保留 done=点“清除已勾选”的已取件记录；capture 快照不再写入/展示。 */
    public String kind = "done";
    public List<Customer> customers = new ArrayList<Customer>();
}
