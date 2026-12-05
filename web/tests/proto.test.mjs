import { test } from "node:test";
import assert from "node:assert/strict";
import {
  appName, inputsFromCaps, ulid, HubClock, envelope, parseMessage, isTerminal, normalizeState, volumeIsAbsolute, outcomeLabel,
  errorText, isSilentError, parsePairInput, pairFromLocation, extractApps, classifyGesture, ttlFor, describeTool,
  sendsLiveText, textFailureText,
} from "../js/proto.js";

test("ulid is 26 Crockford chars and time-sortable", () => {
  const a = ulid(1000), b = ulid(2000);
  assert.match(a, /^[0-9A-HJKMNP-TV-Z]{26}$/);
  assert.ok(a.slice(0, 10) < b.slice(0, 10));
  assert.notEqual(ulid(5), ulid(5));
});

test("hub clock: offset = hub_ms + rtt/2 - local", () => {
  let t = 10_000;
  const c = new HubClock(() => t);
  assert.equal(c.hubNow(), null);
  c.observe(50_000, 9_900, 10_000); // rtt 100 -> offset 50_000 + 50 - 10_000
  assert.equal(c.hubNow(), 40_050 + 10_000);
  t = 11_000;
  assert.equal(c.hubNow(), 51_050);
  c.seed(1); // seeding never overrides a ping sample
  assert.equal(c.hubNow(), 51_050);
});

test("envelope carries ttl and sent_hub_ms only for commands", () => {
  const c = new HubClock(() => 0); c.seed(500, 0);
  const k = envelope("cmd.key", { key: "ok", action: "tap" }, { ttlMs: ttlFor("cmd.key"), clock: c });
  assert.equal(k.v, 1); assert.equal(k.ttl_ms, 1500); assert.equal(k.sent_hub_ms, 500);
  const p = envelope("ping", {});
  assert.ok(!("ttl_ms" in p) && !("sent_hub_ms" in p));
  const noClock = envelope("cmd.tool", {}, { ttlMs: 5000, clock: new HubClock() });
  assert.ok(!("sent_hub_ms" in noClock), "before the first estimate the hub counts from receipt");
  assert.equal(ttlFor("cmd.tool"), 5000); assert.equal(ttlFor("listen.start"), null);
});

test("parseMessage tolerates junk", () => {
  assert.equal(parseMessage("nope"), null);
  assert.equal(parseMessage("{}"), null);
  assert.deepEqual(parseMessage('{"t":"pong"}').body, {});
  assert.ok(isTerminal("cmd.result") && isTerminal("nl.result") && isTerminal("error") && !isTerminal("nl.route"));
});

test("state fields as {value,source,age_ms} or bare", () => {
  const s = normalizeState({ power: { value: "on", source: "rest", age_ms: 3 }, volume: { value: 20, source: "upnp" }, mute: false, app: null });
  assert.equal(s.power, "on"); assert.equal(s.volume, 20); assert.equal(s.mute, false); assert.equal(s.app, null);
  assert.equal(s.volumeSource, "upnp");
  assert.equal(volumeIsAbsolute(s), true);
  assert.equal(volumeIsAbsolute({ ...s, audio_output: "hdmi_arc" }), false);
  assert.equal(volumeIsAbsolute({ ...s, volume: null }), false);
  assert.equal(volumeIsAbsolute({ ...s, volume: null, volume_mode: "absolute" }), true);
  assert.equal(volumeIsAbsolute({ ...s, volume_mode: "relative" }), false);
  assert.equal(normalizeState({ volume_mode: "relative" }).volume_mode, "relative");
});

test("outcome labels are honest (plan 3.4)", () => {
  assert.equal(outcomeLabel("verified").text, "Done");
  assert.equal(outcomeLabel("sent_unverified").text, "Sent");
  assert.equal(outcomeLabel("sent_unverified").retry, true);
  assert.equal(outcomeLabel("sent_unverified", { toggle: true }).text, "Toggled");
  assert.match(outcomeLabel("cancelled", { reason: "preempted" }).text, /interrupted/);
  for (const s of ["failed", "unsupported", "needs_confirmation"]) assert.ok(outcomeLabel(s).text);
});

test("error text and silent expiry", () => {
  assert.match(errorText({ code: "E_BUSY" }), /Still working/);
  assert.match(errorText({ code: "E_INTERNAL", request_id: "X1" }), /X1/);
  assert.equal(errorText({ code: "E_WHAT" }), "E_WHAT");
  assert.ok(isSilentError("cmd.key", { code: "E_EXPIRED" }));
  assert.ok(!isSilentError("nl.request", { code: "E_EXPIRED" }));
});

