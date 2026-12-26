package com.pega.ledservice.sample.aidl;

import android.content.Context;

import com.pega.ledservice.aidl.LedContract;
import com.pega.ledservice.aidl.LedState;
import com.pega.ledservice.sample.ControlLink;
import com.pega.ledservice.sample.api.ApiListener;
import com.pega.ledservice.sample.api.LedClient;

/**
 * {@link ControlLink} mode "AIDL": everything goes through the LED Service app.
 *
 * <p>This is the smallest possible adapter: {@link LedClient} already binds,
 * retries on TIMEOUT, rebinds after a binder death and delivers its callbacks on
 * the main thread, so this class only drops the request id and the
 * bound/unbound pair that {@link ControlLink} does not need, and turns the
 * service's link description into an {@code onConnection} call.
 */
public final class AidlLink implements ControlLink {

    private final LedClient client;
    private final Listener listener;

    public AidlLink(Context context, Listener listener) {
        this.listener = listener;
        this.client = new LedClient(context, new ApiListener() {
            @Override
            public void onBound() {
                reportLink();
            }

            @Override
            public void onUnbound() {
                listener.onConnection(LedContract.TRANSPORT_NONE,
                        LedContract.CONN_DISCONNECTED, "service unbound");
                listener.onLog("✕ service unbound");
            }

            @Override
            public void onState(LedState state) {
                listener.onState(state);
            }

            @Override
            public void onResult(int requestId, int code, String message, LedState state) {
                listener.onResult(code, message, state);
            }

            @Override
            public void onConnection(int transport, int status, String detail) {
                listener.onConnection(transport, status, detail);
            }

            @Override
            public void onLog(String line) {
                listener.onLog(line);
            }
        });
    }

    @Override
    public void bindOrConnect() {
        if (!client.bind()) {
            listener.onLog("✕ LED Service app not installed");
            listener.onConnection(LedContract.TRANSPORT_NONE,
                    LedContract.CONN_ERROR, "LED Service app not installed");
        }
    }

    @Override
    public void shutdown() {
        client.close();
    }

    @Override
    public void connectWifi(String ssid, String password) {
        client.connectWifi(ssid, password);
    }

    @Override
    public void connectBle(String address) {
        client.connectBle(address);
    }

    @Override
    public void disconnect() {
        client.disconnect();
    }

    @Override
    public String connectionInfo() {
        String info = client.connectionInfo();
        return info == null ? "" : info;
    }

    /** False while the service binder is not held (service dead or never bound). */
    public boolean isBound() {
        return client.isBound();
    }

    @Override
    public String getStateJson() {
        String json = client.getStateJson();
        return json == null ? "" : json;
    }

    @Override
    public String getInfoJson() {
        String json = client.getInfoJson();
        return json == null ? "" : json;
    }

    /** Raw body to the service, which validates it exactly as it does for its own setters. */
    @Override
    public int applyJson(String json) {
        return client.applyJson(json);
    }

    @Override
    public int refresh() {
        return client.refresh();
    }

    /**
     * The service is bound: report the link it already holds, so a board that was
     * connected before this screen started still lights up the right pill.
     */
    private void reportLink() {
        String info = connectionInfo();
        int transport = LedContract.TRANSPORT_NONE;
        if (info.startsWith("Wi-Fi")) {
            transport = LedContract.TRANSPORT_WIFI;
        } else if (info.startsWith("BLE")) {
            transport = LedContract.TRANSPORT_BLE;
        }
        int status = LedContract.CONN_DISCONNECTED;
        if (info.contains("Connected")) {
            status = LedContract.CONN_CONNECTED;
        } else if (info.contains("Connecting")) {
            status = LedContract.CONN_CONNECTING;
        } else if (info.contains("Error")) {
            status = LedContract.CONN_ERROR;
        }
        listener.onLog("link " + info);
        listener.onConnection(transport, status, "");
    }
}
