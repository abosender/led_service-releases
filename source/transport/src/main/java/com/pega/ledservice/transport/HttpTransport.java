package com.pega.ledservice.transport;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Minimal synchronous client for the LED HTTP API v1.
 *
 * The QCS8550 device is already joined to the LED Wi-Fi AP, so requests to
 * 192.168.4.1 are routed over that interface. Calls are serialized with a lock and
 * must be invoked off the main thread (the service uses one executor).
 *
 * This is an implementation detail of {@link WifiTransport}: application code
 * talks to {@link LedTransport} so the Wi-Fi and BLE links stay
 * interchangeable. Nothing else should hold a client instance.
 */
public final class HttpTransport {
    public static final String BASE_URL = "http://192.168.4.1";
    private static final int CONNECT_TIMEOUT_MS = 3000;
    private static final int READ_TIMEOUT_MS = 5000;
    private static final int MAX_BODY_BYTES = 4096;

    private final Object lock = new Object();
    private final String baseUrl;

    /** Talks to {@link #BASE_URL}. */
    public HttpTransport() {
        this(BASE_URL);
    }

    /** Talks to {@code baseUrl}, e.g. {@code "http://192.168.4.1"}. */
    public HttpTransport(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public JSONObject info() throws IOException {
        return request("GET", "/api/v1/info", null);
    }

    public JSONObject state() throws IOException {
        return request("GET", "/api/v1/state", null);
    }

    public JSONObject update(JSONObject body) throws IOException {
        return request("POST", "/api/v1/state", body);
    }

    public JSONObject save() throws IOException {
        return request("POST", "/api/v1/save", new JSONObject());
    }

    private JSONObject request(String method, String path, JSONObject body) throws IOException {
        synchronized (lock) {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL(baseUrl + path).openConnection();
                connection.setRequestMethod(method);
                connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
                connection.setReadTimeout(READ_TIMEOUT_MS);
                connection.setInstanceFollowRedirects(false);
                connection.setUseCaches(false);
                connection.setRequestProperty("Accept", "application/json");

                if (body != null) {
                    byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                    if (bytes.length > MAX_BODY_BYTES) {
                        throw new IOException("Request body exceeds " + MAX_BODY_BYTES + " bytes");
                    }
                    connection.setDoOutput(true);
                    connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    connection.setFixedLengthStreamingMode(bytes.length);
                    try (OutputStream out = connection.getOutputStream()) {
                        out.write(bytes);
                    }
                }

                int status = connection.getResponseCode();
                InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
                String text = readAll(stream);

                JSONObject json;
                try {
                    json = new JSONObject(text);
                } catch (JSONException e) {
                    throw new IOException("Non-JSON response (HTTP " + status
                            + "); check that the LED Wi-Fi is connected", e);
                }

                if (status != 200) {
                    throw new HttpException(status, json);
                }
                return json;
            } finally {
                if (connection != null) {
                    connection.disconnect();
                }
            }
        }
    }

    private static String readAll(InputStream stream) throws IOException {
        if (stream == null) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        try (BufferedReader reader =
                     new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                builder.append(line);
            }
        }
        return builder.toString();
    }
}
