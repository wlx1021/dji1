package com.headtrack.pocket.dji;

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
import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.headtrack.pocket.core.AppLog;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 通过 BLE 直接控制 DJI Osmo 云台（不经过 DJI Mimo）。
 *
 * 关键事实（来自对 Pocket 3 的实测逆向）：
 *  - service 0xFFF0 / characteristic 0xFFF4（配对触发 + 所有 DUML 上行通知）
 *  - characteristic 0xFFF5（DUML 命令下发，必须用 writeWithoutResponse）
 *  - 命令发到 0xFFF3 会被静默忽略，这是最容易踩的坑
 *
 * 注意：Pocket 4 Pro 未实测，协议大概率同族但不保证完全一致；
 * 所有收发都会打到日志里，方便现场排查。
 */
public final class DjiGimbal {

    private static final String TAG = "DjiBle";

    public static final UUID SVC = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb");
    public static final UUID CH_FFF3 = UUID.fromString("0000fff3-0000-1000-8000-00805f9b34fb");
    public static final UUID CH_FFF4 = UUID.fromString("0000fff4-0000-1000-8000-00805f9b34fb");
    public static final UUID CH_FFF5 = UUID.fromString("0000fff5-0000-1000-8000-00805f9b34fb");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private static final String[] NAME_HINTS = {"osmo", "pocket", "dji"};
    private static final int SCAN_TIMEOUT_MS = 20000;
    /** 两次 BLE 写之间的最小间隔。写无响应不必等回调，用限速保证串行。 */
    private static final long WRITE_GAP_MS = 25;
    /** MTU 协商等待上限，超时就按默认 23 继续。 */
    private static final int MTU_TIMEOUT_MS = 1500;

    public interface Listener {
        void onStatus(String status);

        void onReady(boolean ready);

        void onTelemetry(float yaw, float pitch, float roll);

        void onMessage(Duml.Msg msg);
    }

    private static final class Op {
        final BluetoothGattCharacteristic characteristic;
        final byte[] data;
        final int writeType;

        Op(BluetoothGattCharacteristic characteristic, byte[] data, int writeType) {
            this.characteristic = characteristic;
            this.data = data;
            this.writeType = writeType;
        }
    }

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private Listener listener;

    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic ch4;
    private BluetoothGattCharacteristic ch5;

    private boolean scanning;
    private boolean connecting;
    private boolean ready;
    private boolean mtuSettled;
    private int maxPayload = 20; // MTU 23 - 3
    private long lastWriteAt;

    private final Map<String, String> discovered = new HashMap<>();
    private final List<BluetoothGattCharacteristic> notifTargets = new ArrayList<>();
    private final ArrayDeque<Op> writeQueue = new ArrayDeque<>();
    private final ByteArrayOutputStream rx = new ByteArrayOutputStream();
    private int notifIndex;
    /** 用来识别"这次 CCCD 等待是否已经超时作废"，避免迟到回调把索引推两次。 */
    private int cccdToken;

    private String identifier = "001749319286102";
    private String pin = "love";

