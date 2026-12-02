package com.headtrack.pocket.pose;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import com.headtrack.pocket.core.AppLog;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * "探针"数据源：连上耳机（或任意 BLE 头戴设备），
 * 把所有 service / characteristic 打出来，并订阅所有可通知特征，
 * 然后把收到的原始字节按几种常见编码去猜姿态。
 *
 * 这个类的首要目的不是"能用"，而是"看清耳机到底发了什么"，再决定怎么解。
 */
public final class BleHeadSource implements HeadSource {

    private static final String TAG = "BleHead";
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final String[] NAME_HINTS = {
            "redmi", "clip", "buds", "xiaomi", "earbud", "ear "
    };
    private static final int SCAN_TIMEOUT_MS = 15000;

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());

    private Listener listener;
    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private BluetoothGatt gatt;

    private boolean scanning;
    private boolean connecting;
    private boolean userStopped;

    private final Map<String, String> discovered = new HashMap<>();
    private final List<BluetoothGattCharacteristic> subscribed = new ArrayList<>();
    private final Map<Integer, Integer> lengthHits = new HashMap<>();
    private final ByteArrayOutputStream rx = new ByteArrayOutputStream();

    private int cccdIndex;
    private int cccdToken;
    private String strongestAddress;
    private int strongestRssi = Integer.MIN_VALUE;

    /** 疑似"一订阅就踢人"的特征，重连后跳过 */
    private final Set<String> blacklist = new HashSet<>();
    private String lastCccdUuid;
    private int reconnectAttempts;

    public BleHeadSource(Context context) {
        this.context = context.getApplicationContext();
    }

    @Override
    public void setListener(Listener listener) {
        this.listener = listener;
    }

    @Override
    public boolean start() {
        userStopped = false;
        if (!hasBluetoothPermission()) {
            status("还没拿到蓝牙权限，请先在弹窗里点允许");
            return false;
        }
        BluetoothManager bm = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        if (bm == null) {
            status("没有蓝牙服务");
            return false;
        }
        try {
            adapter = bm.getAdapter();
            if (adapter == null) {
                status("没有蓝牙适配器");
                return false;
            }
            if (!adapter.isEnabled()) {
                status("蓝牙未开启，请先打开蓝牙");
                return false;
            }
            scanner = adapter.getBluetoothLeScanner();
        } catch (SecurityException e) {
            status("蓝牙权限被拒绝");
            return false;
        }
        if (scanner == null) {
            status("BLE 扫描不可用");
            return false;
        }

        discovered.clear();
        lengthHits.clear();
        subscribed.clear();
        blacklist.clear();
        reconnectAttempts = 0;
        lastCccdUuid = null;
        cccdIndex = 0;
        strongestAddress = null;
        strongestRssi = Integer.MIN_VALUE;

        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();
        try {
            scanning = true;
            scanner.startScan(null, settings, scanCallback);
        } catch (SecurityException e) {
            status("缺少蓝牙扫描权限");
            return false;
        }

        main.removeCallbacks(scanTimeout);
        main.postDelayed(scanTimeout, SCAN_TIMEOUT_MS);
        status("正在扫描 BLE 设备（15 秒）…");
        AppLog.i(TAG, "开始扫描：会尝试自动连接名字里含 Redmi/Buds/Clip/Xiaomi 的设备");
        return true;
    }

    @Override
    public void stop() {
        userStopped = true;
        stopScan();
        main.removeCallbacks(scanTimeout);
        if (gatt != null) {
            try {
                gatt.disconnect();
                gatt.close();
            } catch (SecurityException ignored) {
                // 无权限时忽略
            }
            gatt = null;
        }
        connecting = false;
        status("已停止蓝牙数据源");
    }

    // ---------------------------------------------------------------- 扫描

    private final Runnable scanTimeout = new Runnable() {
        @Override
        public void run() {
            if (!scanning) {
                return;
            }
            stopScan();
            if (gatt == null && !connecting) {
                AppLog.i(TAG, "扫描结束，共发现 " + discovered.size() + " 个设备：");
                for (Map.Entry<String, String> e : discovered.entrySet()) {
                    AppLog.i(TAG, "  " + e.getKey() + "  " + e.getValue());
                }
                if (strongestAddress != null) {
                    status("未命中名字关键字，尝试连接信号最强的设备");
                    connectByAddress(strongestAddress);
                } else {
                    status("没有发现任何 BLE 设备");
                }
            }
        }
    };

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            if (result == null || result.getDevice() == null) {
                return;
            }
            BluetoothDevice device = result.getDevice();
            ScanRecord record = result.getScanRecord();
            String name = record != null ? record.getDeviceName() : null;
            if (name == null || name.isEmpty()) {
                try {
                    name = device.getName();
                } catch (SecurityException ignored) {
                    name = null;
                }
            }

            String address = device.getAddress();
            if (name != null && !name.isEmpty() && !discovered.containsKey(address)) {
                discovered.put(address, name);
                AppLog.i(TAG, String.format("发现 %s [%s] rssi=%d", name, address, result.getRssi()));
            }
            if (result.getRssi() > strongestRssi) {
                strongestRssi = result.getRssi();
                strongestAddress = address;
            }

            if (gatt == null && !connecting && name != null && matches(name)) {
                stopScan();
                connect(device);
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            scanning = false;
            status("扫描失败 errorCode=" + errorCode);
        }
    };

    private boolean matches(String name) {
        String lower = name.toLowerCase(Locale.US);
        for (String hint : NAME_HINTS) {
            if (lower.contains(hint)) {
                return true;
            }
        }
        return false;
    }

    private void stopScan() {
        if (!scanning) {
            return;
        }
        scanning = false;
        try {
            if (scanner != null) {
                scanner.stopScan(scanCallback);
            }
        } catch (SecurityException ignored) {
            // 忽略
        }
    }

    // ---------------------------------------------------------------- 连接

    private void connectByAddress(String address) {
        try {
            BluetoothDevice device = adapter.getRemoteDevice(address);
            connect(device);
        } catch (Exception e) {
            status("按地址连接失败: " + e.getMessage());
        }
    }

    private void connect(BluetoothDevice device) {
        connecting = true;
        String name;
        try {
            name = device.getName();
        } catch (SecurityException e) {
            name = null;
        }
        status("正在连接 " + (name == null ? device.getAddress() : name) + " …");
        try {
            gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
        } catch (SecurityException e) {
            connecting = false;
            status("连接失败：缺少 BLUETOOTH_CONNECT 权限");
        }
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {

        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            connecting = false;
            if (newState == BluetoothGatt.STATE_CONNECTED) {
                status("已连接，开始发现服务");
                try {
                    g.discoverServices();
                } catch (SecurityException e) {
                    status("discoverServices 权限不足");
                }
            } else if (newState == BluetoothGatt.STATE_DISCONNECTED) {
                String culprit = lastCccdUuid;
                status("连接断开 status=" + status
                        + (status == 19 ? "（对端主动踢开）" : ""));
                BluetoothDevice dev = g != null ? g.getDevice() : null;
                if (g != null) {
                    g.close();
                }
                gatt = null;

                if (!userStopped && dev != null) {
                    // 通常是某条特征一订阅就被固件踢掉：拉黑它，换个顺序再来
                    if (culprit != null) {
                        blacklist.add(culprit);
                        AppLog.w(TAG, "疑似 " + culprit + " 触发断开，已拉黑");
                    }
                    if (reconnectAttempts < 5) {
                        reconnectAttempts++;
                        AppLog.i(TAG, "第 " + reconnectAttempts + " 次自动重连，剩余通道 "
                                + (subscribed.size() - blacklist.size()) + " 个");
                        main.postDelayed(() -> {
                            if (!userStopped && gatt == null) {
                                connect(dev);
                            }
                        }, 1200);
                    } else {
                        status("连续断开 5 次，停止重连");
                    }
                }
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                status("服务发现失败 status=" + status);
                return;
            }
            dumpGatt(g);
            collectSubscribable(g);
            cccdIndex = 0;
            enableNextNotification();
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor descriptor, int status) {
            cccdToken++;
            cccdIndex++;
            enableNextNotification();
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value) {
            if (value == null || value.length == 0) {
                return;
            }
            handleNotification(ch, value);
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
            // API 33 以下走这里；33+ 由新回调负责，避免同一帧处理两次
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                byte[] value = ch.getValue();
                if (value != null && value.length > 0) {
                    handleNotification(ch, value);
                }
            }
        }
    };

    private void dumpGatt(BluetoothGatt g) {
        List<BluetoothGattService> services = g.getServices();
        AppLog.i(TAG, "===== GATT 结构（" + services.size() + " 个服务）=====");
        for (BluetoothGattService service : services) {
            AppLog.i(TAG, "service " + shortUuid(service.getUuid()) + "  " + service.getUuid());
            for (BluetoothGattCharacteristic ch : service.getCharacteristics()) {
                AppLog.i(TAG, "   char " + shortUuid(ch.getUuid())
                        + " props=" + props(ch.getProperties())
                        + "  " + ch.getUuid());
            }
        }
        AppLog.i(TAG, "===== GATT 结构结束 =====");
    }

    private void collectSubscribable(BluetoothGatt g) {
        subscribed.clear();
        for (BluetoothGattService service : g.getServices()) {
            for (BluetoothGattCharacteristic ch : service.getCharacteristics()) {
                int props = ch.getProperties();
                boolean notifiable = (props & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                        || (props & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0;
                if (!notifiable) {
                    continue;
                }
                if (blacklist.contains(ch.getUuid().toString())) {
                    AppLog.w(TAG, "跳过黑名单特征 " + shortUuid(ch.getUuid()));
                    continue;
                }
                if (subscribed.size() < 24) {
                    subscribed.add(ch);
                }
            }
        }
        // 厂商自定义通道优先，标准服务靠后，已知会踢人的 0xAF02 放最后
        subscribed.sort(Comparator.comparingInt(this::priority));
        AppLog.i(TAG, "准备订阅 " + subscribed.size() + " 个可通知特征");
    }

    private int priority(BluetoothGattCharacteristic ch) {
        String uuid = ch.getUuid().toString();
        if (uuid.startsWith("0000af02")) {
            return 200;
        }
        if (uuid.startsWith("0000180")) {
            return 100;
        }
        return 0;
    }

    private void enableNextNotification() {
        if (gatt == null) {
            return;
        }
        while (cccdIndex < subscribed.size()) {
            BluetoothGattCharacteristic ch = subscribed.get(cccdIndex);
            BluetoothGattDescriptor descriptor = ch.getDescriptor(CCCD);
            if (descriptor == null) {
                cccdIndex++;
                continue;
            }
            final int token = ++cccdToken;
            lastCccdUuid = ch.getUuid().toString();
            try {
                gatt.setCharacteristicNotification(ch, true);
                boolean indicate =
                        (ch.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0;
                descriptor.setValue(indicate
                        ? BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                        : BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                boolean ok = gatt.writeDescriptor(descriptor);
                AppLog.d(TAG, "订阅 " + shortUuid(ch.getUuid()) + " -> " + ok);
                if (ok) {
                    // 部分固件对某些特征不回回调，1 秒后跳过，别把整条订阅链卡死
                    main.postDelayed(() -> {
                        if (cccdToken == token) {
                            AppLog.w(TAG, "CCCD 超时，跳过 " + shortUuid(ch.getUuid()));
                            cccdIndex++;
                            enableNextNotification();
                        }
                    }, 1000);
                    return;
                }
            } catch (SecurityException e) {
                AppLog.w(TAG, "订阅权限不足 " + shortUuid(ch.getUuid()));
            }
            cccdIndex++;
        }

        status("已订阅全部特征，现在请转动头部，观察日志");
        try {
            gatt.requestMtu(247);
        } catch (SecurityException ignored) {
            // 忽略
        }
    }

    private boolean hasBluetoothPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return true;
        }
        return context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED
                && context.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                == PackageManager.PERMISSION_GRANTED;
    }

    // ---------------------------------------------------------------- 数据解析

    private void handleNotification(BluetoothGattCharacteristic ch, byte[] value) {
        Integer hits = lengthHits.get(value.length);
        int n = hits == null ? 0 : hits;
        lengthHits.put(value.length, n + 1);

        boolean shouldLog = n < 3 || n % 100 == 0;
        if (shouldLog) {
            AppLog.i(TAG, shortUuid(ch.getUuid()) + " <- " + hex(value) + " (" + value.length + "B)");
        }

        HeadPose pose = guess(value);
        if (pose != null) {
            Listener l = listener;
            if (l != null) {
                l.onPose(pose);
            }
        }
    }

    /** 按常见编码尝试解码，成功才算数；失败就只留十六进制日志。 */
    private HeadPose guess(byte[] v) {
        if (v.length == 16) {
            float a = f32(v, 0);
            float b = f32(v, 4);
            float c = f32(v, 8);
            float d = f32(v, 12);
            HeadPose p = tryQuaternion(a, b, c, d);
            if (p != null) {
                return p;
            }
            // 另一种字段顺序 (x, y, z, w)
            return tryQuaternion(d, a, b, c);
        }
        if (v.length == 8) {
            float a = i16(v, 0) / 32768f;
            float b = i16(v, 2) / 32768f;
            float c = i16(v, 4) / 32768f;
            float d = i16(v, 6) / 32768f;
            HeadPose p = tryQuaternion(a, b, c, d);
            if (p != null) {
                return p;
            }
            return tryQuaternion(d, a, b, c);
        }
        if (v.length == 12) {
            float yaw = f32(v, 0);
            float pitch = f32(v, 4);
            float roll = f32(v, 8);
            if (plausible(yaw, pitch, roll)) {
                return HeadPose.fromEuler(yaw, pitch, roll);
            }
            return null;
        }
        if (v.length == 6) {
            float yaw = i16(v, 0) / 10f;
            float pitch = i16(v, 2) / 10f;
            float roll = i16(v, 4) / 10f;
            if (plausible(yaw, pitch, roll)) {
                return HeadPose.fromEuler(yaw, pitch, roll);
            }
        }
        return null;
    }

    private HeadPose tryQuaternion(float w, float x, float y, float z) {
        double norm = Math.sqrt(w * w + x * x + y * y + z * z);
        if (norm < 0.2 || Math.abs(norm - 1.0) > 0.25) {
            return null;
        }
        return HeadPose.fromQuaternion(w, x, y, z);
    }

    private boolean plausible(float yaw, float pitch, float roll) {
        return Math.abs(yaw) <= 181f && Math.abs(pitch) <= 91f && Math.abs(roll) <= 181f
                && !(yaw == 0f && pitch == 0f && roll == 0f);
    }

    private static float f32(byte[] b, int off) {
        return ByteBuffer.wrap(b, off, 4).order(ByteOrder.LITTLE_ENDIAN).getFloat();
    }

    private static short i16(byte[] b, int off) {
        return ByteBuffer.wrap(b, off, 2).order(ByteOrder.LITTLE_ENDIAN).getShort();
    }

    // ---------------------------------------------------------------- 工具

    public static String hex(byte[] data) {
        if (data == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(data.length * 3);
        for (byte b : data) {
            sb.append(String.format(Locale.US, "%02X ", b & 0xFF));
        }
        return sb.toString().trim();
    }

    private static String shortUuid(UUID uuid) {
        String s = uuid.toString();
        if (s.startsWith("0000") && s.endsWith("-0000-1000-8000-00805f9b34fb")) {
            return "0x" + s.substring(4, 8).toUpperCase(Locale.US);
        }
        return s.substring(0, 8);
    }

    private static String props(int props) {
        StringBuilder sb = new StringBuilder();
        if ((props & BluetoothGattCharacteristic.PROPERTY_READ) != 0) sb.append("R");
        if ((props & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) sb.append("W");
        if ((props & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) sb.append("w");
        if ((props & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) sb.append("N");
        if ((props & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) sb.append("I");
        return sb.toString();
    }

    private void status(String msg) {
        AppLog.i(TAG, msg);
        Listener l = listener;
        if (l != null) {
            l.onStatus(msg);
        }
    }
}
