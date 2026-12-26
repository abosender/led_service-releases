package com.pega.ledservice.sample.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ComposeShader;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

/**
 * HSV colour wheel: hue is the angle, saturation the distance from the centre, and
 * value is fixed at 1 so every pick is vivid — overall dimming is the device
 * brightness, never a darker stored colour.
 *
 * The disc is one {@link ComposeShader}: a hue {@link SweepGradient} with a white
 * {@link RadialGradient} painted over it (white centre = saturation 0, transparent
 * rim = pure hue). Both shaders are built in {@code onSizeChanged} only, so
 * {@link #onDraw} allocates nothing and no binder call is ever made from a draw
 * pass. Tap or drag anywhere on the wheel selects; the marker is drawn by hand so
 * no extra view is needed.
 */
public class ColorWheelView extends View {

    /** Hue stops around the wheel; the first colour repeats at 360 deg. */
    private static final int[] HUE_COLORS = {
            0xFFFF0000, // red
            0xFFFFFF00, // yellow
            0xFF00FF00, // green
            0xFF00FFFF, // cyan
            0xFF0000FF, // blue
            0xFFFF00FF, // magenta
            0xFFFF0000, // red again, closes the sweep
    };
    private static final int MARKER_RING = 0xFFFFFFFF;
    private static final int MARKER_SHADOW = 0x66000000;
    private static final float MIN_MARKER_DP = 7f;

    public interface OnColorChangedListener {
        void onColorChanged(int color);
    }

    private final Paint wheelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint markerFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint markerRing = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint markerShadow = new Paint(Paint.ANTI_ALIAS_FLAG);

    /** The current selection in HSV; alpha is always 255 (value forced to 1). */
    private final float[] hsv = new float[]{0f, 1f, 1f};

    private float centerX;
    private float centerY;
    private float wheelRadius = 1f;
    private float markerRadius = MIN_MARKER_DP;
    private OnColorChangedListener listener;

    public ColorWheelView(Context context) {
        super(context);
        init();
    }

    public ColorWheelView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        setClickable(true);
        setFocusable(true);
        markerRing.setStyle(Paint.Style.STROKE);
        markerRing.setColor(MARKER_RING);
        markerRing.setStrokeWidth(dp(2));
        markerShadow.setStyle(Paint.Style.STROKE);
        markerShadow.setColor(MARKER_SHADOW);
        markerShadow.setStrokeWidth(dp(3));
        markerFill.setStyle(Paint.Style.FILL);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        centerX = w / 2f;
        centerY = h / 2f;
        wheelRadius = Math.max(1f, Math.min(w, h) / 2f - dp(4));
        markerRadius = Math.max(dp(MIN_MARKER_DP), wheelRadius * 0.06f);
        // Both shaders live for the lifetime of this size; onDraw never builds one.
        SweepGradient hue = new SweepGradient(centerX, centerY, HUE_COLORS, null);
        RadialGradient white = new RadialGradient(centerX, centerY, wheelRadius,
                0xFFFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP);
        wheelPaint.setShader(new ComposeShader(hue, white, PorterDuff.Mode.SRC_OVER));
    }

    /** Selects {@code color}; value is forced to 1 so the wheel never shows black. */
    public void setColor(int color) {
        Color.colorToHSV(color, hsv);
        hsv[2] = 1f;
        invalidate();
    }

    /** The currently selected colour (opaque, value 1). */
    public int getColor() {
        return Color.HSVToColor(hsv);
    }

    public void setOnColorChangedListener(OnColorChangedListener listener) {
        this.listener = listener;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawCircle(centerX, centerY, wheelRadius, wheelPaint);
        drawMarker(canvas);
    }

    /** Marker position from hue/saturation; drawn last so it sits on top of the disc. */
    private void drawMarker(Canvas canvas) {
        double angle = Math.toRadians(hsv[0]);
        float distance = hsv[1] * wheelRadius;
        float x = centerX + (float) (distance * Math.cos(angle));
        float y = centerY + (float) (distance * Math.sin(angle));
        canvas.drawCircle(x, y, markerRadius, markerShadow);
        canvas.drawCircle(x, y, markerRadius, markerFill);
        canvas.drawCircle(x, y, markerRadius, markerRing);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                select(event.getX(), event.getY());
                break;
            case MotionEvent.ACTION_MOVE:
                select(event.getX(), event.getY());
                break;
            case MotionEvent.ACTION_UP:
                select(event.getX(), event.getY());
                performClick();
                break;
            default:
                return super.onTouchEvent(event);
        }
        return true;
    }

    /** Maps a touch point to hue/saturation, clamped to the disc. */
    private void select(float x, float y) {
        float dx = x - centerX;
        float dy = y - centerY;
        float distance = (float) Math.sqrt(dx * dx + dy * dy);
        float hue = (float) Math.toDegrees(Math.atan2(dy, dx));
        if (hue < 0f) {
            hue += 360f;
        }
        hsv[0] = hue;
        hsv[1] = Math.max(0f, Math.min(1f, distance / wheelRadius));
        hsv[2] = 1f;
        invalidate();
        if (listener != null) {
            listener.onColorChanged(getColor());
        }
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }
}
