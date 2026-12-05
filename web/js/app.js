// Remote TV phone web app: DOM wiring. Protocol logic lives in proto.js and hub.js.
import {
  ulid, normalizeState, volumeIsAbsolute, outcomeLabel, errorText, isSilentError,
  parsePairInput, pairFromLocation, extractApps, DEFAULT_APPS, DEFAULT_INPUTS,
  REPEATABLE_KEYS, classifyGesture, prettyKey, describeTool, appName, inputsFromCaps,
  sendsLiveText, textFailureText,
} from "./proto.js";
import { HubClient } from "./hub.js";
import { HoldToTalk, speechSupported } from "./voice.js";

const $ = (s, el = document) => el.querySelector(s);
const $$ = (s, el = document) => [...el.querySelectorAll(s)];

const SETTINGS_KEY = "rtv.settings.v1";
const settings = loadSettings();
function loadSettings() {
  const d = { autoKbd: false, locale: navigator.language || "en-US", tab: "dpad", padMode: "swipe" };
  try { return { ...d, ...JSON.parse(localStorage.getItem(SETTINGS_KEY) || "{}") }; } catch { return d; }
}
function saveSettings() { try { localStorage.setItem(SETTINGS_KEY, JSON.stringify(settings)); } catch { /* private */ } }

let storage;
try { localStorage.setItem("rtv.probe", "1"); localStorage.removeItem("rtv.probe"); storage = localStorage; }
catch { storage = undefined; } // falls back to memory storage inside HubClient

const client = new HubClient({
  baseUrl: location.origin,
  storage,
  deviceName: defaultDeviceName(),
  locale: settings.locale,
});
window.rtv = { client }; // handy for debugging from Web Inspector

let tv = normalizeState({});
let apps = null;

function defaultDeviceName() {
  const ua = navigator.userAgent;
  if (/iPhone/.test(ua)) return "iPhone (web)";
  if (/iPad/.test(ua)) return "iPad (web)";
  if (/Android/.test(ua)) return "Android (web)";
  return "Browser";
}

// ====================================================================== screens
function showScreen(name) {
  $("#pair-screen").hidden = name !== "pair";
  $("#remote-screen").hidden = name !== "remote";
}

// ====================================================================== toast
let toastTimer;
function toast(msg, tone = "") {
  const t = $("#toast");
  t.textContent = msg;
  t.className = `toast ${tone}`;
  t.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { t.hidden = true; }, 3200);
}

// ====================================================================== pairing
function initPairing(fromUrl) {
  $("#pair-host").textContent = location.host;
  if (fromUrl) {
    $("#pair-code").value = fromUrl.secret || fromUrl.code;
    history.replaceState(null, "", location.pathname); // keep the secret out of history
  }
  $("#pair-name").placeholder = defaultDeviceName();
  $("#pair-form").addEventListener("submit", async (e) => {
    e.preventDefault();
    const parsed = parsePairInput($("#pair-code").value);
    const err = $("#pair-error");
    err.hidden = true;
    if (!parsed) { err.textContent = "Enter the pairing code."; err.hidden = false; return; }
    const btn = $("#pair-submit");
    btn.disabled = true;
    btn.textContent = "Pairing…";
    try {
      await client.pair(parsed, $("#pair-name").value.trim() || defaultDeviceName());
      client.deviceName = client.pairing.device_name;
      $("#pair-code").value = "";
      enterRemote();
    } catch (ex) {
      err.textContent = ex.message || "Pairing failed.";
      err.hidden = false;
    } finally {
      btn.disabled = false;
      btn.textContent = "Pair";
    }
  });
}

function enterRemote() {
  showScreen("remote");
  if (client.pairing && client.pairing.device_name) client.deviceName = client.pairing.device_name;
  client.connect();
}

// ====================================================================== connection + state
client.on("status", (s, detail) => {
  const dot = $("#conn-dot");
  dot.className = `dot ${s}`;
  dot.title = s;
  if (s === "unpaired") { showScreen("pair"); return; }
  if (s === "open") { hideBanner("conn"); return; }
  if (s === "connecting" && !everOpened) return;
  if (s === "closed" || s === "connecting") {
    showBanner("conn", "Can't reach the hub. Reconnecting… The Samsung remote still works.", "Check", runDoctor, "bad");
  }
});
let everOpened = false;
client.on("welcome", (w) => {
  everOpened = true;
  renderHubInfo();
  drawInputs();
  const caps = (w && w.caps) || {};
  $("#pad-hint").dataset.nopointer = caps.pointer === false ? "1" : "";
  client.send("tv.prewarm", {});
  if (!apps) loadApps();
});
client.on("auth_failed", () => { toast("This phone is no longer paired. Pair again.", "bad"); });
client.on("proto_mismatch", () => showBanner("proto", "The hub and this app speak different versions. Update the hub.", null, null, "bad"));

client.on("state", (body) => {
  tv = normalizeState(body);
  renderState();
});

