package com.pega.ledservice.sample.ui;

import android.os.SystemClock;
import android.view.Choreographer;

/**
 * Everything that turns "breathe" or "flow" into pixels on the LED ring preview.
 *
 * The board animates natively (firmware 2.2.0+) and is told so by the service, so
 * this controller only drives the on-screen preview: the maths and the frame clock
 * still live here. The split is deliberate: request bodies, binder calls and view
 * wiring stay in MainActivity, while this class owns
 *
 * <ul>
 *   <li>the frame clock ({@code animStartMs}, the Choreographer loop, and the
 *       frame-in-flight flag the caller uses to keep one frame request open at a
 *       time),</li>
 *   <li>the frame maths ({@link #computeFrameInto}, breathing factor, comet
 *       head/tail),</li>
 *   <li>the effect parameters (periods, breathe floor, tail, gamma, curves), so
 *       callers read them for request bodies instead of duplicating them,</li>
 *   <li>phase alignment with the board ({@link #alignToPhase}),</li>
 *   <li>the preview exposure handed to {@link LedRingView#setOutputLevels(int, int)}
 *       and the base palette handed to {@link LedRingView#setColors(int[])}.</li>
 * </ul>
 *
 * All methods run on the UI thread. The controller draws every frame itself; the
 * optional {@link FrameListener} runs right after the ring has been updated, so
 * the caller can mirror the same frame over the link without re-deriving it.
 *
 * The frame loop is allocation-free: {@code onDraw} only ever sees the reused
 * {@code frameBuffer} array.
 */
public final class PreviewController {

    /** Static ceiling for the backing arrays; the live count comes from the board. */
    private static final int MAX_LEDS = 72;
    /**
     * Flow tail gamma, also the app's fallback when the board omits it. 1.8 is the
     * firmware's own default ({@code kDefaultGammaQ = 90}, stored as gamma*50), so a
     * preview of an effect the app has not retuned matches the strip.
     */
    public static final float DEFAULT_FLOW_GAMMA = 1.8f;
    /** Floor for both animation periods ({@code periodMs} / revolution). */
    private static final int MIN_PERIOD_MS = 500;
    /**
     * Breathe ceiling, always full scale. The peak is the board's Brightness slider
     * (the firmware multiplies an effect percent by {@code brightness / 100}), so the
     * effect itself never carries a second, competing maximum. Request bodies must
     * still send this value explicitly: an omitted field would leave whatever maximum
     * an earlier client stored on the board in charge.
     */
    public static final int BREATHE_MAX_PERCENT = 100;

    /** Which effect the preview is drawing. */
    public enum Mode {
        NONE, BREATHE, FLOW
    }

    /** Easing curves; the spinner order in the layout matches this order. */
    public enum Curve {
        LINEAR, EASE_IN, EASE_OUT, EASE_IN_OUT, COSINE
    }

    /** Receives each drawn preview frame, on the UI thread, right after the ring update. */
    public interface FrameListener {
        /**
         * @param frame the controller's reused frame buffer (do not retain or modify)
         * @param nowMs {@link SystemClock#elapsedRealtime()} used for this frame
         */
        void onPreviewFrame(int[] frame, long nowMs);
    }

    private final LedRingView ring;
    private final FrameListener listener;

    /** Base palette (the user's colours); owned by MainActivity and shared by reference. */
    private int[] baseColors = new int[MAX_LEDS];
    private int ledCount = MAX_LEDS;

    private Mode mode = Mode.NONE;
    private long animStartMs = 0L;
    private boolean frameInFlight = false;

    /** True while the board animates on its own; gates phase alignment only. */
    private boolean nativeEffects = false;
    /** True while the user drags a slider or the ring; replies are stale then. */
    private boolean dragging = false;

    private int breathePeriodMs = 2000;
    private int breatheMinPercent = 0;
    private Curve breatheCurve = Curve.COSINE;

    private int flowRevMs = 2000;
    private int flowTail = 5;
    private float flowGamma = DEFAULT_FLOW_GAMMA;
    private Curve flowCurve = Curve.LINEAR;

    private final int[] frameBuffer = new int[MAX_LEDS];

