#!/bin/bash
# Turn a stock Raspberry Pi OS Lite 64-bit (Bookworm+) on a Pi 4 into a Remote TV hub (plan 5.2-5.3, 10.1).
# Prototype simplifications (see docs/impl/REPORT_exec.md): code in /opt/remotetv (not signed
# /data/releases), no read-only root, no updater, no firewall rules.
#
#   sudo ./deploy/pi/install.sh                 # full hub (arm C): brain + executor + gadget + CEC + IR
#   sudo ./deploy/pi/install.sh --software-hub  # brain only (arm B)
#   sudo ./deploy/pi/install.sh --no-apt --no-boot-config
# Env: RTV_DATA (default /data), RTV_IR_OVERLAY (pwm-ir-tx|gpio-ir-tx, default pwm-ir-tx), RTV_HID_VARIANT.
set -euo pipefail

SOFTWARE_HUB=0; DO_APT=1; DO_BOOT=1
for a in "$@"; do
  case "$a" in
    --software-hub) SOFTWARE_HUB=1 ;;
    --no-apt) DO_APT=0 ;;
    --no-boot-config) DO_BOOT=0 ;;
    -h|--help) sed -n '2,10p' "$0"; exit 0 ;;
    *) echo "unknown option $a" >&2; exit 2 ;;
  esac
done
[ "$(id -u)" = 0 ] || { echo "run as root (sudo)" >&2; exit 1; }

HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)
DEST=/opt/remotetv
DATA=${RTV_DATA:-/data}
IR_OVERLAY=${RTV_IR_OVERLAY:-pwm-ir-tx}
BOOT=/boot/firmware; [ -d "$BOOT" ] || BOOT=/boot
step() { echo; echo "==> $*"; }

if ! grep -q "Raspberry Pi 4" /proc/device-tree/model 2>/dev/null; then
  echo "warning: not a Raspberry Pi 4 ($(tr -d '\0' < /proc/device-tree/model 2>/dev/null || echo unknown)); gadget wiring is specified for the Pi 4 only"
fi

if [ $DO_APT = 1 ]; then
  step "packages"
  apt-get update
  apt-get install -y python3 python3-venv rsync
  [ $SOFTWARE_HUB = 1 ] || apt-get install -y v4l-utils   # cec-ctl, ir-ctl
fi

step "users and groups"
for g in rtv-ipc rtv-hid; do getent group $g >/dev/null || groupadd --system $g; done
id rtv-brain >/dev/null 2>&1 || useradd --system --no-create-home --shell /usr/sbin/nologin --user-group rtv-brain
usermod -aG rtv-ipc rtv-brain
if [ $SOFTWARE_HUB = 0 ]; then
  id rtv-exec >/dev/null 2>&1 || useradd --system --no-create-home --shell /usr/sbin/nologin --user-group rtv-exec
  usermod -aG rtv-hid,video,tty,rtv-ipc rtv-exec
fi

step "code -> $DEST"
mkdir -p "$DEST"
rsync -a --delete --exclude '.venv' --exclude '__pycache__' --exclude '.pytest_cache' \
  --exclude '/data/' --exclude '/config.toml' "$REPO/hub/" "$DEST/hub/"
[ -d "$REPO/web" ] && rsync -a --delete "$REPO/web/" "$DEST/web/"
python3 -m venv "$DEST/hub/.venv"
"$DEST/hub/.venv/bin/pip" install --quiet --upgrade pip
"$DEST/hub/.venv/bin/pip" install --quiet -r "$DEST/hub/requirements.txt"
chown -R root:root "$DEST"; chmod -R go-w "$DEST"

step "data -> $DATA"
mkdir -p "$DATA"/{config,secrets,profiles,paths,traces,staging}
# The brain writes identity.json and tls/ directly under data_dir, so it owns $DATA itself.
chown rtv-brain:rtv-brain "$DATA"
chown -R rtv-brain:rtv-brain "$DATA"/{config,secrets,profiles,paths,traces,staging}
chmod 700 "$DATA/secrets"
if [ ! -f "$DATA/config/config.toml" ] && [ -f "$REPO/hub/config.example.toml" ]; then
  # Same file as the Mac's, with the Pi's paths: data in $DATA, web app from $DEST/web,
  # executor on (full hub) or off (--software-hub).
  EXEC_CLIENT=auto; [ $SOFTWARE_HUB = 1 ] && EXEC_CLIENT=none
  sed -e "s|^data_dir = .*|data_dir = \"$DATA\"          # set by install.sh|" \
      -e "s|^web_root = .*|web_root = \"$DEST/web\"     # set by install.sh|" \
      -e "s|^client = \"none\" .*|client = \"$EXEC_CLIENT\"                    # set by install.sh|" \
      "$REPO/hub/config.example.toml" > "$DATA/config/config.toml"
  chown rtv-brain:rtv-brain "$DATA/config/config.toml"
  echo "   edit $DATA/config/config.toml (TV IP and MACs under [tv])"
