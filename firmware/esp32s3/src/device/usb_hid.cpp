#include "device/usb_hid.h"

#include "class/hid/hid_device.h"
#include "esp_log.h"
#include "esp_mac.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "tinyusb.h"

namespace {

const char* TAG = "usb";

enum { ITF_KBD = 0, ITF_MC = 1, ITF_TOTAL };
enum { RID_MOUSE = 1, RID_CONSUMER = 2 };

const uint8_t kKbdReport[] = {TUD_HID_REPORT_DESC_KEYBOARD()};
const uint8_t kMcReport[] = {TUD_HID_REPORT_DESC_MOUSE(HID_REPORT_ID(RID_MOUSE)),
                             TUD_HID_REPORT_DESC_CONSUMER(HID_REPORT_ID(RID_CONSUMER))};

#define RTV_CFG_LEN (TUD_CONFIG_DESC_LEN + 2 * TUD_HID_DESC_LEN)

// bmAttributes: bus-powered, remote wakeup clear (TinyUSB adds the reserved bit 7).
// MaxPower 500 mA: Wi-Fi transmit peaks need it; the TV port must supply it.
const uint8_t kConfig[] = {
    TUD_CONFIG_DESCRIPTOR(1, ITF_TOTAL, 0, RTV_CFG_LEN, 0, 500),
    TUD_HID_DESCRIPTOR(ITF_KBD, 4, HID_ITF_PROTOCOL_KEYBOARD, sizeof(kKbdReport), 0x81, 16, 5),
    TUD_HID_DESCRIPTOR(ITF_MC, 5, HID_ITF_PROTOCOL_NONE, sizeof(kMcReport), 0x82, 16, 5),
};

// Espressif test VID/PID; a product needs its own PID (Espressif grants them, plan 5.11).
const tusb_desc_device_t kDevice = {
    .bLength = sizeof(tusb_desc_device_t),
    .bDescriptorType = TUSB_DESC_DEVICE,
    .bcdUSB = 0x0200,
    .bDeviceClass = 0x00,
    .bDeviceSubClass = 0x00,
    .bDeviceProtocol = 0x00,
    .bMaxPacketSize0 = CFG_TUD_ENDPOINT0_SIZE,
    .idVendor = 0x303A,
    .idProduct = 0x4002,
    .bcdDevice = 0x0100,
    .iManufacturer = 1,
    .iProduct = 2,
    .iSerialNumber = 3,
    .bNumConfigurations = 1,
};

char g_serial[13] = "000000000000";
const char* kStrings[] = {
    "\x09\x04",          // 0: English
    "Remote TV",         // 1: manufacturer
    "Remote TV Gadget",  // 2: product
    g_serial,            // 3: serial
    "Keyboard",          // 4
    "Pointer and media", // 5
};

}  // namespace

extern "C" {

uint8_t const* tud_hid_descriptor_report_cb(uint8_t instance) {
  return instance == ITF_KBD ? kKbdReport : kMcReport;
}

uint16_t tud_hid_get_report_cb(uint8_t instance, uint8_t report_id, hid_report_type_t report_type, uint8_t* buffer,
                               uint16_t reqlen) {
  return 0;
}

void tud_hid_set_report_cb(uint8_t instance, uint8_t report_id, hid_report_type_t report_type, uint8_t const* buffer,
                           uint16_t bufsize) {
  // Keyboard LED output report (caps lock etc.): ignored.
}

}  // extern "C"

namespace dev {

bool usb_hid_init() {
  uint8_t mac[6] = {0};
  esp_read_mac(mac, ESP_MAC_WIFI_STA);
  snprintf(g_serial, sizeof g_serial, "%02X%02X%02X%02X%02X%02X", mac[0], mac[1], mac[2], mac[3], mac[4], mac[5]);
  tinyusb_config_t cfg = {};
  cfg.device_descriptor = &kDevice;
  cfg.string_descriptor = kStrings;
  cfg.string_descriptor_count = sizeof(kStrings) / sizeof(kStrings[0]);
  cfg.external_phy = false;
  cfg.configuration_descriptor = kConfig;
  esp_err_t e = tinyusb_driver_install(&cfg);
  if (e != ESP_OK) {
    ESP_LOGE(TAG, "tinyusb_driver_install: %s", esp_err_to_name(e));
    return false;
  }
  return true;
}

std::string usb_hid_state() {
  if (!tud_connected()) return "not attached";
  if (tud_suspended()) return "suspended";
  if (tud_mounted()) return "configured";
  return "attached";
}

rtv::Err usb_hid_send(rtv::Iface iface, const uint8_t* p, size_t n, std::string& msg) {
  std::string st = usb_hid_state();
  if (st != "configured") {
    msg = "usb state " + st;
    return rtv::E_USB_DOWN;
  }
  uint8_t inst = iface == rtv::Iface::KBD ? ITF_KBD : ITF_MC;
  for (int waited = 0; !tud_hid_n_ready(inst); ++waited) {
    if (waited >= 100) {
      msg = "host did not take the previous report within 100 ms";
      return rtv::E_USB_TIMEOUT;
    }
    vTaskDelay(pdMS_TO_TICKS(1));
  }
  bool ok;
  switch (iface) {
    case rtv::Iface::KBD:
      ok = tud_hid_n_report(inst, 0, p, uint16_t(n));
      break;
    case rtv::Iface::MOUSE:
      // Our 4-byte report [buttons, dx, dy, wheel] -> TinyUSB's mouse report (+ pan 0).
      ok = tud_hid_n_mouse_report(inst, RID_MOUSE, p[0], int8_t(p[1]), int8_t(p[2]), int8_t(p[3]), 0);
      break;
    case rtv::Iface::CONSUMER:
    default:
      ok = tud_hid_n_report(inst, RID_CONSUMER, p, uint16_t(n));
      break;
  }
  if (!ok) {
    msg = "report not queued";
    return rtv::E_USB_TIMEOUT;
  }
  return nullptr;
}

}  // namespace dev
