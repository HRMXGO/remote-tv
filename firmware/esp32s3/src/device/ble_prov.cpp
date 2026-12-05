#include "device/ble_prov.h"

#include <cstring>
#include <string>

#include "device/config.h"
#include "device/prov_state.h"
#include "device/wifi.h"
#include "esp_log.h"
#include "host/ble_hs.h"
#include "host/util/util.h"
#include "nimble/nimble_port.h"
#include "nimble/nimble_port_freertos.h"
#include "rtv/prov.h"
#include "services/gap/ble_svc_gap.h"
#include "services/gatt/ble_svc_gatt.h"

extern "C" void ble_store_config_init(void);

namespace dev {

namespace {

const char* TAG = "ble";
std::string g_name;
uint32_t g_passkey = 0;
uint8_t g_own_addr_type = 0;
uint16_t g_conn = BLE_HS_CONN_HANDLE_NONE;
uint16_t g_status_handle = 0;
bool g_synced = false;
bool g_want_adv = false;

// 8F2E000x-2A8C-4C1E-9D5A-72656D6F7465, little-endian byte order.
#define RTV_UUID(x) \
  BLE_UUID128_INIT(0x65, 0x74, 0x6F, 0x6D, 0x65, 0x72, 0x5A, 0x9D, 0x1E, 0x4C, 0x8C, 0x2A, (x), 0x00, 0x2E, 0x8F)
const ble_uuid128_t kSvc = RTV_UUID(0x01);
const ble_uuid128_t kInfo = RTV_UUID(0x02);
const ble_uuid128_t kWifi = RTV_UUID(0x03);
const ble_uuid128_t kStatus = RTV_UUID(0x04);
const ble_uuid128_t kKey = RTV_UUID(0x05);

constexpr size_t kMaxWrite = 512;

int gap_event(struct ble_gap_event* ev, void* arg);

int read_str(struct ble_gatt_access_ctxt* ctxt, const std::string& s) {
  return os_mbuf_append(ctxt->om, s.data(), s.size()) == 0 ? 0 : BLE_ATT_ERR_INSUFFICIENT_RES;
}

int take_write(struct ble_gatt_access_ctxt* ctxt, std::string& out) {
  uint16_t len = OS_MBUF_PKTLEN(ctxt->om);
  if (len == 0 || len > kMaxWrite) return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN;
  out.resize(len);
  uint16_t got = 0;
  if (ble_hs_mbuf_to_flat(ctxt->om, &out[0], len, &got) != 0) return BLE_ATT_ERR_UNLIKELY;
  out.resize(got);
  return 0;
}

int access(uint16_t conn, uint16_t attr, struct ble_gatt_access_ctxt* ctxt, void* arg) {
  const ble_uuid_t* u = ctxt->chr->uuid;
  if (ctxt->op == BLE_GATT_ACCESS_OP_READ_CHR) {
    if (ble_uuid_cmp(u, &kInfo.u) == 0) return read_str(ctxt, g_prov.info_json());
    if (ble_uuid_cmp(u, &kStatus.u) == 0) return read_str(ctxt, g_prov.status_json());
    return BLE_ATT_ERR_READ_NOT_PERMITTED;
  }
  if (ctxt->op != BLE_GATT_ACCESS_OP_WRITE_CHR) return BLE_ATT_ERR_UNLIKELY;
  if (!g_prov.window_open()) {
    g_prov.set_key_result("window_closed");
    return BLE_ATT_ERR_WRITE_NOT_PERMITTED;
  }
  std::string body;
  int rc = take_write(ctxt, body);
  if (rc) return rc;
  if (ble_uuid_cmp(u, &kWifi.u) == 0) {
    rtv::WifiCreds w;
    std::string err;
    if (!rtv::parse_wifi_json(body, w, err)) {
      g_prov.set_wifi("failed", "", err);
      return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN;
    }
    ESP_LOGI(TAG, "wifi credentials received for '%s'", w.ssid.c_str());
    wifi_set_credentials(w.ssid, w.psk);
    return 0;
  }
  if (ble_uuid_cmp(u, &kKey.u) == 0) {
    g_prov.post_key_json(body);  // applied and persisted by the executor task
    return 0;
  }
  return BLE_ATT_ERR_WRITE_NOT_PERMITTED;
}

#if RTV_BLE_STATIC_PASSKEY
constexpr ble_gatt_chr_flags kRd = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_READ_ENC | BLE_GATT_CHR_F_READ_AUTHEN;
constexpr ble_gatt_chr_flags kWr = BLE_GATT_CHR_F_WRITE | BLE_GATT_CHR_F_WRITE_ENC | BLE_GATT_CHR_F_WRITE_AUTHEN;
#else
constexpr ble_gatt_chr_flags kRd = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_READ_ENC;
constexpr ble_gatt_chr_flags kWr = BLE_GATT_CHR_F_WRITE | BLE_GATT_CHR_F_WRITE_ENC;
#endif

struct ble_gatt_chr_def g_chrs[5];
struct ble_gatt_svc_def g_svcs[2];

void build_gatt() {
  std::memset(g_chrs, 0, sizeof g_chrs);
  std::memset(g_svcs, 0, sizeof g_svcs);
  g_chrs[0].uuid = &kInfo.u;
  g_chrs[0].access_cb = access;
  g_chrs[0].flags = kRd;
  g_chrs[1].uuid = &kWifi.u;
  g_chrs[1].access_cb = access;
  g_chrs[1].flags = kWr;
  g_chrs[2].uuid = &kStatus.u;
  g_chrs[2].access_cb = access;
  g_chrs[2].flags = BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_READ_ENC | BLE_GATT_CHR_F_NOTIFY;
  g_chrs[2].val_handle = &g_status_handle;
  g_chrs[3].uuid = &kKey.u;
  g_chrs[3].access_cb = access;
  g_chrs[3].flags = kWr;
  g_svcs[0].type = BLE_GATT_SVC_TYPE_PRIMARY;
  g_svcs[0].uuid = &kSvc.u;
  g_svcs[0].characteristics = g_chrs;
}

void advertise() {
  if (!g_synced || !g_want_adv || g_conn != BLE_HS_CONN_HANDLE_NONE) return;
  if (ble_gap_adv_active()) return;
  struct ble_hs_adv_fields f;
  std::memset(&f, 0, sizeof f);
  f.flags = BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP;
  f.uuids128 = &kSvc;
  f.num_uuids128 = 1;
  f.uuids128_is_complete = 1;
  int rc = ble_gap_adv_set_fields(&f);
  struct ble_hs_adv_fields r;
  std::memset(&r, 0, sizeof r);
  r.name = reinterpret_cast<const uint8_t*>(g_name.c_str());
  r.name_len = uint8_t(g_name.size());
  r.name_is_complete = 1;
  if (!rc) rc = ble_gap_adv_rsp_set_fields(&r);
  struct ble_gap_adv_params p;
  std::memset(&p, 0, sizeof p);
  p.conn_mode = BLE_GAP_CONN_MODE_UND;
  p.disc_mode = BLE_GAP_DISC_MODE_GEN;
  if (!rc) rc = ble_gap_adv_start(g_own_addr_type, nullptr, BLE_HS_FOREVER, &p, gap_event, nullptr);
  if (rc) ESP_LOGE(TAG, "advertise failed: %d", rc);
  else ESP_LOGI(TAG, "advertising as %s", g_name.c_str());
}

int gap_event(struct ble_gap_event* ev, void* arg) {
  switch (ev->type) {
    case BLE_GAP_EVENT_CONNECT:
      if (ev->connect.status == 0) {
        g_conn = ev->connect.conn_handle;
        ESP_LOGI(TAG, "connected");
        // Ask for security at once so the phone shows the passkey prompt.
        ble_gap_security_initiate(g_conn);
      } else {
        advertise();
      }
      return 0;
    case BLE_GAP_EVENT_DISCONNECT:
      g_conn = BLE_HS_CONN_HANDLE_NONE;
      advertise();
      return 0;
    case BLE_GAP_EVENT_ADV_COMPLETE:
      advertise();
      return 0;
    case BLE_GAP_EVENT_PASSKEY_ACTION: {
      struct ble_sm_io pk;
      std::memset(&pk, 0, sizeof pk);
      pk.action = ev->passkey.params.action;
      if (pk.action == BLE_SM_IOACT_DISP) {
        pk.passkey = g_passkey;
        ble_sm_inject_io(ev->passkey.conn_handle, &pk);
      }
      return 0;
    }
    case BLE_GAP_EVENT_REPEAT_PAIRING: {
      // Forget the old bond and pair again (phone was reset).
      struct ble_gap_conn_desc d;
      if (ble_gap_conn_find(ev->repeat_pairing.conn_handle, &d) == 0) ble_store_util_delete_peer(&d.peer_id_addr);
      return BLE_GAP_REPEAT_PAIRING_RETRY;
    }
    case BLE_GAP_EVENT_ENC_CHANGE:
      ESP_LOGI(TAG, "encryption %s", ev->enc_change.status == 0 ? "on" : "failed");
      return 0;
    default:
      return 0;
  }
}

void on_sync() {
  ble_hs_util_ensure_addr(0);
  ble_hs_id_infer_auto(0, &g_own_addr_type);
  g_synced = true;
  advertise();
}

void on_reset(int reason) { ESP_LOGW(TAG, "host reset %d", reason); }

void host_task(void*) {
  nimble_port_run();
  nimble_port_freertos_deinit();
}

}  // namespace

bool ble_init(const std::string& name, uint32_t passkey) {
  g_name = name;
  g_passkey = passkey;
  if (nimble_port_init() != ESP_OK) {
    ESP_LOGE(TAG, "nimble init failed");
    return false;
  }
  ble_hs_cfg.sync_cb = on_sync;
  ble_hs_cfg.reset_cb = on_reset;
  ble_hs_cfg.store_status_cb = ble_store_util_status_rr;
  ble_hs_cfg.sm_bonding = 1;
  ble_hs_cfg.sm_sc = 1;
  ble_hs_cfg.sm_our_key_dist = BLE_SM_PAIR_KEY_DIST_ENC | BLE_SM_PAIR_KEY_DIST_ID;
  ble_hs_cfg.sm_their_key_dist = BLE_SM_PAIR_KEY_DIST_ENC | BLE_SM_PAIR_KEY_DIST_ID;
#if RTV_BLE_STATIC_PASSKEY
  ble_hs_cfg.sm_io_cap = BLE_HS_IO_DISPLAY_ONLY;
  ble_hs_cfg.sm_mitm = 1;
#else
  ble_hs_cfg.sm_io_cap = BLE_HS_IO_NO_INPUT_OUTPUT;
  ble_hs_cfg.sm_mitm = 0;
#endif
  ble_svc_gap_init();
  ble_svc_gatt_init();
  build_gatt();
  if (ble_gatts_count_cfg(g_svcs) != 0 || ble_gatts_add_svcs(g_svcs) != 0) {
    ESP_LOGE(TAG, "gatt setup failed");
    return false;
  }
  ble_svc_gap_device_name_set(name.c_str());
  ble_store_config_init();
  g_prov.on_status = [] { ble_notify_status(); };
  nimble_port_freertos_init(host_task);
  return true;
}

void ble_set_advertising(bool on) {
  g_want_adv = on;
  if (on) {
    advertise();
  } else if (g_synced && ble_gap_adv_active()) {
    ble_gap_adv_stop();
  }
}

void ble_notify_status() {
  if (g_conn == BLE_HS_CONN_HANDLE_NONE || !g_status_handle) return;
  std::string s = g_prov.status_json();
  struct os_mbuf* om = ble_hs_mbuf_from_flat(s.data(), uint16_t(s.size()));
  if (om) ble_gatts_notify_custom(g_conn, g_status_handle, om);
}

}  // namespace dev
