package com.pega.ledservice.sample.ble;

import android.content.Context;

import com.pega.ledservice.aidl.LedContract;
import com.pega.ledservice.sample.ControlLink;
import com.pega.ledservice.sample.direct.DirectLink;
import com.pega.ledservice.transport.BlePermissions;
import com.pega.ledservice.transport.BleTransport;
import com.pega.ledservice.transport.LedTransport;

import java.io.IOException;

/**
 * {@link ControlLink} mode "BLE direct": the sample app drives the GATT link
 * itself, scanning, pairing and negotiating MTU 517 before the first request.
 *
 * <p>{@link BleTransport} needs BLUETOOTH_SCAN / BLUETOOTH_CONNECT (location on
 * API 30 and below). Only an Activity can ask for those, so the screen calls
 * {@link #missingPermissions()} first and hands the request to the system; this
 * class never shows a dialog and never runs on the main thread.
 */
public final class BleLink extends DirectLink {

    /** Wait before the single retry when the stack is still closing another link. */
    private static final long BUSY_RETRY_MS = 800L;

    public BleLink(Context context, Listener listener) {
        super(context, listener);
    }

    @Override
    protected int transportId() {
        return LedContract.TRANSPORT_BLE;
    }

    /**
     * One connect, plus one retry 800 ms later. A service link that was just torn
     * down (AIDL → BLE direct) can still hold the single central slot, and the stack
     * answers 133 until it has finished closing; the second attempt is the fix, so
     * there is exactly one retry and never more.
     */
    @Override
    protected LedTransport open() throws IOException {
        try {
            return connectOnce();
        } catch (IOException | RuntimeException first) {
            log("BLE direct · retrying after busy · " + first.getMessage());
            sleep();
            return connectOnce();
        }
    }

    /** A fresh transport per attempt: a half-open GATT cannot be reused. */
    private BleTransport connectOnce() throws IOException {
        BleTransport ble = new BleTransport(context, this::log);
        try {
            ble.connect();
            return ble;
        } catch (IOException | RuntimeException error) {
            ble.close();
            throw error;
        }
    }

    /** Blocks the worker thread, never the main one. */
    private static void sleep() {
        try {
            Thread.sleep(BUSY_RETRY_MS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Runtime permissions still missing; the Activity must request these. */
    public String[] missingPermissions() {
        return BlePermissions.missing(context);
    }

    @Override
    public void connectWifi(String ssid, String password) {
        unsupported("connectWifi");
    }

    @Override
    public void connectBle(String address) {
        if (address != null && !address.isEmpty()) {
            // BleTransport scans by service UUID and keeps the strongest lightbox.
            log("BLE direct · scanning by service UUID, address hint " + address);
        }
        connect("Scanning for the lightbox");
    }
}
