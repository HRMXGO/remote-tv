// Engine tests: the Python contract tests (hub/tests/test_exec_server.py)
// re-expressed against a fake HAL and a fake clock, plus the 5.10 remote rules.
#include <ArduinoJson.h>
#include <unity.h>

#include <cstring>
#include <deque>
#include <map>
#include <string>
#include <vector>

#include "golden.h"
#include "rtv/engine.h"
#include "rtv/keystore.h"

using namespace rtv;

namespace {

struct FakeHal : Hal {
  Caps c;
  std::string usb = "configured";
  bool hid_timeout = false;
  int fail_after = -1;  // fail hid writes after N successful ones
  int writes = 0;
  std::vector<std::pair<std::string, std::string>> hid;  // (iface, hex)
  std::vector<std::vector<uint32_t>> ir;
  bool ir_fail = false;
  int ir_polls_until_done = 2;
  int ir_polls = 0;
  int wol_sent = 0;
  std::vector<std::string> cec_log;
  int claim_la = 4;

  FakeHal() {
    c.kbd = c.mouse = c.consumer = c.cec = c.ir_tx = c.wol = true;
  }
  const char* backend_name() const override { return "fake"; }
  Caps caps() const override { return c; }
  std::string usb_state() override { return usb; }
  Err hid_write(Iface i, const uint8_t* p, size_t n, std::string& msg) override {
    if (usb != "configured") {
      msg = "udc state " + usb;
      return E_USB_DOWN;
    }
    if (hid_timeout) return E_USB_TIMEOUT;
    if (fail_after >= 0 && writes >= fail_after) {
      msg = "unplugged";
      return E_USB_DOWN;
    }
    ++writes;
    hid.push_back({iface_name(i), to_hex(p, n)});
    return nullptr;
  }
  Err ir_start(uint32_t carrier, uint32_t duty, const std::vector<uint32_t>& us, std::string& msg) override {
    ir.push_back(us);
    ir_polls = 0;
    return nullptr;
  }
  bool ir_poll(Err& r, std::string& msg) override {
    if (++ir_polls < ir_polls_until_done) return false;
    r = ir_fail ? E_IR : nullptr;
    return true;
  }
  Err wol_send(const uint8_t mac[6], std::string& msg) override {
    ++wol_sent;
    return nullptr;
  }
  Err cec_claim(const std::string& osd, int& la, std::string& pa, std::string& msg) override {
    la = claim_la;
    pa = "1.0.0.0";
    return nullptr;
  }
  Err cec_tx(bool unreg, int to, int opcode, const std::vector<uint8_t>& params, int reply_opcode, int timeout_ms,
             JsonDocument& reply, std::string& msg) override {
    cec_log.push_back(std::string(unreg ? "U" : "R") + std::to_string(to) + ":" + std::to_string(opcode));
    if (to == 5) return E_CEC_NACK;
    if (reply_opcode == 0x90) {
      reply["from"] = 0;
      reply["opcode"] = 0x90;
      reply["params"].to<JsonArray>().add(0);
    }
    return nullptr;
  }
  void fire(const char* kind, const char* ev, const std::string& d) {
    if (sink_) sink_(kind, ev, d);
  }
};

struct Rig {
  FakeHal hal;
  uint64_t now = 1000000;
  std::map<int, std::deque<std::string>> out;
  std::unique_ptr<Engine> eng;
  std::map<int, int64_t> seq;
  KeyStore keys;
  bool use_keys = false;

