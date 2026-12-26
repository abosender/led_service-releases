package com.pega.ledservice.sample.direct;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import com.pega.ledservice.aidl.LedContract;
import com.pega.ledservice.aidl.LedState;
import com.pega.ledservice.sample.ControlLink;
import com.pega.ledservice.transport.BleTransport;
import com.pega.ledservice.transport.HttpException;
import com.pega.ledservice.transport.LedJson;
import com.pega.ledservice.transport.LedTransport;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * {@link ControlLink} mode "direct": the sample app talks to the board itself,
 * with no service in between.
 *
 * <p>{@link WifiLink} and {@link BleLink} only supply {@link #open()}, the
 * handshake that returns a ready {@link LedTransport}. Everything else is shared
 * and mirrors the LED Service: one worker thread for the blocking calls, a 1.5 s
 * state poll, and the same error codes.
 *
 * <p>{@link LedTransport} is synchronous and serialises its own requests, so every
 * call runs on the single worker thread. The poll is a main-thread beat that
 * submits one read: a write the user just made waits for that read, never for a
 * sleeping thread.
 */
public abstract class DirectLink implements ControlLink {

    /** Same cadence as the service's own poller. */
    private static final long POLL_MS = 1500L;

    protected final Context context;
    protected final Listener listener;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    /** The live link; null while disconnected. */
    private volatile LedTransport transport;
    /** True between a successful connect and disconnect/shutdown; main thread only. */
    private boolean polling;
    /**
     * Bumped by every {@link #disconnect()}/{@link #shutdown()}. A connect that was
     * still running its blocking {@link #open()} compares against the value it
     * started with and drops its result, so a cancelled attempt never reports
     * CONNECTED or leaves a live transport behind.
     */
    private int epoch;
    private volatile String stateJson = "";
    private volatile String infoJson = "";

    /** One poll beat: submit a read, come back 1.5 s later. */
    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            LedTransport link = transport;
            if (!polling || link == null) {
                return;
            }
            worker.execute(() -> read(link));
            main.postDelayed(this, POLL_MS);
        }
    };

    protected DirectLink(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    /** The {@code LedContract.TRANSPORT_*} this link stands for. */
    protected abstract int transportId();

    /** Opens and verifies the session; runs on the worker thread and may block. */
    protected abstract LedTransport open() throws IOException;

    // ---------------------------------------------------------------- control link

    @Override
    public void bindOrConnect() {
        // Nothing to bind: the pill opens this link, so picking a mode is offline.
        listener.onConnection(LedContract.TRANSPORT_NONE, LedContract.CONN_DISCONNECTED, "");
    }

    /**
     * Stops the poll, closes the transport and reports {@code DISCONNECTED}; the
     * instance is dead afterwards. Safe to call when nothing was ever opened and
     * more than once, so a mode switch can always tear down unconditionally.
     */
    @Override
    public void shutdown() {
        epoch++;
        stopPolling();
        LedTransport link = transport;
        transport = null;
        main.removeCallbacksAndMessages(null);
        close(link);
        worker.shutdown();
        listener.onConnection(LedContract.TRANSPORT_NONE, LedContract.CONN_DISCONNECTED, "");
    }

    /** Opens the link on the worker thread, reports it, then starts the poll. */
    protected final void connect(String detail) {
        if (transport != null) {
            log("already connected · " + connectionInfo());
            return;
        }
        final int attempt = epoch;
        listener.onConnection(transportId(), LedContract.CONN_CONNECTING, detail);
        worker.execute(() -> {
            LedTransport link = null;
            try {
                link = open();
                // info() first: it proves the board answers before the poll starts.
                infoJson = link.info().toString();
                stateJson = link.state().toString();
            } catch (IOException | RuntimeException error) {
                close(link);
                if (attempt == epoch) {
                    fail("connect", null, error, false);
                }
                return;
            }
            final LedTransport opened = link;
            transport = opened;
            LedState state = LedJson.parseState(stateJson);
            String ready = opened.describe();
            main.post(() -> {
                if (attempt != epoch) {
                    // Disconnected or shut down while open() was still blocking.
                    if (transport == opened) {
                        transport = null;
                    }
                    close(opened);
                    return;
                }
                listener.onLog("→ " + ready);
                listener.onConnection(transportId(), LedContract.CONN_CONNECTED, ready);
                listener.onState(state);
                polling = true;
                main.postDelayed(poll, POLL_MS);
            });
        });
    }

    @Override
    public void disconnect() {
        epoch++;
        stopPolling();
        LedTransport link = transport;
        transport = null;
        close(link);
        log("disconnect");
        listener.onConnection(LedContract.TRANSPORT_NONE, LedContract.CONN_DISCONNECTED, "Disconnected");
    }

    @Override
    public String connectionInfo() {
        LedTransport link = transport;
        return link == null ? "" : link.describe();
    }

    // ---------------------------------------------------------------- requests

    /** Accepts {@code {"op":"set","state":{…}}} or a bare state body, as the service does. */
    @Override
    public int applyJson(String json) {
        JSONObject body = bodyOf(json);
        if (body == null) {
            return report(LedContract.ERROR_INVALID_ARGUMENT, "json is not an object");
        }
        LedTransport link = transport;
        if (link == null || !link.isConnected()) {
            return report(LedContract.ERROR_NOT_CONNECTED, "Not connected");
        }
        worker.execute(() -> write(link, body));
        return LedContract.ERROR_OK;
    }

    @Override
    public int refresh() {
        LedTransport link = transport;
        if (link == null || !link.isConnected()) {
            return report(LedContract.ERROR_NOT_CONNECTED, "Not connected");
        }
        worker.execute(() -> read(link));
        return LedContract.ERROR_OK;
    }

    @Override
    public String getStateJson() {
        return stateJson;
    }

    @Override
    public String getInfoJson() {
        return infoJson;
    }

    // ---------------------------------------------------------------- worker

    /** {@code POST /api/v1/state} (Wi-Fi) or {@code {"op":"set"}} (BLE): one body, one reply. */
    private void write(LedTransport link, JSONObject body) {
        try {
            String reply = link.update(body).toString();
            stateJson = reply;
            LedState state = LedJson.parseState(reply);
            main.post(() -> {
                if (isCurrent(link)) {
                    listener.onState(state);
                    listener.onResult(LedContract.ERROR_OK, "", state);
                }
            });
        } catch (IOException | RuntimeException error) {
            fail("write", link, error, false);
        }
    }

    /** One state read; a failure retires the link, like the service does. */
    private void read(LedTransport link) {
        try {
            String json = link.state().toString();
            stateJson = json;
            LedState state = LedJson.parseState(json);
            main.post(() -> {
                if (isCurrent(link)) {
                    listener.onState(state);
                }
            });
        } catch (IOException | RuntimeException error) {
            close(link);
            fail("poll", link, error, true);
        }
    }

    /**
     * Reports a failed call on the main thread, in the service's wording. The link is
     * retired when it is gone ({@code NOT_CONNECTED}) or when a poll failed; a
     * rejected body only reports its code.
     */
    private void fail(String what, LedTransport link, Exception error, boolean pollFailed) {
        int code = codeOf(error);
        String message = messageOf(error, code);
        boolean drop = pollFailed || code == LedContract.ERROR_NOT_CONNECTED;
        main.post(() -> {
            if (link != null && !isCurrent(link)) {
                return;
            }
            if (drop) {
                stopPolling();
                transport = null;
                listener.onConnection(transportId(), LedContract.CONN_ERROR, message);
            }
            listener.onLog("✕ " + what + " · " + message);
            listener.onResult(code, message, LedJson.parseState(stateJson));
        });
    }

    // ---------------------------------------------------------------- helpers

    private void stopPolling() {
        polling = false;
        main.removeCallbacks(poll);
    }

    /** True while {@code link} is still the live one; drops replies from a closed session. */
    private boolean isCurrent(LedTransport link) {
        return polling && transport == link;
    }

    private void close(LedTransport link) {
        if (link == null) {
            return;
        }
        try {
            worker.execute(link::close);
        } catch (RuntimeException ignored) {
            // Worker already shut down: the session dies with the process.
        }
    }

    /** Refuses a call without a link: one log line plus one result, like the service. */
    private int report(int code, String message) {
        log("✕ " + message);
        listener.onResult(code, message, LedJson.parseState(stateJson));
        return code;
    }

    /** Logs a call this mode cannot serve and answers with INVALID_ARGUMENT. */
    protected final void unsupported(String what) {
        report(LedContract.ERROR_INVALID_ARGUMENT, what + " is not available in this mode");
    }

    /** One diagnostic line, moved to the main thread for the log pane. */
    protected final void log(String line) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            listener.onLog(line);
        } else {
            main.post(() -> listener.onLog(line));
        }
    }

    /** {@code {"op":"set","state":{…}}} or a bare body: both are the state object. */
    private static JSONObject bodyOf(String json) {
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        try {
            JSONObject root = new JSONObject(json);
            JSONObject state = root.optJSONObject("state");
            return state != null ? state : root;
        } catch (JSONException error) {
            return null;
        }
    }

    // ---------------------------------------------------------------- errors

    /** Same mapping as the service: the protocol answer first, the transport second. */
    static int codeOf(Throwable error) {
        int status = statusOf(error);
        if (status > 0) {
            if (status == 400 || status == 413) {
                return LedContract.ERROR_INVALID_ARGUMENT;
            }
            if (status == 503) {
                return LedContract.ERROR_STORAGE;
            }
            return error instanceof HttpException
                    ? LedContract.ERROR_INTERNAL : LedContract.ERROR_PROTOCOL;
        }
        if (error instanceof SecurityException) {
            return LedContract.ERROR_PERMISSION;
        }
        if (error instanceof SocketTimeoutException || error instanceof InterruptedIOException) {
            return LedContract.ERROR_TIMEOUT;
        }
        if (error instanceof IOException) {
            String text = String.valueOf(error.getMessage()).toLowerCase(Locale.US);
            return text.contains("timed out") || text.contains("timeout")
                    ? LedContract.ERROR_TIMEOUT : LedContract.ERROR_NOT_CONNECTED;
        }
        return LedContract.ERROR_INTERNAL;
    }

    /** HTTP status of a rejected request, or 0 when the transport itself failed. */
    private static int statusOf(Throwable error) {
        if (error instanceof HttpException) {
            return ((HttpException) error).status;
        }
        if (error instanceof BleTransport.BleException) {
            return ((BleTransport.BleException) error).status;
        }
        return 0;
    }

    private static String messageOf(Throwable error, int code) {
        String message = error.getMessage();
        if (message != null && !message.isEmpty()) {
            return message;
        }
        return code == LedContract.ERROR_TIMEOUT ? "Timed out" : "Link failed";
    }
}
