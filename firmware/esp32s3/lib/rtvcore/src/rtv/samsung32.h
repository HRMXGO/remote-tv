// Samsung32 IR timing generator (plan v4 5.7), identical to
// hub/remotetv_exec/ir.py, plus packing into RMT symbols for the ESP32-S3.
#pragma once
#include <cstdint>
#include <string>
#include <vector>

namespace rtv {

inline constexpr uint32_t SAMSUNG_CARRIER_HZ = 38000;
inline constexpr uint32_t SAMSUNG_DUTY_PCT = 33;
inline constexpr uint32_t HDR_MARK = 4480;
inline constexpr uint32_t HDR_SPACE = 4480;
inline constexpr uint32_t BIT_MARK = 560;
inline constexpr uint32_t ONE_SPACE = 1680;
inline constexpr uint32_t ZERO_SPACE = 560;
inline constexpr uint32_t FRAME_PERIOD_US = 108000;
inline constexpr uint32_t MIN_GAP_US = 20000;

// 67 durations: header mark/space, 32 bits MSB first, closing mark.
std::vector<uint32_t> samsung32_frame(uint32_t code);
// Frame plus `repeat` copies, each starting FRAME_PERIOD_US after the last.
std::vector<uint32_t> samsung32(uint32_t code, int repeat);
// "0xE0E09966", "E0E09966", " 0xe0e09966 " -> value. False if not 32-bit hex.
bool parse_samsung_code(const std::string& s, uint32_t& out);

// One RMT symbol = two (level, duration) halves; durations in ticks of 1 us.
struct RmtSym {
  uint16_t d0;
  uint8_t l0;
  uint16_t d1;
  uint8_t l1;
};
inline constexpr uint32_t RMT_MAX_TICKS = 32767;  // 15-bit duration field

// Alternating mark/space durations (mark first) -> RMT symbols. Durations
// longer than RMT_MAX_TICKS are split into several halves of the same level.
// An odd half-count is padded with a zero-length low half, which also ends
// the transmission.
std::vector<RmtSym> pack_rmt(const std::vector<uint32_t>& us);

}  // namespace rtv