  explicit Rig(EngineConfig cfg = EngineConfig{}, bool auth = false) {
    if (auth) {
      uint8_t k[32];
      for (int i = 0; i < 32; ++i) k[i] = uint8_t(i);
      std::string err;
      keys.add("p1", k, err);
      cfg.keys = &keys;
    }
    cfg.trace = true;
    eng.reset(new Engine(
        hal, cfg, [this] { return now; }, [this](int c, const std::string& j) { out[c].push_back(j); }));
  }
  void advance(uint64_t ms) {
    // Step in 1 ms increments so timers fire like they would in the real loop.
    for (uint64_t i = 0; i < ms; ++i) {
      now += 1000;
      eng->poll();
    }
  }
  void send(int conn, const std::string& op, const std::string& a = "{}", int ttl = -1, const char* id = nullptr) {
    int64_t s = ++seq[conn];
    std::string f = "{\"k\":\"req\",\"id\":\"" + (id ? std::string(id) : op + std::to_string(s)) +
                    "\",\"seq\":" + std::to_string(s) + ",\"op\":\"" + op + "\",\"a\":" + a;
    if (ttl > 0) f += ",\"ttl_ms\":" + std::to_string(ttl);
    f += "}";
    eng->on_frame(conn, f);
  }
  void raw(int conn, const std::string& f) { eng->on_frame(conn, f); }
  void connect(int conn, bool do_hello = true) {
    eng->on_connect(conn);
    if (do_hello) {
      send(conn, "hello", "{\"proto\":[1],\"nonce\":\"abc\"}");
      take(conn);
    }
  }
  // Pop the next frame for conn (fails the test if none).
  JsonDocument take(int conn) {
    JsonDocument d;
    TEST_ASSERT_FALSE_MESSAGE(out[conn].empty(), "expected a frame");
    deserializeJson(d, out[conn].front());
    out[conn].pop_front();
    return d;
  }
  // Wait (advancing time) for the reply with this id.
  JsonDocument wait_reply(int conn, const std::string& id, int max_ms = 10000) {
    for (int i = 0; i <= max_ms; ++i) {
      for (auto it = out[conn].begin(); it != out[conn].end(); ++it) {
        JsonDocument d;
        deserializeJson(d, *it);
        if (d["k"] == "res" && d["id"].as<std::string>() == id) {
          out[conn].erase(it);
          return d;
        }
      }
      advance(1);
    }
    TEST_FAIL_MESSAGE(("no reply for " + id).c_str());
    return JsonDocument();
  }
  std::vector<std::string> hid_of(const char* iface) {
    std::vector<std::string> v;
    for (auto& h : hal.hid)
      if (h.first == iface) v.push_back(h.second);
    return v;
  }
};

std::string err_of(JsonDocument& d) { return d["err"].isNull() ? "" : d["err"].as<std::string>(); }

}  // namespace

void test_engine_protocol_violations() {
  Rig r;
  r.eng->on_connect(1);
  r.raw(1, "{\"k\":\"req\",\"id\":\"a\",\"seq\":1,\"op\":\"status.get\",\"a\":{}}");
  auto f = r.take(1);
  TEST_ASSERT_EQUAL_STRING("E_PROTO", f["err"]);  // hello must be first
  r.raw(1, "{\"k\":\"req\",\"id\":\"b\",\"seq\":2,\"op\":\"hello\",\"a\":{\"proto\":[9]}}");
  f = r.take(1);
  TEST_ASSERT_EQUAL_STRING("E_PROTO", f["err"]);
  r.raw(1, "{\"k\":\"req\",\"id\":\"c\",\"seq\":3,\"op\":\"hello\",\"a\":{\"proto\":[1]}}");
  f = r.take(1);
  TEST_ASSERT_TRUE(f["ok"].as<bool>());
  TEST_ASSERT_EQUAL(1, f["r"]["proto"].as<int>());
  TEST_ASSERT_EQUAL(64, f["r"]["limits"]["max_seq"].as<int>());
  TEST_ASSERT_TRUE(f["r"]["caps"]["kbd"].as<bool>());
  r.raw(1, "{\"k\":\"req\",\"id\":\"d\",\"seq\":3,\"op\":\"heartbeat\",\"a\":{}}");
  f = r.take(1);
  TEST_ASSERT_EQUAL_STRING("E_SEQ", f["err"]);
  TEST_ASSERT_EQUAL_STRING("d", f["id"]);
  r.raw(1, "{\"k\":\"req\",\"id\":\"e\",\"seq\":4,\"op\":\"nope\",\"a\":{}}");
  TEST_ASSERT_EQUAL_STRING("E_UNSUPPORTED", r.take(1)["err"]);
  r.raw(1, "{\"k\":\"req\",\"id\":\"f\",\"seq\":5,\"op\":\"hid.key\",\"a\":{\"usage\":999}}");
  f = r.take(1);
  TEST_ASSERT_EQUAL_STRING("E_BAD_ARG", f["err"]);
  TEST_ASSERT_FALSE(f["rx_us"].isNull());
  TEST_ASSERT_FALSE(f["done_us"].isNull());
  r.raw(1, "{\"k\":\"req\",\"id\":7,\"seq\":6,\"op\":\"heartbeat\",\"ttl_ms\":0}");
  f = r.take(1);
  TEST_ASSERT_EQUAL_STRING("E_BAD_ARG", f["err"]);
  TEST_ASSERT_EQUAL(7, f["id"].as<int>());  // numeric ids echo back as numbers
  r.raw(1, "{\"k\":\"req\",\"id\":\"g\",\"seq\":7,\"op\":\"heartbeat\",\"a\":5}");
  TEST_ASSERT_EQUAL_STRING("E_BAD_ARG", r.take(1)["err"]);
  r.raw(1, "{\"k\":\"req\",\"id\":\"h\",\"seq\":true,\"op\":\"heartbeat\"}");
  TEST_ASSERT_EQUAL_STRING("E_SEQ", r.take(1)["err"]);
  r.raw(1, "{\"k\":\"res\",\"id\":\"i\",\"seq\":8,\"op\":\"heartbeat\"}");
  TEST_ASSERT_EQUAL_STRING("E_PROTO", r.take(1)["err"]);
  r.raw(1, "{\"k\":\"req\",\"id\":\"j\",\"seq\":9,\"op\":\"heartbeat\",\"a\":null}");
  TEST_ASSERT_TRUE(r.take(1)["ok"].as<bool>());
  TEST_ASSERT_FALSE(r.eng->wants_close(1));
  r.raw(1, "[1,2]");
  TEST_ASSERT_EQUAL_STRING("E_PROTO", r.take(1)["err"]);
  TEST_ASSERT_TRUE(r.eng->wants_close(1));
}

