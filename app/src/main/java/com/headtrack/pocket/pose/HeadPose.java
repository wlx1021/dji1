package com.headtrack.pocket.pose;

/**
 * 头部姿态，单位：度。
 *
 * 约定：
 *  yaw   —— 左右转头，向右为正；
 *  pitch —— 抬头为正、低头为负；
 *  roll  —— 歪头，暂时不使用。
 *
 * 世界坐标系沿用 Android 旋转矢量的 ENU（东-北-天）约定，
 * 传感器固件的"正前方"取设备 -Z 方向。
 */
public final class HeadPose {

    public final float yaw;
    public final float pitch;
    public final float roll;
    public final long timestampMs;

    public HeadPose(float yaw, float pitch, float roll, long timestampMs) {
        this.yaw = yaw;
        this.pitch = pitch;
        this.roll = roll;
        this.timestampMs = timestampMs;
    }

    public static HeadPose identity() {
        return new HeadPose(0f, 0f, 0f, System.currentTimeMillis());
    }

    /** 四元数 (w, x, y, z) -> 姿态。 */
    public static HeadPose fromQuaternion(float w, float x, float y, float z) {
        double n = Math.sqrt(w * w + x * x + y * y + z * z);
        if (n < 1e-6) {
            return identity();
        }
        double qw = w / n;
        double qx = x / n;
        double qy = y / n;
        double qz = z / n;

        // 旋转矩阵第 3 列（设备 +Z 轴在世界系中的方向）
        double r02 = 2.0 * (qx * qz + qw * qy);
        double r12 = 2.0 * (qy * qz - qw * qx);
        double r22 = 1.0 - 2.0 * (qx * qx + qy * qy);

        // 设备"看"的方向是 -Z
        return fromForward(-r02, -r12, -r22);
    }

    /** 用前向单位向量直接构造，便于处理厂商自定义坐标系。 */
    public static HeadPose fromForward(double fx, double fy, double fz) {
        double len = Math.sqrt(fx * fx + fy * fy + fz * fz);
        if (len < 1e-6) {
            return identity();
        }
        fx /= len;
        fy /= len;
        fz /= len;

        double yaw = Math.toDegrees(Math.atan2(fx, fy));
        double pitch = Math.toDegrees(Math.asin(clamp(fz)));
        return new HeadPose((float) yaw, (float) pitch, 0f, System.currentTimeMillis());
    }

    /** 欧拉角输入，厂商直接给 yaw/pitch/roll 时使用。 */
    public static HeadPose fromEuler(float yaw, float pitch, float roll) {
        return new HeadPose(wrapDeg(yaw), pitch, roll, System.currentTimeMillis());
    }

    /** 把角度折叠到 (-180, 180]。 */
    public static float wrapDeg(float degrees) {
        float d = degrees % 360f;
        if (d > 180f) {
            d -= 360f;
        } else if (d <= -180f) {
            d += 360f;
        }
        return d;
    }

    private static double clamp(double v) {
        if (v > 1.0) {
            return 1.0;
        }
        if (v < -1.0) {
            return -1.0;
        }
        return v;
    }

    @Override
    public String toString() {
        return String.format(java.util.Locale.US, "yaw=%.1f pitch=%.1f roll=%.1f", yaw, pitch, roll);
    }
}
