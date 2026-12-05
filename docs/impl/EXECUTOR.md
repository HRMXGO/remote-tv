# Executor (lane `exec`): ops, client, mock mode

Plan refs: 5.2-5.9, 8.4. Code: `hub/remotetv_exec/` (daemon), `hub/remotetv/execclient/` (brain side).

## Run

```bash
cd hub
.venv/bin/python -m remotetv_exec --mock                      # socket /tmp/rtv-executor.sock, fake TV in standby
.venv/bin/python -m remotetv_exec --mock --mock-tv-power on --mock-log /tmp/rtv-exec-log.jsonl -v
# Pi 4 (installed by deploy/pi/install.sh as rtv-executor.service):
python -m remotetv_exec --backend linux --socket /run/rtv/executor.sock --group rtv-ipc
```

Mock TV: USB host is `configured` only while the fake TV is on (as on the real set, plan 5.6);
CEC Image View On / User Control Pressed+Power(0x6D) wakes it, `<Standby>` to 0 sleeps it,
Give Device Power Status answers; IR samsung32 discrete ON/OFF/toggle work; every TV-side
action is appended to `--mock-log` as JSON lines.

## Brain side

```python
from remotetv.execclient import make_executor_client, ExecutorOps
client = make_executor_client(cfg.get("executor_socket"))   # None -> NullExecutorClient (arm B)
caps = await client.capabilities()   # {"kbd","mouse","consumer","cec","ir_tx","ir_rx","wol","hdmi_out","usb_rebind"} -> bool
res = await client.call("hid.key", {"iface": "kbd", "usage": 0x52, "action": "tap"})
ops = ExecutorOps(client)            # returns interfaces.StepResult
await ops.hid_key("up")              # also accepts Samsung names: "KEY_UP"
await ops.ir_key("power_on")         # samsung32 from keymap.IR_CODES
await ops.cec_wake(); await ops.cec_standby(); await ops.cec_power_status()
step, on_tv = await ops.hid_type(typed="hel", new="hello")   # plan 6.9 prefix rule, 64-key batches
client.on_event(lambda ev, d, sub: ...); await client.subscribe("cec")   # cec.rx / cec.state; "status" -> usb.state
```

Suggested brain config key (brain lane owns the file): `[executor] socket = "/tmp/rtv-executor.sock"`
(Mac) / `"/run/rtv/executor.sock"` (Pi). Absent -> no executor.

`call()` never raises. Result:

| field | meaning |
|---|---|
| `ok` | bool |
| `r` | op result (`{}` if none) |
| `err`, `msg` | error code (8.4 table, plus client-side `E_CONN`, `E_TIMEOUT`) |
| `delivery` | `done`, `not_delivered` (provably never reached the TV: another channel is allowed even for relative actions, 4.6) or `ambiguous` (never resend) |
| `rx_us`, `done_us` | executor monotonic clock |

`ExecutorOps` maps to `Status`: ok -> `sent_unverified`; `E_UNSUPPORTED` -> `unsupported`;
not-delivered -> `failed` (data.delivery tells the router a fallback is safe); ambiguous -> `sent_unverified`
with `detail` starting `ambiguous:`.

## Wire (plan 8.4)

4-byte big-endian length + UTF-8 JSON (<= 16 KiB). `hello` first; `seq` strictly increasing per connection.

| op | args `a` | result `r` |
|---|---|---|
| `hello` | `proto` [1], `nonce` | `proto`, `caps`, `limits` {max_key_hz 25, max_hold_ms 5000, max_seq 64}, `clock_us`, `backend` |
| `hid.key` | `iface` kbd/consumer, `usage`, `mods`, `action` tap/down/up, `hold_ms` (down) | {} |
| `hid.seq` | `iface`, `keys` [[mods, usage], ...] <= 64, `interval_ms` | `sent` (also on error) |
| `hid.mouse` | `dx`, `dy`, `wheel`, `buttons` (non-zero = click, auto-released) | {} |
| `hid.release_all` | - | {} |
| `cec.claim` / `cec.release` | `type` playback, `osd_name` | `la`, `pa` |
| `cec.tx` | `to`, `opcode`, `params`, `reply_opcode`?, `timeout_ms` | `reply` {from, opcode, params} if any |
| `cec.subscribe` / `status.subscribe` | - | `sub`; events `cec.rx`, `cec.state` / `usb.state`, `overflow` |
| `ir.tx` | `proto` samsung32 + `code` "0xE0E09966" + `repeat`; or `raw` + `carrier_hz`, `duty_pct`, `us` | {} |
| `ir.learn` | `action` start, `timeout_ms` | `raw` |
| `wol.tx` | `mac`, `count`, `interval_ms` | `E_UNSUPPORTED` on the Pi (brain sends WoL, 5.8) |
| `usb.rebind` | `variant` kbd+mouse+consumer / mouse+consumer / none | `state` |
| `hdmi.set` | `mode` pairing/dark/blank/off | `mode` |
| `hdmi.show` | `title`, `code`, `qr_text` | {} |
| `status.get` | - | `usb`, `cec`, `hdmi`, `ir`, `temp_c`, `throttled`, `uptime_s`, `queues` |
| `heartbeat` | - | {} |
| `flush` | - | `dropped` (queued requests answered `E_EXPIRED`) |

Executor-enforced safety: Standby to broadcast refused (`E_BAD_ARG`); Active Source (0x82) and
Request Active Source (0x85) refused unless `--cec-allow`; with no logical address only the wake
message (0x04, 0x0D, 0x44+0x6D) to the TV after `cec.claim` (`E_CEC_UNCONFIGURED`); nothing claimed
at boot; key pacing at `max_key_hz`; hold above `max_hold_ms` -> `E_RATE`; all keys released on
disconnect and `flush`.