void test_engine_tap_timing_and_usb_down() {
  Rig r;
  r.connect(1);
  r.send(1, "hid.key", "{\"iface\":\"kbd\",\"usage\":82,\"action\":\"tap\"}", -1, "t1");
  TEST_ASSERT_EQUAL(1, (int)r.hal.hid.size());  // press written at once
  r.advance(29);
  TEST_ASSERT_EQUAL(1, (int)r.hal.hid.size());
  r.advance(1);
  TEST_ASSERT_EQUAL(2, (int)r.hal.hid.size());  // release after 30 ms
  auto f = r.wait_reply(1, "t1");
  TEST_ASSERT_TRUE(f["ok"].as<bool>());
  auto k = r.hid_of("kbd");
  TEST_ASSERT_EQUAL_STRING("0000520000000000", k[0].c_str());
  TEST_ASSERT_EQUAL_STRING("0000000000000000", k[1].c_str());
  r.hal.usb = "suspended";
  r.send(1, "hid.key", "{\"iface\":\"consumer\",\"usage\":233}", -1, "t2");
  f = r.wait_reply(1, "t2");
  TEST_ASSERT_EQUAL_STRING("E_USB_DOWN", f["err"]);
  TEST_ASSERT_TRUE(not_delivered("E_USB_DOWN"));
  TEST_ASSERT_FALSE(not_delivered("E_USB_TIMEOUT"));
  r.hal.usb = "configured";
  r.hal.hid_timeout = true;
  r.send(1, "hid.key", "{\"usage\":40}", -1, "t3");
  TEST_ASSERT_EQUAL_STRING("E_USB_TIMEOUT", r.wait_reply(1, "t3")["err"]);
}

void test_engine_key_pacing() {
  EngineConfig cfg;
  cfg.limits.max_key_hz = 10;  // 100 ms between presses
  Rig r(cfg);
  r.connect(1);
  r.send(1, "hid.seq", "{\"keys\":[[0,4],[0,5],[0,6]]}", -1, "s");
  auto f = r.wait_reply(1, "s");
  TEST_ASSERT_EQUAL(3, f["r"]["sent"].as<int>());
  // presses at t0, t0+100, t0+200 -> reply after ~230 ms; check via trace timestamps
  r.send(1, "sys.trace", "{}", -1, "tr");
  auto t = r.wait_reply(1, "tr");
  JsonArray h = t["r"]["hid"];
  TEST_ASSERT_EQUAL(6, (int)h.size());
  uint64_t p0 = h[0]["t_us"], p1 = h[2]["t_us"], p2 = h[4]["t_us"];
  TEST_ASSERT_TRUE(p1 - p0 >= 100000);
  TEST_ASSERT_TRUE(p2 - p1 >= 100000);
  TEST_ASSERT_TRUE(p2 - p1 <= 102000);
}

