// The gadget's TLS identity: an ECDSA P-256 key and a self-signed certificate,
// generated on the device at first boot (never baked into an image, plan v4
// 9.1) and pinned by the phone through the SHA-256 of its SubjectPublicKeyInfo
// (shown over BLE as `pin_sha256`, docs/impl2/NOTES.md). mbedTLS 3.6, shared by
// the device build and the host simulator.
#pragma once
#include <cstdint>
#include <string>
#include <vector>

namespace rtv::net {

struct Identity {
  std::vector<uint8_t> cert_der;
  std::vector<uint8_t> key_der;
  std::string spki_sha256;  // lowercase hex
};

// New key + self-signed certificate with CN=<cn>.
bool make_identity(const std::string& cn, Identity& out, std::string& err);
// Fill spki_sha256 from cert_der; also checks that cert and key parse.
bool load_identity(Identity& id, std::string& err);
// 32 random bytes from the platform RNG (via mbedTLS entropy + CTR-DRBG).
bool random_bytes(uint8_t* out, size_t n);

}  // namespace rtv::net
