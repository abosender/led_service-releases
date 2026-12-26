# Web API — HTTP over the board AP

Direct JSON control. The board runs a synchronous HTTP server; there is no push channel.

## Before you start

**The device must already be joined to the board's AP `Xlightbox`** (WPA2, password set at build time —
public example build: `12345678`) through the user's own system settings. The firmware provides no
internet, so Android may warn *"no internet — stay connected"*; keep the connection.

Joining is a user/OS step — this sample does **not** join the AP for you (no `WifiNetworkSpecifier`).
Once joined, `http://192.168.4.1` is reachable; verify with `GET /api/v1/info`.

**Your app must allow cleartext HTTP to that host.** Android blocks `http://` by default from
`targetSdk 28`; add `android:usesCleartextTraffic="true"` (simplest) or a `network-security-config`
that permits `192.168.4.1` only. Without it the request fails with
`Cleartext HTTP traffic to 192.168.4.1 not permitted`.

## Connect

| Item | Value |
|---|---|
| Base URL | `http://192.168.4.1` |
| AP | `Xlightbox`, WPA2, password set at build time (public example build: `12345678`) |
| Internet | none — the AP has no route anywhere |
| Clients | up to 4 Wi-Fi clients, last accepted update wins |
| Auth | Wi-Fi password only; no token, no TLS. Join the AP and bind sockets to that `Network` |

## Endpoints

| Method | Path | Purpose |
|---|---|---|
| GET | `/api/v1/info` | Version, `deviceId`, `ledCount`/`maxLedCount`, `bonds` (stored BLE bonds, -1 unreadable), limits, capabilities |
| GET | `/api/v1/state` | Complete colours, effect, brightness, saving status |
| POST | `/api/v1/state` | Update only the fields you send |
| POST | `/api/v1/save` | Save the complete current configuration; body `{}` or empty |

## Wire rules

- Request body **≤ 4096 bytes** (`info.maxRequestBytes`); larger returns 413.
- Your client must allow POST bodies **larger than 2 KB**: a 72-pixel `set` is ~2.3 KB, and many
  libraries cap at 2 KB and truncate or reject it.
- Fixed `Content-Length` required. No chunked bodies. No query parameters.
- `Content-Type: application/json`; anything else returns 415 `unsupported_media_type`.
- Responses are JSON and must not be cached.

## Examples
```bash
curl -s http://192.168.4.1/api/v1/info
curl -s http://192.168.4.1/api/v1/state
curl -s -X POST http://192.168.4.1/api/v1/state \
  -H 'Content-Type: application/json' -d '{"color":"#1A47FF","save":"now"}'
curl -s -X POST http://192.168.4.1/api/v1/save -H 'Content-Type: application/json' -d '{}'
```
Steady single colour — also stops breathe (changing only `color` does not):
```json
{"color":"#FFAA46","brightness":45,"on":true,"effect":{"type":"static"},"save":"now"}
```

Per-pixel, abbreviated (a real 72-pixel body lists `index` 0–71, ~2.3 KB, still under 4096):
```json
{"pixels":[{"index":0,"color":"#FF0000"},{"index":1,"color":"#FF8000"},{"index":3,"color":"#FFFFFF"}],"brightness":50,"on":true,"effect":{"type":"static"},"save":"now"}
```

LED count — written to NVS immediately regardless of `save`, does not repaint:
```json
{"ledCount":30,"save":"now"}
```

Breathe, then flow:
```json
{"on":true,"brightness":60,"effect":{"type":"breathe","periodMs":4000,"minPercent":10,"maxPercent":100,"curve":"cosine"},"save":"now"}
```
```json
{"on":true,"brightness":60,"pixels":[{"index":0,"color":"#FF0000"},{"index":1,"color":"#FF8000"},{"index":2,"color":"#FFFF00"},{"index":3,"color":"#00FF00"}],"effect":{"type":"flow","periodMs":2000,"tail":3,"curve":"easeInOut"},"save":"now"}
```

Index 0 is the first LED on the strip's DIN in wiring order, not necessarily the top or clockwise; map
positions by setting the strip black and lighting index 0 alone.

## Fields

| Field | Range / values | Notes |
|---|---|---|
| `on` | `true` / `false` | Off keeps colours and effect |
| `brightness` | 0–100 | Global ceiling for every LED |
| `color` | `#RRGGBB` | All active LEDs; not with `pixels`; does not stop breathe |
| `pixels` | 1..`ledCount` entries | `index` 0..`ledCount`-1, unique; others retained |
| `effect.type` | `static`, `breathe`, `flow` | Required whenever `effect` is sent |
| `effect.periodMs` | 500–60000 | Cycle or one lap (default 4000) |
| `effect.minPercent` / `maxPercent` | 0–100 each, `max` ≥ `min` | Breathe floor/peak (10 / 100) |
| `effect.curve` | `linear`, `easeIn`, `easeOut`, `easeInOut`, `cosine` | Default `cosine` |
| `effect.tail` | 1..`ledCount` (≤ 72) | Flow LEDs lit at once, head included (default 8) |
| `effect.gamma` | 0.5–3.0 | Flow tail falloff (default 1.8) |
| `effect.phaseMs` | 0..`periodMs`-1 | **Read-only**, state replies only; never send |
| `ledCount` | 1–72 | Repaint-free, NVS-immediate, not with `pixels` |
| `save` | `auto` / `now` / `none` | Default `auto`, writes ~1 s after edits stop |
| `revision` | int | Read-only; config changes only, resets on boot, may wrap |
| `saved` | bool | Read-only; `true` only when config equals last successful save |

## Errors

| HTTP | `error.code` | Meaning |
|---|---|---|
| 400 | `invalid_json` / `invalid_argument` | Bad syntax, type, range, unknown field, mutual exclusion, missing `Content-Length`; nothing applied |
| 413 | `payload_too_large` | Body over 4096 bytes (`JSON body exceeds 4096 bytes`); nothing applied |
| 503 | `storage_failed` | Applied, immediate save failed; full state returned with `applied:true` |
```json
{"error":{"code":"invalid_argument","message":"pixel index must be an integer in 0..71"},"applied":false}
```

On 503 do not report `saved:true`; the board retries in auto-save mode, or resend with `save:"now"`.

## Java client
```java
private static final String BASE = "http://192.168.4.1";
static String post(String path, String body) throws IOException {
    byte[] payload = body.getBytes(StandardCharsets.UTF_8);          // keep <= 4096 bytes
    HttpURLConnection c = (HttpURLConnection) new URL(BASE + path).openConnection();
    c.setRequestMethod("POST");
    c.setConnectTimeout(3000);                                       // 3 s connect / 5 s read
    c.setReadTimeout(5000);
    c.setDoOutput(true);
    c.setFixedLengthStreamingMode(payload.length);                   // fixed length, never chunked
    c.setRequestProperty("Content-Type", "application/json");
    try (OutputStream out = c.getOutputStream()) { out.write(payload); }
    int status = c.getResponseCode();
    InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    byte[] chunk = new byte[1024];
    for (int n; in != null && (n = in.read(chunk)) > 0; ) buf.write(chunk, 0, n);
    return buf.toString("UTF-8");                                    // parse, or read error.code
}
```
