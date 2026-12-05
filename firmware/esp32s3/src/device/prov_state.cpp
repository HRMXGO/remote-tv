#include "device/prov_state.h"

#include "esp_log.h"
#include "esp_timer.h"

namespace dev {

ProvState g_prov;
static const char* TAG = "prov";

void ProvState::open_window(uint32_t seconds) {
  {
    std::lock_guard<std::mutex> l(m_);
    window_until_us_ = esp_timer_get_time() + int64_t(seconds) * 1000000;
  }
  ESP_LOGI(TAG, "provisioning window open for %u s", unsigned(seconds));
  if (on_window) on_window(true);
}

void ProvState::close_window() {
  bool was;
  {
    std::lock_guard<std::mutex> l(m_);
    was = window_until_us_ != 0;
    window_until_us_ = 0;
  }
  if (was) {
    ESP_LOGI(TAG, "provisioning window closed");
    if (on_window) on_window(false);
  }
}

bool ProvState::window_open() {
  std::lock_guard<std::mutex> l(m_);
  return window_until_us_ != 0 && esp_timer_get_time() < window_until_us_;
}

int64_t ProvState::window_left_s() {
  std::lock_guard<std::mutex> l(m_);
  if (!window_until_us_) return 0;
  int64_t left = window_until_us_ - esp_timer_get_time();
  return left > 0 ? left / 1000000 : 0;
}

void ProvState::set_wifi(const std::string& state, const std::string& ip, const std::string& err) {
  {
    std::lock_guard<std::mutex> l(m_);
    status_.state = state;
    status_.ip = ip;
    status_.err = err;
  }
  if (on_status) on_status();
}

void ProvState::set_key_result(const std::string& r) {
  {
    std::lock_guard<std::mutex> l(m_);
    status_.key = r;
  }
  if (on_status) on_status();
}

std::string ProvState::status_json() {
  std::lock_guard<std::mutex> l(m_);
  return rtv::status_json(status_);
}

void ProvState::set_info(const rtv::DeviceInfo& i) {
  std::lock_guard<std::mutex> l(m_);
  info_ = i;
  status_.port = i.port;
}

void ProvState::set_key_count(size_t n) {
  std::lock_guard<std::mutex> l(m_);
  info_.keys = n;
}

std::string ProvState::info_json() {
  std::lock_guard<std::mutex> l(m_);
  return rtv::info_json(info_);
}

void ProvState::post_key_json(const std::string& json) {
  std::lock_guard<std::mutex> l(m_);
  if (keyq_.size() < 8) keyq_.push_back(json);
}

bool ProvState::take_key_json(std::string& json) {
  std::lock_guard<std::mutex> l(m_);
  if (keyq_.empty()) return false;
  json = std::move(keyq_.front());
  keyq_.pop_front();
  return true;
}

}  // namespace dev
