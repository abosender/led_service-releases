# BLE API — GATT

Same JSON state model as HTTP, wrapped in `{"op":...}` and carried in framed chunks; the Wi-Fi AP stays
up while BLE is connected, so an HTTP controller can work at the same time.

## Service and security

| Item | Value |
|---|---|
| Advertising name | `Xlightbox` (full name may be in the scan response) |
| Service UUID | `67d4c100-8c7a-4b75-9f55-23d61482a001` |
| Command characteristic | `67d4c101-8c7a-4b75-9f55-23d61482a001` — Write with response, encryption required |
| Response characteristic | `67d4c102-8c7a-4b75-9f55-23d61482a001` — Indicate, encrypted connections only |
| Response CCCD | `00002902-0000-1000-8000-00805f9b34fb`, write `02 00` |
| Pairing | System pairing/bonding, Just Works: no PIN, no MITM check, no whitelist |
| Bonds | 8 slots; a ninth central cannot pair (existing bonds are never evicted). `info.bonds` is the stored count, -1 when unreadable |
| Bond recovery | `POST /api/v1/ble/reset` over the board Wi-Fi (bonds only, no reboot) or an 8 s BOOT hold (also erases settings) |
| Connections | 1 BLE central (Wi-Fi still up to 4 clients) |

Scan by service UUID, never by name alone; distinguish boards with `info.deviceId` (the AP MAC, not the
BLE address). Encryption is mandatory — if pairing or encryption fails, commands are refused.

## Connection order

1. Scan by service UUID, GATT connect, wait for pairing/bond.
2. Discover services, then `requestMtu(517)` — use the MTU the callback reports, assume 23 if it fails.
3. `setCharacteristicNotification(response, true)`, write CCCD `02 00`, wait for the descriptor write.
4. Send `{"op":"info"}` then `{"op":"get"}`; only then `set` / `save`.
5. Write every frame with response and wait for its callback before the next frame.
6. Poll `{"op":"get"}` every 1–2 s for Wi-Fi-side changes. There is no state push.

## Sizing

| MTU | Frame payload = MTU − 11 | 2362-byte `set` |
|---|---|---|
| 517 (request this) | 506 B | 5 frames |
| 247 | 238 B | 10 frames |
| 23 (no negotiation) | 14 B | over 150 frames |

Frame cap is `min(MTU − 3, 512)`; 6 header bytes leave MTU − 11 for payload. Messages are capped at **4096
bytes** per direction, decoded only after reassembly: 9 frames at MTU 517 (8 × 506 + 48), and a 72-pixel
reply is ~2,525 bytes = 5 frames.

## Frame v1

| Offset | Size | Content |
|---|---|---|
| 0 | 1 | Version, fixed `01` |
| 1 | 1 | Flags: bit0 START, bit1 END; `03` for a single frame |
| 2 | 2 | `requestId`, little endian, 1–65535; the response reuses it |
| 4 | 2 | `sequence`, little endian, from 0 per message |
| 6 | n | UTF-8 JSON bytes (non-empty) |

A split may land inside a UTF-8 character: decode only after reassembly, never per fragment.
`{"op":"get"}` with requestId 1 is a single frame:
```text
01 03 01 00 00 00 7B 22 6F 70 22 3A 22 67 65 74 22 7D
```

## Operations

| Request | HTTP equivalent |
|---|---|
| `{"op":"info"}` | `GET /api/v1/info` |
| `{"op":"get"}` | `GET /api/v1/state` |
| `{"op":"set","state":{...}}` | `POST /api/v1/state` |
| `{"op":"save"}` | `POST /api/v1/save` |

`state` is exactly the HTTP `Update` schema (`on`, `brightness`, `color`, `pixels`, `effect`,
`ledCount`, `save`) with the same ranges and error messages. `op` is case-sensitive; unknown fields and
an extra `state` on `info`/`get`/`save` are rejected.
```json
{"op":"set","state":{"color":"#FFAA46","brightness":45,"on":true,"effect":{"type":"static"},"save":"now"}}
```
```json
{"op":"set","state":{"pixels":[{"index":3,"color":"#55AAFF"}],"save":"none"}}
```

A full 72-pixel `set` with per-LED colours and 4 s breathing measures 2,362 bytes (5 frames at MTU
517). Shape only, abbreviated to 4 of 72 entries:
```json
{"op":"set","state":{"on":true,"brightness":60,"pixels":[{"index":0,"color":"#FF0000"},{"index":1,"color":"#FF4000"},{"index":36,"color":"#00FFFF"},{"index":71,"color":"#FF0040"}],"effect":{"type":"breathe","periodMs":4000,"minPercent":10,"maxPercent":100},"save":"now"}}
```

## Response

Reassemble by `requestId`/`sequence`, wait for END, then parse `{"status":200,"body":{...}}`. `status`
is application-level, not GATT.

| status | body | Meaning |
|---|---|---|
| 200 | info document or complete state | Success |
| 400 | `error.code` = `invalid_json` / `invalid_argument`, `applied:false` | Nothing applied |
| 503 | complete state + `error.code` = `storage_failed`, `applied:true` | Applied, save failed |

The firmware sends one indication at a time and waits for the ATT acknowledgment; Android does that
automatically, but reassemble and stop at END before the next request.

## Android sketch
```java
BluetoothGatt gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE);
// onConnectionStateChange(STATE_CONNECTED) -> discoverServices()
// onServicesDiscovered -> gatt.requestMtu(517)

// onMtuChanged(gatt, mtu, status): size frames from mtu (assume 23 if status != GATT_SUCCESS)
BluetoothGattService svc = gatt.getService(SERVICE_UUID);
BluetoothGattCharacteristic cmd = svc.getCharacteristic(CMD_UUID);
BluetoothGattCharacteristic rsp = svc.getCharacteristic(RSP_UUID);

gatt.setCharacteristicNotification(rsp, true);
BluetoothGattDescriptor cccd = rsp.getDescriptor(CCCD_UUID);
cccd.setValue(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE);   // 02 00
gatt.writeDescriptor(cccd);                                       // wait for onDescriptorWrite

// one frame at a time; wait for onCharacteristicWrite before sending the next
cmd.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
cmd.setValue(frame);
gatt.writeCharacteristic(cmd);
```

Replies arrive in `onCharacteristicChanged(gatt, characteristic, value)` (API 33+) or the two-argument
overload: append to a buffer keyed by requestId and stop at END.
## Frame splitter
```text
split(json, requestId):
  data    = utf8(json)                  # assert len(data) <= 4096
  payload = mtu - 11                    # assert payload > 0
  count   = ceil(len(data) / payload)
  for seq in 0 .. count-1:
    chunk = data[seq*payload : min(len(data), (seq+1)*payload)]
    flags = (seq == 0 ? 0x01 : 0) | (seq == count-1 ? 0x02 : 0)
    write(0x01, flags, le16(requestId), le16(seq), chunk)
```

## Timeouts and retries
- 10 s to acknowledge one indication, 10 s between fragments of an unfinished request, 30 s for a whole
  request (reference-app values).
- Bad framing, oversized/out-of-order data, missing subscription, queue overflow or a receive timeout
  drops the link with **no** JSON error.
- After a disconnect, reconnect and `get` first; never replay the previous operation — a fully received
  request may already be applied. Requests are not deduplicated; `requestId` is correlation only and may
  restart from 1. `saved:true` proves persistence, not ATT write success.
