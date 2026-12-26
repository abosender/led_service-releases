package com.pega.ledservice.sample.api;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;

import com.pega.ledservice.aidl.ILedCallback;
import com.pega.ledservice.aidl.ILedService;
import com.pega.ledservice.aidl.LedContract;
import com.pega.ledservice.aidl.LedState;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Reusable client for the LED service: binding, callback registration and every
 * AIDL call, with no UI of its own.
 *
 * <p>This package ({@code api/}) plus the {@code :aidl} module is everything a
 * customer app needs; the sample's {@code ui/} package only shows how to call it.
 * Nothing here touches resources, widgets or a screen, so the client can be used
 * from a service, a worker or a plain UI.
 *
 * <p><b>Threading.</b> Public methods may be called from the main thread, and every
 * {@link ApiListener} callback is delivered on the main thread. Writes are
 * asynchronous: each returns a request id at once and the outcome arrives in
 * {@link ApiListener#onResult}.
 *
 * <p><b>Lifecycle.</b> Create one client, call {@link #bind()} once, and call
 * {@link #close()} when the screen or owner goes away. The client links to the
 * service binder's death and rebinds itself once, one second later; a TIMEOUT
 * result is retried once, 300 ms later, like the protocol README asks.
 */
public final class LedClient {

    /** Delay before the automatic rebind after a binder or binding death. */
    private static final long REBIND_DELAY_MS = 1000L;
    /** Delay before the single TIMEOUT retry. */
    private static final long RETRY_DELAY_MS = 300L;

    /** One asynchronous AIDL write, kept so a TIMEOUT can be re-issued. */
    private interface Call {
        int run(ILedService service) throws RemoteException;
    }

    /** A request in flight: its log label, the call itself, and the retry flag. */
    private static final class Pending {
        final String label;
        final Call call;
        boolean retried;

        Pending(String label, Call call) {
            this.label = label;
            this.call = call;
        }
    }

    private final Context context;
    private final ApiListener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<Integer, Pending> pending = new HashMap<>();

    private ILedService service;
    private boolean binding;
    private boolean bound;
    private boolean closed;
    private boolean rebindPending;

    /**
     * @param context  any context; the application context is kept for the binding
     * @param listener outcome callbacks, invoked on the main thread
     */
    public LedClient(Context context, ApiListener listener) {
        if (context == null || listener == null) {
            throw new IllegalArgumentException("context and listener are required");
        }
        Context application = context.getApplicationContext();
        this.context = application != null ? application : context;
        this.listener = listener;
    }

    // ------------------------------------------------------------------ binding

    /**
     * Binds to the LED service and registers the callback.
     *
     * <p>No-op when a binding is already running or established.
     *
     * @return false when the system refused the binding, which normally means the
     *         service app is not installed
     */
    public boolean bind() {
        if (closed) {
            return false;
        }
        if (bound || binding) {
            return true;
        }
        Intent intent = new Intent(LedContract.ACTION_BIND).setPackage(LedContract.SERVICE_PACKAGE);
        try {
            binding = context.bindService(intent, connection, Context.BIND_AUTO_CREATE);
        } catch (SecurityException error) {
            // The service's CONTROL permission is not held: a normal permission is
            // dropped when the service app is reinstalled, and bindService throws
            // instead of returning false. Refuse like an impossible bind.
            binding = false;
            log("✕ bindService refused — " + error.getMessage());
            return false;
        }
        if (!binding) {
            log("✕ bindService refused — is " + LedContract.SERVICE_PACKAGE + " installed?");
            return false;
        }
        log("→ bind " + LedContract.SERVICE_PACKAGE);
        return true;
    }

    /**
     * Unregisters the callback and drops the binding without closing the client, so
     * {@link #bind()} can be called again later.
     */
    public void unbind() {
        release();
    }

    /** True while a live binder handle is held and calls can be issued. */
    public boolean isBound() {
        return service != null;
    }

    /**
     * Unregisters the callback, unbinds, cancels pending retries and rebinds, and
     * makes every later call a no-op. Call this from the owner's teardown.
     */
    public void close() {
        closed = true;
        main.removeCallbacksAndMessages(null);
        release();
    }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ILedService.Stub.asInterface(binder);
            bound = true;
            binding = false;
            try {
                binder.linkToDeath(deathRecipient, 0);
            } catch (RemoteException error) {
                log("✕ linkToDeath failed: " + error.getMessage());
            }
            try {
                service.registerCallback(callback);
                log("service bound · " + name.flattenToShortString());
            } catch (RemoteException error) {
                log("✕ registerCallback failed: " + error.getMessage());
            }
            listener.onBound();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            log("✕ service disconnected");
            service = null;
            bound = false;
            listener.onUnbound();
        }

        @Override
        public void onBindingDied(ComponentName name) {
            log("✕ binding died");
            release();
            rebindSoon();
        }

        @Override
        public void onNullBinding(ComponentName name) {
            log("✕ null binding — is " + LedContract.PERMISSION_CONTROL
                    + " granted to the service?");
            binding = false;
            listener.onUnbound();
        }
    };

    private final IBinder.DeathRecipient deathRecipient = new IBinder.DeathRecipient() {
        @Override
        public void binderDied() {
            main.post(() -> {
                log("✕ binder died");
                service = null;
                bound = false;
                binding = false;
                listener.onUnbound();
                rebindSoon();
            });
        }
    };

    private void release() {
        ILedService current = service;
        service = null;
        if (current == null && !bound) {
            return;
        }
        try {
            if (current != null) {
                current.unregisterCallback(callback);
                IBinder binder = current.asBinder();
                if (binder != null) {
                    binder.unlinkToDeath(deathRecipient, 0);
                }
            }
        } catch (RemoteException error) {
            log("✕ unregisterCallback failed: " + error.getMessage());
        }
        if (bound || binding) {
            try {
                context.unbindService(connection);
            } catch (IllegalArgumentException error) {
                log("✕ unbindService: " + error.getMessage());
            }
        }
        bound = false;
        binding = false;
    }

    private void rebindSoon() {
        if (rebindPending || closed) {
            return;
        }
        rebindPending = true;
        main.postDelayed(() -> {
            rebindPending = false;
            if (!closed) {
                bind();
            }
        }, REBIND_DELAY_MS);
    }

    // ----------------------------------------------------------------- callbacks

    /**
     * One callback object for this client. The service keeps it in a
     * {@code RemoteCallbackList} and drops it when the binder dies, so this side
     * registers once per binding and unregisters in {@link #release()}.
     */
    private final ILedCallback callback = new ILedCallback.Stub() {
        @Override
        public void onStateChanged(LedState state) {
            main.post(() -> {
                if (!closed) {
                    listener.onState(state);
                }
            });
        }

        @Override
        public void onResult(int requestId, int code, String message, LedState state) {
            main.post(() -> deliverResult(requestId, code, message, state));
        }

        @Override
        public void onConnectionChanged(int transport, int status, String detail) {
            main.post(() -> {
                if (!closed) {
                    listener.onConnection(transport, status, detail);
                }
            });
        }
    };

    private void deliverResult(int requestId, int code, String message, LedState state) {
        if (closed) {
            return;
        }
        Pending request = pending.remove(requestId);
        listener.onResult(requestId, code, message, state);
        if (code == LedContract.ERROR_TIMEOUT && request != null && !request.retried) {
            // Protocol README asks for a timeout retry: re-issue the very same call.
            // The re-issue is a new request, so a timeout on it is retried as well —
            // the behaviour the sample had before this package was extracted.
            request.retried = true;
            log("→ retry " + request.label);
            Call call = request.call;
            String label = request.label;
            main.postDelayed(() -> {
                if (!closed) {
                    issue(label, call);
                }
            }, RETRY_DELAY_MS);
        }
    }

    // ------------------------------------------------------------------ requests

    /** Joins the board over Wi-Fi; v1 assumes the device is already on its own AP. */
    public void connectWifi(String ssid, String password) {
        issue("connectWifi " + ssid, service -> service.connectWifi(ssid, password));
    }

    /** Connects over BLE; an empty or null address means "last known device". */
    public void connectBle(String address) {
        boolean lastDevice = address == null || address.isEmpty();
        String label = lastDevice ? "connectBle (last device)" : "connectBle " + address;
        issue(label, service -> service.connectBle(lastDevice ? "" : address));
    }

    /** Drops the link. The service reports the new status through {@code onConnection}. */
    public void disconnect() {
        ILedService current = service;
        if (current == null) {
            log("✕ disconnect() — service not bound");
            return;
        }
        try {
            current.disconnect();
            log("→ disconnect()");
        } catch (RemoteException error) {
            log("✕ disconnect failed: " + error.getMessage());
        }
    }

    /**
     * Human-readable description of the live link, e.g.
     * {@code "BLE 68:EE:8F:92:FA:86 MTU 517"}.
     *
     * @return the description, or null when the call failed or nothing is bound
     */
    public String connectionInfo() {
        ILedService current = service;
        if (current == null) {
            return null;
        }
        try {
            return current.connectionInfo();
        } catch (RemoteException error) {
            log("✕ connectionInfo failed: " + error.getMessage());
            return null;
        }
    }

    /**
     * Cached board snapshot; immediate, no I/O.
     *
     * @return the snapshot, or null when the call failed or nothing is bound
     */
    public LedState getState() {
        ILedService current = service;
        if (current == null) {
            return null;
        }
        try {
            return current.getState();
        } catch (RemoteException error) {
            log("✕ getState failed: " + error.getMessage());
            return null;
        }
    }

    /**
     * Cached state as the board's {@code GET /api/v1/state} JSON.
     *
     * @return the JSON body, or null when the call failed or nothing is bound
     */
    public String getStateJson() {
        ILedService current = service;
        if (current == null) {
            return null;
        }
        try {
            return current.getStateJson();
        } catch (RemoteException error) {
            log("✕ getStateJson failed: " + error.getMessage());
            return null;
        }
    }

    /**
     * Cached device info as the board's {@code GET /api/v1/info} JSON.
     *
     * @return the JSON body, or null when the call failed or nothing is bound
     */
    public String getInfoJson() {
        ILedService current = service;
        if (current == null) {
            return null;
        }
        try {
            return current.getInfoJson();
        } catch (RemoteException error) {
            log("✕ getInfoJson failed: " + error.getMessage());
            return null;
        }
    }

    /**
     * Asks the service to poll the board; the answer arrives through
     * {@link ApiListener#onResult} and {@link ApiListener#onState}.
     *
     * @return the request id, or -1 when nothing is bound or the call failed
     */
    public int refresh() {
        return issue("refresh()", ILedService::refresh);
    }

    /**
     * Applies a partial state; only the fields marked in {@code changedMask} are sent.
     *
     * @param patch    the patch built with the {@code LedState} helpers
     * @param saveMode {@code LedContract.SAVE_AUTO}, {@code SAVE_NOW} or {@code SAVE_NONE}
     * @return the request id, or -1 when nothing is bound or the call failed
     */
    public int applyState(LedState patch, int saveMode) {
        return issue(applyStateLabel(patch), service -> service.applyState(patch, saveMode));
    }

    /**
     * Compatibility entry point for JSON clients: accepts
     * {@code {"op":"set","state":{...}}} or a bare state body.
     *
     * @return the request id, or -1 when nothing is bound or the call failed
     */
    public int applyJson(String json) {
        return issue("applyJson", service -> service.applyJson(json));
    }

    /**
     * Sets one LED.
     *
     * @param index    0..{@code ledCount - 1}
     * @param argb     colour, alpha ignored
     * @param saveMode {@code LedContract.SAVE_*}
     * @return the request id, or -1 when nothing is bound or the call failed
     */
    public int setPixel(int index, int argb, int saveMode) {
        return issue("setPixel " + index + " " + hex(argb),
                service -> service.setPixel(index, argb, saveMode));
    }

    /**
     * Replaces the whole palette; the length must equal {@code ledCount}.
     *
     * @return the request id, or -1 when nothing is bound or the call failed
     */
    public int setPixels(int[] pixels, int saveMode) {
        int count = pixels == null ? 0 : pixels.length;
        return issue("setPixels " + count + " colors",
                service -> service.setPixels(pixels, saveMode));
    }

    /**
     * Sets every LED to one colour.
     *
     * @return the request id, or -1 when nothing is bound or the call failed
     */
    public int setColor(int argb, int saveMode) {
        return issue("setColor " + hex(argb), service -> service.setColor(argb, saveMode));
    }

    /**
     * Sets the brightness.
     *
     * @param percent 0..100
     * @return the request id, or -1 when nothing is bound or the call failed
     */
    public int setBrightness(int percent, int saveMode) {
        return issue("setBrightness " + percent,
                service -> service.setBrightness(percent, saveMode));
    }

    /**
     * Sets the number of LEDs the board drives.
     *
     * @return the request id, or -1 when nothing is bound or the call failed
     */
    public int setLedCount(int count, int saveMode) {
        return issue("setLedCount " + count, service -> service.setLedCount(count, saveMode));
    }

    /**
     * Persists the current state on the board.
     *
     * @return the request id, or -1 when nothing is bound or the call failed
     */
    public int save() {
        return issue("save()", ILedService::save);
    }

    /**
     * Runs one AIDL write: logs the request line, keeps it for a TIMEOUT retry and
     * returns its id.
     *
     * @return the request id, or -1 when nothing is bound or the call failed
     */
    private int issue(String label, Call call) {
        ILedService current = service;
        if (current == null) {
            log("✕ " + label + " — service not bound");
            return -1;
        }
        try {
            int requestId = call.run(current);
            pending.put(requestId, new Pending(label, call));
            log("→ " + label + " (req " + requestId + ")");
            return requestId;
        } catch (RemoteException error) {
            log("✕ " + label + " — " + error.getMessage());
            return -1;
        }
    }

    // --------------------------------------------------------------------- log

    private void log(String line) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listener.onLog(line);
        } else {
            main.post(() -> listener.onLog(line));
        }
    }

    private static String applyStateLabel(LedState patch) {
        if (patch == null) {
            return "applyState";
        }
        if (patch.changedMask == LedState.MASK_ON) {
            return "applyState on=" + patch.on;
        }
        if (patch.changedMask == LedState.MASK_EFFECT) {
            return "applyState " + effectName(patch.effectType) + " " + patch.periodMs + "ms";
        }
        return "applyState mask " + patch.changedMask;
    }

    private static String effectName(int effectType) {
        switch (effectType) {
            case LedContract.EFFECT_BREATHE:
                return "breathe";
            case LedContract.EFFECT_FLOW:
                return "flow";
            default:
                return "static";
        }
    }

    private static String hex(int argb) {
        return String.format(Locale.US, "#%06X", 0xFFFFFF & argb);
    }
}