function renderState() {
  const p = tv.power;
  $("#st-power").textContent = p ? `TV ${p}` : "TV: ?";
  $("#st-app").textContent = appName(tv.app, apps || DEFAULT_APPS) || tv.input || "—";
  const muted = tv.mute === true;
  $("#st-vol").textContent = typeof tv.volume === "number" ? `vol ${tv.volume}${muted ? " (muted)" : ""}` : muted ? "muted" : "vol ?";
  $("#btn-mute").classList.toggle("on", muted);
  const abs = volumeIsAbsolute(tv);
  const slider = $("#vol-slider");
  slider.hidden = !abs;
  if (abs && !sliderDragging) slider.value = tv.volume;
  $("#vol-num").textContent = sliderDragging ? slider.value : typeof tv.volume === "number" ? tv.volume : muted ? "muted" : "±";
  if (tv.running && tv.running.request_id) {
    const who = tv.running.device_name ? ` (from ${tv.running.device_name})` : "";
    const step = typeof tv.running.step === "number" ? `step ${tv.running.step}` : tv.running.step || "sequence";
    showBanner("run", `Running: ${step}${who}`, "Stop", () => {
      client.send("nl.cancel", { utt: tv.running.request_id });
    });
  } else hideBanner("run");
}

// ====================================================================== banner (one at a time, by priority)
const banners = new Map();
function showBanner(key, text, actionLabel, action, tone = "") {
  banners.set(key, { text, actionLabel, action, tone });
  drawBanner();
}
function hideBanner(key) { banners.delete(key); drawBanner(); }
function drawBanner() {
  const order = ["conn", "proto", "run"];
  const key = order.find((k) => banners.has(k));
  const el = $("#banner");
  if (!key) { el.hidden = true; return; }
  const b = banners.get(key);
  el.hidden = false;
  el.className = `banner ${b.tone}`;
  $("#banner-text").textContent = b.text;
  const btn = $("#banner-action");
  btn.hidden = !b.actionLabel;
  btn.textContent = b.actionLabel || "";
  btn.onclick = b.action || null;
}

// ====================================================================== outcome line + feed
// The outcome line shows the most recent request; the feed keeps the last 30.
let current = null; // {id, text, kind, status, undo, steps, retry}
const feedItems = [];

function setOutcome(entry) {
  current = entry;
  drawOutcome();
}
function drawOutcome() {
  const e = current;
  const textEl = $("#outcome-text");
  const badge = $("#outcome-status");
  const line = $("#outcome-line");
  if (!e) return;
  textEl.className = `outcome-text ${e.live ? "live" : ""}`;
  textEl.textContent = e.understood ? `${e.text} → ${e.understood}` : e.text;
  line.disabled = !e.text || e.kind === "key";
  if (e.status) {
    const lab = e.status === "busy" ? { text: e.busyText || "Working…", tone: "busy" } : outcomeLabel(e.status, { toggle: e.toggle, reason: e.reason });
    badge.hidden = false;
    badge.textContent = e.errorText || lab.text;
    badge.className = `badge ${e.errorText ? "bad" : lab.tone}`;
    $("#outcome-retry").hidden = !(lab.retry && !e.errorText && e.status !== "busy");
  } else {
    badge.hidden = true;
    $("#outcome-retry").hidden = true;
  }
  $("#outcome-undo").hidden = !e.undo;
  $("#outcome-cancel").hidden = !(e.kind === "nl" && e.status === "busy");
  const steps = $("#outcome-steps");
  if (e.steps && e.steps.length > 1) {
    steps.hidden = false;
    steps.innerHTML = "";
    for (const s of e.steps) {
      const li = document.createElement("li");
      li.textContent = `${s.summary || s.tool || `Step ${s.n}`}${s.status ? ` — ${outcomeLabel(s.status).text}` : ""}`;
      li.className = s.status === "verified" || s.status === "sent_unverified" ? "ok" : s.status === "failed" || s.status === "unsupported" ? "bad" : s.status ? "" : "run";
      steps.appendChild(li);
    }
  } else steps.hidden = true;
}

function addFeed(entry) {
  feedItems.unshift(entry);
  if (feedItems.length > 30) feedItems.pop();
  drawFeed();
}
function drawFeed() {
  const ol = $("#feed");
  ol.innerHTML = "";
  if (!feedItems.length) {
    const li = document.createElement("li");
    li.className = "empty";
    li.textContent = "Nothing yet.";
    ol.appendChild(li);
    return;
  }
  for (const e of feedItems) {
    const li = document.createElement("li");
    const what = document.createElement("span");
    what.className = "what";
    what.textContent = e.understood ? `${e.text} → ${e.understood}` : e.text;
    const right = document.createElement("span");
    const lab = e.status === "busy" ? { text: "…", tone: "busy" } : e.errorText ? { text: e.errorText.split(".")[0], tone: "bad" } : outcomeLabel(e.status, { toggle: e.toggle, reason: e.reason });
    const b = document.createElement("span");
    b.className = `badge ${lab.tone}`;
    b.textContent = lab.text;
    const when = document.createElement("span");
    when.className = "when";
    when.textContent = new Date(e.at).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
    right.append(b, when);
    li.append(what, right);
    if (e.text && e.kind === "nl") li.addEventListener("click", () => editAgain(e));
    ol.appendChild(li);
  }
}
function updateEntry(e) {
  if (current === e) drawOutcome();
  drawFeed();
}

function editAgain(e) {
  $("#nl-input").value = e.text;
  $("#nl-input").focus();
}

