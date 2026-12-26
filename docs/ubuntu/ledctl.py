#!/usr/bin/env python3
"""ledctl — single-file BLE control CLI for the Xlightbox LED board (Linux / BlueZ).

Frame v1 over GATT, as in transport/BleFraming.java and Xlightbox/include/ble_protocol.h:

    byte 0     version, fixed 0x01
    byte 1     flags: bit0 START (sequence 0), bit1 END (last frame)
    byte 2..3  requestId, uint16 little endian, non-zero; the reply reuses it
    byte 4..5  sequence, uint16 little endian, from 0 per message
    byte 6..   one UTF-8 slice of the JSON message

    payload = min(max(mtu, 23) - 3, 512) - 6  -> 506 B @517, 238 B @247, 14 B @23

Splitting happens on byte boundaries, so a multi-byte character may straddle two frames;
only the reassembled bytes are decoded. One request per run: connect, subscribe to
indications, write every frame with response, wait for the complete reply, print, exit.
The response characteristic must be subscribed *before* the first command write.

Two shortcuts make repeated use fast:

    ~/.cache/ledctl/last.json   {"addr": ..., "mtu": ...} — the last board that worked,
                                so the common case connects without the 8 s scan
    shell / batch               one connection for many subcommands (no reconnect, no scan)

``shell`` connects before the first ``led> `` prompt, so no line in the session pays for
the link. BlueZ reports no ATT MTU for this board (23), so every connect also *measures*
it with one read-only ``{"op":"get"}`` framed at 517: a reply that arrives in 512 B
indications could not have crossed a 23-byte ATT MTU, so the session locks mtu=515
(payload 506) and its first command already runs at full speed.

``--scan`` forces rediscovery, ``--addr`` overrides the cache and ``--mtu`` suppresses
the probe (an explicit hint always wins). An ``--addr`` that BlueZ has forgotten
(``bluetoothctl remove <mac>`` deletes its device object) is re-discovered with one
scan before pairing, so the address works without a manual ``scan`` first.

``--timing`` explains where the seconds go (cache, scan, connect, subscribe, MTU probe,
each reply) on stderr; ``shell`` and ``batch`` always print it, since there the time is
the question. One-shot stdout is never affected.

On Linux the board is bonded *before* bleak connects: BlueZ only pairs while an agent is
registered and bleak registers none, so the board's security request during the first
connect used to kill the link (``failed to discover services, device disconnected``).
``bluetoothctl`` now pairs and trusts first (default on, ``--no-bluez-pair`` skips it).
A link that dies behind a bond BlueZ called good gets one plain re-connect (1.5 s later):
a bonded board may have lost only the baseband connection. If that fails too, the *host
bond* is rebuilt — ``bluetoothctl remove``, one scan if BlueZ therefore has no device
object, one ``pair``, then a last connect. Never a second ``pair`` on top of the old bond:
BlueZ keeps its key, the board answers with its own, and every connect then dies right
after ``Connected: yes`` with ``failed to discover services, device disconnected``.
``--forget`` runs that same clean re-bond *before* the first connect, for a board that
keeps dying right after ``Connected: yes``. A pair attempt made straight after a teardown or
a scan loses the baseband connection now and then
(``org.bluez.Error.ConnectionAttemptFailed``), so the pair command itself gets up to three
tries, 1.5 s then 2.5 s apart, behind a 1 s settle. Every connect attempt is bounded by
``CONNECT_DEADLINE`` (25 s): bleak's own timeout covers only the connect, not the service
discovery and subscribe behind it, so an attach that hangs fails loudly instead of
printing nothing.

A run that is killed (``timeout``, Ctrl-C) closes its link on the way out: SIGTERM and
SIGINT are handled, the client is disconnected through the same ``finally`` a normal run
uses, and the exit code becomes 128 + the signal. Should a link survive anyway — BlueZ
still reports ``Connected: yes`` for a bonded board — the warm path releases it itself
with one ``bluetoothctl disconnect`` (``· releasing a stale link …``) and waits 0.5 s for
the board to advertise again before attaching: a held link keeps the board
``bleConnected`` and non-advertising, so every later attach would only wait out
``CONNECT_DEADLINE`` or die in a pair sequence. A board BlueZ reports as
``Connected: no`` is never disconnected.

Pairing also needs the agent to *stay* registered: BlueZ asks for the Just Works
confirmation after ``bluetoothctl pair`` has already returned, so one long-lived
``bluetoothctl --agent NoInputNoOutput`` is held open across the pair, trust and connect
steps, and the bond is verified by polling ``bluetoothctl info`` for ``Paired: yes``
instead of trusting the pair command's exit code. See docs/linux-ble.md.
"""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import pty
import random
import re
import shlex
import signal
import subprocess
import sys
import threading
import time
import warnings

# Board GATT identity (BleTransport.java, ble_protocol.h).
DEVICE_NAME = "Xlightbox"
SERVICE_UUID = "67d4c100-8c7a-4b75-9f55-23d61482a001"
COMMAND_UUID = "67d4c101-8c7a-4b75-9f55-23d61482a001"
RESPONSE_UUID = "67d4c102-8c7a-4b75-9f55-23d61482a001"

# Frame v1 wire constants (BleFraming.java): 6-byte header, 512-byte frame cap.
FRAME_VERSION = 0x01
FLAG_START = 0x01
FLAG_END = 0x02
HEADER_BYTES = 6
MAX_FRAME_BYTES = 512
MAX_MESSAGE_BYTES = 4096
DEFAULT_MTU = 23
MAX_MTU = 517  # BLE 5 ATT MTU ceiling; --mtu is range-checked against it
FAST_MTU = 500  # below this the framing is slow, so connect probes the real ATT MTU
SLOW_MTU = 247  # below this the stack did not negotiate; multi-frame requests crawl

SCAN_SECONDS = 8.0
RESPONSE_TIMEOUT = 10.0
# One _attach() — connect, MTU probe, subscribe — may not take longer: bleak's own
# timeout covers only the connect, so service discovery or start_notify could hang.
CONNECT_DEADLINE = 25.0
# ONE plain re-connect for a bonded board, and why it can help: the bond is intact and only
# the baseband connection went away between `info` and the attach. A second plain retry would
# only burn seconds when the real cause is a bond the board disowned (see BOND_MISMATCH_HINT).
ATTACH_RETRY_BACKOFF = (1.5,)
ATTACH_TRANSIENT = ("discover services", "device disconnected", "not connected")
# A *fresh* host bond whose link still dies at discovery: the board kept its own, stale key.
BOND_MISMATCH_HINT = ("the board may still hold stale bonds — hold BOOT for 8 s to erase NVS,"
                      " or POST /api/v1/ble/reset over Wi-Fi, then retry")
SAVE_MODES = ("auto", "now", "none")
CURVES = ("linear", "easeIn", "easeOut", "easeInOut", "cosine")

try:  # bleak is the only dependency; --help and --self-test work without it.
    from bleak import BleakClient, BleakScanner
    from bleak.exc import BleakError
except ImportError:  # pragma: no cover - depends on the interpreter environment
    BleakClient = BleakScanner = BleakError = None

try:  # line editing and history for `shell`; absent on a readline-less build
    import readline  # noqa: F401
except ImportError:  # pragma: no cover
    pass

# One request per run, so the timeout is the total reply budget (docs/ble-api.md).
class LinkError(RuntimeError):
    """Transport, framing or reply failure."""

class FrameError(LinkError):
    """A reply fragment violated frame v1."""

class UsageError(RuntimeError):
    """Argument combination that argparse types cannot reject."""

class Interrupted(RuntimeError):
    """SIGTERM/SIGINT arrived: unwind through the ``finally`` that closes the link.

    Raised from the signal handler instead of letting the default action kill the
    process, so the BleakClient is disconnected before the run exits non-zero — a
    killed session used to leave BlueZ holding the link (see ``release_stale_link``).
    """

    def __init__(self, signum: int) -> None:
        super().__init__(f"interrupted by signal {signum}")
        self.signum = signum

# --------------------------------------------------------------------- framing

def payload_bytes(mtu: int) -> int:
    """JSON bytes that fit one frame: 506 @517, 238 @247, 14 @23."""
    return min(max(mtu, DEFAULT_MTU) - 3, MAX_FRAME_BYTES) - HEADER_BYTES

def split_frames(body: bytes, request_id: int, mtu: int) -> list[bytes]:
    """Cut ``body`` into frame v1 packets, exactly like BleFraming.frames()."""
    payload, frames, offset, sequence = payload_bytes(mtu), [], 0, 0
    while offset < len(body):
        size = min(payload, len(body) - offset)
        flags = (FLAG_START if sequence == 0 else 0) | (FLAG_END if offset + size >= len(body) else 0)
        header = bytes((FRAME_VERSION, flags)) + request_id.to_bytes(2, "little")
        frames.append(header + sequence.to_bytes(2, "little") + body[offset:offset + size])
        offset, sequence = offset + size, sequence + 1
    return frames

class Reassembler:
    """Validates reply fragments and rebuilds one message.

    Mirrors BleTransport.awaitResponse(): same version, flag, order and size checks,
    so a desynchronized link fails loudly instead of decoding garbage.
    """

    def __init__(self, request_id: int) -> None:
        self.request_id, self.sequence, self.buffer = request_id, 0, bytearray()

    def feed(self, frame: bytes) -> bytes | None:
        """Return the complete message once END arrives, else None."""
        if not HEADER_BYTES < len(frame) <= MAX_FRAME_BYTES:
            raise FrameError(f"invalid frame length {len(frame)}")
        if frame[0] != FRAME_VERSION:
            raise FrameError(f"unsupported frame version {frame[0]}")
        flags = frame[1]
        if flags & ~(FLAG_START | FLAG_END):
            raise FrameError(f"invalid frame flags 0x{flags:02x}")
        if int.from_bytes(frame[2:4], "little") != self.request_id:
            raise FrameError(f"reply requestId != {self.request_id}")
        sequence = int.from_bytes(frame[4:6], "little")
        if sequence < self.sequence:
            # BlueZ can hand the same indication to the client more than once
            # before it is confirmed; a fragment already consumed is a duplicate.
            return None
        if sequence != self.sequence:
            raise FrameError(f"fragment out of order at sequence {self.sequence}")
        if bool(flags & FLAG_START) != (self.sequence == 0):
            raise FrameError(f"START flag mismatch at sequence {self.sequence}")
        if len(self.buffer) + len(frame) - HEADER_BYTES > MAX_MESSAGE_BYTES:
            raise FrameError(f"reply exceeds {MAX_MESSAGE_BYTES} bytes")
        self.buffer += frame[HEADER_BYTES:]
        self.sequence += 1
        return bytes(self.buffer) if flags & FLAG_END else None

# ------------------------------------------------------------------- transport

def log(line: str) -> None:
    """Progress goes to stderr so stdout stays one JSON document."""
    print(f"· {line}", file=sys.stderr)

class _Timing:
    """Where the seconds go: gated notes plus the counters a session sums up."""

    def __init__(self) -> None:
        self.enabled = False   # shell/batch always, one-shot only with --timing
        self.connect_ms = 0.0  # every link setup, reconnections and MTU probe included
        self.probe_ms = 0.0    # the MTU probe, a slice of connect_ms
        self.reconnects = 0    # links opened by ensure_link() after the first one
        self.requests = 0
        self.request_ms = 0.0

TIMING = _Timing()

def milliseconds() -> float:
    """Monotonic clock in ms, meant for differences only."""
    return time.perf_counter() * 1000.0

def duration(ms: float) -> str:
    """Compact elapsed time: '12 ms' below a second, '4.2 s' above."""
    if ms < 1:
        return "<1 ms"
    return f"{ms:.0f} ms" if ms < 1000 else f"{ms / 1000:.1f} s"

def timing(line: str) -> None:
    """A timing note: session modes and --timing ask for it, one-shot does not."""
    if TIMING.enabled:
        log(line)

def on_signal(signum, _frame) -> None:
    """SIGTERM/SIGINT: close the link by unwinding, then exit non-zero.

    ``timeout`` and Ctrl-C used to end the process with the BleakClient still
    connected: BlueZ kept ``Device1`` up, the board stayed ``bleConnected`` and stopped
    advertising, so every later run waited out ``CONNECT_DEADLINE``. Raising here runs
    the ``finally`` that disconnects (``send``, ``run_session``, ``_attach``) instead.
    """
    raise Interrupted(signum)

def install_signal_handlers() -> None:
    """Take over SIGTERM and SIGINT only; every other signal keeps its default action."""
    for name in ("SIGTERM", "SIGINT"):
        signum = getattr(signal, name, None)
        if signum is None:  # pragma: no cover - absent on non-POSIX platforms
            continue
        try:
            signal.signal(signum, on_signal)
        except (ValueError, OSError):  # pragma: no cover - not the main thread
            timing(f"could not install the {name} handler")

def cache_path() -> str:
    """Where the last usable board is remembered (~/.cache/ledctl/last.json)."""
    return os.path.join(os.path.expanduser("~"), ".cache", "ledctl", "last.json")

def read_cache() -> dict:
    """Cached ``{"addr", "mtu"}``; empty when absent, unreadable or not ours."""
    try:
        with open(cache_path(), encoding="utf-8") as handle:
            cached = json.load(handle)
    except FileNotFoundError:
        return {}
    except (OSError, json.JSONDecodeError) as error:
        log(f"ignoring unreadable address cache: {error}")
        return {}
    if not isinstance(cached, dict) or not isinstance(cached.get("addr"), str):
        return {}
    return cached

def write_cache(addr: str, mtu: int | None = None) -> None:
    """Remember the board that just worked; a broken cache never breaks a command."""
    path, entry = cache_path(), {"addr": addr}
    if mtu is not None:
        entry["mtu"] = mtu
    try:
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path + ".tmp", "w", encoding="utf-8") as handle:
            json.dump(entry, handle)
            handle.write("\n")
        os.replace(path + ".tmp", path)
    except OSError as error:
        log(f"could not write address cache {path}: {error}")

