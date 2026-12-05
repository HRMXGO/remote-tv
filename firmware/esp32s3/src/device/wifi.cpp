#include "device/wifi.h"

#include <cstring>

#include "device/prov_state.h"
#include "esp_event.h"
#include "esp_log.h"
#include "esp_netif.h"
#include "esp_wifi.h"
#include "freertos/FreeRTOS.h"
#include "freertos/timers.h"
#include "mdns.h"

namespace dev {

namespace {
const char* TAG = "wifi";
esp_netif_t* g_netif = nullptr;
TimerHandle_t g_retry = nullptr;
int g_attempt = 0;
std::string g_host;
int g_port = 7878;
bool g_mdns = false;

void retry_cb(TimerHandle_t) { esp_wifi_connect(); }

const char* reason_word(uint8_t r) {
  switch (r) {
    case WIFI_REASON_AUTH_FAIL:
    case WIFI_REASON_4WAY_HANDSHAKE_TIMEOUT:
    case WIFI_REASON_HANDSHAKE_TIMEOUT:
    case WIFI_REASON_AUTH_EXPIRE:
    case WIFI_REASON_MIC_FAILURE:
      return "auth";
    case WIFI_REASON_NO_AP_FOUND:
#ifdef WIFI_REASON_NO_AP_FOUND_W_COMPATIBLE_SECURITY
    case WIFI_REASON_NO_AP_FOUND_W_COMPATIBLE_SECURITY:
    case WIFI_REASON_NO_AP_FOUND_IN_AUTHMODE_THRESHOLD:
    case WIFI_REASON_NO_AP_FOUND_IN_RSSI_THRESHOLD:
#endif
      return "no_ap";
    default:
      return "link";
  }
}

void start_mdns() {
  if (g_mdns) return;
  if (mdns_init() != ESP_OK) return;
  mdns_hostname_set(g_host.c_str());
  mdns_instance_name_set("Remote TV gadget");
  mdns_txt_item_t txt[] = {{"proto", "1"}, {"id", g_host.c_str()}};
  mdns_service_add(nullptr, "_rtv-exec", "_tcp", uint16_t(g_port), txt, 2);
  g_mdns = true;
}

void on_event(void*, esp_event_base_t base, int32_t id, void* data) {
  if (base == WIFI_EVENT && id == WIFI_EVENT_STA_START) {
    if (wifi_has_credentials()) {
      g_prov.set_wifi("connecting", "", "");
      esp_wifi_connect();
    }
  } else if (base == WIFI_EVENT && id == WIFI_EVENT_STA_DISCONNECTED) {
    auto* ev = static_cast<wifi_event_sta_disconnected_t*>(data);
    const char* why = reason_word(ev->reason);
    ESP_LOGW(TAG, "disconnected (reason %d: %s)", ev->reason, why);
    g_prov.set_wifi("failed", "", why);
    if (!wifi_has_credentials()) return;
    // Backoff 1, 2, 4 ... 30 s.
    int delay_s = 1 << (g_attempt < 5 ? g_attempt : 5);
    if (delay_s > 30) delay_s = 30;
    ++g_attempt;
    xTimerChangePeriod(g_retry, pdMS_TO_TICKS(delay_s * 1000), 0);
    xTimerStart(g_retry, 0);
  } else if (base == IP_EVENT && id == IP_EVENT_STA_GOT_IP) {
    auto* ev = static_cast<ip_event_got_ip_t*>(data);
    char ip[16];
    snprintf(ip, sizeof ip, IPSTR, IP2STR(&ev->ip_info.ip));
    ESP_LOGI(TAG, "got ip %s", ip);
    g_attempt = 0;
    g_prov.set_wifi("connected", ip, "");
    start_mdns();
  }
}
}  // namespace

bool wifi_init(const std::string& hostname, int exec_port) {
  g_host = hostname;
  g_port = exec_port;
  ESP_ERROR_CHECK(esp_netif_init());
  ESP_ERROR_CHECK(esp_event_loop_create_default());
  g_netif = esp_netif_create_default_wifi_sta();
  esp_netif_set_hostname(g_netif, hostname.c_str());
  wifi_init_config_t cfg = WIFI_INIT_CONFIG_DEFAULT();
  if (esp_wifi_init(&cfg) != ESP_OK) return false;
  esp_wifi_set_storage(WIFI_STORAGE_FLASH);
  esp_event_handler_register(WIFI_EVENT, ESP_EVENT_ANY_ID, on_event, nullptr);
  esp_event_handler_register(IP_EVENT, IP_EVENT_STA_GOT_IP, on_event, nullptr);
  g_retry = xTimerCreate("wifi_retry", pdMS_TO_TICKS(1000), pdFALSE, nullptr, retry_cb);
  esp_wifi_set_mode(WIFI_MODE_STA);
  esp_wifi_set_ps(WIFI_PS_MIN_MODEM);  // required with BLE coexistence
  return esp_wifi_start() == ESP_OK;
}

bool wifi_has_credentials() {
  wifi_config_t c = {};
  if (esp_wifi_get_config(WIFI_IF_STA, &c) != ESP_OK) return false;
  return c.sta.ssid[0] != 0;
}

void wifi_set_credentials(const std::string& ssid, const std::string& psk) {
  wifi_config_t c = {};
  std::strncpy(reinterpret_cast<char*>(c.sta.ssid), ssid.c_str(), sizeof c.sta.ssid);
  std::strncpy(reinterpret_cast<char*>(c.sta.password), psk.c_str(), sizeof c.sta.password);
  c.sta.threshold.authmode = psk.empty() ? WIFI_AUTH_OPEN : WIFI_AUTH_WPA2_PSK;
  c.sta.pmf_cfg.capable = true;
  c.sta.pmf_cfg.required = false;
  esp_wifi_disconnect();
  if (esp_wifi_set_config(WIFI_IF_STA, &c) != ESP_OK) {
    g_prov.set_wifi("failed", "", "config");
    return;
  }
  g_attempt = 0;
  g_prov.set_wifi("connecting", "", "");
  esp_wifi_connect();
}

void wifi_forget() {
  esp_wifi_disconnect();
  wifi_config_t c = {};
  esp_wifi_set_config(WIFI_IF_STA, &c);
  g_prov.set_wifi("idle", "", "");
}

}  // namespace dev
