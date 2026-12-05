// Host build of the gadget ("hostsim"): the firmware's engine and TLS server
// with a fake HAL, so the conformance suite and the phone's executor client can
// be tested without hardware. Nothing here touches a real network device: WoL
// and IR are only counted.
//
//   .pio/build/hostsim/program --port 7878 --state-dir /tmp/rtvg --key p1:<64 hex>
//   .pio/build/hostsim/program --port 0 --plain --no-auth      (dev only)
//
// Prints one JSON line when ready: {"ready":true,"port":..,"tls":..,"pin_sha256":..}
#include <signal.h>
#include <sys/stat.h>

#include <chrono>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <iostream>
#include <iterator>
#include <string>
#include <vector>

#include "net/identity.h"
#include "net/server.h"
#include "rtv/engine.h"
#include "rtv/keystore.h"
#include "rtv/sha256.h"

using namespace rtv;

namespace {

volatile sig_atomic_t g_stop = 0;
void on_sig(int) { g_stop = 1; }

uint64_t now_us() {
  using namespace std::chrono;
  return uint64_t(duration_cast<microseconds>(steady_clock::now().time_since_epoch()).count());
}

class SimHal : public Hal {
 public:
  Caps c;
  std::string usb = "configured";
  bool hid_timeout = false;
  int fail_after = -1;
  int writes = 0;
  bool ir_fail = false;
  uint64_t ir_done_at = 0;
  int ir_count = 0;
  int wol_sent = 0;
  int cec_la = -1;

  SimHal() { c.kbd = c.mouse = c.consumer = c.ir_tx = c.wol = true; }
  const char* backend_name() const override { return "hostsim"; }
  Caps caps() const override { return c; }
  std::string usb_state() override { return usb; }
  Err hid_write(Iface i, const uint8_t* p, size_t n, std::string& msg) override {
    if (usb != "configured") {
      msg = "usb state " + usb;
      return E_USB_DOWN;
    }
    if (hid_timeout) {
      msg = "host did not poll within 100 ms";
      return E_USB_TIMEOUT;
    }
    if (fail_after >= 0 && writes >= fail_after) {
      msg = "unplugged (sim)";
      return E_USB_DOWN;
    }
    ++writes;
    return nullptr;
  }
  Err ir_start(uint32_t carrier, uint32_t duty, const std::vector<uint32_t>& us, std::string& msg) override {
    uint64_t total = 0;
    for (auto d : us) total += d;
    ir_done_at = now_us() + total;  // real air time
    ++ir_count;
    return nullptr;
  }
  bool ir_poll(Err& r, std::string& msg) override {
    if (now_us() < ir_done_at) return false;
    r = ir_fail ? E_IR : nullptr;
    if (ir_fail) msg = "rmt transmit failed (sim)";
    return true;
  }
  Err wol_send(const uint8_t mac[6], std::string& msg) override {
    ++wol_sent;  // counted, never sent
    return nullptr;
  }
  Err cec_claim(const std::string& osd, int& la, std::string& pa, std::string& msg) override {
    la = cec_la = 4;
    pa = "1.0.0.0";
    return nullptr;
  }
  Err cec_release(std::string& msg) override {
    cec_la = -1;
    return nullptr;
  }
  Err cec_tx(bool unreg, int to, int opcode, const std::vector<uint8_t>& params, int reply_opcode, int timeout_ms,
             JsonDocument& reply, std::string& msg) override {
    if (to != 0) {
      msg = "no ack from " + std::to_string(to);
      return E_CEC_NACK;
    }
    if (reply_opcode == 0x90) {
      reply["from"] = 0;
      reply["opcode"] = 0x90;
      reply["params"].to<JsonArray>().add(0);
    }
    return nullptr;
  }
  void status_extra(JsonObject r) override { r["sim"] = true; }
  void health_extra(JsonObject r) override {
    r["heap_free"] = 0;
    r["wifi_rssi"] = 0;
  }
  bool extra_op(const std::string& op, JsonObjectConst a, JsonObject r, Err& err, std::string& msg) override {
    if (op == "sim.set") {
      if (a["usb"].is<const char*>()) {
        std::string s = a["usb"].as<const char*>();
        if (s != usb) {
          usb = s;
          if (sink_) sink_("status", "usb.state", "{\"state\":\"" + s + "\"}");
        }
      }
      if (!a["hid_timeout"].isNull()) hid_timeout = a["hid_timeout"].as<bool>();
      if (!a["hid_fail_after"].isNull()) {
        fail_after = a["hid_fail_after"].as<int>();
        writes = 0;
      }
      if (!a["ir_fail"].isNull()) ir_fail = a["ir_fail"].as<bool>();
      return state(r);
    }
    if (op == "sim.emit") {
      std::string kind = a["kind"] | "cec";
      std::string ev = a["ev"] | "cec.rx";
      int count = a["count"] | 1;
      for (int i = 0; i < count; ++i) {
        JsonDocument d;
        if (a["d"].is<JsonObjectConst>()) d.set(a["d"]);
        else d.to<JsonObject>();
        d["i"] = i;
        std::string s;
        serializeJson(d, s);
        if (sink_) sink_(kind.c_str(), ev.c_str(), s);
      }
      return true;
    }
    if (op == "sim.state") return state(r);
    return false;
  }

