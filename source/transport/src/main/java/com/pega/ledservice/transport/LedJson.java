package com.pega.ledservice.transport;

import android.graphics.Color;

import com.pega.ledservice.aidl.LedContract;
import com.pega.ledservice.aidl.LedState;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Maps {@link LedState} to and from the board's API v1 documents
 * ({@code POST /api/v1/state}, {@code GET /api/v1/state}).
 *
 * Ranges here mirror the firmware's own validation, so a bad value is rejected
 * by the service instead of costing a round trip.
 */
public final class LedJson {

    /** Physical maximum of the customer build ({@code light::kCount}). */
    public static final int MAX_LEDS = 72;
    public static final int MIN_PERIOD_MS = 500;
    public static final int MAX_PERIOD_MS = 60000;
    public static final double MIN_GAMMA = 0.5;
    public static final double MAX_GAMMA = 3.0;

    private static final String[] CURVES = {"linear", "easeIn", "easeOut", "easeInOut", "cosine"};

    private LedJson() {
    }

    // ---------------------------------------------------------------- builders

    /** Body for {@code POST /api/v1/state}; only the fields set in {@code changedMask} are sent. */
    public static JSONObject stateBody(LedState patch, int saveMode) throws JSONException {
        JSONObject body = new JSONObject();
        if (patch != null) {
            int mask = patch.changedMask;
            if ((mask & LedState.MASK_ON) != 0) {
                body.put("on", patch.on);
            }
            if ((mask & LedState.MASK_BRIGHTNESS) != 0) {
                body.put("brightness", patch.brightness);
            }
            if ((mask & LedState.MASK_LED_COUNT) != 0) {
                body.put("ledCount", patch.ledCount);
            }
            if ((mask & LedState.MASK_EFFECT) != 0) {
                body.put("effect", effectBody(patch));
            }
        }
        body.put("save", saveName(saveMode));
        return body;
    }

    /** One-LED body: {@code {"pixels":[{"index":i,"color":"#RRGGBB"}],"save":...}}. */
    public static JSONObject pixelBody(int index, int argb, int saveMode) throws JSONException {
        JSONObject pixel = new JSONObject().put("index", index).put("color", colorHex(argb));
        return new JSONObject()
                .put("pixels", new JSONArray().put(pixel))
                .put("save", saveName(saveMode));
    }

    /** Whole-palette body; entry {@code i} gets {@code pixels[i]} at index {@code i}. */
    public static JSONObject pixelsBody(int[] pixels, int saveMode) throws JSONException {
        JSONArray array = new JSONArray();
        for (int i = 0; i < pixels.length; i++) {
            array.put(new JSONObject().put("index", i).put("color", colorHex(pixels[i])));
        }
        return new JSONObject().put("pixels", array).put("save", saveName(saveMode));
    }

    /** Every active LED to one colour. */
    public static JSONObject colorBody(int argb, int saveMode) throws JSONException {
        return new JSONObject().put("color", colorHex(argb)).put("save", saveName(saveMode));
    }

    public static JSONObject brightnessBody(int percent, int saveMode) throws JSONException {
        return new JSONObject().put("brightness", percent).put("save", saveName(saveMode));
    }

    public static JSONObject ledCountBody(int count, int saveMode) throws JSONException {
        return new JSONObject().put("ledCount", count).put("save", saveName(saveMode));
    }

    private static JSONObject effectBody(LedState state) throws JSONException {
        JSONObject effect = new JSONObject().put("type", effectName(state.effectType));
        if (state.effectType == LedContract.EFFECT_STATIC) {
            return effect;
        }
        effect.put("periodMs", state.periodMs).put("curve", curveName(state.curve));
        if (state.effectType == LedContract.EFFECT_BREATHE) {
            effect.put("minPercent", state.minPercent).put("maxPercent", state.maxPercent);
        } else {
            effect.put("tail", state.tail).put("gamma", roundGamma(state.gamma));
        }
        return effect;
    }

    /** State document rebuilt from a snapshot; used when no raw reply is at hand. */
    public static String stateJson(LedState state) throws JSONException {
        JSONObject body = new JSONObject()
                .put("on", state.on)
                .put("brightness", state.brightness)
                .put("ledCount", state.ledCount)
                .put("revision", state.revision)
                .put("saved", state.saved);
        if (state.pixels != null) {
            JSONArray array = new JSONArray();
            for (int i = 0; i < state.pixels.length; i++) {
                array.put(new JSONObject().put("index", i).put("color", colorHex(state.pixels[i])));
            }
            body.put("pixels", array);
        }
        JSONObject effect = new JSONObject().put("type", effectName(state.effectType));
        if (state.effectType != LedContract.EFFECT_STATIC) {
            effect.put("periodMs", state.periodMs)
                    .put("curve", curveName(state.curve))
                    .put("phaseMs", state.phaseMs);
            if (state.effectType == LedContract.EFFECT_BREATHE) {
                effect.put("minPercent", state.minPercent).put("maxPercent", state.maxPercent);
            } else {
                effect.put("tail", state.tail).put("gamma", roundGamma(state.gamma));
            }
        }
        body.put("effect", effect);
        return body.toString();
    }

