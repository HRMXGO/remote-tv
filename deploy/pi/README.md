# Raspberry Pi 4 hub setup (plan 5.2-5.9, 10.1)

Prototype install: code in `/opt/remotetv`, data in `/data` (or `RTV_DATA`), four services.

## Wiring (before first boot with the TV)

- Pi 4 **USB-C** port -> PiKVM-type power/data splitter: wall 5.1 V 3 A supply on the PWR side,
  data side -> USB-A port on the TV. **Check with a multimeter first: no continuity between the
  supply's 5 V and the TV-side VBUS pin** (5.1).
- Micro-HDMI **0** (next to USB-C) -> a TV HDMI input: CEC and the pairing screen.
- IR LED + transistor driver on **GPIO 18**, emitter on a lead at the TV's IR window. Optional
  receiver on GPIO 23 (uncomment `gpio-ir` in config.txt, then `RTV_EXEC_ARGS=--lirc-rx /dev/lirc1`).
- Ethernet preferred.

## Install

```bash
# on the Pi, Raspberry Pi OS Lite 64-bit (Bookworm or later)
git clone <repo> remote_tv && cd remote_tv
sudo ./deploy/pi/install.sh                  # full hub (arm C)
sudo ./deploy/pi/install.sh --software-hub   # brain only (arm B): no gadget, CEC, IR
sudo nano /data/config/config.toml           # [tv] host + MACs (data_dir, web_root, executor already set by install.sh)
sudo nano /etc/default/rtv-secrets           # optional: ANTHROPIC_API_KEY=... (root-only file)
sudo reboot
```

After boot: `journalctl -u rtv-brain -f` shows the pairing code/link for the phone (printed while no
phone is paired) and the component report (`TV driver : REAL ...`, `Executor : REAL ...`).
Pair another phone: `sudo systemctl kill -s SIGUSR1 rtv-brain`. Ask the TV for permission again
(Allow refused or missed): `sudo systemctl kill -s SIGUSR2 rtv-brain`.

What it changes in `/boot/firmware/config.txt` (one marked block, backup kept as `config.txt.rtv-backup`):

| Line | Why |
|---|---|
| `dtoverlay=dwc2,dr_mode=peripheral` | USB-C as a device for the HID gadget (only the Pi 4's USB-C can) |
| `dtoverlay=pwm-ir-tx,gpio_pin=18` | IR transmit with a hardware PWM carrier (`RTV_IR_OVERLAY=gpio-ir-tx` for the fallback) |
| `dtparam=audio=off` | analogue audio shares the PWM block |
| `hdmi_ignore_cec_init=1` | free; probably inert under KMS (5.5); boot silence is tested in S2 |

and appends `video=HDMI-A-1:1280x720M@60` to `cmdline.txt` (pairing screen readable from the sofa).

## Services

| Unit | User | Does |
|---|---|---|
| `rtv-gadget-setup` | root, oneshot | builds the configfs gadget (kbd `/dev/hidg0`, mouse `/dev/hidg1`, consumer `/dev/hidg2`) and binds `RTV_HID_VARIANT` (default always attached, OD-10) |
| `rtv-gadgetd` | root | `/run/rtv/gadget.sock`: fixed verbs `bind <variant>`, `unbind`, `status`, `hdmi on/off`; only root and `rtv-exec` |
| `rtv-executor` | `rtv-exec` | `/run/rtv/executor.sock` (group `rtv-ipc`), sandboxed: no IP, AF_UNIX only, device allow-list |
| `rtv-brain` | `rtv-brain` | `python -m remotetv --config /data/config/config.toml` |

## Morning checks (in order)

```bash
systemctl status rtv-gadget-setup rtv-gadgetd rtv-executor rtv-brain
cat /sys/class/udc/*/state                    # 'configured' while the TV is on and has enumerated us
ls -l /dev/hidg* /dev/cec0 /dev/lirc0 /run/rtv/
sudo /usr/local/sbin/rtv-gadgetd status       # one-shot: same verbs as the socket
P="sudo -u rtv-brain /opt/remotetv/hub/.venv/bin/python -m remotetv.execclient.probe"
cd /opt/remotetv/hub
$P status                  # caps, usb state, cec la/pa, temp, throttled (0x0 = healthy supply)
$P key home                # HID F5 -> Samsung Home [V R4]; then up/down/left/right/ok/back
$P key volume_up           # F10 [U direction]
$P type "hello"            # needs a focused text field on the TV
$P mouse 100 0             # pointer, if the app shows one
$P ir mute                 # IR emitter aimed? samsung32 0xE0E0F00F
$P cec-claim; $P cec-power # with the TV ON only (5.4 rule 3)
$P cec-standby             # Standby to address 0
$P cec-wake                # claim + Image View On; --ucp for User Control Pressed+Power
$P ir power_on             # discrete ON [U]
$P pairing 123456 https://remotetv.local:8443/pair   # pairing screen on the hub's HDMI input
$P events                  # watch CEC + USB state while switching the TV on/off
```

Low-level fallbacks if the executor misbehaves: `cec-ctl -d /dev/cec0 --playback -t0 --image-view-on`,
`ir-ctl -d /dev/lirc0 --send=FILE` (file from `remotetv_exec.ir.to_irctl_file`).

## Mac (development)

```bash
cd hub && .venv/bin/python -m remotetv_exec --mock --mock-log /tmp/rtv-exec.jsonl
# brain config: [executor] client = "auto"  socket = "/tmp/rtv-executor.sock"
```