 private:
  bool state(JsonObject r) {
    r["usb"] = usb;
    r["hid_writes"] = writes;
    r["ir_count"] = ir_count;
    r["wol_sent"] = wol_sent;
    return true;
  }
};

bool read_file(const std::string& p, std::vector<uint8_t>& out) {
  std::ifstream f(p, std::ios::binary);
  if (!f) return false;
  out.assign(std::istreambuf_iterator<char>(f), std::istreambuf_iterator<char>());
  return !out.empty();
}

bool write_file(const std::string& p, const std::vector<uint8_t>& d) {
  std::ofstream f(p, std::ios::binary | std::ios::trunc);
  f.write(reinterpret_cast<const char*>(d.data()), std::streamsize(d.size()));
  return bool(f);
}

void usage() {
  std::fprintf(stderr,
               "hostsim [--port N] [--plain] [--no-auth] [--key KID:HEX64]... [--state-dir DIR]\n"
               "        [--max-key-hz N] [--max-hold-ms N] [--max-conns N] [--cec] [--no-trace] [-v]\n");
}

}  // namespace

int main(int argc, char** argv) {
  int port = 7878, max_conns = 3;
  bool tls = true, auth = true, verbose = false, cec = false, trace = true;
  std::string state_dir;
  EngineConfig cfg;
  KeyStore keys;
  for (int i = 1; i < argc; ++i) {
    std::string a = argv[i];
    auto next = [&]() -> std::string {
      if (i + 1 >= argc) {
        usage();
        std::exit(2);
      }
      return argv[++i];
    };
    if (a == "--port") port = std::stoi(next());
    else if (a == "--plain") tls = false;
    else if (a == "--no-auth") auth = false;
    else if (a == "--state-dir") state_dir = next();
    else if (a == "--max-key-hz") cfg.limits.max_key_hz = std::stoi(next());
    else if (a == "--max-hold-ms") cfg.limits.max_hold_ms = std::stoi(next());
    else if (a == "--max-conns") max_conns = std::stoi(next());
    else if (a == "--cec") cec = true;
    else if (a == "--no-trace") trace = false;
    else if (a == "-v") verbose = true;
    else if (a == "--key") {
      std::string kv = next();
      auto colon = kv.find(':');
      uint8_t k[32];
      std::string err;
      if (colon == std::string::npos || !parse_hex(kv.substr(colon + 1), k, 32) ||
          !keys.add(kv.substr(0, colon), k, err)) {
        std::fprintf(stderr, "bad --key %s (want KID:64hex)\n", kv.c_str());
        return 2;
      }
    } else {
      usage();
      return 2;
    }
  }

  net::Identity id;
  std::string err;
  if (tls) {
    bool loaded = false;
    if (!state_dir.empty()) {
      mkdir(state_dir.c_str(), 0700);
      if (read_file(state_dir + "/cert.der", id.cert_der) && read_file(state_dir + "/key.der", id.key_der))
        loaded = net::load_identity(id, err);
    }
    if (!loaded) {
      if (!net::make_identity("rtvg-hostsim", id, err)) {
        std::fprintf(stderr, "identity: %s\n", err.c_str());
        return 1;
      }
      if (!state_dir.empty()) {
        write_file(state_dir + "/cert.der", id.cert_der);
        write_file(state_dir + "/key.der", id.key_der);
      }
    }
  }

  SimHal hal;
  hal.c.cec = cec;
  cfg.fw = RTV_FW_VERSION;
  cfg.id = "rtvg-hostsim";
  cfg.trace = trace;
  cfg.keys = auth ? &keys : nullptr;

  net::ServerConfig scfg;
  scfg.port = port;
  scfg.tls = tls;
  scfg.max_conns = max_conns;
  net::Server srv(scfg, tls ? &id : nullptr, now_us, [verbose](const std::string& m) {
    if (verbose) std::fprintf(stderr, "[hostsim] %s\n", m.c_str());
  });
  Engine eng(
      hal, cfg, now_us, [&srv](int c, const std::string& j) { srv.send(c, j); },
      [&srv](int c) { return srv.can_send(c); });
  srv.attach(&eng);
  if (!srv.start(err)) {
    std::fprintf(stderr, "start: %s\n", err.c_str());
    return 1;
  }
  signal(SIGINT, on_sig);
  signal(SIGTERM, on_sig);
  signal(SIGPIPE, SIG_IGN);
  std::printf("{\"ready\":true,\"port\":%d,\"tls\":%s,\"auth\":%s,\"pin_sha256\":\"%s\",\"keys\":%zu}\n",
              srv.port(), tls ? "true" : "false", auth ? "true" : "false", id.spki_sha256.c_str(), keys.size());
  std::fflush(stdout);
  while (!g_stop) srv.run_once(50000);
  srv.stop();
  return 0;
}
