# AIDL service — `com.pega.ledservice`

A separate APK owns the Wi-Fi/BLE link, polling, reconnects and cached state; your app binds over Binder
and needs no BLE permission. Requires that APK installed; `minSdk 26`.

## Prerequisites checklist

1. Install the `com.pega.ledservice` APK.
2. **Open it at least once** and grant Bluetooth permissions (`BLUETOOTH_SCAN`/`CONNECT`) on
   Android 12+, then Start the service. It also auto-starts at boot afterwards.
3. Declare both entries in your client Manifest:
   ```xml
   <uses-permission android:name="com.pega.ledservice.permission.CONTROL" />
   <queries>
       <package android:name="com.pega.ledservice" />
   </queries>
   ```
   Without `<queries>`, Android 11+ blocks the bind (`AppsFilter … BLOCKED`) — which looks like
   "service not installed" (`bindService` returns `false`).
4. Bind with `Intent("com.pega.ledservice.BIND").setPackage("com.pega.ledservice")`.

A client **cannot** grant the service's Bluetooth permissions for it; that grant happens in the service
app itself (step 2).

## When to use it

- Several apps must share one board without fighting over the BLE central slot or the AP.
- Your app must not ask for BLE permissions or implement the 2 KB / MTU-517 rules.
- You want one owner of the link and a JSON-free API surface.

## Dependency
Copy the `aidl/` module or its AAR: `ILedService.aidl`, `ILedCallback.aidl`, `LedState.aidl`, `LedState.java`,
`LedContract.java`. Nothing else is needed.

`implementation project(':ledservice-aidl')` — or `implementation files('libs/aidl-release.aar')`

## Manifest
Both entries are shown in checklist step 3. `CONTROL` is **normal** (granted at install, no prompt);
`<queries>` is needed on Android 11+ — without it the bind is blocked and `bindService` returns `false`.

## Bind
```java
Intent i = new Intent(LedContract.ACTION_BIND).setPackage(LedContract.SERVICE_PACKAGE);
bindService(i, new ServiceConnection() {
    @Override public void onServiceConnected(ComponentName n, IBinder b) {
        led = ILedService.Stub.asInterface(b);
        led.registerCallback(callback);
        led.connectBle("");                  // "" = last known board
    }
    @Override public void onServiceDisconnected(ComponentName n) {
        led = null;                          // service died: rebind
    }
}, BIND_AUTO_CREATE);
```

`bindService` returns `false` when the APK is missing; `getState()` is a cache read and never blocks.

## LedState
| Field | Type | Meaning |
|---|---|---|
| `on` / `brightness` | boolean / int | Power; 0–100 global ceiling |
| `ledCount` / `pixels` | int / int[] | Active LEDs 1–72; ARGB palette of that length |
| `effectType` | int | 0 static, 1 breathe, 2 flow |
| `periodMs` / `minPercent` / `maxPercent` | int | 500–60000; 0–100 (`maxPercent` 100) |
| `tail` / `curve` / `gamma` | int / int / float | 1..`ledCount`; 0–4; 0.5–3.0 |
| `phaseMs` / `revision` / `saved` | int / int / bool | Read-only in replies |

Constants: `EFFECT_*`, `CURVE_*`, `SAVE_AUTO/NOW/NONE`, `TRANSPORT_*`, `CONN_*` in `LedContract`.

## Hybrid API
Writes return a `requestId` and report through `onResult`; reads are synchronous cache hits.

- Colour/brightness/count/LEDs → `setColor(argb, save)`, `setBrightness(percent, save)`, `setLedCount(count, save)`, `setPixel(index, argb, save)`, `setPixels(int[], save)`.
- Effect bundles → one atomic `applyState(patch, save)` from a factory; it carries `on`, `brightness`,
  `ledCount` (when masked) and the effect fields, but no pixels — use `setPixels` for colours.
- Link → `connectWifi(ssid, password)` (AP already joined), `connectBle(address)`, `disconnect()`.
- Compat → `getStateJson()` / `getInfoJson()` return the HTTP documents; `applyJson(json)` takes `{"op":"set","state":{...}}` or a bare body.
```java
int a = led.setColor(0xFFFFAA46, LedContract.SAVE_AUTO);
int b = led.setPixel(3, 0xFF55AAFF, LedContract.SAVE_NONE);
int c = led.applyState(LedState.effectFlow(2000, 8, 1.8f, LedContract.CURVE_LINEAR), LedContract.SAVE_NOW);
```

## Callbacks and errors
```java
void onStateChanged(in LedState state);                       // all three are oneway
void onResult(int requestId, int code, String message, in LedState state);
void onConnectionChanged(int transport, int status, String detail);
```
| `code` | Constant | Action |
|---|---|---|
| 0 | `ERROR_OK` | Done |
| 1 | `ERROR_INVALID_ARGUMENT` | Fix the value; nothing applied |
| 2 | `ERROR_NOT_CONNECTED` | Connect first |
| 3 | `ERROR_TIMEOUT` | Re-read state, retry once |
| 4 | `ERROR_STORAGE` | Applied, not saved — do not report `saved:true` |
| 5 | `ERROR_PROTOCOL` | Reconnect and re-read |
| 6 / 7 | `ERROR_PERMISSION` / `ERROR_INTERNAL` | 6 is reserved; 7: report with `connectionInfo()` |

