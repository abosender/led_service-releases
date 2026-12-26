# Architecture — layers and dependencies

Layers, one board. `api/`, `:aidl` and `:transport` are meant to be reused; the `ui/` package and the sample's link packages are demo.

```text
  ui/            sample only: Activity, ring view, swatches, colour wheel, preview
    |  may depend on
  api/LedClient  AIDL client: bind, callbacks, cached LedState
    |  depends only on :aidl + Android framework
  :aidl          ILedService, ILedCallback, LedState, LedContract
    |  implemented by
  :service       LedService: service process, polling, reconnect, cached state
    |  uses
  :transport     LedJson codec + WifiTransport / BleTransport (no UI, no R)
    |  HTTP /api/v1/*            or  BLE GATT (framed JSON)
  Xlightbox board
```

## Dependency rules

- `ui/` may depend on `api/` and on the `ControlLink` interface it holds. It never touches Binder,
  HTTP or GATT itself; the three link packages below `sample/` own that.
- `api/` depends only on `:aidl` and the Android framework (`Context`, `Intent`, `ServiceConnection`,
  `IBinder`, `Handler`). Nothing in `api/` references widgets, layouts or `R`.
- `:service` depends on `:aidl` plus `:transport`; it never references the client app or any UI.
- `transport/` has **no** UI and **no** `R` references — plain HTTP and BLE framing, reusable as is.
- `LedJson` (in `:transport`) is the only place that parses/serialises the wire JSON; `api/` sees
  `LedState` objects only.

## What to copy into your own app

| You want | Copy | Then |
|---|---|---|
| AIDL control | the `api/` package, or the `aidl/` module/AAR | add the `CONTROL` permission, `<queries>`, bind → [aidl-service.md](aidl-service.md) |
| Direct HTTP | the `:transport` module (`WifiTransport`) | the sample's `wifi/WifiLink` shows the call order → [web-api.md](web-api.md) |
| Direct BLE | the `:transport` module (`BleTransport`) | the sample's `ble/BleLink` shows scan → pair → MTU → poll → [ble-api.md](ble-api.md) |

`:service` is optional: install the APK if you want one owner of the link, or skip it and own the link
yourself. The wire protocol is identical on all three paths.

## One screen, three links

The sample's `modeSpinner` picks how the same UI reaches the board. All three answer with the same
`ControlLink` callbacks, so no widget code knows which one is live, and switching mode is swapping
one object. A switch always disconnects the old link (AIDL: `ILedService.disconnect()`, so the
service drops its own BLE or HTTP link) and shuts it down before the new link is created: the
firmware accepts one BLE central, so two live links would fight over the radio.

| Mode | Class | Path |
|---|---|---|
| `AIDL` | `sample/aidl/AidlLink` | `api/LedClient` → `:service` → `:transport` |
| `Wi-Fi direct` | `sample/wifi/WifiLink` | `sample/direct/DirectLink` → `WifiTransport` |
| `BLE direct` | `sample/ble/BleLink` | `sample/direct/DirectLink` → `BleTransport` |

`ControlLink` (interface + `Listener`) and `DirectLink` (one executor, 1.5 s state poll, error mapping)
are the whole difference between the three; the request bodies come from `LedJson` in every mode.

## What is demo-only

Layouts and string resources, `LedRingView`, `RainbowSwatchView`, `ColorWheelView`, `ColorPickerDialog`,
`PreviewController`, `CometFlow` (preview animation), and the sample Activity wiring. Deleting the whole
`ui/` package leaves `api/`, `:aidl` and `:service` building and working.
