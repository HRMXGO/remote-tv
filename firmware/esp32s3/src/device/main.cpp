// Remote TV gadget firmware (addendum 01): an executor only. The phone is the
// brain; this board turns 8.4 requests into USB HID reports and IR, over a
// TLS link it authenticates, and is set up over BLE.
#include <cstdio>
#include <string>

#include "device/ble_prov.h"
#include "device/config.h"
#include "device/hal_esp.h"
#include "device/ir_rmt.h"
#include "device/prov_state.h"
#include "device/store.h"
#include "device/usb_hid.h"
#include "device/wifi.h"
#include "driver/gpio.h"
#include "esp_log.h"
#include "esp_mac.h"
#include "esp_random.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "net/identity.h"
#include "net/server.h"
#include "rtv/engine.h"
#include "rtv/keystore.h"
#include "rtv/prov.h"

namespace {

const char* TAG = "rtv";

rtv::KeyStore g_keys;        // owned by the executor task after boot
rtv::net::Identity g_id;
std::string g_dev_id;
uint32_t g_passkey = 0;
bool g_ir_ok = false;

uint64_t now_us() { return uint64_t(esp_timer_get_time()); }

void load_or_make_identity() {
  std::string err;
  if (dev::store_get_blob("cert", g_id.cert_der) && dev::store_get_blob("key", g_id.key_der) &&
      rtv::net::load_identity(g_id, err)) {
    return;
  }
  ESP_LOGW(TAG, "generating TLS identity (first boot)");
  if (!rtv::net::make_identity(g_dev_id, g_id, err)) {
    ESP_LOGE(TAG, "identity: %s", err.c_str());
    abort();
  }
  dev::store_set_blob("cert", g_id.cert_der);
  dev::store_set_blob("key", g_id.key_der);
}

void load_keys() {
  std::vector<uint8_t> blob;
  if (dev::store_get_blob("keys", blob) && !g_keys.deserialize(blob.data(), blob.size()))
    ESP_LOGE(TAG, "phone key blob corrupt; ignoring");
}

void save_keys() { dev::store_set_blob("keys", g_keys.serialize()); }

void load_passkey() {
  if (dev::store_get_u32("passkey", g_passkey) && g_passkey >= 100000 && g_passkey <= 999999) return;
  g_passkey = 100000 + esp_random() % 900000;  // printed on the label at manufacture
  dev::store_set_u32("passkey", g_passkey);
}

// ------------------------------------------------------------------ executor task

void executor_task(void*) {
  dev::EspHal hal;
  hal.ir_ok = g_ir_ok;
  rtv::EngineConfig cfg;
  cfg.fw = RTV_FW_VERSION;
  cfg.id = g_dev_id;
  cfg.keys = &g_keys;  // always authenticate (plan 5.10: nothing before provisioning)
  cfg.trace = RTV_TRACE;
  rtv::net::ServerConfig scfg;
  scfg.port = RTV_EXEC_PORT;
  scfg.max_conns = RTV_MAX_CONNS;
  rtv::net::Server srv(scfg, &g_id, now_us, [](const std::string& m) { ESP_LOGI("link", "%s", m.c_str()); });
  rtv::Engine eng(
      hal, cfg, now_us, [&srv](int c, const std::string& j) { srv.send(c, j); },
      [&srv](int c) { return srv.can_send(c); });
  srv.attach(&eng);
  std::string err;
  while (!srv.start(err)) {
    ESP_LOGE(TAG, "server: %s; retrying", err.c_str());
    vTaskDelay(pdMS_TO_TICKS(1000));
  }
  ESP_LOGI(TAG, "executor listening on :%d", srv.port());
  while (true) {
    hal.tick();
    std::string kj;
    while (dev::g_prov.take_key_json(kj)) {
      bool changed = false;
      size_t before = g_keys.size();
      std::string r = rtv::apply_key_json(g_keys, kj, changed);
      if (changed) {
        save_keys();
        dev::g_prov.set_key_count(g_keys.size());
        if (g_keys.size() < before || kj.find("\"revoke\"") != std::string::npos) srv.close_all("phone key revoked");
      }
      ESP_LOGI(TAG, "key write: %s (%u phones)", r.c_str(), unsigned(g_keys.size()));
      dev::g_prov.set_key_result(r);
    }
    if (dev::g_prov.window_left_s() == 0) dev::g_prov.close_window();
    srv.run_once(20000);
  }
}

// ------------------------------------------------------------------ button

void button_task(void*) {
  gpio_config_t io = {};
  io.pin_bit_mask = 1ULL << RTV_BUTTON_GPIO;
  io.mode = GPIO_MODE_INPUT;
  io.pull_up_en = GPIO_PULLUP_ENABLE;
  gpio_config(&io);
  int64_t down_at = 0;
  bool warned = false;
  while (true) {
    bool pressed = gpio_get_level(static_cast<gpio_num_t>(RTV_BUTTON_GPIO)) == 0;
    int64_t now = esp_timer_get_time();
    if (pressed && !down_at) {
      down_at = now;
      warned = false;
    } else if (pressed && !warned && now - down_at > int64_t(RTV_FACTORY_HOLD_MS) * 1000) {
      ESP_LOGW(TAG, "release now to erase phone keys and Wi-Fi");
      warned = true;
    } else if (!pressed && down_at) {
      int64_t held_ms = (now - down_at) / 1000;
      down_at = 0;
      if (held_ms >= RTV_FACTORY_HOLD_MS) {
        ESP_LOGW(TAG, "factory reset: phone keys and Wi-Fi erased");
        dev::g_prov.post_key_json("{\"op\":\"clear\"}");
        dev::wifi_forget();
        dev::g_prov.open_window(RTV_BOOT_WINDOW_S);
      } else if (held_ms >= RTV_BUTTON_HOLD_MS) {
        dev::g_prov.open_window(RTV_BUTTON_WINDOW_S);
      }
    }
    vTaskDelay(pdMS_TO_TICKS(20));
  }
}

}  // namespace

