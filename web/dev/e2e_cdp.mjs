// Usage: node web/dev/e2e_cdp.mjs <out_dir> http://127.0.0.1:<port>   (mock hub started with --secret DEMO-1234)
// Minimal CDP driver: headless Chrome against the mock hub, exercising the UI via DOM events.
import { spawn } from "node:child_process";
import fs from "node:fs";
const OUT = process.argv[2], URL_ = process.argv[3];
const chrome = spawn("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
  ["--headless=new", "--remote-debugging-port=19222", `--user-data-dir=${OUT}/profile`, "--window-size=390,844", "--no-first-run", "about:blank"], { stdio: "ignore" });
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let targets;
for (let i = 0; i < 50; i++) { try { targets = await (await fetch("http://127.0.0.1:19222/json")).json(); break; } catch { await sleep(200); } }
const page = targets.find((t) => t.type === "page");
const ws = new WebSocket(page.webSocketDebuggerUrl);
await new Promise((r) => ws.onopen = r);
let seq = 0; const waits = new Map(); const logs = [];
ws.onmessage = (ev) => {
  const m = JSON.parse(ev.data);
  if (m.id && waits.has(m.id)) { waits.get(m.id)(m); waits.delete(m.id); }
  if (m.method === "Runtime.consoleAPICalled") logs.push(`${m.params.type}: ${m.params.args.map((a) => a.value ?? a.description).join(" ")}`);
  if (m.method === "Runtime.exceptionThrown") logs.push(`EXCEPTION: ${JSON.stringify(m.params.exceptionDetails.exception?.description || m.params.exceptionDetails.text)}`);
};
const cmd = (method, params = {}) => new Promise((r) => { const id = ++seq; waits.set(id, r); ws.send(JSON.stringify({ id, method, params })); });
const ev = async (expr) => { const r = await cmd("Runtime.evaluate", { expression: expr, awaitPromise: true, returnByValue: true }); return r.result?.result?.value ?? r.result?.exceptionDetails?.exception?.description; };
const shot = async (name) => { const r = await cmd("Page.captureScreenshot", { format: "png" }); fs.writeFileSync(`${OUT}/${name}.png`, Buffer.from(r.result.data, "base64")); };
await cmd("Runtime.enable"); await cmd("Page.enable");
await cmd("Emulation.setDeviceMetricsOverride", { width: 390, height: 844, deviceScaleFactor: 2, mobile: true });
await cmd("Emulation.setTouchEmulationEnabled", { enabled: true });
await cmd("Page.navigate", { url: `${URL_}/#pair=DEMO-1234` });
await sleep(1200);
await shot("1-pair");
const res = {};
res.pairVisible = await ev(`!document.querySelector('#pair-screen').hidden`);
res.prefilled = await ev(`document.querySelector('#pair-code').value`);
await ev(`document.querySelector('#pair-submit').click()`);
await sleep(1200);
res.remoteVisible = await ev(`!document.querySelector('#remote-screen').hidden`);
res.status = await ev(`rtv.client.status`);
res.tvstate = await ev(`document.querySelector('#tvstate').textContent`);
res.sliderShown = await ev(`!document.querySelector('#vol-slider').hidden`);
await shot("2-remote");
// key tap via pointer events
await ev(`(()=>{const b=document.querySelector('[data-key="volume_up"]');b.dispatchEvent(new PointerEvent('pointerdown',{pointerId:1,bubbles:true}));b.dispatchEvent(new PointerEvent('pointerup',{pointerId:1,bubbles:true}));})()`);
await sleep(400);
res.volAfterTap = await ev(`document.querySelector('#st-vol').textContent`);
// hold volume_down 1 s
await ev(`(()=>{const b=document.querySelector('[data-key="volume_down"]');b.dispatchEvent(new PointerEvent('pointerdown',{pointerId:2,bubbles:true}));setTimeout(()=>b.dispatchEvent(new PointerEvent('pointerup',{pointerId:2,bubbles:true})),1000);})()`);
await sleep(1400);
const log = await (await fetch(`${URL_}/v1/_log`)).json();
res.holdActions = log.filter((m) => m.t === "cmd.key" && m.body.key === "volume_down").map((m) => m.body.action).join(",");
// typed NL
await ev(`(()=>{document.querySelector('#nl-input').value='volume 20';document.querySelector('#nl-form').requestSubmit();})()`);
await sleep(600);
res.outcome = await ev(`document.querySelector('#outcome-text').textContent + ' | ' + document.querySelector('#outcome-status').textContent`);
res.undoShown = await ev(`!document.querySelector('#outcome-undo').hidden`);
await shot("3-nl");
// confirm flow
await ev(`(()=>{document.querySelector('#nl-input').value='turn on game mode';document.querySelector('#nl-form').requestSubmit();})()`);
await sleep(900);
res.promptShown = await ev(`!document.querySelector('#prompt-sheet').hidden && document.querySelector('#prompt-text').textContent`);
await shot("4-prompt");
await ev(`document.querySelectorAll('#prompt-options button')[1].click()`);
await sleep(500);
res.afterConfirm = await ev(`document.querySelector('#outcome-status').textContent + ' steps=' + document.querySelectorAll('#outcome-steps li').length`);
// apps tab
await ev(`document.querySelector('[data-tab=apps]').click()`);
await sleep(200);
res.apps = await ev(`[...document.querySelectorAll('#app-grid button')].map(b=>b.textContent).join(',')`);
await ev(`document.querySelector('#app-grid button').click()`);
await sleep(500);
res.afterLaunch = await ev(`document.querySelector('#st-app').textContent + ' | ' + document.querySelector('#outcome-status').textContent`);
await shot("5-apps");
// inputs tab from caps
await ev(`document.querySelector('[data-tab=inputs]').click()`);
res.inputs = await ev(`[...document.querySelectorAll('#input-grid button')].map(b=>b.textContent).join(',')`);
// swipe pad via touch emulation
await ev(`document.querySelector('[data-tab=swipe]').click()`);
await sleep(200);
const r = JSON.parse(await ev(`JSON.stringify(document.querySelector('#pad').getBoundingClientRect())`));
const cx = r.x + r.width / 2, cy = r.y + r.height / 2;
await cmd("Input.dispatchTouchEvent", { type: "touchStart", touchPoints: [{ x: cx, y: cy }] });
for (let i = 1; i <= 5; i++) await cmd("Input.dispatchTouchEvent", { type: "touchMove", touchPoints: [{ x: cx + i * 20, y: cy }] });
await cmd("Input.dispatchTouchEvent", { type: "touchEnd", touchPoints: [] });
await sleep(150);
await cmd("Input.dispatchTouchEvent", { type: "touchStart", touchPoints: [{ x: cx, y: cy }] });
await cmd("Input.dispatchTouchEvent", { type: "touchEnd", touchPoints: [] });
await sleep(400);
const log2 = await (await fetch(`${URL_}/v1/_log`)).json();
res.padKeys = log2.filter((m) => m.t === "cmd.key" && m.body.action === "tap").slice(-2).map((m) => m.body.key).join(",");
await shot("6-swipe");
// keyboard
await ev(`document.querySelector('#btn-kbd').click()`);
await sleep(400);
res.kbdMethod = await ev(`document.querySelector('#kbd-method').textContent`);
await ev(`(()=>{const i=document.querySelector('#kbd-input');i.value='lo-fi beats';i.dispatchEvent(new Event('input'));})()`);
await sleep(400);
await shot("7-kbd");
await ev(`document.querySelector('#kbd-submit').click()`);
await sleep(400);
const log3 = await (await fetch(`${URL_}/v1/_log`)).json();
res.textMsgs = log3.filter((m) => m.t === "cmd.text").map((m) => `${m.body.rev}:${m.body.text}:${m.body.submit}`).join(" ");
res.kbdClosed = await ev(`document.querySelector('#kbd-sheet').hidden`);
// flow keyboard with prefill
await ev(`(()=>{document.querySelector('#nl-input').value='search youtube';document.querySelector('#nl-form').requestSubmit();})()`);
await sleep(600);
res.flowKbd = await ev(`!document.querySelector('#kbd-sheet').hidden && document.querySelector('#kbd-input').value`);
await ev(`document.querySelector('#kbd-close').click()`);
// undo is sent as nl text
await ev(`(()=>{document.querySelector('#nl-input').value='volume 30';document.querySelector('#nl-form').requestSubmit();})()`);
await sleep(500);
await ev(`document.querySelector('#outcome-undo').click()`);
await sleep(500);
res.undoOutcome = await ev(`document.querySelector('#outcome-text').textContent`);
// reload: stays paired
await cmd("Page.reload"); await sleep(1200);
res.afterReload = await ev(`rtv.client.status + ' remote=' + !document.querySelector('#remote-screen').hidden`);
await shot("8-reload");
res.logs = logs.filter((l) => /error|EXCEPTION/i.test(l));
console.log(JSON.stringify(res, null, 1));
ws.close(); chrome.kill();
process.exit(0);
