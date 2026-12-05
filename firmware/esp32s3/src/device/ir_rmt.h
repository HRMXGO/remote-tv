// IR transmitter on the RMT peripheral (plan 5.7): 1 us ticks, hardware carrier.
// Durations come from rtv::samsung32() or raw ir.tx, packed by rtv::pack_rmt().
#pragma once
#include <cstdint>
#include <string>
#include <vector>

#include "rtv/errors.h"

namespace dev {

bool ir_init(int gpio);
rtv::Err ir_start(uint32_t carrier_hz, uint32_t duty_pct, const std::vector<uint32_t>& us, std::string& msg);
// True when the transmission has ended (result in r).
bool ir_poll(rtv::Err& r, std::string& msg);

}  // namespace dev
