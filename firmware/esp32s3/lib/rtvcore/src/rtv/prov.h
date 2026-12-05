// BLE provisioning payloads (GATT service 8F2E0001-2A8C-4C1E-9D5A-72656D6F7465,
// layout proposed by the ios lane in docs/impl2/NOTES.md, plus a `key`
// characteristic). Pure JSON handling, so it is unit-tested on the host.
#pragma once
#include <cstdint>
#include <string>

#include "rtv/keystore.h"

namespace rtv {

struct WifiCreds {
  std::string ssid;
  std::string psk;  // empty = open network
};

// `wifi` characteristic: {"ssid":"...","psk":"..."}; ssid 1..32 bytes, psk empty or 8..64.
bool parse_wifi_json(const std::string& json, WifiCreds& out, std::string& err);

// `key` characteristic:
//   {"kid":"phone-a","key":"<64 hex>"}            add or replace (op defaults to "add")
//   {"op":"revoke","kid":"phone-a"}                remove one phone
//   {"op":"clear"}                                 remove every phone
// Returns "ok" or an error word (bad_json, bad_kid, bad_key, keys_full, unknown_kid, bad_op).
std::string apply_key_json(KeyStore& ks, const std::string& json, bool& changed);

struct DeviceInfo {
  std::string id;          // "rtvg-3f2a9c"
  std::string fw;          // "0.1.0"
  std::string pin_sha256;  // hex SHA-256 of the TLS certificate's SPKI DER
  int port = 7878;
  bool kbd = true, mouse = true, consumer = true, ir_tx = true, cec = false, wol = true;
  size_t keys = 0;  // phones already paired
};
std::string info_json(const DeviceInfo& d);

struct ProvStatus {
  std::string state = "idle";  // idle | connecting | connected | failed
  std::string ip;
  int port = 7878;
  std::string err;  // auth | no_ap | dhcp | ...
  std::string key;  // result of the last key write
};
std::string status_json(const ProvStatus& s);

}  // namespace rtv
