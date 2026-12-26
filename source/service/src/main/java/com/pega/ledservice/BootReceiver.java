package com.pega.ledservice;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.util.Log;

/**
 * Starts the service after boot: foreground, disconnected, no BLE scan.
 * The service itself re-checks a Wi-Fi board when that was the last link.
 *
 * <p>A {@code connectedDevice} foreground service is refused on Android 14+ while
 * {@code BLUETOOTH_CONNECT} is not granted, and a receiver has no way to ask for
 * it. Starting the service anyway would only kill it in {@code onCreate}, so the
 * boot start is skipped until the user grants Bluetooth in the settings screen —
 * the next bind, start or {@code ensureForeground()} posts the notification then.
 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "BootReceiver";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            return;
        }
        if (!canStartForeground(context)) {
            Log.i(TAG, "\u00b7 boot: BLUETOOTH_CONNECT missing, service start skipped");
            return;
        }
        try {
            context.startForegroundService(
                    new Intent(context, LedService.class).setAction(LedService.ACTION_BOOT));
        } catch (RuntimeException error) {
            // Background-FGS launch restriction: the service starts on the next bind.
            Log.w(TAG, "boot: startForegroundService refused: " + error.getMessage());
        }
    }

    /** False only when the connectedDevice type cannot be posted yet (Android 12+). */
    private static boolean canStartForeground(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            // BLUETOOTH_CONNECT does not exist before Android 12; the legacy
            // permissions are install-time and the type is not gated.
            return true;
        }
        return context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }
}
