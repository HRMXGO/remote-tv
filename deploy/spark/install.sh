#!/bin/bash
# Install the Remote TV AI manager on the DGX Spark (see deploy/spark/README.md).
# Inkling-2-Mini then loads when someone opens the remote and unloads after it has been idle.
#
#   sudo deploy/spark/install.sh /path/to/Inkling-2-Mini
#   sudo deploy/spark/install.sh --add-docker-group /path/to/Inkling-2-Mini   # also add you to the docker group
#   sudo deploy/spark/install.sh --mask-sleep ...      # also stop the Spark from ever suspending
#   sudo deploy/spark/install.sh --idle-min 45 ...     # unload after 45 min without use (default 30)
#   sudo deploy/spark/install.sh --uninstall
#
# Run it with sudo from your own account: the service runs as you (you must be in the docker
# group). It writes /opt/rtv-ai, /etc/default/rtv-ai (kept if it exists) and
# /etc/systemd/system/rtv-ai-manager.service, then enables and (re)starts the service.
# Safe to run again; a restart unloads the model if it was loaded.
set -euo pipefail

ADD_GROUP=0; MASK_SLEEP=0; IDLE=30; UNINSTALL=0; MODEL=""
while [ $# -gt 0 ]; do
  case "$1" in
    --add-docker-group) ADD_GROUP=1 ;;
    --mask-sleep) MASK_SLEEP=1 ;;
    --idle-min) IDLE=${2:?--idle-min needs a number}; shift ;;
    --uninstall) UNINSTALL=1 ;;
    -h|--help) sed -n '2,15p' "$0"; exit 0 ;;
    -*) echo "unknown option $1" >&2; exit 2 ;;
    *) MODEL=$1 ;;
  esac
  shift
done
[ "$(id -u)" = 0 ] || { echo "run with sudo" >&2; exit 1; }

HERE=$(cd "$(dirname "$0")" && pwd)
REPO=$(cd "$HERE/../.." && pwd)
DEST=/opt/rtv-ai
UNIT=/etc/systemd/system/rtv-ai-manager.service
DEFAULTS=/etc/default/rtv-ai
step() { echo; echo "==> $*"; }
warn() { echo "   WARNING: $*"; }
die() { echo "error: $*" >&2; exit 1; }

if [ $UNINSTALL = 1 ]; then
  step "uninstall"
  systemctl disable --now rtv-ai-manager.service 2>/dev/null || true
  rm -f "$UNIT"; rm -rf "$DEST"
  systemctl daemon-reload
  echo "   removed the service and $DEST (kept $DEFAULTS and the docker image)"
  exit 0
fi

