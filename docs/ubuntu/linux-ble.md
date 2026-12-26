# BLE from Linux — `ledctl.py`

> Do not want to assemble flags? Open `command-builder.html` in a browser: pick the effect, LEDs, colour and brightness, then copy the generated `ledctl.py` command (or the BLE JSON) from the bottom of the page.

Single-file Python 3 client for the board's GATT transport ([ble-api.md](../ble-api.md)). One request per
run: it connects to the cached board (scanning only when nothing is cached), subscribes to
indications, streams the framed request, prints the reply. `shell` and `batch` do the same work over
**one** connection, so a series of commands costs one connect instead of one each; `shell` opens that
connection (and measures the real MTU) *before* its first prompt, so even the first line is fast.
Dependency: `bleak` only (MIT); pairing shells out to the system `bluetoothctl` (bluez). Works on
Ubuntu 22.04/24.04; no Android artifacts involved.

## 1. Bluetooth stack

`bluez` ships with both LTS releases, so nothing to install:

```bash
systemctl status bluetooth          # expect "active (running)"; else: sudo systemctl start bluetooth
```

### Pairing is automatic (BlueZ needs an agent)

BlueZ only bonds while an **agent** is registered with it, and `bleak` (the only
dependency) registers none. The board asks for an encrypted link during the very first
connect, nothing answers the request, BlueZ drops the connection, and `bleak` reports:

```
BLE link to … failed: failed to discover services, device disconnected
```

`ledctl.py` therefore pairs **before** `bleak` connects, through `bluetoothctl` — Linux
only, on by default. A connect then runs these steps (each one logged on stderr):

```
· bluetoothctl agent started
· bluetoothctl info E8:3D:C1:8E:D9:86 … paired: yes, trusted: yes (no pairing needed)
· bluetoothctl pair E8:3D:C1:8E:D9:86 … ok                       # only when BlueZ had no bond
· bluetoothctl info E8:3D:C1:8E:D9:86 … Paired: yes (stored after 7 ms)
· bluetoothctl trust E8:3D:C1:8E:D9:86 … ok                      # idempotent, marks the bond trusted
· bluetoothctl disconnect E8:3D:C1:8E:D9:86 … ok                 # frees the board: one central only
· connected E8:3D:C1:8E:D9:86 · mtu=515 payload=506 (learned from …/last.json)
· bluetoothctl agent stopped
```

- **The agent has to outlive the pair command.** BlueZ asks its agent for the Just Works
  confirmation *after* `bluetoothctl pair` has already returned, so an agent registered by
  that one-shot child is gone by then: `journalctl -u bluetooth` shows
  `new_auth() No agent available for request type 2` and `device_confirm_passkey:
  Operation not permitted`, the pair command still exits 0, and no key is stored
  (`Paired: no`). `ledctl.py` therefore starts **one long-lived**
  `bluetoothctl --agent NoInputNoOutput` (stdin held open, stdout/stderr dropped) before
  the pairing step, keeps it alive through the pair, trust and the `bleak` connect — BlueZ
  can re-negotiate security on that first connect — and stops it once the link is up or
  the attempt failed permanently. The registration is per adapter, so the separate
  `pair`/`trust`/`disconnect` calls run against it; they no longer pass `--agent`.
- **`pair` exit 0 is not a bond.** After a successful `pair` the script polls
  `bluetoothctl info` for up to 3 s (every 0.3 s) until it reads `Paired: yes`; if that
  never appears it fails the run with `pairing reported success but BlueZ stored no bond —
  is a system agent running?` instead of letting `bleak` discover the hole as `failed to
  discover services, device disconnected`.
