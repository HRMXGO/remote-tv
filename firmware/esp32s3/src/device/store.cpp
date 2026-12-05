#include "device/store.h"

#include "esp_log.h"
#include "nvs.h"
#include "nvs_flash.h"

namespace dev {

static const char* TAG = "store";
static const char* NS = "rtv";

bool store_init() {
  esp_err_t err = nvs_flash_init();
  if (err == ESP_ERR_NVS_NO_FREE_PAGES || err == ESP_ERR_NVS_NEW_VERSION_FOUND) {
    ESP_LOGW(TAG, "NVS reformatted (%s)", esp_err_to_name(err));
    nvs_flash_erase();
    err = nvs_flash_init();
  }
  return err == ESP_OK;
}

bool store_get_blob(const char* key, std::vector<uint8_t>& out) {
  nvs_handle_t h;
  if (nvs_open(NS, NVS_READONLY, &h) != ESP_OK) return false;
  size_t n = 0;
  bool ok = nvs_get_blob(h, key, nullptr, &n) == ESP_OK && n > 0;
  if (ok) {
    out.resize(n);
    ok = nvs_get_blob(h, key, out.data(), &n) == ESP_OK;
  }
  nvs_close(h);
  return ok;
}

bool store_set_blob(const char* key, const std::vector<uint8_t>& data) {
  nvs_handle_t h;
  if (nvs_open(NS, NVS_READWRITE, &h) != ESP_OK) return false;
  bool ok = nvs_set_blob(h, key, data.data(), data.size()) == ESP_OK && nvs_commit(h) == ESP_OK;
  nvs_close(h);
  if (!ok) ESP_LOGE(TAG, "write %s failed", key);
  return ok;
}

bool store_get_u32(const char* key, uint32_t& out) {
  nvs_handle_t h;
  if (nvs_open(NS, NVS_READONLY, &h) != ESP_OK) return false;
  bool ok = nvs_get_u32(h, key, &out) == ESP_OK;
  nvs_close(h);
  return ok;
}

bool store_set_u32(const char* key, uint32_t v) {
  nvs_handle_t h;
  if (nvs_open(NS, NVS_READWRITE, &h) != ESP_OK) return false;
  bool ok = nvs_set_u32(h, key, v) == ESP_OK && nvs_commit(h) == ESP_OK;
  nvs_close(h);
  return ok;
}

bool store_erase(const char* key) {
  nvs_handle_t h;
  if (nvs_open(NS, NVS_READWRITE, &h) != ESP_OK) return false;
  esp_err_t e = nvs_erase_key(h, key);
  nvs_commit(h);
  nvs_close(h);
  return e == ESP_OK || e == ESP_ERR_NVS_NOT_FOUND;
}

}  // namespace dev
