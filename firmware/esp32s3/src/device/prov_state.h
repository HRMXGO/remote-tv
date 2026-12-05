// State shared between the BLE host task, Wi-Fi events, the button task and
// the executor task. Everything behind one mutex; the executor task is the
// only writer of the key store (BLE posts key JSON to it).
#pragma once
#include <cstdint>
#include <deque>
#include <functional>
#include <mutex>
#include <string>

#include "rtv/prov.h"

namespace dev {

class ProvState {
 public:
  // Provisioning window (BLE advertising + writes).
  void open_window(uint32_t seconds);
  void close_window();
  bool window_open();
  int64_t window_left_s();

  // status characteristic
  void set_wifi(const std::string& state, const std::string& ip, const std::string& err);
  void set_key_result(const std::string& r);
  std::string status_json();
  // info characteristic
  void set_info(const rtv::DeviceInfo& i);
  void set_key_count(size_t n);
  std::string info_json();

  // BLE -> executor task
  void post_key_json(const std::string& json);
  bool take_key_json(std::string& json);

  // Installed by the BLE module: notify subscribers of status, start/stop advertising.
  std::function<void()> on_status;
  std::function<void(bool)> on_window;

 private:
  std::mutex m_;
  rtv::ProvStatus status_;
  rtv::DeviceInfo info_;
  int64_t window_until_us_ = 0;
  std::deque<std::string> keyq_;
};

extern ProvState g_prov;

}  // namespace dev
