package com.motonav.tldemo;

import android.content.Intent;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

/** 入口：输入腾讯地图 Key（可选），然后启动骑行模拟导航看读秒回调。 */
public class MainActivity extends AppCompatActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        EditText keyEdit = findViewById(R.id.key_edit);
        TextView curKey = findViewById(R.id.cur_key);
        Button saveBtn = findViewById(R.id.save_btn);
        Button startBtn = findViewById(R.id.start_btn);

        String saved = NavApplication.getMapKey(this);
        keyEdit.setText(saved);
        curKey.setText(saved == null || saved.isEmpty()
                ? "当前：未设置（使用 Manifest 占位 key，多半无读秒）"
                : "当前：" + saved.substring(0, Math.min(4, saved.length())) + "****");

        saveBtn.setOnClickListener(v -> {
            String k = keyEdit.getText().toString().trim();
            NavApplication.saveMapKey(this, k);
            Toast.makeText(this, "Key 已保存，请重启 App 使其全局生效", Toast.LENGTH_LONG).show();
            curKey.setText(k.isEmpty() ? "当前：未设置" : "当前：" + k.substring(0, Math.min(4, k.length())) + "****");
        });

        startBtn.setOnClickListener(v -> {
            String k = keyEdit.getText().toString().trim();
            String cur = NavApplication.getMapKey(this);
            if ((cur == null || cur.isEmpty()) && !k.isEmpty()) {
                NavApplication.saveMapKey(this, k);
            }
            startActivity(new Intent(this, TlSimNavActivity.class));
        });
    }
}