async def negotiated_mtu(client) -> int:
    """ATT MTU the stack really granted, else 23.

    BlueZ only learns the MTU as a side effect of AcquireWrite/AcquireNotify, so
    ``client.mtu_size`` reports 23 until the backend is asked: check the backend
    field, probe it once, then fall back to the public property.
    """
    backend = getattr(client, "_backend", None)

    def known() -> int | None:
        with warnings.catch_warnings():  # the BlueZ property warns when unset; we log instead
            warnings.simplefilter("ignore")
            for holder, attribute in ((backend, "_mtu_size"), (backend, "mtu_size")):
                value = getattr(holder, attribute, None)
                if isinstance(value, int) and value > DEFAULT_MTU:
                    return value
        return None

    mtu = known()
    if mtu is None and getattr(backend, "_acquire_mtu", None) is not None:
        try:
            if getattr(backend, "services", None):  # discovery happened during connect
                await backend._acquire_mtu()  # noqa: SLF001 - the documented BlueZ workaround
                mtu = known()
        except Exception as error:  # noqa: BLE001 - a probe failure is not a link failure
            log(f"MTU probe unavailable ({type(error).__name__});"
                " measuring it from reply frames instead")
    if mtu is None:
        with warnings.catch_warnings():  # the BlueZ property warns when unset; we log instead
            warnings.simplefilter("ignore")
            value = getattr(client, "mtu_size", None)
        mtu = value if isinstance(value, int) and value > DEFAULT_MTU else None
    return mtu or DEFAULT_MTU

def mtu_from_reply(frame_bytes: int) -> int:
    """ATT MTU a reply frame of that size proves: frame + 3, capped at 517."""
    return min(frame_bytes + 3, MAX_MTU) if frame_bytes else 0

async def scan(seconds: float = SCAN_SECONDS) -> list[dict]:
    """Scan for boards by advertised name or service UUID; strongest first."""
    if BleakScanner is None:
        raise LinkError("bleak is not installed — pip install bleak")
    found: dict[str, dict] = {}

    def on_detection(device, advertisement) -> None:
        name = advertisement.local_name or device.name or ""
        if name == DEVICE_NAME or SERVICE_UUID in {u.lower() for u in advertisement.service_uuids or []}:
            found[device.address] = {"address": device.address, "name": name or DEVICE_NAME,
                                     "rssi": advertisement.rssi or 0}

    log(f"scanning {seconds:g} s for '{DEVICE_NAME}' / {SERVICE_UUID}")
    started = milliseconds()
    async with BleakScanner(detection_callback=on_detection):
        await asyncio.sleep(seconds)
    timing(f"scan finished in {duration(milliseconds() - started)} · {len(found)} board(s)")
    if not found:
        raise LinkError(f"no '{DEVICE_NAME}' found — another central may still hold the link "
                        "(one at a time), or the board is powered off")
    return sorted(found.values(), key=lambda board: -board["rssi"])

async def discover(seconds: float = SCAN_SECONDS) -> str:
    """Address of the strongest board nearby (--addr overrides this)."""
    boards = await scan(seconds)
    log(f"found {len(boards)} board(s); using {boards[0]['address']} ({boards[0]['rssi']} dBm)")
    return boards[0]["address"]

# ----------------------------------------------------------------- BlueZ pairing

BLUEZ_PAIR_TIMEOUT = 25.0  # `bluetoothctl --timeout`: the board answers security slowly
BLUEZ_INFO_TIMEOUT = 10.0
BLUEZ_BOND_POLL_SECONDS = 3.0  # how long BlueZ gets to store the bond `pair` reported
BLUEZ_BOND_POLL_STEP = 0.3
BLUEZ_AGENT_SETTLE = 0.2  # bluetoothctl registers its agent just after it starts
BLUEZ_PAIR_ATTEMPTS = 3  # pair tries per run: a cold pair loses the baseband race ~1 in 3
BLUEZ_PAIR_BACKOFF = (1.5, 2.5)  # seconds before retry 1 and retry 2
BLUEZ_PAIR_SETTLE = 1.0  # before the first pair, when a link was just torn down
STALE_LINK_SETTLE = 0.5  # after releasing a link BlueZ still held, before attaching
BOOT_HINT = ("the board may still hold a stale bond: hold BOOT for 8 s to erase NVS,"
             " then retry")

INFO_STATUS = re.compile(r"^\s*(Paired|Trusted|Connected):\s*(yes|no)\s*$",
                         re.IGNORECASE | re.MULTILINE)
# bluetoothctl prints these and still exits 0 — a bluez habit, so read the text too.
PAIR_REJECTED = re.compile(r"not available|Failed to (?:pair|connect)", re.IGNORECASE)
# Failures a second or two of patience fixes: the stack lost the baseband connection, the
# board was still re-advertising, or BlueZ was already busy with it. AuthenticationFailed
# is deliberately absent — a stale bond on the board never heals by itself (see BOOT_HINT)
# — and so is `not available`, which the auto-scan has already had its chance at.
PAIR_TRANSIENT = ("ConnectionAttemptFailed", "AuthenticationCanceled", "InProgress",
                  "Busy", "Page Timeout", "PageTimeout")
BLUEZ_ERROR = re.compile(r"org\.bluez\.Error\.(\w+)")

def transient_pair_failure(output: str) -> bool:
    """Does this ``pair`` failure deserve another attempt (``PAIR_TRANSIENT``)?"""
    if "AuthenticationFailed" in output or "not available" in output:
        return False  # a stale bond, or a device BlueZ does not have: retrying cannot help
    return any(marker in output for marker in PAIR_TRANSIENT)

def pair_failure_reason(output: str) -> str:
    """The BlueZ error code a pair attempt died with, else its first words."""
    codes = BLUEZ_ERROR.findall(output or "")
    if codes:
        return codes[-1]  # the last one is the one that ended the attempt
    return " ".join((output or "").split())[:60] or "no output"

def parse_bluez_info(output: str) -> dict:
    """``{"paired", "trusted", "connected"}`` from ``bluetoothctl info``; {} when unknown.

    The output is one ``Key: value`` line per property. A board BlueZ has never seen
    answers ``Device AA:… not available`` and carries no ``Paired`` line at all, which
    is a *missing* device rather than an unpaired one — hence the empty dict.
    """
    flags = {name.lower(): value.lower() == "yes"
             for name, value in INFO_STATUS.findall(output or "")}
    return flags if "paired" in flags else {}

ANSI = re.compile(r"\x1b\[[0-9;]*m")  # bluetoothctl colours its messages

# Lines that settle a `bluetoothctl pair`: success, a BlueZ error, or "not available".
PAIR_VERDICT = re.compile(
    r"Pairing successful|Failed to (?:pair|connect)|not available|"
    r"AuthenticationFailed|AuthenticationCanceled|AuthenticationRejected|"
    r"AuthenticationTimeout|ConnectionAttemptFailed", re.IGNORECASE)


def run_pair_command(argv: list[str], timeout: float) -> tuple[int, str]:
    """``bluetoothctl --timeout N pair``: stop as soon as the verdict line arrives.

    bluetoothctl keeps running for the whole ``--timeout`` window even after the pair
    it was asked to do has already finished, so waiting for its exit code cost the full
    25 s every time BlueZ had no bond yet. The process runs on a pseudo terminal (a
    pipe is block-buffered, so nothing would arrive before it exits), its output is read
    until the verdict line shows up, and it is stopped right there; a pair with no
    verdict at all still gets the whole window.
    """
    try:
        master, slave = pty.openpty()
    except (OSError, AttributeError) as error:
        return 126, f"{argv[0]}: {error}"
    try:
        child = subprocess.Popen(argv, stdin=subprocess.DEVNULL, stdout=slave, stderr=slave,
                                 close_fds=True)
    except FileNotFoundError:
        os.close(master); os.close(slave)
        return 127, f"{argv[0]}: not found"
    except OSError as error:
        os.close(master); os.close(slave)
        return 126, f"{argv[0]}: {error}"
    os.close(slave)
    collected = bytearray()
    settled = threading.Event()

    def reader() -> None:
        while True:
            try:
                chunk = os.read(master, 4096)
            except OSError:
                break
            if not chunk:
                break
            collected.extend(chunk)
            if PAIR_VERDICT.search(ANSI.sub("", collected.decode("utf-8", "replace"))):
                settled.set()
                break

    thread = threading.Thread(target=reader, daemon=True)
    thread.start()
    deadline = time.monotonic() + timeout
    while child.poll() is None and not settled.is_set() and time.monotonic() < deadline:
        settled.wait(0.1)
    finished_in_time = child.poll() is not None or settled.is_set()
    if child.poll() is None:
        child.terminate()
        try:
            child.wait(timeout=2)
        except subprocess.TimeoutExpired:
            child.kill()
            child.wait()
    thread.join(timeout=1)
    try:
        os.close(master)
    except OSError:
        pass
    text = ANSI.sub("", collected.decode("utf-8", "replace"))
    if not finished_in_time:
        return 124, f"{argv[0]}: no answer within {timeout:g} s"
    if settled.is_set() and "Pairing successful" in text:
        return 0, text  # the process was only stopped early, the pair itself succeeded
    if settled.is_set():
        return 1, text
    return (child.returncode if child.returncode is not None else 0), text


def run_command(argv: list[str], timeout: float) -> tuple[int, str]:
    """Run one command: ``(exit code, merged output)``; 127 when the binary is missing.

    bluetoothctl reports on stdout or on stderr depending on the verb, so both are
    merged; callers only look for ``ok``/``Failed``/``Paired: yes`` in the result.
    A ``pair`` call is settled on its verdict line instead of the exit code (see
    :func:`run_pair_command`) because bluetoothctl lingers for its whole --timeout.
    """
    if argv[:1] == ["bluetoothctl"] and "pair" in argv:
        return run_pair_command(argv, timeout)
    try:
        finished = subprocess.run(argv, capture_output=True, text=True,
                                  timeout=timeout, check=False)
    except FileNotFoundError:
        return 127, f"{argv[0]}: not found"
    except subprocess.TimeoutExpired:
        return 124, f"{argv[0]}: no answer within {timeout:g} s"
    except OSError as error:
        return 126, f"{argv[0]}: {error}"
    merged = "\n".join(part for part in (finished.stdout, finished.stderr) if part)
    return finished.returncode, ANSI.sub("", merged)  # plain text: the keywords must match

class BlueZAgent:
    """One long-lived ``bluetoothctl --agent NoInputNoOutput``, held open while pairing.

    BlueZ asks its agent for the Just Works confirmation *after* ``bluetoothctl pair``
    has returned, so an agent registered by that one-shot child is already gone:
    ``journalctl -u bluetooth`` shows ``new_auth() No agent available for request type 2``
    and ``device_confirm_passkey: Operation not permitted``, the pair command still
    exits 0, and no key is stored (``bluetoothctl info`` stays ``Paired: no``). Keeping
    one bluetoothctl alive — stdin open and never closed, so it does not see EOF and
    quit — leaves the registration in place while separate ``pair``/``trust``/
    ``disconnect`` calls run against it.

    ``start()``/``stop()`` are idempotent and never raise: a host without bluetoothctl
    only degrades the pairing step, it does not break the command.
    """

    def __init__(self, spawn=None, settle: float = BLUEZ_AGENT_SETTLE) -> None:
        self.spawn = spawn or self.spawn_bluetoothctl
        self.settle = settle     # seconds for the registration to reach BlueZ
        self.process = None
        self.failure = ""        # why it never started; empty while healthy

    @staticmethod
    def spawn_bluetoothctl():
        """The real agent: non-interactive bluetoothctl on an open stdin pipe."""
        return subprocess.Popen(["bluetoothctl", "--agent", "NoInputNoOutput"],
                                stdin=subprocess.PIPE, stdout=subprocess.DEVNULL,
                                stderr=subprocess.DEVNULL)

    def __enter__(self) -> "BlueZAgent":
        self.start()
        return self

    def __exit__(self, *_exception) -> None:
        self.stop()

    def start(self) -> bool:
        """Register the agent once; True when it is (already) up."""
        if self.process is not None:
            return True
        try:
            self.process = self.spawn()
        except (OSError, ValueError) as error:  # no bluetoothctl, or unusable Popen args
            self.failure = f"{type(error).__name__}: {error}"
            log(f"no BlueZ agent ({self.failure}) — pairing will most likely fail")
            return False
        if self.settle > 0:
            time.sleep(self.settle)  # registration happens right after the process starts
        timing("bluetoothctl agent started")
        return True

    def stop(self) -> None:
        """Terminate the agent; stopping twice, or after a failed start, is harmless."""
        process, self.process = self.process, None
        if process is None:
            return
        try:
            process.terminate()
            process.wait(timeout=2)
            timing("bluetoothctl agent stopped")
        except Exception as error:  # noqa: BLE001 - a stuck agent is not a command failure
            log(f"could not stop the BlueZ agent cleanly ({type(error).__name__}: {error})")
        finally:
            try:
                if process.stdin is not None:
                    process.stdin.close()
            except OSError:
                pass

