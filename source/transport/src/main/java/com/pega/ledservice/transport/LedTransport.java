package com.pega.ledservice.transport;

import org.json.JSONObject;

import java.io.Closeable;
import java.io.IOException;

/**
 * One control link to the lightbox, independent of how the bytes travel.
 *
 * Both links speak the same API v1 documents: {@link #info()} is
 * {@code GET /api/v1/info} / {@code {"op":"info"}} and everything else is the
 * {@code /api/v1/state} shape. That is why the service holds a single reference and
 * swaps it when the user picks another link; no call site cares which one it is.
 *
 * Implementations are synchronous and serialise their own requests, so every
 * method must be called off the main thread (the service uses one executor).
 * Failures surface as {@link HttpException} (Wi-Fi, non-200 with a JSON
 * body), {@link BleTransport.BleException} (BLE, same envelope over GATT) or a
 * plain {@link IOException} for transport, framing and timeout problems.
 */
public interface LedTransport extends Closeable {

    /** Board identity and capabilities ({@code deviceId}, {@code firmwareVersion}, {@code effects}). */
    JSONObject info() throws IOException;

    /** Full light and save state ({@code on}, {@code brightness}, {@code pixels}, {@code effect}, ...). */
    JSONObject state() throws IOException;

    /** Applies a partial state document and returns the resulting state. */
    JSONObject update(JSONObject update) throws IOException;

    /** Persists the current state and returns it. */
    JSONObject save() throws IOException;

    /** True while this link can carry a request. */
    boolean isConnected();

    /** Short label for the status line, e.g. {@code "Wi-Fi http://192.168.4.1"} or {@code "BLE A4:CF:... · MTU 517"}. */
    String describe();

    /** Releases the session. Idempotent; stateless links do nothing. */
    @Override
    void close();
}
