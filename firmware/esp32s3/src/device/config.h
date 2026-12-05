// Board and product constants for the ESP32-S3-DevKitC-1 prototype.
#pragma once

#ifndef RTV_FW_VERSION
#define RTV_FW_VERSION "0.1.0"
#endif

// Pins (DevKitC-1). The IR LED is driven through an NPN/MOSFET from this pin.
#define RTV_IR_GPIO 4
#define RTV_BUTTON_GPIO 0  // BOOT button, active low

// Executor link (plan 5.10).
#define RTV_EXEC_PORT 7878
#define RTV_MAX_CONNS 3

// Provisioning windows (plan 9.1 "button press, or a window after power-up").
#define RTV_BOOT_WINDOW_S 600     // after power-up, only while no phone key exists
#define RTV_BUTTON_WINDOW_S 120   // after holding BOOT for RTV_BUTTON_HOLD_MS
#define RTV_BUTTON_HOLD_MS 2000
#define RTV_FACTORY_HOLD_MS 10000 // erase phone keys + Wi-Fi

// BLE pairing: LE Secure Connections with a static passkey (DisplayOnly).
// 0 = "Just Works" (no MITM protection; not recommended).
#define RTV_BLE_STATIC_PASSKEY 1

// sys.trace: report history over the link. Useful on the bench, off in products.
#ifndef RTV_TRACE
#define RTV_TRACE 1
#endif

// CEC needs an isolated front end (plan 5.11); the capability stays off.
#define RTV_CEC_ENABLED 0
