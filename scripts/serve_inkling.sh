#!/usr/bin/env bash
# Serve Inkling-2-Mini as an OpenAI-compatible API for the Remote TV hub.
# Run this ON the GPU machine (Linux server with an NVIDIA GPU, or the DGX Spark).
#
#   scripts/serve_inkling.sh /path/to/Inkling-2-Mini            # docker (default)
#   RTV_SERVE=venv scripts/serve_inkling.sh /path/to/Inkling-2-Mini   # vllm installed in a venv
#
# Env: RTV_HOST (default: Tailscale IP), RTV_PORT (8000), RTV_MAX_LEN, RTV_GPU_UTIL,
# RTV_IMAGE (docker image, default vllm/vllm-openai:nightly), RTV_CONTAINER (rtv-inkling),
# RTV_EXTRA_ARGS (more vllm serve flags, split on spaces, e.g. a compact --speculative-config JSON),
# RTV_CACHE_DIR (docker: kernel/compile caches kept between runs, default ~/.cache/rtv-inkling).
# On the DGX Spark, deploy/spark/rtv-ai-manager.py runs this on demand (deploy/spark/README.md).
#
# Flags follow the official vLLM recipe (recipes.vllm.ai/thinkingmachines/Inkling-2-Mini):
# vLLM nightly (>= 0.35.0), --reasoning-parser inkling, --enable-auto-tool-choice,
# --tool-call-parser inkling. Context is capped to keep memory for the KV cache; the hub's
# prompts are short. The server binds to this machine's Tailscale IP only (not the LAN).
set -euo pipefail

MODEL_DIR=${1:?usage: serve_inkling.sh /path/to/Inkling-2-Mini}
MODEL_DIR=$(cd "$MODEL_DIR" && pwd)
PORT=${RTV_PORT:-8000}
MAX_LEN=${RTV_MAX_LEN:-32768}
GPU_UTIL=${RTV_GPU_UTIL:-0.90}
HOST=${RTV_HOST:-$(tailscale ip -4 2>/dev/null | head -1 || true)}
[ -n "$HOST" ] || { echo "Tailscale IP not found; set RTV_HOST" >&2; exit 1; }

ARGS=(--served-model-name inkling-2-mini
      --tensor-parallel-size 1
      --max-model-len "$MAX_LEN"
      --gpu-memory-utilization "$GPU_UTIL"
      --reasoning-parser inkling
      --enable-auto-tool-choice
      --tool-call-parser inkling)
read -r -a EXTRA <<< "${RTV_EXTRA_ARGS:-}"
ARGS+=(${EXTRA[@]+"${EXTRA[@]}"})

echo "Serving $MODEL_DIR as 'inkling-2-mini' on http://$HOST:$PORT/v1"
if [ "${RTV_SERVE:-docker}" = venv ]; then
  exec vllm serve "$MODEL_DIR" --host "$HOST" --port "$PORT" "${ARGS[@]}"
else
  # The container is removed on exit, so keep torch.compile, FlashInfer and Triton caches on the
  # host: rebuilding them is most of a cold start (about 2.5 of 4.5 minutes on the DGX Spark).
  CACHE=${RTV_CACHE_DIR:-$HOME/.cache/rtv-inkling}
  mkdir -p "$CACHE"
  # fixed name: deploy/spark/rtv-ai-manager.py stops the model with `docker stop`
  exec docker run --rm --name "${RTV_CONTAINER:-rtv-inkling}" --gpus all --ipc=host \
    -p "$HOST:$PORT:8000" \
    -v "$MODEL_DIR:/model:ro" \
    -v "$CACHE:/root/.cache" \
    -e TRITON_CACHE_DIR=/root/.cache/triton -e TORCHINDUCTOR_CACHE_DIR=/root/.cache/torchinductor \
    "${RTV_IMAGE:-vllm/vllm-openai:nightly}" /model --port 8000 "${ARGS[@]}"
fi
