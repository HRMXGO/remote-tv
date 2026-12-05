// Executor protocol engine (plan v4 8.4, 5.9, 5.10, 5.4), a port of
// hub/remotetv_exec/server.py to a single-threaded, non-blocking state machine:
// the transport feeds frames in with on_frame(), calls poll() whenever the
// clock may have moved (at least every next_wakeup_us()), and sends whatever
// the engine hands to the SendFn.
//
// Rules (same as the Python executor):
// - frames req/res/evt; `seq` strictly increasing per connection (E_SEQ);
//   `hello` first (E_PROTO); with a KeyStore, `hello` must also carry a valid
//   kid/nonce/auth (E_PROTO "auth: ...", then the connection is closed).
// - one FIFO queue per channel (hid, cec, ir, ctl), depth 32 (E_BUSY);
//   `ttl_ms` from `rx_us` on this clock; expired at dequeue -> E_EXPIRED.
// - key pacing at max_key_hz, hold cap max_hold_ms (E_RATE); taps are 30 ms.
// - CEC safety rules of 5.4; all keys released on disconnect and on flush.
// - events: per-subscription 256-event buffer, drop-oldest, `overflow` event.
// Remote profile (5.10), on unless disabled: 500 ms without frames from the
// connection that pressed a key releases it; 2 s without frames drops that
// connection's queued requests (E_EXPIRED "no heartbeat").
#pragma once
#include <ArduinoJson.h>

#include <cstdint>
#include <deque>
#include <functional>
#include <map>
#include <memory>
#include <string>
#include <vector>

#include "rtv/errors.h"
#include "rtv/hal.h"
#include "rtv/keystore.h"

namespace rtv {

inline constexpr int PROTO_VERSION = 1;
inline constexpr size_t QUEUE_DEPTH = 32;
inline constexpr size_t EVENT_BUFFER = 256;
inline constexpr uint32_t DEFAULT_TTL_MS = 1500;
inline constexpr uint32_t TAP_MS = 30;
inline constexpr size_t TRACE_DEPTH = 64;

struct Limits {
  int max_key_hz = 25;
  int max_hold_ms = 5000;
  int max_seq = 64;
};

struct EngineConfig {
  Limits limits;
  bool remote_profile = true;
  uint32_t key_silence_ms = 500;
  uint32_t flush_silence_ms = 2000;
  const KeyStore* keys = nullptr;  // nullptr: no client authentication (host dev only)
  std::string fw = "0.1.0";
  std::string id = "rtvg-000000";
  bool trace = false;                    // enables sys.trace (dev builds, simulator)
  std::vector<int> cec_allow;            // opcodes allowed despite the default deny list
};

class Engine {
 public:
  using SendFn = std::function<void(int conn, const std::string& json)>;
  using CanSendFn = std::function<bool(int conn)>;
  using ClockFn = std::function<uint64_t()>;

  Engine(Hal& hal, EngineConfig cfg, ClockFn clock, SendFn send, CanSendFn can_send = nullptr);
  ~Engine();

  void on_connect(int conn);
  void on_disconnect(int conn);
  // A complete frame body (JSON text).
  void on_frame(int conn, const std::string& body);
  // The transport could not decode the stream; reply E_PROTO. Caller closes.
  void on_frame_error(int conn, const std::string& why);
  // True once the engine wants this connection closed (after auth failure).
  bool wants_close(int conn) const;

  // Advance queues, timers and event delivery.
  void poll();
  // Absolute time (engine clock) by which poll() should run again.
  uint64_t next_wakeup_us();

  // For the HAL's sink and for tests.
  void emit(const char* kind, const char* ev, const std::string& djson);

  size_t queue_len(const char* ch) const;
  size_t connections() const { return conns_.size(); }
  size_t held_keys() const { return held_.size(); }

 private:
  struct Item;
  struct Job;
  struct Sub;
  struct Conn;
  struct Channel;
  struct Hold {
    Iface iface;
    uint32_t usage;
    uint64_t deadline;
    int owner;
  };
  struct TraceEntry {
    uint64_t t;
    std::string json;
  };

  void reply(int conn, const std::string& id, uint64_t rx, const JsonDocument* r, Err err,
             const std::string& msg, const std::string& r_json = "");
  void inline_op(Conn& c, const std::string& op, JsonObjectConst a, JsonObject r);
  void start_job(Channel& ch, Item&& it);
  bool step_job(Channel& ch);  // true when the job finished
  void finish_job(Channel& ch, Err err, const std::string& msg, const std::string& r_json);
  void need(const char* cap) const;
  Err write_report(Iface iface, const uint8_t* p, size_t n, std::string& msg);
  void release_iface(Iface iface);
  void release_all();
  size_t flush_all();
  void pump_events();
  void check_silence(uint64_t now);
  void trace_hid(Iface iface, const uint8_t* p, size_t n);

  Hal& hal_;
  EngineConfig cfg_;
  ClockFn clock_;
  SendFn send_;
  CanSendFn can_send_;
  std::map<int, std::unique_ptr<Conn>> conns_;
  std::vector<std::unique_ptr<Channel>> channels_;  // hid, cec, ir, ctl
  std::vector<Hold> held_;
  uint64_t last_press_[3] = {0, 0, 0};
  bool pressed_once_[3] = {false, false, false};
  int next_sub_ = 0;
  int cec_la_ = -1;
  bool cec_claim_requested_ = false;
  std::vector<int> cec_deny_;
  std::deque<TraceEntry> trace_hid_, trace_ir_;
  uint64_t started_us_ = 0;
};

}  // namespace rtv