$("#outcome-line").addEventListener("click", () => {
  if (!current || !current.text) return;
  editAgain(current);
  if (current.undo) toast("Tip: tap Undo first to reverse what already ran.");
});
$("#outcome-retry").addEventListener("click", () => {
  if (!current) return;
  if (current.kind === "nl") editAgain(current);
  else if (current.retryFn) current.retryFn();
});
$("#outcome-undo").addEventListener("click", () => {
  const u = current && current.undo;
  if (!u) return;
  current.undo = null;
  drawOutcome();
  // HUB_API.md: undo is {"text":"undo","understood":"…"}: send the text as a new request.
  if (typeof u === "object" && (u.tool || u.name)) runTool(u.tool || u.name, u.args || {}, u.understood || "Undo");
  else submitNl((u && u.text) || "undo", "typed");
});
$("#outcome-cancel").addEventListener("click", () => {
  if (current && current.kind === "nl") client.send("nl.cancel", { utt: current.id });
});

// ====================================================================== keys (Tier 0)
function sendKey(key, action = "tap", holdId) {
  const body = { key, action };
  if (holdId) body.hold_id = holdId;
  if (action === "hold") { client.send("cmd.key", body); return; }
  if (!client.connected) { notConnected(); return; }
  const r = client.request("cmd.key", body);
  r.done.then((m) => {
    const st = m.body.status;
    if (st === "failed" || st === "unsupported") {
      const e = { id: r.id, kind: "key", text: prettyKey(key), status: st, at: Date.now(), retryFn: () => sendKey(key) };
      addFeed(e);
      setOutcome(e);
    }
  }).catch((err) => {
    if (isSilentError("cmd.key", { code: err.code })) return;
    if (err.code === "E_DISCONNECTED") return;
    toast(`${prettyKey(key)}: ${errorText({ code: err.code })}`, "bad");
  });
}

function notConnected() {
  toast("Not connected to the hub yet.", "bad");
}

// Tap fires at once; holding a repeatable key past 400 ms starts a hub-side hold (down/hold/up).
const activeHolds = new Set();
function bindKey(el, key) {
  let holdTimer = null, refresh = null, holdId = null, pointerId = null;
  const release = () => {
    clearTimeout(holdTimer); holdTimer = null;
    clearInterval(refresh); refresh = null;
    el.classList.remove("pressed");
    if (holdId) { sendKey(key, "up", holdId); holdId = null; }
    pointerId = null;
    activeHolds.delete(release);
  };
  el.addEventListener("pointerdown", (ev) => {
    ev.preventDefault();
    if (pointerId !== null) return;
    pointerId = ev.pointerId;
    try { el.setPointerCapture(ev.pointerId); } catch { /* ignore */ }
    el.classList.add("pressed");
    sendKey(key, "tap");
    activeHolds.add(release);
    if (REPEATABLE_KEYS.has(key)) {
      holdTimer = setTimeout(() => {
        holdId = ulid();
        sendKey(key, "down", holdId);
        refresh = setInterval(() => sendKey(key, "hold", holdId), 100);
      }, 400);
    }
  });
  el.addEventListener("pointerup", release);
  el.addEventListener("pointercancel", release);
  el.addEventListener("lostpointercapture", () => { if (pointerId !== null) release(); });
  el.addEventListener("contextmenu", (e) => e.preventDefault());
}
function releaseAllHolds() { for (const r of [...activeHolds]) r(); }
document.addEventListener("visibilitychange", () => { if (document.hidden) releaseAllHolds(); });
window.addEventListener("pagehide", releaseAllHolds);
window.addEventListener("blur", releaseAllHolds);

// ====================================================================== tools (cmd.tool)
function runTool(tool, args, label) {
  const text = label || describeTool(tool, args);
  if (!client.connected) { notConnected(); return null; }
  const r = client.request("cmd.tool", { tool, args });
  const e = { id: r.id, kind: "tool", text, status: "busy", at: Date.now(), toggle: tool === "mute" && args.on === "toggle", retryFn: () => runTool(tool, args, label) };
  addFeed(e);
  setOutcome(e);
  r.done.then((m) => {
    e.status = m.body.status;
    e.reason = m.body.reason;
    if (m.body.detail && (e.status === "failed" || e.status === "unsupported")) e.understood = m.body.detail;
    updateEntry(e);
  }).catch((err) => {
    e.status = "failed";
    e.errorText = errorText({ code: err.code, ...(err.body || {}) });
    updateEntry(e);
  });
  return r;
}