    // ---------------------------------------------------------------- parsing

    /** Parses a state document; missing fields keep the {@link LedState} defaults. */
    public static LedState parseState(String json) {
        LedState state = new LedState();
        state.schemaVersion = LedContract.SCHEMA_VERSION;
        if (json == null || json.trim().isEmpty()) {
            return state;
        }
        try {
            apply(new JSONObject(json), state);
        } catch (JSONException ignored) {
            // Keep the defaults; callers treat an unparsable reply as empty.
        }
        return state;
    }

    private static void apply(JSONObject body, LedState state) {
        state.on = body.optBoolean("on", state.on);
        state.brightness = clamp(body.optInt("brightness", state.brightness), 0, 100);
        state.ledCount = clamp(body.optInt("ledCount", state.ledCount), 1, MAX_LEDS);
        state.revision = body.optInt("revision", state.revision);
        state.saved = body.optBoolean("saved", state.saved);

        JSONArray pixels = body.optJSONArray("pixels");
        if (pixels != null && pixels.length() > 0) {
            int[] colors = new int[state.ledCount];
            for (int i = 0; i < colors.length; i++) {
                colors[i] = 0xFF000000;
            }
            for (int i = 0; i < pixels.length(); i++) {
                JSONObject pixel = pixels.optJSONObject(i);
                if (pixel == null) {
                    continue;
                }
                int index = pixel.optInt("index", -1);
                if (index < 0 || index >= colors.length) {
                    continue;
                }
                Integer color = parseColor(pixel.optString("color", ""));
                if (color != null) {
                    colors[index] = 0xFF000000 | color;
                }
            }
            state.pixels = colors;
        }

        JSONObject effect = body.optJSONObject("effect");
        if (effect != null) {
            state.effectType = effectType(effect.optString("type", effectName(state.effectType)));
            state.periodMs = clamp(effect.optInt("periodMs", state.periodMs),
                    MIN_PERIOD_MS, MAX_PERIOD_MS);
            state.minPercent = clamp(effect.optInt("minPercent", state.minPercent), 0, 100);
            state.maxPercent = clamp(effect.optInt("maxPercent", state.maxPercent), 0, 100);
            state.tail = clamp(effect.optInt("tail", state.tail), 1, Math.max(1, state.ledCount));
            state.curve = curveIndex(effect.optString("curve", curveName(state.curve)));
            state.gamma = (float) clamp(effect.optDouble("gamma", state.gamma), MIN_GAMMA, MAX_GAMMA);
            state.phaseMs = Math.max(0, effect.optInt("phaseMs", state.phaseMs));
        }
    }

    // ---------------------------------------------------------------- validation

