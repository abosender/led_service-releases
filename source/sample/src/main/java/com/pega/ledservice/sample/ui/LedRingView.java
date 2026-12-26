package com.pega.ledservice.sample.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

/**
 * Draws all LEDs of the ring in a single custom View laid out like the physical ring.
 *
 * One View means one invalidate per animation frame (instead of one child view per
 * LED), and onDraw allocates nothing, so the 60fps preview stays smooth on the QCS8550.
 */
public class LedRingView extends View {
    /** Static ceiling for the backing arrays; the live count comes from the board. */
    public static final int MAX_LEDS = 72;
    /** Above this many cells the per-LED index numbers no longer fit. */
    private static final int MAX_LABEL_COUNT = 16;
    /** Minimum cell radius (dp) worth printing a two-digit index into. */
    private static final float MIN_LABEL_RADIUS_DP = 13f;
    /** Floor for the cell radius so a 1-LED ring still draws one dot. */
    private static final float MIN_CELL_DP = 2f;
    /** sRGB encoding exponent used to turn the strip's linear light into screen values. */
    private static final double SRGB_INV_GAMMA = 1.0 / 2.2;

    public interface OnLedTapListener {
        void onLedTap(int index);
    }

    private final int[] colors = new int[MAX_LEDS];
    /** Built once in init(); onDraw must not create strings. */
    private final String[] labels = new String[MAX_LEDS];
    private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final float[] centerX = new float[MAX_LEDS];
    private final float[] centerY = new float[MAX_LEDS];
    private final float[] radius = new float[MAX_LEDS];

    /** Number of LEDs the board reported; drives drawing, hit testing and payloads. */
    private int count = MAX_LEDS;

    /**
     * Linear channel index (0..255, as stored in {@link #colors}) to the sRGB byte the
     * screen needs. Built by {@link #buildSrgbLut(int, int)} only when the preview gain
     * changes, so {@link #onDraw} stays allocation-free and does one lookup per channel.
     */
    private final int[] srgbLut = new int[256];
    /** Board brightness (0..100) the LUT was built for; -1 forces the first build. */
    private int lutBrightness = -1;
    /** Board maxOutput (0..255) the LUT was built for. */
    private int lutMaxOutput = -1;

    private float trackX;
    private float trackY;
    private float trackRadius;
    private boolean showLabels;
    private OnLedTapListener listener;

    public LedRingView(Context context) {
        super(context);
        init();
    }

