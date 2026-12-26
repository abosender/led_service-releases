# Ubuntu — control the board over BLE

`ledctl.py` is one Python file over [`bleak`](https://pypi.org/project/bleak/); pairing uses the
system `bluetoothctl`. Ubuntu 22.04 and 24.04 ship everything except `bleak`. Tested on 22.04
(kernel 6.8, BlueZ 5.64) and 24.04 (kernel 6.13, BlueZ 5.64).

Deep detail (why BlueZ needs an agent, MTU probing, framing): [linux-ble.md](linux-ble.md).
No flags to remember? `command-builder.html` prints the exact command for the sliders you pick.

## 1. Install

```bash
sudo apt install -y bluez python3-pip          # bluez is normally already installed
python3 -m pip install --user bleak            # the only dependency (MIT)
install -m 755 ledctl.py ~/.local/bin/ledctl   # or keep it next to the repo and call ./ledctl.py
```

Check that the stack is alive and the script is intact:

```bash
systemctl is-active bluetooth        # active
ledctl --self-test                   # OK (2362 B -> 5 frames @517, 169 @23)  — offline, no BLE
```

A BLE adapter must exist; `bluetoothctl show` prints a `Controller`. No adapter → nothing below works.

## 2. First connect (pairing is automatic)

```bash
ledctl scan                          # optional: lists nearby boards with RSSI
ledctl info
```

The first run bonds and connects by itself:

```
· bluetoothctl agent started
· E8:3D:C1:8E:D9:86 is not paired in BlueZ — pairing first …
· bluetoothctl pair … ok
· bluetoothctl info … Paired: yes (stored after 9 ms)
· bluetoothctl trust … ok · bluetoothctl disconnect … ok
· connect … in 2.2 s · subscribe 289 ms
· connected · mtu=515 payload=506
{ "apiVersion": 1, "firmwareVersion": "2.2.8", … }
```

Why it is not one step: the firmware demands an encrypted link immediately, BlueZ only bonds while an
**agent** is registered, and `bleak` registers none. `ledctl` therefore keeps one
`bluetoothctl --agent NoInputNoOutput` alive across the pairing, verifies `Paired: yes`, then hands the
board to `bleak`. Later runs skip all of it (one `bluetoothctl info`, ~100 ms).

The board accepts **one BLE central**. If the phone app is connected, scan finds nothing or connect
fails — close the app first.

## 3. Day-to-day commands

```bash
ledctl on | off
ledctl color '#00FF00'
ledctl pixel 3 '#FF0000'
ledctl brightness 45
ledctl ledcount 30
ledctl effect breathe --period 1500 --min 0 --curve cosine
ledctl effect flow --period 1000 --tail 4 --gamma 0.9 --curve linear
ledctl get | info | save | raw '{"get":{}}'
```

`--addr E8:3D:C1:8E:D9:86` pins the board; without it the cached address is used
(`~/.cache/ledctl/last.json`), else it scans. `--mtu N` overrides the framing MTU,
`--timing` prints per-step timings, `--forget` drops the host bond and re-bonds.

Each command is its own connect (~2–4 s). Two commands = two connects unless you use a session.

## 4. Many commands, one connection

```bash
ledctl shell                  # prompt: led>  — type the same subcommands, `quit` to leave
printf 'get\ninfo\nquit\n' | ledctl batch
```

Measured from a second Ubuntu over the same board: `connect 3.3 s, 2 requests, 2.0 s total`
(`get` 988 ms, `info` 987 ms). The link and the negotiated MTU stay open for the whole session, so
`set` does not re-pay the connect cost.

Inside `shell`/`batch` the line is the bare subcommand — no `python3 ledctl.py` prefix.
`quit`, Ctrl-D or Ctrl-C ends the session; the script closes the link on the way out (also on SIGTERM),
so the board is free for the next central immediately.

## 5. Sharing the board with a phone

Nothing to configure. The board is single-central:

| Situation | What happens |
|---|---|
| You `quit`, then the phone connects | works immediately — advertising resumes on disconnect, and the board drops a link it lost after 1.5 s |
| The phone is still connected | scan may not see the board at all; close the phone app first |
| You connect, the link dies at service discovery | the host bond and the board bond disagree → `ledctl` drops the host bond and re-bonds once; by hand: `ledctl --forget info` |
| Pairing fails with `AuthenticationFailed` | the board still holds a stale bond: hold **BOOT 8 s** (erases NVS, reboots, strip blinks blue at 1 Hz until someone pairs) |

A clean `quit` needs no waiting. A dead link is detected after the 1.5 s supervision timeout, so give
the board a moment if the previous client vanished without disconnecting.

## 6. When it does not work

| Message | Meaning |
|---|---|
| `no 'Xlightbox' found` | another central holds the board, or it is out of range / powered off |
| `failed to discover services, device disconnected` | unpaired first connect, or mismatched bonds — rerun; `--forget` if it repeats |
| `connect did not finish in 25 s` | the attach hung (weak signal, RSSI below −80). Move closer or clear the enclosure; the half-open link is released |
| `bluetoothctl pair … retry 1/2 …` | transient: the board was just released; the script retries by itself, nothing to do |
| `bluez` errors and no `Controller` | adapter missing or `bluetooth` service stopped: `sudo systemctl restart bluetooth` |
| board visible in scan but every connect fails | check `ledctl get` on another machine; if that fails too, hold **BOOT 8 s** |

Weak RSSI is the usual cause of slow connects: the same board measured −54 dBm (2.2 s connect) on one
desk and −85 dBm inside a lamp (4–15 s connect). Move it out of metal before blaming the software.

## 7. Updating

The client is a single file — copy the new `ledctl.py` over the old one; `--self-test` confirms it
still frames correctly. Nothing to uninstall: `pip uninstall bleak` and delete the script.
