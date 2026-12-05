#!/bin/bash
# Create the Remote TV composite USB HID gadget (plan 5.2, 5.3, 5.6). Runs as root at boot
# (rtv-gadget-setup.service), before rtv-gadgetd. Needs dtoverlay=dwc2,dr_mode=peripheral.
#   kbd      boot keyboard, 8-byte reports      -> /dev/hidg0
#   mouse    relative mouse + wheel, 4 bytes    -> /dev/hidg1
#   consumer consumer control, 16-bit usage     -> /dev/hidg2
# Descriptor hex is pinned to hub/remotetv_exec/hid.py by tests/test_exec_units.py.
set -euo pipefail

G=/sys/kernel/config/usb_gadget/rtv
VARIANT="${RTV_HID_VARIANT:-kbd+mouse+consumer}"   # OD-10: always attached by default tonight

KBD_DESC=05010906a101050719e029e71500250175019508810295017508810395057501050819012905910295017503910395067508150025650507190029658100c0
MOUSE_DESC=05010902a1010901a1000509190129031500250195037501810295017505810305010930093109381581257f750895038106c0c0
CONSUMER_DESC=050c0901a101150026ff0319002aff03751095018100c0

hex_to_file() {  # hex string -> binary file, no xxd needed
  local hex=$1 out=$2 esc=""
  for ((i = 0; i < ${#hex}; i += 2)); do esc+="\\x${hex:i:2}"; done
  printf '%b' "$esc" > "$out"
}

modprobe libcomposite
mountpoint -q /sys/kernel/config || mount -t configfs none /sys/kernel/config

if [ ! -d "$G" ]; then
  mkdir -p "$G"
  echo 0x1d6b > "$G/idVendor"     # Linux Foundation (prototype only; a product needs its own VID/PID)
  echo 0x0104 > "$G/idProduct"    # Multifunction Composite Gadget
  echo 0x0100 > "$G/bcdDevice"
  echo 0x0200 > "$G/bcdUSB"
  mkdir -p "$G/strings/0x409"
  echo "rtv-$(cat /sys/firmware/devicetree/base/serial-number 2>/dev/null | tr -d '\0' | tail -c 8 || echo 0001)" \
    > "$G/strings/0x409/serialnumber"
  echo "Remote TV" > "$G/strings/0x409/manufacturer"
  echo "Remote TV Keyboard" > "$G/strings/0x409/product"

  mkdir -p "$G/configs/c.1/strings/0x409"
  echo "HID" > "$G/configs/c.1/strings/0x409/configuration"
  echo 0xC0 > "$G/configs/c.1/bmAttributes"   # self-powered, remote wakeup clear (5.6)
  echo 2 > "$G/configs/c.1/MaxPower"          # minimal; the hub has its own supply

  # Creation order fixes the hidg minor numbers: kbd=0, mouse=1, consumer=2.
  mkdir -p "$G/functions/hid.kbd"
  echo 1 > "$G/functions/hid.kbd/protocol"; echo 1 > "$G/functions/hid.kbd/subclass"
  echo 8 > "$G/functions/hid.kbd/report_length"
  hex_to_file "$KBD_DESC" "$G/functions/hid.kbd/report_desc"

  mkdir -p "$G/functions/hid.mouse"
  echo 2 > "$G/functions/hid.mouse/protocol"; echo 1 > "$G/functions/hid.mouse/subclass"
  echo 4 > "$G/functions/hid.mouse/report_length"
  hex_to_file "$MOUSE_DESC" "$G/functions/hid.mouse/report_desc"

  mkdir -p "$G/functions/hid.consumer"
  echo 0 > "$G/functions/hid.consumer/protocol"; echo 0 > "$G/functions/hid.consumer/subclass"
  echo 2 > "$G/functions/hid.consumer/report_length"
  hex_to_file "$CONSUMER_DESC" "$G/functions/hid.consumer/report_desc"
fi

# Bind the default variant (the same logic rtv-gadgetd uses at run time).
case "$VARIANT" in
  kbd+mouse+consumer) FUNCS="kbd mouse consumer" ;;
  mouse+consumer)     FUNCS="mouse consumer" ;;
  none)               FUNCS="" ;;
  *) echo "unknown RTV_HID_VARIANT $VARIANT" >&2; exit 2 ;;
esac
if [ -n "$(cat "$G/UDC" 2>/dev/null)" ]; then echo "" > "$G/UDC"; fi
find "$G/configs/c.1" -maxdepth 1 -type l -name 'hid.*' -delete
for f in $FUNCS; do ln -s "$G/functions/hid.$f" "$G/configs/c.1/hid.$f"; done
if [ -n "$FUNCS" ]; then
  UDC=$(ls /sys/class/udc | head -n1)
  [ -n "$UDC" ] || { echo "no UDC: is dtoverlay=dwc2,dr_mode=peripheral set?" >&2; exit 1; }
  echo "$UDC" > "$G/UDC"
fi
echo "rtv gadget ready: variant=$VARIANT udc=$(cat "$G/UDC")"
