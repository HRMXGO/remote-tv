# Remote TV: morning runbook

This guide gets your iPhone controlling your Samsung TV. Start with **A** (about 15 minutes,
no Raspberry Pi needed). Do **B** only after A works. **C** turns on the AI for free-form
sentences. **D** covers the eight most likely problems.

Commands go in the Mac's **Terminal** app. Run every command from the project folder:

```
cd ~/Downloads/remote_tv
```

Want to see it work first, with no TV at all? Run `scripts/dev_up.sh`. It starts a pretend TV
and prints a link to open on your iPhone. Stop it with Ctrl-C. Its status page is
`http://127.0.0.1:18000/_sim/state`.

---

## A) Mac + real TV over Wi-Fi (no Pi): the fastest test

### Before you start: TV settings (once)

Menu names differ a little by TV year. If a setting isn't where this list says, search for its
name in the TV's settings.

1. **Turn the TV on.** Connect it to the **same Wi-Fi network as the Mac**. A cable to the same
   router also works.
2. **Find the TV's IP address.** Go to Settings > General (or Connection) > Network >
   Network Status > IP Settings. Write it down, for example `192.168.1.50`.
3. **Allow phones to control the TV.** Go to Settings > General > External Device Manager >
   Device Connection Manager, and set:
   - **Access Notification**: *First Time Only*. This stops the TV from asking again every time.
   - **Device List**: keep this screen in mind. You'll use it if you ever press Deny by mistake.
4. **Let the TV be turned on from the network.** Go to Settings > General > Network >
   Expert Settings, and turn on **Power On with Mobile** (on some models: *Remote Power On* or
   *Wake on LAN*). If the same screen has **IP Remote**, turn that on too.
5. **Recommended: keep the TV's address fixed.** In your Wi-Fi router's app, reserve the TV's IP
   address (a "DHCP reservation"). Otherwise the address can change and the hub loses the TV.

### Start the hub

6. Run this, using **your TV's IP address**:
   ```
   scripts/tv_up.sh 192.168.1.50
   ```
   The first time, this creates the settings file `hub/config.toml`. After that, plain
   `scripts/tv_up.sh` is enough.
   - The script first checks the TV and prints its model and Wi-Fi MAC address.
   - If the Mac asks whether **"python" may accept incoming network connections**, click **Allow**.
     Without it, the iPhone can't connect.
7. **Look at the TV right away.** A box asks whether to allow **"RemoteTV Hub"**. Choose
   **Allow** within 30 seconds.
   - The Terminal then shows `TV connected (token stored; no Allow prompt next time)`.
   - Missed the box, or pressed Deny? See problem 3 in section D.
8. The Terminal shows a block like this:
   ```
   PAIRING OPEN for 300 s
     code:   K7QM-3XPD
     link:   https://192.168.1.20:8443/#pair=...
   ```
   The code works for 5 minutes, one phone only. To get a new code, type `pair` in the Terminal
   and press Enter.
   Also check the `TV driver : REAL SamsungTVDriver -> <your TV IP>` line. If it says STAND-IN,
   the hub is not talking to your TV.

### Pair the iPhone

9. On the iPhone, open **Safari** and type the address from the `link:` line,
   `https://<mac-ip>:8443/`. The iPhone must be on the same Wi-Fi as the Mac.
10. Safari warns **"This Connection Is Not Private"**. This is expected: the hub made its own
    certificate. Tap **Show Details**, then **visit this website**, then **Visit Website**.
11. Type the **code** from the Terminal (for example `K7QM-3XPD`) and tap **Pair**. If you opened
    the full `link:` instead, the code is already filled in.
12. The remote screen appears. Try these:
    - Volume + and −, the slider, and Mute
    - The D-pad arrows and OK, Home, Back
    - **Apps** tab: tap Netflix or YouTube
    - **Inputs** tab
    - **Type**: open a search box on the TV first, then type on the phone
    - The text box at the bottom: try "volume 15", "open youtube", "mute", "hdmi 2"
    - **Power**: off, then on. Turning on needs the setting from step 4.
13. Optional: tap Share > **Add to Home Screen** to get an app icon.
14. **Voice (Hold to talk)** needs a secure connection. If it says voice isn't available,
    install the hub's certificate:
    1. In Safari, open `https://<mac-ip>:8443/v1/cert.pem` and allow the profile download.
    2. Go to Settings > General > VPN & Device Management and install the profile.
    3. Go to Settings > General > About > Certificate Trust Settings and turn the certificate on.
    4. You can also use the keyboard's microphone key in the text box instead.

**Status words in the app.** **Done** means the TV confirmed the action. **Sent** means it was
sent but the TV can't report back (inputs, arrows). **Failed** means it didn't reach the TV.

To stop the hub, press Ctrl-C. Your paired phone and the TV permission are kept in `hub/data/`.

---

## B) Raspberry Pi 4 setup (after A works)

