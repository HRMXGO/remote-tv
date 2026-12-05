// Per-phone client keys (plan v4 5.10: 256-bit key set at provisioning;
// addendum 01 section 4: each phone is its own brain, so each gets its own key).
// Up to KeyStore::MAX entries, each revocable. Persisted as an opaque blob (NVS).
//
// Client authentication on the executor link (TLS with the gadget's pinned
// certificate first, then this, inside `hello`):
//   a.kid   = the key id the phone chose when it wrote its key over BLE
//   a.nonce = 16..128 chars chosen by the phone, fresh per connection
//   a.auth  = lowercase hex HMAC-SHA256(key, "rtv-exec-hello-v1|" + kid + "|" + nonce)
#pragma once
#include <cstdint>
#include <string>
#include <vector>

namespace rtv {

struct KeySlot {
  std::string kid;
  uint8_t key[32];
  uint32_t gen;  // insertion order, for listing
};

class KeyStore {
 public:
  static constexpr size_t MAX = 4;
  static constexpr size_t MAX_KID = 16;

  // kid: 1..16 of [A-Za-z0-9._-]. Same kid replaces. Full -> false, err "keys_full".
  bool add(const std::string& kid, const uint8_t key[32], std::string& err);
  bool revoke(const std::string& kid);
  void clear() { slots_.clear(); }
  const KeySlot* find(const std::string& kid) const;
  size_t size() const { return slots_.size(); }
  std::vector<std::string> kids() const;

  std::vector<uint8_t> serialize() const;
  bool deserialize(const uint8_t* p, size_t n);

  static bool valid_kid(const std::string& kid);

 private:
  std::vector<KeySlot> slots_;
  uint32_t next_gen_ = 1;
};

std::string hello_auth_message(const std::string& kid, const std::string& nonce);
std::string hello_auth_hex(const uint8_t key[32], const std::string& kid, const std::string& nonce);
// Returns nullptr on success, else a short reason.
const char* verify_hello_auth(const KeyStore& ks, const std::string& kid, const std::string& nonce,
                              const std::string& auth_hex);

}  // namespace rtv
