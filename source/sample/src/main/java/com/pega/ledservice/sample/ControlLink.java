package com.pega.ledservice.sample;

import com.pega.ledservice.aidl.LedState;

/**
 * One selectable way to reach the lightbox, with the same calls and the same
 * {@link Listener} answers in all three.
 *
 * <p>The sample offers three implementations: {@code aidl/AidlLink} talks to the
 * LED Service app, {@code wifi/WifiLink} and {@code ble/BleLink} talk to the board
 * directly. The screen only ever holds this type, so switching mode is swapping
 * one object — no widget code knows which link is underneath.
 *
 * <p>Every callback is delivered on the main thread, so a listener may write the
 * widgets directly. Transport calls never run there: the direct links own the
 * thread that blocks on HTTP or GATT.
 */
public interface ControlLink {

    /** AIDL mode: bind to the service and register the callback. Direct links: nothing to bind. */
    void bindOrConnect();

    /** Releases everything this link holds; the instance is dead afterwards. */
    void shutdown();

    /** Joins the board over Wi-Fi. Ignored (and reported) by the BLE link. */
    void connectWifi(String ssid, String password);

    /** Joins the board over BLE; an empty address means "the last/strongest lightbox". */
    void connectBle(String address);

    /** Drops the board link, keeping the object usable for another connect. */
    void disconnect();

    /** Live link description, e.g. {@code "BLE A4:CF:… · MTU 517"}; empty when unlinked. */
    String connectionInfo();

    /** Last known {@code GET /api/v1/state} document, or empty before the first read. */
    String getStateJson();

    /** Last known {@code GET /api/v1/info} document, or empty before the first read. */
    String getInfoJson();

    /**
     * Applies one API v1 request body: {@code {"op":"set","state":{…}}} or a bare
     * state body such as {@code {"brightness":60,"save":"auto"}}.
     *
     * @return the status code the call already knows, or a negative value when it
     *         never left; the definitive answer always arrives in
     *         {@link Listener#onResult}
     */
    int applyJson(String json);

    /** Re-reads the board state; the answer arrives through the listener. */
    int refresh();

    /** Everything a screen needs to know, always on the main thread. */
    interface Listener {

        /** New board snapshot (state poll, callback or write reply). */
        void onState(LedState state);

        /** Outcome of a write or refresh; {@code code} is a {@code LedContract.ERROR_*}. */
        void onResult(int code, String message, LedState state);

        /** Link status change; {@code transport} is a {@code LedContract.TRANSPORT_*}. */
        void onConnection(int transport, int status, String detail);

        /** One diagnostic line for the screen's log pane. */
        void onLog(String line);
    }
}
