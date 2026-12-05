// HubClient: pairing over HTTPS and the live WebSocket session (plan 8.2).
// Works in the browser and in node >= 22 (global WebSocket and fetch), so it is tested headless.
//
// Browser WebSockets cannot set an Authorization header, so (per docs/impl/HUB_API.md, [DEV])
// the credential travels in the first frame: session.hello body.credential.

import {
  PROTO_VERSION, HubClock, envelope, parseMessage, isTerminal, ttlFor, ulid,
} from "./proto.js";

const STORE_KEY = "rtv.pairing.v1";
const PING_MS = 5000;
const REQUEST_TIMEOUT_MS = { "cmd.key": 4000, "cmd.pointer": 4000, "cmd.tool": 15000, "cmd.text": 8000, "nl.request": 120000 };

class Emitter {
  constructor() { this._h = new Map(); }
  on(ev, fn) {
    if (!this._h.has(ev)) this._h.set(ev, new Set());
    this._h.get(ev).add(fn);
    return () => this._h.get(ev).delete(fn);
  }
  emit(ev, ...args) {
    for (const fn of [...(this._h.get(ev) || [])]) {
      try { fn(...args); } catch (e) { console.error(e); }
    }
  }
}

export function memoryStorage() {
  const m = new Map();
  return { getItem: (k) => (m.has(k) ? m.get(k) : null), setItem: (k, v) => m.set(k, String(v)), removeItem: (k) => m.delete(k) };
}

export class HubError extends Error {
  constructor(code, msg, extra = {}) {
    super(msg || code);
    this.code = code;
    Object.assign(this, extra);
  }
}

export class HubClient extends Emitter {
  constructor({
    baseUrl, storage = memoryStorage(), WebSocketImpl = globalThis.WebSocket,
    fetchImpl = globalThis.fetch ? globalThis.fetch.bind(globalThis) : null,
    deviceName = "iPhone (web)", locale = "en-US", appVersion = "web-0.1.0",
    now = () => Date.now(), timers = globalThis,
  } = {}) {
    super();
    this.baseUrl = String(baseUrl).replace(/\/+$/, "");
    this.storage = storage;
    this.WS = WebSocketImpl;
    this.fetch = fetchImpl;
    this.deviceName = deviceName;
    this.locale = locale;
    this.appVersion = appVersion;
    this.now = now;
    this.timers = timers;
    this.clock = new HubClock(now);
    this.ws = null;
    this.status = "idle"; // idle | connecting | open | closed | unpaired
    this.welcome = null;
    this.pending = new Map(); // id -> {t, resolve, reject, timer}
    this.pings = new Map(); // ping id -> local send ms
    this._pingTimer = null;
    this._retry = 0;
    this._retryTimer = null;
    this._wantOpen = false;
    this.pairing = this._loadPairing();
  }

  // ---------- pairing ----------
  _loadPairing() {
    try {
      const raw = this.storage.getItem(STORE_KEY);
      return raw ? JSON.parse(raw) : null;
    } catch { return null; }
  }
  get paired() { return !!(this.pairing && this.pairing.full_credential); }
  get credential() { return this.pairing ? this.pairing.full_credential : null; }

  forget() {
    this.pairing = null;
    try { this.storage.removeItem(STORE_KEY); } catch { /* private mode */ }
    this.disconnect();
    this._setStatus("unpaired");
  }

