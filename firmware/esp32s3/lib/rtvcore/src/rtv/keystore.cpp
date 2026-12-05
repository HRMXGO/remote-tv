#include "rtv/keystore.h"

#include <cstring>

#include "rtv/sha256.h"

namespace rtv {

bool KeyStore::valid_kid(const std::string& kid) {
  if (kid.empty() || kid.size() > MAX_KID) return false;
  for (char c : kid) {
    bool ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.' ||
              c == '_' || c == '-';
    if (!ok) return false;
  }
  return true;
}

bool KeyStore::add(const std::string& kid, const uint8_t key[32], std::string& err) {
  if (!valid_kid(kid)) {
    err = "bad_kid";
    return false;
  }
  for (auto& s : slots_) {
    if (s.kid == kid) {
      std::memcpy(s.key, key, 32);
      s.gen = next_gen_++;
      return true;
    }
  }
  if (slots_.size() >= MAX) {
    err = "keys_full";
    return false;
  }
  KeySlot s;
  s.kid = kid;
  std::memcpy(s.key, key, 32);
  s.gen = next_gen_++;
  slots_.push_back(s);
  return true;
}

bool KeyStore::revoke(const std::string& kid) {
  for (auto it = slots_.begin(); it != slots_.end(); ++it) {
    if (it->kid == kid) {
      std::memset(it->key, 0, 32);
      slots_.erase(it);
      return true;
    }
  }
  return false;
}

const KeySlot* KeyStore::find(const std::string& kid) const {
  for (auto& s : slots_)
    if (s.kid == kid) return &s;
  return nullptr;
}

std::vector<std::string> KeyStore::kids() const {
  std::vector<std::string> out;
  for (auto& s : slots_) out.push_back(s.kid);
  return out;
}

// Blob: "RTK1" | u8 count | count * (u8 kidlen, kid, 32 key bytes, u32 gen LE)
std::vector<uint8_t> KeyStore::serialize() const {
  std::vector<uint8_t> b = {'R', 'T', 'K', '1', uint8_t(slots_.size())};
  for (auto& s : slots_) {
    b.push_back(uint8_t(s.kid.size()));
    b.insert(b.end(), s.kid.begin(), s.kid.end());
    b.insert(b.end(), s.key, s.key + 32);
    for (int i = 0; i < 4; ++i) b.push_back(uint8_t(s.gen >> (8 * i)));
  }
  return b;
}

bool KeyStore::deserialize(const uint8_t* p, size_t n) {
  if (n < 5 || std::memcmp(p, "RTK1", 4) != 0) return false;
  size_t count = p[4], off = 5;
  if (count > MAX) return false;
  std::vector<KeySlot> slots;
  uint32_t maxgen = 0;
  for (size_t i = 0; i < count; ++i) {
    if (off >= n) return false;
    size_t kl = p[off++];
    if (off + kl + 32 + 4 > n) return false;
    KeySlot s;
    s.kid.assign(reinterpret_cast<const char*>(p + off), kl);
    off += kl;
    if (!valid_kid(s.kid)) return false;
    std::memcpy(s.key, p + off, 32);
    off += 32;
    s.gen = uint32_t(p[off]) | (uint32_t(p[off + 1]) << 8) | (uint32_t(p[off + 2]) << 16) |
            (uint32_t(p[off + 3]) << 24);
    off += 4;
    if (s.gen > maxgen) maxgen = s.gen;
    slots.push_back(s);
  }
  if (off != n) return false;
  slots_ = slots;
  next_gen_ = maxgen + 1;
  return true;
}

std::string hello_auth_message(const std::string& kid, const std::string& nonce) {
  return "rtv-exec-hello-v1|" + kid + "|" + nonce;
}

std::string hello_auth_hex(const uint8_t key[32], const std::string& kid, const std::string& nonce) {
  std::string m = hello_auth_message(kid, nonce);
  auto mac = hmac_sha256(key, 32, reinterpret_cast<const uint8_t*>(m.data()), m.size());
  return hex_lower(mac.data(), mac.size());
}

const char* verify_hello_auth(const KeyStore& ks, const std::string& kid, const std::string& nonce,
                              const std::string& auth_hex) {
  if (nonce.size() < 16 || nonce.size() > 128) return "nonce must be 16..128 chars";
  const KeySlot* s = ks.find(kid);
  uint8_t got[32];
  bool parsed = parse_hex(auth_hex, got, 32);
  // Compute even for unknown kid so timing does not reveal which kids exist.
  static const uint8_t zero[32] = {0};
  std::string m = hello_auth_message(kid, nonce);
  auto want = hmac_sha256(s ? s->key : zero, 32, reinterpret_cast<const uint8_t*>(m.data()), m.size());
  if (!parsed) return "auth must be 64 hex chars";
  if (!s || !ct_equal(got, want.data(), 32)) return "bad key or kid";
  return nullptr;
}

}  // namespace rtv