// ====================================================================== quick controls
function initControls() {
  $$("[data-key]").forEach((el) => bindKey(el, el.dataset.key));

  $("#btn-power").addEventListener("click", () => {
    if (tv.power === "on") runTool("power", { state: "off" }, "Turn TV off");
    else if (tv.power === "off" || tv.power === "standby") runTool("power", { state: "on" }, "Turn TV on");
    else openSheet("#power-sheet");
  });
  $$("#power-sheet [data-power]").forEach((b) => b.addEventListener("click", () => {
    closeSheets();
    const v = b.dataset.power;
    if (v === "on") runTool("power", { state: "on" }, "Turn TV on");
    if (v === "off") runTool("power", { state: "off" }, "Turn TV off");
  }));

  $("#btn-mute").addEventListener("click", () => {
    if (tv.mute === true) runTool("mute", { on: false });
    else if (tv.mute === false) runTool("mute", { on: true });
    else runTool("mute", { on: "toggle" });
  });

  const slider = $("#vol-slider");
  slider.addEventListener("input", () => { sliderDragging = true; $("#vol-num").textContent = slider.value; });
  slider.addEventListener("change", () => {
    sliderDragging = false;
    runTool("set_volume", { level: Number(slider.value) });
  });

  $("#btn-kbd").addEventListener("click", () => openKeyboard("user"));
  $("#kbd-pill").addEventListener("click", () => openKeyboard("tv"));

  // tabs
  $$(".tabs [data-tab]").forEach((b) => b.addEventListener("click", () => selectTab(b.dataset.tab)));
  selectTab(settings.tab);
}
let sliderDragging = false;

function selectTab(name) {
  if (!$(`.tabpanel[data-panel="${name}"]`)) name = "dpad";
  settings.tab = name; saveSettings();
  $$(".tabs [data-tab]").forEach((b) => b.setAttribute("aria-selected", String(b.dataset.tab === name)));
  $$(".tabpanel").forEach((p) => { p.hidden = p.dataset.panel !== name; });
}

// ====================================================================== apps + inputs
const APP_COLORS = ["#e50914", "#ff0033", "#00a8e1", "#113ccf", "#5b2ee5", "#555", "#1db954", "#e5a00d", "#2f6fe8"];
function drawApps() {
  const grid = $("#app-grid");
  grid.innerHTML = "";
  const list = apps && apps.length ? apps : DEFAULT_APPS;
  list.forEach((a, i) => {
    const b = document.createElement("button");
    b.className = "app-tile";
    const mono = document.createElement("span");
    mono.className = "mono";
    mono.style.background = APP_COLORS[i % APP_COLORS.length];
    mono.textContent = (a.name || "?").trim().charAt(0).toUpperCase();
    const name = document.createElement("span");
    name.textContent = a.name;
    b.append(mono, name);
    b.addEventListener("click", () => runTool("launch_app", { app: a.app_id, content: null }, `Open ${a.name}`));
    grid.appendChild(b);
  });
}
function loadApps() {
  if (!client.connected) { drawApps(); return; }
  const r = client.request("cmd.tool", { tool: "list_apps", args: {} });
  r.done.then((m) => {
    const got = extractApps(m.body);
    if (got && got.length) apps = got;
    drawApps();
  }).catch(() => drawApps());
}
function drawInputs() {
  const grid = $("#input-grid");
  grid.innerHTML = "";
  for (const inp of inputsFromCaps(client.welcome && client.welcome.caps)) {
    const b = document.createElement("button");
    b.textContent = inp.label;
    if (inp.label !== inp.port) {
      const sub = document.createElement("span");
      sub.textContent = inp.port;
      b.appendChild(sub);
    }
    b.addEventListener("click", () => runTool("switch_input", { source: inp.port }, `Switch to ${inp.label}`));
    grid.appendChild(b);
  }
}

// ====================================================================== swipe / pointer pad
function initPad() {
  const pad = $("#pad");
  const flash = $("#pad-flash");
  let start = null, maxFingers = 0, lastPt = null, pending = { dx: 0, dy: 0 }, raf = 0, moved = 0;
  const setMode = (mode) => {
    settings.padMode = mode; saveSettings();
    $$("[data-padmode]").forEach((b) => b.setAttribute("aria-checked", String(b.dataset.padmode === mode)));
    pad.classList.toggle("pointer", mode === "pointer");
    $("#pad-hint").textContent = mode === "pointer"
      ? ($("#pad-hint").dataset.nopointer ? "This hub has no pointer channel yet: taps send OK, moves are ignored"
        : "Drag to move the TV cursor · tap to click (browser and pointer apps only)")
      : "Swipe to move · tap for OK · two-finger tap for Back";
  };
  $$("[data-padmode]").forEach((b) => b.addEventListener("click", () => setMode(b.dataset.padmode)));
  setMode(settings.padMode);

  const show = (label) => {
    flash.textContent = label;
    flash.classList.add("show");
    requestAnimationFrame(() => requestAnimationFrame(() => flash.classList.remove("show")));
    if (navigator.vibrate) navigator.vibrate(8);
  };
  const flushPointer = () => {
    raf = 0;
    const { dx, dy } = pending;
    pending = { dx: 0, dy: 0 };
    if (dx || dy) client.send("cmd.pointer", { dx: Math.round(dx * 1.6), dy: Math.round(dy * 1.6) });
  };

  pad.addEventListener("touchstart", (ev) => {
    ev.preventDefault();
    const t = ev.touches[0];
    if (!start) { start = { x: t.clientX, y: t.clientY, at: performance.now() }; maxFingers = 0; moved = 0; }
    maxFingers = Math.max(maxFingers, ev.touches.length);
    lastPt = { x: t.clientX, y: t.clientY };
  }, { passive: false });
  pad.addEventListener("touchmove", (ev) => {
    ev.preventDefault();
    const t = ev.touches[0];
    if (!lastPt || !t) return;
    const dx = t.clientX - lastPt.x, dy = t.clientY - lastPt.y;
    lastPt = { x: t.clientX, y: t.clientY };
    moved += Math.abs(dx) + Math.abs(dy);
    if (settings.padMode === "pointer" && ev.touches.length === 1) {
      pending.dx += dx; pending.dy += dy;
      if (!raf) raf = requestAnimationFrame(flushPointer);
    }
  }, { passive: false });
  const end = (ev) => {
    ev.preventDefault();
    if (!start || ev.touches.length > 0) return;
    const t = ev.changedTouches[0];
    const dx = t.clientX - start.x, dy = t.clientY - start.y, dtMs = performance.now() - start.at;
    const fingers = maxFingers;
    start = null; lastPt = null;
    if (settings.padMode === "pointer") {
      if (fingers >= 2) { sendKey("back"); show("Back"); return; }
      if (moved < 10 && dtMs < 350) {
        if (!client.connected) { notConnected(); return; }
        client.request("cmd.pointer", { click: true }).done.catch(() => {});
        show("Click");
      }
      return;
    }
    const g = classifyGesture({ dx, dy, dtMs, fingers });
    if (!g) return;
    sendKey(g);
    show({ up: "▲", down: "▼", left: "◀", right: "▶", ok: "OK", back: "Back" }[g]);
  };
  pad.addEventListener("touchend", end, { passive: false });
  pad.addEventListener("touchcancel", () => { start = null; lastPt = null; });

  // Desktop testing: mouse drag = swipe, click = OK.
  let mstart = null;
  pad.addEventListener("mousedown", (e) => { mstart = { x: e.clientX, y: e.clientY, at: performance.now() }; });
  pad.addEventListener("mouseup", (e) => {
    if (!mstart) return;
    const g = classifyGesture({ dx: e.clientX - mstart.x, dy: e.clientY - mstart.y, dtMs: performance.now() - mstart.at });
    mstart = null;
    if (g && settings.padMode === "swipe") { sendKey(g); show({ up: "▲", down: "▼", left: "◀", right: "▶", ok: "OK" }[g]); }
  });
}

