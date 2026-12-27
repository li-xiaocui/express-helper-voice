package com.express.helper;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.TextView;

import java.nio.charset.StandardCharsets;

/**
 * v1.99：问题反馈页。
 * 用户填写问题或建议，可选择是否附带最近 5 天调试日志，点「提交反馈」后
 * 由 FeedbackManager 直连 Gitee 开放接口，在开源仓库创建 Issue（免登录）。
 */
public class FeedbackActivity extends Activity {

    private EditText etContent;
    private CheckBox cbLogs;
    private Button btnSubmit;
    private TextView tvStatus;
    private TextView tvLogInfo;
    private String logsCache = "";
    private boolean submitting = false;

    @Override protected void onCreate(Bundle savedInstanceState) {
        Skin.apply(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_feedback);
        setTitle("问题反馈");

        View back = findViewById(R.id.btnFeedbackBack);
        if (back != null) back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });

        etContent = findViewById(R.id.etFeedbackContent);
        cbLogs = findViewById(R.id.cbFeedbackLogs);
        btnSubmit = findViewById(R.id.btnFeedbackSubmit);
        tvStatus = findViewById(R.id.tvFeedbackStatus);
        tvLogInfo = findViewById(R.id.tvFeedbackLogInfo);

        logsCache = FeedbackManager.buildLogs(this);
        cbLogs.setChecked(true);
        updateLogInfo();
        cbLogs.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                updateLogInfo();
            }
        });

        btnSubmit.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { doSubmit(); }
        });
    }

    private void updateLogInfo() {
        if (tvLogInfo == null || cbLogs == null) return;
        if (TextUtils.isEmpty(logsCache)) {
            tvLogInfo.setText("本机暂无调试日志可附带");
            return;
        }
        if (cbLogs.isChecked()) {
            int kb = Math.max(1, logsCache.getBytes(StandardCharsets.UTF_8).length / 1024);
            tvLogInfo.setText("将附带最近 5 天的扫描清单与语音打印调试日志（约 " + kb + " KB）");
        } else {
            tvLogInfo.setText("不附带调试日志，仅提交反馈文字与机型、系统版本");
        }
    }

    private void doSubmit() {
        if (submitting) return;
        String content = etContent.getText() == null ? "" : etContent.getText().toString().trim();
        if (content.length() < 2) {
            if (tvStatus != null) tvStatus.setText("请先填写反馈内容（至少 2 个字）");
            return;
        }
        submitting = true;
        btnSubmit.setEnabled(false);
        btnSubmit.setText("正在提交…");
        if (tvStatus != null) tvStatus.setText("正在提交反馈，请稍候…");

        FeedbackManager.submit(this, content, cbLogs.isChecked(), new FeedbackManager.Callback() {
            @Override public void onResult(boolean ok, final String issueUrl, String message) {
                submitting = false;
                if (isFinishing() || isDestroyed()) return;
                btnSubmit.setEnabled(true);
                btnSubmit.setText("提交反馈");
                if (ok) {
                    if (tvStatus != null) tvStatus.setText("反馈已提交，感谢你的反馈！");
                    etContent.setText("");
                    AlertDialog.Builder b = new AlertDialog.Builder(FeedbackActivity.this)
                            .setTitle("反馈已提交")
                            .setMessage(TextUtils.isEmpty(issueUrl)
                                    ? "感谢你的反馈，我们会尽快查看处理。"
                                    : "感谢你的反馈，内容已发布到开源仓库：\n" + issueUrl)
                            .setPositiveButton("关闭", null);
                    if (!TextUtils.isEmpty(issueUrl)) {
                        b.setNeutralButton("打开链接", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int which) { openUrl(issueUrl); }
                        });
                    }
                    b.show();
                } else {
                    if (tvStatus != null) tvStatus.setText("提交失败：" + message);
                }
            }
        });
    }

    private void openUrl(String url) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception ignored) {}
    }
}
