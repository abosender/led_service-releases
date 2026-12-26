package com.pega.ledservice.transport;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Blocking BLE client for the LED GATT transport (firmware 2.1.0+).
 *
 * Implements {@link LedTransport}, so the service can swap it for
 * {@link WifiTransport} without knowing which link is live. Every method blocks;
 * the service funnels transport calls through its single-thread executor.
 * Requests are serialized: one complete request is written
 * and its full response reassembled before the next one starts.
 *
 * GATT callbacks are moved onto a dedicated HandlerThread so no callback work runs
 * on the main looper; only short bookkeeping happens there. Protocol, write or
 * reassembly failures tear the session down ({@link #close()}), so a late fragment
 * can never satisfy a later request. Callers recover by connecting again and
 * reading {@link #state()} first, never by replaying a mutation.
 *
 * Permission handling is the caller's job: see {@link BlePermissions}. Without
 * BLUETOOTH_SCAN / BLUETOOTH_CONNECT (or location on API <= 30) the platform throws
 * SecurityException, which connect() reports as an IOException.
 */
@SuppressLint("MissingPermission") // Callers must request BlePermissions.required() first.
public final class BleTransport implements LedTransport {

    private static final String TAG = "LedServiceBle";

    public static final UUID SERVICE_UUID =
            UUID.fromString("67d4c100-8c7a-4b75-9f55-23d61482a001");
    public static final UUID COMMAND_UUID =
            UUID.fromString("67d4c101-8c7a-4b75-9f55-23d61482a001");
    public static final UUID RESPONSE_UUID =
            UUID.fromString("67d4c102-8c7a-4b75-9f55-23d61482a001");
    public static final UUID CCCD_UUID =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    /** Complete JSON envelope limit, header excluded. */
    private static final int MAX_MESSAGE_BYTES = 4096;
    /** Indication subscription value (CCCD = 0x0002, little endian). */
    private static final byte[] INDICATE_VALUE = {0x02, 0x00};

    private static final int REQUESTED_MTU = 517;

    private static final int SCAN_TIMEOUT_MS = 15000;
    /**
     * After the first hit the scan keeps listening this long so a second, stronger
     * lightbox can still win the "strongest RSSI" pick, without waiting 15 s.
     */
    private static final int SCAN_SETTLE_MS = 2500;
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int BOND_TIMEOUT_MS = 30000;
    private static final int SETUP_TIMEOUT_MS = 15000;
    private static final int REQUEST_TIMEOUT_MS = 30000;
    private static final int FRAGMENT_TIMEOUT_MS = 10000;
    private static final int BOND_POLL_MS = 100;

    private static final int EVENT_CONNECTED = 1;
    private static final int EVENT_SERVICES = 2;
    private static final int EVENT_MTU = 3;
    private static final int EVENT_DESCRIPTOR = 4;
    private static final int EVENT_WRITE = 5;
    private static final int EVENT_FRAGMENT = 6;

    /** Receives short diagnostic lines for the service log. May run on any thread. */
    public interface Listener {
        void onLog(String line);
    }

    /**
     * Non-200 response envelope. For 503 the device already applied the update, so
     * {@link #body} is the applied state and {@link #applied()} is true; for 400
     * {@link #body} carries the error object and nothing was applied.
     */
    public static class BleException extends IOException {
        public final int status;
        public final String errorCode;
        public final JSONObject body;

        BleException(int status, JSONObject body) {
            super("LED BLE " + status + ": " + messageOf(body));
            this.status = status;
            this.body = body;
            this.errorCode = codeOf(body);
        }

        /** True when the device applied the change but failed to save it (503). */
        public boolean applied() {
            return status == 503;
        }

        private static String codeOf(JSONObject body) {
            JSONObject error = body == null ? null : body.optJSONObject("error");
            return error == null ? "" : error.optString("code", "");
        }

        private static String messageOf(JSONObject body) {
            JSONObject error = body == null ? null : body.optJSONObject("error");
            if (error == null) {
                return body == null ? "" : body.toString();
            }
            String code = error.optString("code", "");
            String message = error.optString("message", "");
            if (code.isEmpty()) {
                return message;
            }
            return message.isEmpty() ? code : code + ": " + message;
        }
    }

    /** One GATT callback delivery, queued for the callback thread. */
    private static final class Event {
        final BluetoothGatt source;
        final int kind;
        final int status;
        final int value;
        final byte[] data;

        Event(BluetoothGatt source, int kind, int status, int value, byte[] data) {
            this.source = source;
            this.kind = kind;
            this.status = status;
            this.value = value;
            this.data = data;
        }
    }

    private final Context context;
    private final Listener listener;
    private final Object lock = new Object();
    private final Object connectLock = new Object();
    private final Object requestLock = new Object();
    private final ArrayDeque<Event> events = new ArrayDeque<>();
    private final ArrayDeque<byte[]> fragments = new ArrayDeque<>();

    /** Created on the first connect() and retired by close(). Guarded by {@link #lock}. */
    private HandlerThread callbackThread;
    private Handler callbackHandler;

    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic command;
    private String deviceAddress = "";
    private int deviceRssi = 0;
    private int mtu = BleFraming.DEFAULT_MTU;
    private int nextRequestId = 1;
    private boolean connected;
    private boolean closed = true;
    private volatile String closeReason;

    public BleTransport(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    // ---------------------------------------------------------------- public API

    /**
     * Scans for the LED service, connects, bonds, negotiates the MTU,
     * discovers services and subscribes to indications. Blocks until usable or fails.
     */
    public void connect() throws IOException {
        synchronized (connectLock) {
            synchronized (lock) {
                if (connected) {
                    return;
                }
            }
            try {
                BluetoothManager manager =
                        (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
                BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
                if (adapter == null) {
                    throw new IOException("Bluetooth not supported on this device");
                }
                if (!adapter.isEnabled()) {
                    throw new IOException("Bluetooth is off; enable it and retry");
                }

                BluetoothDevice target = scan(adapter);
                // The GATT callbacks need the dedicated thread before connectGatt().
                ensureCallbackThread();
                BluetoothGatt connection = open(target);
                awaitEvent(EVENT_CONNECTED, CONNECT_TIMEOUT_MS);
                log("GATT connected");
                bond(target);
                negotiateMtu(connection);
                discover(connection);

                BluetoothGattService service = connection.getService(SERVICE_UUID);
                if (service == null) {
                    throw new IOException("LED BLE service missing; firmware 2.1.0+ required");
                }
                BluetoothGattCharacteristic commandCharacteristic =
                        service.getCharacteristic(COMMAND_UUID);
                BluetoothGattCharacteristic responseCharacteristic =
                        service.getCharacteristic(RESPONSE_UUID);
                if (commandCharacteristic == null) {
                    throw new IOException("BLE command characteristic missing");
                }
                if (responseCharacteristic == null) {
                    throw new IOException("BLE response characteristic missing");
                }
                synchronized (lock) {
                    command = commandCharacteristic;
                }
                enableIndications(connection, responseCharacteristic);
                synchronized (lock) {
                    connected = true;
                }
                log("ready · " + describe());
            } catch (IOException error) {
                close();
                throw error;
            } catch (RuntimeException error) {
                // SecurityException from a missing runtime permission, or a dead binder.
                close();
                throw new IOException("BLE connect failed: " + error.getMessage(), error);
            }
        }
    }

    /** {@code {"op":"info"}} — firmware versions, deviceId, capabilities. */
    @Override
    public JSONObject info() throws IOException {
        return request(operation("info", null));
    }

    /** {@code {"op":"get"}} — full light and save state. */
    @Override
    public JSONObject state() throws IOException {
        return request(operation("get", null));
    }

    /** {@code {"op":"set","state":{...}}} — same schema as POST /api/v1/state. */
    @Override
    public JSONObject update(JSONObject stateUpdate) throws IOException {
        return request(operation("set", stateUpdate));
    }

    /** {@code {"op":"save"}} — persists now and returns the saved state. */
    @Override
    public JSONObject save() throws IOException {
        return request(operation("save", null));
    }

    @Override
    public boolean isConnected() {
        synchronized (lock) {
            return connected && !closed && gatt != null;
        }
    }

    /** Short label for the status line, e.g. {@code "BLE A4:CF:12:34:56:78 · -54 dBm · MTU 517"}. */
    @Override
    public String describe() {
        String address;
        int rssi;
        int frameMtu;
        boolean usable;
        synchronized (lock) {
            usable = connected && !closed;
            address = deviceAddress;
            rssi = deviceRssi;
            frameMtu = mtu;
        }
        if (!usable) {
            return "BLE not connected";
        }
        if (address.isEmpty()) {
            return String.format(Locale.US, "BLE · MTU %d", frameMtu);
        }
        return String.format(Locale.US, "BLE %s · %d dBm · MTU %d", address, rssi, frameMtu);
    }

    /** Idempotent; safe after any failure. A later connect() starts a fresh session. */
    @Override
    public void close() {
        BluetoothGatt connection;
        HandlerThread threadToRetire;
        boolean wasOpen;
        synchronized (lock) {
            wasOpen = !closed;
            closed = true;
            connected = false;
            connection = gatt;
            gatt = null;
            command = null;
            threadToRetire = callbackThread;
            callbackThread = null;
            callbackHandler = null;
            events.clear();
            fragments.clear();
            lock.notifyAll();
        }
        if (connection != null) {
            try {
                connection.disconnect();
            } catch (RuntimeException ignored) {
                // Already gone.
            }
            try {
                connection.close();
            } catch (RuntimeException ignored) {
                // Already closed.
            }
        }
        if (threadToRetire != null) {
            // Drops late callbacks; safe even when called on this very thread.
            threadToRetire.quitSafely();
        }
        if (wasOpen) {
            log("closed" + (closeReason == null ? "" : ": " + closeReason));
        }
    }

    // ---------------------------------------------------------------- requests

    private JSONObject request(JSONObject body) throws IOException {
        synchronized (requestLock) {
            byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
            if (payload.length == 0 || payload.length > MAX_MESSAGE_BYTES) {
                throw new IOException("BLE request must be 1.." + MAX_MESSAGE_BYTES + " bytes");
            }
            BluetoothGatt connection;
            BluetoothGattCharacteristic commandCharacteristic;
            List<byte[]> frames;
            int requestId;
            synchronized (lock) {
                if (!connected || gatt == null || command == null) {
                    throw new IOException("BLE not connected; call connect() first");
                }
                connection = gatt;
                commandCharacteristic = command;
                if (nextRequestId > 0xFFFF) {
                    // Safe to wrap: no request is in flight and responses are fully drained.
                    nextRequestId = 1;
                }
                requestId = nextRequestId++;
                events.clear();
                fragments.clear();
                frames = BleFraming.frames(payload, requestId, Math.max(BleFraming.DEFAULT_MTU, mtu));
            }
            log(String.format(Locale.US, "→ #%d %s (%d B, %d frame%s)", requestId,
                    abbreviate(body.toString()), payload.length, frames.size(),
                    frames.size() == 1 ? "" : "s"));

            byte[] message;
            try {
                message = exchange(connection, commandCharacteristic, frames, requestId);
            } catch (IOException error) {
                // Any transport or framing failure leaves the link out of sync.
                closeReason = error.getMessage();
                close();
                throw error;
            }

            JSONObject envelope;
            try {
                envelope = new JSONObject(new String(message, StandardCharsets.UTF_8));
            } catch (JSONException error) {
                closeReason = "malformed response";
                close();
                throw new IOException("Malformed BLE response JSON", error);
            }
            int status = envelope.optInt("status", -1);
            JSONObject responseBody = envelope.optJSONObject("body");
            if (status == 200) {
                if (responseBody == null) {
                    closeReason = "response without body";
                    close();
                    throw new IOException("BLE response missing body");
                }
                log("← 200 " + abbreviate(responseBody.toString()));
                return responseBody;
            }
            if (status != 400 && status != 503) {
                closeReason = "unexpected status " + status;
                close();
                throw new IOException("Unexpected BLE status " + status);
            }
            // 400/503 are application results; the transport stays synchronized.
            log("← " + status + " " + abbreviate(responseBody == null ? "" : responseBody.toString()));
            throw new BleException(status, responseBody);
        }
    }

    private static JSONObject operation(String op, JSONObject stateUpdate) {
        try {
            JSONObject body = new JSONObject().put("op", op);
            if (stateUpdate != null) {
                body.put("state", stateUpdate);
            }
            return body;
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    private byte[] exchange(BluetoothGatt connection, BluetoothGattCharacteristic characteristic,
                            List<byte[]> frames, int requestId) throws IOException {
        long deadline = SystemClock.elapsedRealtime() + REQUEST_TIMEOUT_MS;
        for (byte[] frame : frames) {
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) {
                throw new IOException("BLE request " + requestId + " timed out");
            }
            writeCommand(connection, characteristic, frame);
            // ATT acknowledgment only tells us the fragment left the phone.
            awaitEvent(EVENT_WRITE, Math.min(remaining, FRAGMENT_TIMEOUT_MS));
        }
        return awaitResponse(requestId, deadline);
    }

    private byte[] awaitResponse(int requestId, long deadline) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int expectedSequence = 0;
        while (true) {
            byte[] frame = awaitFragment(deadline);
            if (frame.length < BleFraming.HEADER_BYTES + 1 || frame.length > BleFraming.MAX_FRAME_BYTES) {
                throw new IOException("Invalid BLE frame length " + frame.length);
            }
            if ((frame[0] & 0xFF) != BleFraming.VERSION) {
                throw new IOException("Unsupported BLE frame version " + (frame[0] & 0xFF));
            }
            int flags = frame[1] & 0xFF;
            if ((flags & ~(BleFraming.FLAG_START | BleFraming.FLAG_END)) != 0) {
                throw new IOException("Invalid BLE frame flags 0x" + Integer.toHexString(flags));
            }
            int frameId = BleFraming.u16(frame, 2);
            int sequence = BleFraming.u16(frame, 4);
            if (frameId != requestId) {
                throw new IOException("BLE response requestId " + frameId
                        + " does not match " + requestId);
            }
            if (sequence != expectedSequence) {
                throw new IOException("BLE fragment " + sequence
                        + " out of order; expected " + expectedSequence);
            }
            if (((flags & BleFraming.FLAG_START) != 0) != (sequence == 0)) {
                throw new IOException("BLE START flag mismatch at sequence " + sequence);
            }
            if (buffer.size() + frame.length - BleFraming.HEADER_BYTES > MAX_MESSAGE_BYTES) {
                throw new IOException("BLE response exceeds " + MAX_MESSAGE_BYTES + " bytes");
            }
            buffer.write(frame, BleFraming.HEADER_BYTES, frame.length - BleFraming.HEADER_BYTES);
            expectedSequence++;
            if ((flags & BleFraming.FLAG_END) != 0) {
                return buffer.toByteArray();
            }
        }
    }

    // ---------------------------------------------------------------- GATT plumbing

    private BluetoothGattCallback gattCallback() {
        return new BluetoothGattCallback() {
            @Override
            public void onConnectionStateChange(BluetoothGatt connection, int status, int newState) {
                if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                    post(new Event(connection, EVENT_CONNECTED, status, 0, null));
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED
                        || status != BluetoothGatt.GATT_SUCCESS) {
                    // Refused or lost link: fail every waiter and drop the session.
                    closeReason = "disconnected (status " + status + ")";
                    Handler handler = handler();
                    if (handler != null) {
                        handler.post(BleTransport.this::close);
                    }
                }
            }

            @Override
            public void onServicesDiscovered(BluetoothGatt connection, int status) {
                post(new Event(connection, EVENT_SERVICES, status, 0, null));
            }

            @Override
            public void onMtuChanged(BluetoothGatt connection, int value, int status) {
                post(new Event(connection, EVENT_MTU, status, value, null));
            }

            @Override
            public void onDescriptorWrite(BluetoothGatt connection, BluetoothGattDescriptor descriptor,
                                          int status) {
                if (CCCD_UUID.equals(descriptor.getUuid())) {
                    post(new Event(connection, EVENT_DESCRIPTOR, status, 0, null));
                }
            }

            @Override
            public void onCharacteristicWrite(BluetoothGatt connection,
                                              BluetoothGattCharacteristic characteristic, int status) {
                if (COMMAND_UUID.equals(characteristic.getUuid())) {
                    post(new Event(connection, EVENT_WRITE, status, 0, null));
                }
            }

            @Override
            public void onCharacteristicChanged(BluetoothGatt connection,
                                                BluetoothGattCharacteristic characteristic, byte[] value) {
                if (RESPONSE_UUID.equals(characteristic.getUuid())) {
                    // The platform may reuse the buffer; copy before leaving the callback.
                    post(new Event(connection, EVENT_FRAGMENT, 0, 0, value == null ? new byte[0] : value.clone()));
                }
            }

            @SuppressWarnings("deprecation")
            @Override
            public void onCharacteristicChanged(BluetoothGatt connection,
                                                BluetoothGattCharacteristic characteristic) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    byte[] value = characteristic.getValue();
                    onCharacteristicChanged(connection, characteristic, value == null ? new byte[0] : value);
                }
            }
        };
    }

    private void post(Event event) {
        Handler handler = handler();
        if (handler == null) {
            return;
        }
        handler.post(() -> deliver(event));
    }

    /** Callback handler for the current session, or null after close(). */
    private Handler handler() {
        synchronized (lock) {
            return callbackHandler;
        }
    }

    /** Starts the callback thread on demand; close() retires it. */
    private void ensureCallbackThread() {
        synchronized (lock) {
            if (callbackHandler != null) {
                return;
            }
            callbackThread = new HandlerThread("xlightbox-ble");
            callbackThread.start();
            callbackHandler = new Handler(callbackThread.getLooper());
        }
    }

    private void deliver(Event event) {
        BluetoothGatt current;
        synchronized (lock) {
            current = gatt;
        }
        if (current != null && event.source != current) {
            // Callback from a torn-down GATT instance; must not reach a newer session.
            return;
        }
        synchronized (lock) {
            if (current == null) {
                // Pre-assignment window of a fresh connect(): keep control events.
                if (event.kind == EVENT_FRAGMENT) {
                    return;
                }
            }
            if (event.kind == EVENT_FRAGMENT) {
                fragments.addLast(event.data);
            } else {
                events.addLast(event);
            }
            lock.notifyAll();
        }
    }

    private BluetoothGatt open(BluetoothDevice target) throws IOException {
        synchronized (lock) {
            closed = false;
            closeReason = null;
            connected = false;
            mtu = BleFraming.DEFAULT_MTU;
            nextRequestId = 1;
            deviceAddress = target.getAddress();
            events.clear();
            fragments.clear();
        }
        BluetoothGatt connection =
                target.connectGatt(context, false, gattCallback(), BluetoothDevice.TRANSPORT_LE);
        if (connection == null) {
            throw new IOException("connectGatt failed");
        }
        synchronized (lock) {
            gatt = connection;
        }
        return connection;
    }

    private void bond(BluetoothDevice target) throws IOException {
        if (target.getBondState() == BluetoothDevice.BOND_BONDED) {
            log("already bonded");
            return;
        }
        log("requesting system pairing");
        int state = target.getBondState();
        if (state != BluetoothDevice.BOND_BONDING) {
            // The firmware starts security on connect, so bonding may already be in
            // progress while getBondState() still reads BOND_NONE; createBond() then
            // returns false because the system refuses a second request. That is not
            // a rejection: fall through and let the poll below decide (bonded, or
            // BOND_NONE/timeout if pairing really did fail).
            if (!target.createBond()) {
                log("pairing request not started (may already be in progress)");
            }
        }
        long deadline = SystemClock.elapsedRealtime() + BOND_TIMEOUT_MS;
        boolean bondingSeen = state == BluetoothDevice.BOND_BONDING;
        while (target.getBondState() != BluetoothDevice.BOND_BONDED) {
            throwIfClosed();
            state = target.getBondState();
            if (bondingSeen && state == BluetoothDevice.BOND_NONE) {
                throw new IOException("Pairing denied or failed");
            }
            bondingSeen = bondingSeen || state == BluetoothDevice.BOND_BONDING;
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0) {
                throw new IOException("Timed out waiting for pairing");
            }
            pause(Math.min(BOND_POLL_MS, remaining));
        }
        log("bonded");
    }

    private void negotiateMtu(BluetoothGatt connection) throws IOException {
        if (!connection.requestMtu(REQUESTED_MTU)) {
            log("MTU request rejected; using " + mtu);
            return;
        }
        try {
            Event event = awaitEvent(EVENT_MTU, SETUP_TIMEOUT_MS);
            mtu = Math.max(BleFraming.DEFAULT_MTU, event.value);
        } catch (IOException error) {
            synchronized (lock) {
                throwIfClosed();
            }
            // MTU is optional: the protocol runs on the default 23.
            log("MTU negotiation failed (" + error.getMessage() + "); using " + mtu);
        }
        log("MTU " + mtu + " → payload " + BleFraming.payloadBytes(mtu));
    }

    private void discover(BluetoothGatt connection) throws IOException {
        if (!connection.discoverServices()) {
            throw new IOException("discoverServices failed");
        }
        awaitEvent(EVENT_SERVICES, SETUP_TIMEOUT_MS);
    }

    private void enableIndications(BluetoothGatt connection,
                                   BluetoothGattCharacteristic characteristic) throws IOException {
        if (!connection.setCharacteristicNotification(characteristic, true)) {
            throw new IOException("BLE indication subscription failed");
        }
        BluetoothGattDescriptor descriptor = characteristic.getDescriptor(CCCD_UUID);
        if (descriptor == null) {
            throw new IOException("BLE response CCCD missing");
        }
        boolean accepted;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            accepted = connection.writeDescriptor(descriptor, INDICATE_VALUE)
                    == BluetoothStatusCodes.SUCCESS;
        } else {
            descriptor.setValue(INDICATE_VALUE);
            accepted = connection.writeDescriptor(descriptor);
        }
        if (!accepted) {
            throw new IOException("BLE CCCD write rejected");
        }
        awaitEvent(EVENT_DESCRIPTOR, SETUP_TIMEOUT_MS);
        log("indications enabled");
    }

    private void writeCommand(BluetoothGatt connection, BluetoothGattCharacteristic characteristic,
                              byte[] frame) throws IOException {
        boolean accepted;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            accepted = connection.writeCharacteristic(characteristic, frame,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS;
        } else {
            characteristic.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            characteristic.setValue(frame);
            accepted = connection.writeCharacteristic(characteristic);
        }
        if (!accepted) {
            throw new IOException("BLE command write rejected");
        }
    }

    // ---------------------------------------------------------------- scanning

    private BluetoothDevice scan(BluetoothAdapter adapter) throws IOException {
        BluetoothLeScanner scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) {
            throw new IOException("BLE scanner unavailable; check that Bluetooth is on");
        }
        Map<String, Entry> found = new HashMap<>();
        final int[] failure = {Integer.MIN_VALUE};
        final Object scanLock = new Object();
        ScanCallback callback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                BluetoothDevice scanned = result.getDevice();
                if (scanned == null) {
                    return;
                }
                synchronized (scanLock) {
                    String address = scanned.getAddress();
                    Entry previous = found.get(address);
                    if (previous == null || result.getRssi() > previous.rssi) {
                        found.put(address, new Entry(scanned, result.getRssi()));
                    }
                    scanLock.notifyAll();
                }
            }

            @Override
            public void onScanFailed(int errorCode) {
                synchronized (scanLock) {
                    failure[0] = errorCode;
                    scanLock.notifyAll();
                }
            }
        };
        ScanFilter filter = new ScanFilter.Builder()
                .setServiceUuid(new ParcelUuid(SERVICE_UUID))
                .build();
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();

        log("scanning for LED BLE service (≤15 s)");
        scanner.startScan(Collections.singletonList(filter), settings, callback);
        try {
            long deadline = SystemClock.elapsedRealtime() + SCAN_TIMEOUT_MS;
            long settledAt = 0;
            synchronized (scanLock) {
                while (true) {
                    if (failure[0] != Integer.MIN_VALUE) {
                        throw new IOException("BLE scan failed (code " + failure[0] + ")");
                    }
                    long now = SystemClock.elapsedRealtime();
                    if (!found.isEmpty()) {
                        if (settledAt == 0) {
                            settledAt = Math.min(now + SCAN_SETTLE_MS, deadline);
                        }
                        if (now >= settledAt) {
                            break;
                        }
                    }
                    long wakeUpAt = settledAt == 0 ? deadline : Math.min(settledAt, deadline);
                    long remaining = wakeUpAt - now;
                    if (remaining <= 0) {
                        break;
                    }
                    try {
                        scanLock.wait(remaining);
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        throw new IOException("BLE scan interrupted", error);
                    }
                }
                if (found.isEmpty()) {
                    throw new IOException("No LED BLE device found nearby");
                }
                Entry best = null;
                for (Entry entry : found.values()) {
                    if (best == null || entry.rssi > best.rssi) {
                        best = entry;
                    }
                }
                synchronized (lock) {
                    deviceRssi = best.rssi;
                }
                log(String.format(Locale.US, "found %d device%s, strongest %d dBm",
                        found.size(), found.size() == 1 ? "" : "s", best.rssi));
                return best.device;
            }
        } finally {
            try {
                scanner.stopScan(callback);
            } catch (RuntimeException ignored) {
                // Adapter died mid-scan.
            }
        }
    }

    /** Scan hit, deduplicated by address and reduced to the strongest RSSI. */
    private static final class Entry {
        final BluetoothDevice device;
        final int rssi;

        Entry(BluetoothDevice device, int rssi) {
            this.device = device;
            this.rssi = rssi;
        }
    }

    // ---------------------------------------------------------------- waiting

    private Event awaitEvent(int kind, long timeoutMs) throws IOException {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        synchronized (lock) {
            while (true) {
                throwIfClosed();
                Event head = events.peekFirst();
                if (head != null) {
                    events.removeFirst();
                    if (head.kind != kind) {
                        log("dropping unexpected GATT event " + head.kind);
                        continue;
                    }
                    if (head.status != BluetoothGatt.GATT_SUCCESS) {
                        throw new IOException("GATT " + nameOf(kind) + " failed (status "
                                + head.status + ")");
                    }
                    return head;
                }
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0) {
                    throw new IOException("Timed out waiting for GATT " + nameOf(kind));
                }
                try {
                    lock.wait(remaining);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while waiting for GATT " + nameOf(kind), error);
                }
            }
        }
    }

    private byte[] awaitFragment(long deadline) throws IOException {
        synchronized (lock) {
            while (true) {
                throwIfClosed();
                byte[] frame = fragments.pollFirst();
                if (frame != null) {
                    return frame;
                }
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0) {
                    throw new IOException("Timed out waiting for BLE response (missing END)");
                }
                remaining = Math.min(remaining, FRAGMENT_TIMEOUT_MS);
                try {
                    lock.wait(remaining);
                } catch (InterruptedException error) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while waiting for BLE response", error);
                }
            }
        }
    }

    private void pause(long ms) throws IOException {
        synchronized (lock) {
            try {
                lock.wait(ms);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted", error);
            }
        }
    }

    private void throwIfClosed() throws IOException {
        if (closed) {
            throw new IOException(closeReason == null ? "BLE session closed; reconnect" : closeReason);
        }
    }

    private static String nameOf(int kind) {
        switch (kind) {
            case EVENT_CONNECTED:
                return "connect";
            case EVENT_SERVICES:
                return "service discovery";
            case EVENT_MTU:
                return "MTU exchange";
            case EVENT_DESCRIPTOR:
                return "CCCD write";
            case EVENT_WRITE:
                return "characteristic write";
            case EVENT_FRAGMENT:
                return "indication";
            default:
                return "event " + kind;
        }
    }

    private void log(String line) {
        Log.d(TAG, line);
        Listener target = listener;
        if (target != null) {
            try {
                target.onLog(line);
            } catch (RuntimeException ignored) {
                // A noisy log listener must not break the transport.
            }
        }
    }

    private static String abbreviate(String text) {
        return text.length() <= 80 ? text : text.substring(0, 77) + "...";
    }
}
