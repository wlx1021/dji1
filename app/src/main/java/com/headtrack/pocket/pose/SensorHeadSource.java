package com.headtrack.pocket.pose;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;

import com.headtrack.pocket.core.AppLog;

import java.util.List;

/**
 * 读取 Android 标准"头部追踪"传感器。
 *
 * Android 13 起，符合 AOSP "Head tracker HID protocol" 的头戴设备
 * （通过 USB 或蓝牙接入）会被系统暴露成 Sensor.TYPE_HEAD_TRACKER，
 * 第三方 App 可以直接从 SensorManager 拿到姿态四元数。
 *
 * 如果系统里没有这个传感器，就退回手机自身的旋转矢量（只能用于调试）。
 */
public final class SensorHeadSource implements HeadSource, SensorEventListener {

    private static final String TAG = "Sensor";
    /** android.hardware.Sensor.SENSOR_TYPE_HEAD_TRACKER，API 33 才有常量，这里用字面值。 */
    public static final int TYPE_HEAD_TRACKER = 37;

    private final Context context;
    private Listener listener;
    private SensorManager sm;
    private Sensor sensor;
    private boolean running;

    public SensorHeadSource(Context context) {
        this.context = context.getApplicationContext();
    }

    @Override
    public void setListener(Listener listener) {
        this.listener = listener;
    }

    @Override
    public boolean start() {
        sm = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
        if (sm == null) {
            status("没有 SensorManager");
            return false;
        }

        boolean feature = context.getPackageManager()
                .hasSystemFeature("android.hardware.sensor.dynamic.head_tracker");
        AppLog.i(TAG, "系统是否声明 dynamic head tracker 特性: " + feature);

        sensor = findHeadTracker();
        String label;
        if (sensor != null) {
            label = "头戴追踪传感器 TYPE_HEAD_TRACKER";
        } else {
            sensor = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
            label = "回退：手机旋转矢量 TYPE_ROTATION_VECTOR（仅调试）";
        }
        if (sensor == null) {
            status("系统既没有头部追踪传感器，也没有旋转矢量");
            return false;
        }

        dumpSensors();

        running = sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME);
        if (!running) {
            status("registerListener 失败");
            return false;
        }
        status(label + " → " + sensor.getName());
        AppLog.i(TAG, String.format("sensor=%s type=%d vendor=%s maxDelay=%dus",
                sensor.getName(), sensor.getType(), sensor.getVendor(), sensor.getMaxDelay()));
        return true;
    }

    @Override
    public void stop() {
        running = false;
        if (sm != null) {
            sm.unregisterListener(this);
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        float[] v = event.values;
        if (v == null || v.length < 4) {
            return;
        }
        // Android 旋转矢量数组顺序：x, y, z, w(标量)
        HeadPose pose = HeadPose.fromQuaternion(v[3], v[0], v[1], v[2]);
        Listener l = listener;
        if (l != null) {
            l.onPose(pose);
        }
    }

    @Override
    public void onAccuracyChanged(Sensor s, int accuracy) {
        // 精度变化对"相对转头"影响不大，这里只记录不处理
        AppLog.d(TAG, "accuracy=" + accuracy + " sensor=" + s.getName());
    }

    /**
     * 头部追踪传感器可能以"动态传感器"形式存在（外设通过蓝牙/USB 接入），
     * getDefaultSensor 不一定能拿到，所以再扫一遍动态传感器列表。
     */
    private Sensor findHeadTracker() {
        Sensor s = sm.getDefaultSensor(TYPE_HEAD_TRACKER);
        if (s != null) {
            return s;
        }
        List<Sensor> dynamic = sm.getDynamicSensorList(Sensor.TYPE_ALL);
        for (Sensor candidate : dynamic) {
            if (candidate.getType() == TYPE_HEAD_TRACKER) {
                return candidate;
            }
        }
        return null;
    }

    /** 把所有传感器打一遍日志，方便肉眼确认耳机有没有被系统识别为追踪设备。 */
    public void dumpSensors() {
        List<Sensor> all = sm.getSensorList(Sensor.TYPE_ALL);
        AppLog.i(TAG, "共 " + all.size() + " 个传感器：");
        for (Sensor s : all) {
            AppLog.i(TAG, String.format("  type=%-3d %s | %s", s.getType(), s.getName(), s.getVendor()));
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
