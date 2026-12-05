#include "device/hal_esp.h"

#include <arpa/inet.h>
#include <sys/socket.h>
#include <unistd.h>

#include <cstring>

#include "device/config.h"
#include "device/ir_rmt.h"
#include "device/usb_hid.h"
#include "driver/temperature_sensor.h"
#include "esp_heap_caps.h"
#include "esp_system.h"
#include "esp_wifi.h"

namespace dev {

namespace {
temperature_sensor_handle_t g_temp = nullptr;

float read_temp() {
  if (!g_temp) {
    temperature_sensor_config_t cfg = TEMPERATURE_SENSOR_CONFIG_DEFAULT(-10, 80);
    if (temperature_sensor_install(&cfg, &g_temp) != ESP_OK) return -1000;
    temperature_sensor_enable(g_temp);
  }
  float c = -1000;
  temperature_sensor_get_celsius(g_temp, &c);
  return c;
}

const char* reset_reason() {
  switch (esp_reset_reason()) {
    case ESP_RST_POWERON: return "poweron";
    case ESP_RST_SW: return "software";
    case ESP_RST_PANIC: return "panic";
    case ESP_RST_INT_WDT: return "int_wdt";
    case ESP_RST_TASK_WDT: return "task_wdt";
    case ESP_RST_WDT: return "wdt";
    case ESP_RST_BROWNOUT: return "brownout";
    case ESP_RST_DEEPSLEEP: return "deepsleep";
    default: return "other";
  }
}
}  // namespace

rtv::Caps EspHal::caps() const {
  rtv::Caps c;
  c.kbd = c.mouse = c.consumer = true;
  c.ir_tx = ir_ok;
  c.wol = true;
  c.cec = RTV_CEC_ENABLED;  // isolated CEC front end not fitted (plan 5.11)
  return c;
}

std::string EspHal::usb_state() { return usb_hid_state(); }

rtv::Err EspHal::hid_write(rtv::Iface iface, const uint8_t* report, size_t n, std::string& msg) {
  return usb_hid_send(iface, report, n, msg);
}

rtv::Err EspHal::ir_start(uint32_t carrier_hz, uint32_t duty_pct, const std::vector<uint32_t>& us, std::string& msg) {
  return dev::ir_start(carrier_hz, duty_pct, us, msg);
}

bool EspHal::ir_poll(rtv::Err& result, std::string& msg) { return dev::ir_poll(result, msg); }

rtv::Err EspHal::wol_send(const uint8_t mac[6], std::string& msg) {
  uint8_t pkt[102];
  std::memset(pkt, 0xFF, 6);
  for (int i = 0; i < 16; ++i) std::memcpy(pkt + 6 + 6 * i, mac, 6);
  int s = ::socket(AF_INET, SOCK_DGRAM, 0);
  if (s < 0) {
    msg = "socket failed";
    return rtv::E_INTERNAL;
  }
  int one = 1;
  setsockopt(s, SOL_SOCKET, SO_BROADCAST, &one, sizeof one);
  sockaddr_in a{};
  a.sin_family = AF_INET;
  a.sin_port = htons(9);
  a.sin_addr.s_addr = htonl(INADDR_BROADCAST);
  ssize_t n = ::sendto(s, pkt, sizeof pkt, 0, reinterpret_cast<sockaddr*>(&a), sizeof a);
  ::close(s);
  if (n != ssize_t(sizeof pkt)) {
    msg = "sendto failed (no Wi-Fi?)";
    return rtv::E_INTERNAL;
  }
  return nullptr;
}

void EspHal::status_extra(JsonObject out) {
  out["temp_c"] = read_temp();
  out["throttled"] = "0x0";
}

void EspHal::health_extra(JsonObject out) {
  out["heap_free"] = esp_get_free_heap_size();
  out["heap_min"] = esp_get_minimum_free_heap_size();
  out["temp_c"] = read_temp();
  out["reset_reason"] = reset_reason();
  wifi_ap_record_t ap;
  if (esp_wifi_sta_get_ap_info(&ap) == ESP_OK) out["wifi_rssi"] = ap.rssi;
  else out["wifi_rssi"] = nullptr;
}

void EspHal::tick() {
  std::string s = usb_hid_state();
  if (s != last_usb_) {
    bool first = last_usb_.empty();
    last_usb_ = s;
    if (!first && sink_) sink_("status", "usb.state", "{\"state\":\"" + s + "\"}");
  }
}

}  // namespace dev
