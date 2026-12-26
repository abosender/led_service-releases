package com.pega.ledservice.sample.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.SweepGradient;
import android.util.AttributeSet;
import android.view.View;

/**
 * The "Random Rainbow" button: a hue disc drawn with one {@link SweepGradient}.
 *
 * The shader is built once per size change (never in {@link #onDraw}), so the view
 * is allocation-free per frame and the activity can put it next to the LED ring
 * without adding a drawable asset or a dependency.
 */
public class RainbowSwatchView extends View {

    /** Hue stops around the disc; the first colour repeats at 360 deg to close the loop. */
    private static final int[] HUE_COLORS = {
            0xFFFF0000, // red
            0xFFFFFF00, // yellow
            0xFF00FF00, // green
            0xFF00FFFF, // cyan
            0xFF0000FF, // blue
            0xFFFF00FF, // magenta
            0xFFFF0000, // red again, closes the sweep
    };
    /** Ring stroke between the disc and the background, matching the preset swatches. */
    private static final int RING_COLOR = 0xFF3A4252;

    private final Paint discPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private float centerX;
    private float centerY;
    private float discRadius;
    private float ringWidth;

    public RainbowSwatchView(Context context) {
        super(context);
        init();
    }

    public RainbowSwatchView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        setClickable(true);
        setFocusable(true);
        ringPaint.setStyle(Paint.Style.STROKE);
        ringWidth = dp(2);
        ringPaint.setStrokeWidth(ringWidth);
        ringPaint.setColor(RING_COLOR);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        centerX = w / 2f;
        centerY = h / 2f;
        discRadius = Math.max(1f, Math.min(w, h) / 2f - ringWidth);
        // Built here only: onDraw must not allocate a shader.
        discPaint.setShader(new SweepGradient(centerX, centerY, HUE_COLORS, null));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawCircle(centerX, centerY, discRadius, discPaint);
        canvas.drawCircle(centerX, centerY, discRadius, ringPaint);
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
