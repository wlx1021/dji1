package com.headtrack.pocket.core;

import android.os.Handler;
import android.os.Looper;

import com.headtrack.pocket.pose.HeadPose;

/**
 * 把"头部相对姿态"映射成"云台目标角度"。
 *
 * 设计要点：
 *  - 全部基于"相对量"：以按下归零那一刻的头部姿态为原点，避免绝对航向漂移；
 *  - 死区消除静止时的高频抖动；
 *  - 指数平滑吸收头部微小抽动；
 *  - 目标角度硬限幅，防止云台撞限位。
 */
public final class Tracker {

    public interface Sink {
        void sendAngle(float yaw, float pitch);
    }

    private static final int PERIOD_MS = 40; // 25Hz

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Sink sink;

    private volatile HeadPose latest;
    private volatile boolean running;

    private float refYaw;
    private float refPitch;
    private float outYaw;
    private float outPitch;

    private float gain = 1.0f;
    private float deadband = 0.8f;
    private float smoothing = 0.35f;
    private float yawLimit = 100f;
    private float pitchMin = -35f;
    private float pitchMax = 55f;
    private boolean invertYaw;
    private boolean invertPitch;

    public Tracker(Sink sink) {
        this.sink = sink;
    }

    public void start() {
        if (running) {
            return;
        }
        running = true;
        handler.post(tick);
    }

    public void stop() {
        running = false;
        handler.removeCallbacks(tick);
    }

    public boolean isRunning() {
        return running;
    }

    public void onPose(HeadPose pose) {
        latest = pose;
    }

    /** 以当前头部姿态为原点，同时命令云台回到 0/0。 */
    public void recenter() {
        HeadPose p = latest;
        refYaw = p != null ? p.yaw : 0f;
        refPitch = p != null ? p.pitch : 0f;
        outYaw = 0f;
        outPitch = 0f;
        sink.sendAngle(0f, 0f);
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!running) {
                return;
            }
            step();
            handler.postDelayed(this, PERIOD_MS);
        }
    };

    private void step() {
        HeadPose p = latest;
        if (p == null) {
            return;
        }
        float rawYaw = HeadPose.wrapDeg(p.yaw - refYaw);
        float rawPitch = p.pitch - refPitch;
        if (invertYaw) {
            rawYaw = -rawYaw;
        }
        if (invertPitch) {
            rawPitch = -rawPitch;
        }

        rawYaw = applyDeadband(rawYaw);
        rawPitch = applyDeadband(rawPitch);

        float targetYaw = clamp(rawYaw * gain, -yawLimit, yawLimit);
        float targetPitch = clamp(rawPitch * gain, pitchMin, pitchMax);

        outYaw += (targetYaw - outYaw) * smoothing;
        outPitch += (targetPitch - outPitch) * smoothing;

        sink.sendAngle(outYaw, outPitch);
    }

    private float applyDeadband(float value) {
        if (Math.abs(value) < deadband) {
            return 0f;
        }
        return (float) (value - Math.signum(value) * deadband);
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }

    // ---- 参数 -----------------------------------------------------------

    public void setGain(float gain) {
        this.gain = gain;
    }

    public void setDeadband(float deadband) {
        this.deadband = deadband;
    }

    public void setSmoothing(float smoothing) {
        this.smoothing = Math.max(0.05f, Math.min(1f, smoothing));
    }

    public void setYawLimit(float yawLimit) {
        this.yawLimit = yawLimit;
    }

    public void setPitchRange(float min, float max) {
        this.pitchMin = min;
        this.pitchMax = max;
    }

    public void setInvert(boolean yaw, boolean pitch) {
        this.invertYaw = yaw;
        this.invertPitch = pitch;
    }

    public float getOutYaw() {
        return outYaw;
    }

    public float getOutPitch() {
        return outPitch;
    }
}
