// Pure protocol helpers for the Remote TV hub API (plan 8.2).
// No DOM access here: this module is imported by the browser app and by node tests.

export const PROTO_VERSION = 1;
export const KEY_TTL_MS = 1500;
export const TOOL_TTL_MS = 5000;
export const NL_TTL_MS = 5000;

export const STATUSES = [
  "verified", "sent_unverified", "failed", "unsupported", "needs_confirmation", "cancelled",
];

// Logical key names the app sends in cmd.key (the brain maps them through the profile).
export const KEYS = [
  "power", "power_on", "power_off", "volume_up", "volume_down", "mute", "home", "back", "exit", "menu",
  "settings", "source", "info", "guide",
  "up", "down", "left", "right", "ok",
  "play_pause", "play", "pause", "stop", "rewind", "fast_forward",
  "channel_up", "channel_down",
  "0", "1", "2", "3", "4", "5", "6", "7", "8", "9",
];

// Keys that repeat while held (plan 3.2, 4.8). Everything else is a single tap.
export const REPEATABLE_KEYS = new Set([
  "volume_up", "volume_down", "up", "down", "left", "right", "channel_up", "channel_down",
  "rewind", "fast_forward",
]);

// ---- ULID (Crockford base32, 48-bit time + 80-bit randomness) ----
const B32 = "0123456789ABCDEFGHJKMNPQRSTVWXYZ";

function randomBytes(n) {
  const out = new Uint8Array(n);
  const c = globalThis.crypto;
  if (c && c.getRandomValues) c.getRandomValues(out);
  else for (let i = 0; i < n; i++) out[i] = Math.floor(Math.random() * 256);
  return out;
}

export function ulid(now = Date.now()) {
  let t = Math.max(0, Math.floor(now));
  let time = "";
  for (let i = 0; i < 10; i++) {
    time = B32[t % 32] + time;
    t = Math.floor(t / 32);
  }
  const rnd = randomBytes(16);
  let r = "";
  for (let i = 0; i < 16; i++) r += B32[rnd[i] % 32];
  return time + r;
}

// ---- Hub clock estimate (plan 4.8): hub_ms plus half the round trip ----
export class HubClock {
  constructor(nowFn = () => Date.now()) {
    this.now = nowFn;
    this.offset = null; // hub_ms - local_ms
    this.bestRtt = Infinity;
  }
  // Called with the hub_ms of a pong and the local send time of the matching ping.
  observe(hubMs, sentLocalMs, recvLocalMs = this.now()) {
    if (typeof hubMs !== "number" || !isFinite(hubMs)) return;
    const rtt = Math.max(0, recvLocalMs - sentLocalMs);
    const estimate = hubMs + rtt / 2 - recvLocalMs;
    // Prefer low-RTT samples; let the estimate drift slowly otherwise.
    if (this.offset === null || rtt <= this.bestRtt * 1.5) {
      this.offset = estimate;
      this.bestRtt = Math.min(this.bestRtt, rtt);
    } else {
      this.offset = this.offset * 0.8 + estimate * 0.2;
    }
  }
  // Seed from a one-way message (session.welcome); only used before any ping sample.
  seed(hubMs, recvLocalMs = this.now()) {
    if (this.offset === null && typeof hubMs === "number") this.offset = hubMs - recvLocalMs;
  }
  hubNow() {
    return this.offset === null ? null : Math.round(this.now() + this.offset);
  }
}

// ---- Envelopes ----
export function envelope(t, body = {}, { id = ulid(), ttlMs = null, clock = null } = {}) {
  const msg = { v: PROTO_VERSION, t, id, body };
  if (ttlMs !== null) {
    msg.ttl_ms = ttlMs;
    const hubNow = clock ? clock.hubNow() : null;
    if (hubNow !== null) msg.sent_hub_ms = hubNow;
  }
  return msg;
}

export function ttlFor(t) {
  if (t === "cmd.key" || t === "cmd.pointer") return KEY_TTL_MS;
  if (t === "cmd.tool" || t === "cmd.text") return TOOL_TTL_MS;
  if (t === "nl.request") return NL_TTL_MS;
  return null;
}

export function parseMessage(data) {
  if (typeof data !== "string") return null;
  try {
    const m = JSON.parse(data);
    if (!m || typeof m !== "object" || typeof m.t !== "string") return null;
    if (!m.body || typeof m.body !== "object") m.body = {};
    return m;
  } catch {
    return null;
  }
}

// Replies that end a request (plan 8.2: exactly one terminal reply per command).
export function isTerminal(t) {
  return t === "cmd.result" || t === "nl.result" || t === "error";
}

// ---- State normalisation: fields arrive as {value, source, age_ms}; tolerate bare values ----
export function fieldValue(f) {
  if (f && typeof f === "object" && !Array.isArray(f) && "value" in f) return f.value;
  return f === undefined ? null : f;
}

