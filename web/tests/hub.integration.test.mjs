// Integration: HubClient (the browser transport) against web/dev/mockhub.py.
// Needs MOCK_HUB_URL and MOCK_SECRET (set by hub/tests/test_web_app.py, which starts the mock).
import { test, before, after } from "node:test";
import assert from "node:assert/strict";
import { HubClient, memoryStorage } from "../js/hub.js";
import { extractApps, ulid } from "../js/proto.js";

const URL_ = process.env.MOCK_HUB_URL;
const SECRET = process.env.MOCK_SECRET;
const skip = !URL_ || !SECRET ? "MOCK_HUB_URL/MOCK_SECRET not set" : false;

const waitFor = (client, ev, pred = () => true, ms = 3000) => new Promise((res, rej) => {
  const t = setTimeout(() => { off(); rej(new Error(`timeout waiting for ${ev}`)); }, ms);
  const off = client.on(ev, (...a) => { if (pred(...a)) { clearTimeout(t); off(); res(a); } });
});

let client, storage;
before(async () => {
  if (skip) return;
  storage = memoryStorage();
  client = new HubClient({ baseUrl: URL_, storage, deviceName: "node-test" });
});
after(() => { if (client) client.disconnect(); });

test("wrong pairing code is refused", { skip }, async () => {
  await assert.rejects(client.pair({ code: "WRONG-CODE" }), (e) => e.code === "E_AUTH" && /didn't work/.test(e.message));
  assert.equal(client.paired, false);
});

test("pairing stores credentials", { skip }, async () => {
  const p = await client.pair({ code: SECRET });
  assert.ok(p.full_credential && p.role === "owner");
  assert.ok(JSON.parse(storage.getItem("rtv.pairing.v1")).full_credential);
});

test("session opens with hello-body credential, welcome + state follow", { skip }, async () => {
  const welcome = waitFor(client, "welcome");
  const state = waitFor(client, "state");
  client.connect();
  const [w] = await welcome;
  assert.equal(w.role, "owner");
  const [s] = await state;
  assert.equal(s.power.value, "on");
  assert.equal(client.connected, true);
  assert.equal(w.caps.inputs[0].label, "PlayStation");
});

test("ping/pong sets the hub clock and commands carry ttl + sent_hub_ms", { skip }, async () => {
  await new Promise((r) => setTimeout(r, 200));
  assert.notEqual(client.clock.hubNow(), null);
  const r = client.request("cmd.key", { key: "volume_up", action: "tap" });
  const m = await r.done;
  assert.equal(m.t, "cmd.result");
  assert.equal(m.body.status, "sent_unverified");
  const log = await (await fetch(`${URL_}/v1/_log`)).json();
  const sent = log.find((x) => x.id === r.id);
  assert.equal(sent.ttl_ms, 1500);
  assert.equal(typeof sent.sent_hub_ms, "number");
  assert.equal(sent.v, 1);
});

test("hold refresh is fire-and-forget; down/up get results", { skip }, async () => {
  const hold_id = ulid();
  await client.request("cmd.key", { key: "volume_down", action: "down", hold_id }).done;
  assert.ok(client.send("cmd.key", { key: "volume_down", action: "hold", hold_id }));
  await client.request("cmd.key", { key: "volume_down", action: "up", hold_id }).done;
});

test("list_apps via cmd.tool", { skip }, async () => {
  const m = await client.request("cmd.tool", { tool: "list_apps", args: {} }).done;
  const apps = extractApps(m.body);
  assert.ok(apps.find((a) => a.name === "Netflix"));
});

test("tool launch_app verified, state updates", { skip }, async () => {
  const st = waitFor(client, "state", (b) => b.app.value === "YouTube");
  const m = await client.request("cmd.tool", { tool: "launch_app", args: { app: "YouTube", content: null } }).done;
  assert.equal(m.body.status, "verified");
  await st;
});

test("typed NL: route then result with undo", { skip }, async () => {
  const utt = ulid();
  const route = waitFor(client, "nl", (m) => m.t === "nl.route" && m.body.utt === utt);
  const m = await client.request("nl.request", { utt, text: "volume 20", source: "typed", locale: "en-US", partial: false }, { id: utt }).done;
  const [r] = await route;
  assert.equal(r.body.tier, 1);
  assert.equal(m.t, "nl.result");
  assert.equal(m.body.status, "verified");
  assert.equal(m.body.undo.text, "undo");
  assert.equal(m.body.text, "Volume is 20");
});

test("NL with a confirmation: plan, progress, confirm, answer, result", { skip }, async () => {
  const utt = ulid();
  const seen = [];
  const off = client.on("nl", (m) => {
    if (m.body.utt !== utt) return;
    seen.push(m.t);
    if (m.t === "nl.confirm") client.send("nl.answer", { prompt_id: m.body.prompt_id, choice: m.body.options[1] });
  });
  const m = await client.request("nl.request", { utt, text: "turn on game mode", source: "speech", locale: "en-US", partial: false }, { id: utt }).done;
  off();
  assert.deepEqual(seen.slice(0, 5), ["nl.route", "nl.plan", "nl.progress", "nl.progress", "nl.confirm"]);
  assert.equal(m.body.status, "sent_unverified");
  assert.equal(m.body.steps.length, 3);
});

test("nl.cancel during a prompt ends the request cancelled", { skip }, async () => {
  const utt = ulid();
  const off = client.on("nl", (m) => { if (m.t === "nl.confirm" && m.body.utt === utt) client.send("nl.cancel", { utt }); });
  const m = await client.request("nl.request", { utt, text: "game mode", source: "typed", locale: "en-US", partial: false }, { id: utt }).done;
  off();
  assert.equal(m.body.status, "cancelled");
  assert.equal(m.body.reason, "user");
});

test("error replies reject the request with the code", { skip }, async () => {
  await assert.rejects(client.request("bogus.type", {}).done, (e) => e.code === "E_BAD_REQUEST");
  await assert.rejects(client.request("nl.request", { utt: "u", text: "busy", source: "typed" }, { id: "u" }).done, (e) => e.code === "E_BUSY");
});

test("hello frame carries the credential, never the URL", { skip }, async () => {
  const log = await (await fetch(`${URL_}/v1/_log`)).json();
  const hello = log.find((x) => x.t === "session.hello");
  assert.equal(hello.body.credential, client.credential);
  assert.equal(client.wsUrl().includes(client.credential), false);
});

test("keyboard: open -> kbd.state, text revisions -> typed/of", { skip }, async () => {
  const k = waitFor(client, "kbd", (b) => b.open);
  client.send("kbd.open", {});
  const [b] = await k;
  assert.equal(b.method, "network_text");
  const m = await client.request("cmd.text", { kbd_session: b.kbd_session, rev: 1, text: "lo-fi", submit: false, secret: false, clear_first: false }).done;
  assert.equal(m.body.typed, 5); assert.equal(m.body.of, 5);
  const k2 = waitFor(client, "kbd", (x) => x.method === "hid_typing");
  client.send("kbd.set_method", { method: "hid_typing", remember: false });
  await k2;
});

test("a second client with the same stored pairing connects", { skip }, async () => {
  const c2 = new HubClient({ baseUrl: URL_, storage });
  const w = waitFor(c2, "welcome");
  c2.connect();
  await w;
  c2.disconnect();
});

test("a revoked credential sends the app back to pairing", { skip }, async () => {
  const s = memoryStorage();
  s.setItem("rtv.pairing.v1", JSON.stringify({ full_credential: "not-a-real-credential" }));
  const c3 = new HubClient({ baseUrl: URL_, storage: s });
  const failed = waitFor(c3, "auth_failed");
  c3.connect();
  await failed;
  assert.equal(c3.paired, false);
  assert.equal(s.getItem("rtv.pairing.v1"), null);
  c3.disconnect();
});

test("disconnect rejects pending requests", { skip }, async () => {
  const r = client.request("nl.request", { utt: "z", text: "game mode", source: "typed" }, { id: "z" });
  client.disconnect();
  await assert.rejects(r.done, (e) => e.code === "E_DISCONNECTED");
});
