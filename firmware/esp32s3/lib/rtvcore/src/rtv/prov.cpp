#include "rtv/prov.h"

#include <ArduinoJson.h>

#include "rtv/sha256.h"

namespace rtv {

bool parse_wifi_json(const std::string& json, WifiCreds& out, std::string& err) {
  JsonDocument doc;
  if (deserializeJson(doc, json) || !doc.is<JsonObjectConst>()) {
    err = "bad_json";
    return false;
  }
  JsonObjectConst o = doc.as<JsonObjectConst>();
  if (!o["ssid"].is<const char*>()) {
    err = "ssid";
    return false;
  }
  std::string ssid = o["ssid"].as<const char*>();
  std::string psk = o["psk"].is<const char*>() ? o["psk"].as<const char*>() : "";
  if (!o["psk"].isNull() && !o["psk"].is<const char*>()) {
    err = "psk";
    return false;
  }
  if (ssid.empty() || ssid.size() > 32) {
    err = "ssid";
    return false;
  }
  if (!psk.empty() && (psk.size() < 8 || psk.size() > 64)) {
    err = "psk";
    return false;
  }
  out.ssid = ssid;
  out.psk = psk;
  return true;
}

std::string apply_key_json(KeyStore& ks, const std::string& json, bool& changed) {
  changed = false;
  JsonDocument doc;
  if (deserializeJson(doc, json) || !doc.is<JsonObjectConst>()) return "bad_json";
  JsonObjectConst o = doc.as<JsonObjectConst>();
  std::string op = o["op"].is<const char*>() ? o["op"].as<const char*>() : "add";
  std::string kid = o["kid"].is<const char*>() ? o["kid"].as<const char*>() : "";
  if (op == "clear") {
    changed = ks.size() > 0;
    ks.clear();
    return "ok";
  }
  if (!KeyStore::valid_kid(kid)) return "bad_kid";
  if (op == "revoke") {
    if (!ks.revoke(kid)) return "unknown_kid";
    changed = true;
    return "ok";
  }
  if (op != "add") return "bad_op";
  uint8_t key[32];
  if (!o["key"].is<const char*>() || !parse_hex(o["key"].as<const char*>(), key, 32)) return "bad_key";
  std::string err;
  if (!ks.add(kid, key, err)) return err;
  changed = true;
  return "ok";
}

std::string info_json(const DeviceInfo& d) {
  JsonDocument doc;
  doc["id"] = d.id;
  doc["fw"] = d.fw;
  doc["proto"].to<JsonArray>().add(1);
  JsonObject c = doc["caps"].to<JsonObject>();
  c["kbd"] = d.kbd;
  c["consumer"] = d.consumer;
  c["mouse"] = d.mouse;
  c["ir_tx"] = d.ir_tx;
  c["cec"] = d.cec;
  c["wol"] = d.wol;
  doc["pin_sha256"] = d.pin_sha256;
  doc["port"] = d.port;
  doc["keys"] = d.keys;
  std::string s;
  serializeJson(doc, s);
  return s;
}

std::string status_json(const ProvStatus& st) {
  JsonDocument doc;
  doc["state"] = st.state;
  if (!st.ip.empty()) doc["ip"] = st.ip;
  doc["port"] = st.port;
  if (!st.err.empty()) doc["err"] = st.err;
  if (!st.key.empty()) doc["key"] = st.key;
  std::string s;
  serializeJson(doc, s);
  return s;
}

}  // namespace rtv