- **A pair attempt can lose the baseband connection.** Straight after a teardown
  (`bluetoothctl remove`, the script's own `disconnect`) or a scan, BlueZ now and then
  answers `Failed to pair: org.bluez.Error.ConnectionAttemptFailed` although the board is
  advertising — it wants a moment before it takes a new central, and the very same
  command succeeds a second or two later. So the cold path waits 1.0 s before the first
  `pair` (`· waiting 1.0 s for the board to re-advertise`, shown by `--timing`), and the
  `pair` command itself is tried **up to three times**, 1.5 s then 2.5 s apart:

  ```
  · waiting 1.0 s for the board to re-advertise
  · bluetoothctl pair E8:3D:C1:8E:D9:86 … retry 1/2 in 1.5 s (ConnectionAttemptFailed)
  · bluetoothctl pair E8:3D:C1:8E:D9:86 … ok
  · bluetoothctl info E8:3D:C1:8E:D9:86 … Paired: yes (stored after 6 ms)
  ```

  Retried: `ConnectionAttemptFailed`, `AuthenticationCanceled`, `InProgress`, `Busy`,
  `Page Timeout`, and a `pair` whose bond never shows up (the Just Works confirm was
  lost). Never retried — waiting cannot fix either — `AuthenticationFailed` (stale bond
  on the board: hold **BOOT 8 s**) and `not available` (the automatic scan already had
  its chance). A run that runs out of attempts exits non-zero with the last BlueZ text
  and says the board may be busy or still re-advertising, instead of the bare
  `BLE link … failed: Not connected` that used to follow.
- `trust` runs only for a bonded board, `disconnect` only for a connected one; both stay
  cheap, idempotent log lines whose failure is never fatal.
- A board BlueZ already reports as `Paired: yes, Trusted: yes, Connected: no` costs one
  `bluetoothctl info` (~100 ms) and nothing else — **bonded reconnects do not need the
  agent**; it is started and stopped anyway (a few ms) so the code has one path, and its
  `started`/`stopped` lines only appear with `--timing` or `shell`/`batch`, or on failure.
- **A link BlueZ still holds is released before attaching.** A `ledctl` killed by
  `timeout`/Ctrl-C — or any central that died without disconnecting — can leave
  `Device1` connected: the board stays `bleConnected`, stops advertising, and every later
  run only waits out `connect did not finish in 25 s` or dies in a pair sequence that
  never completes. So a bonded board that `info` reports as `Connected: yes` gets one
  `bluetoothctl disconnect` before `bleak` connects, plus 0.5 s for the board to
  advertise again:

  ```
  · bluetoothctl info E8:3D:C1:8E:D9:86 … paired: yes, trusted: yes (no pairing needed)
  · releasing a stale link (bluetoothctl disconnect E8:3D:C1:8E:D9:86 … ok)
  · connected E8:3D:C1:8E:D9:86 · mtu=515 payload=506 (learned from …/last.json)
  ```

  The same holds for `shell`/`batch`, which attach through the same path. A board `info`
  reports as `Connected: no` is never disconnected — nothing holds it.
- **A killed run closes its link.** SIGTERM (`timeout`) and SIGINT (Ctrl-C) are handled:
  the client is disconnected through the same `finally` a normal run uses, `--timing` /
  `shell` / `batch` print `· interrupted — link closed`, and the exit code becomes
  128 + the signal (130 for Ctrl-C, 143 for `timeout`-style SIGTERM) — non-zero, but with
  no live link left behind for the board to choke on. Every other signal keeps its
  default action.
- If the link dies with `discover services`, `device disconnected` or `Not connected`
  although BlueZ called the board paired, the cheap answer comes first: the baseband
  connection may simply have gone away between `bluetoothctl info` and the connect, so
  **one** plain reconnect follows, 1.5 s later:

  ```
  · bluetoothctl info E8:3D:C1:8E:D9:86 … paired: yes, trusted: yes (no pairing needed)
  · connect retry 1/1 in 1.5 s (device disconnected)
  · connected E8:3D:C1:8E:D9:86 · mtu=515 payload=506 (learned from …/last.json)
  ```

  If that single retry dies too, the **bond** is the problem, not the connection. The board
  keeps its own key, BlueZ keeps a different one, the board accepts the link and drops it
  right after `Connected: yes` — `bluetoothctl info` keeps saying `paired: yes, trusted:
  yes` the whole time, which is what makes it look like a flaky link. **Pairing again on
  top of that bond cannot help**: it only leaves BlueZ holding yet another key the board
  has never seen, and every connect keeps dying at discovery. So the host bond is thrown
  away first and rebuilt from zero:

  ```
  · connect retry 1/1 in 1.5 s (device disconnected)
  · dropping the host bond and re-bonding (bluetoothctl remove E8:3D:C1:8E:D9:86 … ok)
  · E8:3D:C1:8E:D9:86 unknown to BlueZ — scanning once to re-discover it
  · bluetoothctl pair E8:3D:C1:8E:D9:86 … ok
  · bluetoothctl info E8:3D:C1:8E:D9:86 … Paired: yes (stored after 13 ms)
  · bluetoothctl trust E8:3D:C1:8E:D9:86 … ok
  · connected E8:3D:C1:8E:D9:86 · mtu=515 payload=506
  ```

  `bluetoothctl remove` deletes BlueZ's device object as well as its key, hence the one
  automatic scan that re-creates it (an `--addr` needs no manual `scan` first, §1 above).
  That is the whole ladder: two plain attaches, one `remove`, one `pair`, one last attach —
  and **no run ever issues a second `pair` while a bond still exists**. The re-bond is the
  expensive half: one `remove`, one 8 s scan and one `pair`; if every run of yours pays it,
  `--forget` (below) skips the two failed attaches in front of it, not the work itself.
- If the *fresh* bond still dies at discovery, the run stops diagnosing instead of retrying
  again: the error says the board is probably still holding stale bonds — hold **BOOT for
  8 s** to erase its NVS, or `POST /api/v1/ble/reset` over Wi-Fi, then retry. (The host half
  was already cleared by the `remove`, so only the board can be left over.)
- `--forget` runs that same clean re-bond **before** the first connect, unconditionally —
  for the "every run dies right after `Connected: yes`" case, and for when you would rather
  not wait for two failed attaches first: `ledctl.py --addr … --forget get`. It costs
  one `remove`, one scan and one `pair`. It never makes things worse: the `pair` that
  follows is a fresh one by definition, and a board with no bond simply pairs.
- **Every connect attempt has a 25 s deadline** (`CONNECT_DEADLINE`): it covers bleak's
  connect *and* the service discovery and subscribe behind it, which bleak's own timeout
  does not. An attach that hangs now fails with `connect did not finish in 25 s` instead of
  printing nothing for 12 s or more.
- `--no-bluez-pair` (or an explicit `--bluez-pair`, for symmetry) turns the whole step off
  — no `bluetoothctl` call, no agent process — and returns to plain `bleak` behaviour; use
  it when the bond is managed by something else.

If pairing fails with `org.bluez.Error.AuthenticationFailed`, the board is probably still
holding an old bond with a different key: hold **BOOT for 8 s** to erase the board's NVS,
then re-run the command. `bluetoothctl remove <mac>` on the host clears the other half —
after it BlueZ has forgotten the device **entirely**, and `ledctl.py` notices by itself:

```
· E8:3D:C1:8E:D9:86 unknown to BlueZ — scanning once to re-discover it
· scanning 8 s for 'Xlightbox' / 67d4c100-8c7a-4b75-9f55-23d61482a001
· scan finished in 8.0 s · 1 board(s)
· bluetoothctl pair E8:3D:C1:8E:D9:86 … ok
```

Only a scan makes BlueZ create the device object again, so the same discovery the `scan`
subcommand uses runs **once**, inside the command that needed it — an `--addr` for a board
BlueZ has forgotten now pairs without a manual `scan` first. No looping: scanning once is
the whole fix, and a board that is not advertising (powered off, or held by another
central) still fails with `no 'Xlightbox' found` or `Device … not available`.

The manual route below does the same thing by hand and stays the fallback when the
automatic step cannot help:

```bash
bluetoothctl
[bluetooth]# scan on                # note the board's MAC (advertised name: Xlightbox)
[bluetooth]# pair A4:CF:12:34:56:78 # Just Works: no PIN, no prompt
[bluetooth]# trust A4:CF:12:34:56:78
[bluetooth]# connect A4:CF:12:34:56:78   # once, to create the bond, then `quit`
```

The firmware requires an **encrypted** link (bonding + Secure Connections, Just Works) and refuses
command writes until the response characteristic is subscribed. Plain-text GATT tools see the
service but cannot drive it. One BLE central at a time — a phone still connected blocks the board.

## 2. Python environment

```bash
cd led_service
python3 -m venv .venv && . .venv/bin/activate
pip install bleak                   # >= 0.22
```

No root needed on a normal desktop session: `bleak` talks to `org.bluez` over the user's DBus.
Only if DBus answers `org.freedesktop.DBus.Error.AccessDenied` / `NotPermitted`, add yourself to the
`bluetooth` group (`sudo usermod -aG bluetooth $USER`) and log back in.

## 3. Usage

```bash
ledctl.py scan                                   # 8 s scan: address, name, RSSI
ledctl.py info                                   # firmware versions, deviceId, capabilities
ledctl.py info --no-bluez-pair                   # same, without the bluetoothctl pairing step
ledctl.py get                                    # full light + save state
ledctl.py color '#FFAA46' --save now             # whole strip, persisted immediately
ledctl.py pixel 3 '#55AAFF'                      # one LED, board keeps its save mode
ledctl.py pixels '#FF0000,#FF8000,#FFFF00'       # sequential from index 0
ledctl.py brightness 45
ledctl.py ledcount 30                            # 1-72; does not repaint
ledctl.py on                                     # power on, persisted (--save auto)
ledctl.py off --save none                        # power off, RAM only
ledctl.py effect static                          # also stops breathe
ledctl.py effect breathe --period 1500 --min 0 --curve cosine
ledctl.py effect flow --period 2000 --tail 4 --gamma 1.8 --curve linear
ledctl.py save                                   # persist what is running
ledctl.py raw '{"op":"get"}'                     # any request object, unframed
ledctl.py --self-test                            # framing checks, no BLE
```

### Check the link (connect speed and round trip)

```bash
tools/ble_check.py                     # scan, pair if needed, connect, 3 x get → PASS/FAIL
tools/ble_check.py --addr 48:F6:EE:15:BF:66 --runs 5
tools/ble_check.py --fresh-bond        # drop the host bond first and exercise pairing
```

One row per step — connect, subscribe (indications), MTU, warm reconnect and each
`get` round trip — then `PASS` or `FAIL` with the reasons. It exits non-zero when
connect exceeds `--max-connect` (default 10 s) or any command exceeds `--max-command`
(default 2000 ms), so "BLE is fast on this machine" becomes a number. Pairing stops on
its verdict line, roughly 1 s instead of waiting out bluetoothctl's 25 s window.

### Connection speed standard

A host counts as healthy when a bonded reconnect meets all of these. Repeat the
whole table before calling a change done; `tools/ble_bench.py` exits non-zero
when any row fails.

| Step | Limit | Measured (30 runs, fw 2.2.12, Ubuntu 24.04 / BlueZ 5.72) |
|---|---|---|
| Reconnect success | 30/30, no connect retry, no re-bond | 30/30 |
| Connect | ≤ 2000 ms (median ≤ 1500 ms) | p50 1400 ms, p90 1500 ms, max 1600 ms |
| Subscribe (indications) | ≤ 500 ms | p50 266 ms, max 357 ms |
| One `get` end to end (`--addr` cached, includes BlueZ's ~2 s disconnect) | ≤ 6500 ms | p50 5.0 s, max 6.06 s |
| Fresh pairing (BlueZ bond removed, `--scan`) | 10/10 | 10/10 · scan 8.1 s + pair 1.2 s, 16–18 s total |

```bash
python3 tools/ble_bench.py --addr 48:F6:EE:15:BF:66 --runs 30   # PASS / FAIL
python3 tools/ble_check.py --fresh-bond                         # pairing path
```

What gets the numbers there (all of it was needed on the host above):

- firmware **2.2.12** no longer sends `updateConnParams()` in `onConnect`; with the
  request, BlueZ 5.72 went silent after GATT discovery and the board dropped the
  link at the supervision timeout (`BLE disconnect reason=0x208`), which surfaced as
  `GATT Protocol Error: Unlikely Error` / `failed to discover services`.
- `ledctl.py` stops `bluetoothctl --timeout 25 pair` at its verdict line on a pty
  (1.2 s instead of 25 s), keeps the BlueZ agent alive while pairing, and releases a
  stale link left by a crashed client (`releasing a stale link`) before connecting.

After the colour/effect is set, on/off is the everyday control: `on` and `off` take
`--save auto|now|none` like the other setters, and default to `auto` so the power state
survives a power cycle.

### One connection for many commands

```bash
ledctl.py shell --addr E8:3D:C1:8E:D9:86       # recommended: one warm session
ledctl.py --addr E8:3D:C1:8E:D9:86 shell       # the same, flags before the command
ledctl.py shell                                # cached address, no --addr needed
ledctl.py batch < commands.txt                 # same lines from stdin
printf 'get\nget\nquit\n' | ledctl.py batch --keep-going
```

`shell` opens the link **before** the first `led> ` prompt — connect, subscribe, and one
read-only `{"op":"get"}` that measures the real ATT MTU — so no line in the session pays
for a connect, a scan or 23-byte framing. The link and the MTU then stay open until
`quit` (or Ctrl+D):

```
· connected E8:3D:C1:8E:D9:86 · mtu=515 payload=506 (probed; BlueZ reported 23)
led> info
· mtu=515 payload=506 · 1 frame(s) · requestId 4213
...
· session: connect 2.1 s (mtu probe 210 ms), 4 requests, 96 ms total
```

`batch` stays lazy: it connects on the first line, because stdin may well be empty.
One-shot commands (`get`, `color`, …) still pay the full connect cost each time — use
`shell` when you have more than a couple of things to do.

A session line is what you would type after `ledctl.py`, without the prefix:

```
led> color '#FF0000' --save now
led> effect flow --period 2000 --tail 4
led> get
led> help
led> quit
```

The connection (`--addr` / `--scan` / `--mtu` / `--forget`) is chosen once, when the session starts; `--addr`,
`--scan`, `--mtu` and `--forget` are therefore rejected *inside* a line. `batch` stops at the first non-zero
status and exits with it, unless `--keep-going` is passed; a line that is not a command is a usage
error, not a reason to drop the link. Ctrl+D (or `quit`) closes the link and exits. If the board
does drop the link mid-session, the next line says so (`link lost — reconnecting (connection #2…)`)
and reconnects once; nothing else reopens it.

### Address cache

The last address that worked is remembered in `~/.cache/ledctl/last.json` (with the last MTU seen):

```bash
ledctl.py get            # cold: scans 8 s, connects, writes the cache
ledctl.py get            # warm: "using cached address …", no scan
ledctl.py get --scan     # force rediscovery (also refreshes the cache)
ledctl.py get --addr A4:CF:12:34:56:78   # explicit address, no cache lookup
ledctl.py get --addr A4:CF:12:34:56:78 --forget  # drop the host bond and re-bond first
ledctl.py shell --addr A4:CF:12:34:56:78 # …and the same for a whole session
```

A cached address that no longer connects falls back to one scan. Delete the file to forget the board;
`--addr` also works with the AP joined at the same time: it scans only when BlueZ has no device
object for that address (§1).

Progress lines (`mtu=<n> payload=<n>`, frame counts, `bluetoothctl pair/trust/remove/disconnect`,
`pair() skipped`) go to stderr; stdout is one JSON document. Exit code 1 means the board
answered with a non-zero `status` (e.g. 400
`invalid_argument`, 503 `storage_failed` — applied but unsaved); the payload is printed on stderr.
`shell` exits 0; `batch` exits with the first non-zero status (or the last one with `--keep-going`).
A run killed by SIGTERM/SIGINT disconnects first and exits 143/130 (§1).

Where the seconds go: `shell` and `batch` always print per-step timings (cache, scan, connect,
subscribe, MTU probe, per line, and one session summary); one-shot commands print them only with
`--timing`, and their stdout is never affected. The `connect … in …` figure includes the
`bluetoothctl` pairing step (up to 25 s while it waits for the board) and any connect retry; a
single connect attempt is cut off after 10 s (`CONNECT_DEADLINE`), so a hung attach cannot
stall a run silently.

## 4. MTU

Frame payload is `min(max(mtu, 23) - 3, 512) - 6`, i.e. 506 B at 517, 238 B at 247 and 14 B at 23 —
a 72-pixel `set` is 5 frames at 517 but ~170 frames at 23 (correct, just slow: each frame is an
acknowledged write). The connect line names the MTU in use:

```
· mtu probe in 210 ms — 512 B frame settled it
· connected E8:3D:C1:8E:D9:86 · mtu=515 payload=506 (probed; BlueZ reported 23)
· mtu=515 payload=506 · 1 frame(s) · requestId 45121
· reply 1232 B in 3 frame(s) (largest 512 B)
```

**BlueZ publishes no ATT MTU for this board.** bleak's `client.mtu_size` only learns it through
`AcquireWrite`/`AcquireNotify`, and the board's characteristics are `write` + `indicate`, so both
calls fail and the property stays at 23. The script therefore tries, in order:

1. `client.mtu_size`, then `client._backend._mtu_size` — the stack's own answer when it exists;
2. one `AcquireWrite`/`AcquireNotify` probe on the backend (harmless, closes the fd);
3. **a probe request at connect time** — if the answer so far is below 500, one read-only
   `{"op":"get"}` goes out at full framing. Its reply arrives in 512 B indications, which a
   23-byte ATT MTU could not have carried: the session then runs at `mtu=515 payload=506` from
   its first command and says `(probed; BlueZ reported 23)`. The value is cached, so later runs
   start there and skip the probe;
4. **any later reply frame** — an indication of N bytes still proves an ATT MTU of at least N + 3.

The probe costs one round trip at connect (`mtu probe in … ms` in the timing lines) and needs no
extra command from you. If it cannot prove a large MTU — the reply came in small frames or broke
off — the script warns exactly once with the reason, keeps the stack's MTU, and the session runs
anyway. `--mtu N` (23..517) always wins and suppresses the probe completely; use it for stacks
that report 23 but accept larger writes. Do not hard-code 517 blindly: if a large frame is
rejected, the write fails with `… at mtu=517 failed: … ; retry with --mtu <negotiated>`, which is
the value the stack really accepts.

## 5. Troubleshooting

| Symptom | Cause / fix |
|---|---|
| `no 'Xlightbox' found` | Phone app still connected (one central only) — close it or power-cycle the board |
| `failed to discover services, device disconnected` **on a first, unpaired connect** | bleak cannot bond on BlueZ (no agent). Fixed automatically since the script pairs via `bluetoothctl` behind a long-lived agent; `--no-bluez-pair` brings the error back |
| `failed to discover services, device disconnected` **on a bonded board** (host and board disagree on the key) | The board accepted the link and dropped it right after `Connected: yes`, while `bluetoothctl info` still said `paired: yes`. Re-pairing on top of that bond does not help — the script now drops the host bond (`bluetoothctl remove`) and re-bonds once by itself. If *that* fails too, the board still holds its own stale bonds: hold **BOOT 8 s** to erase NVS, or `POST /api/v1/ble/reset` over Wi-Fi, then retry — or run with `--forget` to skip the two failed attaches first |
| `connect retry 1/1 in 1.5 s (device disconnected)` | A **bonded, idle** board dropped the link between `bluetoothctl info` and the connect. One plain reconnect follows and usually fixes it; a run that then shows `dropping the host bond and re-bonding` means that retry died too, so the bond itself was rebuilt (one `remove` + one `pair`, ~3 s) — nothing for you to do |
| `dropping the host bond and re-bonding (bluetoothctl remove … ok)` | The host bond was thrown away and rebuilt from zero, followed by one automatic scan (BlueZ forgot the device), one `pair` and a last connect. Expected once after a key mismatch; a `failed` instead of `ok` means bluetoothctl could not remove it — check `bluetoothctl devices` / D-Bus permissions |
| `connect did not finish in 25 s` | The attach hung — connect, service discovery or the subscribe never returned (bleak's own timeout only covers the connect). The half-open link is released and the run exits non-zero; check the board's state (power, one central at a time) and retry. A deadline is never treated as a bond problem, so it does not trigger a re-bond |
| `releasing a stale link (bluetoothctl disconnect … ok)` | BlueZ still held a link from an earlier session (a `ledctl` killed by `timeout`/Ctrl-C, or a central that died mid-link) — the board was `bleConnected` and had stopped advertising. The script releases it and reconnects; nothing to do |
| run ends with `· interrupted — link closed`, exit 130/143 | SIGTERM/SIGINT (Ctrl-C, `timeout`): the link was disconnected on the way out, so the board is free for the next run — just re-run |
| `Not connected` / `Device … not available` while attaching | The board went away mid-attach (another central took it, or it powered down). Treated like `device disconnected`: one plain retry, then the clean re-bond |
| `bluetoothctl pair … retry 1/2 in 1.5 s (ConnectionAttemptFailed)` | Transient: the board was just released (a scan, `bluetoothctl remove`, the script's own `disconnect`) and wanted a moment to re-advertise. The script waits 1 s and retries 3× by itself; one `retry` line means it recovered — nothing to do |
| `ConnectionAttemptFailed` on all 3 attempts | The board is busy (phone app still connected — one central at a time), distant/weak (check the RSSI with `scan`, move closer), or it never came back to advertising: power-cycle it. The error names the last BlueZ text and exits non-zero |
| `pairing reported success but BlueZ stored no bond` | The pair command's agent died before the Just Works confirm (or BlueZ never saw the device). Retried up to 3× like a transient failure; if it persists, check the agent — re-run, the script holds its own agent, and an address BlueZ forgot is re-discovered with one automatic scan |
| `bluetoothctl pair … failed` + `AuthenticationFailed` | Stale bond on the board: hold **BOOT 8 s** to erase NVS and retry; clear the host half with `bluetoothctl remove <mac>` |
| `bluetoothctl not found` | `bluez` is not installed (or not on `PATH`): `sudo apt install bluez`, or run with `--no-bluez-pair` |
| Connect fails on the cached address | Board moved/renamed — it rescans once; `rm ~/.cache/ledctl/last.json` to start clean |
| `Authentication Failed` (still, after a retry) | Manual fallback: `bluetoothctl remove <mac>`, then `scan on` → `pair` again (§1) |
| `NotPermitted` / `AccessDenied` | BlueZ agent or DBus policy — see §2, or `bluetoothctl agent on` |
| `pair() skipped: …`, writes still work | Already bonded; the firmware keeps the existing keys |
| Timeout waiting for reply | Link dropped mid-message (out-of-order frame or no subscription): re-run `get` |
| `status 400 invalid_argument` | Range or mutual exclusion (e.g. `pixels` with `ledCount`); nothing applied |

Cleartext HTTP is irrelevant here: BLE is not HTTP, and the link itself must be encrypted.
