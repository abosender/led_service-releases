package com.pega.ledservice.transport;

import org.json.JSONObject;

import java.io.IOException;
import java.util.Objects;

/**
 * {@link LedTransport} over the board's HTTP API v1.
 *
 * The QCS8550 device is already joined to the LED Wi-Fi AP, so requests to
 * {@code 192.168.4.1} route over that interface. This class is the only place the
 * rest of the service touches {@link HttpTransport}; the client stays a thin
 * synchronous HTTP detail (3 s connect / 5 s read, body ≤ 4096 B).
 */
public final class WifiTransport implements LedTransport {

    private final HttpTransport client;
    private final String baseUrl;

    /** Talks to the board's default address, {@link HttpTransport#BASE_URL}. */
    public WifiTransport() {
        this(HttpTransport.BASE_URL);
    }

    /** Talks to {@code baseUrl}, e.g. {@code "http://192.168.4.1"}. */
    public WifiTransport(String baseUrl) {
        this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl");
        this.client = new HttpTransport(baseUrl);
    }

    @Override
    public JSONObject info() throws IOException {
        return client.info();
    }

    @Override
    public JSONObject state() throws IOException {
        return client.state();
    }

    @Override
    public JSONObject update(JSONObject update) throws IOException {
        return client.update(update);
    }

    @Override
    public JSONObject save() throws IOException {
        return client.save();
    }

    /**
     * HTTP is stateless: there is no session to lose. Reachability is reported by
     * the calls themselves, so this is always true and a failed request is what
     * turns the status line red.
     */
    @Override
    public boolean isConnected() {
        return true;
    }

    @Override
    public String describe() {
        return "Wi-Fi " + baseUrl;
    }

    @Override
    public void close() {
        // Nothing to release: every request opens and closes its own connection.
    }
}