// ====================================================================== natural language
const nlEntries = new Map(); // utt -> entry

function submitNl(text, source, utt = ulid()) {
  text = String(text || "").trim();
  if (!text) return;
  if (!client.connected) { notConnected(); return; }
  const e = { id: utt, kind: "nl", text, status: "busy", busyText: "Thinking…", at: Date.now(), steps: [] };
  nlEntries.set(utt, e);
  addFeed(e);
  setOutcome(e);
  // partial:false means "act now"; no nl.final follows (that is only for partial streams).
  const r = client.request("nl.request", { utt, text, source, locale: settings.locale, partial: false }, { id: utt });
  r.done.then((m) => applyNlResult(e, m.body)).catch((err) => {
    if (e.status !== "busy") return; // already finished via nl.result routing
    e.status = "failed";
    e.errorText = errorText({ code: err.code, ...(err.body || {}) });
    if (err.code === "E_PROVIDER") { $("#nl-input").value = text; }
    updateEntry(e);
  });
}

function applyNlResult(e, b) {
  e.status = b.status || "failed";
  e.reason = b.reason;
  e.undo = b.undo || null;
  if (Array.isArray(b.steps)) {
    b.steps.forEach((s) => {
      const ex = e.steps.find((x) => x.n === s.n);
      if (ex) Object.assign(ex, s); else e.steps.push({ ...s });
    });
  }
  if (b.text) e.understood = b.text; // one-line human summary from the hub
  if (b.detail && !e.understood) e.understood = b.detail;
  if (b.msg && !e.understood) e.understood = b.msg;
  closePromptFor(e.id);
  updateEntry(e);
}

client.on("nl", (m) => {
  const b = m.body;
  const utt = b.utt || m.re;
  const e = nlEntries.get(utt) || findCmdEntry(m.re);
  switch (m.t) {
    case "nl.route":
      if (!e) return;
      e.understood = b.understood || e.understood;
      e.tier = b.tier;
      e.busyText = "Running…";
      updateEntry(e);
      break;
    case "nl.early":
      if (e) { e.understood = `${b.action} (early)`; updateEntry(e); }
      break;
    case "nl.plan":
      if (!e) return;
      e.steps = (b.steps || []).map((s) => ({ n: s.n, summary: s.summary }));
      updateEntry(e);
      break;
    case "nl.progress":
      if (!e) return;
      { const s = e.steps.find((x) => x.n === b.n); if (s) s.status = b.status; else e.steps.push({ n: b.n, status: b.status }); }
      updateEntry(e);
      break;
    case "nl.confirm": case "nl.ask": case "nl.gate":
      showPrompt(m.t, b, e);
      break;
    case "nl.result":
      if (e) applyNlResult(e, b);
      break;
    default: break;
  }
});
function findCmdEntry(id) { return id ? feedItems.find((x) => x.id === id) : null; }