void test_engine_ttl_expiry_and_busy() {
  EngineConfig cfg;
  cfg.limits.max_key_hz = 1000;
  Rig r(cfg);
  r.connect(1);
  r.send(1, "hid.seq", "{\"keys\":[[0,4],[0,5],[0,6]],\"interval_ms\":150}", -1, "slow");
  r.advance(20);
  r.send(1, "hid.key", "{\"usage\":82}", 50, "exp");
  auto e = r.wait_reply(1, "exp");
  TEST_ASSERT_EQUAL_STRING("E_EXPIRED", e["err"]);
  TEST_ASSERT_EQUAL(3, r.wait_reply(1, "slow")["r"]["sent"].as<int>());
  r.send(1, "hid.seq", "{\"keys\":[[0,4],[0,5]],\"interval_ms\":300}", -1, "slow2");
  r.advance(20);
  for (int i = 0; i < 40; ++i) r.send(1, "hid.key", "{\"usage\":4}", 5000, ("q" + std::to_string(i)).c_str());
  int busy = 0, ok = 0;
  for (int i = 0; i < 40; ++i) {
    auto f = r.wait_reply(1, "q" + std::to_string(i));
    if (err_of(f) == "E_BUSY") ++busy;
    else if (f["ok"].as<bool>()) ++ok;
  }
  TEST_ASSERT_EQUAL(8, busy);
  TEST_ASSERT_EQUAL(32, ok);
  TEST_ASSERT_TRUE(r.wait_reply(1, "slow2")["ok"].as<bool>());
}

void test_engine_long_press_cap_and_release() {
  EngineConfig cfg;
  cfg.limits.max_hold_ms = 2000;
  Rig r(cfg);
  r.connect(1);
  r.send(1, "hid.key", "{\"usage\":62,\"action\":\"down\",\"hold_ms\":9000}", -1, "a");
  TEST_ASSERT_EQUAL_STRING("E_RATE", r.wait_reply(1, "a")["err"]);
  r.send(1, "hid.key", "{\"usage\":62,\"action\":\"down\",\"hold_ms\":100}", -1, "b");
  TEST_ASSERT_TRUE(r.wait_reply(1, "b")["ok"].as<bool>());
  TEST_ASSERT_EQUAL_STRING("00003e0000000000", r.hid_of("kbd").back().c_str());
  TEST_ASSERT_EQUAL(1, (int)r.eng->held_keys());
  r.advance(50);
  r.send(1, "heartbeat");
  r.advance(60);
  TEST_ASSERT_EQUAL_STRING("0000000000000000", r.hid_of("kbd").back().c_str());
  TEST_ASSERT_EQUAL(0, (int)r.eng->held_keys());
  // released on disconnect
  r.send(1, "hid.key", "{\"usage\":62,\"action\":\"down\",\"hold_ms\":1500}", -1, "c");
  r.wait_reply(1, "c");
  TEST_ASSERT_EQUAL_STRING("00003e0000000000", r.hid_of("kbd").back().c_str());
  r.eng->on_disconnect(1);
  TEST_ASSERT_EQUAL_STRING("0000000000000000", r.hid_of("kbd").back().c_str());
  // up releases immediately
  r.connect(2);
  r.send(2, "hid.key", "{\"usage\":62,\"action\":\"down\",\"hold_ms\":1500}", -1, "d");
  r.wait_reply(2, "d");
  r.send(2, "hid.key", "{\"usage\":62,\"action\":\"up\"}", -1, "u");
  TEST_ASSERT_TRUE(r.wait_reply(2, "u")["ok"].as<bool>());
  TEST_ASSERT_EQUAL_STRING("0000000000000000", r.hid_of("kbd").back().c_str());
  TEST_ASSERT_EQUAL(0, (int)r.eng->held_keys());
}

