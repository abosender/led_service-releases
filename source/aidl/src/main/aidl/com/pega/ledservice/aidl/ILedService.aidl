// LED service — control surface for client apps.
// All write calls are asynchronous: they return a requestId and the outcome is
// delivered through ILedCallback.onResult(). Read calls use the service's
// cached snapshot and do not touch the network.
package com.pega.ledservice.aidl;

import com.pega.ledservice.aidl.ILedCallback;
import com.pega.ledservice.aidl.LedState;

interface ILedService {
    /** AIDL interface version. Currently 1. */
    int apiVersion();

    /** Feature bits: FEATURE_BLE, FEATURE_LED_COUNT, FEATURE_PHASE, FEATURE_JSON. */
    int features();

    void registerCallback(ILedCallback cb);
    void unregisterCallback(ILedCallback cb);

    /** Join the board over Wi-Fi. v1 assumes the device is already on the board AP. */
    int connectWifi(String ssid, String password);

    /** Connect over BLE. Empty address = last known device. */
    int connectBle(String address);

    void disconnect();

    /** Human-readable link description, e.g. "BLE 68:EE:8F:92:FA:86 MTU 517". */
    String connectionInfo();

    /** Cached snapshot; immediate, no I/O. */
    LedState getState();

    /** Cached state as the HTTP GET /api/v1/state JSON. */
    String getStateJson();

    /** Cached device info as the HTTP GET /api/v1/info JSON. */
    String getInfoJson();

    /** Asynchronous refresh from the board; result via onResult/onStateChanged. */
    int refresh();

    /** Apply a partial state. Only fields marked in changedMask are sent. */
    int applyState(in LedState patch, int saveMode);

    /**
     * Compatibility layer for existing JSON clients.
     * Accepts {"op":"set","state":{...}} or a bare state body.
     */
    int applyJson(String json);

    /** Set one LED (ARGB, alpha ignored). index must be 0..ledCount-1. */
    int setPixel(int index, int argb, int saveMode);

    /** Replace the whole palette; length must equal ledCount. */
    int setPixels(in int[] pixels, int saveMode);

    /** Set every LED to one colour. */
    int setColor(int argb, int saveMode);

    int setBrightness(int percent, int saveMode);

    int setLedCount(int count, int saveMode);

    int save();

    /**
     * Retries the foreground handshake after the app was granted Bluetooth, so a
     * service that started before the permission (and therefore runs without its
     * notification) can post it without being restarted. Idempotent; declared last
     * so the transaction ids of the calls above stay unchanged.
     */
    void ensureForeground();
}