// ---- prompts (nl.confirm / nl.ask / nl.gate) ----
let promptState = null;
function showPrompt(t, b, entry) {
  closePrompt();
  const utt = b.utt || (entry && entry.id) || b.re;
  promptState = { t, b, utt, expiresAt: Date.now() + (b.expires_ms || (t === "nl.gate" ? 120000 : 30000)) };
  $("#prompt-text").textContent = b.text || (t === "nl.confirm" ? "Go ahead?" : "Continue?");
  const box = $("#prompt-options");
  box.innerHTML = "";
  let options = Array.isArray(b.options) && b.options.length ? b.options : t === "nl.confirm" ? ["Yes", "No"] : t === "nl.gate" ? ["Continue"] : ["OK"];
  options.forEach((o, i) => {
    const label = typeof o === "string" ? o : o.label || o.text || o.value || String(o.id);
    const value = typeof o === "string" ? o : o.value ?? o.id ?? label;
    const btn = document.createElement("button");
    btn.textContent = label;
    if (i === 0) btn.className = "primary";
    btn.addEventListener("click", () => {
      closePrompt();
      if (t === "nl.ask") {
        // HUB_API.md: the chosen ask_user option goes back as a new request.
        submitNl(String(value), "typed");
        return;
      }
      client.send("nl.answer", { utt: b.utt, prompt_id: b.prompt_id, choice: value });
      if (entry) { entry.busyText = "Running…"; updateEntry(entry); }
    });
    box.appendChild(btn);
  });
  $("#prompt-cancel").onclick = () => {
    if (utt) client.send("nl.cancel", { utt });
    closePrompt();
  };
  openSheet("#prompt-sheet", { modal: true });
  tickPrompt();
}
function tickPrompt() {
  if (!promptState) return;
  const left = Math.max(0, Math.round((promptState.expiresAt - Date.now()) / 1000));
  $("#prompt-timer").textContent = `Expires in ${left}s`;
  if (left <= 0) { closePrompt(); toast("No answer in time: request cancelled."); return; }
  promptState.timer = setTimeout(tickPrompt, 500);
}
function closePrompt() {
  if (promptState) clearTimeout(promptState.timer);
  promptState = null;
  if (!$("#prompt-sheet").hidden) closeSheets();
}
function closePromptFor(utt) { if (promptState && promptState.utt === utt) closePrompt(); }

function initNl() {
  $("#nl-form").addEventListener("submit", (e) => {
    e.preventDefault();
    const inp = $("#nl-input");
    const text = inp.value.trim();
    if (!text) return;
    inp.value = "";
    inp.blur();
    submitNl(text, "typed");
  });
}

// ====================================================================== voice (hold to talk)
function initVoice() {
  const btn = $("#talk");
  const label = $("#talk-label");
  if (!speechSupported()) {
    label.textContent = "Voice not available: use the keyboard mic";
    btn.addEventListener("click", () => $("#nl-input").focus());
    return;
  }
  let utt = null;
  let pressed = false;
  const live = (text) => {
    const e = { id: utt, kind: "voice", text: text || "Listening…", at: Date.now(), live: true };
    setOutcome(e);
  };
  const talk = new HoldToTalk({
    locale: settings.locale,
    onPartial: (text) => live(text),
    onFinal: (text) => {
      const u = utt;
      utt = null;
      btn.classList.remove("listening");
      label.textContent = "Hold to talk";
      if (u) client.send("listen.stop", { utt: u });
      if (!text) { setOutcome({ id: u, kind: "voice", text: "Didn't catch that. Try again, or type it.", at: Date.now() }); return; }
      submitNl(text, "speech", u);
    },
    onError: (code) => {
      btn.classList.remove("listening");
      label.textContent = "Hold to talk";
      const msg = code === "not-allowed" || code === "service-not-allowed"
        ? "Microphone or speech recognition is blocked. Allow it in Settings › Safari, then reload."
        : code === "network" ? "Speech recognition needs a connection (Safari may use Apple's servers)." : `Voice error: ${code}`;
      toast(msg, "bad");
      utt = null;
    },
  });
  btn.addEventListener("pointerdown", (ev) => {
    ev.preventDefault();
    if (pressed) return;
    pressed = true;
    try { btn.setPointerCapture(ev.pointerId); } catch { /* ignore */ }
    talk.locale = settings.locale;
    utt = ulid();
    if (!talk.start()) { pressed = false; utt = null; return; }
    client.send("listen.start", { utt });
    btn.classList.add("listening");
    label.textContent = "Listening… release to send";
    live("");
  });
  const up = () => {
    if (!pressed) return;
    pressed = false;
    label.textContent = "…";
    talk.stop();
  };
  btn.addEventListener("pointerup", up);
  btn.addEventListener("pointercancel", up);
  btn.addEventListener("contextmenu", (e) => e.preventDefault());
}

// ====================================================================== keyboard to TV (6.9)
const kbd = { open: false, session: null, rev: 0, method: null, constraints: null, clearFirst: false, debounce: null, lastSent: "", finishing: false };