fi
# API keys for cloud AI live here (root-only; systemd reads it for the brain), e.g.
#   ANTHROPIC_API_KEY=sk-ant-...
if [ ! -f /etc/default/rtv-secrets ]; then
  install -m 600 /dev/null /etc/default/rtv-secrets
  echo "# ANTHROPIC_API_KEY=sk-ant-..." > /etc/default/rtv-secrets
fi
cat > /etc/default/rtv <<EOV
RTV_DATA=$DATA
RTV_HID_VARIANT=${RTV_HID_VARIANT:-kbd+mouse+consumer}
# Extra executor flags, e.g. --lirc-rx /dev/lirc1
RTV_EXEC_ARGS=
EOV

step "runtime dir, udev, modules"
install -m 644 "$HERE/rtv-tmpfiles.conf" /etc/tmpfiles.d/rtv.conf
systemd-tmpfiles --create /etc/tmpfiles.d/rtv.conf
if [ $SOFTWARE_HUB = 0 ]; then
  install -m 644 "$HERE/99-rtv.rules" /etc/udev/rules.d/99-rtv.rules
  install -m 644 "$HERE/modules-rtv.conf" /etc/modules-load.d/rtv.conf
  udevadm control --reload-rules || true
  install -m 755 "$HERE/rtv-gadget-setup.sh" /usr/local/sbin/rtv-gadget-setup
  install -m 755 "$HERE/rtv-gadgetd.py" /usr/local/sbin/rtv-gadgetd
fi

if [ $SOFTWARE_HUB = 0 ] && [ $DO_BOOT = 1 ]; then
  step "boot config ($BOOT/config.txt, cmdline.txt)"
  CFG="$BOOT/config.txt"
  if ! grep -q "# >>> remotetv" "$CFG"; then
    cp "$CFG" "$CFG.rtv-backup"
    cat >> "$CFG" <<EOC

# >>> remotetv (deploy/pi/install.sh; see deploy/pi/README.md)
[pi4]
# USB-C port as a device for the HID gadget (5.2). Requires the power/data splitter.
dtoverlay=dwc2,dr_mode=peripheral
# IR transmit on GPIO 18 (5.7). PWM is shared with analogue audio, so audio is off.
dtoverlay=$IR_OVERLAY,gpio_pin=18
dtparam=audio=off
# Optional IR receiver for learning: moved off GPIO 18 (5.2)
#dtoverlay=gpio-ir,gpio_pin=23
# Costs nothing, relied on by nothing; [U] whether it has any effect under KMS (5.5)
hdmi_ignore_cec_init=1
[all]
# <<< remotetv
EOC
  fi
  CMD="$BOOT/cmdline.txt"
  if [ -f "$CMD" ] && ! grep -q "video=HDMI-A-1" "$CMD"; then
    cp "$CMD" "$CMD.rtv-backup"
    # Pairing screen legible from a sofa (5.5). cmdline.txt must stay one line.
    sed -i '1 s/$/ video=HDMI-A-1:1280x720M@60/' "$CMD"
  fi
fi

step "systemd units"
install -m 644 "$HERE/systemd/rtv-brain.service" /etc/systemd/system/
sed -i "s#@DATA@#$DATA#g" /etc/systemd/system/rtv-brain.service
UNITS="rtv-brain.service"
if [ $SOFTWARE_HUB = 0 ]; then
  for u in rtv-gadget-setup.service rtv-gadgetd.service rtv-executor.service; do
    install -m 644 "$HERE/systemd/$u" /etc/systemd/system/
  done
  UNITS="rtv-gadget-setup.service rtv-gadgetd.service rtv-executor.service $UNITS"
else
  sed -i 's/ rtv-executor.service//g' /etc/systemd/system/rtv-brain.service
fi
systemctl daemon-reload
systemctl enable $UNITS

step "done"
echo "Reboot to apply boot configuration, then check:"
echo "  systemctl status rtv-gadget-setup rtv-gadgetd rtv-executor rtv-brain"
echo "  ls -l /dev/hidg* /dev/cec0 /dev/lirc* /run/rtv/"
echo "  cat /sys/class/udc/*/state      # 'configured' once the TV has enumerated the keyboard"
echo "  sudo -u rtv-brain $DEST/hub/.venv/bin/python -m remotetv.execclient.probe status   # see README"
