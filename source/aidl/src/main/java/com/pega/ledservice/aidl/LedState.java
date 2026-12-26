package com.pega.ledservice.aidl;

import android.os.Parcel;
import android.os.Parcelable;

/**
 * Flat snapshot of the board state. Only primitives, arrays and one float so
 * that client apps need no nested parcelables and no extra dependencies.
 *
 * <p>As a request ({@code applyState}) the object is a patch: {@link #changedMask}
 * selects which fields are used. {@code pixels} / {@code ledCount} are not
 * patchable here — use {@code setPixel} / {@code setPixels}.
 */
public class LedState implements Parcelable {

    /** changedMask bit 0: {@link #on}. */
    public static final int MASK_ON = 1;
    /** changedMask bit 1: {@link #brightness}. */
    public static final int MASK_BRIGHTNESS = 2;
    /** changedMask bit 2: {@link #ledCount}. */
    public static final int MASK_LED_COUNT = 4;
    /** changedMask bit 3: effect fields ({@code effectType/periodMs/minPercent/maxPercent/tail/curve/gamma}). */
    public static final int MASK_EFFECT = 8;

    public int schemaVersion;
    public boolean on;
    public int brightness;
    public int ledCount;
    public int[] pixels;
    public int effectType;
    public int periodMs;
    public int minPercent;
    public int maxPercent;
    public int tail;
    public int curve;
    public float gamma;
    public int phaseMs;
    public int revision;
    public boolean saved;
    public int changedMask;

    public LedState() {
        schemaVersion = 1;
        ledCount = 72;
        pixels = null;
        gamma = 1.8f;
    }

    public static LedState on(boolean on) {
        LedState s = new LedState();
        s.on = on;
        s.changedMask = MASK_ON;
        return s;
    }

    public static LedState brightness(int percent) {
        LedState s = new LedState();
        s.brightness = percent;
        s.changedMask = MASK_BRIGHTNESS;
        return s;
    }

    public static LedState ledCount(int count) {
        LedState s = new LedState();
        s.ledCount = count;
        s.changedMask = MASK_LED_COUNT;
        return s;
    }

    public static LedState effectStatic() {
        LedState s = new LedState();
        s.effectType = LedContract.EFFECT_STATIC;
        s.changedMask = MASK_EFFECT;
        return s;
    }

    public static LedState effectBreathe(int periodMs, int minPercent, int curve) {
        LedState s = new LedState();
        s.effectType = LedContract.EFFECT_BREATHE;
        s.periodMs = periodMs;
        s.minPercent = minPercent;
        s.maxPercent = 100;
        s.curve = curve;
        s.changedMask = MASK_EFFECT;
        return s;
    }

    public static LedState effectFlow(int periodMs, int tail, float gamma, int curve) {
        LedState s = new LedState();
        s.effectType = LedContract.EFFECT_FLOW;
        s.periodMs = periodMs;
        s.tail = tail;
        s.gamma = gamma;
        s.curve = curve;
        s.changedMask = MASK_EFFECT;
        return s;
    }

    @Override
    public int describeContents() {
        return 0;
    }

    @Override
    public void writeToParcel(Parcel dest, int flags) {
        dest.writeInt(schemaVersion);
        dest.writeByte((byte) (on ? 1 : 0));
        dest.writeInt(brightness);
        dest.writeInt(ledCount);
        dest.writeInt(pixels == null ? 0 : pixels.length);
        if (pixels != null && pixels.length > 0) {
            dest.writeIntArray(pixels);
        }
        dest.writeInt(effectType);
        dest.writeInt(periodMs);
        dest.writeInt(minPercent);
        dest.writeInt(maxPercent);
        dest.writeInt(tail);
        dest.writeInt(curve);
        dest.writeFloat(gamma);
        dest.writeInt(phaseMs);
        dest.writeInt(revision);
        dest.writeByte((byte) (saved ? 1 : 0));
        dest.writeInt(changedMask);
    }

    public static final Creator<LedState> CREATOR = new Creator<LedState>() {
        @Override
        public LedState createFromParcel(Parcel in) {
            LedState s = new LedState();
            s.schemaVersion = in.readInt();
            s.on = in.readByte() != 0;
            s.brightness = in.readInt();
            s.ledCount = in.readInt();
            int pixelCount = in.readInt();
            s.pixels = pixelCount > 0 ? in.createIntArray() : null;
            s.effectType = in.readInt();
            s.periodMs = in.readInt();
            s.minPercent = in.readInt();
            s.maxPercent = in.readInt();
            s.tail = in.readInt();
            s.curve = in.readInt();
            s.gamma = in.readFloat();
            s.phaseMs = in.readInt();
            s.revision = in.readInt();
            s.saved = in.readByte() != 0;
            s.changedMask = in.readInt();
            return s;
        }

        @Override
        public LedState[] newArray(int size) {
            return new LedState[size];
        }
    };
}
