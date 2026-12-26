package com.pega.ledservice;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteCallbackList;
import android.util.Log;

import com.pega.ledservice.aidl.ILedCallback;
import com.pega.ledservice.aidl.ILedService;
import com.pega.ledservice.aidl.LedContract;
import com.pega.ledservice.aidl.LedState;
import com.pega.ledservice.transport.BleTransport;
import com.pega.ledservice.transport.HttpException;
import com.pega.ledservice.transport.LedJson;
import com.pega.ledservice.transport.LedTransport;
import com.pega.ledservice.transport.WifiTransport;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Foreground bound service that owns the one control link to the lightbox.
 *
 * <p>Binder threads only enqueue work and read the cache; every transport call
 * runs on the single worker thread, so requests reach the board in call order.
 */
public class LedService extends Service {

    private static final String TAG = "LedService";

    /** Starts the service from {@link BootReceiver}. */
    public static final String ACTION_BOOT = "com.pega.ledservice.BOOT";
    public static final String PREFS = "led_service";
    public static final String KEY_LAST_TRANSPORT = "last_transport";

    private static final String CHANNEL_ID = "led_service";
    private static final int NOTIFICATION_ID = 1;
    private static final long POLL_INTERVAL_MS = 1500;

    private final ExecutorService worker = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "led-service");
        thread.setDaemon(true);
        return thread;
    });
    private final Handler main = new Handler(Looper.getMainLooper());
    private final RemoteCallbackList<ILedCallback> callbacks = new RemoteCallbackList<>();
    private final AtomicInteger registered = new AtomicInteger();
    private final AtomicInteger requestIds = new AtomicInteger();
    /**
     * Bumped by every connect/disconnect request. {@link #worker} is single-threaded,
     * so a tap that arrives while an attempt blocks waits in the queue; a queued
     * attempt whose generation is stale is superseded and must not run.
     */
    private final AtomicInteger connectGeneration = new AtomicInteger();

    // Cache: written on the worker, read by any binder thread.
    private volatile LedState cachedState = new LedState();
    private volatile String stateJson = "{}";
    private volatile String infoJson = "{}";
    private volatile int transport = LedContract.TRANSPORT_NONE;
    private volatile int connStatus = LedContract.CONN_DISCONNECTED;
    private volatile String connDetail = "Not connected";
    /** {@code describe()} of the live link, kept here so binder reads stay cache-only. */
    private volatile String linkLabel = "";

    /** The live link; assigned and closed on the worker only. */
    private volatile LedTransport link;
    private volatile boolean destroyed;
    /** True once the typed {@code startForeground} handshake was accepted. */
    private volatile boolean foreground;
    /** True while the handshake is refused, so the deferral is logged once. */
    private volatile boolean foregroundDeferred;

    private final Runnable poller = new Runnable() {
        @Override
        public void run() {
            if (destroyed || registered.get() <= 0) {
                return;
            }
            if (connStatus == LedContract.CONN_CONNECTED) {
                worker.execute(LedService.this::poll);
            }
            schedulePoll();
        }
    };

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        ensureForeground();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Every start is a chance the permission landed since the last attempt: a
        // BOOT start, the settings screen's Start button, an ensureForeground() call.
        ensureForeground();
        if (intent != null && ACTION_BOOT.equals(intent.getAction())) {
            restoreAfterBoot();
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        if (checkCallingOrSelfPermission(LedContract.PERMISSION_CONTROL)
                != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "bind refused: " + LedContract.PERMISSION_CONTROL + " not granted");
            return null;
        }
        // A client binding is the first moment a fresh install can carry a
        // connectedDevice foreground service: retry the handshake here.
        ensureForeground();
        return binder;
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        main.removeCallbacks(poller);
        try {
            worker.execute(this::closeLink);
        } catch (RuntimeException ignored) {
            // Executor already shutting down.
        }
        worker.shutdown();
        callbacks.kill();
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    // ---------------------------------------------------------------- binder

    private final ILedService.Stub binder = new ILedService.Stub() {

        @Override
        public int apiVersion() {
            return LedContract.API_VERSION;
        }

        @Override
        public int features() {
            return LedContract.FEATURE_BLE | LedContract.FEATURE_LED_COUNT
                    | LedContract.FEATURE_PHASE | LedContract.FEATURE_JSON;
        }

        @Override
        public void ensureForeground() {
            // Client thread: the handshake belongs on the main thread, like onCreate.
            main.post(LedService.this::ensureForeground);
        }

        @Override
        public void registerCallback(ILedCallback callback) {
            if (callback == null) {
                return;
            }
            callbacks.register(callback);
            if (registered.incrementAndGet() == 1) {
                schedulePoll();
            }
        }

        @Override
        public void unregisterCallback(ILedCallback callback) {
            if (callback != null && callbacks.unregister(callback)) {
                if (registered.decrementAndGet() <= 0) {
                    registered.set(0);
                }
            }
        }

        @Override
        public int connectWifi(String ssid, String password) {
            int generation = connectGeneration.incrementAndGet();
            return submit(requestId -> connectWifiTask(requestId, ssid, generation));
        }

        @Override
        public int connectBle(String address) {
            int generation = connectGeneration.incrementAndGet();
            return submit(requestId -> connectBleTask(requestId, address, generation));
        }

        @Override
        public void disconnect() {
            // The bump alone invalidates a connect that is still queued or blocking;
            // this task opens no link, so it needs no guard of its own.
            connectGeneration.incrementAndGet();
            submit(requestId -> {
                closeLink();
                rememberTransport(LedContract.TRANSPORT_NONE);
                setConnection(LedContract.TRANSPORT_NONE, LedContract.CONN_DISCONNECTED, "Disconnected");
            });
        }

        @Override
        public String connectionInfo() {
            return LedService.this.connectionInfo();
        }

        @Override
        public LedState getState() {
            return cachedState;
        }

        @Override
        public String getStateJson() {
            return stateJson;
        }

        @Override
        public String getInfoJson() {
            return infoJson;
        }

        @Override
        public int refresh() {
            return submit(LedService.this::refreshTask);
        }

        @Override
        public int applyState(LedState patch, int saveMode) {
            return submit(requestId -> {
                JSONObject body = LedJson.stateBody(patch, saveMode);
                String invalid = LedJson.validate(body, cachedState.ledCount);
                if (invalid != null) {
                    deliverResult(requestId, LedContract.ERROR_INVALID_ARGUMENT, invalid, cachedState);
                    return;
                }
                writeTask(requestId, body);
            });
        }

        @Override
        public int applyJson(String json) {
            return submit(requestId -> applyJsonTask(requestId, json));
        }

        @Override
        public int setPixel(int index, int argb, int saveMode) {
            return submit(requestId -> {
                int count = cachedState.ledCount;
                if (index < 0 || index >= count) {
                    deliverResult(requestId, LedContract.ERROR_INVALID_ARGUMENT,
                            "pixel index must be an integer in 0.." + (count - 1), cachedState);
                    return;
                }
                writeTask(requestId, LedJson.pixelBody(index, argb, saveMode));
            });
        }

        @Override
        public int setPixels(int[] pixels, int saveMode) {
            return submit(requestId -> {
                int count = cachedState.ledCount;
                if (pixels == null || pixels.length != count) {
                    deliverResult(requestId, LedContract.ERROR_INVALID_ARGUMENT,
                            "pixels must contain exactly " + count + " entries", cachedState);
                    return;
                }
                writeTask(requestId, LedJson.pixelsBody(pixels, saveMode));
            });
        }

        @Override
        public int setColor(int argb, int saveMode) {
            return submit(requestId -> writeTask(requestId, LedJson.colorBody(argb, saveMode)));
        }

        @Override
        public int setBrightness(int percent, int saveMode) {
            return submit(requestId -> {
                if (percent < 0 || percent > 100) {
                    deliverResult(requestId, LedContract.ERROR_INVALID_ARGUMENT,
                            "brightness must be an integer in 0..100", cachedState);
                    return;
                }
                writeTask(requestId, LedJson.brightnessBody(percent, saveMode));
            });
        }

        @Override
        public int setLedCount(int count, int saveMode) {
            return submit(requestId -> {
                if (count < 1 || count > LedJson.MAX_LEDS) {
                    deliverResult(requestId, LedContract.ERROR_INVALID_ARGUMENT,
                            "ledCount must be an integer in 1..72", cachedState);
                    return;
                }
                writeTask(requestId, LedJson.ledCountBody(count, saveMode));
            });
        }

        @Override
        public int save() {
            return submit(requestId -> {
                LedTransport current = link;
                if (current == null || !current.isConnected()) {
                    deliverResult(requestId, LedContract.ERROR_NOT_CONNECTED, "Not connected", cachedState);
                    return;
                }
                publishState(current.save());
                deliverResult(requestId, LedContract.ERROR_OK, "Saved", cachedState);
            });
        }
    };

    // ---------------------------------------------------------------- queueing

    private interface Task {
        void run(int requestId) throws Exception;
    }

    /** Queues {@code task} on the worker and returns its request id immediately. */
    private int submit(Task task) {
        int requestId = requestIds.incrementAndGet();
        worker.execute(() -> {
            try {
                task.run(requestId);
            } catch (Exception error) {
                fail(requestId, error);
            }
        });
        return requestId;
    }

    private void poll() {
        LedTransport current = link;
        if (current == null || !current.isConnected()) {
            return;
        }
        try {
            publishState(current.state());
        } catch (Exception error) {
            int code = codeOf(error);
            setConnection(transport, LedContract.CONN_ERROR, messageOf(error, code));
        }
    }

    private void schedulePoll() {
        if (destroyed || registered.get() <= 0) {
            return;
        }
        main.removeCallbacks(poller);
        main.postDelayed(poller, POLL_INTERVAL_MS);
    }

    // ---------------------------------------------------------------- connect

    private void connectWifiTask(int requestId, String ssid, int generation) throws Exception {
        // Generation guard 1 (queued task): `worker` runs one task at a time, so this
        // attempt may have waited behind a blocking scan while the user tapped another
        // pill. Running now would closeLink() the newer request's link and publish this
        // stale attempt over it. Bail out before touching any shared state.
        if (generation != connectGeneration.get()) {
            Log.d(TAG, "wifi connect superseded while queued; skipped");
            return;
        }
        // The service cannot join an AP (that needs an Activity and a
        // WifiNetworkSpecifier): the device must already be on the board's network.
        closeLink();
        setConnection(LedContract.TRANSPORT_WIFI, LedContract.CONN_CONNECTING,
                ssid == null || ssid.isEmpty() ? "Checking board" : "Checking board " + ssid);
        WifiTransport wifi = new WifiTransport();
        link = wifi;
        JSONObject info;
        try {
            info = wifi.info();
        } catch (Exception error) {
            if (generation != connectGeneration.get()) {
                // Superseded while probing: drop only this attempt's link, stay silent.
                discardSuperseded(wifi);
                return;
            }
            closeLink();
            setConnection(LedContract.TRANSPORT_WIFI, LedContract.CONN_ERROR,
                    messageOf(error, codeOf(error)));
            throw error;
        }
        // Generation guard 2 (stale callback): wifi.info() blocks, so a tap that
        // arrived meanwhile bumped connectGeneration. Reporting CONNECTED now would
        // hand the link back to the abandoned attempt and flip the UI. Close only the
        // instance this task created and leave the state to the newer request.
        if (generation != connectGeneration.get()) {
            Log.d(TAG, "wifi connect superseded; link dropped");
            discardSuperseded(wifi);
            return;
        }
        infoJson = info.toString();
        linkLabel = wifi.describe();
        // Generation guard 3 (stale announcement): the snapshot below blocks as well,
        // so re-check before announcing, exactly like connectBleTask does.
        if (generation != connectGeneration.get()) {
            Log.d(TAG, "wifi connect superseded before announce; link dropped");
            discardSuperseded(wifi);
            return;
        }
        // Cache the snapshot before announcing CONNECTED: a client reacts to that
        // event by reading getStateJson()/getInfoJson() at once, and announcing first
        // handed it the pre-connect cache (rev 0, stale brightness/LEDs) until the
        // push from the refresh below arrived. Bound clients still get that push.
        refreshQuietly();
        setConnection(LedContract.TRANSPORT_WIFI, LedContract.CONN_CONNECTED, wifi.describe());
        rememberTransport(LedContract.TRANSPORT_WIFI);
        deliverResult(requestId, LedContract.ERROR_OK, "Wi-Fi " + wifi.describe(), cachedState);
    }

    private void connectBleTask(int requestId, String address, int generation) throws Exception {
        // Generation guard 1 (queued task): see connectWifiTask. A queued BLE scan can
        // sit behind another connect for up to SCAN_TIMEOUT_MS and is already obsolete.
        if (generation != connectGeneration.get()) {
            Log.d(TAG, "ble connect superseded while queued; skipped");
            return;
        }
        closeLink();
        if (address != null && !address.isEmpty()) {
            // BleTransport scans by service UUID; the address is informational only.
            Log.d(TAG, "connectBle requested for " + address + "; scanning by service UUID");
        }
        setConnection(LedContract.TRANSPORT_BLE, LedContract.CONN_CONNECTING, "Scanning");
        BleTransport ble = new BleTransport(this, line -> Log.d(TAG, "ble: " + line));
        link = ble;
        try {
            ble.connect();
        } catch (Exception error) {
            if (generation != connectGeneration.get()) {
                // Superseded while scanning: drop only this attempt's link, stay silent.
                discardSuperseded(ble);
                return;
            }
            closeLink();
            setConnection(LedContract.TRANSPORT_BLE, LedContract.CONN_ERROR,
                    messageOf(error, codeOf(error)));
            throw error;
        }
        // Generation guard 2 (stale callback): ble.connect() scans for up to
        // SCAN_TIMEOUT_MS, so a tap on the other pill already bumped the generation.
        // Without this the just-established GATT link would be announced and then torn
        // down by the queued request, and the pills would flip back and forth.
        if (generation != connectGeneration.get()) {
            Log.d(TAG, "ble connect superseded; link dropped");
            discardSuperseded(ble);
            return;
        }
        linkLabel = ble.describe();
        // The Wi-Fi task caches infoJson from its own info(); the BLE task used to skip
        // it, so getInfoJson() kept answering "{}" and the sample had no firmware
        // version to show. BleTransport has no cached copy of the document, so this is
        // the one {"op":"info"} request that fills it.
        try {
            infoJson = ble.info().toString();
        } catch (Exception error) {
            // The GATT link is up and the state snapshot matters more than the
            // identity: keep the old infoJson rather than dropping a working link.
            Log.w(TAG, "info after BLE connect failed: " + error.getMessage());
        }
        // Generation guard 3 (stale announcement): info() and the snapshot below block
        // too, so a pill tapped meanwhile must not be announced over. Same rule as
        // guard 2: drop only this task's link and leave the state to the newer request.
        if (generation != connectGeneration.get()) {
            Log.d(TAG, "ble connect superseded before announce; link dropped");
            discardSuperseded(ble);
            return;
        }
        // Cache the snapshot before announcing CONNECTED, for the same reason as in
        // connectWifiTask: the client's CONNECTED handler reads the cache immediately.
        refreshQuietly();
        setConnection(LedContract.TRANSPORT_BLE, LedContract.CONN_CONNECTED, ble.describe());
        rememberTransport(LedContract.TRANSPORT_BLE);
        deliverResult(requestId, LedContract.ERROR_OK, "BLE " + ble.describe(), cachedState);
    }

    /**
     * Closes a link an abandoned attempt created itself. {@code link} is only cleared
     * when it still points at that instance: a superseded task must never close or
     * forget the link the newer request owns.
     */
    private void discardSuperseded(LedTransport abandoned) {
        if (link == abandoned) {
            link = null;
            linkLabel = "";
        }
        try {
            abandoned.close();
        } catch (RuntimeException error) {
            Log.w(TAG, "close failed: " + error.getMessage());
        }
    }

    private void restoreAfterBoot() {
        int last = prefs().getInt(KEY_LAST_TRANSPORT, LedContract.TRANSPORT_NONE);
        setConnection(LedContract.TRANSPORT_NONE, LedContract.CONN_DISCONNECTED, "Boot");
        if (last != LedContract.TRANSPORT_WIFI) {
            // Never scan for BLE at boot; wait for a client.
            return;
        }
        worker.execute(() -> {
            WifiTransport wifi = new WifiTransport();
            try {
                infoJson = wifi.info().toString();
                link = wifi;
                linkLabel = wifi.describe();
                setConnection(LedContract.TRANSPORT_WIFI, LedContract.CONN_CONNECTED, wifi.describe());
                refreshQuietly();
            } catch (Exception error) {
                wifi.close();
                setConnection(LedContract.TRANSPORT_NONE, LedContract.CONN_DISCONNECTED,
                        "Boot: board not reachable");
            }
        });
    }

    private void closeLink() {
        LedTransport current = link;
        link = null;
        linkLabel = "";
        if (current != null) {
            try {
                current.close();
            } catch (RuntimeException error) {
                Log.w(TAG, "close failed: " + error.getMessage());
            }
        }
    }

    // ---------------------------------------------------------------- requests

    private void refreshTask(int requestId) throws Exception {
        LedTransport current = link;
        if (current == null || !current.isConnected()) {
            deliverResult(requestId, LedContract.ERROR_NOT_CONNECTED, "Not connected", cachedState);
            return;
        }
        publishState(current.state());
        deliverResult(requestId, LedContract.ERROR_OK, "", cachedState);
    }

    /** Refresh without a request id; failures only touch the connection status. */
    private void refreshQuietly() {
        LedTransport current = link;
        if (current == null || !current.isConnected()) {
            return;
        }
        try {
            publishState(current.state());
        } catch (Exception error) {
            // The link answered info() but not state(): stay connected and let the
            // poll retry instead of dropping a working link.
            Log.w(TAG, "refresh after connect failed: " + error.getMessage());
        }
    }

    private void writeTask(int requestId, JSONObject body) throws Exception {
        LedTransport current = link;
        if (current == null || !current.isConnected()) {
            deliverResult(requestId, LedContract.ERROR_NOT_CONNECTED, "Not connected", cachedState);
            return;
        }
        String invalid = LedJson.validate(body, cachedState.ledCount);
        if (invalid != null) {
            deliverResult(requestId, LedContract.ERROR_INVALID_ARGUMENT, invalid, cachedState);
            return;
        }
        JSONObject reply = current.update(body);
        publishState(reply);
        if (!reply.has("revision")) {
            // No revision in the reply: read the authoritative snapshot.
            publishState(current.state());
        }
        deliverResult(requestId, LedContract.ERROR_OK, "", cachedState);
    }

    private void applyJsonTask(int requestId, String json) throws Exception {
        if (json == null || json.trim().isEmpty()) {
            deliverResult(requestId, LedContract.ERROR_INVALID_ARGUMENT, "json is empty", cachedState);
            return;
        }
        JSONObject body;
        try {
            body = new JSONObject(json);
        } catch (JSONException error) {
            deliverResult(requestId, LedContract.ERROR_INVALID_ARGUMENT, "json is not an object", cachedState);
            return;
        }
        LedTransport current = link;
        if (current == null || !current.isConnected()) {
            deliverResult(requestId, LedContract.ERROR_NOT_CONNECTED, "Not connected", cachedState);
            return;
        }
        String op = body.optString("op", "");
        if (op.isEmpty()) {
            // HTTP shape: the whole object is a state body.
            writeTask(requestId, body);
            return;
        }
        if ("info".equals(op)) {
            infoJson = current.info().toString();
            deliverResult(requestId, LedContract.ERROR_OK, "", cachedState);
            return;
        }
        if ("get".equals(op)) {
            refreshTask(requestId);
            return;
        }
        if ("set".equals(op)) {
            JSONObject state = body.optJSONObject("state");
            if (state == null) {
                deliverResult(requestId, LedContract.ERROR_INVALID_ARGUMENT,
                        "set requires a state object", cachedState);
                return;
            }
            writeTask(requestId, state);
            return;
        }
        if ("save".equals(op)) {
            publishState(current.save());
            deliverResult(requestId, LedContract.ERROR_OK, "Saved", cachedState);
            return;
        }
        deliverResult(requestId, LedContract.ERROR_INVALID_ARGUMENT, "unknown op: " + op, cachedState);
    }

    private void fail(int requestId, Exception error) {
        int code = codeOf(error);
        String message = messageOf(error, code);
        publishAppliedBody(error);
        deliverResult(requestId, code, message, cachedState);
        if (code == LedContract.ERROR_NOT_CONNECTED) {
            setConnection(transport, LedContract.CONN_ERROR, message);
        }
    }

    /** 503 replies carry the state the board already applied. */
    private void publishAppliedBody(Exception error) {
        JSONObject body = null;
        if (error instanceof HttpException) {
            body = ((HttpException) error).body;
        } else if (error instanceof BleTransport.BleException) {
            BleTransport.BleException ble = (BleTransport.BleException) error;
            if (ble.applied()) {
                body = ble.body;
            }
        }
        if (body != null && body.has("revision")) {
            publishState(body);
        }
    }

    // ---------------------------------------------------------------- cache + callbacks

    private void publishState(JSONObject json) {
        if (json == null) {
            return;
        }
        String text = json.toString();
        LedState next = LedJson.parseState(text);
        LedState previous = cachedState;
        cachedState = next;
        stateJson = text;
        refreshLinkLabel();
        if (changed(previous, next)) {
            pushState(next);
        }
    }

    private void pushState(LedState state) {
        int count = callbacks.beginBroadcast();
        try {
            for (int i = 0; i < count; i++) {
                try {
                    callbacks.getBroadcastItem(i).onStateChanged(state);
                } catch (Exception ignored) {
                    // A dead client must not break the broadcast.
                }
            }
        } finally {
            callbacks.finishBroadcast();
        }
    }

    private void deliverResult(int requestId, int code, String message, LedState state) {
        int count = callbacks.beginBroadcast();
        try {
            for (int i = 0; i < count; i++) {
                try {
                    callbacks.getBroadcastItem(i).onResult(requestId, code, message, state);
                } catch (Exception ignored) {
                    // A dead client must not break the broadcast.
                }
            }
        } finally {
            callbacks.finishBroadcast();
        }
    }

    private void setConnection(int newTransport, int status, String detail) {
        boolean changed = newTransport != transport || status != connStatus
                || (detail != null && !detail.equals(connDetail));
        transport = newTransport;
        connStatus = status;
        connDetail = detail == null ? "" : detail;
        if (!changed) {
            return;
        }
        main.post(this::updateNotification);
        int count = callbacks.beginBroadcast();
        try {
            for (int i = 0; i < count; i++) {
                try {
                    callbacks.getBroadcastItem(i)
                            .onConnectionChanged(newTransport, status, connDetail);
                } catch (Exception ignored) {
                    // A dead client must not break the broadcast.
                }
            }
        } finally {
            callbacks.finishBroadcast();
        }
    }

    private static boolean changed(LedState previous, LedState next) {
        if (previous == null) {
            return true;
        }
        if (previous.revision != next.revision || previous.on != next.on
                || previous.brightness != next.brightness || previous.ledCount != next.ledCount
                || previous.effectType != next.effectType || previous.periodMs != next.periodMs
                || previous.minPercent != next.minPercent || previous.maxPercent != next.maxPercent
                || previous.tail != next.tail || previous.curve != next.curve
                || previous.gamma != next.gamma || previous.phaseMs != next.phaseMs
                || previous.saved != next.saved) {
            return true;
        }
        int[] a = previous.pixels;
        int[] b = next.pixels;
        if (a == null || b == null) {
            return a != b;
        }
        if (a.length != b.length) {
            return true;
        }
        for (int i = 0; i < a.length; i++) {
            if (a[i] != b[i]) {
                return true;
            }
        }
        return false;
    }

    // ---------------------------------------------------------------- errors

    private static int codeOf(Throwable error) {
        if (error instanceof HttpException) {
            switch (((HttpException) error).status) {
                case 400:
                case 413:
                    return LedContract.ERROR_INVALID_ARGUMENT;
                case 503:
                    return LedContract.ERROR_STORAGE;
                default:
                    return LedContract.ERROR_INTERNAL;
            }
        }
        if (error instanceof BleTransport.BleException) {
            // The device answered: 400/413 rejected the body, 503 applied it unsaved.
            switch (((BleTransport.BleException) error).status) {
                case 400:
                case 413:
                    return LedContract.ERROR_INVALID_ARGUMENT;
                case 503:
                    return LedContract.ERROR_STORAGE;
                default:
                    return LedContract.ERROR_PROTOCOL;
            }
        }
        if (error instanceof SecurityException) {
            // Missing BLUETOOTH_SCAN / BLUETOOTH_CONNECT at runtime.
            return LedContract.ERROR_PERMISSION;
        }
        if (error instanceof SocketTimeoutException || error instanceof InterruptedIOException) {
            return LedContract.ERROR_TIMEOUT;
        }
        if (error instanceof IOException) {
            String text = String.valueOf(error.getMessage()).toLowerCase(Locale.US);
            return text.contains("timed out") || text.contains("timeout")
                    ? LedContract.ERROR_TIMEOUT
                    : LedContract.ERROR_NOT_CONNECTED;
        }
        return LedContract.ERROR_INTERNAL;
    }

    private static String messageOf(Throwable error, int code) {
        if (error instanceof HttpException && ((HttpException) error).status == 413) {
            return "body too large";
        }
        if (error instanceof HttpException) {
            HttpException http = (HttpException) error;
            JSONObject body = http.body;
            JSONObject detail = body == null ? null : body.optJSONObject("error");
            String message = detail == null ? "" : detail.optString("message", "");
            return message.isEmpty() ? "HTTP " + http.status : message;
        }
        if (error instanceof BleTransport.BleException) {
            BleTransport.BleException ble = (BleTransport.BleException) error;
            JSONObject detail = ble.body == null ? null : ble.body.optJSONObject("error");
            String message = detail == null ? "" : detail.optString("message", "");
            return message.isEmpty() ? "BLE " + ble.status : message;
        }
        String message = error.getMessage();
        if (message != null && !message.isEmpty()) {
            return message;
        }
        return "Error " + code;
    }

    // ---------------------------------------------------------------- status text

    /** Cache-only: no transport call happens on a binder thread. */
    private String connectionInfo() {
        String describe = linkLabel;
        StringBuilder text = new StringBuilder(connectionText());
        if (!describe.isEmpty()) {
            text.append(" · ").append(describe);
        }
        return text.toString();
    }

    /** Worker-only: refreshes the cached {@code describe()} label (MTU, RSSI). */
    private void refreshLinkLabel() {
        LedTransport current = link;
        try {
            linkLabel = current == null ? "" : current.describe();
        } catch (RuntimeException error) {
            linkLabel = "";
        }
    }

    private String connectionText() {
        String name;
        switch (transport) {
            case LedContract.TRANSPORT_WIFI:
                name = "Wi-Fi";
                break;
            case LedContract.TRANSPORT_BLE:
                name = "BLE";
                break;
            default:
                name = "No link";
                break;
        }
        String status;
        switch (connStatus) {
            case LedContract.CONN_CONNECTING:
                status = "Connecting";
                break;
            case LedContract.CONN_CONNECTED:
                status = "Connected";
                break;
            case LedContract.CONN_ERROR:
                status = "Error";
                break;
            default:
                status = "Disconnected";
                break;
        }
        boolean showDetail = !connDetail.isEmpty() && !connDetail.equalsIgnoreCase(status);
        return name + " \u00b7 " + status + (showDetail ? " \u00b7 " + connDetail : "");
    }

    // ---------------------------------------------------------------- notification

    private SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private void rememberTransport(int value) {
        prefs().edit().putInt(KEY_LAST_TRANSPORT, value).apply();
    }

    private void createChannel() {
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "LED service",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Connection status of the LED service");
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification() {
        PendingIntent content = PendingIntent.getActivity(this, 0,
                new Intent(this, SettingsActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_led)
                .setContentTitle("LED service")
                .setContentText(connectionInfo())
                .setContentIntent(content)
                .setOngoing(true)
                .build();
    }

    /**
     * Posts the foreground notification with the {@code connectedDevice} type, once.
     *
     * <p>Android 14+ refuses that type unless the app holds
     * {@code FOREGROUND_SERVICE_CONNECTED_DEVICE} <em>and</em> one runtime permission
     * of the group ({@code BLUETOOTH_CONNECT} here). A fresh install binds — or is
     * started by {@link BootReceiver} — before the user ever granted Bluetooth, so
     * the call throws instead of degrading. Catching it keeps the service alive
     * without the notification; the process is not allowed to die in {@code onCreate}
     * over a permission the user has not been asked for yet.
     *
     * <p>Idempotent: a second call is a no-op, and the same notification id is used
     * for every later update, so a granted permission never adds a second entry.
     */
    private void ensureForeground() {
        if (destroyed || foreground) {
            return;
        }
        Notification notification = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
            foreground = true;
            foregroundDeferred = false;
            Log.i(TAG, "foreground service started · connectedDevice");
        } catch (SecurityException | IllegalStateException error) {
            // Refused, not fatal: the caller's permission state is the only blocker,
            // and every start/bind/grant retries this same handshake. The untyped
            // startForeground() is no way out: on API 34+ it applies the manifest
            // type and throws the very same exception.
            if (!foregroundDeferred) {
                foregroundDeferred = true;
                Log.w(TAG, "\u00b7 foreground service deferred: " + error.getMessage());
            }
        }
    }

    private void updateNotification() {
        if (destroyed || !foreground) {
            // Not a foreground service (yet): there is no notification to refresh,
            // and posting a plain one would outlive the service.
            return;
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.notify(NOTIFICATION_ID, buildNotification());
        }
    }
}