function openKeyboard(trigger) {
  $("#kbd-pill").hidden = true;
  if (!client.connected) { notConnected(); return; }
  kbd.open = true; kbd.rev = 0; kbd.lastSent = ""; kbd.clearFirst = false; kbd.finishing = false;
  $("#kbd-submit").disabled = false;
  $("#kbd-input").value = "";
  $("#kbd-status").textContent = "";
  $("#kbd-method").textContent = "Asking the hub which method to use…";
  if (trigger === "user" || (!kbd.session && trigger !== "flow")) client.send("kbd.open", {});
  openSheet("#kbd-sheet");
  setTimeout(() => $("#kbd-input").focus(), 50);
}
function closeKeyboard({ notify = true } = {}) {
  if (!kbd.open) return;
  flushText(false);                 // live methods only: the TV keyboard gets text in finishTyping()
  kbd.open = false;
  if (notify) client.send("kbd.close", { kbd_session: kbd.session });
  kbd.session = null;
  closeSheets();
}

const METHOD_TEXT = { network_text: "TV keyboard", hid_typing: "USB keyboard", unsupported: "Typing isn't supported here" };
client.on("kbd", (b) => {
  if (b.open === false) {
    $("#kbd-pill").hidden = true;
    if (kbd.open && b.trigger === "tv") {
      // While our text is being sent, this is the TV taking it and closing its field (imeDone).
      const tookOurText = kbd.finishing;
      kbd.open = false; kbd.session = null; closeSheets();
      if (!tookOurText) toast("The TV closed its keyboard.");
    }
    return;
  }
  kbd.session = b.kbd_session ?? kbd.session;
  kbd.method = b.method;
  kbd.constraints = b.constraints || null;
  if (!kbd.open && b.trigger === "flow") {
    // A flow this phone started ends in typing (search_app without a recipe): open with the prefill.
    openKeyboard("flow");
    if (b.prefill) { $("#kbd-input").value = b.prefill; flushText(false); }
  } else if (!kbd.open) {
    if (b.trigger !== "tv") return;
    if (!settings.autoKbd) { $("#kbd-pill").hidden = false; return; }
    openKeyboard("tv");
  }
  const inp = $("#kbd-input");
  const max = kbd.constraints && kbd.constraints.max_len;
  if (max) inp.maxLength = max; else inp.removeAttribute("maxlength");
  const when = b.method === "network_text" ? " · goes to the TV when you tap Enter or Done" : "";
  inp.placeholder = sendsLiveText(b.method) ? "Text appears on the TV as you type" : "Type here, then tap Enter";
  $("#kbd-method").textContent = `${METHOD_TEXT[b.method] || b.method || ""}${b.reason ? ` · ${b.reason}` : ""}${when}`;
  $("#kbd-clear").hidden = b.method !== "hid_typing";
  $("#kbd-submit").disabled = b.method === "unsupported" || kbd.finishing;
  // Text typed before the hub named a live method (USB keyboard) goes now.
  if (sendsLiveText(b.method) && inp.value !== kbd.lastSent) flushText(false);
});

function charsetOk(text) {
  const cs = kbd.constraints && kbd.constraints.charset;
  if (!cs) return true;
  // Only "ascii" is enforced in the app; "any"/"unicode" or unknown values are left to the hub.
  if (/ascii/i.test(String(cs))) return /^[\x20-\x7e]*$/.test(text);
  return true;
}

// Sends the field as one revision. Returns a promise: did the hub take it (false on failure)?
// `final` = the user finished (Enter or Done); without it only live methods send (sendsLiveText).
function flushText(submit, { final = false } = {}) {
  clearTimeout(kbd.debounce);
  if (!submit && !final && !sendsLiveText(kbd.method)) return Promise.resolve(true);
  const text = $("#kbd-input").value;
  if (!submit && text === kbd.lastSent && !kbd.clearFirst) return Promise.resolve(true);
  if (!charsetOk(text)) { $("#kbd-status").textContent = "Some characters can't be typed on the TV."; return Promise.resolve(false); }
  kbd.rev++;
  kbd.lastSent = text;
  const body = {
    kbd_session: kbd.session, rev: kbd.rev, text, submit: !!submit,
    secret: $("#kbd-secret").checked, clear_first: kbd.clearFirst,
  };
  kbd.clearFirst = false;
  const rev = kbd.rev;
  const r = client.request("cmd.text", body);
  // A result for a sheet that's already closed goes to a toast, so a failure is never lost.
  const show = (msg, tone = "") => { if (kbd.open) $("#kbd-status").textContent = msg; else if (msg) toast(msg, tone); };
  return r.done.then((m) => {
    const { typed, of, status } = m.body;
    const failed = status === "failed" || status === "unsupported";
    if (rev !== kbd.rev && !submit && !final) return !failed;
    if (failed) show(textFailureText(m.body), "bad");      // before "Typed 0 of n": the hub says why
    else if (typeof typed === "number" && typeof of === "number" && typed < of) show(`Typed ${typed} of ${of}`, "warn");
    else if (kbd.open) show(submit ? "Sent" : "");
    return !failed;
  }).catch((err) => { show(errorText({ code: err.code }), "bad"); return false; });
}

// Enter (submit) or Done. Live methods already typed everything: send Enter if asked, then close.
// The TV keyboard gets the whole text once; the sheet (and the text) stay until the TV took it,
// so a "TV keyboard isn't open" answer can be fixed on the TV and sent again.
function finishTyping(submit) {
  if (kbd.finishing) return;
  if (sendsLiveText(kbd.method) || kbd.method === "unsupported") {
    if (submit) flushText(true);
    closeKeyboard();
    return;
  }
  const text = $("#kbd-input").value;
  if (!submit && (text === "" || text === kbd.lastSent)) { closeKeyboard(); return; }
  kbd.finishing = true;
  $("#kbd-submit").disabled = true;
  $("#kbd-status").textContent = "Sending…";
  flushText(submit, { final: true }).then((ok) => {
    kbd.finishing = false;
    $("#kbd-submit").disabled = false;
    if (ok) closeKeyboard();
  });
}