## Boot and Bluetooth
`BOOT_COMPLETED` starts the foreground service in `DISCONNECTED`; it never scans BLE at boot and does one
`GET /info` only if the last link was Wi-Fi. Bluetooth permissions are granted **once, in the service
app** (checklist step 2) — your client needs none. The service polls every 1.5 s while a client is
registered.

On Android 14+, a `connectedDevice` foreground service is refused until `BLUETOOTH_CONNECT` is granted,
so a service created before the grant (first install, boot receiver, a client binding first) runs
**without its notification** instead of crashing: it binds, answers AIDL and connects normally. Open the
service app, tap **Grant Bluetooth permissions**, and the notification appears without a restart — or
call `ensureForeground()` yourself; it is idempotent and exists for exactly that handshake. The boot
receiver skips the start until the permission is there.

## Recipes

Snippets assume a live handle in `service`, a registered callback, and `com.pega.ledservice.aidl` imports:

```java
ILedService service;   // = ILedService.Stub.asInterface(binder) in onServiceConnected
```

Writes return a `requestId` at once and answer through `onResult`; reads are cache hits. `saveMode`:
`SAVE_AUTO` saves ~1 s after changes stop, `SAVE_NOW` replies after the write, `SAVE_NONE` keeps it in RAM
and cancels a pending auto-save (use it while a value is still being dragged).

### 1. Bind and read the device info
```java
bindService(new Intent(LedContract.ACTION_BIND).setPackage(LedContract.SERVICE_PACKAGE),
        connection, BIND_AUTO_CREATE);
// onServiceConnected: service = ILedService.Stub.asInterface(b); service.registerCallback(callback);
String info = service.getInfoJson();   // cached GET /api/v1/info
// "firmwareVersion":"2.2.8", "ledCount":30, "maxLedCount":72, "bonds":1
```
Proves the service is installed, bound and has talked to a board · request: cached `GET /info`; it stays
empty until the first poll or link, so call `refresh()` if you need it filled now.

`deviceId` in that body is the board's **AP MAC** (what the phone shows in Wi-Fi settings), not its BLE
address: the two differ in the last octet only, and the info document does not carry the BLE address at
all. Take it from `onConnectionChanged`'s `detail`, e.g. `BLE E8:3D:C1:8E:D9:86 · -62 dBm · MTU 517`,
whenever the header or log has to name the radio the client is actually talking to. The sample's header
reads `rev N · fw X · <BLE address from the link>`, and shows no address while nothing is connected.

### 2. Read the state once
```java
LedState s = service.getState();                 // cache hit, no I/O
boolean on = s.on;                               // power
int brightness = s.brightness;                   // 0-100 global ceiling
int ledCount = s.ledCount;                       // 1-72
int[] pixels = s.pixels;                         // ARGB[ledCount], null before the first poll
int effectType = s.effectType, periodMs = s.periodMs, tail = s.tail, curve = s.curve;
float gamma = s.gamma;                           // 0.5-3.0
int phaseMs = s.phaseMs, revision = s.revision;  // read-only phase, change counter
boolean saved = s.saved;                         // true = board flash matches this state
String json = service.getStateJson();            // same body as GET /api/v1/state
```
Snapshot of everything the board last reported · request: none, both calls read the service cache.

### 3. All LEDs one colour
```java
int req = service.setColor(0xFFFF8A3D, LedContract.SAVE_NOW);
```
Paints every active LED · request `{"color":"#FF8A3D","save":"now"}`.

### 4. One LED only
```java
int req = service.setPixel(71, 0xFF00FF00, LedContract.SAVE_NONE);
```
Touches a single pixel, nothing persisted yet · request `{"pixels":[{"index":71,"color":"#00FF00"}],"save":"none"}`.
`index` is `0..ledCount-1` (71 = last LED on a 72-pixel strip); out of range is `ERROR_INVALID_ARGUMENT`.

### 5. Whole palette
```java
int ledCount = service.getState().ledCount;
int[] colors = new int[ledCount];                              // length MUST equal ledCount
for (int i = 0; i < ledCount; i++) colors[i] = (i % 2 == 0) ? 0xFFFF0000 : 0xFF0000FF;
int req = service.setPixels(colors, LedContract.SAVE_AUTO);
```
Sends a per-LED array in one request · request `{"pixels":[{"index":0,"color":"#FF0000"},…],"save":"auto"}`; a wrong length is `ERROR_INVALID_ARGUMENT`.

### 6. Change the LED count
```java
int req = service.setLedCount(30, LedContract.SAVE_NOW);
```
Lights only the first 30 · request `{"ledCount":30,"save":"now"}`. Colours at index 30..71 stay stored
on the board and return on `setLedCount(72, LedContract.SAVE_AUTO)`.

### 7. Brightness
```java
int req = service.setBrightness(50, LedContract.SAVE_AUTO);
```
Dims the output, not the palette · request `{"brightness":50,"save":"auto"}`; `0..100` is a ceiling
applied at output, so the stored pixels are untouched.

