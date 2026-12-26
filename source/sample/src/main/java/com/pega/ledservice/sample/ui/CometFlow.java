package com.pega.ledservice.sample.ui;

import android.graphics.Color;

import java.util.Random;

/**
 * Geometry and color math for the "flow" effect (comet) preview and the palette
 * generators the activity uses.
 *
 * The board animates natively through the service; these are the preview's pure
 * colour maths, kept byte-for-byte with the reference app so the on-screen ring
 * matches the strip.
 *
 * A head position moves forward around the LED ring. The {@code tail} parameter
 * is how many LEDs the comet lights: the head stays at full brightness and the
 * trail fades with a perceptual gamma behind it, so the head is always the
 * dominant LED and the tail darkens evenly over its length.
 */
public final class CometFlow {
    private CometFlow() {
    }

    /** Returns the per-LED colors for a given fractional head position (0..count). */
    public static int[] frame(int[] baseColors, float head, int tail, float gamma) {
        int[] out = new int[baseColors.length];
        frameInto(baseColors, head, tail, gamma, out, baseColors.length);
        return out;
    }

    /** Allocation-free variant used by the 60fps render loop. */
    public static void frameInto(int[] baseColors, float head, int tail, float gamma, int[] out) {
        frameInto(baseColors, head, tail, gamma, out, baseColors.length);
    }

    /**
     * Allocation-free frame for {@code count} active LEDs; {@code baseColors} and
     * {@code out} may be larger (static MAX_LEDS buffers), only the first
     * {@code count} entries are written and the comet wraps at {@code count}.
     */
    public static void frameInto(int[] baseColors, float head, int tail, float gamma, int[] out, int count) {
        int n = Math.max(1, Math.min(count, Math.min(baseColors.length, out.length)));
        int tailLen = Math.max(1, Math.min(tail, n));
        for (int i = 0; i < n; i++) {
            float distance = (head - i) % n;
            if (distance < 0) {
                distance += n;
            }
            float factor = 1f - distance / tailLen;
            if (factor <= 0f) {
                out[i] = 0;
            } else {
                out[i] = scale(baseColors[i], (float) Math.pow(factor, gamma));
            }
        }
    }

    /** Multiplies a color's RGB channels by a 0..1 factor. */
    public static int scale(int color, float factor) {
        int r = Math.round(Color.red(color) * factor);
        int g = Math.round(Color.green(color) * factor);
        int b = Math.round(Color.blue(color) * factor);
        return Color.rgb(clamp(r), clamp(g), clamp(b));
    }

    /**
     * Generates a vivid rainbow with one distinct hue per LED, evenly spaced around
     * the colour wheel, starting at a random offset. Works for any ring size (the
     * 8-LED ring gets 45-degree steps, the 30-LED ring 12-degree steps).
     */
    public static int[] rainbow(int count) {
        int[] out = new int[count];
        if (count <= 0) {
            return out;
        }
        Random random = new Random();
        int offset = random.nextInt(360);
        float slice = 360f / count;
        float[] hsv = new float[]{0f, 0.9f, 1f};
        for (int i = 0; i < count; i++) {
            hsv[0] = (offset + i * slice) % 360f;
            out[i] = Color.HSVToColor(hsv);
        }
        return out;
    }

    private static int clamp(int value) {
        return value < 0 ? 0 : (value > 255 ? 255 : value);
    }
}