    private final Choreographer.FrameCallback frameCallback = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            if (mode == Mode.NONE || ring == null) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            computeFrameInto(frameBuffer, now);
            ring.setColors(frameBuffer);
            if (listener != null) {
                listener.onPreviewFrame(frameBuffer, now);
            }
            Choreographer.getInstance().postFrameCallback(this);
        }
    };

    /**
     * @param ring     the view every frame is handed to
     * @param listener optional hook that runs after each drawn frame (may be null)
     */
    public PreviewController(LedRingView ring, FrameListener listener) {
        this.ring = ring;
        this.listener = listener;
        for (int i = 0; i < MAX_LEDS; i++) {
            baseColors[i] = 0xFFFFAA46;
        }
    }

    // ---------------------------------------------------------------- environment

    /**
     * Hands over the base palette (the user's static colours) and draws it. The
     * array is kept by reference, so later in-place edits are seen by the preview.
     */
    public void setColors(int[] colors) {
        if (colors != null) {
            baseColors = colors;
        }
        if (ring != null) {
            ring.setColors(baseColors);
        }
    }

    /** Number of LEDs to animate; clamped to the ring's static ceiling and re-laid out. */
    public void setLedCount(int count) {
        ledCount = Math.max(1, Math.min(MAX_LEDS, count));
        if (ring != null) {
            ring.setLedCount(ledCount);
        }
    }

    /**
     * Preview exposure: board brightness (0..100) and the firmware's output ceiling
     * (0..255). Preview only — no request body ever carries these.
     */
    public void setLevels(int brightnessPercent, int maxOutput) {
        if (ring != null) {
            ring.setOutputLevels(Math.max(0, Math.min(100, brightnessPercent)),
                    Math.max(0, Math.min(255, maxOutput)));
        }
    }

    /** Tells the controller whether the board animates natively (phase alignment gate). */
    public void setNativeEffects(boolean nativeEffects) {
        this.nativeEffects = nativeEffects;
    }

    /** Tells the controller whether a user gesture owns the current request replies. */
    public void setDragging(boolean dragging) {
        this.dragging = dragging;
    }

    // ---------------------------------------------------------------- parameters

    public void setBreathePeriod(int periodMs) {
        breathePeriodMs = periodMs;
    }

    /**
     * Sets the breathe trough as a percentage of the peak. The peak itself is the
     * board's Brightness (see {@link #BREATHE_MAX_PERCENT}), so this is the only
     * breathe level the UI owns.
     */
    public void setBreatheMin(int minPercent) {
        breatheMinPercent = Math.max(0, Math.min(100, minPercent));
    }

    public void setBreatheCurve(Curve curve) {
        breatheCurve = curve == null ? Curve.LINEAR : curve;
    }

    /** New flow revolution without touching the clock, e.g. when adopting board state. */
    public void setFlowPeriod(int revMs) {
        flowRevMs = revMs;
    }

    /**
     * Retimes the flow while it is running, keeping the head where it is: the clock
     * is rebased by the fraction of the old revolution already played.
     */
    public void retimeFlow(int revMs) {
        if (mode != Mode.FLOW) {
            flowRevMs = revMs;
            return;
        }
        int oldRev = Math.max(MIN_PERIOD_MS, flowRevMs);
        long now = SystemClock.elapsedRealtime();
        float phase = ((now - animStartMs) % oldRev) / (float) oldRev;
        flowRevMs = revMs;
        animStartMs = now - (long) (phase * revMs);
    }

    public void setFlowTail(int tail) {
        flowTail = tail;
    }

    public void setFlowGamma(float gamma) {
        flowGamma = gamma;
    }

    public void setFlowCurve(Curve curve) {
        flowCurve = curve == null ? Curve.LINEAR : curve;
    }

    public int breathePeriodMs() {
        return breathePeriodMs;
    }

    public int breatheMinPercent() {
        return breatheMinPercent;
    }

    public Curve breatheCurve() {
        return breatheCurve;
    }

    public int flowPeriodMs() {
        return flowRevMs;
    }

    public int flowTail() {
        return flowTail;
    }

    public float flowGamma() {
        return flowGamma;
    }

    public Curve flowCurve() {
        return flowCurve;
    }

    public int ledCount() {
        return ledCount;
    }

    // ---------------------------------------------------------------- lifecycle

    /** Starts a breathing preview from phase 0. */
    public void startBreathe() {
        start(Mode.BREATHE, true);
    }

    /** Starts a flow preview from phase 0. */
    public void startFlow() {
        start(Mode.FLOW, true);
    }

    /** Restarts the on-screen preview in {@code mode} without changing the device effect. */
    public void startPreview(Mode mode) {
        start(mode, false);
    }

    /** Stops the preview loop; {@code restoreBase} repaints the static palette. */
    public void stopAnim(boolean restoreBase) {
        mode = Mode.NONE;
        frameInFlight = false;
        stopLoop();
        if (restoreBase && ring != null) {
            ring.setColors(baseColors);
        }
    }

    public boolean isAnimating() {
        return mode != Mode.NONE;
    }

    public Mode mode() {
        return mode;
    }

    /** Restarts the current animation at phase 0, e.g. after the palette changed. */
    public void resetClock() {
        animStartMs = SystemClock.elapsedRealtime();
    }

    /** One frame request is outstanding; nothing may be sent until it completes. */
    public boolean isFrameInFlight() {
        return frameInFlight;
    }

    public void setFrameInFlight(boolean frameInFlight) {
        this.frameInFlight = frameInFlight;
    }

    /** Redraws the current flow frame (new gamma/tail) without restarting its phase. */
    public void redrawFrame() {
        if (mode != Mode.FLOW || ring == null) {
            return;
        }
        computeFrameInto(frameBuffer, SystemClock.elapsedRealtime());
        ring.setColors(frameBuffer);
    }

    private void start(Mode newMode, boolean clearInFlight) {
        stopLoop();
        mode = newMode;
        animStartMs = SystemClock.elapsedRealtime();
        if (clearInFlight) {
            frameInFlight = false;
        }
        startLoop();
    }

    private void startLoop() {
        Choreographer choreographer = Choreographer.getInstance();
        choreographer.removeFrameCallback(frameCallback);
        choreographer.postFrameCallback(frameCallback);
    }

    private void stopLoop() {
        Choreographer.getInstance().removeFrameCallback(frameCallback);
    }

    // ---------------------------------------------------------------- maths

    /**
     * Writes one animation frame into {@code out} (allocation-free, for the 60fps
     * loop). Flow moves the head {@code ease(t) * ledCount} around the ring and fades
     * the tail behind it; breathe scales the whole palette by a triangle wave mapped
     * from the min floor up to full scale (full scale = the board's Brightness).
     */
    public void computeFrameInto(int[] out, long nowMs) {
        if (mode == Mode.FLOW) {
            int rev = Math.max(MIN_PERIOD_MS, flowRevMs);
            float t = ((nowMs - animStartMs) % rev) / (float) rev;
            float head = ease(flowCurve, t) * ledCount;
            CometFlow.frameInto(baseColors, head, flowTail, flowGamma, out, ledCount);
        } else {
            int period = Math.max(MIN_PERIOD_MS, breathePeriodMs);
            float t = ((nowMs - animStartMs) % period) / (float) period;
            float u = t < 0.5f ? t * 2f : (1f - t) * 2f;
            float factor = breatheFactor(u);
            for (int i = 0; i < ledCount; i++) {
                out[i] = CometFlow.scale(baseColors[i], factor);
            }
        }
    }

    /** Triangle position 0..1 -> factor from the min floor up to full scale. */
    private float breatheFactor(float triangle) {
        float min = breatheMinPercent / 100f;
        return min + (1f - min) * ease(breatheCurve, triangle);
    }

    private static float ease(Curve curve, float t) {
        if (t < 0f) {
            t = 0f;
        } else if (t > 1f) {
            t = 1f;
        }
        switch (curve) {
            case EASE_IN:
                return t * t * t;
            case EASE_OUT: {
                float u = 1f - t;
                return 1f - u * u * u;
            }
            case EASE_IN_OUT: {
                if (t < 0.5f) {
                    return 4f * t * t * t;
                }
                float u = 1f - t;
                return 1f - 4f * u * u * u;
            }
            case COSINE:
                return (float) ((1.0 - Math.cos(Math.PI * t)) / 2.0);
            case LINEAR:
            default:
                return t;
        }
    }

    /**
     * Re-bases the clock on the phase the board reported ({@code LedState.phaseMs} /
     * {@code LedState.periodMs}) so the next frame's {@code t} equals the strip's
     * live phase (ignoring link latency). Nothing here talks to the board.
     *
     * No-op unless every guard holds: the board animates natively, the user is not
     * dragging (a drag-owned reply is stale by then), and an effect is on screen.
     * A {@code periodMs} of 0 (static state) falls back to the controller's own
     * period, and a phase outside that period is wrapped, so firmware that reports
     * both always locks on exactly.
     */
    public void alignToPhase(int phaseMs, int periodMs) {
        if (!nativeEffects || dragging) {
            return;
        }
        if (mode != Mode.BREATHE && mode != Mode.FLOW) {
            return;
        }
        int fallbackPeriod = mode == Mode.BREATHE ? breathePeriodMs : flowRevMs;
        int period = Math.max(MIN_PERIOD_MS, periodMs > 0 ? periodMs : fallbackPeriod);
        long phase = phaseMs % period;
        if (phase < 0) {
            phase += period;
        }
        animStartMs = SystemClock.elapsedRealtime() - phase;
    }
}
