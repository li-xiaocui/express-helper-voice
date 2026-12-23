package com.express.helper;

import android.app.AlertDialog;
import android.app.ExpandableListActivity;
import android.content.DialogInterface;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseExpandableListAdapter;
import android.widget.Button;
import android.widget.ExpandableListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** v1.58：查看“清除已勾选”取走的货，只保留当天，可手动删除；抓取不再记历史。 */
public class HistoryActivity extends ExpandableListActivity {

    private List<History> historyList = new ArrayList<History>();
    // v1.29：按小区归类后的视图数据，保持和主列表一样的“小区 → 客户”两层结构
    private List<String> groupNames = new ArrayList<String>();
    private LinkedHashMap<String, List<Customer>> groupCustomers =
            new LinkedHashMap<String, List<Customer>>();
    // v1.57：历史只有“已取件”一种来源，按 uid 记住取走时间，显示在历史明细里
    private Map<String, String> sourceByUid = new LinkedHashMap<String, String>();
    private MyAdapter adapter;

    @Override protected void onCreate(Bundle savedInstanceState) {
        Skin.apply(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_history);
        setTitle("已取件历史");

        adapter = new MyAdapter();
        setListAdapter(adapter);

        Button btnClear = findViewById(R.id.btnClearHistory);
        btnClear.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                new AlertDialog.Builder(HistoryActivity.this)
                        .setTitle("清空全部历史")
                        .setMessage("确定删除今天的全部已取件记录？此操作不可恢复。")
                        .setPositiveButton("确定清空", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int which) {
                                Store.clearHistory(HistoryActivity.this);
                                reload();
                                Toast.makeText(HistoryActivity.this, "已清空历史", Toast.LENGTH_SHORT).show();
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
            }
        });

        getExpandableListView().setOnItemLongClickListener(
                new ExpandableListView.OnItemLongClickListener() {
                    @Override public boolean onItemLongClick(AdapterView<?> parent, View view, int pos, long id) {
                        long packed = getExpandableListView().getExpandableListPosition(pos);
                        int groupPos = ExpandableListView.getPackedPositionGroup(packed);
                        int childPos = ExpandableListView.getPackedPositionChild(packed);
                        if (childPos != -1 || groupPos < 0 || groupPos >= groupNames.size()) return false;
                        final String community = groupNames.get(groupPos);
                        final int n = groupCustomers.get(community).size();
                        new AlertDialog.Builder(HistoryActivity.this)
                                .setTitle("删除该小区历史")
                                .setMessage(community + " · " + n + " 户，确定删除这些历史记录？")
                                .setPositiveButton("删除", new DialogInterface.OnClickListener() {
                                    @Override public void onClick(DialogInterface d, int which) {
                                        Store.deleteHistoryByCommunity(HistoryActivity.this, community);
                                        reload();
                                        Toast.makeText(HistoryActivity.this, "已删除", Toast.LENGTH_SHORT).show();
                                    }
                                })
                                .setNegativeButton("取消", null)
                                .show();
                        return true;
                    }
                });
        reload();
    }

    private void reload() {
        historyList = Store.loadHistory(this);
        // 把所有快照里的客户按小区归类，最新快照排前面；同小区内保留原有顺序
        groupNames.clear();
        groupCustomers.clear();
        sourceByUid.clear();
        for (History h : historyList) {
            String tag = "已取件 " + h.timeLabel;
            for (Customer x : h.customers) {
                if (!android.text.TextUtils.isEmpty(x.uid)) {
                    sourceByUid.put(x.uid, tag);
                }
                String g = android.text.TextUtils.isEmpty(x.community) ? "未分类小区" : x.community;
                if (!groupCustomers.containsKey(g)) {
                    groupCustomers.put(g, new ArrayList<Customer>());
                    groupNames.add(g);
                }
                groupCustomers.get(g).add(x);
            }
        }
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    @Override protected void onResume() {
        super.onResume();
        reload();
    }

    private class MyAdapter extends BaseExpandableListAdapter {
        private final LayoutInflater inflater = LayoutInflater.from(HistoryActivity.this);

        @Override public int getGroupCount() { return groupNames.size(); }
        @Override public int getChildrenCount(int g) { return groupCustomers.get(groupNames.get(g)).size(); }
        @Override public Object getGroup(int g) { return groupNames.get(g); }
        @Override public Object getChild(int g, int c) { return groupCustomers.get(groupNames.get(g)).get(c); }
        @Override public long getGroupId(int g) { return g; }
        @Override public long getChildId(int g, int c) { return c; }
        @Override public boolean hasStableIds() { return false; }
        @Override public boolean isChildSelectable(int g, int c) { return false; }

        @Override public View getGroupView(final int g, boolean expanded, View convertView, ViewGroup parent) {
            View v = convertView;
            if (v == null) v = inflater.inflate(R.layout.list_history_group, parent, false);
            TextView arrow = v.findViewById(R.id.tvArrow);
            TextView time = v.findViewById(R.id.tvHistoryTime);
            TextView count = v.findViewById(R.id.tvHistoryCount);
            String community = groupNames.get(g);
            arrow.setText(expanded ? "▼" : "▶");
            time.setText(community);
            int items = 0;
            for (Customer x : groupCustomers.get(community)) items += Math.max(1, x.count);
            count.setText(groupCustomers.get(community).size() + "户·" + items + "件");
            return v;
        }

        @Override public View getChildView(int g, int c, boolean isLast, View convertView, ViewGroup parent) {
            View v = convertView;
            if (v == null) v = inflater.inflate(R.layout.list_history_child, parent, false);
            Customer x = (Customer) getChild(g, c);
            TextView community = v.findViewById(R.id.tvHCommunity);
            TextView detail = v.findViewById(R.id.tvHDetail);
            TextView note = v.findViewById(R.id.tvHNote);
            // 一级已是小区，这里改显示来源与时间
            String src = sourceByUid.get(x.uid);
            community.setText(android.text.TextUtils.isEmpty(src) ? "历史记录" : src);
            String line = x.roomText() + "　" + (android.text.TextUtils.isEmpty(x.name) ? "—" : x.name)
                    + (x.count > 1 ? " ×" + x.count : "")
                    + (android.text.TextUtils.isEmpty(x.pickupCode) ? "" : "　取件码:" + x.pickupCode);
            detail.setText(line);
            // v1.33：手动备注优先显示，与清单保持一致
            String shown = android.text.TextUtils.isEmpty(x.manualNote) ? x.note : x.manualNote;
            String n = android.text.TextUtils.isEmpty(shown) ? "" : "备注:" + shown;
            note.setText(n);
            note.setVisibility(android.text.TextUtils.isEmpty(n) ? View.GONE : View.VISIBLE);
            return v;
        }
    }
}
