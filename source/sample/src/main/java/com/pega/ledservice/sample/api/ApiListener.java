package com.pega.ledservice.sample.api;

import com.pega.ledservice.aidl.LedState;

/**
 * Outcome callbacks of {@link LedClient}.
 *
 * <p>Every callback is invoked on the main (UI) thread, so implementations may
 * touch views directly and must not block: the client posts the binder thread's
 * event to the main {@code Looper} before calling here.
 */
public interface ApiListener {

    /** The service is bound, registered and ready for calls. */
    void onBound();

    /**
     * The link to the service went away: it disconnected, its binding died, its
     * binder died, or the binding was refused. The client rebinds by itself after
     * a binder death; {@link LedClient#isBound()} is false when this runs.
     */
    void onUnbound();

    /** The board state changed (poll result, set reply, reconnect). */
    void onState(LedState state);

    /**
     * Result of a write or a refresh.
     *
     * @param requestId id returned by the call that is being answered
     * @param code      {@code LedContract.ERROR_*} result code
     * @param message   detail text from the service, may be null or empty
     * @param state     board snapshot that came with the reply, may be null
     */
    void onResult(int requestId, int code, String message, LedState state);

    /**
     * Link state changed.
     *
     * @param transport {@code LedContract.TRANSPORT_*} that the event is about
     * @param status    {@code LedContract.CONN_*} status
     * @param detail    link description, e.g. {@code "BLE 68:EE:8F:92:FA:86 MTU 517"}
     */
    void onConnection(int transport, int status, String detail);

    /**
     * One human-readable line for a log pane: the {@code "→ label (req N)"} request
     * lines, the {@code "→ retry label"} retry, the {@code "→ disconnect()"} line and
     * every {@code "✕ ..."} failure or binding event. The client never prints
     * anything itself, so a caller without a log pane can ignore this callback.
     */
    void onLog(String line);
}
