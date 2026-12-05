#include "rtv/samsung32.h"

#include <cctype>

namespace rtv {

std::vector<uint32_t> samsung32_frame(uint32_t code) {
  std::vector<uint32_t> us;
  us.reserve(67);
  us.push_back(HDR_MARK);
  us.push_back(HDR_SPACE);
  for (int i = 31; i >= 0; --i) {
    us.push_back(BIT_MARK);
    us.push_back(((code >> i) & 1u) ? ONE_SPACE : ZERO_SPACE);
  }
  us.push_back(BIT_MARK);
  return us;
}

std::vector<uint32_t> samsung32(uint32_t code, int repeat) {
  std::vector<uint32_t> frame = samsung32_frame(code);
  uint64_t sum = 0;
  for (uint32_t d : frame) sum += d;
  uint32_t gap = FRAME_PERIOD_US > sum ? uint32_t(FRAME_PERIOD_US - sum) : 0;
  if (gap < MIN_GAP_US) gap = MIN_GAP_US;
  std::vector<uint32_t> out(frame);
  for (int r = 0; r < repeat; ++r) {
    out.push_back(gap);
    out.insert(out.end(), frame.begin(), frame.end());
  }
  return out;
}

bool parse_samsung_code(const std::string& in, uint32_t& out) {
  size_t b = 0, e = in.size();
  while (b < e && std::isspace(static_cast<unsigned char>(in[b]))) ++b;
  while (e > b && std::isspace(static_cast<unsigned char>(in[e - 1]))) --e;
  if (e - b >= 2 && in[b] == '0' && (in[b + 1] == 'x' || in[b + 1] == 'X')) b += 2;
  if (b >= e) return false;
  uint64_t v = 0;
  for (size_t i = b; i < e; ++i) {
    char c = in[i];
    if (c == '_' && i > b && i + 1 < e) continue;
    int d;
    if (c >= '0' && c <= '9') d = c - '0';
    else if (c >= 'a' && c <= 'f') d = c - 'a' + 10;
    else if (c >= 'A' && c <= 'F') d = c - 'A' + 10;
    else return false;
    v = (v << 4) | uint64_t(d);
    if (v > 0xFFFFFFFFull) return false;
  }
  out = static_cast<uint32_t>(v);
  return true;
}

std::vector<RmtSym> pack_rmt(const std::vector<uint32_t>& us) {
  std::vector<std::pair<uint8_t, uint16_t>> halves;
  halves.reserve(us.size() + 8);
  for (size_t i = 0; i < us.size(); ++i) {
    uint8_t level = (i % 2 == 0) ? 1 : 0;
    uint32_t d = us[i];
    while (d > RMT_MAX_TICKS) {
      halves.emplace_back(level, uint16_t(RMT_MAX_TICKS));
      d -= RMT_MAX_TICKS;
    }
    if (d > 0) halves.emplace_back(level, uint16_t(d));
  }
  if (halves.size() % 2 == 1) halves.emplace_back(0, 0);
  std::vector<RmtSym> syms;
  syms.reserve(halves.size() / 2);
  for (size_t i = 0; i < halves.size(); i += 2)
    syms.push_back(RmtSym{halves[i].second, halves[i].first, halves[i + 1].second, halves[i + 1].first});
  return syms;
}

}  // namespace rtv