class BlueZPairing:
    """The BlueZ half of a connect: bond, trust, then hand the board over to bleak.

    bleak registers no BlueZ agent, so it cannot bond. The board demands an encrypted
    link during the very first connect, BlueZ cancels it, and bleak reports
    ``failed to discover services, device disconnected``. Pairing through
    ``bluetoothctl`` *before* bleak connects leaves keys the link can encrypt with.

    The object records what the pre-step saw and did, so a link that still dies can
    rebuild the bond exactly once instead of guessing a second time.
    """

    def __init__(self, enabled: bool | None = None, runner=run_command,
                 sleeper=time.sleep, clock=milliseconds, scanner=None) -> None:
        self.enabled = sys.platform.startswith("linux") if enabled is None else enabled
        self.runner = runner
        self.sleeper = sleeper   # between bond polls; a no-op keeps the self-test instant
        self.clock = clock       # the poll's time base, fakeable offline alongside sleeper
        self.scanner = scanner or scan  # async: the one scan for a MAC BlueZ has forgotten
        self.available = True    # bluetoothctl answered at all
        self.paired = self.trusted = self.connected = False  # what `info` reported
        self.bonded = False      # a bond exists: pre-existing or just made
        self.attempted = False   # the pair command itself ran in this run
        self.disconnected = False  # a disconnect ran in this run: the board was released
        self.removed = False     # `bluetoothctl remove` dropped the host bond in this run
        self.repairs = 0         # clean re-bonds; never more than one
        self.scanned = False     # the re-discovery scan already ran in this run

    def needs_settle(self, *, prior_attempt: bool = False) -> bool:
        """Should the first ``pair`` wait for the board to re-advertise?

        A board that was connected a moment ago — still connected per ``info``, released
        by our own ``disconnect``, or dropped by the ``bluetoothctl remove`` that throws
        the host bond away — is not ready for a new central yet: pairing straight away can
        lose the baseband connection (``ConnectionAttemptFailed``) while the same command
        succeeds a second or two later. A scan that just re-created BlueZ's device object
        means the same thing, because ``bluetoothctl remove`` had disconnected the board.
        """
        return (prior_attempt or self.connected or self.disconnected or self.scanned
                or self.removed)

    def retryable(self, error: str) -> bool:
        """Bond looked fine but the link died anyway: worth one clean re-bond."""
        if not (self.enabled and self.available) or self.attempted or self.repairs:
            return False  # nothing was skipped, or the one re-bond is already spent
        return transient_attach_failure(error)

BLUEZ = BlueZPairing()  # module-wide like TIMING: one flag, one decision per run

def refresh_bluez_state(address: str, pairing: BlueZPairing) -> dict:
    """One ``bluetoothctl info`` folded into ``pairing``; {} when BlueZ has no device.

    A board BlueZ has never seen answers ``Device … not available`` and carries no
    ``Paired`` line, so the object keeps its previous values instead of guessing.
    """
    code, output = pairing.runner(["bluetoothctl", "info", address], BLUEZ_INFO_TIMEOUT)
    if code == 127:  # degraded, loudly: bleak alone cannot bond on BlueZ
        pairing.available = False
        return {}
    state = parse_bluez_info(output)
    if state:
        pairing.paired = bool(state.get("paired"))
        pairing.trusted = bool(state.get("trusted"))
        pairing.connected = bool(state.get("connected"))
    return state

def release_stale_link(address: str, pairing: BlueZPairing,
                       settle: float = STALE_LINK_SETTLE) -> None:
    """Drop a link BlueZ still holds, so the board advertises again before we attach.

    A ``ledctl`` killed by ``timeout``/Ctrl-C (before the signal handler existed) left
    ``Device1`` connected: the board kept ``bleConnected`` true, stopped advertising,
    and every later run died at ``connect did not finish in 25 s`` or in a pair
    sequence that never completed. ``bluetoothctl disconnect`` fixes it at once, so the
    warm path — a bond BlueZ already has, ``Connected: yes`` — releases the link itself
    and waits ``settle`` seconds for the board to re-advertise. A ``Connected: no``
    board is never touched: nothing holds it.
    """
    code, _ = pairing.runner(["bluetoothctl", "disconnect", address], BLUEZ_INFO_TIMEOUT)
    if code == 127:  # degraded, loudly: no bluetoothctl on this host
        pairing.available = False
        log(f"bluetoothctl not found — cannot release the stale link to {address}")
        return
    released = code == 0
    pairing.connected = pairing.connected and not released
    pairing.disconnected = pairing.disconnected or released
    log(f"releasing a stale link (bluetoothctl disconnect {address} …"
        f" {'ok' if released else 'failed'})")
    if released and settle > 0:
        pairing.sleeper(settle)  # the board needs a moment to advertise again

def bluez_forget(address: str, pairing: BlueZPairing) -> bool:
    """Throw the host's bond away (``bluetoothctl remove``): the clean re-bond starts here.

    Re-pairing on top of a bond the board has disowned cannot work. BlueZ keeps its old
    key, the board answers with its own, and every connect dies right after ``Connected:
    yes`` with ``failed to discover services, device disconnected``; a second ``pair`` only
    leaves BlueZ with a bond the board has never seen. ``remove`` deletes BlueZ's device
    object — host bond included — so the scan that follows re-creates it and one ``pair``
    starts from zero. ``paired``/``trusted``/``connected`` stop describing anything at that
    point, so they are cleared; ``removed`` makes the pair that follows wait for the board
    to re-advertise (``needs_settle``).
    """
    code, output = pairing.runner(["bluetoothctl", "remove", address], BLUEZ_INFO_TIMEOUT)
    if code == 127:  # degraded, loudly: no bluetoothctl on this host
        pairing.available = False
        log(f"bluetoothctl not found — cannot drop the host bond to {address}")
        return False
    ok = code == 0 and not re.search(r"not available|does not exist", output, re.IGNORECASE)
    if ok:
        pairing.paired = pairing.trusted = pairing.connected = pairing.disconnected = False
        pairing.bonded = False
        pairing.removed = True
    log(f"dropping the host bond and re-bonding (bluetoothctl remove {address} …"
        f" {'ok' if ok else 'failed'})")
    return ok

def confirm_bond(address: str, pairing: BlueZPairing,
                 seconds: float = BLUEZ_BOND_POLL_SECONDS,
                 step: float = BLUEZ_BOND_POLL_STEP) -> bool:
    """Poll ``bluetoothctl info`` until BlueZ really stored the bond (``Paired: yes``).

    ``bluetoothctl pair`` exits 0 as soon as the controller accepted the attempt; with
    no agent alive the Just Works confirmation is dropped and nothing is stored, yet the
    exit code still says ok. Only ``Paired: yes`` proves a bond, so the successful path
    waits up to ``seconds`` for BlueZ to catch up (usually the first poll). The last
    ``info`` also refreshes ``trusted``/``connected``, which decide the next steps.
    """
    started = pairing.clock()
    while True:
        state = refresh_bluez_state(address, pairing)
        if not pairing.available:  # bluetoothctl vanished: nothing to wait for
            return False
        if state.get("paired"):
            log(f"bluetoothctl info {address} … Paired: yes"
                f" (stored after {duration(pairing.clock() - started)})")
            return True
        if pairing.clock() - started >= seconds * 1000:
            log(f"bluetoothctl info {address} … Paired: no after {seconds:g} s")
            return False
        pairing.sleeper(step)

def bluez_pair(address: str, pairing: BlueZPairing, *,
               timeout: float = BLUEZ_PAIR_TIMEOUT) -> BlueZPairing:
    """pair → verify → trust → disconnect over bluetoothctl, one log line per step.

    ``pair`` runs only when BlueZ has no bond. There is deliberately no ``force``: pairing
    on top of an existing bond is what produced the mismatched keys in the first place —
    a bond that no longer works is dropped with :func:`bluez_forget` and rebuilt from zero.
    The exit code is not the answer — ``confirm_bond`` is — and a pair that reported success
    without a stored bond fails the run instead of letting bleak discover the hole.
    ``trust`` needs a bond and ``disconnect`` needs a connection; both failures stay log
    lines, never fatal.

    ``pair`` itself gets up to ``BLUEZ_PAIR_ATTEMPTS`` tries: a transient failure
    (``PAIR_TRANSIENT``) or a pair whose bond never appeared is retried after the
    ``BLUEZ_PAIR_BACKOFF`` delays, because the board takes a moment to re-advertise
    after a teardown and then accepts the very same command. ``AuthenticationFailed``
    and ``not available`` fail at once — see ``transient_pair_failure`` — and the
    terminal error names the last BlueZ text, since "Not connected" later on does not.
    """
    prior_attempt, pairing.attempted = pairing.attempted, True
    pair_ran = not pairing.paired

    def step(verb: str, argv: list[str], limit: float) -> tuple[bool, str]:
        code, output = pairing.runner(argv, limit)
        if code == 127:  # degraded, loudly: bleak alone cannot bond on BlueZ
            pairing.available = False
            log(f"bluetoothctl not found — skipping the BlueZ {verb} step")
            return False, output or ""
        return code == 0, output or ""

    if pair_ran:
        if pairing.needs_settle(prior_attempt=prior_attempt):
            # A link was live, or our own disconnect/`bluetoothctl remove` released it
            # moments ago: give the board time to advertise again before pairing.
            timing(f"waiting {BLUEZ_PAIR_SETTLE:.1f} s for the board to re-advertise")
            pairing.sleeper(BLUEZ_PAIR_SETTLE)
        # No --agent here on purpose: the agent is the long-lived one BlueZAgent started.
        # A second, short-lived registration would be gone before the confirm arrives.
        argv = ["bluetoothctl", "--timeout", f"{timeout:g}", "pair", address]
        last_error = ""  # the last BlueZ text, quoted by the terminal error
        bonded, attempts = False, 0
        for attempt in range(1, BLUEZ_PAIR_ATTEMPTS + 1):
            attempts = attempt
            ok, output = step("pair", argv, timeout + 5.0)
            if not pairing.available:  # bluetoothctl missing: the step said so already
                return pairing
            ok = ok and not PAIR_REJECTED.search(output)  # exit 0 with "not available" is a no
            if ok:
                log(f"bluetoothctl pair {address} … ok")
                pairing.paired = confirm_bond(address, pairing)
                bonded = pairing.paired
            else:
                refresh_bluez_state(address, pairing)  # a failed attempt may still bond it
                bonded = pairing.paired
            if bonded:
                break
            if ok:  # exit 0 but no stored bond: the Just Works confirm was lost — try again
                last_error = ("pairing reported success but BlueZ stored no bond"
                              " — is a system agent running?")
                reason, transient = "no bond stored", True
            else:
                last_error = " ".join(output.split())[:200] or "no output"
                reason, transient = pair_failure_reason(output), transient_pair_failure(output)
            if attempt == BLUEZ_PAIR_ATTEMPTS or not transient:
                break
            wait = BLUEZ_PAIR_BACKOFF[attempt - 1]
            log(f"bluetoothctl pair {address} … retry {attempt}/{BLUEZ_PAIR_ATTEMPTS - 1}"
                f" in {wait:g} s ({reason})")
            pairing.sleeper(wait)
        pairing.bonded = bonded
        if not bonded:  # a bond BlueZ did not store is a failure, not a warning
            advice = ("the board may be busy (another central is connected) or still"
                      " re-advertising: wait a few seconds and retry")
            if "AuthenticationFailed" in last_error:
                advice = BOOT_HINT
            elif "DoesNotExist" in last_error or "not available" in last_error:
                advice = ("BlueZ has no device object for this address: the board has to be"
                          " advertising (and not held by another central) for BlueZ to learn it")
            log(f"pair failed: {last_error} — {advice}")
            raise LinkError(f"BlueZ could not pair {address} in {attempts} attempt(s):"
                            f" {last_error} — {advice}")
    if pairing.paired and (pair_ran or not pairing.trusted):
        ok, _ = step("trust", ["bluetoothctl", "trust", address], BLUEZ_INFO_TIMEOUT)
        pairing.trusted = pairing.trusted or ok
        log(f"bluetoothctl trust {address} … {'ok' if ok else 'failed'}")
    if pairing.connected:  # only a live link needs releasing: one central at a time
        ok, _ = step("disconnect", ["bluetoothctl", "disconnect", address], BLUEZ_INFO_TIMEOUT)
        pairing.connected = pairing.connected and not ok
        pairing.disconnected = pairing.disconnected or ok
        log(f"bluetoothctl disconnect {address} … {'ok' if ok else 'failed'}")
    return pairing

def bluez_prepare(address: str, pairing: BlueZPairing | None = None) -> BlueZPairing:
    """Query BlueZ and bond *before* bleak connects — Linux only, default on.

    One ``bluetoothctl info`` (~100 ms) is the whole cost of a board that is already
    paired, trusted and idle; an unpaired board pays the pair step once, and only its
    outcome — a bond BlueZ really stored — counts.

    This is the synchronous core: callers inside the event loop want
    ``bluez_prepare_async``, which re-discovers a MAC BlueZ has forgotten first.
    """
    pairing = BLUEZ if pairing is None else pairing
    if not pairing.enabled:
        return pairing
    state = refresh_bluez_state(address, pairing)
    if not pairing.available:
        log("bluetoothctl not found — skipping the BlueZ pair step (bleak connects on its own)")
        return pairing
    if pairing.paired and pairing.trusted and pairing.connected:
        # A killed session left the link live: the board stays bleConnected, stops
        # advertising, and the attach below would wait out CONNECT_DEADLINE.
        release_stale_link(address, pairing)
    if pairing.paired and pairing.trusted and not pairing.connected:
        log(f"bluetoothctl info {address} … paired: yes, trusted: yes (no pairing needed)")
        return pairing
    if not pairing.paired:
        log(f"{address} is not paired in BlueZ — pairing first (bleak registers no"
            " agent, so it cannot bond on its own)")
    return bluez_pair(address, pairing)

async def bluez_prepare_async(address: str, pairing: BlueZPairing | None = None,
                              forget: bool = False) -> BlueZPairing:
    """``bluez_prepare``, but one scan first when BlueZ has no device for ``address``.

    ``--addr`` names a MAC BlueZ may have forgotten — ``bluetoothctl remove`` deletes the
    device object, so ``bluetoothctl pair`` answers ``Device … not available`` and nothing
    gets bonded. Only a scan makes BlueZ create the object again, so the same helper the
    ``scan`` subcommand uses runs once here (never twice: ``scanned`` gates it, and a board
    that is not advertising still fails — ``no 'Xlightbox' found`` or ``not available``).
    The async half only exists because the scan is async; the pair sequence is unchanged.

    ``forget`` (``--forget``) drops the host bond before anything else. ``bluetoothctl
    remove`` deletes BlueZ's device object *and* its key, which is exactly the state the
    scan below then re-creates — so the cure for a board that dies right after
    ``Connected: yes`` is one call: remove, scan, one clean ``pair``.
    """
    pairing = BLUEZ if pairing is None else pairing
    if pairing.enabled and forget and not pairing.removed:
        bluez_forget(address, pairing)  # --forget: never keep the bond we were told to drop
    if pairing.enabled and not pairing.scanned \
            and not refresh_bluez_state(address, pairing) and pairing.available:
        log(f"{address} unknown to BlueZ — scanning once to re-discover it")
        pairing.scanned = True  # one scan per run, whatever the outcome
        await pairing.scanner()  # raises 'no Xlightbox found' when nothing advertises
    return bluez_prepare(address, pairing)

