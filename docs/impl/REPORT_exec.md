# Lane report: `exec` (executor, brain-side client, Pi 4 deploy)

Plan: `docs/plans/fable/remote_tv_20261204_203730_v4.md` sections 5.2-5.9, 8.4, 10.1.
Interface reference for other lanes: `docs/impl/EXECUTOR.md`. No change to `interfaces.py`.

## What works (against the mock; Linux backend untested on hardware)

| Piece | Path | Status |
|---|---|---|
| Executor daemon, 8.4 framing (4-byte BE length + JSON, 16 KiB cap), req/res/evt | `hub/remotetv_exec/server.py`, `protocol.py` | Tested |
| `hello` first and version negotiation, strictly increasing `seq` (`E_SEQ`), TTL from `rx_us` on the executor's monotonic clock (`E_EXPIRED`), FIFO queues per channel (hid, cec, ir, ctl) depth 32 (`E_BUSY`) | `server.py` | Tested |
| All 8.4 ops: `hid.key` (tap/down/up with hold), `hid.seq` (<= 64, reports `sent` even on failure), `hid.mouse`, `hid.release_all`, `cec.claim/release/tx/subscribe`, `ir.tx` (samsung32 or raw), `ir.learn`, `wol.tx`, `usb.rebind`, `hdmi.set/show`, `status.get/subscribe`, `heartbeat`, `flush` | `server.py` | Tested on mock |
| Safety enforced in the executor: key pacing at `max_key_hz` (25), hold above `max_hold_ms` -> `E_RATE`, auto-release at `hold_ms`, all keys released on disconnect and `flush`; CEC Standby never broadcast, Active Source / Request Active Source refused by default, only the wake message from the unregistered address and only after `cec.claim` (`E_CEC_UNCONFIGURED`) | `server.py` | Tested |
| Events: subscription number + counter `n`, 256-event drop-oldest buffer, `overflow` event with the drop count | `server.py` | Tested |
| Samsung32 IR timing generator (67 durations, 38 kHz, 1/3 duty, 108 ms repeat period), `ir-ctl` file writer/parser | `ir.py` | Pinned by unit tests |
| HID report building (boot kbd 8 B, mouse 4 B with move splitting, consumer 16-bit) + report descriptors | `hid.py` | Tested; descriptors pinned to the gadget script by a test |
| Mock backend: fake TV whose USB host is `configured` only while on, CEC wake/standby/power-status/audio-status, IR discrete ON/OFF/toggle decoding, fault injection, JSON-lines action log | `backends/mock.py` | Tested |
| Linux backend: `/dev/hidg*` non-blocking writes (`EAGAIN` for 100 ms -> `E_USB_TIMEOUT`, UDC state check -> `E_USB_DOWN`), CEC via `cec-ctl` (claim, Image View On, custom command, named queries with reply parsing, `--wait-for-msgs` listener -> `cec.rx`), IR via `ir-ctl --send/--receive`, HDMI pairing screen on `/dev/tty1` (QR if `segno` installed), status (UDC, temp, `vcgencmd get_throttled`, HPD), rebind via gadget helper | `backends/linux.py` | Parsers unit-tested; **not run on a Pi** |
| Brain-side `ExecutorClient` (`call()` never raises; returns `ok`, `r`, `err`, `delivery` = done / not_delivered / ambiguous), lazy connect + reconnect, re-subscribe after reconnect, event callbacks; `NullExecutorClient` for arm B; `make_executor_client(socket)` | `hub/remotetv/execclient/client.py` | Tested; already loaded by brain's `core/adapters.load_executor` (verified end-to-end with the mock daemon) |
| `ExecutorOps` -> `StepResult` with the 4.6/4.7 status mapping; HID keys from Samsung's keyboard map, US layout + 6.9 longest-prefix typing in 64-key batches with partial-failure accounting, IR code table, CEC wake/standby/power status, pairing screen | `execclient/executor_ops.py`, `keymap.py` | Tested |
| Probe CLI for morning hardware tests | `python -m remotetv.execclient.probe ...` | Smoke-tested against the mock |
| Pi 4 deploy: configfs gadget script (3 HID functions, self-powered, remote wakeup clear), root gadget helper with fixed verbs + SO_PEERCRED check, udev rules, tmpfiles, modules-load, 4 systemd units (executor sandboxed: `IPAddressDeny=any`, AF_UNIX only, device allow-list), `install.sh` (users/groups, venv, config.txt block, cmdline 720p, `--software-hub`), README with wiring and a morning check list | `deploy/pi/` | Scripts syntax-checked; gadget helper verbs tested against a fake sysfs; **not run on a Pi** |

## How to run

```bash
cd hub
.venv/bin/python -m remotetv_exec --mock [--mock-tv-power on] [--mock-log /tmp/rtv-exec.jsonl]   # /tmp/rtv-executor.sock
# brain config.toml:  [executor] client = "auto"   socket = "/tmp/rtv-executor.sock"
.venv/bin/python -m remotetv.execclient.probe status | key home | type hello | cec-wake | ir power_on | events
# Pi:  sudo ./deploy/pi/install.sh && sudo reboot   (see deploy/pi/README.md)
```