void test_engine_remote_silence_rules() {
  Rig r;
  r.connect(1);
  r.send(1, "hid.key", "{\"usage\":62,\"action\":\"down\",\"hold_ms\":3000}", -1, "d");
  r.wait_reply(1, "d");
  // heartbeats every 200 ms keep the key down
  for (int i = 0; i < 5; ++i) {
    r.advance(200);
    r.send(1, "heartbeat");
  }
  TEST_ASSERT_EQUAL(1, (int)r.eng->held_keys());
  r.advance(499);
  TEST_ASSERT_EQUAL(1, (int)r.eng->held_keys());
  r.advance(2);
  TEST_ASSERT_EQUAL(0, (int)r.eng->held_keys());  // 500 ms silence -> released
  TEST_ASSERT_EQUAL_STRING("0000000000000000", r.hid_of("kbd").back().c_str());
  // 2 s silence drops queued requests
  r.send(1, "hid.seq", "{\"keys\":[[0,4],[0,5]],\"interval_ms\":2000}", 10000, "slow");
  r.send(1, "hid.key", "{\"usage\":4}", 10000, "queued");
  r.advance(2100);
  auto q = r.wait_reply(1, "queued", 0);
  TEST_ASSERT_EQUAL_STRING("E_EXPIRED", q["err"]);
  TEST_ASSERT_EQUAL(2, r.wait_reply(1, "slow")["r"]["sent"].as<int>());
  // a connection that never says hello is closed after 5 s
  r.eng->on_connect(9);
  r.advance(5001);
  TEST_ASSERT_TRUE(r.eng->wants_close(9));
}

void test_engine_flush() {
  Rig r;
  r.connect(1);
  r.send(1, "hid.seq", "{\"keys\":[[0,4],[0,5]],\"interval_ms\":200}", -1, "slow");
  r.advance(20);
  for (int i = 0; i < 3; ++i) r.send(1, "hid.key", "{\"usage\":4}", 5000, ("q" + std::to_string(i)).c_str());
  r.send(1, "flush", "{}", -1, "fl");
  auto f = r.wait_reply(1, "fl");
  TEST_ASSERT_EQUAL(3, f["r"]["dropped"].as<int>());
  for (int i = 0; i < 3; ++i) TEST_ASSERT_EQUAL_STRING("E_EXPIRED", r.wait_reply(1, "q" + std::to_string(i))["err"]);
  TEST_ASSERT_TRUE(r.wait_reply(1, "slow")["ok"].as<bool>());
}

void test_engine_mouse_click() {
  Rig r;
  r.connect(1);
  r.send(1, "hid.mouse", "{\"dx\":200,\"dy\":0,\"buttons\":1}", -1, "m");
  TEST_ASSERT_TRUE(r.wait_reply(1, "m")["ok"].as<bool>());
  auto m = r.hid_of("mouse");
  TEST_ASSERT_EQUAL(3, (int)m.size());
  TEST_ASSERT_EQUAL_STRING("017f0000", m[0].c_str());
  TEST_ASSERT_EQUAL_STRING("01490000", m[1].c_str());
  TEST_ASSERT_EQUAL_STRING("00000000", m[2].c_str());
  r.hal.c.mouse = false;
  r.send(1, "hid.mouse", "{\"dx\":1}", -1, "m2");
  TEST_ASSERT_EQUAL_STRING("E_UNSUPPORTED", r.wait_reply(1, "m2")["err"]);
}