U=${SUDO_USER:-}
[ -n "$U" ] && [ "$U" != root ] || die "run it with sudo from your own account (the service runs as that user)"
[ -n "$MODEL" ] || die "usage: sudo $0 [--add-docker-group] [--mask-sleep] [--idle-min N] /path/to/Inkling-2-Mini"
[ -d "$MODEL" ] || die "model folder not found: $MODEL"
MODEL=$(cd "$MODEL" && pwd -P)
case "$MODEL" in *[[:space:]%\$\\\"]*) die "the model path can't contain spaces or % \$ \\ \" (systemd): $MODEL" ;; esac
[[ "$IDLE" =~ ^[0-9]+([.][0-9]+)?$ ]] || die "--idle-min must be a number"

step "checks"
PY=$(command -v python3) || die "python3 not found"
"$PY" -c 'import sys; sys.exit(sys.version_info < (3, 10))' || die "python3 >= 3.10 needed ($("$PY" --version))"
[ -f "$MODEL/config.json" ] || warn "$MODEL has no config.json; is it the Inkling-2-Mini folder?"
sudo -u "$U" test -r "$MODEL/config.json" || die "$U cannot read $MODEL"
command -v docker >/dev/null || die "docker is not installed"
systemctl is-active --quiet docker || warn "docker is not running (systemctl start docker)"
docker info --format '{{json .Runtimes}}' 2>/dev/null | grep -q nvidia \
  || warn "docker has no 'nvidia' runtime: install nvidia-container-toolkit, or --gpus all will fail"
if id -nG "$U" | tr ' ' '\n' | grep -qx docker; then
  echo "   $U is in the docker group"
elif [ $ADD_GROUP = 1 ]; then
  usermod -aG docker "$U"
  echo "   added $U to the docker group (the service gets it now; your own shells after a new login)"
else
  die "$U is not in the docker group. Run again with --add-docker-group, or: sudo usermod -aG docker $U"
fi
TSIP=$(tailscale ip -4 2>/dev/null | head -1 || true)
if [ -n "$TSIP" ]; then echo "   Tailscale IP $TSIP"
else warn "no Tailscale IP yet; the service waits for one (is tailscaled up?)"; TSIP="<spark-tailscale-ip>"; fi
if command -v ufw >/dev/null && ufw status 2>/dev/null | grep -q "Status: active"; then
  warn "ufw is active; the Mac needs ports 8090 and 8000 over Tailscale:"
  echo "     sudo ufw allow in on tailscale0 to any port 8090,8000 proto tcp"
fi

step "sleep"
masked=1
for t in sleep suspend hibernate hybrid-sleep; do
  [ "$(systemctl is-enabled $t.target 2>/dev/null || true)" = masked ] || masked=0
done
if [ $masked = 1 ]; then
  echo "   sleep and suspend are masked: the Spark never suspends"
elif [ $MASK_SLEEP = 1 ]; then
  systemctl mask sleep.target suspend.target hibernate.target hybrid-sleep.target
  echo "   masked sleep.target suspend.target hibernate.target hybrid-sleep.target (undo: systemctl unmask ...)"
else
  ac=$(sudo -u "$U" -H gsettings get org.gnome.settings-daemon.plugins.power sleep-inactive-ac-type 2>/dev/null || true)
  logind=$(grep -hE '^[[:space:]]*IdleAction=' /etc/systemd/logind.conf /etc/systemd/logind.conf.d/*.conf 2>/dev/null | tail -1 || true)
  if [ "$ac" = "'nothing'" ] && { [ -z "$logind" ] || [[ "$logind" == *ignore* ]]; }; then
    echo "   OK: GNOME does not suspend on AC power (sleep-inactive-ac-type 'nothing') and logind has no IdleAction"
  else
    warn "the Spark may suspend when idle (GNOME sleep-inactive-ac-type ${ac:-unknown}${logind:+, logind $logind})."
    echo "     A suspended Spark can't load the model. Run again with --mask-sleep to stop that."
  fi
fi

step "files -> $DEST"
install -d -m 755 "$DEST"
install -m 755 "$HERE/rtv-ai-manager.py" "$DEST/rtv-ai-manager.py"
install -m 755 "$REPO/scripts/serve_inkling.sh" "$DEST/serve_inkling.sh"
install -m 644 "$HERE/README.md" "$DEST/README.md"

if [ ! -f "$DEFAULTS" ]; then
  step "settings -> $DEFAULTS"
  cat > "$DEFAULTS" <<'EOV'
# Remote TV AI manager settings, passed on to serve_inkling.sh.
# After a change: sudo systemctl restart rtv-ai-manager
#
# Share of the Spark's 128 GB unified memory vLLM may take (weights ~20 GB + KV cache).
# The rest stays free for Ollama and everything else.
RTV_GPU_UTIL=0.40
RTV_MAX_LEN=32768
RTV_IMAGE=vllm/vllm-openai:nightly
# More vllm serve flags, e.g. the recipe's DSpark speculative decoding (faster replies, more memory):
# RTV_EXTRA_ARGS='--speculative-config {"method":"dspark","num_speculative_tokens":7,"draft_sample_method":"probabilistic"}'
RTV_EXTRA_ARGS=
EOV
else
  step "settings: keeping $DEFAULTS"
fi

step "service -> $UNIT"
cat > "$UNIT" <<EOU
[Unit]
Description=Remote TV AI manager (loads Inkling-2-Mini on demand, unloads it when idle)
Wants=network-online.target
After=network-online.target tailscaled.service docker.service

[Service]
User=$U
EnvironmentFile=-$DEFAULTS
ExecStart=$PY -u $DEST/rtv-ai-manager.py --model-dir $MODEL --serve-cmd $DEST/serve_inkling.sh --idle-min $IDLE
Restart=always
RestartSec=5
# SIGTERM goes to the manager only; it unloads the model itself (up to ~2 min) before exiting.
KillMode=mixed
TimeoutStopSec=180

[Install]
WantedBy=multi-user.target
EOU
systemctl daemon-reload
systemctl enable rtv-ai-manager.service
systemctl restart rtv-ai-manager.service
sleep 2
systemctl is-active --quiet rtv-ai-manager.service && echo "   rtv-ai-manager is running" \
  || warn "rtv-ai-manager is not running: journalctl -u rtv-ai-manager -n 50"

IMAGE=$(. "$DEFAULTS"; echo "${RTV_IMAGE:-vllm/vllm-openai:nightly}")
step "done"
docker image inspect "$IMAGE" >/dev/null 2>&1 \
  || echo "The first load downloads $IMAGE (about 12 GB). To do that now: docker pull $IMAGE"
echo "Check it:"
echo "  systemctl status rtv-ai-manager"
echo "  journalctl -u rtv-ai-manager -f"
echo "  curl -s http://$TSIP:8090/status              # from the Mac too"
echo "  curl -s -X POST http://$TSIP:8090/wake        # load the model now"
