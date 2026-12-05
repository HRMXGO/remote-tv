// rtv::Hal on the ESP32-S3: TinyUSB HID, RMT IR, lwIP Wake-on-LAN.
#pragma once
#include <string>

#include "rtv/hal.h"

namespace dev {

class EspHal : public rtv::Hal {
 public:
  const char* backend_name() const override { return "esp32s3"; }
  rtv::Caps caps() const override;
  std::string usb_state() override;
  rtv::Err hid_write(rtv::Iface iface, const uint8_t* report, size_t n, std::string& msg) override;
  rtv::Err ir_start(uint32_t carrier_hz, uint32_t duty_pct, const std::vector<uint32_t>& us,
                    std::string& msg) override;
  bool ir_poll(rtv::Err& result, std::string& msg) override;
  rtv::Err wol_send(const uint8_t mac[6], std::string& msg) override;
  void status_extra(JsonObject out) override;
  void health_extra(JsonObject out) override;

  // Called from the executor loop: emits usb.state events on change.
  void tick();

  bool ir_ok = false;

 private:
  std::string last_usb_;
};

}  // namespace dev