    public DjiGimbal(Context context) {
        this.context = context.getApplicationContext();
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setPairingCredentials(String identifier, String pin) {
        this.identifier = identifier;
        this.pin = pin;
    }

    public boolean isReady() {
        return ready;
    }

    // ------------------------------------------------------------- 扫描连接

    public boolean startScan() {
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
                status("蓝牙未开启");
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
        status("正在搜索 DJI Osmo（20 秒）…");
        return true;
    }

    private final Runnable scanTimeout = new Runnable() {
        @Override
        public void run() {
            stopScan();
            if (!connecting && gatt == null) {
                AppLog.i(TAG, "未找到 Osmo，扫描到的设备：");
                for (Map.Entry<String, String> e : discovered.entrySet()) {
                    AppLog.i(TAG, "  " + e.getKey() + " " + e.getValue());
                }
                status("没找到 Osmo，确认相机已开机、没被 Mimo 占用");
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
            if (name != null && !discovered.containsKey(device.getAddress())) {
                discovered.put(device.getAddress(), name);
                AppLog.i(TAG, String.format("发现 %s [%s] rssi=%d", name, device.getAddress(), result.getRssi()));
            }

            boolean match = name != null && matches(name);
            if (!match && record != null && record.getServiceUuids() != null) {
                for (android.os.ParcelUuid uuid : record.getServiceUuids()) {
                    if (SVC.equals(uuid.getUuid())) {
                        match = true;
                        break;
                    }
                }
            }
            if (match && gatt == null && !connecting) {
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

    public void disconnect() {
        stopScan();
        main.removeCallbacks(scanTimeout);
        main.removeCallbacks(pumpRunnable);
        main.removeCallbacks(mtuTimeout);
        ready = false;
        mtuSettled = false;
        writeQueue.clear();
        if (gatt != null) {
            try {
                gatt.disconnect();
                gatt.close();
            } catch (SecurityException ignored) {
                // 忽略
            }
            gatt = null;
        }
        status("已断开 Pocket");
        notifyReady(false);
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

    // ------------------------------------------------------------- GATT

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {

        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            connecting = false;
            if (newState == BluetoothGatt.STATE_CONNECTED) {
                status("已连接，发现服务中…");
                main.post(() -> {
                    try {
                        g.discoverServices();
                    } catch (SecurityException e) {
                        status("discoverServices 权限不足");
                    }
                });
            } else if (newState == BluetoothGatt.STATE_DISCONNECTED) {
                ready = false;
                notifyReady(false);
                status("连接断开 status=" + status);
                if (g != null) {
                    g.close();
                }
                gatt = null;
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                status("服务发现失败 status=" + status);
                return;
            }
            BluetoothGattService service = g.getService(SVC);
            if (service == null) {
                status("没有找到 0xFFF0 服务，可能连错了设备");
                dumpAllServices(g);
                return;
            }
            ch4 = service.getCharacteristic(CH_FFF4);
            ch5 = service.getCharacteristic(CH_FFF5);
            if (ch5 == null) {
                status("没有找到 0xFFF5 下发通道，无法控制云台");
                return;
            }
            status("服务就绪：FFF4=" + (ch4 != null) + " FFF5=" + (ch5 != null));

            notifTargets.clear();
            if (ch4 != null && isNotifiable(ch4)) {
                notifTargets.add(ch4);
            }
            if (isNotifiable(ch5)) {
                notifTargets.add(ch5);
            }
            notifIndex = 0;
            enableNextNotification();
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor descriptor, int status) {
            cccdToken++;
            notifIndex++;
            enableNextNotification();
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic ch, int status) {
            // 写无响应的回调可能不来、也可能迟到，所以这里只记日志，不参与发送状态机
            if (status != BluetoothGatt.GATT_SUCCESS) {
                AppLog.w(TAG, "write " + ch.getUuid() + " status=" + status);
            }
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value) {
            handleNotify(ch, value);
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
            // API 33 以下只有这个旧回调；33+ 由上面那个新回调负责，避免重复处理
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                handleNotify(ch, ch.getValue());
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                maxPayload = Math.max(20, mtu - 3);
            }
            AppLog.i(TAG, "MTU=" + mtu + " status=" + status + " maxPayload=" + maxPayload);
            settleReady();
        }
    };

    private void handleNotify(BluetoothGattCharacteristic ch, byte[] value) {
        if (value == null || value.length == 0) {
            return;
        }
        rx.write(value, 0, value.length);
        drainRx();
    }

    private void enableNextNotification() {
        if (gatt == null) {
            return;
        }
        while (notifIndex < notifTargets.size()) {
            BluetoothGattCharacteristic ch = notifTargets.get(notifIndex);
            BluetoothGattDescriptor descriptor = ch.getDescriptor(CCCD);
            if (descriptor == null) {
                notifIndex++;
                continue;
            }
            final int token = ++cccdToken;
            try {
                gatt.setCharacteristicNotification(ch, true);
                boolean indicate =
                        (ch.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) == 0;
                descriptor.setValue(indicate
                        ? BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                        : BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                boolean ok = gatt.writeDescriptor(descriptor);
                AppLog.i(TAG, "订阅通知 " + ch.getUuid() + " -> " + ok);
                if (ok) {
                    // 有些固件对某些特征不回 onDescriptorWrite，等 1 秒就跳过，别把整条链卡死
                    main.postDelayed(() -> {
                        if (cccdToken == token) {
                            AppLog.w(TAG, "CCCD 等待超时，跳过 " + ch.getUuid());
                            notifIndex++;
                            enableNextNotification();
                        }
                    }, 1000);
                    return;
                }
            } catch (SecurityException e) {
                AppLog.w(TAG, "订阅通知权限不足");
            }
            notifIndex++;
        }
        onGattReady();
    }

    private void onGattReady() {
        status("订阅完成，协商 MTU…");
        mtuSettled = false;
        try {
            if (gatt != null) {
                gatt.requestMtu(247);
                main.postDelayed(mtuTimeout, MTU_TIMEOUT_MS);
                return;
            }
        } catch (SecurityException ignored) {
            // 忽略
        }
        settleReady();
    }

    /** MTU 结果到了、或者超时了，都走这里，确保只 ready 一次。 */
    private void settleReady() {
        if (mtuSettled) {
            return;
        }
        mtuSettled = true;
        main.removeCallbacks(mtuTimeout);
        ready = true;
        notifyReady(true);
        status("通道就绪（maxPayload=" + maxPayload + "），可以发指令了");
        requestPosition();
    }

    private void dumpAllServices(BluetoothGatt g) {
        for (BluetoothGattService s : g.getServices()) {
            AppLog.i(TAG, "service " + s.getUuid());
            for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                AppLog.i(TAG, "   char " + c.getUuid() + " props=0x"
                        + Integer.toHexString(c.getProperties()));
            }
        }
    }

    private static boolean isNotifiable(BluetoothGattCharacteristic ch) {
        int p = ch.getProperties();
        return (p & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                || (p & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0;
    }

    // ------------------------------------------------------------- 收发

    private final Runnable mtuTimeout = new Runnable() {
        @Override
        public void run() {
            settleReady();
        }
    };

    private final Runnable pumpRunnable = new Runnable() {
        @Override
        public void run() {
            pumpWrite();
        }
    };

    private void enqueue(Op op) {
        // 控制指令要的是最新值，积压时丢掉旧帧
        while (writeQueue.size() >= 4) {
            writeQueue.pollFirst();
        }
        writeQueue.addLast(op);
        pumpWrite();
    }

    private void pumpWrite() {
        if (gatt == null || writeQueue.isEmpty()) {
            return;
        }
        long wait = lastWriteAt + WRITE_GAP_MS - SystemClock.uptimeMillis();
        if (wait > 0) {
            main.removeCallbacks(pumpRunnable);
            main.postDelayed(pumpRunnable, wait);
            return;
        }
        Op op = writeQueue.pollFirst();
        if (op == null || op.characteristic == null) {
            return;
        }
        boolean ok;
        try {
            op.characteristic.setWriteType(op.writeType);
            op.characteristic.setValue(op.data);
            ok = gatt.writeCharacteristic(op.characteristic);
        } catch (SecurityException e) {
            ok = false;
        } catch (Exception e) {
            ok = false;
        }
        if (!ok) {
            AppLog.w(TAG, "writeCharacteristic 返回 false，稍后重试");
            main.removeCallbacks(pumpRunnable);
            main.postDelayed(pumpRunnable, 40);
            return;
        }
        lastWriteAt = SystemClock.uptimeMillis();
        if (!writeQueue.isEmpty()) {
            main.removeCallbacks(pumpRunnable);
            main.postDelayed(pumpRunnable, WRITE_GAP_MS);
        }
    }

    private void drainRx() {
        byte[] buf = rx.toByteArray();
        int offset = 0;
        while (buf.length - offset >= 3) {
            if ((buf[offset] & 0xFF) != 0x55) {
                offset++;
                continue;
            }
            int total = (buf[offset + 1] & 0xFF) | ((buf[offset + 2] & 0x03) << 8);
            if (total < 13 || total > 1021) {
                offset++;
                continue;
            }
            if (buf.length - offset < total) {
                // 半帧：保留，等下一次通知拼起来（MTU 23 时必然发生）
                break;
            }
            Duml.Msg msg = Duml.parse(buf, offset, buf.length - offset);
            if (msg == null) {
                offset++;
                continue;
            }
            offset += msg.totalLength;
            handleMessage(msg);
        }
        rx.reset();
        if (offset < buf.length) {
            rx.write(buf, offset, buf.length - offset);
        }
    }

    private void handleMessage(Duml.Msg msg) {
        if (!msg.crcOk) {
            AppLog.w(TAG, "CRC 校验失败，丢弃: " + msg.describe());
            return;
        }
        if (msg.cmdSet == Duml.CMD_SET_GIMBAL && msg.cmdId == Duml.GIMBAL_PUSH_POSITION
                && msg.payload.length >= 6) {
            float pitch = msg.s16(0) / 10f;
            float roll = msg.s16(2) / 10f;
            float yaw = msg.s16(4) / 10f;
            Listener l = listener;
            if (l != null) {
                l.onTelemetry(yaw, pitch, roll);
            }
            return;
        }
        AppLog.d(TAG, msg.describe() + " payload=" + Duml.hex(msg.payload));
        Listener l = listener;
        if (l != null) {
            l.onMessage(msg);
        }
    }

    private void writeFrame(byte[] frame) {
        if (ch5 == null) {
            AppLog.w(TAG, "FFF5 未就绪，丢弃指令");
            return;
        }
        if (frame.length > maxPayload) {
            AppLog.w(TAG, "帧 " + frame.length + "B 超过 maxPayload=" + maxPayload
                    + "，会被协议栈截断，丢弃");
            return;
        }
        enqueue(new Op(ch5, frame, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE));
    }

    // ------------------------------------------------------------- 指令封装

    /** 以"绝对角度"方式控制云台。yaw/pitch 单位为度，flags 打开 pitch+yaw 两轴。 */
    public void setAbsoluteAngle(float yawDeg, float pitchDeg) {
        byte[] p = new byte[8];
        putI16(p, 0, Math.round(pitchDeg * 10f));
        putI16(p, 2, 0);
        putI16(p, 4, Math.round(yawDeg * 10f));
        p[6] = 0x05; // bit0=pitch, bit2=yaw
        p[7] = 0x01; // duration，语义未完全确认，先给 1
        writeFrame(Duml.build(Duml.TARGET_APP_TO_GIMBAL, Duml.FLAG_REQUEST,
                Duml.CMD_SET_GIMBAL, Duml.GIMBAL_ABS_ANGLE, p));
    }

    /** 以角速度方式控制云台，单位 度/秒，范围 ±180。 */
    public void setVelocity(float yawRate, float pitchRate) {
        byte[] p = new byte[7];
        putI16(p, 0, Math.round(pitchRate * 10f));
        putI16(p, 2, 0);
        putI16(p, 4, Math.round(yawRate * 10f));
        p[6] = 0x01; // enable
        writeFrame(Duml.build(Duml.TARGET_APP_TO_GIMBAL, Duml.FLAG_REQUEST,
                Duml.CMD_SET_GIMBAL, Duml.GIMBAL_SPEED_CTRL, p));
    }

    /** 归零：回到绝对 0/0。 */
    public void recenter() {
        setAbsoluteAngle(0f, 0f);
    }

    public void requestPosition() {
        writeFrame(Duml.build(Duml.TARGET_APP_TO_GIMBAL, Duml.FLAG_REQUEST,
                Duml.CMD_SET_GIMBAL, Duml.GIMBAL_GET_POSITION, new byte[0]));
    }

    /** 0=lock 1=follow 2=FPV，参数布局按 2 字节发送，未实测。 */
    public void setMode(int mode) {
        writeFrame(Duml.build(Duml.TARGET_APP_TO_GIMBAL, Duml.FLAG_REQUEST,
                Duml.CMD_SET_GIMBAL, Duml.GIMBAL_SET_MODE, new byte[]{0x01, (byte) mode}));
    }

    /**
     * 配对握手：先往 FFF4 写 [0x01,0x00] 让相机进入配对态，
     * 再发 SetPairingPIN（cmdSet=0x07 cmdId=0x45）。
     */
    public void pair() {
        if (ch4 == null) {
            status("FFF4 不存在，无法触发配对");
            return;
        }
        writeQueue.clear();
        enqueue(new Op(ch4, new byte[]{0x01, 0x00}, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT));
        // 文档要求在触发配对后等约 200ms 再发 PIN，早了相机还没进配对态
        main.removeCallbacks(pairingPinRunnable);
        main.postDelayed(pairingPinRunnable, 220);
        status("已触发配对，220ms 后发 PIN…");
    }

    private final Runnable pairingPinRunnable = new Runnable() {
        @Override
        public void run() {
            sendPairingPin();
        }
    };

    private void sendPairingPin() {
        byte[] id = Duml.packString(identifier);
        byte[] code = Duml.packString(pin);
        byte[] payload = new byte[id.length + code.length];
        System.arraycopy(id, 0, payload, 0, id.length);
        System.arraycopy(code, 0, payload, id.length, code.length);

        writeFrame(Duml.build(Duml.TARGET_APP_TO_WIFI, Duml.FLAG_REQUEST,
                Duml.CMD_SET_WIFI, Duml.WIFI_SET_PAIRING_PIN, payload));
        status("已发送配对请求（id=" + identifier + " pin=" + pin + "），看相机屏幕是否有确认");
    }

    private static void putI16(byte[] buf, int offset, long value) {
        short v = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, value));
        buf[offset] = (byte) (v & 0xFF);
        buf[offset + 1] = (byte) ((v >> 8) & 0xFF);
    }

    private void notifyReady(boolean value) {
        Listener l = listener;
        if (l != null) {
            l.onReady(value);
        }
    }

    private void status(String msg) {
        AppLog.i(TAG, msg);
        Listener l = listener;
        if (l != null) {
            l.onStatus(msg);
        }
    }
}
