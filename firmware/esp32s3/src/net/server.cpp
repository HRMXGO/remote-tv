#include "net/server.h"

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <sys/select.h>
#include <sys/socket.h>
#include <unistd.h>

#include <algorithm>
#include <cstring>
#include <vector>

#if defined(MBEDTLS_PSA_CRYPTO_C)
#include <psa/crypto.h>
#endif

namespace rtv::net {

struct Server::Conn {
  int id = 0;
  int fd = -1;
  bool tls = false;
  bool handshaken = false;
  mbedtls_ssl_context ssl;
  FrameDecoder dec;
  std::string out;
  uint64_t opened = 0;
  bool closing = false;  // flush what is queued, then close
  uint64_t closing_since = 0;
  std::string peer;
};

namespace {

constexpr int kErrSend = -0x004E;  // MBEDTLS_ERR_NET_SEND_FAILED
constexpr int kErrRecv = -0x004C;  // MBEDTLS_ERR_NET_RECV_FAILED

int bio_send(void* ctx, const unsigned char* buf, size_t len) {
  int fd = *static_cast<int*>(ctx);
#ifdef MSG_NOSIGNAL
  ssize_t n = ::send(fd, buf, len, MSG_NOSIGNAL);
#else
  ssize_t n = ::send(fd, buf, len, 0);
#endif
  if (n < 0) {
    if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) return MBEDTLS_ERR_SSL_WANT_WRITE;
    return kErrSend;
  }
  return int(n);
}

int bio_recv(void* ctx, unsigned char* buf, size_t len) {
  int fd = *static_cast<int*>(ctx);
  ssize_t n = ::recv(fd, buf, len, 0);
  if (n < 0) {
    if (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR) return MBEDTLS_ERR_SSL_WANT_READ;
    return kErrRecv;
  }
  if (n == 0) return MBEDTLS_ERR_SSL_PEER_CLOSE_NOTIFY;
  return int(n);
}

void set_nonblock(int fd) {
  int fl = fcntl(fd, F_GETFL, 0);
  fcntl(fd, F_SETFL, fl | O_NONBLOCK);
}

}  // namespace

Server::Server(ServerConfig cfg, const Identity* id, ClockFn clock, LogFn log)
    : cfg_(cfg), id_(id), clock_(std::move(clock)), log_(std::move(log)) {
  mbedtls_ssl_config_init(&conf_);
  mbedtls_x509_crt_init(&crt_);
  mbedtls_pk_init(&pk_);
  mbedtls_entropy_init(&entropy_);
  mbedtls_ctr_drbg_init(&drbg_);
}

Server::~Server() {
  stop();
  mbedtls_ssl_config_free(&conf_);
  mbedtls_x509_crt_free(&crt_);
  mbedtls_pk_free(&pk_);
  mbedtls_ctr_drbg_free(&drbg_);
  mbedtls_entropy_free(&entropy_);
}

bool Server::start(std::string& err) {
  if (cfg_.tls) {
#if defined(MBEDTLS_PSA_CRYPTO_C)
    psa_crypto_init();
#endif
    if (!id_) {
      err = "tls needs an identity";
      return false;
    }
    const char* pers = "rtv-server";
    int rc = mbedtls_ctr_drbg_seed(&drbg_, mbedtls_entropy_func, &entropy_,
                                   reinterpret_cast<const unsigned char*>(pers), std::strlen(pers));
    if (!rc) rc = mbedtls_x509_crt_parse_der(&crt_, id_->cert_der.data(), id_->cert_der.size());
    if (!rc)
      rc = mbedtls_pk_parse_key(&pk_, id_->key_der.data(), id_->key_der.size(), nullptr, 0, mbedtls_ctr_drbg_random,
                                &drbg_);
    if (!rc)
      rc = mbedtls_ssl_config_defaults(&conf_, MBEDTLS_SSL_IS_SERVER, MBEDTLS_SSL_TRANSPORT_STREAM,
                                       MBEDTLS_SSL_PRESET_DEFAULT);
    if (rc) {
      char b[16];
      std::snprintf(b, sizeof b, "-0x%04X", unsigned(-rc));
      err = std::string("tls setup failed ") + b;
      return false;
    }
    mbedtls_ssl_conf_rng(&conf_, mbedtls_ctr_drbg_random, &drbg_);
    // TLS 1.2 on both builds so the host simulator behaves like the device
    // (ESP-IDF ships mbedTLS without its TLS 1.3 server by default).
    mbedtls_ssl_conf_min_tls_version(&conf_, MBEDTLS_SSL_VERSION_TLS1_2);
    mbedtls_ssl_conf_max_tls_version(&conf_, MBEDTLS_SSL_VERSION_TLS1_2);
    mbedtls_ssl_conf_authmode(&conf_, MBEDTLS_SSL_VERIFY_NONE);  // clients prove a key in hello
    rc = mbedtls_ssl_conf_own_cert(&conf_, &crt_, &pk_);
    if (rc) {
      err = "own cert rejected";
      return false;
    }
    tls_ready_ = true;
  }
  lfd_ = ::socket(AF_INET, SOCK_STREAM, 0);
  if (lfd_ < 0) {
    err = "socket failed";
    return false;
  }
  int one = 1;
  setsockopt(lfd_, SOL_SOCKET, SO_REUSEADDR, &one, sizeof one);
  sockaddr_in a{};
  a.sin_family = AF_INET;
  a.sin_port = htons(uint16_t(cfg_.port));
  a.sin_addr.s_addr = htonl(INADDR_ANY);
  if (::bind(lfd_, reinterpret_cast<sockaddr*>(&a), sizeof a) < 0 || ::listen(lfd_, 4) < 0) {
    err = std::string("bind/listen failed: ") + std::strerror(errno);
    ::close(lfd_);
    lfd_ = -1;
    return false;
  }
  socklen_t al = sizeof a;
  getsockname(lfd_, reinterpret_cast<sockaddr*>(&a), &al);
  bound_port_ = ntohs(a.sin_port);
  set_nonblock(lfd_);
  return true;
}

