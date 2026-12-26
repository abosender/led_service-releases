# LED Service — client documentation

Control an Xlightbox board from your own app. The board exposes one state, one validator, and one
saved configuration; the last update the board actually applies wins, whichever path sent it.

| | [Web API](web-api.md) | [BLE API](ble-api.md) | [AIDL service](aidl-service.md) |
|---|---|---|---|
| Transport | HTTP over the board AP | GATT, encrypted (Just Works) | Binder to `com.pega.ledservice` |
| Platform | anything with a socket | anything with a BLE central | Android only, `minSdk 26` |
| Board AP needed? | yes — join `Xlightbox` | no, the AP stays up for others | depends on the link the service holds |
| BLE permission in your app? | no | yes — scan/connect + pairing | no |
| Who owns the link | your app | your app | the service app |
| Clients at once | up to 4 Wi-Fi clients | 1 BLE central | many apps, one link |
| You implement | POST JSON | JSON + frame split/reassembly | call setters, handle callbacks |
| Good for | tooling, setup, batch updates | phone apps that keep their Wi-Fi | several apps, or a BLE-free client |

## Pick one

The sample app's UI is illustrative only; the API surface is the `api/LedClient` wrapper, the HTTP
endpoints, or the BLE GATT protocol. Layering and dependency rules: [architecture.md](architecture.md).

- **Web API** — simplest: POST JSON, no framing. Watch the 4096-byte body cap and raise your HTTP
  client's 2 KB default POST limit. → [web-api.md](web-api.md)
- **BLE API** — no AP switch, but you split JSON into 506-byte frames at MTU 517 and reassemble the
  indication stream yourself. → [ble-api.md](ble-api.md)
- **Linux CLI** — `ubuntu/ledctl.py`, one Python file over `bleak`: scan, state, colour, pixels, effect.
  Quick start for Ubuntu: → [ubuntu/ubuntu.md](ubuntu/ubuntu.md); why BlueZ needs an agent, MTU and framing: → [ubuntu/linux-ble.md](ubuntu/linux-ble.md)
  Prefer clicking to typing? `ubuntu/command-builder.html` mirrors the app, defaults to 30 LEDs, and prints the exact `ledctl.py` command (and BLE JSON) for the settings you pick.
- **AIDL service** — install the `com.pega.ledservice` APK, bind, call setters. The service owns
  Wi-Fi/BLE, polls, reconnects, caches state, and needs no BLE permission in your app.
  → [aidl-service.md](aidl-service.md)

## Rules that bite on every path

- **Grant Bluetooth in the service app once.** On Android 14+ the service cannot post its notification
  before that grant; it still binds and connects, so a missing notification is not a missing link.
- No push. Poll `GET /api/v1/state` (HTTP) or send `{"op":"get"}` (BLE) every 1–2 s. The AIDL service
  does this for you while a client is registered.
- `save` is device-wide: `none` = RAM only, `auto` = NVS about 1 s after edits stop, `now` = save
  before replying. It is not a private draft.
- `ledCount` (1–72) and `pixels` are mutually exclusive in one request.
- A timeout means unknown, not failed. Re-read state and compare `revision` before resending;
  identical content is harmless.
- `saved:true` is the only proof of persistence.
- `effect.phaseMs` is read-only, appears in state replies only, and must never be sent.

Protocol details (firmware side) live in the Xlightbox docs: `api.en.md`, `ble-api.en.md`,
`integration.md`, `openapi.yaml`.
