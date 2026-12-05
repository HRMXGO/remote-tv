// HID report building, identical to hub/remotetv_exec/hid.py. Usage codes in,
// raw reports out. The gadget knows no characters and no Samsung keys.
//   kbd      boot keyboard, 8 bytes [mods, 0, k1..k6]
//   mouse    relative mouse, 4 bytes [buttons, dx, dy, wheel]
//   consumer consumer control, 2 bytes [usage LE16]
#pragma once
#include <array>
#include <cstdint>
#include <string>
#include <vector>

namespace rtv {

enum class Iface : uint8_t { KBD = 0, MOUSE = 1, CONSUMER = 2 };
const char* iface_name(Iface i);

using KbdReport = std::array<uint8_t, 8>;
using MouseReport = std::array<uint8_t, 4>;
using ConsumerReport = std::array<uint8_t, 2>;

KbdReport kbd_press(uint32_t usage, uint32_t mods);
inline KbdReport kbd_release() { return KbdReport{}; }
ConsumerReport consumer_press(uint32_t usage);
inline ConsumerReport consumer_release() { return ConsumerReport{}; }
// Splits a move so each component fits in signed 8 bits.
std::vector<MouseReport> mouse_reports(int dx, int dy, int wheel, int buttons);

std::string to_hex(const uint8_t* p, size_t n);

}  // namespace rtv
