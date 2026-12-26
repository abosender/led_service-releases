// Callbacks are oneway so the service never blocks on a slow client.
// Register with ILedService.registerCallback(); the service keeps the
// callbacks in a RemoteCallbackList and drops dead clients automatically.
package com.pega.ledservice.aidl;

import com.pega.ledservice.aidl.LedState;

oneway interface ILedCallback {
    /** Board state changed (poll result, set reply, reconnect). */
    void onStateChanged(in LedState state);

    /** Result of a write/refresh request. code 0 = OK, see LedContract. */
    void onResult(int requestId, int code, String message, in LedState state);

    /** Link state changed: transport (NONE/WIFI/BLE), status, detail. */
    void onConnectionChanged(int transport, int status, String detail);
}