extern "C" void app_main(void) {
  if (!dev::store_init()) ESP_LOGE(TAG, "NVS init failed");
  uint8_t mac[6] = {0};
  esp_read_mac(mac, ESP_MAC_WIFI_STA);
  char idbuf[16];
  std::snprintf(idbuf, sizeof idbuf, "rtvg-%02x%02x%02x", mac[3], mac[4], mac[5]);
  g_dev_id = idbuf;

  load_or_make_identity();
  load_keys();
  load_passkey();

  // The serial log doubles as the bench "label".
  ESP_LOGI(TAG, "Remote TV gadget %s fw %s", g_dev_id.c_str(), RTV_FW_VERSION);
  ESP_LOGI(TAG, "pin_sha256 %s", g_id.spki_sha256.c_str());
  ESP_LOGI(TAG, "BLE passkey %06u, %u phone key(s)", unsigned(g_passkey), unsigned(g_keys.size()));

  if (!dev::usb_hid_init()) ESP_LOGE(TAG, "USB HID unavailable");
  g_ir_ok = dev::ir_init(RTV_IR_GPIO);

  rtv::DeviceInfo info;
  info.id = g_dev_id;
  info.fw = RTV_FW_VERSION;
  info.pin_sha256 = g_id.spki_sha256;
  info.port = RTV_EXEC_PORT;
  info.ir_tx = g_ir_ok;
  info.cec = RTV_CEC_ENABLED;
  info.keys = g_keys.size();
  dev::g_prov.set_info(info);

  if (!dev::wifi_init(g_dev_id, RTV_EXEC_PORT)) ESP_LOGE(TAG, "Wi-Fi init failed");
  std::string ble_name = "RemoteTV-" + g_dev_id.substr(5);
  dev::g_prov.on_window = [](bool open) { dev::ble_set_advertising(open); };
  if (!dev::ble_init(ble_name, g_passkey)) ESP_LOGE(TAG, "BLE init failed");
  if (g_keys.size() == 0) dev::g_prov.open_window(RTV_BOOT_WINDOW_S);

  xTaskCreatePinnedToCore(executor_task, "executor", 12288, nullptr, 5, nullptr, 1);
  xTaskCreate(button_task, "button", 3072, nullptr, 3, nullptr);
}