function initKeyboard() {
  const inp = $("#kbd-input");
  inp.addEventListener("input", () => {
    clearTimeout(kbd.debounce);
    kbd.debounce = setTimeout(() => flushText(false), 50);
  });
  $("#kbd-form").addEventListener("submit", (e) => { e.preventDefault(); finishTyping(true); });
  $("#kbd-submit").addEventListener("click", () => finishTyping(true));
  $("#kbd-close").addEventListener("click", () => finishTyping(false));
  $("#kbd-clear").addEventListener("click", () => { kbd.clearFirst = true; flushText(false); });
  $("#kbd-secret").addEventListener("change", (e) => {
    inp.type = e.target.checked ? "password" : "text";
    if (e.target.checked) $("#kbd-ctype").value = "current-password";
  });
  $("#kbd-ctype").addEventListener("change", (e) => {
    const v = e.target.value;
    inp.autocomplete = v || "off";
    inp.type = v === "current-password" ? "password" : v === "email" ? "email" : "text";
    inp.inputMode = v === "one-time-code" ? "numeric" : "text";
    $("#kbd-secret").checked = v === "current-password";
  });
  $$("[data-method]").forEach((b) => b.addEventListener("click", () => {
    $$("[data-method]").forEach((x) => x.setAttribute("aria-checked", String(x === b)));
    client.send("kbd.set_method", { method: b.dataset.method, remember: false, kbd_session: kbd.session });
  }));
}

// ====================================================================== sheets + settings
function openSheet(sel, { modal = false } = {}) {
  $$(".sheet").forEach((s) => { s.hidden = `#${s.id}` !== sel; });
  const scrim = $("#scrim");
  scrim.hidden = false;
  scrim.onclick = modal ? null : () => {
    if (!$("#kbd-sheet").hidden) closeKeyboard(); else closeSheets();
  };
}
function closeSheets() {
  $$(".sheet").forEach((s) => { s.hidden = true; });
  $("#scrim").hidden = true;
}

function renderHubInfo() {
  const dl = $("#hub-info");
  dl.innerHTML = "";
  const w = client.welcome || {};
  const p = client.pairing || {};
  const rows = [
    ["Hub", w.hub_id || p.hub_id || "?"], ["Hub version", w.hub_version || "?"], ["TV", w.tv_id || p.tv_id || "?"],
    ["This phone", p.device_name || client.deviceName], ["Role", w.role || p.role || "?"], ["Address", location.host],
  ];
  for (const [k, v] of rows) {
    const dt = document.createElement("dt"); dt.textContent = k;
    const dd = document.createElement("dd"); dd.textContent = v;
    dl.append(dt, dd);
  }
}

async function runDoctor() {
  const out = $("#doctor-out");
  out.textContent = "Checking…";
  const lines = [];
  try {
    const t0 = performance.now();
    const h = await client.health();
    lines.push(`Hub answers over HTTPS (${Math.round(performance.now() - t0)} ms), version ${h.version || "?"}.`);
  } catch {
    lines.push("Hub does not answer over HTTPS. Is it running, and is this phone on the same Wi-Fi?");
  }
  lines.push(client.connected ? "Live session: connected." : "Live session: not connected (retrying).");
  if (client.connected) {
    lines.push(tv.power ? `TV power: ${tv.power}.` : "TV power: unknown (the hub may not reach the TV).");
  }
  lines.push("The Samsung remote still works meanwhile.");
  out.textContent = lines.join(" ");
  if ($("#settings-sheet").hidden) { openSheet("#settings-sheet"); renderHubInfo(); }
}

function initSettings() {
  $("#btn-settings").addEventListener("click", () => { renderHubInfo(); openSheet("#settings-sheet"); });
  $("#settings-close").addEventListener("click", closeSheets);
  $("#set-autokbd").checked = settings.autoKbd;
  $("#set-autokbd").addEventListener("change", (e) => { settings.autoKbd = e.target.checked; saveSettings(); });
  $("#set-locale").value = settings.locale;
  $("#set-locale").addEventListener("change", (e) => { settings.locale = e.target.value.trim() || "en-US"; saveSettings(); });
  $("#doctor").addEventListener("click", runDoctor);
  $("#unpair").addEventListener("click", () => {
    closeSheets();
    client.forget();
    showScreen("pair");
  });
}

// ====================================================================== boot
function boot() {
  const pairLink = pairFromLocation(location);
  initPairing(pairLink);
  initControls();
  initPad();
  initNl();
  initVoice();
  initKeyboard();
  initSettings();
  drawApps();
  drawInputs();
  drawFeed();
  $("#apps-refresh").addEventListener("click", () => { apps = null; loadApps(); });
  // A pairing link (#pair=…) always wins: the user is pairing (again).
  if (pairLink || !client.paired) showScreen("pair");
  else enterRemote();
}
boot();
