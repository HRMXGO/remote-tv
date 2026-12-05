// NVS persistence: TLS identity, phone keys, BLE passkey.
#pragma once
#include <cstdint>
#include <string>
#include <vector>

namespace dev {

bool store_init();
bool store_get_blob(const char* key, std::vector<uint8_t>& out);
bool store_set_blob(const char* key, const std::vector<uint8_t>& data);
bool store_get_u32(const char* key, uint32_t& out);
bool store_set_u32(const char* key, uint32_t v);
bool store_erase(const char* key);

}  // namespace dev
