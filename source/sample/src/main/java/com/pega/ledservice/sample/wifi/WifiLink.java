package com.pega.ledservice.sample.wifi;

import android.content.Context;

import com.pega.ledservice.aidl.LedContract;
import com.pega.ledservice.sample.ControlLink;
import com.pega.ledservice.sample.direct.DirectLink;
import com.pega.ledservice.transport.LedTransport;
import com.pega.ledservice.transport.WifiTransport;

/**
 * {@link ControlLink} mode "Wi-Fi direct": the sample app posts to the board's
 * HTTP API itself, {@code http://192.168.4.1}.
 *
 * <p>The phone must already be joined to the board's own access point — an app
 * cannot pick a Wi-Fi network silently, so the SSID and password only end up in
 * the log line. {@link WifiTransport} is stateless, so "connect" is just the first
 * {@code GET /api/v1/info} that proves the board answers.
 */
public final class WifiLink extends DirectLink {

    public WifiLink(Context context, Listener listener) {
        super(context, listener);
    }

    @Override
    protected int transportId() {
        return LedContract.TRANSPORT_WIFI;
    }

    @Override
    protected LedTransport open() {
        return new WifiTransport();
    }

    @Override
    public void connectWifi(String ssid, String password) {
        // The password is not used: the phone joins the board's AP in Settings.
        log("Wi-Fi direct · join " + ssid + " first");
        connect("Checking board " + ssid);
    }

    @Override
    public void connectBle(String address) {
        unsupported("connectBle");
    }
}
