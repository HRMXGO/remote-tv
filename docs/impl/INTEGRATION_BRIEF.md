# Integration lane brief (overnight; deadline: tomorrow morning)

All six lanes finished; `cd hub && .venv/bin/pytest -q` passes 224 tests. Each lane was
tested in isolation. Your job: make the whole system work END TO END and produce the owner's
morning runbook. You own the whole repo now (other lanes are closed); keep changes minimal
and targeted, and keep all existing tests green.

Read first: `docs/impl/IMPLEMENTATION_BRIEF.md`, `docs/impl/CONTRACT_CHANGES.md` (the lanes'
notes to each other; apply the ones that matter, especially tv's pairing-vs-prewarm note and
ai's PlanningError/confirmation conventions), all `docs/impl/REPORT_*.md`, `HUB_API.md`,
`SIM.md`, `EXECUTOR.md`. Brain loads the other lanes through `hub/remotetv/core/adapters.py`.

## Must be true by the end

1. One command starts a full local demo on the Mac: simulator + mock executor + hub
   (e.g. `scripts/dev_up.sh`), printing the URL and pairing code to open on an iPhone on
   the same Wi-Fi. Confirm the adapters load the REAL tv driver, executor client and planner
   (not stubs) and log which ones loaded.
2. An automated end-to-end test (`hub/tests/test_e2e_*.py`) that starts sim + mock executor +
   hub in-process or as subprocesses, pairs a client over the real hub API, and verifies:
   power on/off, volume set/adjust, mute, input switch, list apps, launch app, D-pad keys,
   text entry, and a natural-language command through Tier 1 AND through Tier 2 using a mocked
   LLM HTTP server (OpenAI-compatible) — asserting the simulator actually received the effects.
3. The web app works against the live hub: serve it, load it with a headless browser if one is
   available (Playwright/Chrome); otherwise exercise every endpoint/message it uses with a
   scripted client. Fix any mismatch between `web/` and `HUB_API.md`/the real server.
4. Check the iOS app's API usage against the real server messages and list mismatches in your
   report (it cannot be compiled: no Xcode). Fix obvious mismatches in `ios/` if cheap.
5. `config.example.toml` covers: real TV (IP, MACs), cloud AI (`ANTHROPIC_API_KEY` from env,
   model `claude-haiku-5-5`), local AI (OpenAI-compatible base URL), executor on/off.
6. Pi 4 path: verify `deploy/pi/install.sh` is coherent with how the hub actually starts.
7. Write `docs/impl/RUNBOOK.md` for the owner (non-technical tone, numbered steps):
   A) Mac + real TV over Wi-Fi only (no Pi) — the fastest morning test, incl. TV settings to
   enable and the "Allow" prompt; B) Pi 4 setup; C) turning on cloud or local AI;
   D) troubleshooting the top 8 failures. Then `docs/impl/REPORT_integration.md`.

Do not run git commit (the coordinator commits). Python 3.11-compatible. No real calls to the
owner's TV or any cloud in tests. Reply with the report path when done, then stop.