def transient_attach_failure(error: str) -> bool:
    """Does a dead ``_attach()`` deserve a plain retry, rather than a re-pair?

    ``failed to discover services, device disconnected`` and a bare ``Not connected`` mean the
    board was gone before/while bleak subscribed — the bond itself was never in question, so a
    plain connect is the right answer. Matched case-insensitively: bleak and BlueZ disagree on
    the casing of "not connected".
    """
    text = (error or "").lower()
    return any(marker in text for marker in ATTACH_TRANSIENT)

def attach_failure_reason(error: str) -> str:
    """The short cause for a retry line: ``device disconnected``, not the whole sentence."""
    text = (error or "").lower()
    for marker in ATTACH_TRANSIENT:
        if marker in text:
            return marker
    return " ".join((error or "").split())[:60] or "no reason"

def bond_mismatch_hint(error: str) -> str:
    """Add ``BOND_MISMATCH_HINT`` — but only where it fits: a fresh bond the board refuses.

    That is a link that still dies at discovery, or a ``pair`` the board answered with
    ``AuthenticationFailed``. A ``no 'Xlightbox' found`` scan (board off, or another central
    holding it) is returned unchanged: erasing the board's NVS would not help there.
    """
    if transient_attach_failure(error) or "authenticationfailed" in (error or "").lower():
        return f"{error} — {BOND_MISMATCH_HINT}"
    return error

class Link:
    """One connection, many requests — the point of ``shell`` and ``batch``.

    ``mtu`` is what framing uses: ``--mtu`` if given, else the larger of what the
    stack reports and what reply frames proved (``learned``). ``negotiated`` is
    only the stack's own answer, which a failed large write falls back to.
    """

    def __init__(self, address: str, mtu_override: int | None = None,
                 learned: int = 0, sleeper=None, forget: bool = False) -> None:
        self.address, self.mtu_override = address, mtu_override
        self.sleeper = sleeper or asyncio.sleep  # the connect backoff, fakeable offline
        self.client: BleakClient | None = None
        self.forget = forget   # --forget: drop the host bond before the first connect
        self.negotiated = DEFAULT_MTU
        self.learned = min(max(learned, 0), MAX_MTU)  # from the cache: a proven floor
        self.probed = 0        # MTU a connect-time probe proved, 0 when not probed
        self.connections = 0   # links opened on this Link; > 1 means the board dropped it
        self._force_mtu: int | None = None  # framing MTU of the probe request only
        self._probe_failed = ""             # reason, so the slow-link warning stays single
        self._reply_max = 0
        self._pending: tuple[int, Reassembler, dict] | None = None  # live request slot

    @property
    def mtu(self) -> int:
        return self.mtu_override or self._force_mtu or max(self.negotiated, self.learned)

    @property
    def fallback_mtu(self) -> int:
        """What to suggest when the link rejects a large frame."""
        return self.negotiated if self.negotiated > DEFAULT_MTU else DEFAULT_MTU

    async def connect(self) -> None:
        """Bond over BlueZ behind a live agent, then connect: one plain retry, one clean re-bond.

        BlueZ cannot bond on bleak's behalf (no agent is registered), so the pair step
        runs before the link exists — and it needs an agent that outlives it, hence the
        ``BlueZAgent`` held open from just before ``bluez_prepare`` until the link is up
        (BlueZ may re-negotiate security on the first connect, so stopping it earlier
        would bring the original failure back). A MAC BlueZ has forgotten (``bluetoothctl
        remove``) is re-discovered with one scan before pairing, so ``--addr`` never needs
        a manual ``scan`` first. What happens when the link then dies is the ladder in
        ``_attach_with_retries``: one plain connect for a bond that is already there, and
        the clean re-bond only when even that dies. ``forget`` (``--forget``) runs the
        re-bond before the very first connect instead.
        """
        if BleakClient is None:
            raise LinkError("bleak is not installed — pip install bleak")
        started = milliseconds()
        agent = None
        if BLUEZ.enabled:  # --no-bluez-pair never starts a process
            agent = BlueZAgent()
            agent.start()
        try:
            if self.forget and not BLUEZ.enabled:
                log("--forget needs the BlueZ step: --no-bluez-pair leaves no bond to remove")
            # Nothing runs before the link, so the pair step blocks; only an address BlueZ
            # does not know at all — or one --forget just removed — pays for a scan, and the
            # event loop is free for it here.
            pairing = await bluez_prepare_async(self.address, forget=self.forget)
            await self._attach_with_retries(pairing)
        finally:
            if agent is not None:
                agent.stop()
        TIMING.connect_ms += milliseconds() - started  # pairing, link, subscribe, probe

    async def _attach_with_retries(self, pairing: BlueZPairing) -> None:
        """Attach behind BlueZ' verdict: one plain re-connect, then one clean re-bond.

        A bonded board whose link dies at discovery with ``failed to discover services,
        device disconnected`` has two possible causes. If the baseband connection was
        simply torn down a moment ago, the bond is fine and a plain connect 1.5 s later
        wins. If the *board* disowned the bond, no number of plain connects can help: its
        stored key no longer matches BlueZ's, so it accepts the link and drops it right
        after ``Connected: yes``. That is why there is exactly one plain retry and then
        ``_rebond`` — ``bluetoothctl remove`` + re-discovery + one ``pair`` — instead of
        the second plain retry and the extra ``pair`` on top of the stale bond that used to
        make the mismatch worse.

        Bounded per run: two plain attaches, one re-bond, a last attach. Every attach sits
        behind ``CONNECT_DEADLINE``, and a deadline is not a bond problem, so it never
        re-bonds. ``pairing.repairs``/``pairing.attempted`` keep it to one re-bond.
        """
        failure: LinkError | None = None
        for attempt in range(1, len(ATTACH_RETRY_BACKOFF) + 2):
            try:
                await self._attach_before_deadline()
                return
            except LinkError as error:
                failure = error
            if not (pairing.paired and transient_attach_failure(str(failure))):
                raise failure  # a bond-less or unrelated failure: nothing to retry here
            if attempt > len(ATTACH_RETRY_BACKOFF):
                break  # the one plain retry is spent
            wait = ATTACH_RETRY_BACKOFF[attempt - 1]
            log(f"connect retry {attempt}/{len(ATTACH_RETRY_BACKOFF)} in {wait:.1f} s"
                f" ({attach_failure_reason(str(failure))})")
            await self.sleeper(wait)
        if not pairing.retryable(str(failure)):
            raise failure  # no bond to fall back on, or the one re-bond already ran
        await self._rebond(pairing)

    async def _rebond(self, pairing: BlueZPairing) -> None:
        """Drop the host bond, re-discover the board, pair once, attach once — or say why not.

        The board's own bond is the half this host cannot repair over GATT, so a clean
        re-bond that still dies at discovery is diagnosed rather than retried: the error
        carries ``BOND_MISMATCH_HINT`` (BOOT 8 s, or ``POST /api/v1/ble/reset`` over Wi-Fi).
        """
        pairing.repairs += 1
        bluez_forget(self.address, pairing)  # never a second `pair` on the stale bond
        try:
            # The scan is the existing auto-scan: after `remove` BlueZ has no device object
            # for this MAC, so `pair` would answer "not available" without it.
            await bluez_prepare_async(self.address, pairing)
            await self._attach_before_deadline()
        except LinkError as error:
            raise LinkError(bond_mismatch_hint(str(error))) from None

    async def _attach_before_deadline(self) -> None:
        """``_attach`` behind ``CONNECT_DEADLINE``.

        bleak's own ``timeout`` covers the connect, but service discovery and the subscribe
        that follows can hang on their own (a link that never finished coming up printed
        nothing for 12 s), so the whole attach — connect, MTU probe, subscribe — is bounded.
        """
        try:
            await asyncio.wait_for(self._attach(), CONNECT_DEADLINE)
        except asyncio.TimeoutError:
            raise LinkError(f"connect did not finish in {CONNECT_DEADLINE:g} s") from None

    async def _attach(self) -> None:
        """One connection attempt: link, subscribe once, measure the MTU, remember the address.

        Called up to three times per run: two plain attempts, then one behind the clean
        re-bond — see ``_attach_with_retries``.
        """
        client = BleakClient(self.address, timeout=20.0)
        connected = subscribed = 0.0
        started = milliseconds()
        try:
            await client.connect()
            connected = milliseconds() - started
            try:
                pair_started = milliseconds()
                await client.pair()  # Just Works; BlueZ may already be bonded
                timing(f"pair() in {duration(milliseconds() - pair_started)}")
            except Exception as error:  # noqa: BLE001 - pairing is best effort, the write decides
                log(f"pair() skipped: {error}")
            subscribe_started = milliseconds()
            await client.start_notify(RESPONSE_UUID, self._on_indication)  # before any write
            subscribed = milliseconds() - subscribe_started
        except (BleakError, asyncio.TimeoutError, OSError) as error:
            try:
                await client.disconnect()
            except Exception:  # noqa: BLE001 - nothing to salvage
                pass
            raise LinkError(f"BLE link to {self.address} failed: {error}") from None
        except asyncio.CancelledError:
            # CONNECT_DEADLINE fired: release the half-open link so the board is free for
            # the next attempt (one central at a time), then let wait_for report the timeout.
            try:
                await client.disconnect()
            except Exception:  # noqa: BLE001 - nothing to salvage
                pass
            raise
        except Interrupted:
            # SIGTERM/SIGINT mid-attach: same release, then unwind out of the run.
            try:
                await client.disconnect()
            except Exception:  # noqa: BLE001 - nothing to salvage
                pass
            raise
        self.client = client
        self.connections += 1
        timing(f"connect {self.address} in {duration(connected)}")
        timing(f"subscribe (indications) in {duration(subscribed)}")
        self.negotiated = await negotiated_mtu(client)
        if self.mtu_override is None and self.mtu < FAST_MTU:
            await self.probe_mtu()  # one read-only request at 517; see its docstring
        log(f"connected {self.address} · mtu={self.mtu} payload={payload_bytes(self.mtu)}"
            f"{self._mtu_note()}")
        if self.mtu < SLOW_MTU and not self._probe_failed:  # the probe already warned once
            log(f"warning: mtu={self.mtu} < {SLOW_MTU} — multi-frame commands will be slow"
                " (bond via bluetoothctl, then re-run, or pass --mtu <negotiated>)")
        self._remember_mtu()

    async def probe_mtu(self) -> bool:
        """Measure the real ATT MTU with one read-only request framed at 517.

        BlueZ publishes nothing for this board (characteristics are write + indicate,
        so AcquireWrite/AcquireNotify fail and ``mtu_size`` stays 23). A 512 B
        indication could not have crossed a 23-byte ATT MTU, so the reply to a
        single ``{"op":"get"}`` is the honest measurement — and taking it *now*
        means the session's first command already runs at mtu=515 (payload 506)
        instead of crawling through 14-byte frames. ``--mtu`` suppresses this.
        """
        reported, started, failure = self.negotiated, milliseconds(), ""
        self._force_mtu = MAX_MTU
        try:
            await self.request({"op": "get"}, read_only=True, quiet=True)
        except LinkError as error:
            failure = str(error)
        finally:  # framing goes back to what the link really grants, whatever happened
            self._force_mtu = None
            elapsed = milliseconds() - started
            TIMING.probe_ms += elapsed
        if failure:
            proved = mtu_from_reply(self._reply_max)
            if proved >= FAST_MTU:  # a 512 B indication crossed the link: that is the answer
                self.learned = max(self.learned, proved)
                self.probed = self.learned
                timing(f"mtu probe in {duration(elapsed)} — {self._reply_max} B frame"
                       f" settled it (reply broke off: {failure})")
                self._remember_mtu()
                return True
            timing(f"mtu probe in {duration(elapsed)} (failed)")
            self._probe_failed = (f"mtu probe failed ({failure}); staying at mtu={self.mtu}"
                                  f" payload={payload_bytes(self.mtu)}")
            log(f"warning: {self._probe_failed} — multi-frame commands will be slow"
                " (bond via bluetoothctl, then re-run, or pass --mtu <negotiated>)")
            return False
        proved = mtu_from_reply(self._reply_max)
        if proved < FAST_MTU:  # the reply came in small frames: the stack really is narrow
            timing(f"mtu probe in {duration(elapsed)} (no gain)")
            self._probe_failed = (f"mtu probe proved only mtu={proved} payload={payload_bytes(proved)}"
                                  f" ({self._reply_max} B reply frames; BlueZ reported {reported})")
            log(f"warning: {self._probe_failed} — multi-frame commands will be slow"
                " (bond via bluetoothctl, then re-run, or pass --mtu <negotiated>)")
            return False
        self.learned = proved  # already set by _learn_mtu(); explicit for the note below
        self.probed = proved
        timing(f"mtu probe in {duration(elapsed)} — {self._reply_max} B reply frame")
        self._remember_mtu()  # the connect line right after reports it
        return True

    def _mtu_note(self) -> str:
        """Say where the framing MTU came from, since BlueZ hides the real one."""
        if self.mtu_override is not None:
            return f" (--mtu, stack reported {self.negotiated})"
        if self.probed >= FAST_MTU:
            return f" (probed; BlueZ reported {self.negotiated})"
        if self.learned > self.negotiated:
            where = f"a {self._reply_max} B reply frame" if self._reply_max else cache_path()
            return f" (learned from {where})"
        return " (stack reported)" if self.mtu > DEFAULT_MTU else " (BlueZ reports no ATT MTU)"

    def _remember_mtu(self) -> None:
        """Cache only an MTU the stack reported or a reply frame proved, never --mtu."""
        write_cache(self.address, max(self.learned, self.negotiated))

    def _learn_mtu(self, quiet: bool = False) -> None:
        """A reply frame of N bytes proves the ATT MTU is at least N + 3.

        BlueZ publishes no MTU for a board whose characteristics support neither
        write-without-response nor notify (this one: write + indicate), so the
        reply is the only honest measurement — and it is also the safe bound.
        """
        learned = mtu_from_reply(self._reply_max)
        if learned <= max(self.learned, self.negotiated):
            return
        self.learned = learned
        if self.mtu_override is None and not quiet:  # the probe reports itself
            log(f"mtu raised to {self.mtu} (reply frame {self._reply_max} B + 3)"
                f" — later requests use payload {payload_bytes(self.mtu)} B")
        self._remember_mtu()

    def _on_indication(self, _characteristic, data: bytearray) -> None:
        """One indication per frame; the firmware waits for each ATT ack."""
        pending = self._pending
        if pending is None:
            log(f"ignoring {len(data)} B indication outside a request")
            return
        request_id, reassembler, slot = pending
        if len(data) > 4 and int.from_bytes(data[2:4], "little") != request_id:
            log("ignoring a late fragment from an earlier request")  # link has history now
            return
        self._reply_max = max(self._reply_max, len(data))
        slot["frames"] = slot.get("frames", 0) + 1
        try:
            message = reassembler.feed(bytes(data))  # None until END
        except FrameError as error:
            slot["error"] = error
            slot["done"].set()
            return
        if message is not None:
            slot["message"] = message
            slot["done"].set()

    async def request(self, body: dict, *, read_only: bool = False,
                      timeout: float = RESPONSE_TIMEOUT, quiet: bool = False) -> dict:
        """Send one request over the live connection and return the parsed reply.

        ``quiet`` is for internal traffic (the MTU probe): it prints nothing and
        stays out of the session counters, which describe the user's lines.
        """
        if self.client is None:
            raise LinkError("not connected")
        if read_only and body.get("op") not in ("info", "get"):
            raise LinkError(f"refusing to send op {body.get('op')!r} from a read-only command")
        payload = json.dumps(body, separators=(",", ":")).encode("utf-8")
        if not 0 < len(payload) <= MAX_MESSAGE_BYTES:
            raise LinkError(f"request must be 1..{MAX_MESSAGE_BYTES} bytes, got {len(payload)}")

        mtu, request_id = self.mtu, random.randint(1, 0xFFFF)
        frames, slot = split_frames(payload, request_id, mtu), {"done": asyncio.Event()}
        self._pending = (request_id, Reassembler(request_id), slot)
        self._reply_max = 0
        if not quiet:
            log(f"mtu={mtu} payload={payload_bytes(mtu)} · {len(frames)} frame(s)"
                f" · requestId {request_id}")
        started = milliseconds()  # from the first write to the complete reply
        try:
            for index, frame in enumerate(frames):
                try:
                    await self.client.write_gatt_char(COMMAND_UUID, frame, response=True)
                except BleakError as error:
                    hint = ""
                    if mtu > self.fallback_mtu:
                        hint = (f" — the stack accepts at most {self.fallback_mtu};"
                                f" retry with --mtu {self.fallback_mtu}")
                    raise LinkError(f"write of frame {index + 1}/{len(frames)} ({len(frame)} B)"
                                    f" at mtu={mtu} failed: {error}{hint}") from None
            try:
                await asyncio.wait_for(slot["done"].wait(), timeout)
            except asyncio.TimeoutError:
                raise LinkError(f"no complete reply within {timeout:g} s (missing END?)") from None
            finally:
                self._learn_mtu(quiet=quiet)  # a big reply frame proves a big MTU
            elapsed = milliseconds() - started
            if "error" in slot:
                raise slot["error"]
            try:
                reply = json.loads(slot["message"].decode("utf-8"))
            except (UnicodeDecodeError, json.JSONDecodeError) as error:
                raise LinkError(f"malformed reply: {error}") from None
            if not quiet:  # the probe stays out of the session's own accounting
                TIMING.requests += 1
                TIMING.request_ms += elapsed
                spent = f" · {duration(elapsed)}" if TIMING.enabled else ""
                log(f"reply {len(slot['message'])} B in {slot.get('frames', 0)} frame(s)"
                    f" (largest {self._reply_max} B){spent}")
            return reply
        finally:
            self._pending = None

    async def close(self) -> None:
        if self.client is None:
            return
        try:
            await self.client.disconnect()
        except Exception:  # noqa: BLE001 - a lost link is already reported
            pass
        finally:
            self.client = None

