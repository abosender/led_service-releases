# LED Service 1.0.6 — reference package

Android AIDL service that controls a Pega LED strip over Wi-Fi (HTTP) or BLE,
plus a sample app that shows the same control screen through three different
paths: **AIDL**, **Wi-Fi direct** and **BLE direct**.

Everything here is reference code. The protocols and the AIDL contract are the
deliverable; the sample UI exists only to make the calls visible.

![LED Service demo](docs/images/demo.gif)

## Firmware

Written against the customer build **2.2.9** (`v2.2.9-c1`). Earlier 2.2.x boards
work as well — what changed is the defaults, not the protocol.

| | 2.2.9 |
|---|---|
| LEDs lit at boot | **30**, adjustable 1–72 (`maxLedCount` 72; the palette still holds colours for all 72) |
| BLE bonds | **8** slots; `info.bonds` reports how many are stored (`-1` = store unreadable). A ninth device cannot pair, and an existing bond is never evicted |
| Unpaired indicator | all lit LEDs blink blue at 1 Hz until a device pairs |
| Bond recovery | `POST /api/v1/ble/reset` over the board Wi-Fi clears bonds only; holding **BOOT 8 s** also erases the settings |
| Firmware update | Wi-Fi OTA via `POST /api/v1/ota` (board AP, or the web page's firmware-update card); a bad image rolls back to the previous slot during the 10 s confirmation window |

The matching ESP32 image ships in this package:
`firmware/Xlightbox-firmware-2.2.9-c1.zip` (`bootloader.bin`, `partitions.bin`,
`boot_app0.bin`, `firmware.bin`, `flash.py`, `README.md`, `README.en.md`, `SHA256SUMS.txt`; `firmware.bin`
sha256 `b718dda06eede17315fa2fb92bedcfe5d2411c21283f66c26fd761f33f8953ba`).
Flash it with `python flash.py --port COM5` and press **RESET** once afterwards.
It is the same artifact as release
[v2.2.9-c1](https://github.com/abosender/esp32_led_controller/releases/tag/v2.2.9-c1)
(zip sha256 `ee0c5b942268d0705ec2bc681e3e070443bc77cb9eb1009abe0f745d4c34a87d`).
From 2.2.9 the board also accepts Wi-Fi OTA (`POST /api/v1/ota` over its own AP, or the
web page's firmware-update card); the first 2.2.9 install still needs USB.

## Download

Published artifacts live in the public releases repo (one branch per version):

```
https://github.com/abosender/led_service-releases/releases/download/v1.0.6/led_service-1.0.6.zip
```

The source repo stays private; this package and that branch contain the same files.

## Contents

| Path | What it is |
|---|---|
| `apk/ledservice-1.0.6.apk` | The service app (`com.pega.ledservice`). Install once, open it once, grant Bluetooth, start it |
| `apk/sample-1.0.6.apk` | Sample app (`com.pega.ledservice.sample`). Same screen, switch the API mode in the top bar |
| `aar/aidl-1.0.6.aar` | AIDL contract (`ILedService`, `ILedCallback`, `LedState`, `LedContract`) for your own app |
| `aar/transport-1.0.6.aar` | Optional HTTP/BLE transports + `LedJson` codec, used by the service and the direct sample modes |
| `docs/` | Integration guides: `README.md` (which path), `web-api.md`, `ble-api.md`, `aidl-service.md`, `architecture.md` |
| `docs/ubuntu/` | Linux side: `ubuntu.md` (5-minute setup), `linux-ble.md` (BlueZ agent, MTU, framing), `ledctl.py`, `command-builder.html` |
| `source/` | Complete Gradle project: `:aidl`, `:transport`, `:service`, `:sample` |
| `firmware/Xlightbox-firmware-2.2.9-c1.zip` | ESP32 image for firmware 2.2.9 (`bootloader.bin`, `partitions.bin`, `boot_app0.bin`, `firmware.bin`, `flash.py`, Chinese + English README) |
| `SHA256SUMS.txt` | Checksums of every file in this package |

## Three ways to integrate

| Path | What you need | Start with |
|---|---|---|
| **AIDL service** | Install/open the service APK once (Bluetooth permission + Start), `CONTROL` permission + `<queries>` in your manifest | `docs/aidl-service.md` |
| **Wi-Fi direct** | Join the board AP `Xlightbox` (WPA2, password at build time, public example `12345678`), allow cleartext HTTP to `192.168.4.1` | `docs/web-api.md` |
| **BLE direct** | Your own `BLUETOOTH_SCAN` / `BLUETOOTH_CONNECT`, request MTU 517, frames of MTU−11 bytes | `docs/ble-api.md` |

The service exists so an app without BLE permissions and without HTTP code can
still control the strip: bind `com.pega.ledservice`, call the AIDL methods, and
the service owns the radio.

## Quick start (5 minutes)

1. `adb install -r apk/ledservice-1.0.6.apk`
2. Open **LED Service** once → **Grant Bluetooth** → **Start service**.
   It auto-starts at boot afterwards and keeps a foreground notification.
3. `adb install -r apk/sample-1.0.6.apk`
4. Open **LED Service Sample**. In the top bar choose:
   - `AIDL` → tap **Wi-Fi** or **BLE**; the service connects.
   - `Wi-Fi direct` → only the Wi-Fi pill is shown; the tablet must already be
     on the `Xlightbox` AP.
   - `BLE direct` → only the BLE pill is shown; the sample asks for Bluetooth
     permission on first use.
5. Set a colour, brightness, LED count or an effect. The log panel (Show log)
   prints the exact request and reply (`→ setColor … (req 7)`, `← 0 OK rev 12`).

Changing the API mode disconnects the previous link first — the firmware
accepts one BLE central, so the old link must release the radio.

## Ubuntu / Linux CLI

The Linux side ships inside `docs/ubuntu/`: the CLI (`ledctl.py`, one Python file
over `bleak`), the browser command builder (`command-builder.html`) and its two
guides.

| File | What it covers |
|---|---|
| [`docs/ubuntu/ubuntu.md`](docs/ubuntu/ubuntu.md) | 5-minute setup: packages, BlueZ, first run |
| [`docs/ubuntu/linux-ble.md`](docs/ubuntu/linux-ble.md) | Why BlueZ needs an agent, pairing/`--forget`, MTU 517 and framing, `shell`/`batch`, troubleshooting |
| [`docs/ubuntu/ledctl.py`](docs/ubuntu/ledctl.py) | The CLI itself — copy it anywhere, `python3 ledctl.py …` |
| [`docs/ubuntu/command-builder.html`](docs/ubuntu/command-builder.html) | Open in a browser, pick colour/effect/LEDs, copy the generated command |

```bash
cd docs/ubuntu
chmod +x ledctl.py
./ledctl.py scan                                  # 8 s scan: address, name, RSSI
./ledctl.py info                                  # fw, ledCount/maxLedCount, bonds
./ledctl.py color '#FFAA46' --save auto           # whole strip, persisted
./ledctl.py ledcount 30                           # 1-72
./ledctl.py effect flow --period 1000 --tail 4
./ledctl.py shell                                 # one link, many commands
```

The first run bonds the board through `bluetoothctl` behind a long-lived agent
(bleak alone cannot pair on BlueZ); a board already bonded reconnects without it.
If pairing keeps failing, the board is probably holding a stale key: join its
Wi-Fi and `curl -X POST http://192.168.4.1/api/v1/ble/reset`, or hold **BOOT 8 s**.

## Build from source

Requires JDK 17 and Android SDK 36.

```bash
cd source
export ANDROID_HOME=$HOME/Android/Sdk
./gradlew :service:assembleDebug :sample:assembleDebug
```

Artifacts: `service/build/outputs/apk/debug/service-debug.apk`,
`sample/build/outputs/apk/debug/sample-debug.apk`.
The AIDL AAR: `./gradlew :aidl:assembleDebug` →
`aidl/build/outputs/aar/aidl-debug.aar`.

## What changed in 1.0.6

- First numbered customer drop aligned with firmware **2.2.8**: the guides and
  the sample describe a board that boots with 30 LEDs and keeps 8 bonds.
- Transport races fixed: a connect that is superseded by a newer one is dropped
  instead of fighting it, and a mode switch now waits for the previous link to
  report that it holds nothing before the new one opens — the service closes its
  BLE link behind a scan, so opening BLE direct too early used to die at GATT
  discovery.
- The sample header shows the **live link's** address and the board's firmware
  version, read from the connection itself (the info document carries the AP
  MAC, not the BLE address).

## Notes

- APKs are debug-signed. They share one debug key, which is why the
  `signature`-style permission can be replaced by `normal` for evaluation.
- `com.pega.ledservice.permission.CONTROL` is **normal** in this build; any
  local app that declares it can control the lights. Switch to `signature` in
  the service manifest for production.
- Wi-Fi uses cleartext HTTP to `192.168.4.1`; a client must set
  `android:usesCleartextTraffic="true"` or a matching network-security-config.
- LED count, effects, `phaseMs` and message limits are documented in `docs/`.
- The board's Wi-Fi password is compiled in (`include/secrets.h` in the
  firmware project, not part of this package).