## Tests

`cd hub && .venv/bin/pytest -q tests/test_exec_*.py` -> **24 passed in ~4 s** (Python 3.15 venv; all lane
files also compile under 3.9, so 3.11 syntax is safe).

- `test_exec_units.py` (7): samsung32 constants and repeat period, ir-ctl file round-trip, HID reports,
  gadget-script descriptors == Python descriptors, typing rules/keymap, cec-ctl output parsers.
- `test_exec_server.py` (16): hello/caps, protocol violations (`E_PROTO`, `E_SEQ`, `E_BAD_ARG`, unknown op),
  tap + `E_USB_DOWN` while TV asleep, `E_USB_TIMEOUT` is ambiguous, TTL expiry and `E_BUSY` at depth 32,
  long press cap/auto-release/release on disconnect, flush, mouse click splitting, CEC rules + wake +
  power status + addressed standby, unregistered wake-only, IR incl. failures, events + overflow (44 dropped
  of 300), ctl ops (wol unsupported, rebind, pairing screen, status), hid typing with partial failure,
  client reconnect + Null client, the real CLI daemon as a subprocess.
- `test_exec_gadgetd.py` (1): helper verbs against a fake configfs/sysfs tree; free-form input refused.

## Deferrals (per brief: simplest thing the plan allows)

- **Remote executor profile (5.10)**: no TCP listener, no authenticated encryption, no 500 ms / 2 s
  heartbeat watchdog. Unix socket only. `heartbeat` op exists as a no-op.
- **Root-helper hardening**: `rtv-updater`, signed releases, read-only root, `/data/releases/<seq>` + `current`
  link, firewall/Local-only egress; code goes to `/opt/remotetv`.
- **CEC via the kernel API**: the Linux backend shells out to `cec-ctl` (claim, tx, named queries,
  `--wait-for-msgs` listener) rather than ioctls on `/dev/cec0`. Generic `cec.tx` with `reply_opcode` only
  returns a reply for the named queries (power status, audio status, OSD name, physical address, CEC
  version); other replies arrive as `cec.rx` events.
- **IR via `ir-ctl`** subprocess (temp file), not direct LIRC ioctls. `ir.learn` uses `ir-ctl --receive --one-shot`.
- **HDMI output modes**: `dark`/`blank` via console escapes; `off`/`on` via the helper writing the DRM
  connector `status`; no DRM dumb-buffer renderer; QR only if `segno` is installed (not added to requirements).
- `status.subscribe` emits `usb.state` (1 s UDC poll on Linux) only; no `hdmi.hpd`/`health` events.
- Executor-side `wol.tx` works only in the mock with `--mock-wol` (topology P); the Pi returns
  `E_UNSUPPORTED` by design (5.8).
- Status LED blink codes, push button, hardware watchdog, metering-plug instrument: not built.

## Known risks / [U] to check in the morning

1. **Gadget + splitter**: whether the TV enumerates the composite gadget, and which UDC states the Pi 4
   reports across TV power states (`configured`/`suspended`). The executor refuses HID writes unless
   `configured` (`E_USB_DOWN`, not delivered), so if the Pi reports something else while working, HID
   will look dead: check `cat /sys/class/udc/*/state` first.
2. **HID key meanings** on this TV: F9/F10 direction for volume, F11/F12 for channel, GUI key -> settings,
   consumer-page media keys. All in `execclient/keymap.py`, easy to flip.
3. **hidg numbering**: assumes creation order gives kbd=hidg0, mouse=hidg1, consumer=hidg2; override with
   `RTV_EXEC_ARGS=--hidg-kbd ...` in `/etc/default/rtv` if not.
4. **cec-ctl output parsing** is based on v4l-utils' documented format; if `cec.claim` returns `la: null`
   on a working bus, the parser needs the real output (run `cec-ctl -d /dev/cec0 --playback --osd-name "Remote TV"`).
   `--wait-for-msgs` may only see broadcasts and messages to our address.
5. **IR**: `pwm-ir-tx` vs `gpio-ir-tx`; `ir-ctl --duty-cycle` support depends on the driver; community
   Samsung codes are [U] for this set. `dtparam=audio=off` is set because PWM is shared.
6. **systemd sandbox**: `DeviceAllow=char-hidg/char-cec/char-lirc` names come from `/proc/devices`;
   if the executor gets `E_PRIV`, check those names or temporarily remove `DevicePolicy=closed`.
7. **Timeouts across lanes**: the brain's `router.exec_call` wraps calls in `max(2 s, ttl+1 s)`. A full
   64-key `hid.seq` takes about 3.1 s at 25 keys/s; brain's text path uses `ttl_ms=5000`, so it fits.
   A `cec.claim` with a slow bus can take a few seconds; brain uses `ttl_ms=5000` there too.
8. `ExecutorOps.cec_power_status()` gets `E_CEC_UNCONFIGURED` (-> `None`) until `cec.claim` has
   succeeded; that is deliberate (5.4 rules 1, 3), callers claim first.