void Server::close_all(const char* why) {
  std::vector<int> ids;
  for (auto& kv : conns_) ids.push_back(kv.first);
  for (int id : ids) close_conn(id, why);
}

void Server::stop() {
  close_all("server stopping");
  if (lfd_ >= 0) ::close(lfd_);
  lfd_ = -1;
}

void Server::send(int conn, const std::string& json) {
  auto it = conns_.find(conn);
  if (it == conns_.end()) return;
  Conn& c = *it->second;
  if (!encode_frame(json, c.out)) {
    log_("dropping oversized frame");
    return;
  }
  if (c.out.size() > cfg_.out_limit) c.closing = true;  // peer stopped reading
}

bool Server::can_send(int conn) const {
  auto it = conns_.find(conn);
  return it != conns_.end() && it->second->out.size() < cfg_.evt_highwater;
}

void Server::close_conn(int id, const char* why) {
  auto it = conns_.find(id);
  if (it == conns_.end()) return;
  Conn& c = *it->second;
  if (c.tls) {
    if (c.handshaken) mbedtls_ssl_close_notify(&c.ssl);
    mbedtls_ssl_free(&c.ssl);
  }
  if (c.fd >= 0) ::close(c.fd);
  bool was_open = c.handshaken;
  log_("conn " + std::to_string(id) + " closed: " + why);
  conns_.erase(it);
  if (engine_ && was_open) engine_->on_disconnect(id);
}

void Server::accept_new() {
  while (true) {
    sockaddr_in a{};
    socklen_t al = sizeof a;
    int fd = ::accept(lfd_, reinterpret_cast<sockaddr*>(&a), &al);
    if (fd < 0) return;
    char ip[INET_ADDRSTRLEN] = "?";
    inet_ntop(AF_INET, &a.sin_addr, ip, sizeof ip);
    if (int(conns_.size()) >= cfg_.max_conns) {
      log_(std::string("refusing ") + ip + ": too many connections");
      ::close(fd);
      continue;
    }
    set_nonblock(fd);
    int one = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof one);
#ifdef SO_NOSIGPIPE
    setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, sizeof one);
#endif
    auto c = std::make_unique<Conn>();
    c->id = next_id_++;
    c->fd = fd;
    c->opened = clock_();
    c->peer = ip;
    c->tls = cfg_.tls;
    if (c->tls) {
      mbedtls_ssl_init(&c->ssl);
      if (mbedtls_ssl_setup(&c->ssl, &conf_) != 0) {
        mbedtls_ssl_free(&c->ssl);
        ::close(fd);
        continue;
      }
    } else {
      c->handshaken = true;
    }
    int id = c->id;
    conns_[id] = std::move(c);
    Conn& ref = *conns_[id];
    if (ref.tls) mbedtls_ssl_set_bio(&ref.ssl, &ref.fd, bio_send, bio_recv, nullptr);
    log_("conn " + std::to_string(id) + " from " + ip);
    if (engine_ && ref.handshaken) engine_->on_connect(id);
  }
}

