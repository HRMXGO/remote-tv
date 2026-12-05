#include "device/ir_rmt.h"

#include "driver/rmt_encoder.h"
#include "driver/rmt_tx.h"
#include "esp_log.h"
#include "rtv/samsung32.h"

namespace {
const char* TAG = "ir";
rmt_channel_handle_t g_chan = nullptr;
rmt_encoder_handle_t g_enc = nullptr;
std::vector<rmt_symbol_word_t> g_syms;  // must outlive the transmission
uint32_t g_carrier = 0, g_duty = 0;
bool g_busy = false;
}  // namespace

namespace dev {

bool ir_init(int gpio) {
  rmt_tx_channel_config_t cfg = {};
  cfg.gpio_num = static_cast<gpio_num_t>(gpio);
  cfg.clk_src = RMT_CLK_SRC_DEFAULT;
  cfg.resolution_hz = 1000000;  // 1 tick = 1 us
  cfg.mem_block_symbols = 96;   // two blocks; the driver refills longer frames
  cfg.trans_queue_depth = 2;
  esp_err_t e = rmt_new_tx_channel(&cfg, &g_chan);
  if (e == ESP_OK) {
    rmt_copy_encoder_config_t ec = {};
    e = rmt_new_copy_encoder(&ec, &g_enc);
  }
  if (e == ESP_OK) e = rmt_enable(g_chan);
  if (e != ESP_OK) {
    ESP_LOGE(TAG, "rmt init: %s", esp_err_to_name(e));
    return false;
  }
  return true;
}

rtv::Err ir_start(uint32_t carrier_hz, uint32_t duty_pct, const std::vector<uint32_t>& us, std::string& msg) {
  if (!g_chan) {
    msg = "ir not initialised";
    return rtv::E_IR;
  }
  if (g_busy) {
    msg = "ir busy";
    return rtv::E_IR;
  }
  if (carrier_hz != g_carrier || duty_pct != g_duty) {
    rmt_disable(g_chan);
    rmt_carrier_config_t cc = {};
    cc.frequency_hz = carrier_hz;
    cc.duty_cycle = float(duty_pct) / 100.0f;
    cc.flags.polarity_active_low = false;
    esp_err_t e = rmt_apply_carrier(g_chan, &cc);
    rmt_enable(g_chan);
    if (e != ESP_OK) {
      msg = std::string("carrier: ") + esp_err_to_name(e);
      return rtv::E_IR;
    }
    g_carrier = carrier_hz;
    g_duty = duty_pct;
  }
  auto packed = rtv::pack_rmt(us);
  g_syms.resize(packed.size());
  for (size_t i = 0; i < packed.size(); ++i) {
    g_syms[i].duration0 = packed[i].d0;
    g_syms[i].level0 = packed[i].l0;
    g_syms[i].duration1 = packed[i].d1;
    g_syms[i].level1 = packed[i].l1;
  }
  rmt_transmit_config_t tc = {};
  tc.loop_count = 0;
  tc.flags.eot_level = 0;  // LED off afterwards
  esp_err_t e = rmt_transmit(g_chan, g_enc, g_syms.data(), g_syms.size() * sizeof(rmt_symbol_word_t), &tc);
  if (e != ESP_OK) {
    msg = std::string("rmt_transmit: ") + esp_err_to_name(e);
    return rtv::E_IR;
  }
  g_busy = true;
  return nullptr;
}

bool ir_poll(rtv::Err& r, std::string& msg) {
  if (!g_busy) {
    r = nullptr;
    return true;
  }
  esp_err_t e = rmt_tx_wait_all_done(g_chan, 0);
  if (e == ESP_ERR_TIMEOUT) return false;
  g_busy = false;
  if (e != ESP_OK) {
    msg = std::string("rmt: ") + esp_err_to_name(e);
    r = rtv::E_IR;
  } else {
    r = nullptr;
  }
  return true;
}

}  // namespace dev
