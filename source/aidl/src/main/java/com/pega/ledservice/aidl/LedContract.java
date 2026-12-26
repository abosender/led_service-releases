package com.pega.ledservice.aidl;

/** Protocol constants shared by the service, the sample and external clients. */
public final class LedContract {

    private LedContract() {
    }

    /** AIDL interface version returned by {@code ILedService.apiVersion()}. */
    public static final int API_VERSION = 1;
    /** Current {@link LedState#schemaVersion}. */
    public static final int SCHEMA_VERSION = 1;

    // effectType
    public static final int EFFECT_STATIC = 0;
    public static final int EFFECT_BREATHE = 1;
    public static final int EFFECT_FLOW = 2;

    // curve
    public static final int CURVE_LINEAR = 0;
    public static final int CURVE_EASE_IN = 1;
    public static final int CURVE_EASE_OUT = 2;
    public static final int CURVE_EASE_IN_OUT = 3;
    public static final int CURVE_COSINE = 4;

    // saveMode
    public static final int SAVE_AUTO = 0;
    public static final int SAVE_NOW = 1;
    public static final int SAVE_NONE = 2;

    // transport
    public static final int TRANSPORT_NONE = 0;
    public static final int TRANSPORT_WIFI = 1;
    public static final int TRANSPORT_BLE = 2;

    // connection status
    public static final int CONN_DISCONNECTED = 0;
    public static final int CONN_CONNECTING = 1;
    public static final int CONN_CONNECTED = 2;
    public static final int CONN_ERROR = 3;

    // result / error codes
    public static final int ERROR_OK = 0;
    public static final int ERROR_INVALID_ARGUMENT = 1;
    public static final int ERROR_NOT_CONNECTED = 2;
    public static final int ERROR_TIMEOUT = 3;
    public static final int ERROR_STORAGE = 4;
    public static final int ERROR_PROTOCOL = 5;
    public static final int ERROR_PERMISSION = 6;
    public static final int ERROR_INTERNAL = 7;

    // feature bits
    public static final int FEATURE_BLE = 1;
    public static final int FEATURE_LED_COUNT = 2;
    public static final int FEATURE_PHASE = 4;
    public static final int FEATURE_JSON = 8;

    // binding contract
    public static final String PERMISSION_CONTROL = "com.pega.ledservice.permission.CONTROL";
    public static final String ACTION_BIND = "com.pega.ledservice.BIND";
    public static final String SERVICE_PACKAGE = "com.pega.ledservice";
}
