// Wi-Fi station: credentials from BLE, stored by the Wi-Fi driver in NVS,
// automatic reconnect with backoff, status reported on the BLE status
// characteristic, mDNS service _rtv-exec._tcp so the phone re-finds the gadget
// after a DHCP change.
#pragma once
#include <string>

namespace dev {

bool wifi_init(const std::string& hostname, int exec_port);
bool wifi_has_credentials();
// Applies new credentials and (re)connects. Safe from any task.
void wifi_set_credentials(const std::string& ssid, const std::string& psk);
void wifi_forget();

}  // namespace dev
