// TinyUSB composite HID gadget (plan 5.6, 5.11): two HID interfaces,
//   0: boot keyboard (no report ID, 8-byte reports, the TV's keyboard map)
//   1: mouse (report ID 1) + consumer control (report ID 2)
// Bus-powered from the TV, remote wakeup off.
#pragma once
#include <cstddef>
#include <cstdint>
#include <string>

#include "rtv/errors.h"
#include "rtv/hid_reports.h"

namespace dev {

bool usb_hid_init();
// "configured", "suspended", "attached", "not attached"
std::string usb_hid_state();
// Waits up to 100 ms for the endpoint. E_USB_DOWN / E_USB_TIMEOUT on failure.
rtv::Err usb_hid_send(rtv::Iface iface, const uint8_t* report, size_t n, std::string& msg);

}  // namespace dev
