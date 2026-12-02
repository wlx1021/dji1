package com.headtrack.pocket.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

/**
 * 一个极简的姿态仪表：实心点是"头"，空心圈是"云台当前角度"。
 * 横轴 -90..+90 度，纵轴 -45..+60 度。
 */
public final class GaugeView extends View {

    private static final float YAW_RANGE = 95f;
    private static final float PITCH_MIN = -45f;
    private static final float PITCH_MAX = 60f;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();

    private float headYaw;
    private float headPitch;
    private float targetYaw;
    private float targetPitch;

    public GaugeView(Context context) {
        super(context);
        init();
    }

    public GaugeView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        fill.setStyle(Paint.Style.FILL);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(2f);
        text.setColor(Color.parseColor("#8A94A6"));
        text.setTextSize(24f);
    }

    public void setHead(float yaw, float pitch) {
        this.headYaw = yaw;
        this.headPitch = pitch;
        invalidate();
    }

    public void setTarget(float yaw, float pitch) {
        this.targetYaw = yaw;
        this.targetPitch = pitch;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        stroke.setStrokeWidth(2f);
        float pad = 16f;

        // 背景
        fill.setColor(Color.parseColor("#151A22"));
        box.set(0, 0, w, h);
        canvas.drawRoundRect(box, 18f, 18f, fill);

        float left = pad;
        float right = w - pad;
        float top = pad + 40f;
        float bottom = h - pad - 40f;
        float cx = (left + right) / 2f;
        float cy = (top + bottom) / 2f;

        // 十字轴
        stroke.setColor(Color.parseColor("#232B36"));
        canvas.drawLine(left, cy, right, cy, stroke);
        canvas.drawLine(cx, top, cx, bottom, stroke);

        // 每 30 度刻度
        stroke.setColor(Color.parseColor("#1B2230"));
        for (int deg = -90; deg <= 90; deg += 30) {
            float x = cx + deg / YAW_RANGE * (right - left) / 2f;
            canvas.drawLine(x, cy - 8f, x, cy + 8f, stroke);
        }

        // 云台目标
        float tx = cx + clamp(targetYaw / YAW_RANGE) * (right - left) / 2f;
        float ty = cy - pitchNorm(targetPitch) * (bottom - top) / 2f;
        stroke.setColor(Color.parseColor("#4CC2FF"));
        stroke.setStrokeWidth(3f);
        canvas.drawCircle(tx, ty, 14f, stroke);

        // 头部
        float hx = cx + clamp(headYaw / YAW_RANGE) * (right - left) / 2f;
        float hy = cy - pitchNorm(headPitch) * (bottom - top) / 2f;
        fill.setColor(Color.parseColor("#3FB950"));
        canvas.drawCircle(hx, hy, 9f, fill);

        // 文案
        text.setColor(Color.parseColor("#8A94A6"));
        text.setTextSize(22f);
        canvas.drawText(String.format(java.util.Locale.US, "头  yaw %+.1f°  pitch %+.1f°", headYaw, headPitch),
                left + 4f, pad + 22f, text);
        canvas.drawText(String.format(java.util.Locale.US, "台  yaw %+.1f°  pitch %+.1f°", targetYaw, targetPitch),
                left + 4f, h - pad - 8f, text);
    }

    private static float clamp(float v) {
        return v < -1f ? -1f : (v > 1f ? 1f : v);
    }

    private static float pitchNorm(float pitch) {
        float p = pitch < PITCH_MIN ? PITCH_MIN : (pitch > PITCH_MAX ? PITCH_MAX : pitch);
        float mid = (PITCH_MAX + PITCH_MIN) / 2f;
        float half = (PITCH_MAX - PITCH_MIN) / 2f;
        return (p - mid) / half;
    }
}
