package com.phoneconnect.smsbridge;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Minimal status/control screen. Never displays SMS content. */
public class MainActivity extends Activity {

    private static final int REQ_READ_SMS = 1001;

    private TextView permissionView;
    private TextView serviceView;
    private TextView portView;
    private TextView refreshView;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            updateStatus();
            handler.postDelayed(this, 1500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUi();
        startSmsService();
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.post(ticker);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(ticker);
        super.onPause();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        updateStatus();
    }

    private void buildUi() {
        int pad = dp(16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        permissionView = addText(root);
        serviceView = addText(root);
        portView = addText(root);
        refreshView = addText(root);

        addButton(root, "授权 READ_SMS", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestReadSms();
            }
        });
        addButton(root, "启动服务", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startSmsService();
                updateStatus();
            }
        });
        addButton(root, "停止服务", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                stopService(new Intent(MainActivity.this, SmsService.class));
                updateStatus();
            }
        });

        setContentView(root);
    }

    private TextView addText(LinearLayout parent) {
        TextView tv = new TextView(this);
        tv.setTextSize(16f);
        tv.setPadding(0, dp(4), 0, dp(4));
        parent.addView(tv);
        return tv;
    }

    private void addButton(LinearLayout parent, String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setOnClickListener(l);
        parent.addView(b);
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private boolean hasReadSms() {
        return checkSelfPermission(Manifest.permission.READ_SMS)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestReadSms() {
        if (hasReadSms()) {
            Toast.makeText(this, "READ_SMS 已授权", Toast.LENGTH_SHORT).show();
            return;
        }
        requestPermissions(new String[]{Manifest.permission.READ_SMS}, REQ_READ_SMS);
    }

    private void startSmsService() {
        try {
            startForegroundService(new Intent(this, SmsService.class));
        } catch (IllegalStateException e) {
            Toast.makeText(this, "无法启动服务（后台限制）", Toast.LENGTH_LONG).show();
        }
    }

    private void updateStatus() {
        permissionView.setText("READ_SMS: " + (hasReadSms() ? "已授权" : "未授权"));

        String svc = SmsService.isRunning() ? "运行中" : "未运行";
        String err = SmsService.getLastError();
        if (!SmsService.isRunning() && err != null) {
            svc += " (" + err + ")";
        }
        serviceView.setText("服务: " + svc);

        portView.setText("HTTP 端口: " + SmsService.HTTP_PORT + " (127.0.0.1)");

        long last = SmsService.getLastRefreshMs();
        String lastText = last == 0L ? "—"
                : new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(last));
        refreshView.setText("最后刷新: " + lastText);
    }
}
