// BLE provisioning (NimBLE): GATT service 8F2E0001-2A8C-4C1E-9D5A-72656D6F7465
//   0002 info   read  (encrypted + authenticated link)  JSON rtv::info_json
//   0003 wifi   write (encrypted + authenticated, window) {"ssid","psk"}
//   0004 status read + notify                            JSON rtv::status_json
//   0005 key    write (encrypted + authenticated, window) see rtv/prov.h
// Advertises as RemoteTV-<6 hex> only while the provisioning window is open.
// Pairing: LE Secure Connections, bonding, static 6-digit passkey (DisplayOnly).
#pragma once
#include <cstdint>
#include <string>

namespace dev {

bool ble_init(const std::string& name, uint32_t passkey);
void ble_set_advertising(bool on);
void ble_notify_status();

}  // namespace dev