test("pairing input: bare code, https link, rtv QR payload", () => {
  assert.deepEqual(parsePairInput("  k7qm-3xpd "), { code: "K7QM-3XPD" });
  assert.deepEqual(parsePairInput("K7QM3XPD"), { code: "K7QM3XPD" });
  assert.deepEqual(parsePairInput("Zm9vYmFyYmF6cXV4MTIzNA"), { secret: "Zm9vYmFyYmF6cXV4MTIzNA" });
  assert.equal(parsePairInput("https://10.0.0.5:8443/#pair=XYZ").secret, "XYZ");
  assert.equal(parsePairInput("https://10.0.0.5:8443/?pair=Q").secret, "Q");
  const r = parsePairInput("rtv://pair?h=hub1&a=10.0.0.5&p=8443&c=abc&s=SECRET");
  assert.deepEqual(r, { secret: "SECRET", address: "10.0.0.5", port: "8443", hub_id: "hub1", cert_sha256: "abc" });
  assert.equal(parsePairInput(""), null);
  assert.equal(parsePairInput("rtv://pair"), null);
  assert.deepEqual(pairFromLocation({ hash: "#pair=K", search: "" }), { secret: "K" });
  assert.equal(pairFromLocation({ hash: "", search: "" }), null);
});

test("apps extracted from several result shapes", () => {
  assert.deepEqual(extractApps({ apps: [{ app_id: "1", name: "Netflix" }] }), [{ app_id: "1", name: "Netflix" }]);
  assert.deepEqual(extractApps({ data: { apps: [{ appId: "2", name: "YT" }] } }), [{ app_id: "2", name: "YT" }]);
  assert.deepEqual(extractApps({ data: ["Plex"] }), [{ app_id: "Plex", name: "Plex" }]);
  assert.equal(extractApps({ status: "verified" }), null);
});

test("swipe pad gestures", () => {
  assert.equal(classifyGesture({ dx: 80, dy: 10, dtMs: 150 }), "right");
  assert.equal(classifyGesture({ dx: -80, dy: 10, dtMs: 150 }), "left");
  assert.equal(classifyGesture({ dx: 5, dy: -90, dtMs: 150 }), "up");
  assert.equal(classifyGesture({ dx: 5, dy: 90, dtMs: 150 }), "down");
  assert.equal(classifyGesture({ dx: 2, dy: 3, dtMs: 120 }), "ok");
  assert.equal(classifyGesture({ dx: 2, dy: 3, dtMs: 900 }), null, "a long press is not a tap");
  assert.equal(classifyGesture({ dx: 3, dy: 2, dtMs: 150, fingers: 2 }), "back");
  assert.equal(classifyGesture({ dx: 20, dy: 0, dtMs: 150 }), null, "dead zone");
});

test("tool descriptions", () => {
  assert.equal(describeTool("set_volume", { level: 20 }), "Volume 20");
  assert.equal(describeTool("launch_app", { app: "Netflix" }), "Open Netflix");
  assert.equal(describeTool("mute", { on: "toggle" }), "Mute toggle");
});

test("app names and inputs from caps", () => {
  assert.equal(appName("111", [{ app_id: "111", name: "YouTube" }]), "YouTube");
  assert.equal(appName("999", []), "999");
  assert.equal(appName(null, []), null);
  assert.deepEqual(inputsFromCaps({ inputs: [{ port: "HDMI1", label: "PlayStation" }] }), [{ port: "HDMI1", label: "PlayStation" }]);
  assert.equal(inputsFromCaps({}).length, 5);
});

test("keyboard: live typing only with the USB keyboard; the TV keyboard gets the text once", () => {
  assert.equal(sendsLiveText("hid_typing"), true);
  assert.equal(sendsLiveText("network_text"), false);   // the TV commits at once (imeDone)
  assert.equal(sendsLiveText(null), false);             // until the hub names the method
  assert.equal(sendsLiveText(undefined), false);
  assert.equal(sendsLiveText("unsupported"), false);
});

test("keyboard: a closed TV keyboard shows the hub's explanation", () => {
  const detail = "The TV keyboard isn't open. Open a search box on the TV first; if one is already open, "
    + "close it and open it again. Apps with their own keyboard, like YouTube and Netflix, can't take phone typing.";
  const body = { status: "failed", channel: "samsung_ws", detail, data: { delivered: false, method: "network_text", ime_open: false } };
  assert.equal(textFailureText(body), detail);
  assert.equal(textFailureText({ status: "failed", detail }), detail);           // secret: the hub drops `data`
  assert.equal(textFailureText({ status: "failed", detail: "not connected", data: { delivered: false } }), "Failed");
  assert.equal(textFailureText({ status: "unsupported", detail: "" }), "Not supported");
  assert.equal(textFailureText({}), "Unknown");
});
