#include "rtv/hid_reports.h"

#include <algorithm>

namespace rtv {

const char* iface_name(Iface i) {
  switch (i) {
    case Iface::KBD: return "kbd";
    case Iface::MOUSE: return "mouse";
    case Iface::CONSUMER: return "consumer";
  }
  return "?";
}

KbdReport kbd_press(uint32_t usage, uint32_t mods) {
  KbdReport r{};
  if (usage >= 0xE0 && usage <= 0xE7) {
    r[0] = uint8_t((mods | (1u << (usage - 0xE0))) & 0xFF);
    return r;
  }
  r[0] = uint8_t(mods & 0xFF);
  r[2] = uint8_t(usage & 0xFF);
  return r;
}

ConsumerReport consumer_press(uint32_t usage) {
  return ConsumerReport{uint8_t(usage & 0xFF), uint8_t((usage >> 8) & 0xFF)};
}

std::vector<MouseReport> mouse_reports(int dx, int dy, int wheel, int buttons) {
  std::vector<MouseReport> out;
  while (true) {
    int sx = std::max(-127, std::min(127, dx));
    int sy = std::max(-127, std::min(127, dy));
    int sw = std::max(-127, std::min(127, wheel));
    out.push_back(MouseReport{uint8_t(buttons & 0x07), uint8_t(sx & 0xFF), uint8_t(sy & 0xFF),
                              uint8_t(sw & 0xFF)});
    dx -= sx;
    dy -= sy;
    wheel -= sw;
    if (dx == 0 && dy == 0 && wheel == 0) return out;
  }
}

std::string to_hex(const uint8_t* p, size_t n) {
  static const char* d = "0123456789abcdef";
  std::string s;
  s.reserve(n * 2);
  for (size_t i = 0; i < n; ++i) {
    s.push_back(d[p[i] >> 4]);
    s.push_back(d[p[i] & 15]);
  }
  return s;
}

}  // namespace rtv
