#include "rtv/engine.h"

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <optional>

#include "rtv/samsung32.h"
#include "rtv/sha256.h"

namespace rtv {

// ---------------------------------------------------------------- helpers

bool Caps::get(const std::string& n) const {
  if (n == "kbd") return kbd;
  if (n == "mouse") return mouse;
  if (n == "consumer") return consumer;
  if (n == "cec") return cec;
  if (n == "ir_tx") return ir_tx;
  if (n == "ir_rx") return ir_rx;
  if (n == "wol") return wol;
  if (n == "hdmi_out") return hdmi_out;
  if (n == "usb_rebind") return usb_rebind;
  return false;
}

void Caps::to_json(JsonObject o) const {
  o["kbd"] = kbd;
  o["mouse"] = mouse;
  o["consumer"] = consumer;
  o["cec"] = cec;
  o["ir_tx"] = ir_tx;
  o["ir_rx"] = ir_rx;
  o["wol"] = wol;
  o["hdmi_out"] = hdmi_out;
  o["usb_rebind"] = usb_rebind;
}

namespace {

const char* const kChannels[] = {"hid", "cec", "ir", "ctl"};
enum ChIdx { CH_HID = 0, CH_CEC = 1, CH_IR = 2, CH_CTL = 3 };

int op_channel(const std::string& op) {
  if (op == "hid.key" || op == "hid.seq" || op == "hid.mouse") return CH_HID;
  if (op == "cec.claim" || op == "cec.release" || op == "cec.tx") return CH_CEC;
  if (op == "ir.tx" || op == "ir.learn") return CH_IR;
  if (op == "wol.tx" || op == "usb.rebind" || op == "hdmi.set" || op == "hdmi.show") return CH_CTL;
  return -1;
}

bool is_inline(const std::string& op) {
  static const char* const k[] = {"hello", "status.get", "status.subscribe", "cec.subscribe", "heartbeat",
                                  "flush", "hid.release_all", "sys.caps", "sys.health", "sys.trace"};
  for (const char* s : k)
    if (op == s) return true;
  return false;
}

// Python int(s, 0): optional sign, 0x/0o/0b prefixes, underscores between digits.
bool parse_int0(const std::string& in, int64_t& out) {
  size_t b = 0, e = in.size();
  while (b < e && isspace(static_cast<unsigned char>(in[b]))) ++b;
  while (e > b && isspace(static_cast<unsigned char>(in[e - 1]))) --e;
  if (b >= e) return false;
  bool neg = false;
  if (in[b] == '+' || in[b] == '-') {
    neg = in[b] == '-';
    ++b;
  }
  int base = 10;
  if (e - b >= 2 && in[b] == '0') {
    char p = char(tolower(in[b + 1]));
    if (p == 'x') base = 16;
    else if (p == 'o') base = 8;
    else if (p == 'b') base = 2;
    if (base != 10) b += 2;
  }
  if (b >= e) return false;
  if (base == 10 && in[b] == '0') {  // Python rejects "010" but accepts "0", "00"
    for (size_t i = b; i < e; ++i)
      if (in[i] != '0' && in[i] != '_') return false;
  }
  int64_t v = 0;
  bool any = false;
  for (size_t i = b; i < e; ++i) {
    char c = in[i];
    if (c == '_') {
      if (!any || i + 1 >= e || in[i + 1] == '_') return false;
      continue;
    }
    int d;
    if (c >= '0' && c <= '9') d = c - '0';
    else if (c >= 'a' && c <= 'z') d = c - 'a' + 10;
    else if (c >= 'A' && c <= 'Z') d = c - 'A' + 10;
    else return false;
    if (d >= base) return false;
    if (v > (INT64_MAX - d) / base) return false;
    v = v * base + d;
    any = true;
  }
  if (!any) return false;
  out = neg ? -v : v;
  return true;
}

[[noreturn]] void bad(const std::string& msg) { throw ExecError{E_BAD_ARG, msg, ""}; }

int64_t value_int(JsonVariantConst v, const std::string& key, std::optional<int64_t> lo,
                  std::optional<int64_t> hi) {
  int64_t x;
  if (v.is<const char*>()) {
    if (!parse_int0(v.as<const char*>(), x)) bad(key + " not an integer");
  } else if (v.is<bool>() || !v.is<int64_t>()) {
    bad(key + " not an integer");
  } else {
    x = v.as<int64_t>();
  }
  if ((lo && x < *lo) || (hi && x > *hi)) bad(key + " out of range");
  return x;
}

// Like the Python _int(): missing or null -> default (or E_BAD_ARG "missing key").
int64_t arg_int(JsonObjectConst a, const char* key, std::optional<int64_t> def, std::optional<int64_t> lo,
                std::optional<int64_t> hi) {
  JsonVariantConst v = a[key];
  if (v.isNull()) {
    if (!def) bad(std::string("missing ") + key);
    return *def;
  }
  return value_int(v, key, lo, hi);
}

std::string arg_str(JsonObjectConst a, const char* key, const std::string& def) {
  JsonVariantConst v = a[key];
  if (v.isNull()) return def;
  if (v.is<const char*>()) return v.as<const char*>();
  std::string s;
  serializeJson(v, s);  // Python str() of a non-string; close enough for names
  return s;
}

bool truthy(JsonVariantConst v) {
  if (v.isNull()) return false;
  if (v.is<bool>()) return v.as<bool>();
  if (v.is<int64_t>()) return v.as<int64_t>() != 0;
  if (v.is<double>()) return v.as<double>() != 0.0;
  if (v.is<const char*>()) return v.as<const char*>()[0] != 0;
  if (v.is<JsonArrayConst>()) return v.as<JsonArrayConst>().size() > 0;
  if (v.is<JsonObjectConst>()) return v.as<JsonObjectConst>().size() > 0;
  return true;
}

std::string json_of(const JsonDocument& d) {
  std::string s;
  serializeJson(d, s);
  return s;
}

}  // namespace

// ---------------------------------------------------------------- state

struct Engine::Item {
  int conn = 0;
  std::string id;
  std::string op;
  JsonDocument a;
  uint64_t rx = 0;
  uint32_t ttl_ms = DEFAULT_TTL_MS;
};

struct Engine::Job {
  enum Kind { TAPS, DOWN, UP, MOUSE, IR, WOL } kind = TAPS;
  Item it;
  uint64_t next_at = 0;
  int phase = 0;
  // TAPS / DOWN / UP
  Iface iface = Iface::KBD;
  std::vector<std::pair<uint32_t, uint32_t>> keys;  // (mods, usage)
  size_t idx = 0;
  uint32_t interval_ms = 0;
  bool is_seq = false;
  uint32_t hold_ms = 0;
  // MOUSE
  std::vector<MouseReport> mrep;
  bool click = false;
  // IR
  uint32_t carrier = 0, duty = 0;
  std::vector<uint32_t> us;
  uint64_t deadline = 0;
  std::string ir_label;
  // WOL
  uint8_t mac[6] = {0};
  int count = 0, sent = 0;
  uint32_t wol_interval = 0;
};

struct Engine::Sub {
  int sub = 0;
  std::string kind;
  struct Ev {
    std::string ev, d;
    uint64_t t;
  };
  std::deque<Ev> buf;
  uint64_t n = 0;
  uint64_t dropped = 0;
};

struct Engine::Conn {
  int id = 0;
  bool has_seq = false;
  int64_t last_seq = 0;
  bool hello = false;
  bool close = false;
  uint64_t connected = 0;
  uint64_t last_rx = 0;
  std::map<int, Sub> subs;
};

struct Engine::Channel {
  const char* name;
  std::deque<Item> q;
  std::unique_ptr<Job> job;
};

Engine::Engine(Hal& hal, EngineConfig cfg, ClockFn clock, SendFn send, CanSendFn can_send)
    : hal_(hal), cfg_(std::move(cfg)), clock_(std::move(clock)), send_(std::move(send)),
      can_send_(std::move(can_send)) {
  for (const char* n : kChannels) {
    auto ch = std::make_unique<Channel>();
    ch->name = n;
    channels_.push_back(std::move(ch));
  }
  cec_deny_ = {0x82, 0x85};  // Active Source, Request Active Source (5.4 rules 3-4)
  for (int allow : cfg_.cec_allow) cec_deny_.erase(std::remove(cec_deny_.begin(), cec_deny_.end(), allow), cec_deny_.end());
  started_us_ = clock_();
  hal_.set_event_sink([this](const char* kind, const char* ev, const std::string& d) { emit(kind, ev, d); });
}

Engine::~Engine() { hal_.set_event_sink(nullptr); }

size_t Engine::queue_len(const char* ch) const {
  for (auto& c : channels_)
    if (std::strcmp(c->name, ch) == 0) return c->q.size();
  return 0;
}

// ---------------------------------------------------------------- connections

void Engine::on_connect(int conn) {
  auto c = std::make_unique<Conn>();
  c->id = conn;
  c->connected = c->last_rx = clock_();
  conns_[conn] = std::move(c);
}

void Engine::on_disconnect(int conn) {
  conns_.erase(conn);
  // 8.4: hid.release_all also runs on every disconnect.
  release_all();
}

bool Engine::wants_close(int conn) const {
  auto it = conns_.find(conn);
  return it != conns_.end() && it->second->close;
}

void Engine::reply(int conn, const std::string& id, uint64_t rx, const JsonDocument* r, Err err,
                   const std::string& msg, const std::string& r_json) {
  if (conns_.find(conn) == conns_.end()) return;
  JsonDocument d;
  d["k"] = "res";
  d["id"] = serialized(id);
  d["ok"] = err == nullptr;
  d["rx_us"] = rx;
  d["done_us"] = clock_();
  if (err == nullptr) {
    if (r) d["r"] = *r;
    else if (!r_json.empty()) d["r"] = serialized(r_json);
    else d["r"].to<JsonObject>();
  } else {
    d["err"] = err;
    d["msg"] = msg;
    if (!r_json.empty()) d["r"] = serialized(r_json);
  }
  send_(conn, json_of(d));
}

void Engine::on_frame_error(int conn, const std::string& why) {
  uint64_t now = clock_();
  reply(conn, "null", now, nullptr, E_PROTO, why);
  auto it = conns_.find(conn);
  if (it != conns_.end()) it->second->close = true;
}

void Engine::on_frame(int conn, const std::string& body) {
  uint64_t rx = clock_();
  if (conns_.find(conn) == conns_.end()) on_connect(conn);
  Conn& c = *conns_[conn];
  c.last_rx = rx;

  JsonDocument doc;
  DeserializationError de = deserializeJson(doc, body);
  if (de) {
    reply(conn, "null", rx, nullptr, E_PROTO, std::string("bad json: ") + de.c_str());
    c.close = true;
    return;
  }
  if (!doc.is<JsonObjectConst>()) {
    reply(conn, "null", rx, nullptr, E_PROTO, "frame is not an object");
    c.close = true;
    return;
  }
  JsonObjectConst f = doc.as<JsonObjectConst>();
  std::string id = "null";
  if (!f["id"].isNull()) {
    id.clear();
    serializeJson(f["id"], id);
  }
  if (!(f["k"].is<const char*>() && std::strcmp(f["k"].as<const char*>(), "req") == 0) ||
      !f["op"].is<const char*>() || f["id"].isNull()) {
    reply(conn, id, rx, nullptr, E_PROTO, "expected a req frame with id and op");
    return;
  }
  JsonVariantConst sv = f["seq"];
  if (sv.is<bool>() || !sv.is<int64_t>() || (c.has_seq && sv.as<int64_t>() <= c.last_seq)) {
    std::string s = "null";
    if (!sv.isNull()) {
      s.clear();
      serializeJson(sv, s);
    }
    reply(conn, id, rx, nullptr, E_SEQ,
          "seq " + s + " not above " + (c.has_seq ? std::to_string(c.last_seq) : std::string("None")));
    return;
  }
  c.has_seq = true;
  c.last_seq = sv.as<int64_t>();
  std::string op = f["op"].as<const char*>();

  JsonDocument adoc;
  JsonVariantConst av = f["a"];
  if (av.is<JsonObjectConst>()) {
    adoc.set(av);
  } else if (truthy(av)) {
    reply(conn, id, rx, nullptr, E_BAD_ARG, "a must be an object");
    return;
  } else {
    adoc.to<JsonObject>();
  }
  if (!c.hello && op != "hello") {
    reply(conn, id, rx, nullptr, E_PROTO, "hello must be the first frame");
    return;
  }
  uint32_t ttl = DEFAULT_TTL_MS;
  JsonVariantConst tv = f["ttl_ms"];
  if (!tv.isNull()) {
    if (tv.is<bool>() || !tv.is<int64_t>() || tv.as<int64_t>() <= 0) {
      reply(conn, id, rx, nullptr, E_BAD_ARG, "bad ttl_ms");
      return;
    }
    int64_t t = tv.as<int64_t>();
    ttl = t > 3600000 ? 3600000u : uint32_t(t);
  }
  JsonObjectConst a = adoc.as<JsonObjectConst>();

  if (is_inline(op) && !(op == "sys.trace" && !cfg_.trace)) {
    JsonDocument r;
    JsonObject ro = r.to<JsonObject>();
    try {
      inline_op(c, op, a, ro);
      reply(conn, id, rx, &r, nullptr, "");
    } catch (const ExecError& e) {
      reply(conn, id, rx, nullptr, e.code, e.msg, e.r_json);
    }
    poll();
    return;
  }
  int chi = op_channel(op);
  if (chi < 0) {
    JsonDocument r;
    JsonObject ro = r.to<JsonObject>();
    Err err = nullptr;
    std::string msg;
    if (hal_.extra_op(op, a, ro, err, msg)) {
      if (err) reply(conn, id, rx, nullptr, err, msg);
      else reply(conn, id, rx, &r, nullptr, "");
      poll();
      return;
    }
    reply(conn, id, rx, nullptr, E_UNSUPPORTED, "unknown op " + op);
    return;
  }
  Channel& ch = *channels_[chi];
  if (ch.q.size() >= QUEUE_DEPTH) {
    reply(conn, id, rx, nullptr, E_BUSY, std::string(ch.name) + " queue full");
    return;
  }
  Item it;
  it.conn = conn;
  it.id = id;
  it.op = op;
  it.a = std::move(adoc);
  it.rx = rx;
  it.ttl_ms = ttl;
  ch.q.push_back(std::move(it));
  poll();
}

// ---------------------------------------------------------------- inline ops

void Engine::inline_op(Conn& c, const std::string& op, JsonObjectConst a, JsonObject r) {
  if (op == "hello") {
    std::vector<int64_t> theirs;
    JsonVariantConst pv = a["proto"];
    if (!truthy(pv)) {
      theirs.push_back(1);
    } else if (pv.is<int64_t>() && !pv.is<bool>()) {
      theirs.push_back(pv.as<int64_t>());
    } else if (pv.is<JsonArrayConst>()) {
      for (JsonVariantConst x : pv.as<JsonArrayConst>())
        if (x.is<int64_t>() && !x.is<bool>()) theirs.push_back(x.as<int64_t>());
    }
    if (std::find(theirs.begin(), theirs.end(), int64_t(PROTO_VERSION)) == theirs.end())
      throw ExecError{E_PROTO, "no common protocol version (we speak (1,))", ""};
    if (cfg_.keys) {
      std::string kid = a["kid"].is<const char*>() ? a["kid"].as<const char*>() : "";
      std::string nonce = a["nonce"].is<const char*>() ? a["nonce"].as<const char*>() : "";
      std::string auth = a["auth"].is<const char*>() ? a["auth"].as<const char*>() : "";
      const char* why = cfg_.keys->size() == 0 ? "gadget not provisioned (no phone keys)"
                                                : verify_hello_auth(*cfg_.keys, kid, nonce, auth);
      if (why) {
        c.close = true;
        throw ExecError{E_PROTO, std::string("auth: ") + why, ""};
      }
    }
    c.hello = true;
    r["proto"] = PROTO_VERSION;
    hal_.caps().to_json(r["caps"].to<JsonObject>());
    JsonObject l = r["limits"].to<JsonObject>();
    l["max_key_hz"] = cfg_.limits.max_key_hz;
    l["max_hold_ms"] = cfg_.limits.max_hold_ms;
    l["max_seq"] = cfg_.limits.max_seq;
    r["clock_us"] = clock_();
    r["backend"] = hal_.backend_name();
    r["nonce"] = a["nonce"];
    r["fw"] = cfg_.fw;
    r["id"] = cfg_.id;
    r["auth"] = cfg_.keys != nullptr;
    return;
  }
  if (op == "status.get") {
    JsonObject u = r["usb"].to<JsonObject>();
    u["state"] = hal_.usb_state();
    u["variant"] = "kbd+mouse+consumer";
    JsonObject ce = r["cec"].to<JsonObject>();
    ce["enabled"] = hal_.caps().cec;
    if (cec_la_ >= 0) ce["la"] = cec_la_;
    else ce["la"] = nullptr;
    JsonObject ir = r["ir"].to<JsonObject>();
    ir["tx"] = hal_.caps().ir_tx;
    ir["rx"] = hal_.caps().ir_rx;
    r["uptime_s"] = (clock_() - started_us_) / 1000000;
    JsonObject q = r["queues"].to<JsonObject>();
    for (auto& ch : channels_) q[ch->name] = ch->q.size();
    hal_.status_extra(r);
    return;
  }
  if (op == "status.subscribe" || op == "cec.subscribe") {
    Sub s;
    s.sub = ++next_sub_;
    s.kind = op == "status.subscribe" ? "status" : "cec";
    c.subs[s.sub] = std::move(s);
    r["sub"] = next_sub_;
    return;
  }
  if (op == "heartbeat") return;
  if (op == "flush") {
    r["dropped"] = flush_all();
    return;
  }
  if (op == "hid.release_all") {
    release_all();
    return;
  }
  if (op == "sys.caps") {
    r["proto"].to<JsonArray>().add(PROTO_VERSION);
    hal_.caps().to_json(r["caps"].to<JsonObject>());
    JsonObject l = r["limits"].to<JsonObject>();
    l["max_key_hz"] = cfg_.limits.max_key_hz;
    l["max_hold_ms"] = cfg_.limits.max_hold_ms;
    l["max_seq"] = cfg_.limits.max_seq;
    r["fw"] = cfg_.fw;
    r["id"] = cfg_.id;
    r["backend"] = hal_.backend_name();
    r["trace"] = cfg_.trace;
    return;
  }
  if (op == "sys.health") {
    r["fw"] = cfg_.fw;
    r["id"] = cfg_.id;
    r["uptime_s"] = (clock_() - started_us_) / 1000000;
    r["usb"] = hal_.usb_state();
    JsonObject q = r["queues"].to<JsonObject>();
    for (auto& ch : channels_) q[ch->name] = ch->q.size();
    r["conns"] = conns_.size();
    r["held_keys"] = held_.size();
    r["phones"] = cfg_.keys ? cfg_.keys->size() : 0;
    hal_.health_extra(r);
    return;
  }
  if (op == "sys.trace") {
    JsonArray h = r["hid"].to<JsonArray>();
    for (auto& e : trace_hid_) h.add(serialized(e.json));
    JsonArray i = r["ir"].to<JsonArray>();
    for (auto& e : trace_ir_) i.add(serialized(e.json));
    if (truthy(a["clear"])) {
      trace_hid_.clear();
      trace_ir_.clear();
    }
    return;
  }
  throw ExecError{E_UNSUPPORTED, op, ""};
}

size_t Engine::flush_all() {
  size_t dropped = 0;
  for (auto& ch : channels_) {
    while (!ch->q.empty()) {
      Item it = std::move(ch->q.front());
      ch->q.pop_front();
      ++dropped;
      reply(it.conn, it.id, it.rx, nullptr, E_EXPIRED, "flushed");
    }
  }
  release_all();
  return dropped;
}

// ---------------------------------------------------------------- HID helpers

void Engine::trace_hid(Iface iface, const uint8_t* p, size_t n) {
  if (!cfg_.trace) return;
  JsonDocument d;
  d["iface"] = iface_name(iface);
  d["report"] = to_hex(p, n);
  uint64_t t = clock_();
  d["t_us"] = t;
  trace_hid_.push_back({t, json_of(d)});
  while (trace_hid_.size() > TRACE_DEPTH) trace_hid_.pop_front();
}

Err Engine::write_report(Iface iface, const uint8_t* p, size_t n, std::string& msg) {
  Err e = hal_.hid_write(iface, p, n, msg);
  if (!e) trace_hid(iface, p, n);
  return e;
}

void Engine::release_iface(Iface iface) {
  std::string msg;
  if (iface == Iface::CONSUMER) {
    auto r = consumer_release();
    write_report(iface, r.data(), r.size(), msg);
  } else if (iface == Iface::KBD) {
    auto r = kbd_release();
    write_report(iface, r.data(), r.size(), msg);
  } else {
    MouseReport r{};
    write_report(iface, r.data(), r.size(), msg);
  }
}

void Engine::release_all() {
  held_.clear();
  Caps caps = hal_.caps();
  if (!caps.kbd) return;
  const Iface order[] = {Iface::KBD, Iface::CONSUMER, Iface::MOUSE};
  for (Iface i : order) {
    if (i == Iface::CONSUMER && !caps.consumer) continue;
    if (i == Iface::MOUSE && !caps.mouse) continue;
    if (hal_.usb_state() == "configured") release_iface(i);
  }
}

void Engine::need(const char* cap) const {
  if (!hal_.caps().get(cap)) throw ExecError{E_UNSUPPORTED, std::string("no ") + cap + " on this executor", ""};
}

// ---------------------------------------------------------------- jobs

void Engine::finish_job(Channel& ch, Err err, const std::string& msg, const std::string& r_json) {
  Job& j = *ch.job;
  reply(j.it.conn, j.it.id, j.it.rx, nullptr, err, msg, r_json);
  ch.job.reset();
}

static Iface key_iface(JsonObjectConst a) {
  std::string s = arg_str(a, "iface", "kbd");
  if (s == "kbd") return Iface::KBD;
  if (s == "consumer") return Iface::CONSUMER;
  throw ExecError{E_BAD_ARG, "iface must be kbd or consumer", ""};
}

void Engine::start_job(Channel& ch, Item&& item) {
  auto job = std::make_unique<Job>();
  job->it = std::move(item);
  job->next_at = clock_();
  Job& j = *job;
  const std::string& op = j.it.op;
  JsonObjectConst a = j.it.a.as<JsonObjectConst>();
  ch.job = std::move(job);
  try {
    if (op == "hid.key") {
      j.iface = key_iface(a);
      need(iface_name(j.iface));
      uint32_t usage = uint32_t(arg_int(a, "usage", std::nullopt, 0, j.iface == Iface::CONSUMER ? 0xFFFF : 0xFF));
      uint32_t mods = uint32_t(arg_int(a, "mods", 0, 0, 0xFF));
      std::string action = arg_str(a, "action", "tap");
      j.keys.push_back({mods, usage});
      if (action == "tap") {
        j.kind = Job::TAPS;
      } else if (action == "down") {
        int64_t hold = arg_int(a, "hold_ms", std::nullopt, 1, std::nullopt);
        if (hold > cfg_.limits.max_hold_ms)
          throw ExecError{E_RATE, "hold_ms above max_hold_ms " + std::to_string(cfg_.limits.max_hold_ms), ""};
        j.kind = Job::DOWN;
        j.hold_ms = uint32_t(hold);
      } else if (action == "up") {
        j.kind = Job::UP;
      } else {
        bad("action must be tap, down or up");
      }
    } else if (op == "hid.seq") {
      j.iface = key_iface(a);
      need(iface_name(j.iface));
      JsonVariantConst kv = a["keys"];
      if (!kv.is<JsonArrayConst>() || kv.as<JsonArrayConst>().size() == 0) bad("keys must be a non-empty list");
      JsonArrayConst ks = kv.as<JsonArrayConst>();
      if (int(ks.size()) > cfg_.limits.max_seq) bad("at most " + std::to_string(cfg_.limits.max_seq) + " keys");
      for (JsonVariantConst k : ks) {
        if (k.is<JsonObjectConst>()) {
          JsonObjectConst o = k.as<JsonObjectConst>();
          uint32_t m = uint32_t(arg_int(o, "mods", 0, 0, 0xFF));
          uint32_t u = uint32_t(arg_int(o, "usage", std::nullopt, 0, 0xFFFF));
          j.keys.push_back({m, u});
        } else if (k.is<JsonArrayConst>() && k.as<JsonArrayConst>().size() == 2) {
          JsonArrayConst p = k.as<JsonArrayConst>();
          uint32_t m = uint32_t(value_int(p[0], "m", 0, 0xFF));
          uint32_t u = uint32_t(value_int(p[1], "u", 0, 0xFFFF));
          j.keys.push_back({m, u});
        } else {
          bad("each key is [mods, usage] or {mods, usage}");
        }
      }
      j.interval_ms = uint32_t(arg_int(a, "interval_ms", 0, 0, 2000));
      j.is_seq = true;
      j.kind = Job::TAPS;
    } else if (op == "hid.mouse") {
      need("mouse");
      int dx = int(arg_int(a, "dx", 0, -4096, 4096));
      int dy = int(arg_int(a, "dy", 0, -4096, 4096));
      int wheel = int(arg_int(a, "wheel", 0, -64, 64));
      int buttons = int(arg_int(a, "buttons", 0, 0, 7));
      j.kind = Job::MOUSE;
      j.mrep = mouse_reports(dx, dy, wheel, buttons);
      j.click = buttons != 0;
    } else if (op == "ir.tx") {
      need("ir_tx");
      std::string proto = arg_str(a, "proto", a["code"].isNull() ? "raw" : "samsung32");
      if (proto == "samsung32") {
        JsonVariantConst cv = a["code"];
        uint32_t code = 0;
        bool ok = false;
        if (cv.is<const char*>()) {
          ok = parse_samsung_code(cv.as<const char*>(), code);
        } else if (cv.is<int64_t>() && !cv.is<bool>()) {
          int64_t v = cv.as<int64_t>();
          ok = v >= 0 && v <= 0xFFFFFFFFLL;
          code = uint32_t(v);
        }
        if (!ok) bad("samsung32 needs a hex code like 0xE0E09966");
        int repeat = int(arg_int(a, "repeat", 0, 0, 10));
        j.us = samsung32(code, repeat);
        j.carrier = SAMSUNG_CARRIER_HZ;
        j.duty = SAMSUNG_DUTY_PCT;
        char buf[16];
        std::snprintf(buf, sizeof buf, "0x%08X", unsigned(code));
        j.ir_label = buf;
      } else if (proto == "raw") {
        j.carrier = uint32_t(arg_int(a, "carrier_hz", 38000, 20000, 60000));
        j.duty = uint32_t(arg_int(a, "duty_pct", 33, 10, 70));
        JsonVariantConst uv = a["us"];
        if (!uv.is<JsonArrayConst>()) bad("us must be an odd-length list (mark first and last), at most 1024");
        JsonArrayConst ua = uv.as<JsonArrayConst>();
        if (ua.size() == 0 || ua.size() > 1024 || ua.size() % 2 == 0)
          bad("us must be an odd-length list (mark first and last), at most 1024");
        for (JsonVariantConst d : ua) j.us.push_back(uint32_t(value_int(d, "d", 1, 200000)));
      } else {
        bad("proto must be samsung32 or raw");
      }
      j.kind = Job::IR;
    } else if (op == "wol.tx") {
      std::string mac = arg_str(a, "mac", "");
      std::string hex;
      for (char c : mac)
        if (c != ':' && c != '-') hex.push_back(c);
      if (hex.size() != 12) bad("mac must be 6 bytes");
      if (!parse_hex(hex, j.mac, 6)) bad("mac must be hex");
      need("wol");
      j.count = int(arg_int(a, "count", 3, 1, 10));
      j.wol_interval = uint32_t(arg_int(a, "interval_ms", 100, 0, 1000));
      j.kind = Job::WOL;
    } else {
      // Synchronous ops: finish now.
      JsonDocument r;
      JsonObject ro = r.to<JsonObject>();
      if (op == "cec.claim") {
        need("cec");
        if (arg_str(a, "type", "playback") != "playback") bad("type must be playback");
        std::string osd = arg_str(a, "osd_name", "Remote TV").substr(0, 14);
        cec_claim_requested_ = true;
        int la = -1;
        std::string pa, msg;
        Err e = hal_.cec_claim(osd, la, pa, msg);
        if (e) throw ExecError{e, msg, ""};
        cec_la_ = la;
        if (la >= 0) ro["la"] = la;
        else ro["la"] = nullptr;
        ro["pa"] = pa;
      } else if (op == "cec.release") {
        need("cec");
        std::string msg;
        Err e = hal_.cec_release(msg);
        if (e) throw ExecError{e, msg, ""};
        cec_la_ = -1;
        cec_claim_requested_ = false;
      } else if (op == "cec.tx") {
        need("cec");
        int to = int(arg_int(a, "to", std::nullopt, 0, 15));
        int opcode = int(arg_int(a, "opcode", std::nullopt, 0, 0xFF));
        std::vector<uint8_t> params;
        JsonVariantConst pv = a["params"];
        if (truthy(pv)) {
          if (!pv.is<JsonArrayConst>() || pv.as<JsonArrayConst>().size() > 14)
            bad("params must be a list of at most 14 bytes");
          for (JsonVariantConst p : pv.as<JsonArrayConst>()) params.push_back(uint8_t(value_int(p, "p", 0, 0xFF)));
        }
        int reply_opcode = a["reply_opcode"].isNull() ? -1 : int(arg_int(a, "reply_opcode", std::nullopt, 0, 0xFF));
        int timeout_ms = int(arg_int(a, "timeout_ms", 1000, 1, 5000));
        if (opcode == 0x36 && to == 15) bad("Standby is addressed to the TV only, never broadcast (5.4 rule 5)");
        if (std::find(cec_deny_.begin(), cec_deny_.end(), opcode) != cec_deny_.end()) {
          char buf[80];
          std::snprintf(buf, sizeof buf, "opcode 0x%02X disabled on this executor (5.4 rules 3-4)", opcode);
          bad(buf);
        }
        bool unregistered = false;
        if (cec_la_ < 0) {
          bool is_wake = to == 0 && ((params.empty() && (opcode == 0x04 || opcode == 0x0D)) ||
                                     (opcode == 0x44 && params.size() == 1 && (params[0] == 0x6D || params[0] == 0x40)));
          if (!(is_wake && cec_claim_requested_))
            throw ExecError{E_CEC_UNCONFIGURED, "no logical address held; only the wake message after cec.claim", ""};
          unregistered = true;
        }
        JsonDocument reply_doc;
        std::string msg;
        Err e = hal_.cec_tx(unregistered, to, opcode, params, reply_opcode, timeout_ms, reply_doc, msg);
        if (e) throw ExecError{e, msg, ""};
        if (!reply_doc.isNull()) ro["reply"] = reply_doc.as<JsonVariantConst>();
      } else if (op == "ir.learn") {
        need("ir_rx");
        if (arg_str(a, "action", "start") == "start") {
          int timeout = int(arg_int(a, "timeout_ms", 5000, 100, 30000));
          std::vector<uint32_t> raw;
          std::string msg;
          Err e = hal_.ir_learn(timeout, raw, msg);
          if (e) throw ExecError{e, msg, ""};
          JsonArray ra = ro["raw"].to<JsonArray>();
          for (uint32_t d : raw) ra.add(d);
        }
      } else if (op == "usb.rebind") {
        need("usb_rebind");
        throw ExecError{E_UNSUPPORTED, "usb.rebind not implemented on this executor", ""};
      } else if (op == "hdmi.set" || op == "hdmi.show") {
        need("hdmi_out");
        throw ExecError{E_UNSUPPORTED, op + " not implemented on this executor", ""};
      } else {
        throw ExecError{E_UNSUPPORTED, "unknown op " + op, ""};
      }
      finish_job(ch, nullptr, "", json_of(r));
      return;
    }
  } catch (const ExecError& e) {
    finish_job(ch, e.code, e.msg, e.r_json);
    return;
  }
}

bool Engine::step_job(Channel& ch) {
  Job& j = *ch.job;
  uint64_t now = clock_();
  std::string msg;
  auto sent_json = [&](size_t n) { return j.is_seq ? "{\"sent\":" + std::to_string(n) + "}" : std::string(); };
  int k = int(j.iface);
  uint64_t gap = 1000000ull / uint64_t(std::max(1, cfg_.limits.max_key_hz));

  switch (j.kind) {
    case Job::TAPS: {
      uint32_t mods = j.keys[j.idx].first, usage = j.keys[j.idx].second;
      if (j.phase == 0) {
        if (pressed_once_[k] && now < last_press_[k] + gap) {
          j.next_at = last_press_[k] + gap;
          return false;
        }
        last_press_[k] = now;
        pressed_once_[k] = true;
        Err e;
        if (j.iface == Iface::CONSUMER) {
          auto r = consumer_press(usage);
          e = write_report(j.iface, r.data(), r.size(), msg);
        } else {
          auto r = kbd_press(usage, mods);
          e = write_report(j.iface, r.data(), r.size(), msg);
        }
        if (e) {
          finish_job(ch, e, msg, sent_json(j.idx));
          return true;
        }
        j.phase = 1;
        j.next_at = now + TAP_MS * 1000ull;
        return false;
      }
      Err e;
      if (j.iface == Iface::CONSUMER) {
        auto r = consumer_release();
        e = write_report(j.iface, r.data(), r.size(), msg);
      } else {
        auto r = kbd_release();
        e = write_report(j.iface, r.data(), r.size(), msg);
      }
      if (e) {
        finish_job(ch, e, msg, sent_json(j.idx));
        return true;
      }
      j.idx++;
      if (j.idx == j.keys.size()) {
        finish_job(ch, nullptr, "", sent_json(j.idx));
        return true;
      }
      j.phase = 0;
      j.next_at = now + uint64_t(j.interval_ms) * 1000ull;
      return false;
    }
    case Job::DOWN: {
      if (pressed_once_[k] && now < last_press_[k] + gap) {
        j.next_at = last_press_[k] + gap;
        return false;
      }
      last_press_[k] = now;
      pressed_once_[k] = true;
      uint32_t mods = j.keys[0].first, usage = j.keys[0].second;
      Err e;
      if (j.iface == Iface::CONSUMER) {
        auto r = consumer_press(usage);
        e = write_report(j.iface, r.data(), r.size(), msg);
      } else {
        auto r = kbd_press(usage, mods);
        e = write_report(j.iface, r.data(), r.size(), msg);
      }
      if (e) {
        finish_job(ch, e, msg, "");
        return true;
      }
      held_.erase(std::remove_if(held_.begin(), held_.end(),
                                 [&](const Hold& h) { return h.iface == j.iface && h.usage == usage; }),
                  held_.end());
      held_.push_back(Hold{j.iface, usage, now + uint64_t(j.hold_ms) * 1000ull, j.it.conn});
      finish_job(ch, nullptr, "", "");
      return true;
    }
    case Job::UP: {
      uint32_t usage = j.keys[0].second;
      held_.erase(std::remove_if(held_.begin(), held_.end(),
                                 [&](const Hold& h) { return h.iface == j.iface && h.usage == usage; }),
                  held_.end());
      Err e;
      if (j.iface == Iface::CONSUMER) {
        auto r = consumer_release();
        e = write_report(j.iface, r.data(), r.size(), msg);
      } else {
        auto r = kbd_release();
        e = write_report(j.iface, r.data(), r.size(), msg);
      }
      finish_job(ch, e, msg, "");
      return true;
    }
    case Job::MOUSE: {
      if (j.phase == 0) {
        for (auto& rep : j.mrep) {
          Err e = write_report(Iface::MOUSE, rep.data(), rep.size(), msg);
          if (e) {
            finish_job(ch, e, msg, "");
            return true;
          }
        }
        if (!j.click) {
          finish_job(ch, nullptr, "", "");
          return true;
        }
        j.phase = 1;
        j.next_at = now + TAP_MS * 1000ull;
        return false;
      }
      MouseReport z{};
      Err e = write_report(Iface::MOUSE, z.data(), z.size(), msg);
      finish_job(ch, e, msg, "");
      return true;
    }
    case Job::IR: {
      if (j.phase == 0) {
        Err e = hal_.ir_start(j.carrier, j.duty, j.us, msg);
        if (e) {
          finish_job(ch, e, msg, "");
          return true;
        }
        uint64_t total = 0;
        for (uint32_t d : j.us) total += d;
        if (cfg_.trace) {
          JsonDocument d;
          if (!j.ir_label.empty()) d["code"] = j.ir_label;
          d["carrier_hz"] = j.carrier;
          d["duty_pct"] = j.duty;
          d["n"] = j.us.size();
          JsonArray ua = d["us"].to<JsonArray>();
          for (uint32_t x : j.us) ua.add(x);
          d["t_us"] = now;
          trace_ir_.push_back({now, json_of(d)});
          while (trace_ir_.size() > 8) trace_ir_.pop_front();
        }
        j.deadline = now + total + 250000ull;
        j.phase = 1;
        j.next_at = now;
      }
      Err res = nullptr;
      if (hal_.ir_poll(res, msg)) {
        finish_job(ch, res, msg, "");
        return true;
      }
      if (now > j.deadline) {
        finish_job(ch, E_IR, "ir transmit timed out", "");
        return true;
      }
      j.next_at = now + 2000;
      return false;
    }
    case Job::WOL: {
      Err e = hal_.wol_send(j.mac, msg);
      if (e) {
        finish_job(ch, e, msg, "");
        return true;
      }
      if (++j.sent >= j.count) {
        finish_job(ch, nullptr, "", "");
        return true;
      }
      j.next_at = now + uint64_t(j.wol_interval) * 1000ull;
      return false;
    }
  }
  finish_job(ch, E_INTERNAL, "bad job", "");
  return true;
}

// ---------------------------------------------------------------- poll

void Engine::check_silence(uint64_t now) {
  // Pre-hello connections get 5 s to authenticate.
  for (auto& kv : conns_) {
    Conn& c = *kv.second;
    if (!c.hello && now - c.connected > 5000000ull) c.close = true;
  }
  if (!cfg_.remote_profile) return;
  // 500 ms without frames from the presser releases a held key.
  for (size_t i = 0; i < held_.size();) {
    auto it = conns_.find(held_[i].owner);
    bool silent = it == conns_.end() || now - it->second->last_rx > uint64_t(cfg_.key_silence_ms) * 1000ull;
    if (silent) {
      Iface iface = held_[i].iface;
      held_.erase(held_.begin() + long(i));
      release_iface(iface);
    } else {
      ++i;
    }
  }
  // 2 s without frames drops that connection's queued requests.
  for (auto& kv : conns_) {
    Conn& c = *kv.second;
    if (now - c.last_rx <= uint64_t(cfg_.flush_silence_ms) * 1000ull) continue;
    for (auto& ch : channels_) {
      for (auto it = ch->q.begin(); it != ch->q.end();) {
        if (it->conn == c.id) {
          reply(it->conn, it->id, it->rx, nullptr, E_EXPIRED, "no frames for 2 s (5.10)");
          it = ch->q.erase(it);
        } else {
          ++it;
        }
      }
    }
  }
}

void Engine::poll() {
  uint64_t now = clock_();
  check_silence(now);
  for (size_t i = 0; i < held_.size();) {
    if (now >= held_[i].deadline) {
      Iface iface = held_[i].iface;
      held_.erase(held_.begin() + long(i));
      release_iface(iface);
    } else {
      ++i;
    }
  }
  for (auto& chp : channels_) {
    Channel& ch = *chp;
    for (int guard = 0; guard < 256; ++guard) {
      if (ch.job) {
        if (clock_() < ch.job->next_at) break;
        if (!step_job(ch)) {
          if (ch.job && clock_() < ch.job->next_at) break;
          continue;
        }
        continue;
      }
      if (ch.q.empty()) break;
      Item it = std::move(ch.q.front());
      ch.q.pop_front();
      if (conns_.find(it.conn) == conns_.end()) continue;
      uint64_t t = clock_();
      if (t - it.rx > uint64_t(it.ttl_ms) * 1000ull) {
        reply(it.conn, it.id, it.rx, nullptr, E_EXPIRED,
              "ttl " + std::to_string(it.ttl_ms) + " ms passed before execution");
        continue;
      }
      start_job(ch, std::move(it));
    }
  }
  pump_events();
}

uint64_t Engine::next_wakeup_us() {
  uint64_t now = clock_();
  uint64_t w = now + 50000;  // silence checks
  for (auto& ch : channels_) {
    if (ch->job) w = std::min(w, std::max(now, ch->job->next_at));
    else if (!ch->q.empty()) w = now;
  }
  for (auto& h : held_) w = std::min(w, std::max(now, h.deadline));
  return w;
}

// ---------------------------------------------------------------- events

void Engine::emit(const char* kind, const char* ev, const std::string& djson) {
  uint64_t t = clock_();
  for (auto& kv : conns_) {
    for (auto& sk : kv.second->subs) {
      Sub& s = sk.second;
      if (s.kind != kind) continue;
      if (s.buf.size() == EVENT_BUFFER) {
        s.buf.pop_front();
        s.dropped++;
      }
      s.buf.push_back({ev, djson.empty() ? "{}" : djson, t});
    }
  }
}

void Engine::pump_events() {
  for (auto& kv : conns_) {
    int cid = kv.first;
    for (auto& sk : kv.second->subs) {
      Sub& s = sk.second;
      if (s.dropped) {
        if (can_send_ && !can_send_(cid)) break;
        s.n++;
        std::string f = "{\"k\":\"evt\",\"sub\":" + std::to_string(s.sub) + ",\"n\":" + std::to_string(s.n) +
                        ",\"t_us\":" + std::to_string(clock_()) + ",\"ev\":\"overflow\",\"d\":{\"dropped\":" +
                        std::to_string(s.dropped) + "}}";
        s.dropped = 0;
        send_(cid, f);
      }
      while (!s.buf.empty()) {
        if (can_send_ && !can_send_(cid)) break;
        Sub::Ev e = std::move(s.buf.front());
        s.buf.pop_front();
        s.n++;
        JsonDocument d;
        d["k"] = "evt";
        d["sub"] = s.sub;
        d["n"] = s.n;
        d["t_us"] = e.t;
        d["ev"] = e.ev;
        d["d"] = serialized(e.d);
        send_(cid, json_of(d));
      }
    }
  }
}

}  // namespace rtv