void Server::on_readable(Conn& c) {
  if (c.tls && !c.handshaken) {
    int rc = mbedtls_ssl_handshake(&c.ssl);
    if (rc == MBEDTLS_ERR_SSL_WANT_READ || rc == MBEDTLS_ERR_SSL_WANT_WRITE) return;
    if (rc != 0) {
      char b[16];
      std::snprintf(b, sizeof b, "-0x%04X", unsigned(-rc));
      c.closing = true;
      c.out.clear();
      log_("conn " + std::to_string(c.id) + " handshake failed " + b);
      return;
    }
    c.handshaken = true;
    if (engine_) engine_->on_connect(c.id);
  }
  unsigned char buf[1024];
  while (true) {
    int n;
    if (c.tls) {
      n = mbedtls_ssl_read(&c.ssl, buf, sizeof buf);
      if (n == MBEDTLS_ERR_SSL_WANT_READ || n == MBEDTLS_ERR_SSL_WANT_WRITE) break;
      if (n <= 0) {
        c.closing = true;
        c.out.clear();
        break;
      }
    } else {
      ssize_t r = ::recv(c.fd, buf, sizeof buf, 0);
      if (r < 0 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR)) break;
      if (r <= 0) {
        c.closing = true;
        c.out.clear();
        break;
      }
      n = int(r);
    }
    c.dec.feed(buf, size_t(n));
    std::string body, err;
    while (true) {
      auto st = c.dec.next(body, err);
      if (st == FrameDecoder::Status::NEED_MORE) break;
      if (st == FrameDecoder::Status::ERROR) {
        if (engine_) engine_->on_frame_error(c.id, err);
        c.closing = true;
        return;
      }
      if (engine_) {
        engine_->on_frame(c.id, body);
        if (engine_->wants_close(c.id)) {
          c.closing = true;
          return;
        }
      }
    }
  }
}

void Server::flush_out(Conn& c) {
  while (!c.out.empty()) {
    int n;
    if (c.tls) {
      n = mbedtls_ssl_write(&c.ssl, reinterpret_cast<const unsigned char*>(c.out.data()), c.out.size());
      if (n == MBEDTLS_ERR_SSL_WANT_READ || n == MBEDTLS_ERR_SSL_WANT_WRITE) return;
    } else {
#ifdef MSG_NOSIGNAL
      ssize_t r = ::send(c.fd, c.out.data(), c.out.size(), MSG_NOSIGNAL);
#else
      ssize_t r = ::send(c.fd, c.out.data(), c.out.size(), 0);
#endif
      if (r < 0 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR)) return;
      n = int(r);
    }
    if (n <= 0) {
      c.out.clear();
      c.closing = true;
      return;
    }
    c.out.erase(0, size_t(n));
  }
}

void Server::run_once(uint64_t max_wait_us) {
  uint64_t now = clock_();
  uint64_t wake = now + max_wait_us;
  if (engine_) wake = std::min(wake, engine_->next_wakeup_us());
  uint64_t wait = wake > now ? wake - now : 0;
  fd_set rd, wr;
  FD_ZERO(&rd);
  FD_ZERO(&wr);
  int maxfd = -1;
  if (lfd_ >= 0) {
    FD_SET(lfd_, &rd);
    maxfd = lfd_;
  }
  bool pending_tls = false;
  for (auto& kv : conns_) {
    Conn& c = *kv.second;
    FD_SET(c.fd, &rd);
    if (!c.out.empty()) FD_SET(c.fd, &wr);
    if (c.tls && c.handshaken && mbedtls_ssl_get_bytes_avail(&c.ssl) > 0) pending_tls = true;
    maxfd = std::max(maxfd, c.fd);
  }
  if (pending_tls) wait = 0;
  timeval tv;
  tv.tv_sec = long(wait / 1000000);
  tv.tv_usec = long(wait % 1000000);
  int n = ::select(maxfd + 1, &rd, &wr, nullptr, &tv);
  if (n < 0 && errno != EINTR) {
    FD_ZERO(&rd);
    FD_ZERO(&wr);
  }
  if (n > 0 && lfd_ >= 0 && FD_ISSET(lfd_, &rd)) accept_new();

  std::vector<int> ids;
  for (auto& kv : conns_) ids.push_back(kv.first);
  for (int id : ids) {
    auto it = conns_.find(id);
    if (it == conns_.end()) continue;
    Conn& c = *it->second;
    bool readable = n > 0 && FD_ISSET(c.fd, &rd);
    if (!readable && c.tls && c.handshaken && mbedtls_ssl_get_bytes_avail(&c.ssl) > 0) readable = true;
    if (readable && !c.closing) on_readable(c);
  }
  if (engine_) engine_->poll();
  now = clock_();
  for (int id : ids) {
    auto it = conns_.find(id);
    if (it == conns_.end()) continue;
    Conn& c = *it->second;
    if (!c.handshaken && now - c.opened > uint64_t(cfg_.handshake_ms) * 1000ull) {
      close_conn(id, "handshake timeout");
      continue;
    }
    if (engine_ && c.handshaken && engine_->wants_close(id)) c.closing = true;
    flush_out(c);
    if (c.closing && !c.closing_since) c.closing_since = now;
    if (c.closing && (c.out.empty() || c.out.size() > cfg_.out_limit || now - c.closing_since > 2000000ull))
      close_conn(id, "closing");
  }
}

}  // namespace rtv::net
