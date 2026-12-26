package com.pega.ledservice;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Starts the service after boot: foreground, disconnected, no BLE scan.
 * The service itself re-checks a Wi-Fi board when that was the last link.
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            return;
        }
        context.startForegroundService(
                new Intent(context, LedService.class).setAction(LedService.ACTION_BOOT));
    }
}