    /**
     * Applies the firmware's checkable rules to a request body.
     *
     * @param body     state document from {@code applyJson} or a built setter body
     * @param ledCount active LED count, used for {@code pixels} and {@code tail} bounds
     * @return a firmware-style error message, or {@code null} when the body is acceptable
     */
    public static String validate(JSONObject body, int ledCount) {
        if (body == null) {
            return "request body is empty";
        }
        int count = clamp(ledCount, 1, MAX_LEDS);
        String save = body.optString("save", "");
        if (!save.isEmpty() && !"auto".equals(save) && !"now".equals(save) && !"none".equals(save)) {
            return "save must be one of auto, now, none";
        }
        Object on = body.opt("on");
        if (on != null && !(on instanceof Boolean)) {
            return "on must be a boolean";
        }
        if (body.has("brightness") && !isInteger(body.opt("brightness"), 0, 100)) {
            return "brightness must be an integer in 0..100";
        }
        boolean hasPixels = body.has("pixels");
        boolean hasColor = body.has("color");
        if (hasPixels && hasColor) {
            return "color and pixels are mutually exclusive";
        }
        if (hasPixels && body.has("ledCount")) {
            return "ledCount and pixels are mutually exclusive";
        }
        if (body.has("ledCount") && !isInteger(body.opt("ledCount"), 1, MAX_LEDS)) {
            return "ledCount must be an integer in 1..72";
        }
        if (hasColor && parseColor(body.optString("color", "")) == null) {
            return "color must be #RRGGBB";
        }
        if (hasPixels) {
            JSONArray pixels = body.optJSONArray("pixels");
            if (pixels == null || pixels.length() < 1 || pixels.length() > count) {
                return "pixels must contain 1.." + count + " entries";
            }
            boolean[] seen = new boolean[count];
            for (int i = 0; i < pixels.length(); i++) {
                JSONObject pixel = pixels.optJSONObject(i);
                if (pixel == null) {
                    return "pixels entries must be objects";
                }
                if (!isInteger(pixel.opt("index"), 0, count - 1)) {
                    return "pixel index must be an integer in 0.." + (count - 1);
                }
                int index = pixel.optInt("index", -1);
                if (seen[index]) {
                    return "pixel index " + index + " is duplicated";
                }
                seen[index] = true;
                if (parseColor(pixel.optString("color", "")) == null) {
                    return "color must be #RRGGBB";
                }
            }
        }
        if (body.has("effect")) {
            JSONObject effect = body.optJSONObject("effect");
            if (effect == null) {
                return "effect must be an object";
            }
            String type = effect.optString("type", "");
            if (!"static".equals(type) && !"breathe".equals(type) && !"flow".equals(type)) {
                return "effect.type must be static, breathe or flow";
            }
            if (effect.has("periodMs")
                    && !isInteger(effect.opt("periodMs"), MIN_PERIOD_MS, MAX_PERIOD_MS)) {
                return "periodMs must be an integer in 500..60000";
            }
            if (effect.has("curve") && curveIndex(effect.optString("curve", "")) < 0) {
                return "curve must be linear, easeIn, easeOut, easeInOut or cosine";
            }
            if (effect.has("minPercent") && !isInteger(effect.opt("minPercent"), 0, 100)) {
                return "minPercent must be an integer in 0..100";
            }
            if (effect.has("maxPercent") && !isInteger(effect.opt("maxPercent"), 0, 100)) {
                return "maxPercent must be an integer in 0..100";
            }
            if (effect.has("minPercent") && effect.has("maxPercent")
                    && effect.optInt("maxPercent", 100) < effect.optInt("minPercent", 0)) {
                return "maxPercent must be >= minPercent";
            }
            if (effect.has("tail") && !isInteger(effect.opt("tail"), 1, count)) {
                return "tail must be an integer in 1.." + count;
            }
            if (effect.has("gamma")) {
                Object gamma = effect.opt("gamma");
                if (!(gamma instanceof Number)
                        || ((Number) gamma).doubleValue() < MIN_GAMMA
                        || ((Number) gamma).doubleValue() > MAX_GAMMA) {
                    return "gamma must be a number in 0.5..3.0";
                }
            }
        }
        return null;
    }

    private static boolean isInteger(Object value, int min, int max) {
        if (!(value instanceof Number)) {
            return false;
        }
        double number = ((Number) value).doubleValue();
        return number == Math.rint(number) && number >= min && number <= max;
    }

    // ---------------------------------------------------------------- names

    public static String saveName(int saveMode) {
        switch (saveMode) {
            case LedContract.SAVE_NOW:
                return "now";
            case LedContract.SAVE_NONE:
                return "none";
            case LedContract.SAVE_AUTO:
            default:
                return "auto";
        }
    }

    public static String curveName(int curve) {
        return curve >= 0 && curve < CURVES.length ? CURVES[curve] : CURVES[0];
    }

    public static int curveIndex(String name) {
        for (int i = 0; i < CURVES.length; i++) {
            if (CURVES[i].equals(name)) {
                return i;
            }
        }
        return -1;
    }

    public static String effectName(int effectType) {
        switch (effectType) {
            case LedContract.EFFECT_BREATHE:
                return "breathe";
            case LedContract.EFFECT_FLOW:
                return "flow";
            case LedContract.EFFECT_STATIC:
            default:
                return "static";
        }
    }

    private static int effectType(String name) {
        if ("breathe".equals(name)) {
            return LedContract.EFFECT_BREATHE;
        }
        if ("flow".equals(name)) {
            return LedContract.EFFECT_FLOW;
        }
        return LedContract.EFFECT_STATIC;
    }

    /** {@code #RRGGBB}; alpha is not part of the protocol. */
    public static String colorHex(int argb) {
        return String.format("#%06X", argb & 0xFFFFFF);
    }

    /** RGB of a firmware colour string, or null when it is not {@code #RRGGBB}. */
    private static Integer parseColor(String value) {
        if (value == null || !value.matches("#[0-9a-fA-F]{6}")) {
            return null;
        }
        try {
            return Color.parseColor(value) & 0xFFFFFF;
        } catch (IllegalArgumentException error) {
            return null;
        }
    }

    /** Gamma travels in 0.1 steps (the app's own resolution), so JSON stays round. */
    private static double roundGamma(float gamma) {
        return Math.round(gamma * 10.0) / 10.0;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }
}