async def open_link(addr: str | None, mtu_override: int | None = None,
                    force_scan: bool = False, forget: bool = False) -> Link:
    """Connect to ``addr``, else the cached board, else scan — in that order."""
    cache_started = milliseconds()
    cached = read_cache()
    cache_ms = milliseconds() - cache_started
    cached_addr = None if force_scan else cached.get("addr")
    proven = cached.get("mtu") if isinstance(cached.get("mtu"), int) else 0

    def proven_for(address: str) -> int:
        return proven if address == cached.get("addr") else 0  # MTU is per board/stack pair
    if addr:
        timing(f"--addr given ({duration(cache_ms)} reading the cache, not used)")
        link = Link(addr, mtu_override, proven_for(addr), forget=forget)
        await link.connect()
        return link
    if cached_addr:
        timing(f"cache hit ({duration(cache_ms)} read, no scan)")
        log(f"using cached address {cached_addr} ({cache_path()}) — '--scan' to rediscover")
        link = Link(cached_addr, mtu_override, proven, forget=forget)
        try:
            await link.connect()  # warm path: no scan, one connection attempt
            return link
        except LinkError as error:
            log(f"cached address unusable ({error}); rescanning")
    elif force_scan:
        timing(f"cache skipped (--scan, {duration(cache_ms)} read)")
    else:
        timing(f"no cached address ({duration(cache_ms)} read) — scanning")
    address = await discover()
    link = Link(address, mtu_override, proven_for(address), forget=forget)
    await link.connect()
    return link

async def send(addr: str | None, body: dict, *, mtu_override: int | None = None,
               read_only: bool = False, timeout: float = RESPONSE_TIMEOUT,
               force_scan: bool = False, forget: bool = False) -> dict:
    """One-shot request: connect, send, disconnect (``shell`` reuses a live Link)."""
    link = await open_link(addr, mtu_override, force_scan, forget)
    try:
        return await link.request(body, read_only=read_only, timeout=timeout)
    finally:
        await link.close()

def emit(envelope: dict) -> int:
    """Print the reply; exit 1 on any non-200 status or an ``error`` object."""
    if envelope.get("status") == 200 and "error" not in envelope:
        print(json.dumps(envelope.get("body"), indent=2, ensure_ascii=False))
        return 0
    print(json.dumps(envelope, indent=2, ensure_ascii=False), file=sys.stderr)
    log(f"board reported status {envelope.get('status')}")
    return 1

# -------------------------------------------------------------------- sessions

SESSION_HELP = """\
each line is a subcommand without the 'python3 tools/ledctl.py' prefix:
  info | get | scan | save | raw '<json>'
  on | off [--save auto|now|none]              power, default --save auto
  color '#RRGGBB' [--save auto|now|none]       pixel INDEX '#RRGGBB'
  pixels '#RRGGBB,#RRGGBB,...'                 brightness 0-100 | ledcount 1-72
  effect static|breathe|flow [--period MS] [--min PCT] [--max PCT]
                             [--tail N] [--gamma G] [--curve C]
  help            this list
  quit            close the link and exit (Ctrl+D does the same)
The link (--addr/--scan/--mtu) is opened once, before the first prompt; the MTU probe
runs there too, so every line below is a request on an already warm connection."""

async def ensure_link(link: Link) -> None:
    """Reconnect only when the client is really gone — never a second live link.

    A session holds one connection from the first prompt to ``quit``; opening
    another means the board or the stack dropped this one mid-session, so it is
    said out loud instead of hiding a slow line.
    """
    if link.client is None or link.client.is_connected:
        return  # open, or closed for good: request() reports the latter
    TIMING.reconnects += 1
    log(f"link lost — reconnecting (connection #{link.connections + 1}; the session"
        " should keep one link, so the board or the stack dropped this one)")
    link.client = None
    await link.connect()

async def run_line(link: Link, parser: argparse.ArgumentParser, line: str) -> int:
    """Run one subcommand line on the live link; returns its exit status."""
    try:
        args = parser.parse_args(shlex.split(line))
    except SystemExit as status:  # argparse has already explained itself
        return int(status.code or 2)
    if not args.command:
        print("no command on that line — try 'help'", file=sys.stderr)
        return 2
    if args.self_test:
        print("--self-test is not a session command", file=sys.stderr)
        return 2
    if getattr(args, "addr", None) or getattr(args, "mtu", None) is not None \
            or getattr(args, "scan", False) or getattr(args, "forget", False) \
            or getattr(args, "bluez_pair", True) is False:
        raise UsageError("--addr/--scan/--mtu/--forget/--bluez-pair belong to the session,"
                         " not to a line")
    if args.command == "scan":  # explicit rediscovery is still allowed
        print(json.dumps(await scan(args.timeout), indent=2))
        return 0
    body, read_only = command_request(args)
    return emit(await link.request(body, read_only=read_only))

async def run_session(args: argparse.Namespace) -> int:
    """shell: a REPL on one connection. batch: the same lines from stdin."""
    parser = build_parser()
    interactive = args.command == "shell"
    link: Link | None = None
    status = 0

    async def live() -> Link:
        nonlocal link
        if link is None:
            link = await open_link(args.addr, args.mtu, args.scan, args.forget)  # scan or cache, once
        else:
            await ensure_link(link)
        return link

    if interactive:  # shell opens the link before the first prompt, so no line pays for it
        try:
            link = await open_link(args.addr, args.mtu, args.scan, args.forget)
        except LinkError as error:  # nothing to hold open: say why and leave
            print(f"ledctl: {error}", file=sys.stderr)
            return 1

    try:
        while True:
            if interactive:
                sys.stderr.write("led> ")
                sys.stderr.flush()
                try:
                    line = input()  # blocking is fine: no request is in flight here
                except EOFError:
                    sys.stderr.write("\n")
                    break
            else:
                line = sys.stdin.readline()
                if not line:
                    break
            text = line.strip()
            if not text or text.startswith("#"):
                continue
            word = text.split()[0]
            if word in ("quit", "exit"):
                break
            if word == "help":
                print(SESSION_HELP, file=sys.stderr)
                continue
            try:
                await live()
                started = milliseconds()
                status = await run_line(link, parser, text)
                timing(f"{text} → {duration(milliseconds() - started)}")
            except UsageError as error:
                print(f"ledctl: {error}", file=sys.stderr)
                status = 2
            except LinkError as error:
                print(f"ledctl: {error}", file=sys.stderr)
                status = 1
            except KeyboardInterrupt:
                sys.stderr.write("\n")
                break
            if status and not (interactive or args.keep_going):
                log(f"stopping at the first non-zero status ({status}); --keep-going to continue")
                break
    finally:
        if link is not None:
            await link.close()
            count = TIMING.requests
            probe = f" (mtu probe {duration(TIMING.probe_ms)})" if TIMING.probe_ms else ""
            again = f", {TIMING.reconnects} reconnect(s)" if TIMING.reconnects else ""
            timing(f"session: connect {duration(TIMING.connect_ms)}{probe}{again}, {count}"
                   f" request{'' if count == 1 else 's'},"
                   f" {duration(TIMING.request_ms)} total")
    return 0 if interactive else status

# -------------------------------------------------------------------- requests

EFFECT_FIELDS = (  # argparse dest, JSON field, flag
    ("period", "periodMs", "--period"), ("min_percent", "minPercent", "--min"),
    ("max_percent", "maxPercent", "--max"), ("tail", "tail", "--tail"),
    ("gamma", "gamma", "--gamma"), ("curve", "curve", "--curve"),
)
EFFECT_ALLOWED = {"static": (), "breathe": ("period", "min_percent", "max_percent", "curve"),
                  "flow": ("period", "tail", "gamma", "curve")}

def set_state(patch: dict, save: str | None) -> dict:
    """Wrap a state patch in ``{"op":"set"}``; omit ``save`` to keep the board mode."""
    return {"op": "set", "state": dict(patch, **({} if save is None else {"save": save}))}

def build_effect(args: argparse.Namespace) -> dict:
    """Effect object; options the effect type does not use are rejected, not ignored."""
    effect = {"type": args.type}
    for dest, field, flag in EFFECT_FIELDS:
        value = getattr(args, dest)
        if value is None:
            continue
        if dest not in EFFECT_ALLOWED[args.type]:
            raise UsageError(f"{flag} does not apply to --type {args.type}")
        effect[field] = value
    if args.type == "breathe" and effect.get("maxPercent", 100) < effect.get("minPercent", 0):
        raise UsageError("--max must be greater than or equal to --min")
    return effect

def parse_raw(text: str) -> dict:
    """Validate a hand-written request object."""
    try:
        body = json.loads(text)
    except json.JSONDecodeError as error:
        raise UsageError(f"raw JSON is invalid: {error}") from None
    if not isinstance(body, dict) or not isinstance(body.get("op"), str):
        raise UsageError('raw JSON must be an object with a string "op"')
    return body

def command_request(args: argparse.Namespace) -> tuple[dict, bool]:
    """Map a subcommand to (request object, read_only)."""
    save = getattr(args, "save", None)
    if args.command in ("info", "get"):
        return {"op": args.command}, True
    if args.command == "pixels":  # sequential from index 0; the rest keep their colour
        return set_state({"pixels": [{"index": i, "color": c} for i, c in enumerate(args.colors)]}, save), False
    if args.command == "pixel":
        return set_state({"pixels": [{"index": args.index, "color": args.color}]}, save), False
    if args.command == "color":
        return set_state({"color": args.color}, save), False
    if args.command == "brightness":
        return set_state({"brightness": args.percent}, save), False
    if args.command == "ledcount":
        return set_state({"ledCount": args.count}, save), False
    if args.command == "effect":
        return set_state({"effect": build_effect(args)}, save), False
    if args.command in ("on", "off"):
        return set_state({"on": args.command == "on"}, save), False
    if args.command == "save":
        return {"op": "save"}, False
    if args.command == "raw":
        body = parse_raw(args.json)
        return body, body["op"] in ("info", "get")
    raise UsageError(f"unknown command {args.command!r}")

