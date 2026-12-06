// Drive the real web app, served by the REAL hub, in headless Chrome; check effects on the simulator.
// Usage: node web/dev/e2e_real_hub.mjs <out_dir> <hub_url> <pair_secret> <sim_control_url> [debug_port]
// Started by hub/tests/test_e2e_web.py (stack: sim + hub, fake LLM). Prints one JSON object.
import { spawn } from "node:child_process";
import fs from "node:fs";

const [OUT, HUB, SECRET, SIM, PORT = "19333"] = process.argv.slice(2);
const CHROME = process.env.CHROME_BIN || "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome";
fs.mkdirSync(OUT, { recursive: true });
const chrome = spawn(CHROME, ["--headless=new", `--remote-debugging-port=${PORT}`, `--user-data-dir=${OUT}/profile`,
  "--ignore-certificate-errors", "--window-size=390,844", "--no-first-run", "--no-default-browser-check", "about:blank"],
{ stdio: "ignore" });
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const res = { steps: {}, errors: [] };
const finish = (code) => {
  try { chrome.kill(); } catch { /* gone */ }
  console.log(JSON.stringify(res));
  process.exit(code);
};
setTimeout(() => { res.errors.push("global timeout"); finish(1); }, 90000);

let targets;
for (let i = 0; i < 100; i++) {
  try { targets = await (await fetch(`http://127.0.0.1:${PORT}/json`)).json(); if (targets.some((t) => t.type === "page")) break; } catch { /* starting */ }
  await sleep(150);
}
const page = targets.find((t) => t.type === "page");
const ws = new WebSocket(page.webSocketDebuggerUrl);
await new Promise((r) => { ws.onopen = r; });
let seq = 0; const waits = new Map(); const logs = [];
ws.onmessage = (ev) => {
  const m = JSON.parse(ev.data);
  if (m.id && waits.has(m.id)) { waits.get(m.id)(m); waits.delete(m.id); }
  if (m.method === "Runtime.consoleAPICalled") logs.push(`${m.params.type}: ${m.params.args.map((a) => a.value ?? a.description).join(" ")}`);
  if (m.method === "Runtime.exceptionThrown") logs.push(`EXCEPTION: ${m.params.exceptionDetails.exception?.description || m.params.exceptionDetails.text}`);
  if (m.method === "Log.entryAdded") logs.push(`${m.params.entry.level}: ${m.params.entry.text} ${m.params.entry.url || ""}`);
};
const cmd = (method, params = {}) => new Promise((r) => { const id = ++seq; waits.set(id, r); ws.send(JSON.stringify({ id, method, params })); });
const ev = async (expr) => {
  const r = await cmd("Runtime.evaluate", { expression: expr, awaitPromise: true, returnByValue: true });
  if (r.result?.exceptionDetails) throw new Error(`${expr}: ${r.result.exceptionDetails.exception?.description}`);
  return r.result?.result?.value;
};
const shot = async (name) => { const r = await cmd("Page.captureScreenshot", { format: "png" }); fs.writeFileSync(`${OUT}/${name}.png`, Buffer.from(r.result.data, "base64")); };
const sim = async () => (await fetch(`${SIM}/_sim/state`)).json();
const simLog = async () => (await fetch(`${SIM}/_sim/log`)).json();
const simPost = (path, body) => fetch(`${SIM}${path}`, { method: "POST", body: JSON.stringify(body) });
async function until(what, fn, ms = 8000) {
  const end = Date.now() + ms; let last;
  while (Date.now() < end) { try { last = await fn(); if (last) return last; } catch (e) { last = String(e); } await sleep(100); }
  throw new Error(`timed out: ${what} (last=${JSON.stringify(last)})`);
}
async function step(name, fn) {
  try { res.steps[name] = (await fn()) ?? true; } catch (e) { res.steps[name] = false; res.errors.push(`${name}: ${e.message}`); await shot(`fail-${name}`).catch(() => {}); }
}
const tap = (sel) => ev(`(()=>{const b=document.querySelector(${JSON.stringify(sel)});b.dispatchEvent(new PointerEvent('pointerdown',{pointerId:7,bubbles:true}));b.dispatchEvent(new PointerEvent('pointerup',{pointerId:7,bubbles:true}));})()`);
const click = (sel) => ev(`document.querySelector(${JSON.stringify(sel)}).click()`);
const say = (text) => ev(`(()=>{document.querySelector('#nl-input').value=${JSON.stringify(text)};document.querySelector('#nl-form').requestSubmit();})()`);
const keysSince = async (n) => (await simLog()).filter((e) => e.kind === "key" && e.seq > n).map((e) => e.key);
const lastSeq = async () => { const l = await simLog(); return l.length ? l[l.length - 1].seq : 0; };

await cmd("Runtime.enable"); await cmd("Page.enable"); await cmd("Log.enable");
await cmd("Emulation.setDeviceMetricsOverride", { width: 390, height: 844, deviceScaleFactor: 2, mobile: true });
await cmd("Emulation.setTouchEmulationEnabled", { enabled: true });