You need a Pi 4 with Raspberry Pi OS **Lite 64-bit**, on the same network as the TV. You also
need the USB-C power/data splitter and HDMI cable from the plan (see `deploy/pi/README.md` for
wiring). Without that hardware, use `--software-hub` below. It works exactly like the Mac setup.

1. Copy the project to the Pi, for example `git clone <repo> remote_tv`, then `cd remote_tv`.
2. Install. This takes a few minutes and needs internet access.
   - Full hub, with CEC, USB keyboard and IR:
     ```
     sudo ./deploy/pi/install.sh
     ```
   - Network only, the same as the Mac setup:
     ```
     sudo ./deploy/pi/install.sh --software-hub
     ```
3. Set your TV: `sudo nano /data/config/config.toml`. Under `[tv]`, set `host` (the TV's IP).
   Also set `mac_wired` and `mac_wireless` if you have them. The rest is already set for the Pi.
   Save with Ctrl-O, Enter, then exit with Ctrl-X.
4. Optional, for cloud AI: `sudo nano /etc/default/rtv-secrets` and add the line
   `ANTHROPIC_API_KEY=sk-ant-...`.
5. Run `sudo reboot`.
6. Watch the hub: `journalctl -u rtv-brain -f`. Within a minute it should show:
   - the `TV driver : REAL ...` and `Executor : REAL ...` lines (the Executor line says OFF with
     `--software-hub`);
   - the `PAIRING OPEN` block with the code.

   **At the same moment, choose Allow on the TV.**
7. On the iPhone, open `https://<pi-ip>:8443/` and pair as in steps A9 to A11. A phone paired
   with the Mac must pair again with the Pi, because they are different hubs.

Useful Pi commands:

| What | Command |
|---|---|
| New pairing code for another phone | `sudo systemctl kill -s SIGUSR1 rtv-brain` |
| Ask the TV for permission again | `sudo systemctl kill -s SIGUSR2 rtv-brain` |
| Restart the hub | `sudo systemctl restart rtv-brain` |
| Is everything running? | `systemctl status rtv-brain rtv-executor` |
| USB keyboard link state (full hub only) | `cat /sys/class/udc/*/state`. It should say `configured` while the TV is on. |

---

## C) Turning on AI for free-form sentences (Inkling-2-Mini on your GPU machines)

The hub always understands simple phrases on its own: "volume 20", "mute", "open netflix",
"hdmi 2", "go home", "down 3", "turn off the tv". The AI is only for sentences like
*"put on something on Prime and make it quieter"*. It runs **Inkling-2-Mini on your own
machines over Tailscale**; no cloud and no API key. Voice is turned into text on the phone,
so the model only ever sees text.

1. **On the Linux GPU server** (and later the DGX Spark), with Docker and the NVIDIA container
   toolkit installed, copy this repo's `scripts/serve_inkling.sh` there and run:
   ```
   scripts/serve_inkling.sh ~/path/to/Inkling-2-Mini
   ```
   It serves the model as `inkling-2-mini` on port 8000 of that machine's **Tailscale address
   only**. The first start downloads the vLLM nightly image and loads the model (several minutes).
   Without Docker: install vLLM nightly in a venv and use `RTV_SERVE=venv scripts/serve_inkling.sh ...`.
2. **Check it from the Mac:** `curl http://<tailscale-address>:8000/v1/models` should list
   `inkling-2-mini`.
3. **Hub settings** (`hub/config.toml`, already filled in on your Mac): the `[ai]` block lists
   the GPU server first and the DGX Spark second, `policy = "local_only"`. If the first does not
   answer within 4 s, the hub tries the second. Thinking is off (`reasoning_effort = "none"`)
   so commands stay fast.
4. Restart the hub. The start-up lines show `AI planner: REAL LLMPlanner` with both providers.
5. Try in the app's text box or by voice: *"open YouTube and turn the volume down a bit"*.

If neither machine answers, free-form sentences show "AI unavailable"; simple phrases keep working.
Optional fallback on this Mac: `ollama serve`, `ollama pull inkling-2-mini`, then uncomment the
`mac-ollama` block in `hub/config.toml`.

### AI on demand (the DGX Spark loads the model only while the remote is in use)

The Spark stays on, but the model runs only while someone uses the remote. A small "AI manager"
service on the Spark starts the model when asked and unloads it after its own idle time. Point
the hub at it in `hub/config.toml` (under the `[ai]` block and its providers):

```
[ai.wake]
url = "http://100.x.y.z:8090"   # the Spark's Tailscale address, AI manager port
keepalive_s = 300               # while the remote is in use, say "still here" this often
timeout_s = 3                   # give up on the manager after this long
active_window_s = 1800          # "in use" = a command (button, sentence, app...) in the last 30 min
```

Restart the hub; the start-up lines show `AI wake   : ON  manager http://…`. Without `[ai.wake]`
the hub never contacts the manager and assumes the model is always on.

What the family sees:
- Opening the remote wakes the AI in the background. Buttons and simple phrases ("open netflix",
  "volume 20") work immediately, whatever the AI is doing.
- A free-form sentence in the first couple of minutes, while the model loads: *"The AI is waking
  up (a couple of minutes). Simple commands like "open netflix" work now."* Then ask again.
- If it became ready meanwhile: *"The AI just became ready. Please try again."*
- If the model failed to start: *"The AI couldn't start. …"* (check the manager's log on the Spark).
- If the Spark is off or off the tailnet: *"The AI computer is off or offline. …"*
- The hub sends keepalives only while someone uses the remote: a button, a sentence, an app
  launch and so on in the last `active_window_s` (30 min). A remote left open on a phone or a
  browser tab with nobody touching it doesn't count. So 30 min after the last command the
  keepalives stop, and the Spark unloads the model after its own idle time (30 more min).
  Using the remote again (or the next sentence) wakes it.
- Once everyone closes the remote, the hub stops sending anything at all.

## D) Troubleshooting: the 9 most likely problems

1. **The iPhone can't open the page.**
   - The phone must be on the same Wi-Fi as the Mac or Pi. Use the exact address from the
     `link:` line, including `https://` and `:8443`.
   - On the Mac, allow "python" in System Settings > Network > Firewall (or click Allow when
     asked).
   - Guest Wi-Fi networks often block devices from reaching each other. Use your main network.
2. **"This Connection Is Not Private" or the page won't load the remote.** This is expected the
   first time; see step A10. If it worked before and stopped:
   - the Mac's IP may have changed, so the certificate no longer matches;
   - delete the `hub/data/tls` folder, restart the hub, and repeat A10 (and A14 if you installed
     the certificate).
3. **The TV never asked to Allow, or you pressed Deny or missed it.**
   - The TV must be on and reachable when the hub starts. If it was off, the hub keeps trying
     every 10 seconds and the box appears when you turn the TV on.
   - Missed it: type `tv` and press Enter in the hub's Terminal (Pi: `SIGUSR2`, see B), then
     choose Allow.
   - Pressed Deny: on the TV, go to Device Connection Manager > Device List, set
     "RemoteTV Hub" to Allow (or delete it), then type `tv` again.
4. **Buttons say "Failed" or nothing happens on the TV.**
   - Check the Terminal shows `TV connected` and `TV driver : REAL SamsungTVDriver -> <TV IP>`
     with the right IP.
   - If the TV's IP changed, run `scripts/tv_up.sh <new IP>`. Reserve the address in your router
     (A5).
5. **"Turn on" doesn't work** (off works, on doesn't).
   - How the hub turns it on: for a minute or two after it's turned off, the TV is in network
     standby (it still answers "standby"), and the hub sends it the power key over the remote
     connection. After that it's in deep standby, where only Wake-on-LAN works, and only with
     *Power On with Mobile* on. The hub sends the magic packet to 255.255.255.255, to the
     network's x.x.x.255 and to the TV's address, on ports 9 and 7.
   - So turn on *Power On with Mobile* (A4): Settings > General > Network > Expert Settings.
   - The hub learns the TV's MAC by itself: from the TV's device info (on the 2020 TU7000 that's
     the port in use, wired or Wi-Fi), and as a fallback from this computer's ARP table while the
     TV is on. Setting `mac_wired` / `mac_wireless` in `[tv]` still works; the TV's About screen
     shows both.
   - A TV on Wi-Fi often won't wake from deep standby. A network cable is the reliable fix.
   - If your network isn't a /24 like `192.168.1.x`, set `wol_host` to your network's broadcast
     address (for example `192.168.0.255`).
6. **Volume says "Not supported" or the number looks wrong.**
   - With a soundbar or receiver, the TV's volume number isn't the real loudness. Set
     `audio_output = "audio_system"` under `[tv]` and `audio_output = "other"` under `[profile]`.
     The app then shows − / + only.
7. **An HDMI input doesn't switch.** Some Samsung models ignore the direct HDMI command. In
   `hub/config.toml`, set that input's `mechanism = "source_list"`. The hub then opens the TV's
   source list for you to pick from.
8. **Typed or voice sentences fail but buttons work.**
   - "I couldn't turn that into a safe action" means the AI isn't set up or reachable (see C).
     Simple phrases work without it.
   - Voice not available: install the certificate (A14), or use the keyboard's microphone key.

9. **The Apps tab is empty or short for the first ~30 seconds.** Newer Samsung sets (2020 on)
   don't hand out their app list, so the hub asks about each known app one at a time. A 2020
   TU7000 answers each question in about 1.5 s, so the list takes about 25 s after the hub
   starts. The Terminal then shows `app list: N apps in T s: ...`. If it shows
   `list_apps failed`, the TV stopped answering: check it is on, then type `tv` and press Enter.

Still stuck? The hub's messages are in the Terminal (Pi: `journalctl -u rtv-brain -n 200`).
Problems with the demo (`dev_up.sh`) are logged in `.dev/logs/`.