export function normalizeState(body = {}) {
  const pick = (k) => fieldValue(body[k]);
  return {
    tv_id: body.tv_id ?? null,
    power: pick("power"),
    app: pick("app"),
    input: pick("input") ?? pick("source"),
    audio_output: pick("audio_output"),
    volume: pick("volume"),
    mute: pick("mute") ?? pick("muted"),
    volume_mode: body.volume_mode ?? null,
    channels: body.channels ?? null,
    running: body.running ?? null,
    volumeSource: body.volume && typeof body.volume === "object" ? body.volume.source ?? null : null,
  };
}

// Whether the volume control should be a slider (absolute level settable) or plain -/+ buttons.
export function volumeIsAbsolute(state) {
  if (!state) return false;
  if (state.volume_mode === "absolute") return true;
  if (state.volume_mode === "relative") return false;
  if (typeof state.volume !== "number") return false;
  const out = String(state.audio_output ?? "tv").toLowerCase();
  return !/(arc|optical|soundbar|receiver|bluetooth|bt)/.test(out);
}

// ---- Outcomes (plan 3.4): "Done" only when verified, otherwise "Sent" + "Didn't work?" ----
export function outcomeLabel(status, { toggle = false, reason = null } = {}) {
  switch (status) {
    case "verified": return { text: "Done", tone: "ok", retry: false };
    case "sent_unverified":
      return { text: toggle ? "Toggled" : "Sent", tone: "neutral", retry: true };
    case "failed": return { text: "Failed", tone: "bad", retry: true };
    case "unsupported": return { text: "Not supported", tone: "bad", retry: false };
    case "needs_confirmation": return { text: "Needs confirmation", tone: "warn", retry: false };
    case "cancelled": {
      const why = { preempted: "interrupted by a button press", prompt_timeout: "no answer in time", user: "by you" }[reason];
      return { text: why ? `Cancelled (${why})` : "Cancelled", tone: "warn", retry: false };
    }
    default: return { text: status ? String(status) : "Unknown", tone: "neutral", retry: false };
  }
}

const ERROR_TEXT = {
  E_AUTH: "This phone is not paired (or was removed). Pair again.",
  E_FORBIDDEN: "This phone is not allowed to do that.",
  E_PROTO_VERSION: "The hub and this app speak different versions. Update the hub.",
  E_BAD_REQUEST: "The hub did not understand that request.",
  E_EXPIRED: "That arrived too late and was dropped.",
  E_BUSY: "Still working on the last request.",
  E_RATE: "Too many requests. Slow down a moment.",
  E_UNSUPPORTED: "The TV or hub can't do that.",
  E_NOT_FOUND: "Not found.",
  E_TV_UNREACHABLE: "The hub can't reach the TV. Is it plugged in and on the network?",
  E_CHANNEL_DOWN: "The only channel for that action is down.",
  E_PROVIDER: "The language model is unavailable. Edit the text and try again, or use the buttons.",
  E_INTERNAL: "Hub error.",
};

export function errorText(body = {}) {
  const base = ERROR_TEXT[body.code] || body.code || "Error";
  if (body.code === "E_INTERNAL" && body.request_id) return `${base} (request ${body.request_id})`;
  if (body.code === "E_CHANNEL_DOWN" && body.channel) return `${base} (${body.channel})`;
  return base;
}

// ---- Keyboard to the TV (6.9) ----
// Live typing (a revision ~50 ms after each change) only with the gadget's USB keyboard. The TV's
// own keyboard (network_text) commits text at once and closes on some sets (2020 TU7000: imeDone),
// so the first letter would end the entry: there the whole text goes once, when the user finishes.
// Until the hub says which method is in force, nothing is sent live either.
export function sendsLiveText(method) {
  return method === "hid_typing";
}

// What to show when cmd.text didn't work: the hub's own explanation when the TV keyboard isn't
// open (it says how to fix it), otherwise the plain outcome label.
export function textFailureText(body = {}) {
  const detail = typeof body.detail === "string" ? body.detail : "";
  if (detail && ((body.data && body.data.ime_open === false) || detail.startsWith("The TV keyboard isn't open"))) {
    return detail;
  }
  return outcomeLabel(body.status).text;
}

// Silent errors: an expired key press is dropped without telling the user (8.2).
export function isSilentError(t, body = {}) {
  return body.code === "E_EXPIRED" && (t === "cmd.key" || t === "cmd.pointer");
}