await step("pair", async () => {
  await cmd("Page.navigate", { url: `${HUB}/#pair=${SECRET}` });
  await until("pair screen prefilled", () => ev(`!document.querySelector('#pair-screen').hidden && document.querySelector('#pair-code').value`));
  await shot("1-pair");
  await click("#pair-submit");
  await until("remote screen + session open", () => ev(`!document.querySelector('#remote-screen').hidden && rtv.client.status === 'open'`));
  return ev(`rtv.client.welcome.hub_id`);
});
await step("state_header", async () => {
  const s = await sim();
  await until("volume shown", () => ev(`document.querySelector('#st-vol').textContent.includes(${JSON.stringify(String(s.volume))})`));
  return ev(`document.querySelector('#tvstate').textContent + ' | vol ' + document.querySelector('#st-vol').textContent`);
});
await shot("2-remote");
await step("volume_up_key", async () => {
  const before = (await sim()).volume;
  await tap('[data-key="volume_up"]');
  await until("sim volume +1", async () => (await sim()).volume === before + 1);
  return `${before}->${before + 1}`;
});
await step("volume_slider", async () => {
  await ev(`(()=>{const s=document.querySelector('#vol-slider');s.value=18;s.dispatchEvent(new Event('input'));s.dispatchEvent(new Event('change'));})()`);
  await until("sim volume 18", async () => (await sim()).volume === 18);
  return until("outcome Done", () => ev(`document.querySelector('#outcome-status').textContent === 'Done' && document.querySelector('#outcome-status').textContent`));
});
await step("mute_button", async () => {
  await until("mute state known", () => ev(`document.querySelector('#btn-mute') && true`));
  const before = (await sim()).muted;
  await click("#btn-mute");
  await until("sim mute flipped", async () => (await sim()).muted === !before);
  await sleep(300);
  await click("#btn-mute");
  await until("sim mute back", async () => (await sim()).muted === before);
  return true;
});
await step("dpad", async () => {
  const n = await lastSeq();
  for (const k of ["up", "down", "left", "right", "ok"]) { await tap(`.dpad [data-key="${k}"]`); await sleep(120); }
  const ks = await until("5 keys", async () => { const ks = await keysSince(n); return ks.length >= 5 && ks; });
  if (ks.join() !== "KEY_UP,KEY_DOWN,KEY_LEFT,KEY_RIGHT,KEY_ENTER") throw new Error(ks.join());
  return ks.join();
});
await step("apps_grid_launch", async () => {
  await click('[data-tab="apps"]');
  const names = await until("apps from the TV", () => ev(`(()=>{const n=[...document.querySelectorAll('#app-grid button')].map(b=>b.textContent);return n.some(t=>t.includes('Plex'))&&n.join(',')})()`));
  await ev(`[...document.querySelectorAll('#app-grid button')].find(b=>b.textContent.includes('Netflix')).click()`);
  await until("sim foreground Netflix", async () => (await sim()).foreground === "3201907018807");
  await until("header shows Netflix", () => ev(`document.querySelector('#tvstate').textContent.includes('Netflix')`));
  await shot("3-apps");
  return names;
});
await step("inputs", async () => {
  await click('[data-tab="inputs"]');
  const labels = await until("input buttons", () => ev(`[...document.querySelectorAll('#input-grid button')].map(b=>b.textContent).join(',')`));
  await ev(`[...document.querySelectorAll('#input-grid button')].find(b=>b.textContent.includes('Xbox')).click()`);
  await until("sim source HDMI2", async () => (await sim()).source === "HDMI2");
  return labels;
});
await step("nl_tier1", async () => {
  await say("volume 12");
  await until("sim volume 12", async () => (await sim()).volume === 12);
  await until("outcome Done", () => ev(`document.querySelector('#outcome-status').textContent === 'Done'`));
  await until("undo offered", () => ev(`!document.querySelector('#outcome-undo').hidden`));
  return ev(`document.querySelector('#outcome-text').textContent`);
});
await step("nl_tier2", async () => {
  await tap('[data-key="home"]');
  await until("home", async () => (await sim()).foreground === null);
  await say("I feel like watching something on prime, and make the sound 25");
  await until("sim prime + 25", async () => { const s = await sim(); return s.foreground === "3201910019365" && s.volume === 25; }, 12000);
  await until("outcome settled", () => ev(`!['Working…','…',''].includes(document.querySelector('#outcome-status').textContent) && document.querySelector('#outcome-status').textContent`));
  await shot("4-tier2");
  return ev(`document.querySelector('#outcome-text').textContent + ' | ' + document.querySelector('#outcome-status').textContent`);
});
await step("keyboard", async () => {
  await simPost("/_sim/ime", { open: true });
  await click("#btn-kbd");
  await until("kbd sheet open", () => ev(`!document.querySelector('#kbd-sheet').hidden`));
  await until("method shown", () => ev(`document.querySelector('#kbd-method').textContent`));
  await ev(`(()=>{const i=document.querySelector('#kbd-input');i.value='lo-fi beats';i.dispatchEvent(new Event('input'));})()`);
  // Network text (#17): nothing goes while typing; Enter sends the whole text once.
  await sleep(300);
  if ((await sim()).text_field) throw new Error("text went to the TV before submit");
  await shot("5-kbd");
  await click("#kbd-submit");
  await until("submitted on TV", async () => (await sim()).submitted.includes("lo-fi beats"));
  return ev(`document.querySelector('#kbd-method').textContent`);
});
await step("power_off_on", async () => {
  await until("header says on", () => ev(`rtv && document.querySelector('#tvstate').textContent.toLowerCase().includes('on')`));
  await click("#btn-power");
  await until("sim standby", async () => (await sim()).power === "standby", 10000);
  await sleep(500);
  // state is now standby (or unknown): power button turns on, or the sheet asks On/Off
  await click("#btn-power");
  await sleep(200);
  if (await ev(`!document.querySelector('#power-sheet').hidden`)) await click('#power-sheet [data-power="on"]');
  await until("sim on", async () => (await sim()).power === "on", 15000);
  return true;
});
await step("reload_stays_paired", async () => {
  await cmd("Page.reload");
  await until("session reopened", () => ev(`!document.querySelector('#remote-screen').hidden && rtv.client.status === 'open'`));
  await shot("6-reload");
  return true;
});
res.console = logs.filter((l) => /error|EXCEPTION/i.test(l) && !/favicon/i.test(l));
finish(res.errors.length ? 1 : 0);