void test_engine_cec_rules() {
  Rig r;
  r.connect(1);
  r.send(1, "cec.tx", "{\"to\":0,\"opcode\":4}", -1, "a");
  TEST_ASSERT_EQUAL_STRING("E_CEC_UNCONFIGURED", r.wait_reply(1, "a")["err"]);
  r.send(1, "cec.tx", "{\"to\":15,\"opcode\":54}", -1, "b");
  TEST_ASSERT_EQUAL_STRING("E_BAD_ARG", r.wait_reply(1, "b")["err"]);
  // claim fails to get an address: only the wake message goes out, unregistered
  r.hal.claim_la = -1;
  r.send(1, "cec.claim", "{\"type\":\"playback\",\"osd_name\":\"Remote TV\"}", -1, "c");
  auto c = r.wait_reply(1, "c");
  TEST_ASSERT_TRUE(c["ok"].as<bool>());
  TEST_ASSERT_TRUE(c["r"]["la"].isNull());
  r.send(1, "cec.tx", "{\"to\":0,\"opcode\":143}", -1, "d");
  TEST_ASSERT_EQUAL_STRING("E_CEC_UNCONFIGURED", r.wait_reply(1, "d")["err"]);
  r.send(1, "cec.tx", "{\"to\":0,\"opcode\":4}", -1, "e");
  TEST_ASSERT_TRUE(r.wait_reply(1, "e")["ok"].as<bool>());
  TEST_ASSERT_EQUAL_STRING("U0:4", r.hal.cec_log.back().c_str());
  // with an address
  r.hal.claim_la = 4;
  r.send(1, "cec.claim", "{}", -1, "f");
  TEST_ASSERT_EQUAL(4, r.wait_reply(1, "f")["r"]["la"].as<int>());
  r.send(1, "cec.tx", "{\"to\":15,\"opcode\":130,\"params\":[16,0]}", -1, "g");
  TEST_ASSERT_EQUAL_STRING("E_BAD_ARG", r.wait_reply(1, "g")["err"]);  // never Active Source
  r.send(1, "cec.tx", "{\"to\":5,\"opcode\":143}", -1, "h");
  TEST_ASSERT_EQUAL_STRING("E_CEC_NACK", r.wait_reply(1, "h")["err"]);
  r.send(1, "cec.tx", "{\"to\":0,\"opcode\":143,\"reply_opcode\":144}", -1, "i");
  auto i = r.wait_reply(1, "i");
  TEST_ASSERT_EQUAL(144, i["r"]["reply"]["opcode"].as<int>());
  r.send(1, "cec.tx", "{\"to\":0,\"opcode\":143,\"params\":[1,2,3,4,5,6,7,8,9,10,11,12,13,14,15]}", -1, "j");
  TEST_ASSERT_EQUAL_STRING("E_BAD_ARG", r.wait_reply(1, "j")["err"]);
  // the gadget build: cec capability off
  r.hal.c.cec = false;
  r.send(1, "cec.tx", "{\"to\":0,\"opcode\":4}", -1, "k");
  TEST_ASSERT_EQUAL_STRING("E_UNSUPPORTED", r.wait_reply(1, "k")["err"]);
}

void test_engine_ir() {
  Rig r;
  r.connect(1);
  r.send(1, "ir.tx", "{\"proto\":\"samsung32\",\"code\":\"0xE0E09966\",\"repeat\":0}", -1, "a");
  TEST_ASSERT_TRUE(r.wait_reply(1, "a")["ok"].as<bool>());
  TEST_ASSERT_EQUAL(1, (int)r.hal.ir.size());
  TEST_ASSERT_EQUAL(GOLD_IR_E0E09966_N, (unsigned)r.hal.ir[0].size());
  for (unsigned i = 0; i < GOLD_IR_E0E09966_N; ++i) TEST_ASSERT_EQUAL_UINT32(GOLD_IR_E0E09966[i], r.hal.ir[0][i]);
  r.send(1, "ir.tx", "{\"proto\":\"raw\",\"us\":[100,200]}", -1, "b");
  TEST_ASSERT_EQUAL_STRING("E_BAD_ARG", r.wait_reply(1, "b")["err"]);
  r.send(1, "ir.tx", "{\"proto\":\"raw\",\"carrier_hz\":36000,\"us\":[900,450,900]}", -1, "c");
  TEST_ASSERT_TRUE(r.wait_reply(1, "c")["ok"].as<bool>());
  r.send(1, "ir.tx", "{\"code\":\"zz\"}", -1, "d");
  TEST_ASSERT_EQUAL_STRING("E_BAD_ARG", r.wait_reply(1, "d")["err"]);
  r.send(1, "ir.tx", "{\"code\":\"0xE0E019E6\",\"repeat\":11}", -1, "e");
  TEST_ASSERT_EQUAL_STRING("E_BAD_ARG", r.wait_reply(1, "e")["err"]);
  r.hal.ir_fail = true;
  r.send(1, "ir.tx", "{\"code\":\"0xE0E0F00F\"}", -1, "f");
  TEST_ASSERT_EQUAL_STRING("E_IR", r.wait_reply(1, "f")["err"]);
  r.hal.ir_fail = false;
  r.hal.ir_polls_until_done = 1000000;  // never completes -> timeout
  r.send(1, "ir.tx", "{\"code\":\"0xE0E0F00F\"}", 5000, "g");
  auto g = r.wait_reply(1, "g");
  TEST_ASSERT_EQUAL_STRING("E_IR", g["err"]);
  r.send(1, "ir.learn", "{\"action\":\"start\"}", -1, "h");
  TEST_ASSERT_EQUAL_STRING("E_UNSUPPORTED", r.wait_reply(1, "h")["err"]);
  r.send(1, "sys.trace", "{\"clear\":true}", -1, "tr");
  auto t = r.wait_reply(1, "tr");
  TEST_ASSERT_EQUAL_STRING("0xE0E09966", t["r"]["ir"][0]["code"]);
  TEST_ASSERT_EQUAL(38000, t["r"]["ir"][0]["carrier_hz"].as<int>());
}