### 8. Effect: static
```java
int req = service.applyState(LedState.effectStatic(), LedContract.SAVE_AUTO);
```
Stops breathing/flow and holds the stored colours · request `{"effect":{"type":"static"},"save":"auto"}`.

### 9. Effect: breathe
```java
int req = service.applyState(
        LedState.effectBreathe(1500, 0, LedContract.CURVE_COSINE), LedContract.SAVE_AUTO);
```
Fades the colours between a floor and full brightness · request `{"effect":{"type":"breathe","periodMs":1500,"minPercent":0,"maxPercent":100,"curve":4},"save":"auto"}`.
`periodMs` 500-60000, `minPercent` 0-100, `curve` any `CURVE_*` (4 = cosine).

### 10. Effect: flow
```java
int req = service.applyState(
        LedState.effectFlow(1000, 4, 0.9f, LedContract.CURVE_LINEAR), LedContract.SAVE_AUTO);
```
Runs a moving head with a fading tail · request `{"effect":{"type":"flow","periodMs":1000,"tail":4,"gamma":0.9,"curve":0},"save":"auto"}`.
`tail` is 1..`ledCount` and `gamma` 0.5-3.0; flow colours come from the current `pixels`, so `setPixels` first.

### 11. Power
```java
int req = service.applyState(LedState.on(false), LedContract.SAVE_AUTO);
```
Turns the strip off, keeping colours and effect · request `{"on":false,"save":"auto"}`;
`LedState.on(true)` restores the same content.

### 12. JSON compatibility
```java
int a = service.applyJson("{\"color\":\"#FFAA46\",\"save\":\"now\"}");
int b = service.applyJson(
        "{\"op\":\"set\",\"state\":{\"brightness\":50,\"effect\":{\"type\":\"static\"},\"save\":\"auto\"}}");
```
Reuses an HTTP client body over Binder · request: the body verbatim. Both a bare state body and the
`{"op":"set","state":{…}}` wrapper parse like `POST /api/v1/state`; bad JSON is `ERROR_INVALID_ARGUMENT`.

### 13. Handle the callbacks
```java
private final ILedCallback.Stub callback = new ILedCallback.Stub() {
    @Override public void onResult(int requestId, int code, String message, LedState state) {
        if (code == LedContract.ERROR_OK) return;              // 0 = applied
        if (code == LedContract.ERROR_TIMEOUT) return;         // re-read state, retry once
    }
    @Override public void onStateChanged(LedState state) {      // poll result, set reply, reconnect
    }
    @Override public void onConnectionChanged(int transport, int status, String detail) {
        // TRANSPORT_WIFI/BLE, CONN_*, detail e.g. "BLE 68:EE:8F:92:FA:86 MTU 517"
    }
};
service.registerCallback(callback);        // once per binding
service.unregisterCallback(callback);      // before unbinding
```
Wires the three oneway callbacks · request: none. They arrive on a binder thread, so post to your own
looper before touching app state, and map every non-zero `code` with the table above.

`LedClient` in the sample (`sample/…/api/LedClient.java`) wraps all of this — binding, `linkToDeath` with
one automatic rebind, main-thread callback dispatch, the one-shot TIMEOUT retry and `→ … (req N)` logging.
It is a convenience, not a requirement: your app may call `ILedService` directly as shown, and taking the
helper means copying that one file plus the `:aidl` module.

The sample can also reach the same board without the service: its `modeSpinner` switches the identical
screen to `Wi-Fi direct` or `BLE direct` (`WifiTransport`/`BleTransport` in `:transport`), which is the
quickest way to compare a service-owned link against one your app owns itself.

## Acceptance checklist

Run this against your app and the device before shipping.

- [ ] On a clean device, the client binds and `getInfoJson()` returns `"firmwareVersion":"2.2.8"` (or newer) with `ledCount` (30 by default), `maxLedCount` and `bonds`.
- [ ] Wi-Fi: `setColor` → `onResult` code 0 and the strip changes colour.
- [ ] BLE: `connectBle` → link reports MTU 517; a 72-pixel `setPixels` is 5 frames; `getState` returns 72 pixels.
- [ ] `setPixel(71, …)` changes only the last LED.
- [ ] `applyState(LedState.brightness(50), …)` does not change colours.
- [ ] `applyJson` accepts both `{"op":"set","state":{…}}` and a bare state body.
- [ ] Killing the BLE link gives `onConnectionChanged(ERROR)`; after reconnect the state is pushed again.
- [ ] Killing the service makes the client `linkToDeath`/`onUnbound` fire and re-bind succeeds.
- [ ] `adb shell dumpsys activity services com.pega.ledservice` shows the service with `isForeground=true`.

For the last item, run that `adb` command while your app is bound and look for `isForeground=true` in the
`com.pega.ledservice` block; a missing record means your client reached another process (wrong package).

A passing run looks like this in the log: every write prints `→ setColor #FF8A3D (req 7)` and its reply
`← 0 OK rev 12`, one `← 0 OK` line per request, with `revision` only ever growing.
