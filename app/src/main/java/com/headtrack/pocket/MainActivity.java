package com.headtrack.pocket;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import com.headtrack.pocket.core.AppLog;
import com.headtrack.pocket.core.Tracker;
import com.headtrack.pocket.dji.DjiGimbal;
import com.headtrack.pocket.dji.Duml;
import com.headtrack.pocket.pose.BleHeadSource;
import com.headtrack.pocket.pose.HeadPose;
import com.headtrack.pocket.pose.HeadSource;
import com.headtrack.pocket.pose.SensorHeadSource;
import com.headtrack.pocket.ui.GaugeView;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class MainActivity extends Activity {

    private static final int REQ_PERM = 1001;

    private static final int COLOR_BG = Color.parseColor("#0B0E13");
    private static final int COLOR_PANEL = Color.parseColor("#151A22");
    private static final int COLOR_STROKE = Color.parseColor("#232B36");
    private static final int COLOR_TEXT = Color.parseColor("#E6EDF3");
    private static final int COLOR_DIM = Color.parseColor("#8A94A6");
    private static final int COLOR_ACCENT = Color.parseColor("#4CC2FF");
    private static final int COLOR_OK = Color.parseColor("#3FB950");
    private static final int COLOR_WARN = Color.parseColor("#D29922");
    private static final int COLOR_ERR = Color.parseColor("#F85149");

    private TextView tvHeadStatus;
    private TextView tvPocketStatus;
    private TextView tvLog;
    private GaugeView gauge;
    private Button btnStart;
    private Button btnStop;

    private SensorHeadSource sensorSource;
    private BleHeadSource bleSource;
    private HeadSource activeSource;
    private boolean sensorMode = true;

    private DjiGimbal gimbal;
    private Tracker tracker;
    private boolean gimbalReady;

    private boolean pendingPocketScan;
    private boolean pendingBleSource;

    private int logCharCount;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        // tracker 必须先于 buildUi 创建：滑杆初始化时会立刻回调 formatter，
        // 而 formatter 会直接改 tracker 的参数。
        tracker = new Tracker((yaw, pitch) -> {
            if (gimbalReady && gimbal != null) {
                gimbal.setAbsoluteAngle(yaw, pitch);
            }
            if (gauge != null) {
                gauge.setTarget(yaw, pitch);
            }
        });

        buildUi();

        AppLog.setSink(line -> runOnUiThread(() -> appendLog(line)));

        gimbal = new DjiGimbal(this);
        gimbal.setListener(new DjiGimbal.Listener() {
            @Override
            public void onStatus(String status) {
                runOnUiThread(() -> tvPocketStatus.setText(status));
            }

            @Override
            public void onReady(boolean ready) {
                gimbalReady = ready;
                runOnUiThread(() -> {
                    tvPocketStatus.setTextColor(ready ? COLOR_OK : COLOR_WARN);
                    btnStart.setEnabled(ready);
                });
            }

            @Override
            public void onTelemetry(float yaw, float pitch, float roll) {
                runOnUiThread(() -> tvPocketStatus.setText(String.format(Locale.US,
                        "Pocket 已连接  云台 yaw=%+.1f° pitch=%+.1f° roll=%+.1f°", yaw, pitch, roll)));
            }

            @Override
            public void onMessage(Duml.Msg msg) {
                AppLog.d("DUML", msg.describe());
            }
        });

        ensurePermissions();
        startSource(true);
        AppLog.i("App", "启动完成。先点『扫描耳机』看 GATT 结构，再决定头部数据从哪来。");
    }

    // ------------------------------------------------------------- UI 构建

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(12);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundColor(COLOR_BG);

        TextView title = text("头控云台 · Head → Osmo", 18, COLOR_TEXT);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        root.addView(title, lpMatchWrap(0, 0, 0, dp(6)));

        TextView hint = text("耳机姿态 → BLE → DJI 云台，全程本机", 11, COLOR_DIM);
        root.addView(hint, lpMatchWrap(0, 0, 0, dp(10)));

        tvHeadStatus = text("头部数据源：未启动", 12, COLOR_DIM);
        root.addView(tvHeadStatus, lpMatchWrap(0, 0, 0, dp(4)));

        tvPocketStatus = text("Pocket：未连接", 12, COLOR_WARN);
        root.addView(tvPocketStatus, lpMatchWrap(0, 0, 0, dp(10)));

        gauge = new GaugeView(this);
        root.addView(gauge, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(170)));

        root.addView(row(
                ghostButton("连接 Pocket", v -> requestPocketScan()),
                ghostButton("配对", v -> {
                    if (gimbal == null || !gimbalReady) {
                        toast("先连接 Pocket");
                        return;
                    }
                    gimbal.pair();
                })), lpMatchWrapWrap(0, dp(8), 0, 0));

        root.addView(row(
                ghostButton("系统传感器", v -> startSource(true)),
                ghostButton("蓝牙耳机", v -> requestBleSource())), lpMatchWrapWrap(0, dp(6), 0, 0));

        btnStart = accentButton("开始跟踪", v -> startTracking());
        btnStart.setEnabled(false);
        btnStop = ghostButton("停止", v -> stopTracking());
        btnStop.setEnabled(false);
        root.addView(row(btnStart, ghostButton("归零", v -> {
            tracker.recenter();
            toast("已把当前头部姿态设为原点");
        }), btnStop), lpMatchWrapWrap(0, dp(6), 0, 0));

        root.addView(seekBar(150, 50, "增益", value -> {
            float gain = 0.5f + value / 100f;
            tracker.setGain(gain);
            return String.format(Locale.US, "增益 %.2f×", gain);
        }), lpMatchWrapWrap(0, dp(4), 0, 0));

        root.addView(seekBar(50, 8, "死区", value -> {
            float dead = value / 10f;
            tracker.setDeadband(dead);
            return String.format(Locale.US, "死区 %.1f°", dead);
        }), lpMatchWrapWrap(0, dp(4), 0, 10));

        ScrollView logScroll = new ScrollView(this);
        tvLog = new TextView(this);
        tvLog.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        tvLog.setTypeface(android.graphics.Typeface.MONOSPACE);
        tvLog.setTextColor(Color.parseColor("#B8C4D4"));
        tvLog.setPadding(dp(8), dp(8), dp(8), dp(8));
        tvLog.setBackground(rounded(COLOR_PANEL, COLOR_STROKE, 0));
        logScroll.addView(tvLog, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        logScroll.setBackground(rounded(COLOR_PANEL, COLOR_STROKE, 0));
        LinearLayout.LayoutParams logLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        logLp.topMargin = dp(6);
        root.addView(logScroll, logLp);

        root.addView(row(
                ghostButton("保存日志", v -> saveLog()),
                ghostButton("清空日志", v -> {
                    tvLog.setText("");
                    logCharCount = 0;
                })), lpMatchWrapWrap(0, dp(6), 0, 0));

        // targetSdk 35 在 Android 15 上强制边到边，手动补状态栏/导航栏内边距
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(pad, pad + insets.getSystemWindowInsetTop(),
                    pad, pad + insets.getSystemWindowInsetBottom());
            return insets;
        });

        setContentView(root);
    }

    private View row(View... children) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (View child : children) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (row.getChildCount() > 0) {
                lp.leftMargin = dp(6);
            }
            row.addView(child, lp);
        }
        return row;
    }

    private TextView text(String value, int sizeSp, int color) {
        TextView tv = new TextView(this);
        tv.setText(value);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp);
        tv.setTextColor(color);
        return tv;
    }

    private Button ghostButton(String label, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        b.setTextColor(COLOR_TEXT);
        b.setBackground(rounded(COLOR_PANEL, COLOR_STROKE, 10));
        b.setPadding(dp(4), 0, dp(4), 0);
        b.setMinHeight(dp(40));
        b.setOnClickListener(listener);
        return b;
    }

    private Button accentButton(String label, View.OnClickListener listener) {
        Button b = ghostButton(label, listener);
        b.setTextColor(Color.parseColor("#04121C"));
        b.setBackground(rounded(COLOR_ACCENT, 0, 10));
        b.setTypeface(null, android.graphics.Typeface.BOLD);
        return b;
    }

    private interface SeekFormatter {
        String format(int value);
    }

    private View seekBar(int max, int initial, String label, SeekFormatter formatter) {
        SeekBar bar = new SeekBar(this);
        bar.setMax(max);
        bar.setProgress(initial);
        final TextView caption = text(formatter.format(initial), 11, COLOR_DIM);

        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.HORIZONTAL);
        wrap.setGravity(Gravity.CENTER_VERTICAL);

        TextView name = text(label, 12, COLOR_DIM);
        name.setWidth(dp(44));
        wrap.addView(name);

        bar.setLayoutParams(new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        wrap.addView(bar);

        caption.setWidth(dp(82));
        caption.setGravity(Gravity.END);
        wrap.addView(caption);

        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int value, boolean fromUser) {
                caption.setText(formatter.format(value));
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
        return wrap;
    }

    private GradientDrawable rounded(int fill, int stroke, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp == 0 ? 8 : radiusDp));
        if (stroke != 0) {
            d.setStroke(dp(1), stroke);
        }
        return d;
    }

    private static LinearLayout.LayoutParams lpMatchWrap(int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(l, t, r, b);
        return lp;
    }

    private static LinearLayout.LayoutParams lpMatchWrapWrap(int l, int t, int r, int b) {
        return lpMatchWrap(l, t, r, b);
    }

    // ------------------------------------------------------------- 数据源

    private final HeadSource.Listener headListener = new HeadSource.Listener() {
        @Override
        public void onPose(HeadPose pose) {
            tracker.onPose(pose);
            runOnUiThread(() -> gauge.setHead(pose.yaw, pose.pitch));
        }

        @Override
        public void onStatus(String status) {
            runOnUiThread(() -> tvHeadStatus.setText("头部数据源：" + status));
            AppLog.i("Head", status);
        }
    };

    private void startSource(boolean useSensor) {
        stopSource();
        sensorMode = useSensor;
        if (useSensor) {
            sensorSource = new SensorHeadSource(this);
            sensorSource.setListener(headListener);
            activeSource = sensorSource;
            sensorSource.start();
        } else {
            bleSource = new BleHeadSource(this);
            bleSource.setListener(headListener);
            activeSource = bleSource;
            bleSource.start();
        }
    }

    private void stopSource() {
        if (activeSource != null) {
            activeSource.stop();
            activeSource = null;
        }
    }

    private void startTracking() {
        if (!gimbalReady) {
            toast("Pocket 还没连上");
            return;
        }
        tracker.recenter();
        tracker.start();
        btnStart.setEnabled(false);
        btnStop.setEnabled(true);
        toast("已开始：转头带动云台");
    }

    private void stopTracking() {
        tracker.stop();
        btnStop.setEnabled(false);
        btnStart.setEnabled(gimbalReady);
        toast("已停止跟踪");
    }

    // ------------------------------------------------------------- 蓝牙入口
    // 权限是异步的：必须先申请、在回调里再启动扫描，否则首次安装点按钮必崩。

    private boolean hasBluetoothPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return true;
        }
        return checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestPocketScan() {
        if (gimbal == null) {
            return;
        }
        if (hasBluetoothPermission()) {
            gimbal.startScan();
        } else {
            pendingPocketScan = true;
            ensurePermissions();
        }
    }

    private void requestBleSource() {
        if (hasBluetoothPermission()) {
            startSource(false);
        } else {
            pendingBleSource = true;
            ensurePermissions();
        }
    }

    // ------------------------------------------------------------- 权限

    private void ensurePermissions() {
        List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.BLUETOOTH_SCAN);
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.BLUETOOTH_CONNECT);
            }
        } else {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.ACCESS_FINE_LOCATION);
            }
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), REQ_PERM);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERM) {
            return;
        }
        boolean allGranted = grantResults.length > 0;
        for (int result : grantResults) {
            if (result != PackageManager.PERMISSION_GRANTED) {
                allGranted = false;
            }
        }
        if (!allGranted) {
            pendingPocketScan = false;
            pendingBleSource = false;
            toast("没有蓝牙权限，扫描不会工作");
            return;
        }
        if (pendingPocketScan) {
            pendingPocketScan = false;
            if (gimbal != null) {
                gimbal.startScan();
            }
        }
        if (pendingBleSource) {
            pendingBleSource = false;
            startSource(false);
        }
    }

    // ------------------------------------------------------------- 其他

    private void appendLog(String line) {
        if (tvLog == null) {
            return;
        }
        tvLog.append(line);
        tvLog.append("\n");
        logCharCount += line.length() + 1;
        if (logCharCount > 24000) {
            CharSequence cs = tvLog.getText();
            String all = cs.toString();
            int cut = all.indexOf('\n', all.length() / 2);
            if (cut > 0) {
                String kept = all.substring(cut + 1);
                tvLog.setText(kept);
                logCharCount = kept.length();
            }
        }
    }

    private void saveLog() {
        File dir = getExternalFilesDir(null);
        if (dir == null) {
            dir = getFilesDir();
        }
        File out = new File(dir, "headtrack-log.txt");
        try (FileOutputStream fos = new FileOutputStream(out, false)) {
            fos.write(AppLog.snapshot().getBytes(StandardCharsets.UTF_8));
            toast("已保存：" + out.getAbsolutePath());
        } catch (Exception e) {
            toast("保存失败：" + e.getMessage());
        }
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (tracker != null) {
            tracker.stop();
        }
        stopSource();
        if (gimbal != null) {
            gimbal.disconnect();
        }
        AppLog.setSink(null);
    }
}