void test_engine_events_and_overflow() {
  Rig r;
  r.connect(1);
  r.send(1, "cec.subscribe", "{}", -1, "s1");
  int sub = r.wait_reply(1, "s1")["r"]["sub"];
  r.send(1, "status.subscribe", "{}", -1, "s2");
  int sub2 = r.wait_reply(1, "s2")["r"]["sub"];
  r.hal.fire("status", "usb.state", "{\"state\":\"suspended\"}");
  r.advance(1);
  auto e = r.take(1);
  TEST_ASSERT_EQUAL_STRING("evt", e["k"]);
  TEST_ASSERT_EQUAL(sub2, e["sub"].as<int>());
  TEST_ASSERT_EQUAL_STRING("usb.state", e["ev"]);
  TEST_ASSERT_EQUAL_STRING("suspended", e["d"]["state"]);
  for (int i = 0; i < 300; ++i)
    r.hal.fire("cec", "cec.rx", "{\"from\":0,\"to\":15,\"opcode\":54,\"params\":[],\"i\":" + std::to_string(i) + "}");
  r.advance(1);
  auto first = r.take(1);
  TEST_ASSERT_EQUAL_STRING("overflow", first["ev"]);
  TEST_ASSERT_EQUAL(44, first["d"]["dropped"].as<int>());
  TEST_ASSERT_EQUAL(sub, first["sub"].as<int>());
  TEST_ASSERT_EQUAL(256, (int)r.out[1].size());
  JsonDocument last;
  deserializeJson(last, r.out[1].back());
  TEST_ASSERT_EQUAL(299, last["d"]["i"].as<int>());
  TEST_ASSERT_EQUAL(257, last["n"].as<int>());  // counter shows no gap after the overflow event
}

void test_engine_ctl_ops_and_status() {
  Rig r;
  r.connect(1);
  r.send(1, "wol.tx", "{\"mac\":\"nope\"}", -1, "a");
  TEST_ASSERT_EQUAL_STRING("E_BAD_ARG", r.wait_reply(1, "a")["err"]);
  r.send(1, "wol.tx", "{\"mac\":\"aa:bb:cc:dd:ee:ff\",\"count\":3,\"interval_ms\":100}", -1, "b");
  TEST_ASSERT_TRUE(r.wait_reply(1, "b")["ok"].as<bool>());
  TEST_ASSERT_EQUAL(3, r.hal.wol_sent);
  r.send(1, "usb.rebind", "{\"variant\":\"none\"}", -1, "c");
  TEST_ASSERT_EQUAL_STRING("E_UNSUPPORTED", r.wait_reply(1, "c")["err"]);
  r.send(1, "hdmi.set", "{\"mode\":\"weird\"}", -1, "d");
  TEST_ASSERT_EQUAL_STRING("E_UNSUPPORTED", r.wait_reply(1, "d")["err"]);
  r.send(1, "status.get", "{}", -1, "e");
  auto s = r.wait_reply(1, "e");
  TEST_ASSERT_EQUAL_STRING("configured", s["r"]["usb"]["state"]);
  TEST_ASSERT_FALSE(s["r"]["queues"].isNull());
  r.send(1, "sys.caps", "{}", -1, "f");
  auto c = r.wait_reply(1, "f");
  TEST_ASSERT_TRUE(c["r"]["caps"]["wol"].as<bool>());
  TEST_ASSERT_EQUAL(25, c["r"]["limits"]["max_key_hz"].as<int>());
  r.send(1, "sys.health", "{}", -1, "g");
  auto h = r.wait_reply(1, "g");
  TEST_ASSERT_EQUAL(1, h["r"]["conns"].as<int>());
  TEST_ASSERT_EQUAL_STRING("configured", h["r"]["usb"]);
}

