package com.pega.ledservice;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.RemoteException;
import android.util.TypedValue;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.pega.ledservice.aidl.ILedCallback;
import com.pega.ledservice.aidl.ILedService;
import com.pega.ledservice.aidl.LedContract;
import com.pega.ledservice.aidl.LedState;
import com.pega.ledservice.transport.BlePermissions;

/**
 * Minimal control panel: status line, permission prompt and start/stop.
 * Real control UI lives in the sample app; this screen only keeps the service usable.
 */
public class SettingsActivity extends Activity {

    private static final int REQUEST_PERMISSIONS = 1;

    private TextView status;
    private TextView log;
    private Button grantButton;
    private ILedService service;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ILedService.Stub.asInterface(binder);
            try {
                service.registerCallback(callback);
            } catch (RemoteException error) {
                append("registerCallback failed: " + error.getMessage());
            }
            refreshStatus();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
            refreshStatus();
        }
    };

    private final ILedCallback callback = new ILedCallback.Stub() {
        @Override
        public void onStateChanged(LedState state) {
            append("state rev " + state.revision + " on=" + state.on
                    + " brightness=" + state.brightness + " ledCount=" + state.ledCount);
        }

        @Override
        public void onResult(int requestId, int code, String message, LedState state) {
            append("result #" + requestId + " code=" + code
                    + (message == null || message.isEmpty() ? "" : " " + message));
            refreshStatus();
        }

        @Override
        public void onConnectionChanged(int transport, int status, String detail) {
            append("link transport=" + transport + " status=" + status + " " + detail);
            refreshStatus();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int padding = dp(16);
        root.setPadding(padding, padding, padding, padding);

        TextView title = new TextView(this);
        title.setText("LED service");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        root.addView(title);

        status = new TextView(this);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        status.setPadding(0, dp(8), 0, dp(8));
        root.addView(status, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        grantButton = button("Grant Bluetooth permissions", view -> grantPermissions());
        root.addView(grantButton);
        root.addView(button("Start service", view -> startService()));
        root.addView(button("Stop service", view -> stopService()));
        root.addView(button("Connect Wi-Fi", view -> connectWifi()));
        root.addView(button("Connect BLE", view -> connectBle()));

        log = new TextView(this);
        log.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        log.setPadding(0, dp(8), 0, 0);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(log);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        refreshStatus();
        // Opening this screen is the whole setup step: ask as soon as it is visible,
        // so the customer never has to find the button. The prompt is posted because
        // a fresh install can reach here before the window is focused.
        root.post(this::grantPermissions);
    }

    @Override
    protected void onStart() {
        super.onStart();
        bindService(new Intent(LedContract.ACTION_BIND).setPackage(LedContract.SERVICE_PACKAGE),
                connection, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onStop() {
        if (service != null) {
            try {
                service.unregisterCallback(callback);
            } catch (RemoteException ignored) {
                // Service died; RemoteCallbackList drops the binder itself.
            }
        }
        try {
            unbindService(connection);
        } catch (IllegalArgumentException ignored) {
            // Never bound (bind failed at onStart).
        }
        service = null;
        super.onStop();
    }

    // ---------------------------------------------------------------- actions

    private void grantPermissions() {
        String[] missing = BlePermissions.missing(this);
        String[] wanted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ? new String[missing.length + 1]
                : missing;
        System.arraycopy(missing, 0, wanted, 0, missing.length);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            wanted[missing.length] = Manifest.permission.POST_NOTIFICATIONS;
        }
        if (wanted.length == 0) {
            append("permissions already granted");
            ensureForeground("permissions already granted");
            return;
        }
        requestPermissions(wanted, REQUEST_PERMISSIONS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQUEST_PERMISSIONS) {
            return;
        }
        boolean granted = true;
        for (int result : results) {
            granted &= result == PackageManager.PERMISSION_GRANTED;
        }
        if (!granted) {
            // BLUETOOTH_CONNECT is one of the checks, so the notification cannot be
            // posted yet: the service stays up without it and nothing is restarted.
            append("\u00b7 Bluetooth still missing: foreground service stays deferred");
            refreshStatus();
            return;
        }
        ensureForeground("Bluetooth granted");
    }

    /**
     * Asks the running service to retry the foreground handshake. The service was
     * created before the grant, so it runs without a notification until this call;
     * nothing is restarted, and the request is a no-op when it is already foreground.
     */
    private void ensureForeground(String reason) {
        if (service == null) {
            // Not bound yet: the binding itself retries the handshake in onBind.
            append(reason + " · service not bound");
            refreshStatus();
            return;
        }
        try {
            service.ensureForeground();
            append(reason + " · foreground service requested");
        } catch (RemoteException error) {
            append("ensureForeground failed: " + error.getMessage());
        }
        refreshStatus();
    }

    private void startService() {
        if (BlePermissions.granted(this)) {
            startForegroundService(new Intent(this, LedService.class));
        } else {
            // startForegroundService would require a notify-within-5s handshake that
            // Android 14+ refuses without BLUETOOTH_CONNECT: start plainly instead and
            // let onBind/the grant post the notification.
            startService(new Intent(this, LedService.class));
            append("\u00b7 Bluetooth missing: starting without the foreground notification");
        }
        append("start requested");
        refreshStatus();
    }

    private void stopService() {
        stopService(new Intent(this, LedService.class));
        service = null;
        append("stop requested");
        refreshStatus();
    }

    private void connectWifi() {
        if (service == null) {
            append("service not bound");
            return;
        }
        try {
            // The device must already be on the board AP; the service cannot join it.
            int requestId = service.connectWifi("Xlightbox", "");
            append("connectWifi #" + requestId);
        } catch (RemoteException error) {
            append("connectWifi failed: " + error.getMessage());
        }
    }

    private void connectBle() {
        if (service == null) {
            append("service not bound");
            return;
        }
        try {
            int requestId = service.connectBle("");
            append("connectBle #" + requestId);
        } catch (RemoteException error) {
            append("connectBle failed: " + error.getMessage());
        }
    }

    // ---------------------------------------------------------------- status

    private void refreshStatus() {
        runOnUiThread(() -> {
            updateGrantButton();
            if (service == null) {
                status.setText("Service not bound");
                return;
            }
            try {
                status.setText(service.connectionInfo()
                        + "\napi " + service.apiVersion()
                        + " · features 0x" + Integer.toHexString(service.features())
                        + "\nBLE permissions: " + (BlePermissions.granted(this) ? "granted" : "missing"));
            } catch (RemoteException error) {
                status.setText("Service gone: " + error.getMessage());
            }
        });
    }

    /** The grant button is the granted state: nothing left to ask for once granted. */
    private void updateGrantButton() {
        if (grantButton == null) {
            return;
        }
        boolean granted = BlePermissions.granted(this);
        grantButton.setText(granted ? "Bluetooth granted" : "Grant Bluetooth permissions");
        grantButton.setEnabled(!granted);
    }

    private void append(String line) {
        runOnUiThread(() -> {
            String text = log.getText().toString();
            log.setText(line + (text.isEmpty() ? "" : "\n" + text));
        });
    }

    private Button button(String label, android.view.View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(label);
        button.setOnClickListener(listener);
        return button;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
