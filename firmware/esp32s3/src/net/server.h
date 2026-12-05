// Executor link server (plan v4 5.10 remote profile): TCP port 7878, TLS 1.2
// with the gadget's own certificate (pinned by the phone), 8.4 frames inside,
// client authentication in `hello` (rtv/keystore.h). Single-threaded,
// non-blocking BSD sockets + select(), so the same code runs on lwIP (ESP32-S3)
// and on the host simulator.
#pragma once
#include <mbedtls/ctr_drbg.h>
#include <mbedtls/entropy.h>
#include <mbedtls/pk.h>
#include <mbedtls/ssl.h>
#include <mbedtls/x509_crt.h>

#include <cstdint>
#include <functional>
#include <map>
#include <memory>
#include <string>

#include "net/identity.h"
#include "rtv/engine.h"
#include "rtv/framing.h"

namespace rtv::net {

struct ServerConfig {
  int port = 7878;
  bool tls = true;          // false only on the host simulator (--plain)
  int max_conns = 3;        // one per phone + a spare for reconnect overlap; ~35 KB each on the S3
  size_t out_limit = 64 * 1024;   // a peer that stops reading is dropped
  size_t evt_highwater = 8 * 1024;  // events wait (and may overflow) above this
  uint32_t handshake_ms = 5000;
};

class Server {
 public:
  using ClockFn = std::function<uint64_t()>;
  using LogFn = std::function<void(const std::string&)>;

  Server(ServerConfig cfg, const Identity* id, ClockFn clock, LogFn log);
  ~Server();
  bool start(std::string& err);
  void attach(Engine* e) { engine_ = e; }
  // One select() round, at most max_wait_us. Runs engine->poll().
  void run_once(uint64_t max_wait_us);
  void stop();
  // Drop every session (after a phone key is revoked).
  void close_all(const char* why);

  // Engine callbacks.
  void send(int conn, const std::string& json);
  bool can_send(int conn) const;
  size_t conn_count() const { return conns_.size(); }
  int port() const { return bound_port_; }

 private:
  struct Conn;
  void accept_new();
  void on_readable(Conn& c);
  void flush_out(Conn& c);
  void close_conn(int id, const char* why);

  ServerConfig cfg_;
  const Identity* id_;
  ClockFn clock_;
  LogFn log_;
  Engine* engine_ = nullptr;
  int lfd_ = -1;
  int bound_port_ = 0;
  int next_id_ = 1;
  std::map<int, std::unique_ptr<Conn>> conns_;
  bool tls_ready_ = false;
  mbedtls_ssl_config conf_;
  mbedtls_x509_crt crt_;
  mbedtls_pk_context pk_;
  mbedtls_entropy_context entropy_;
  mbedtls_ctr_drbg_context drbg_;
};

}  // namespace rtv::net
