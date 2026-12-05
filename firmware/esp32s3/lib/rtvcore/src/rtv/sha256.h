// Small SHA-256 / HMAC-SHA256 (FIPS 180-4, RFC 2104). Pure, so the hello
// authentication can be unit-tested on the host without mbedTLS.
#pragma once
#include <array>
#include <cstddef>
#include <cstdint>
#include <string>

namespace rtv {

class Sha256 {
 public:
  Sha256();
  void update(const uint8_t* data, size_t n);
  void update(const std::string& s) { update(reinterpret_cast<const uint8_t*>(s.data()), s.size()); }
  std::array<uint8_t, 32> finish();

 private:
  void block(const uint8_t* p);
  uint32_t h_[8];
  uint8_t buf_[64];
  size_t blen_ = 0;
  uint64_t total_ = 0;
};

std::array<uint8_t, 32> sha256(const uint8_t* data, size_t n);
std::array<uint8_t, 32> hmac_sha256(const uint8_t* key, size_t klen, const uint8_t* msg, size_t mlen);

// Hex helpers.
std::string hex_lower(const uint8_t* p, size_t n);
// Accepts upper/lower case and optional ':' separators. False on bad input or wrong length.
bool parse_hex(const std::string& s, uint8_t* out, size_t n);
// Constant-time equality.
bool ct_equal(const uint8_t* a, const uint8_t* b, size_t n);

}  // namespace rtv