    public LedRingView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        setClickable(true);
        setFocusable(true);
        for (int i = 0; i < MAX_LEDS; i++) {
            colors[i] = 0xFFFFAA46;
            labels[i] = Integer.toString(i);
        }
        haloPaint.setStyle(Paint.Style.FILL);
        ringPaint.setStyle(Paint.Style.STROKE);
        fillPaint.setStyle(Paint.Style.FILL);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setFakeBoldText(true);
        trackPaint.setStyle(Paint.Style.STROKE);
        trackPaint.setColor(0xFF2A3140);
        trackPaint.setStrokeWidth(dp(2));
        // Neutral gain until the board reports brightness/maxOutput (100% / no cap).
        buildSrgbLut(100, 255);
    }

    /**
     * Sets the exposure the ring preview must mimic: the firmware drives every channel
     * at {@code channel/255 * brightness/100 * maxOutput/255 * factor}, a linear-light
     * duty that the 72-LED board caps at {@code maxOutput = 128} (~50%). Screen pixels
     * are sRGB-encoded, so drawing the raw channel at full scale looks much brighter
     * than the strip. Only the LUT is rebuilt, and only when a value actually changed.
     */
    public void setOutputLevels(int brightness, int maxOutput) {
        int b = Math.max(0, Math.min(100, brightness));
        int m = Math.max(0, Math.min(255, maxOutput));
        if (b == lutBrightness && m == lutMaxOutput) {
            return;
        }
        buildSrgbLut(b, m);
        postInvalidateOnAnimation();
    }

    /** Linear index -> sRGB byte for {@code brightness}/{@code maxOutput}; never from onDraw. */
    private void buildSrgbLut(int brightness, int maxOutput) {
        int b = Math.max(0, Math.min(100, brightness));
        int m = Math.max(0, Math.min(255, maxOutput));
        lutBrightness = b;
        lutMaxOutput = m;
        float gain = (b / 100f) * (m / 255f);
        for (int i = 0; i < 256; i++) {
            float lum = (i / 255f) * gain;
            if (lum > 1f) {
                lum = 1f;
            }
            int encoded = Math.round(255f * (float) Math.pow(lum, SRGB_INV_GAMMA));
            srgbLut[i] = encoded < 0 ? 0 : (encoded > 255 ? 255 : encoded);
        }
    }

    /** Reports which LED was tapped; the index is 0..count-1. */
    public void setOnLedTapListener(OnLedTapListener listener) {
        this.listener = listener;
    }

    /** Replaces all colors and asks for a vsync-aligned redraw. */
    public void setColors(int[] source) {
        if (source == null) {
            return;
        }
        System.arraycopy(source, 0, colors, 0, Math.min(count, source.length));
        postInvalidateOnAnimation();
    }

    public void setColor(int color) {
        for (int i = 0; i < count; i++) {
            colors[i] = color;
        }
        postInvalidateOnAnimation();
    }

    /** Number of LEDs currently drawn; mirrors the count the board reports. */
    public int getLedCount() {
        return count;
    }

    /**
     * Sets how many LEDs are drawn and re-lays the ring for the new spacing.
     * Values below 1 are clamped to 1 so the geometry never divides by zero.
     */
    public void setLedCount(int ledCount) {
        int clamped = Math.max(1, Math.min(MAX_LEDS, ledCount));
        if (clamped == count) {
            return;
        }
        count = clamped;
        int w = getWidth();
        int h = getHeight();
        if (w > 0 && h > 0) {
            layoutRing(w, h);
        }
        postInvalidateOnAnimation();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        layoutRing(w, h);
    }

    /** Positions the first {@link #count} cells; shared by sizing and count changes. */
    private void layoutRing(int w, int h) {
        trackX = w / 2f;
        trackY = h / 2f;
        float outer = Math.min(w, h) / 2f - dp(8);
        // Cell radius from the chord between neighbouring cells: the gap between two
        // centres is 2 * R * sin(pi / count). Keeping the diameter at ~68% of that
        // chord leaves a visible ring of separate dots at any count (8 -> 0.26 * outer
        // as before, 72 -> 0.030 * outer). The dp(38) cap remains for tiny rings and
        // the dp(2) floor keeps count = 1 from collapsing to an invisible dot.
        float chordFactor = (float) Math.sin(Math.PI / count);
        float cell = Math.min(dp(38), Math.max(dp(MIN_CELL_DP), outer * 0.68f * chordFactor));
        trackRadius = Math.max(1f, outer - cell);
        showLabels = count <= MAX_LABEL_COUNT && cell >= dp(MIN_LABEL_RADIUS_DP);
        double step = Math.toRadians(360.0 / count);
        for (int i = 0; i < count; i++) {
            double angle = Math.toRadians(-90) + i * step;
            centerX[i] = trackX + (float) (trackRadius * Math.cos(angle));
            centerY[i] = trackY + (float) (trackRadius * Math.sin(angle));
            radius[i] = cell;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (trackRadius <= 1f) {
            return;
        }
        canvas.drawCircle(trackX, trackY, trackRadius, trackPaint);
        float ringStroke = Math.min(dp(2), radius[0] * 0.25f);

        for (int i = 0; i < count; i++) {
            float cx = centerX[i];
            float cy = centerY[i];
            float r = radius[i];

            // Board colour -> strip duty (brightness x maxOutput) -> sRGB screen colour.
            int raw = colors[i];
            int cr = srgbLut[(raw >> 16) & 0xFF];
            int cg = srgbLut[(raw >> 8) & 0xFF];
            int cb = srgbLut[raw & 0xFF];
            int shown = 0xFF000000 | (cr << 16) | (cg << 8) | cb;

            haloPaint.setColor((shown & 0x00FFFFFF) | 0x33000000);
            canvas.drawCircle(cx, cy, r * 1.55f, haloPaint);

            ringPaint.setStrokeWidth(ringStroke);
            ringPaint.setColor(0xFF3A4252);
            canvas.drawCircle(cx, cy, r, ringPaint);

            fillPaint.setColor(shown);
            canvas.drawCircle(cx, cy, Math.max(0f, r - ringStroke / 2f), fillPaint);

            if (!showLabels) {
                continue;
            }
            double luminance = 0.299 * cr + 0.587 * cg + 0.114 * cb;
            textPaint.setColor(luminance > 140 ? 0xFF101318 : 0xFFFFFFFF);
            textPaint.setTextSize(r * 0.9f);
            float textY = cy - (textPaint.descent() + textPaint.ascent()) / 2f;
            canvas.drawText(labels[i], cx, textY, textPaint);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (event.getAction() == MotionEvent.ACTION_DOWN) {
            return true;
        }
        if (event.getAction() == MotionEvent.ACTION_UP) {
            float x = event.getX();
            float y = event.getY();
            for (int i = 0; i < count; i++) {
                float dx = x - centerX[i];
                float dy = y - centerY[i];
                float reach = radius[i] * 1.3f;
                if (dx * dx + dy * dy <= reach * reach) {
                    performClick();
                    if (listener != null) {
                        listener.onLedTap(i);
                    }
                    return true;
                }
            }
        }
        return super.onTouchEvent(event);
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