void test_engine_hid_seq_partial_failure() {
  EngineConfig cfg;
  cfg.limits.max_key_hz = 1000;
  Rig r(cfg);
  r.connect(1);
  r.hal.fail_after = 4;  // press+release = 2 writes per key -> fails on key 3's press
  r.send(1, "hid.seq", "{\"keys\":[[0,4],[0,5],[0,6],[0,7],[0,8]]}", -1, "s");
  auto f = r.wait_reply(1, "s");
  TEST_ASSERT_EQUAL_STRING("E_USB_DOWN", f["err"]);
  TEST_ASSERT_EQUAL(2, f["r"]["sent"].as<int>());
  r.send(1, "hid.seq", "{\"keys\":[]}", -1, "e");
  TEST_ASSERT_EQUAL_STRING("E_BAD_ARG", r.wait_reply(1, "e")["err"]);
  std::string many = "[";
  for (int i = 0; i < 65; ++i) many += std::string(i ? "," : "") + "[0,4]";
  many += "]";
  r.send(1, "hid.seq", "{\"keys\":" + many + "}", -1, "m");
  TEST_ASSERT_EQUAL_STRING("E_BAD_ARG", r.wait_reply(1, "m")["err"]);
  // string integers like Python int(x, 0)
  r.hal.fail_after = -1;
  r.send(1, "hid.key", "{\"usage\":\"0x52\",\"mods\":\"2\"}", -1, "x");
  TEST_ASSERT_TRUE(r.wait_reply(1, "x")["ok"].as<bool>());
  r.send(1, "hid.key", "{\"usage\":true}", -1, "y");
  TEST_ASSERT_EQUAL_STRING("E_BAD_ARG", r.wait_reply(1, "y")["err"]);
}

void test_engine_auth() {
  Rig r(EngineConfig{}, true);
  r.eng->on_connect(1);
  r.send(1, "hello", "{\"proto\":[1],\"nonce\":\"0123456789abcdef\"}", -1, "h");
  auto f = r.take(1);
  TEST_ASSERT_EQUAL_STRING("E_PROTO", f["err"]);
  TEST_ASSERT_EQUAL(0, strncmp("auth:", f["msg"].as<const char*>(), 5));
  TEST_ASSERT_TRUE(r.eng->wants_close(1));
  uint8_t k[32];
  for (int i = 0; i < 32; ++i) k[i] = uint8_t(i);
  std::string nonce = "0123456789abcdef";
  r.eng->on_connect(2);
  r.send(2, "hello",
         "{\"proto\":[1],\"kid\":\"p1\",\"nonce\":\"" + nonce + "\",\"auth\":\"" + hello_auth_hex(k, "p1", nonce) + "\"}",
         -1, "h2");
  f = r.take(2);
  TEST_ASSERT_TRUE(f["ok"].as<bool>());
  TEST_ASSERT_TRUE(f["r"]["auth"].as<bool>());
  TEST_ASSERT_EQUAL_STRING(nonce.c_str(), f["r"]["nonce"]);
  TEST_ASSERT_FALSE(r.eng->wants_close(2));
  // wrong key
  uint8_t bad[32] = {0};
  r.eng->on_connect(3);
  r.send(3, "hello",
         "{\"proto\":[1],\"kid\":\"p1\",\"nonce\":\"" + nonce + "\",\"auth\":\"" + hello_auth_hex(bad, "p1", nonce) + "\"}",
         -1, "h3");
  TEST_ASSERT_EQUAL_STRING("E_PROTO", r.take(3)["err"]);
  TEST_ASSERT_TRUE(r.eng->wants_close(3));
}
