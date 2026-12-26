package com.pega.ledservice.transport;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

import java.util.ArrayList;
import java.util.List;

/**
 * Runtime permissions required by {@link BleTransport}.
 *
 * Android 12 (API 31) replaced location access for BLE scanning with the
 * BLUETOOTH_SCAN / BLUETOOTH_CONNECT permission pair; older releases still need
 * ACCESS_FINE_LOCATION plus location services enabled to see scan results.
 * The manifest declares BLUETOOTH / BLUETOOTH_ADMIN as install-time only
 * (maxSdkVersion 30), so they never appear in this list.
 */
public final class BlePermissions {

    private BlePermissions() {
    }

    /** Permissions to request before scanning or connecting, for the running SDK level. */
    public static String[] required() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new String[] {
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT
            };
        }
        return new String[] { Manifest.permission.ACCESS_FINE_LOCATION };
    }

    /** Subset of {@link #required()} that is not granted yet; empty when ready. */
    public static String[] missing(Context context) {
        List<String> missing = new ArrayList<>();
        for (String permission : required()) {
            if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                missing.add(permission);
            }
        }
        return missing.toArray(new String[0]);
    }

    /** True when every permission in {@link #required()} is already granted. */
    public static boolean granted(Context context) {
        return missing(context).length == 0;
    }
}
