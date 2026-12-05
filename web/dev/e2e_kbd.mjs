// Usage: node web/dev/e2e_kbd.mjs <out_dir> http://127.0.0.1:<port>   (mock hub started with --secret DEMO-1234)
// Keyboard to the TV in headless Chrome against the mock hub, which acts like the 2020 TU7000: the
// TV keyboard (network_text) commits text at once and closes. Checks that the web remote sends that
// text once, when the user finishes, shows the hub's "TV keyboard isn't open" detail and keeps the
// text, and still types live with the USB keyboard (hid_typing). Exits 1 on any failed check.
import { spawn } from "node:child_process";
import fs from "node:fs";
const OUT = process.argv[2], URL_ = process.argv[3];
fs.mkdirSync(OUT, { recursive: true });
const chrome = spawn("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
  ["--headless=new", "--remote-debugging-port=19223", `--user-data-dir=${OUT}/profile`, "--window-size=390,844", "--no-first-run", "about:blank"], { stdio: "ignore" });
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
let targets;
for (let i = 0; i < 50; i++) { try { targets = await (await fetch("http://127.0.0.1:19223/json")).json(); break; } catch { await sleep(200); } }
const page = targets.find((t) => t.type === "page");
const ws = new WebSocket(page.webSocketDebuggerUrl);
await new Promise((r) => ws.onopen = r);
let seq = 0; const waits = new Map(); const logs = [];
ws.onmessage = (ev) => {
  const m = JSON.parse(ev.data);
  if (m.id && waits.has(m.id)) { waits.get(m.id)(m); waits.delete(m.id); }
  if (m.method === "Runtime.exceptionThrown") logs.push(`EXCEPTION: ${JSON.stringify(m.params.exceptionDetails.exception?.description || m.params.exceptionDetails.text)}`);
};
const cmd = (method, params = {}) => new Promise((r) => { const id = ++seq; waits.set(id, r); ws.send(JSON.stringify({ id, method, params })); });
const ev = async (expr) => { const r = await cmd("Runtime.evaluate", { expression: expr, awaitPromise: true, returnByValue: true }); return r.result?.result?.value ?? r.result?.exceptionDetails?.exception?.description; };
const shot = async (name) => { const r = await cmd("Page.captureScreenshot", { format: "png" }); fs.writeFileSync(`${OUT}/${name}.png`, Buffer.from(r.result.data, "base64")); };
const texts = async () => (await (await fetch(`${URL_}/v1/_log`)).json()).filter((m) => m.t === "cmd.text").map((m) => `${m.body.text}|${m.body.submit}`);
const ime = (open) => fetch(`${URL_}/v1/_ime`, { method: "POST", body: JSON.stringify({ open }) });
const type = async (s) => { for (let i = 1; i <= s.length; i++) { await ev(`(()=>{const e=document.querySelector('#kbd-input');e.value=${JSON.stringify(s.slice(0, i))};e.dispatchEvent(new Event('input'));})()`); await sleep(90); } };
const q = (sel, what) => ev(`(()=>{const e=document.querySelector('${sel}');return ${what};})()`);
const results = []; let failed = 0;
const check = (name, got, want) => { const ok = JSON.stringify(got) === JSON.stringify(want); if (!ok) failed++; results.push(`${ok ? "ok  " : "FAIL"} ${name}: ${JSON.stringify(got)}${ok ? "" : ` (want ${JSON.stringify(want)})`}`); };

await cmd("Runtime.enable"); await cmd("Page.enable");
await cmd("Emulation.setDeviceMetricsOverride", { width: 390, height: 844, deviceScaleFactor: 2, mobile: true });
await cmd("Page.navigate", { url: `${URL_}/#pair=DEMO-1234` });
await sleep(1200);
await ev(`document.querySelector('#pair-submit').click()`);
await sleep(1200);
check("connected", await ev(`rtv.client.status`), "open");

// 1. TV keyboard: nothing while typing, the whole text once on Enter
await ev(`document.querySelector('#btn-kbd').click()`);
await sleep(400);
check("method line says when it goes", await q("#kbd-method", "e.textContent.includes('when you tap Enter')"), true);
check("placeholder", await q("#kbd-input", "e.placeholder"), "Type here, then tap Enter");
await type("lo-fi beats");
await sleep(300);
check("nothing sent while typing", await texts(), []);
await shot("1-typed");
await ev(`document.querySelector('#kbd-submit').click()`);
await sleep(500);
check("one send on Enter", await texts(), ["lo-fi beats|true"]);
check("sheet closed", await q("#kbd-sheet", "e.hidden"), true);
check("no 'TV closed its keyboard' toast for our own text", await q("#toast", "e.hidden || !e.textContent.includes('closed its keyboard')"), true);

// 2. TV keyboard not open: the hub's detail, the sheet and the text stay; Enter again after fixing it
await ev(`document.querySelector('#btn-kbd').click()`);
await sleep(400);
await ime(false);
await type("news");
await ev(`document.querySelector('#kbd-submit').click()`);
await sleep(500);
check("detail shown", await q("#kbd-status", "e.textContent.startsWith(\"The TV keyboard isn't open\")"), true);
check("sheet stays open", await q("#kbd-sheet", "!e.hidden"), true);
check("text kept", await q("#kbd-input", "e.value"), "news");
await shot("2-keyboard-closed");
await ime(true);
await ev(`document.querySelector('#kbd-submit').click()`);
await sleep(500);
check("retry sends", (await texts()).slice(1), ["news|true", "news|true"]);
check("sheet closed after retry", await q("#kbd-sheet", "e.hidden"), true);

// 3. Done also sends the text once (without Enter); closing with the scrim sends nothing
await ev(`document.querySelector('#btn-kbd').click()`);
await sleep(400);
await type("abc");
await ev(`document.querySelector('#kbd-close').click()`);
await sleep(500);
check("Done sends once", (await texts()).slice(3), ["abc|false"]);
await ev(`document.querySelector('#btn-kbd').click()`);
await sleep(400);
await type("dismissed");
await ev(`document.querySelector('#scrim').click()`);
await sleep(400);
check("scrim sends nothing", (await texts()).length, 4);

// 4. USB keyboard (gadget): live revisions while typing, as before
await ev(`document.querySelector('#btn-kbd').click()`);
await sleep(400);
await ev(`document.querySelector('[data-method="hid_typing"]').click()`);
await sleep(400);
check("placeholder live", await q("#kbd-input", "e.placeholder"), "Text appears on the TV as you type");
await type("hi");
await sleep(300);
check("live revisions", (await texts()).slice(4), ["h|false", "hi|false"]);
await ev(`document.querySelector('#kbd-submit').click()`);
await sleep(400);
check("Enter after live typing", (await texts()).slice(6), ["hi|true"]);

check("no page errors", logs, []);
console.log(results.join("\n"));
ws.close(); chrome.kill();
process.exit(failed ? 1 : 0);
