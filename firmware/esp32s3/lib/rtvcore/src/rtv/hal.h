// Hardware abstraction used by the engine. The device implements it with
// TinyUSB / RMT / lwIP; the host simulator and the unit tests with fakes.
// Every call is made from the engine's single thread.
#pragma once
#include <ArduinoJson.h>

#include <cstdint>
#include <functional>
#include <string>
#include <vector>

#include "rtv/errors.h"
#include "rtv/hid_reports.h"

namespace rtv {

struct Caps {
  bool kbd = false, mouse = false, consumer = false, cec = false, ir_tx = false, ir_rx = false,
       wol = false, hdmi_out = false, usb_rebind = false;
  bool get(const std::string& name) const;
  void to_json(JsonObject o) const;
};

// (kind, ev, data-as-JSON-object-text). kind is "status" or "cec".
using EventSink = std::function<void(const char* kind, const char* ev, const std::string& djson)>;

class Hal {
 public:
  virtual ~Hal() = default;
  virtual const char* backend_name() const = 0;
  virtual Caps caps() const = 0;
  // "configured", "suspended", "attached", "not attached", ...
  virtual std::string usb_state() = 0;
  // Must not block for more than ~100 ms. E_USB_DOWN when not configured,
  // E_USB_TIMEOUT when the host did not take the report within 100 ms.
  virtual Err hid_write(Iface iface, const uint8_t* report, size_t n, std::string& msg) = 0;

  // IR: start an asynchronous transmission, then poll ir_poll() until it returns true.
  virtual Err ir_start(uint32_t carrier_hz, uint32_t duty_pct, const std::vector<uint32_t>& us,
                       std::string& msg) {
    msg = "no ir";
    return E_UNSUPPORTED;
  }
  virtual bool ir_poll(Err& result, std::string& msg) {
    result = nullptr;
    return true;
  }
  virtual Err ir_learn(int timeout_ms, std::vector<uint32_t>& raw, std::string& msg) {
    msg = "no ir receiver";
    return E_UNSUPPORTED;
  }

  // One Wake-on-LAN magic packet (UDP broadcast, port 9).
  virtual Err wol_send(const uint8_t mac[6], std::string& msg) {
    msg = "no wol";
    return E_UNSUPPORTED;
  }

  // CEC (behind the `cec` capability; the gadget ships with it off).
  virtual Err cec_claim(const std::string& osd_name, int& la, std::string& pa, std::string& msg) {
    msg = "no cec";
    return E_UNSUPPORTED;
  }
  virtual Err cec_release(std::string& msg) { return nullptr; }
  // reply_opcode < 0: none wanted. On a reply, fill `reply` with {from, opcode, params}.
  virtual Err cec_tx(bool unregistered, int to, int opcode, const std::vector<uint8_t>& params,
                     int reply_opcode, int timeout_ms, JsonDocument& reply, std::string& msg) {
    msg = "no cec";
    return E_UNSUPPORTED;
  }

  // Extra fields for status.get / sys.health (temp_c, heap, rssi, ...).
  virtual void status_extra(JsonObject out) {}
  virtual void health_extra(JsonObject out) {}

  // Platform-specific inline ops (host simulator: sim.*). Return true if handled.
  virtual bool extra_op(const std::string& op, JsonObjectConst a, JsonObject r, Err& err, std::string& msg) {
    return false;
  }

  // The engine installs its event sink here.
  virtual void set_event_sink(EventSink sink) { sink_ = std::move(sink); }

 protected:
  EventSink sink_;
};

}  // namespace rtv
