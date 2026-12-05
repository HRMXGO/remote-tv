# Remote TV

Control a smart TV from your phone by voice and keyboard instead of a D-pad remote.

- **Phone app**: a web app for iPhone Safari (`web/`), plus a native SwiftUI app (`ios/`).
- **Hub** (`hub/`): runs on a Mac or a Raspberry Pi 4. Talks to the TV over the Samsung network
  API and, on the Pi, over HDMI-CEC, USB keyboard emulation and IR.
- **AI**: free-form sentences become TV actions through a local model (Inkling-2-Mini served
  with vLLM on your own GPU machines). Simple phrases are handled instantly without a model.
- **First target**: Samsung Tizen TVs.

## Quick start

```
python3 -m venv hub/.venv && hub/.venv/bin/pip install -r hub/requirements.txt
scripts/dev_up.sh            # demo against a simulated Samsung TV
scripts/tv_up.sh <TV-IP>     # your real TV
```

Then open the printed address on your phone and enter the pairing code.
Full guide: [`docs/impl/RUNBOOK.md`](docs/impl/RUNBOOK.md).

## Tests

```
cd hub && .venv/bin/pytest -q
```

## Design

The architecture plan is `docs/plans/fable/remote_tv_20261204_203730_v4.md`; the hub API is
`docs/impl/HUB_API.md`.