// ---- Pairing input: a bare code, an https URL with #pair= / ?pair=, or an rtv://pair QR payload ----
export function parsePairInput(raw) {
  const s = String(raw ?? "").trim();
  if (!s) return null;
  const fromParams = (params) => {
    const secret = params.get("s") || params.get("pair") || params.get("secret") || params.get("code");
    if (!secret) return null;
    const out = { secret };
    if (params.get("a")) out.address = params.get("a");
    if (params.get("p")) out.port = params.get("p");
    if (params.get("h")) out.hub_id = params.get("h");
    if (params.get("c")) out.cert_sha256 = params.get("c");
    return out;
  };
  if (/^rtv:\/\//i.test(s)) {
    const q = s.indexOf("?");
    return q >= 0 ? fromParams(new URLSearchParams(s.slice(q + 1))) : null;
  }
  if (/^https?:\/\//i.test(s)) {
    try {
      const u = new URL(s);
      const hash = u.hash.startsWith("#") ? u.hash.slice(1) : u.hash;
      return fromParams(new URLSearchParams(hash)) || fromParams(u.searchParams);
    } catch {
      return null;
    }
  }
  // Bare input: the 8-character human code (e.g. K7QM-3XPD) goes as `code`; anything longer is
  // taken to be the 128-bit secret copied from the pairing link (HUB_API.md, Pairing).
  const compact = s.replace(/\s+/g, "");
  if (!compact) return null;
  if (/^[A-Za-z0-9]{4}-?[A-Za-z0-9]{4}$/.test(compact)) return { code: compact.toUpperCase() };
  return { secret: compact };
}

// Pull a pairing secret out of the page location (QR on the hub console encodes the hub URL).
export function pairFromLocation(loc) {
  if (!loc) return null;
  const hash = (loc.hash || "").replace(/^#/, "");
  const h = new URLSearchParams(hash);
  const q = new URLSearchParams((loc.search || "").replace(/^\?/, ""));
  const secret = h.get("pair") || q.get("pair");
  return secret ? { secret } : null;
}

// ---- Apps: accept the many shapes a list_apps result may take ----
export function extractApps(body = {}) {
  const cands = [body.apps, body.data && body.data.apps, body.result && body.result.apps, body.data];
  for (const c of cands) {
    if (Array.isArray(c)) {
      return c
        .map((a) => (typeof a === "string" ? { app_id: a, name: a } : {
          app_id: a.app_id ?? a.appId ?? a.id ?? a.name,
          name: a.name ?? a.app_id ?? a.id,
        }))
        .filter((a) => a.app_id && a.name);
    }
  }
  return null;
}

export const DEFAULT_APPS = [
  { app_id: "Netflix", name: "Netflix" },
  { app_id: "YouTube", name: "YouTube" },
  { app_id: "Prime Video", name: "Prime Video" },
  { app_id: "Disney+", name: "Disney+" },
  { app_id: "Max", name: "Max" },
  { app_id: "Apple TV", name: "Apple TV" },
  { app_id: "Spotify", name: "Spotify" },
  { app_id: "Plex", name: "Plex" },
  { app_id: "Internet", name: "Browser" },
];

export const DEFAULT_INPUTS = ["HDMI1", "HDMI2", "HDMI3", "HDMI4", "TV"];

// ---- Swipe pad gesture classification (plan 3.2, swipe mode) ----
// Returns "up" | "down" | "left" | "right" | "ok" | "back" | null.
export function classifyGesture({ dx, dy, dtMs, fingers = 1, minSwipe = 30, maxTapMove = 12, maxTapMs = 350 }) {
  const ax = Math.abs(dx), ay = Math.abs(dy);
  if (fingers >= 2) return ax < maxTapMove * 2 && ay < maxTapMove * 2 && dtMs <= maxTapMs * 1.5 ? "back" : null;
  if (ax <= maxTapMove && ay <= maxTapMove) return dtMs <= maxTapMs ? "ok" : null;
  if (Math.max(ax, ay) < minSwipe) return null;
  if (ax > ay) return dx > 0 ? "right" : "left";
  return dy > 0 ? "down" : "up";
}

// ---- Human-readable labels ----
export function prettyKey(k) {
  return String(k).replace(/_/g, " ");
}

export function describeTool(tool, args = {}) {
  switch (tool) {
    case "power": return `Power ${args.state}`;
    case "set_volume": return `Volume ${args.level}`;
    case "adjust_volume": return `Volume ${args.delta > 0 ? "+" : ""}${args.delta}`;
    case "mute": return args.on === "toggle" ? "Mute toggle" : args.on ? "Mute" : "Unmute";
    case "switch_input": return `Input ${args.source}`;
    case "launch_app": return `Open ${args.app}`;
    case "list_apps": return "List apps";
    case "media_control": return `Media ${args.action}`;
    case "type_text": return `Type "${args.text}"`;
    case "set_channel": return args.number != null ? `Channel ${args.number}` : `Channel ${args.direction}`;
    default: return tool;
  }
}

// The hub reports the foreground app as an app id; show its name when the catalog knows it.
export function appName(appId, apps) {
  if (appId == null) return null;
  const hit = (apps || []).find((a) => a.app_id === appId || a.name === appId);
  return hit ? hit.name : String(appId);
}

// Inputs from session.welcome caps.inputs ([{port, label}]), falling back to HDMI1-4.
export function inputsFromCaps(caps) {
  const list = caps && Array.isArray(caps.inputs) ? caps.inputs : null;
  if (list && list.length) {
    return list.map((i) => (typeof i === "string" ? { port: i, label: i } : { port: i.port, label: i.label || i.port }))
      .filter((i) => i.port);
  }
  return DEFAULT_INPUTS.map((p) => ({ port: p, label: p.replace(/^HDMI(\d)$/, "HDMI $1") }));
}
