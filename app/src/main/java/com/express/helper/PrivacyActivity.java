package com.express.helper;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * v1.81：应用内完整《隐私政策》与权限/第三方 SDK 清单页面。
 * 正文来自 res/raw/privacy_policy.txt，底部公示开发者、联系方式与 APP 备案号
 * （三项在 res/values/compliance.xml 中统一配置，上架前填真实信息）。
 */
public class PrivacyActivity extends Activity {

    @Override protected void onCreate(Bundle savedInstanceState) {
        Skin.apply(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_privacy);
        setTitle("隐私政策与合规说明");

        View back = findViewById(R.id.btnPrivacyBack);
        if (back != null) back.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { finish(); }
        });

        TextView body = findViewById(R.id.tvPrivacyBody);
        if (body != null) body.setText(loadPolicy());

        // v1.93：隐私政策页面底部衔接图文功能导览
        View guide = findViewById(R.id.btnPrivacyGuide);
        if (guide != null) guide.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startActivity(new android.content.Intent(PrivacyActivity.this, GuideActivity.class));
            }
        });
    }

    private String loadPolicy() {
        String text = "";
        InputStream in = null;
        try {
            in = getResources().openRawResource(R.raw.privacy_policy);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            text = new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            text = "隐私政策读取失败，请通过设置页联系方式联系我们。";
        } finally {
            if (in != null) try { in.close(); } catch (Exception ignored) {}
        }
        String footer = "\n\n————————————\n信息公示\n"
                + "开发者：" + getString(R.string.developer_name) + "\n"
                + "联系邮箱：" + getString(R.string.contact_email) + "\n"
                + "APP 备案号：" + getString(R.string.filing_no) + "\n"
                + "政策更新日期：" + getString(R.string.privacy_update_date) + "\n";
        return text + footer;
    }
}