# ------------------------------------------------------------------- self-test

def self_test() -> int:
    """No BLE: check the splitter against the documented 2,362-byte body."""
    pixels = [{"index": i, "color": "#%06X" % (i * 0x2A55F7 % 0x1000000)} for i in range(72)]
    body = json.dumps(
        {"op": "set", "state": {"brightness": 100, "pixels": pixels, "save": "now",
                                "effect": {"type": "breathe", "periodMs": 4000,
                                           "minPercent": 10, "maxPercent": 100}}},
        separators=(",", ":")).encode("utf-8")
    assert len(body) == 2362, len(body)  # docs/ble-api.md: full 72-pixel set
    assert (payload_bytes(517), payload_bytes(247), payload_bytes(23)) == (506, 238, 14)

    frames = split_frames(body, 1, 517)
    assert len(frames) == 5, len(frames)
    assert all(HEADER_BYTES < len(frame) <= MAX_FRAME_BYTES for frame in frames)
    assert frames[0][:6] == bytes((1, FLAG_START, 1, 0, 0, 0))  # START on sequence 0
    assert frames[-1][1] == FLAG_END and frames[-1][4:6] == (4).to_bytes(2, "little")

    # MTU 23: 14-byte payload, >150 frames — slow, but byte-exact.
    narrow = split_frames(body, 1, 23)
    assert len(narrow) == -(-len(body) // 14) and len(narrow[0]) - HEADER_BYTES == 14

    # Single-frame reference packet from docs/ble-api.md.
    single = bytes((1, FLAG_START | FLAG_END, 1, 0, 0, 0)) + b'{"op":"get"}'
    assert split_frames(b'{"op":"get"}', 1, 517) == [single]

    for mtu in (23, 247, 517):
        reassembler, message = Reassembler(1), None
        for frame in split_frames(body, 1, mtu):
            message = reassembler.feed(frame)
        assert message == body, mtu

    # BlueZ repeats indications; duplicates of an already consumed fragment
    # must be ignored rather than reported as an out-of-order fragment.
    duplicate = Reassembler(1)
    frames = split_frames(body, 1, 517)
    assert duplicate.feed(frames[0]) is None
    assert duplicate.feed(frames[0]) is None  # same fragment again
    for frame in frames[1:-1]:
        assert duplicate.feed(frame) is None
    assert duplicate.feed(frames[-1]) == body

    # MTU precedence: --mtu wins, else the larger of stack-reported and proven.
    assert (Link("x", 23, 517).mtu, Link("x", None, 517).mtu) == (23, 517)  # no BLE needed
    assert Link("x", None).mtu == DEFAULT_MTU
    assert (mtu_from_reply(512), mtu_from_reply(20), mtu_from_reply(0)) == (515, 23, 0)
    assert payload_bytes(mtu_from_reply(512)) == payload_bytes(MAX_MTU) == 506  # same framing

    # Connect-time probe: 515 is the full-speed framing, so a cached 515 needs no probe.
    assert payload_bytes(515) == 506 and DEFAULT_MTU < FAST_MTU <= 515
    warm = Link("x", None, 515)  # an MTU proven by the cache: no probe, no link yet
    assert warm.mtu >= FAST_MTU and warm.probed == 0 and warm.connections == 0

    # Power commands: the whole CLI path (parse -> request body), without BLE.
    def request_for(line: str) -> dict:
        return command_request(build_parser().parse_args(shlex.split(line)))[0]
    assert request_for("on") == {"op": "set", "state": {"on": True, "save": "auto"}}
    assert request_for("off") == {"op": "set", "state": {"on": False, "save": "auto"}}
    assert request_for("off --save now") == {"op": "set", "state": {"on": False, "save": "now"}}
    assert request_for("on --save none") == {"op": "set", "state": {"on": True, "save": "none"}}
    # --addr/--scan/--mtu stay valid on either side of the subcommand (SUPPRESS defaults).
    for position in (["--addr", "AA:BB:CC:DD:EE:FF", "off"], ["off", "--addr", "AA:BB:CC:DD:EE:FF"]):
        assert getattr(build_parser().parse_args(position), "addr", None) == "AA:BB:CC:DD:EE:FF"
    # --bluez-pair / --no-bluez-pair: same placement rules, default on.
    assert getattr(build_parser().parse_args(["off"]), "bluez_pair", True) is True
    for position in (["--no-bluez-pair", "off"], ["off", "--no-bluez-pair"]):
        assert getattr(build_parser().parse_args(position), "bluez_pair", True) is False
    for position in (["--bluez-pair", "off"], ["off", "--bluez-pair"]):
        assert getattr(build_parser().parse_args(position), "bluez_pair", True) is True
    # --forget: like --addr, accepted on either side of the subcommand, off by default.
    assert getattr(build_parser().parse_args(["get"]), "forget", False) is False
    for position in (["--forget", "get"], ["get", "--forget"]):
        assert getattr(build_parser().parse_args(position), "forget", False) is True

    # BlueZ pre-step, offline: `bluetoothctl info` parsing and the command sequence,
    # driven by a fake runner — no adapter, no bluetoothd, no bleak.
    seen: list[str] = []
    stderr_log, globals()["log"] = log, seen.append  # --self-test stays one line of output
    paired_info = """\
Device AA:BB:CC:DD:EE:FF (public)
\tName: Xlightbox
\tAlias: Xlightbox
\tPaired: yes
\tTrusted: yes
\tConnected: no
\tServicesResolved: no
"""
    unpaired_info = paired_info.replace("Paired: yes", "Paired: no")
    unpaired_connected = unpaired_info.replace("Connected: no", "Connected: yes")
    untrusted_info = paired_info.replace("Trusted: yes", "Trusted: no")
    busy_info = untrusted_info.replace("Connected: no", "Connected: yes")
    missing_info = "Device AA:BB:CC:DD:EE:FF not available\n"
    assert parse_bluez_info(paired_info) == {"paired": True, "trusted": True, "connected": False}
    assert parse_bluez_info(unpaired_info)["paired"] is False
    assert parse_bluez_info(untrusted_info) == {"paired": True, "trusted": False, "connected": False}
    assert parse_bluez_info(busy_info)["connected"] is True
    assert parse_bluez_info(missing_info) == {}  # unknown device, not an unpaired one
    assert parse_bluez_info("") == {}

    def bluez_fixture(info: str, verdict=(0, ""), after: str | None = None,
                      scan_reveals: str | None = None, scans: list | None = None,
                      verdicts: list | None = None, sleeps: list | None = None
                      ) -> tuple[list[list[str]], BlueZPairing]:
        """A fake BlueZ: ``runner``, ``sleeper``/``clock`` and ``scanner``, no processes.

        ``after`` is what the following ``info`` calls report: the default ``None`` means
        the fixture never changes, i.e. a pair that reports success without storing a bond.
        ``scan_reveals`` is the ``info`` output the scan makes true — the device object
        BlueZ only creates once it has seen the board advertise. ``verdicts`` scripts one
        ``(exit code, output)`` per ``pair`` call (the retry matrix; the last one repeats),
        and ``sleeps`` records every wait the code asks for — retry backoff included.
        """
        calls: list[list[str]] = []
        current = {"info": info}
        elapsed = {"ms": 0.0}
        pairs = {"n": 0}

        def runner(argv, timeout):
            calls.append(list(argv))
            if "info" in argv:
                return 0, current["info"]
            if "pair" in argv:
                answer = verdict if not verdicts else verdicts[min(pairs["n"], len(verdicts) - 1)]
                pairs["n"] += 1
                if answer[0] == 0 and after is not None:
                    current["info"] = after  # BlueZ stored the bond the poll is waiting for
                return answer
            if "remove" in argv:
                current["info"] = missing_info  # `remove` deletes BlueZ's device object
                return 0, "Device AA:BB:CC:DD:EE:FF has been removed\n"
            return 0, "ok\n"

        def sleeper(seconds):  # a fake wait: the poll's clock advances without sleeping
            elapsed["ms"] += seconds * 1000
            if sleeps is not None:
                sleeps.append(seconds)

        async def fake_scan(seconds=SCAN_SECONDS):  # --self-test never starts a scanner
            if scans is not None:
                scans.append(seconds)
            if scan_reveals is not None:
                current["info"] = scan_reveals  # the board advertised: BlueZ now knows it
            return [{"address": "AA:BB:CC:DD:EE:FF", "name": DEVICE_NAME, "rssi": -40}]

        pairing = BlueZPairing(enabled=True, runner=runner, sleeper=sleeper,
                               clock=lambda: elapsed["ms"], scanner=fake_scan)
        return calls, pairing

    def fake_bluez(info: str, verdict=(0, ""), after: str | None = None,
                   verdicts: list | None = None, sleeps: list | None = None
                   ) -> tuple[list[list[str]], BlueZPairing]:
        """The synchronous path: bluez_prepare against fixtures, one scan never runs."""
        calls, pairing = bluez_fixture(info, verdict, after, verdicts=verdicts, sleeps=sleeps)
        bluez_prepare("AA:BB:CC:DD:EE:FF", pairing)
        return calls, pairing

    def verbs(calls: list[list[str]]) -> list[str]:
        return [next(w for w in ("info", "pair", "trust", "disconnect", "remove") if w in call)
                for call in calls]

    # Paired, trusted, idle: nothing but the query — the warm path stays one call.
    calls, pairing = fake_bluez(paired_info)
    assert verbs(calls) == ["info"], verbs(calls)
    assert pairing.paired and not pairing.attempted and not pairing.bonded
    # Unpaired: pair -> poll info -> trust -> disconnect, in that order.
    calls, pairing = fake_bluez(unpaired_info, after=paired_info.replace("Connected: no",
                                                                        "Connected: yes"))
    assert verbs(calls) == ["info", "pair", "info", "trust", "disconnect"], verbs(calls)
    pair_call = calls[1]
    assert pair_call[0] == "bluetoothctl" and "pair" in pair_call  # no short-lived --agent:
    assert "--agent" not in pair_call and "--timeout" in pair_call  # the agent is persistent
    assert pair_call[pair_call.index("--timeout") + 1] == f"{BLUEZ_PAIR_TIMEOUT:g}"
    assert pair_call[-2:] == ["pair", "AA:BB:CC:DD:EE:FF"]
    assert pairing.attempted and pairing.bonded and pairing.paired and pairing.trusted
    # pair exit 0 is not a bond: the Just Works confirm was lost, so the pair is retried;
    # a bond that never appears at all is still fatal after the last attempt.
    seen.clear()
    waits: list[float] = []
    calls, bondless = bluez_fixture(unpaired_info, sleeps=waits)
    try:
        bluez_prepare("AA:BB:CC:DD:EE:FF", bondless)
    except LinkError as error:
        assert "stored no bond" in str(error), error
    else:
        raise AssertionError("a pair without a stored bond must raise LinkError")
    assert verbs(calls).count("pair") == BLUEZ_PAIR_ATTEMPTS, verbs(calls)
    assert any("Paired: no" in line for line in seen), seen
    assert any("retry 2/2 in 2.5 s (no bond stored)" in line for line in seen), seen
    assert BLUEZ_PAIR_SETTLE not in waits, waits  # nothing was connected: no settle
    # Never seen by BlueZ: still pair (the cache may know an address BlueZ forgot).
    calls, _ = fake_bluez(missing_info, after=paired_info)
    assert verbs(calls) == ["info", "pair", "info", "trust"], verbs(calls)
    # `pair` exits 0 while printing "not available": the run must not call that ok, and
    # retrying cannot help (the auto-scan already had its chance) — one attempt only.
    seen.clear()
    calls, absent = bluez_fixture(missing_info, (0, f"Device AA:BB:CC:DD:EE:FF not available\n"))
    try:
        bluez_prepare("AA:BB:CC:DD:EE:FF", absent)
    except LinkError as error:
        assert "not available" in str(error), error
    else:
        raise AssertionError("an address BlueZ does not know must fail after one pair")
    assert verbs(calls).count("pair") == 1, verbs(calls)
    assert not absent.paired and not absent.bonded
    assert any("has to be advertising" in line for line in seen), seen
    # Paired but untrusted and connected: trust and release, no pair.
    calls, _ = fake_bluez(busy_info)
    assert verbs(calls) == ["info", "trust", "disconnect"], verbs(calls)
    # AuthenticationFailed: a stale bond on the board — one pair, then the BOOT hint.
    seen.clear()
    calls, rejected = bluez_fixture(unpaired_info, (1, "Failed to pair:"
                                                   " org.bluez.Error.AuthenticationFailed\n"))
    try:
        bluez_prepare("AA:BB:CC:DD:EE:FF", rejected)
    except LinkError as error:
        assert "AuthenticationFailed" in str(error), error
    else:
        raise AssertionError("a stale bond must fail instead of being retried")
    assert verbs(calls).count("pair") == 1, verbs(calls)  # never retried
    assert not rejected.bonded and not rejected.retryable("device disconnected")
    assert any("BOOT for 8 s" in line for line in seen), seen  # the recovery hint

    # The retry matrix (fake runner, fake clock): the cold path loses the baseband
    # connection ~1 run in 3, and the same command wins a moment later.
    transient_pair = (1, "Attempting to pair with AA:BB:CC:DD:EE:FF … Connected: yes\n"
                         "Failed to pair: org.bluez.Error.ConnectionAttemptFailed\n"
                         "… Connected: no\n")
    canceled_pair = (1, "Failed to pair: org.bluez.Error.AuthenticationCanceled\n")

    def pair_attempts(*answers: tuple[int, str]) -> tuple[list[list[str]], BlueZPairing, list]:
        """One bluez_prepare with a scripted verdict per pair attempt."""
        waits: list[float] = []
        calls, pairing = bluez_fixture(unpaired_info, verdicts=list(answers),
                                       after=paired_info, sleeps=waits)
        bluez_prepare("AA:BB:CC:DD:EE:FF", pairing)
        return calls, pairing, waits

    seen.clear()
    calls, recovered, waits = pair_attempts(transient_pair, (0, "ok\n"))
    # The failed attempt is re-checked (`info`): a pair that died may still have bonded.
    assert verbs(calls) == ["info", "pair", "info", "pair", "info", "trust"], verbs(calls)
    assert recovered.paired and recovered.bonded and recovered.trusted
    assert waits.count(BLUEZ_PAIR_BACKOFF[0]) == 1, waits  # 1.5 s, once
    assert any("retry 1/2 in 1.5 s (ConnectionAttemptFailed)" in line for line in seen), seen
    # Two transients: the second backoff is longer, and the third attempt may still win.
    seen.clear()
    calls, recovered, waits = pair_attempts(transient_pair, canceled_pair, (0, "ok\n"))
    assert verbs(calls).count("pair") == 3, verbs(calls)
    assert any("retry 1/2 in 1.5 s (ConnectionAttemptFailed)" in line for line in seen), seen
    assert any("retry 2/2 in 2.5 s (AuthenticationCanceled)" in line for line in seen), seen
    assert BLUEZ_PAIR_BACKOFF[1] in waits, waits
    assert recovered.bonded
    # Three transients: bounded, then an error that says what BlueZ said and what to try.
    seen.clear()
    calls, exhausted = bluez_fixture(unpaired_info, verdicts=[transient_pair], sleeps=waits)
    try:
        bluez_prepare("AA:BB:CC:DD:EE:FF", exhausted)
    except LinkError as error:
        text = str(error)
        assert "ConnectionAttemptFailed" in text and "another central" in text, text
        assert "3 attempt(s)" in text, text
    else:
        raise AssertionError("three transient failures must end the run")
    assert verbs(calls).count("pair") == BLUEZ_PAIR_ATTEMPTS, verbs(calls)  # bounded
    assert not exhausted.bonded
    # Only the listed markers are transient: a real rejection is not retried.
    assert transient_pair_failure("Failed to pair: org.bluez.Error.InProgress")
    assert transient_pair_failure("Failed to pair: org.bluez.Error.Busy")
    assert transient_pair_failure("Failed to pair: Page Timeout")
    assert transient_pair_failure("Failed to pair: org.bluez.Error.ConnectionAttemptFailed")
    assert not transient_pair_failure("Failed to pair: org.bluez.Error.AuthenticationFailed")
    assert not transient_pair_failure("Device AA:BB:CC:DD:EE:FF not available")
    assert not transient_pair_failure("org.bluez.Error.AlreadyExists")
    assert pair_failure_reason(transient_pair[1]) == "ConnectionAttemptFailed"

    # Settle: a board BlueZ still lists as connected needs a moment before the first pair
    # (`bluetoothctl disconnect` leaves it re-advertising), and so does one a scan just
    # re-created. Detectable, so the retry above is not the only defence.
    idle = BlueZPairing(enabled=True)
    assert not idle.needs_settle()
    idle.connected = True
    assert idle.needs_settle()
    idle.connected, idle.disconnected = False, True  # our own disconnect just ran
    assert idle.needs_settle()
    idle.disconnected, idle.scanned = False, True  # remove + scan: the same teardown
    assert idle.needs_settle()
    idle.scanned, idle.removed = False, True  # `bluetoothctl remove` alone releases the board
    assert idle.needs_settle()
    idle.removed = False
    assert not idle.needs_settle()
    assert idle.needs_settle(prior_attempt=True)
    seen.clear()
    waits = []
    timing_was, TIMING.enabled = TIMING.enabled, True  # the settle is a --timing note
    calls, settled = bluez_fixture(unpaired_connected, after=paired_info, sleeps=waits)
    bluez_prepare("AA:BB:CC:DD:EE:FF", settled)
    TIMING.enabled = timing_was
    assert waits[0] == BLUEZ_PAIR_SETTLE, waits  # before the first pair, not after a retry
    assert any(f"waiting {BLUEZ_PAIR_SETTLE:.1f} s for the board to re-advertise" in line
               for line in seen), seen
    assert settled.bonded
    # Missing bluetoothctl (127) degrades instead of failing the command.
    degraded = BlueZPairing(enabled=True, runner=lambda argv, timeout: (127, "not found"))
    bluez_prepare("AA:BB:CC:DD:EE:FF", degraded)
    assert not degraded.available and not degraded.attempted

    # `--addr` for a MAC BlueZ forgot (`bluetoothctl remove`): one scan re-creates the
    # device object, then the ordinary info/pair/info/trust sequence runs — no manual scan.
    scans: list[float] = []
    seen.clear()
    calls, forgotten = bluez_fixture(missing_info, after=paired_info,
                                     scan_reveals=unpaired_info, scans=scans)
    asyncio.run(bluez_prepare_async("AA:BB:CC:DD:EE:FF", forgotten))
    assert scans == [SCAN_SECONDS], scans  # exactly one scan, the default duration
    assert verbs(calls) == ["info", "info", "pair", "info", "trust"], verbs(calls)
    assert forgotten.scanned and forgotten.paired and forgotten.bonded and forgotten.trusted
    assert any("unknown to BlueZ — scanning once to re-discover it" in line for line in seen), seen
    # Still not advertising: one scan, then the honest failure — never a loop.
    scans = []
    seen.clear()  # log() was bound to this very list: clear it, never rebind it
    calls, gone = bluez_fixture(missing_info, (0, "Device AA:BB:CC:DD:EE:FF not available\n"),
                                scans=scans)  # scan_reveals None: BlueZ still has no device
    for attempt in range(2):  # the second run must not rescan either
        try:
            asyncio.run(bluez_prepare_async("AA:BB:CC:DD:EE:FF", gone))
        except LinkError as error:
            assert "not available" in str(error), error
        else:
            raise AssertionError(f"run {attempt + 1}: a board BlueZ cannot see must fail")
    assert scans == [SCAN_SECONDS], scans
    assert verbs(calls).count("pair") == 2, verbs(calls)  # one try per run, no retry
    assert not gone.paired and not gone.bonded
    assert any("has to be advertising" in line for line in seen), seen
    # --no-bluez-pair: no agent, no scan, no bluetoothctl call at all.
    scans = []

    async def counting_scan(seconds=SCAN_SECONDS):
        scans.append(seconds)
        return []

    def no_call(argv, timeout):
        raise AssertionError(f"--no-bluez-pair must not run {argv}")

    off = BlueZPairing(enabled=False, runner=no_call, scanner=counting_scan)
    assert asyncio.run(bluez_prepare_async("AA:BB:CC:DD:EE:FF", off)) is off
    assert scans == [] and not off.scanned and not off.attempted

    # The agent: one long-lived bluetoothctl, started/stopped idempotently, always with
    # a fake spawn — --self-test never touches the adapter.
    class FakeProcess:
        def __init__(self) -> None:
            self.events: list = []
            self.stdin = None

        def terminate(self) -> None:
            self.events.append("terminate")

        def wait(self, timeout=None) -> int:
            self.events.append(("wait", timeout))
            return 0

    spawned: list[FakeProcess] = []

    def fake_spawn() -> FakeProcess:
        spawned.append(FakeProcess())
        return spawned[-1]

    agent = BlueZAgent(spawn=fake_spawn, settle=0)
    assert agent.start() and agent.start() is True and len(spawned) == 1  # registered once
    assert agent.failure == ""
    agent.stop()
    agent.stop()  # second stop is a no-op
    assert spawned[0].events == ["terminate", ("wait", 2)], spawned[0].events

    def missing_spawn():
        raise FileNotFoundError("bluetoothctl")

    degraded_agent = BlueZAgent(spawn=missing_spawn, settle=0)
    assert degraded_agent.start() is False and degraded_agent.stop() is None
    assert "FileNotFoundError" in degraded_agent.failure

    # Retry decision: only a bond BlueZ called good, only for a dead/discovery failure.
    stale = BlueZPairing(enabled=True)
    stale.paired = True
    assert stale.retryable("BLE link to X failed: failed to discover services,"
                           " device disconnected")
    assert not stale.retryable("BLE link to X failed: no 'Xlightbox' found")
    stale.repairs = 1
    assert not stale.retryable("failed to discover services")  # one retry, never two
    assert not BlueZPairing(enabled=False).retryable("failed to discover services")
    primed = BlueZPairing(enabled=True)
    primed.attempted = True  # pair already ran before the first attempt
    assert not primed.retryable("failed to discover services")
    seen.clear()
    stale.runner = lambda argv, timeout: (0, paired_info)  # remove and pair both answer ok
    stale.sleeper = lambda _seconds: None
    bluez_forget("AA:BB:CC:DD:EE:FF", stale)  # the clean re-bond starts by dropping the bond
    assert stale.removed and not stale.paired and not stale.bonded and not stale.trusted
    assert any("dropping the host bond and re-bonding (bluetoothctl remove" in line
               for line in seen), seen
    bluez_pair("AA:BB:CC:DD:EE:FF", stale)  # one pair on a bond-free device: never a second
    assert [line.split()[1] for line in seen if line.split()[:1] == ["bluetoothctl"]] \
        == ["pair", "info", "trust"], seen

    # The bonded attach ladder (fake client, fake clock): a paired, idle board whose link
    # dies gets ONE plain re-connect, then the host bond is dropped and rebuilt — never a
    # second `pair` on top of it. CONNECT_DEADLINE bounds each attach.
    assert all(transient_attach_failure(f"BLE link to X failed: {text}")
               for text in ("failed to discover services, device disconnected",
                            "Not connected", "device disconnected"))
    assert not transient_attach_failure("BLE link to X failed: no 'Xlightbox' found")
    assert attach_failure_reason("BLE link to X failed: Not connected") == "not connected"
    assert not transient_attach_failure("") and attach_failure_reason("") == "no reason"

    class FakeBleak:
        """A BleakClient stand-in: ``outcomes`` scripts one result per connect attempt."""

        outcomes: list = []  # True = the link comes up, a str = it dies, "hang" = never
        built: list = []     # every client constructed, in connect order

        def __init__(self, address, timeout=None) -> None:
            self.address, self.mtu_size, self._backend = address, DEFAULT_MTU, None
            self.is_connected = False
            FakeBleak.built.append(self)

        async def connect(self) -> None:
            outcome = FakeBleak.outcomes.pop(0) if FakeBleak.outcomes else True
            if outcome == "hang":
                await asyncio.Event().wait()  # only CONNECT_DEADLINE ends this
            if outcome is not True:
                raise OSError(outcome)  # OSError, not BleakError: bleak may be absent
            self.is_connected = True

        async def pair(self) -> None:
            return None

        async def start_notify(self, _uuid, _callback) -> None:
            return None

        async def disconnect(self) -> None:
            self.is_connected = False

    real_bleak, real_cache = globals().get("BleakClient"), globals()["write_cache"]
    real_prepare, bluez_was = globals()["bluez_prepare_async"], BLUEZ.enabled
    state: dict = {}

    async def bonded_prepare(address, pairing=None, forget=False):
        """The real prepare ladder against the fixture: `info`, and after a remove the scan."""
        return await real_prepare(address, state["pairing"], forget)

    def attach_run(outcomes: list, forget: bool = False,
                   **bluez: object) -> tuple[Link, BlueZPairing, list, list]:
        """One Link.connect() against the fake client: no BLE, no bluetoothctl, no cache.

        ``bluez`` is passed to ``bluez_fixture``: a clean re-bond needs ``scan_reveals``
        (the scan that `remove` makes necessary) and ``after`` (the bond its pair stores).
        """
        calls, pairing = bluez_fixture(paired_info, **bluez)
        pairing.paired = pairing.trusted = True  # `info` says bonded: nothing to pair
        state["pairing"] = pairing
        FakeBleak.outcomes, FakeBleak.built = list(outcomes), []
        waits: list[float] = []
        seen.clear()

        async def snooze(seconds):  # the plain-connect backoff, recorded instead of slept
            waits.append(seconds)

        return (Link("AA:BB:CC:DD:EE:FF", MAX_MTU, sleeper=snooze, forget=forget),
                pairing, calls, waits)

    globals()["BleakClient"] = FakeBleak
    globals()["bluez_prepare_async"] = bonded_prepare
    globals()["write_cache"] = lambda *_args: None  # --self-test stays off the disk
    BLUEZ.enabled = False  # and starts no agent: connect() skips BlueZAgent
    try:
        # (a) bonded, the first attach dies: one plain retry brings the link up, no bond
        # work at all — the bond was fine, only the baseband connection was gone.
        link, pairing, calls, waits = attach_run(["device disconnected"],
                                                 scan_reveals=unpaired_info, after=paired_info)
        asyncio.run(link.connect())
        assert waits == [ATTACH_RETRY_BACKOFF[0]], waits  # 1.5 s, exactly one retry
        assert not any("pair" in call for call in calls), calls  # never re-paired
        assert not pairing.attempted and pairing.repairs == 0 and not pairing.removed
        assert len(FakeBleak.built) == 2 and link.connections == 1
        assert link.client is FakeBleak.built[-1]
        assert any("connect retry 1/1 in 1.5 s (device disconnected)" in line
                   for line in seen), seen

        # (a2) …and when even that plain retry dies the host bond is dropped and rebuilt:
        # one plain retry, then remove -> pair -> attach, and never a second `pair`.
        link, pairing, calls, waits = attach_run(["device disconnected", "Not connected"],
                                                 scan_reveals=unpaired_info, after=paired_info)
        asyncio.run(link.connect())
        assert waits == [ATTACH_RETRY_BACKOFF[0]], waits  # one plain retry, not two
        assert verbs(calls) == ["info", "info", "remove", "info", "info", "pair", "info",
                                "trust"], verbs(calls)
        assert len([call for call in calls if "pair" in call]) == 1, calls
        assert len([call for call in calls if "remove" in call]) == 1, calls
        assert calls[2][-2:] == ["remove", "AA:BB:CC:DD:EE:FF"], calls[2]  # by MAC, not a pair
        assert pairing.repairs == 1 and pairing.removed and pairing.bonded
        assert len(FakeBleak.built) == 3 and link.connections == 1  # 2 plain + 1 after re-bond
        assert any("dropping the host bond and re-bonding (bluetoothctl remove"
                   " AA:BB:CC:DD:EE:FF … ok)" in line for line in seen), seen
        assert not any("pairing once more" in line for line in seen), seen  # no re-pair

        # (b) bonded, every attach dies: two plain attaches, the clean re-bond, a last
        # attach — bounded to one `pair`, and the error names the board-side cure.
        link, pairing, calls, waits = attach_run(["Not connected"] * 3,
                                                 scan_reveals=unpaired_info, after=paired_info)
        try:
            asyncio.run(link.connect())
        except LinkError as error:
            text = str(error)
            assert "Not connected" in text, error
            assert "BOOT for 8 s" in text and "POST /api/v1/ble/reset" in text, text
        else:
            raise AssertionError("a bonded board whose attaches all die must raise LinkError")
        assert waits == [ATTACH_RETRY_BACKOFF[0]], waits
        assert len([call for call in calls if "pair" in call]) == 1, calls
        assert pairing.repairs == 1 and link.connections == 0
        assert len(FakeBleak.built) == 3, len(FakeBleak.built)  # 2 plain + 1 after re-bond
        assert any("connect retry 1/1 in 1.5 s (not connected)" in line for line in seen), seen

        # (b2) the clean re-bond is refused by the board (it keeps its own key): the run
        # still ends with the BOOT/reset hint instead of a bare pair error.
        rejected_rebond = (1, "Failed to pair: org.bluez.Error.AuthenticationFailed\n")
        link, pairing, calls, waits = attach_run(["device disconnected"] * 2,
                                                 scan_reveals=unpaired_info,
                                                 verdicts=[rejected_rebond])
        try:
            asyncio.run(link.connect())
        except LinkError as error:
            assert "AuthenticationFailed" in str(error), error
            assert "BOOT for 8 s" in str(error) and "POST /api/v1/ble/reset" in str(error), error
        else:
            raise AssertionError("a re-bond the board refuses must raise LinkError")
        assert verbs(calls).count("pair") == 1, verbs(calls)  # AuthenticationFailed: no retry
        assert pairing.repairs == 1 and not pairing.bonded and link.connections == 0
        # …and no hint where it would mislead: a scan that found nothing is not a bond issue.
        assert bond_mismatch_hint("no 'Xlightbox' found — another central?") \
            == "no 'Xlightbox' found — another central?"
        assert "BOOT for 8 s" in bond_mismatch_hint("BLE link to X failed: Not connected")

        # (b3) --forget: the host bond goes first, before any `info` — then one clean pair.
        link, pairing, calls, waits = attach_run([], forget=True,
                                                 scan_reveals=unpaired_info, after=paired_info)
        asyncio.run(link.connect())
        assert verbs(calls) == ["remove", "info", "info", "pair", "info", "trust"], verbs(calls)
        assert calls[0][-2:] == ["remove", "AA:BB:CC:DD:EE:FF"], calls[0]  # before anything
        assert waits == []  # no plain retry: the very first attach worked
        assert len(FakeBleak.built) == 1 and link.connections == 1
        assert pairing.removed and pairing.bonded
        assert any("dropping the host bond and re-bonding" in line for line in seen), seen

        # (c) an attach that hangs is cut off by CONNECT_DEADLINE (1 ms stand-in here, so
        # nothing waits 25 s): a deadline is not a bond problem, so it never re-pairs.
        link, pairing, calls, waits = attach_run(["hang"])
        deadline, globals()["CONNECT_DEADLINE"] = CONNECT_DEADLINE, 0.01
        try:
            try:
                asyncio.run(link.connect())
            except LinkError as error:
                assert "connect did not finish in" in str(error), error
            else:
                raise AssertionError("a hung attach must hit CONNECT_DEADLINE")
        finally:
            globals()["CONNECT_DEADLINE"] = deadline
        assert waits == [] and pairing.repairs == 0 and link.connections == 0
        assert not any("pair" in call for call in calls), calls
        assert len(FakeBleak.built) == 1, len(FakeBleak.built)

        # (d) a killed session left BlueZ holding the link: the warm path releases it
        # before attaching — one disconnect, one settle, one attach — so the board can
        # advertise again; a board `info` reports as Connected: no is not disconnected.
        async def warm_prepare(address, _pairing=None, forget=False):
            return await real_prepare(address, state["warm"])  # real warm path, fake BlueZ

        globals()["bluez_prepare_async"] = warm_prepare
        try:
            for info, stale in ((paired_info.replace("Connected: no", "Connected: yes"), True),
                                (paired_info, False)):  # bonded, trusted, idle: untouched
                waits = []
                calls, pairing = bluez_fixture(info, sleeps=waits)
                state["warm"] = pairing
                FakeBleak.outcomes, FakeBleak.built = [], []
                seen.clear()
                link = Link("AA:BB:CC:DD:EE:FF", MAX_MTU, sleeper=lambda _seconds: None)
                asyncio.run(link.connect())
                # bluez_prepare_async queries `info` twice (unknown-device check, then the
                # warm-path decision); the release is the only extra verb.
                assert verbs(calls) == (["info", "info", "disconnect"] if stale
                                        else ["info", "info"]), verbs(calls)
                assert waits == ([STALE_LINK_SETTLE] if stale else []), waits
                assert len(FakeBleak.built) == 1 and link.connections == 1  # one attach
                assert sum("releasing a stale link" in line for line in seen) == int(stale), seen
        finally:
            globals()["bluez_prepare_async"] = bonded_prepare  # back to the plain stub

        # SIGTERM/SIGINT: the handler raises instead of exiting, so the finally that
        # disconnects still runs; the exit code is 128 + the signal, never 0.
        for signum in (signal.SIGTERM, signal.SIGINT):
            try:
                on_signal(signum, None)
            except Interrupted as stop:
                assert stop.signum == signum and 128 + signum in (130, 143), stop.signum
            else:
                raise AssertionError(f"signal {signum} must unwind, not exit silently")
    finally:
        globals()["BleakClient"], globals()["write_cache"] = real_bleak, real_cache
        globals()["bluez_prepare_async"], BLUEZ.enabled = real_prepare, bluez_was

    globals()["log"] = stderr_log  # real logging from here on

    print(f"OK ({len(body)} B -> {len(frames)} frames @517, {len(narrow)} @23)")
    return 0
# ------------------------------------------------------------------------- CLI

def rgb(value: str) -> str:
    """Accept '#RRGGBB' in any case and normalize to upper case."""
    text = value.strip()
    if not re.fullmatch(r"#[0-9A-Fa-f]{6}", text):
        raise argparse.ArgumentTypeError(f"expected '#RRGGBB', got {value!r}")
    return text.upper()

def rgb_list(value: str) -> list[str]:
    """Comma-separated colours, at most one per LED."""
    colors = [rgb(part) for part in value.split(",")]
    if not 1 <= len(colors) <= 72:
        raise argparse.ArgumentTypeError(f"expected 1..72 colours, got {len(colors)}")
    return colors

def bounded(low: float, high: float, kind=int):
    """Range-checking argparse type; ``kind`` is int or float."""
    def parse(value: str):
        try:
            number = kind(value)
        except ValueError:
            raise argparse.ArgumentTypeError(f"expected {kind.__name__}, got {value!r}") from None
        if not low <= number <= high:
            raise argparse.ArgumentTypeError(f"expected {low}..{high}, got {number}")
        return number
    return parse

def build_parser() -> argparse.ArgumentParser:
    # --addr/--scan/--mtu are accepted before *and* after the subcommand, so
    # `ledctl.py --addr MAC shell` and `ledctl.py shell --addr MAC` both work:
    # SUPPRESS defaults keep the top-level value when the subcommand omits it.
    link = argparse.ArgumentParser(add_help=False)
    link.add_argument("--addr", metavar="ADDR", default=argparse.SUPPRESS,
                      help="BLE address (default: cached address, else scan for 'Xlightbox')")
    link.add_argument("--scan", action="store_true", default=argparse.SUPPRESS,
                      help="rediscover even when an address is cached")
    link.add_argument("--mtu", type=bounded(23, 517), metavar="N", default=argparse.SUPPRESS,
                      help="override the framing MTU (23-517); also suppresses the MTU probe")
    link.add_argument("--forget", action="store_true", default=argparse.SUPPRESS,
                      help="drop the host bond (bluetoothctl remove) and re-bond before"
                           " connecting, unconditionally")
    link.add_argument("--bluez-pair", dest="bluez_pair", action="store_true",
                      default=argparse.SUPPRESS,
                      help="bond via bluetoothctl before connecting (default: on, Linux)")
    link.add_argument("--no-bluez-pair", dest="bluez_pair", action="store_false",
                      default=argparse.SUPPRESS,
                      help="skip the bluetoothctl pairing step and let bleak connect as before")
    parser = argparse.ArgumentParser(
        prog="ledctl.py", description="Control the Xlightbox LED board over BLE GATT.",
        epilog="Protocol: docs/ble-api.md. Linux setup: docs/linux-ble.md.",
        parents=[link])
    parser.add_argument("--self-test", action="store_true", help="check framing offline, no BLE")
    parser.add_argument("--timing", action="store_true",
                        help="print per-step timings on stderr (always on for shell/batch)")
    save = argparse.ArgumentParser(add_help=False)
    save.add_argument("--save", choices=SAVE_MODES, help="persistence mode (default: board mode)")
    # on/off persist like the other setters but default to "auto": a power command that
    # silently stayed RAM-only would come back after a power cycle, which is rarely what
    # "turn it off" means. A separate parent keeps that default off the other setters.
    save_auto = argparse.ArgumentParser(add_help=False)
    save_auto.add_argument("--save", choices=SAVE_MODES, default="auto",
                           help="persistence mode (default: auto)")

    sub = parser.add_subparsers(dest="command", metavar="COMMAND")
    sub.add_parser("scan", help="list nearby boards (8 s)").add_argument(
        "--timeout", type=bounded(1, 60, float), default=SCAN_SECONDS, metavar="SECONDS",
        help="scan duration (default 8)")
    sub.add_parser("info", parents=[link], help="firmware versions and capabilities")
    sub.add_parser("get", parents=[link], help="full light and save state")
    sub.add_parser("on", parents=[link, save_auto], help="switch the light on")
    sub.add_parser("off", parents=[link, save_auto], help="switch the light off")
    sub.add_parser("color", parents=[link, save], help="set every LED to one colour").add_argument(
        "color", metavar="#RRGGBB", type=rgb)
    pixel = sub.add_parser("pixel", parents=[link, save], help="set a single LED")
    pixel.add_argument("index", type=bounded(0, 71), metavar="INDEX")
    pixel.add_argument("color", metavar="#RRGGBB", type=rgb)
    sub.add_parser("pixels", parents=[link, save], help="set LEDs from index 0 upwards").add_argument(
        "colors", metavar="#RRGGBB,#RRGGBB,...", type=rgb_list)
    sub.add_parser("brightness", parents=[link, save], help="global brightness").add_argument(
        "percent", type=bounded(0, 100), metavar="0-100")
    sub.add_parser("ledcount", parents=[link, save], help="how many LEDs are active").add_argument(
        "count", type=bounded(1, 72), metavar="1-72")

    effect = sub.add_parser("effect", parents=[link, save], help="static, breathe or flow")
    effect.add_argument("type", choices=("static", "breathe", "flow"))
    effect.add_argument("--period", metavar="MS", type=bounded(500, 60000), help="periodMs, 500-60000 (default 4000)")
    effect.add_argument("--min", dest="min_percent", metavar="PCT", type=bounded(0, 100), help="breathe floor (default 10)")
    effect.add_argument("--max", dest="max_percent", metavar="PCT", type=bounded(0, 100), help="breathe peak (default 100)")
    effect.add_argument("--tail", metavar="N", type=bounded(1, 72), help="flow LEDs lit at once (default 8)")
    effect.add_argument("--gamma", metavar="G", type=bounded(0.5, 3.0, float), help="flow tail falloff (default 1.8)")
    effect.add_argument("--curve", choices=CURVES, help="interpolation (default cosine)")

    sub.add_parser("save", parents=[link], help="persist the current configuration now")
    sub.add_parser("raw", parents=[link], help="send a hand-written request object").add_argument(
        "json", metavar='\'{"op":"get"}\'')
    sub.add_parser("shell", parents=[link],
                   help="interactive REPL: many subcommands, one connection")
    batch = sub.add_parser("batch", parents=[link],
                           help="run subcommand lines from stdin, one connection")
    batch.add_argument("--keep-going", action="store_true",
                       help="do not stop at the first non-zero status")
    return parser

def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    for name, default in (("addr", None), ("mtu", None), ("scan", False), ("forget", False),
                          ("bluez_pair", True)):  # SUPPRESS defaults
        setattr(args, name, getattr(args, name, default))
    TIMING.enabled = args.timing or args.command in ("shell", "batch")
    BLUEZ.enabled = bool(args.bluez_pair) and sys.platform.startswith("linux")
    if args.self_test:
        return self_test()
    if not args.command:
        parser.print_help(sys.stderr)
        return 2
    install_signal_handlers()  # SIGTERM/SIGINT close the link instead of orphaning it
    try:
        if args.command == "scan":
            boards = asyncio.run(scan(args.timeout))
            print(json.dumps(boards, indent=2))
            cached = read_cache()
            write_cache(boards[0]["address"],  # remember it for the next command
                        cached.get("mtu") if cached.get("addr") == boards[0]["address"] else None)
            return 0
        if args.command in ("shell", "batch"):
            return asyncio.run(run_session(args))
        body, read_only = command_request(args)
        return emit(asyncio.run(send(args.addr, body, mtu_override=args.mtu,
                                     read_only=read_only, force_scan=args.scan,
                                     forget=args.forget)))
    except UsageError as error:
        parser.error(str(error))  # argparse prints usage and exits 2
    except LinkError as error:
        print(f"ledctl: {error}", file=sys.stderr)
        return 1
    except Interrupted as stop:  # SIGTERM/SIGINT: the link is closed, the run is not done
        timing("interrupted — link closed")
        return 128 + stop.signum
    except KeyboardInterrupt:
        return 130
    return 1

if __name__ == "__main__":
    sys.exit(main())