  // `what` is {secret} (from the pairing link / QR) or {code} (the 8-character console code).
  // A bare string is treated as a secret.
  async pair(what, deviceName = this.deviceName) {
    const cred = typeof what === "string" ? { secret: what.trim() } : what.code ? { code: String(what.code).trim() } : { secret: String(what.secret).trim() };
    if (!this.fetch) throw new HubError("E_INTERNAL", "fetch unavailable");
    let res;
    try {
      res = await this.fetch(`${this.baseUrl}/v1/pair`, {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ ...cred, device_name: deviceName }),
      });
    } catch (e) {
      throw new HubError("E_NETWORK", "Can't reach the hub.");
    }
    let body = {};
    try { body = await res.json(); } catch { /* empty */ }
    if (!res.ok || !body.full_credential) {
      const code = body.code || (res.status === 429 ? "E_RATE" : res.status === 401 || res.status === 403 ? "E_AUTH" : "E_PAIR");
      const msg = body.msg || (code === "E_RATE" ? "Too many attempts. Wait a few minutes." : "That code didn't work. Check it on the hub console and try again.");
      throw new HubError(code, msg, { http: res.status });
    }
    this.pairing = { ...body, paired_at: this.now(), device_name: deviceName };
    try { this.storage.setItem(STORE_KEY, JSON.stringify(this.pairing)); } catch { /* private mode */ }
    return this.pairing;
  }

  async health() {
    const res = await this.fetch(`${this.baseUrl}/v1/health`);
    return res.json();
  }

  async apps() {
    const res = await this.fetch(`${this.baseUrl}/v1/apps`, { headers: { Authorization: `Bearer ${this.credential}` } });
    if (!res.ok) throw new HubError("E_HTTP", `HTTP ${res.status}`, { http: res.status });
    return res.json();
  }

  // One-shot HTTPS command (8.2). Used as a fallback when the socket is down.
  async command(payload) {
    const res = await this.fetch(`${this.baseUrl}/v1/command`, {
      method: "POST",
      headers: { "Content-Type": "application/json", Authorization: `Bearer ${this.credential}` },
      body: JSON.stringify({ id: ulid(this.now()), ...payload }),
    });
    const body = await res.json().catch(() => ({}));
    if (!res.ok) throw new HubError(body.code || "E_HTTP", body.msg || `HTTP ${res.status}`, { http: res.status });
    return body;
  }

  // ---------- socket ----------
  wsUrl() {
    const u = new URL(this.baseUrl);
    u.protocol = u.protocol === "https:" ? "wss:" : "ws:";
    u.pathname = "/v1/ws";
    u.search = "";
    u.hash = "";
    return u.toString();
  }

  _setStatus(s, detail) {
    if (this.status === s && !detail) return;
    this.status = s;
    this.emit("status", s, detail);
  }

  connect() {
    if (!this.paired) { this._setStatus("unpaired"); return; }
    this._wantOpen = true;
    if (this.ws && (this.ws.readyState === 0 || this.ws.readyState === 1)) return;
    this._open();
  }

  disconnect() {
    this._wantOpen = false;
    this.timers.clearTimeout(this._retryTimer);
    this._stopPing();
    if (this.ws) {
      const ws = this.ws;
      this.ws = null;
      try { ws.close(1000, "bye"); } catch { /* ignore */ }
    }
    this._failPending("E_DISCONNECTED", "Connection closed");
    if (this.status !== "unpaired") this._setStatus("closed");
  }

  _open() {
    this._setStatus("connecting");
    let ws;
    try {
      ws = new this.WS(this.wsUrl());
    } catch (e) {
      this._scheduleReconnect();
      return;
    }
    this.ws = ws;
    let opened = false;
    ws.onopen = () => {
      opened = true;
      this._retry = 0;
      this._sendRaw(envelope("session.hello", {
        proto: [PROTO_VERSION], app_version: this.appVersion, device_name: this.deviceName,
        locale: this.locale, credential: this.credential,
      }));
    };
    ws.onmessage = (ev) => this._onMessage(ev.data);
    ws.onerror = () => { /* onclose follows */ };
    ws.onclose = (ev) => {
      if (this.ws !== ws) return;
      this.ws = null;
      this._stopPing();
      this._failPending("E_DISCONNECTED", "Connection lost");
      // 4401 / 1008 = auth refused by the hub.
      if (ev && (ev.code === 4401 || ev.code === 1008) && opened) {
        this.emit("auth_failed");
        this._setStatus("unpaired");
        return;
      }
      if (this._wantOpen) this._scheduleReconnect();
      else this._setStatus("closed");
    };
  }

  _scheduleReconnect() {
    this._setStatus("closed", "reconnecting");
    const delay = Math.min(10000, 500 * 2 ** Math.min(this._retry, 5)) + Math.floor(Math.random() * 250);
    this._retry++;
    this.timers.clearTimeout(this._retryTimer);
    this._retryTimer = this.timers.setTimeout(() => { if (this._wantOpen) this._open(); }, delay);
  }

  _startPing() {
    this._stopPing();
    const ping = () => {
      const m = envelope("ping", {});
      this.pings.set(m.id, this.now());
      if (this.pings.size > 10) this.pings.delete(this.pings.keys().next().value);
      this._sendRaw(m);
    };
    ping();
    this._pingTimer = this.timers.setInterval(ping, PING_MS);
  }
  _stopPing() { this.timers.clearInterval(this._pingTimer); this._pingTimer = null; }

  _sendRaw(msg) {
    if (!this.ws || this.ws.readyState !== 1) return false;
    this.ws.send(JSON.stringify(msg));
    return true;
  }

  _failPending(code, msg) {
    for (const [id, p] of this.pending) {
      this.timers.clearTimeout(p.timer);
      p.reject(new HubError(code, msg, { id, t: p.t }));
    }
    this.pending.clear();
  }

  _onMessage(data) {
    const m = parseMessage(data);
    if (!m) return;
    const b = m.body;
    switch (m.t) {
      case "session.welcome":
        this.welcome = b;
        this.clock.seed(b.hub_ms);
        this._setStatus("open");
        this.emit("welcome", b);
        this._startPing();
        break;
      case "pong": {
        const sent = this.pings.get(m.re);
        if (sent !== undefined) { this.pings.delete(m.re); this.clock.observe(b.hub_ms, sent); }
        else this.clock.seed(b.hub_ms);
        break;
      }
      case "state.update": this.emit("state", b); break;
      case "kbd.state": this.emit("kbd", b, m); break;
      case "error":
        if (b.code === "E_AUTH") { this.emit("auth_failed"); this.forget(); }
        if (b.code === "E_PROTO_VERSION") this.emit("proto_mismatch", b);
        break;
      default: break;
    }
    if (m.t.startsWith("nl.")) this.emit("nl", m);
    this.emit("message", m);
    // nl.result may carry only `utt`; the app uses the utt as the nl.request id, so match on either.
    const key = m.re && this.pending.has(m.re) ? m.re : (b.utt && this.pending.has(b.utt) ? b.utt : null);
    if (key && isTerminal(m.t)) {
      const p = this.pending.get(key);
      this.pending.delete(key);
      this.timers.clearTimeout(p.timer);
      if (m.t === "error") p.reject(new HubError(b.code || "E_INTERNAL", b.msg, { body: b, id: key, t: p.t }));
      else p.resolve(m);
    }
  }

  // Fire-and-forget send (hold refreshes, pointer moves, listen.*, nl.answer, ...). Returns the id.
  send(t, body = {}, { id } = {}) {
    const msg = envelope(t, body, { id, ttlMs: ttlFor(t), clock: this.clock });
    return this._sendRaw(msg) ? msg.id : null;
  }

  // Send and await the single terminal reply (cmd.result | nl.result | error).
  request(t, body = {}, { id, timeoutMs } = {}) {
    const msg = envelope(t, body, { id, ttlMs: ttlFor(t), clock: this.clock });
    return {
      id: msg.id,
      done: new Promise((resolve, reject) => {
        if (!this._sendRaw(msg)) {
          reject(new HubError("E_DISCONNECTED", "Not connected to the hub", { id: msg.id, t }));
          return;
        }
        const timer = this.timers.setTimeout(() => {
          this.pending.delete(msg.id);
          reject(new HubError("E_TIMEOUT", "No reply from the hub", { id: msg.id, t }));
        }, timeoutMs ?? REQUEST_TIMEOUT_MS[t] ?? 10000);
        this.pending.set(msg.id, { t, resolve, reject, timer });
      }),
    };
  }

  get connected() { return this.status === "open"; }
}
