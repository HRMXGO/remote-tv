// Pure unit tests: framing, Samsung32 + RMT packing, HID reports, SHA-256/HMAC,
// key store, BLE provisioning payloads. Golden vectors come from the Python oracle.
#include <unity.h>

#include <cstring>
#include <string>

#include "golden.h"
#include "rtv/framing.h"
#include "rtv/hid_reports.h"
#include "rtv/keystore.h"
#include "rtv/prov.h"
#include "rtv/samsung32.h"
#include "rtv/sha256.h"

using namespace rtv;

static std::string frame_of(const std::string& body) {
  std::string out;
  encode_frame(body, out);
  return out;
}

void test_framing_roundtrip_and_split() {
  std::string wire = frame_of("{\"a\":1}") + frame_of("{\"b\":2}");
  FrameDecoder d;
  std::string out, err;
  // feed one byte at a time
  int frames = 0;
  for (char c : wire) {
    uint8_t b = uint8_t(c);
    d.feed(&b, 1);
    while (d.next(out, err) == FrameDecoder::Status::FRAME) {
      ++frames;
      TEST_ASSERT_EQUAL_STRING(frames == 1 ? "{\"a\":1}" : "{\"b\":2}", out.c_str());
    }
  }
  TEST_ASSERT_EQUAL(2, frames);
  TEST_ASSERT_EQUAL(0, (int)d.buffered());
  TEST_ASSERT_EQUAL_HEX8(0, (uint8_t)wire[0]);
  TEST_ASSERT_EQUAL_HEX8(7, (uint8_t)wire[3]);
}

void test_framing_errors() {
  FrameDecoder d;
  std::string out, err;
  const uint8_t zero[4] = {0, 0, 0, 0};
  d.feed(zero, 4);
  TEST_ASSERT_TRUE(d.next(out, err) == FrameDecoder::Status::ERROR);
  TEST_ASSERT_EQUAL_STRING("bad frame length 0", err.c_str());
  TEST_ASSERT_TRUE(d.next(out, err) == FrameDecoder::Status::ERROR);  // poisoned
  FrameDecoder d2;
  const uint8_t big[4] = {0, 0, 0x40, 0x01};  // 16385
  d2.feed(big, 4);
  TEST_ASSERT_TRUE(d2.next(out, err) == FrameDecoder::Status::ERROR);
  FrameDecoder d3;
  const uint8_t max[4] = {0, 0, 0x40, 0x00};  // 16384 is allowed
  d3.feed(max, 4);
  TEST_ASSERT_TRUE(d3.next(out, err) == FrameDecoder::Status::NEED_MORE);
  std::string body(MAX_FRAME + 1, 'x'), o2;
  TEST_ASSERT_FALSE(encode_frame(body, o2));
  TEST_ASSERT_TRUE(o2.empty());
}

static void assert_seq(const uint32_t* want, unsigned n, const std::vector<uint32_t>& got) {
  TEST_ASSERT_EQUAL(n, (unsigned)got.size());
  for (unsigned i = 0; i < n; ++i) TEST_ASSERT_EQUAL_UINT32(want[i], got[i]);
}

void test_samsung32_matches_python_oracle() {
  assert_seq(GOLD_IR_E0E09966, GOLD_IR_E0E09966_N, samsung32(0xE0E09966, 0));
  assert_seq(GOLD_IR_E0E019E6_R2, GOLD_IR_E0E019E6_R2_N, samsung32(0xE0E019E6, 2));
  assert_seq(GOLD_IR_E0E040BF_R10, GOLD_IR_E0E040BF_R10_N, samsung32(0xE0E040BF, 10));
  auto f = samsung32_frame(0);
  TEST_ASSERT_EQUAL(67, (int)f.size());
  TEST_ASSERT_EQUAL_UINT32(4480, f[0]);
  TEST_ASSERT_EQUAL_UINT32(4480, f[1]);
  TEST_ASSERT_EQUAL_UINT32(560, f[66]);
}

void test_samsung_code_parse() {
  uint32_t c;
  TEST_ASSERT_TRUE(parse_samsung_code("0xE0E09966", c));
  TEST_ASSERT_EQUAL_HEX32(0xE0E09966, c);
  TEST_ASSERT_TRUE(parse_samsung_code(" e0e019e6 ", c));
  TEST_ASSERT_EQUAL_HEX32(0xE0E019E6, c);
  TEST_ASSERT_FALSE(parse_samsung_code("0x1E0E09966", c));  // 33 bits
  TEST_ASSERT_FALSE(parse_samsung_code("hello", c));
  TEST_ASSERT_FALSE(parse_samsung_code("", c));
  TEST_ASSERT_FALSE(parse_samsung_code("0x", c));
}

void test_rmt_packing() {
  // 3 durations: mark 560, space 40000 (split), mark 560
  auto s = pack_rmt({560, 40000, 560});
  // halves: (1,560) (0,32767) (0,7233) (1,560) -> 2 symbols
  TEST_ASSERT_EQUAL(2, (int)s.size());
  TEST_ASSERT_EQUAL(560, s[0].d0);
  TEST_ASSERT_EQUAL(1, s[0].l0);
  TEST_ASSERT_EQUAL(32767, s[0].d1);
  TEST_ASSERT_EQUAL(0, s[0].l1);
  TEST_ASSERT_EQUAL(7233, s[1].d0);
  TEST_ASSERT_EQUAL(0, s[1].l0);
  TEST_ASSERT_EQUAL(560, s[1].d1);
  TEST_ASSERT_EQUAL(1, s[1].l1);
  // A Samsung frame: 67 halves -> padded to 68 -> 34 symbols, last half zero (end marker).
  auto f = pack_rmt(samsung32_frame(0xE0E09966));
  TEST_ASSERT_EQUAL(34, (int)f.size());
  TEST_ASSERT_EQUAL(0, f[33].d1);
  // Total mark/space time is preserved across splits.
  auto r = samsung32(0xE0E019E6, 2);
  uint64_t want = 0, got = 0;
  for (auto d : r) want += d;
  for (auto& x : pack_rmt(r)) got += x.d0 + x.d1;
  TEST_ASSERT_EQUAL_UINT64(want, got);
}

static std::string hx(const uint8_t* p, size_t n) { return to_hex(p, n); }

void test_hid_reports_match_python_oracle() {
  auto m = mouse_reports(200, 0, 0, 1);
  TEST_ASSERT_EQUAL(GOLD_MOUSE_200_0_0_1_N, (unsigned)m.size());
  for (unsigned i = 0; i < m.size(); ++i) TEST_ASSERT_EQUAL_STRING(GOLD_MOUSE_200_0_0_1[i], hx(m[i].data(), 4).c_str());
  auto m2 = mouse_reports(-300, 129, -5, 0);
  TEST_ASSERT_EQUAL(GOLD_MOUSE_M300_129_M5_0_N, (unsigned)m2.size());
  for (unsigned i = 0; i < m2.size(); ++i)
    TEST_ASSERT_EQUAL_STRING(GOLD_MOUSE_M300_129_M5_0[i], hx(m2[i].data(), 4).c_str());
  auto m3 = mouse_reports(0, 0, 0, 0);
  TEST_ASSERT_EQUAL(GOLD_MOUSE_0_0_0_0_N, (unsigned)m3.size());
  auto k = kbd_press(0xE1, 0x04);
  TEST_ASSERT_EQUAL_STRING(GOLD_KBD_E1_M04, hx(k.data(), 8).c_str());
  k = kbd_press(0x152, 0x01);
  TEST_ASSERT_EQUAL_STRING(GOLD_KBD_152_M01, hx(k.data(), 8).c_str());
  k = kbd_press(0x52, 0);
  TEST_ASSERT_EQUAL_STRING(GOLD_KBD_52, hx(k.data(), 8).c_str());
  auto c = consumer_press(0xE9);
  TEST_ASSERT_EQUAL_STRING(GOLD_CONS_E9, hx(c.data(), 2).c_str());
  c = consumer_press(0x223);
  TEST_ASSERT_EQUAL_STRING(GOLD_CONS_223, hx(c.data(), 2).c_str());
}

void test_sha256_and_hmac_vectors() {
  auto d = sha256(reinterpret_cast<const uint8_t*>("abc"), 3);
  TEST_ASSERT_EQUAL_STRING("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                           hex_lower(d.data(), 32).c_str());
  auto e = sha256(nullptr, 0);
  TEST_ASSERT_EQUAL_STRING("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                           hex_lower(e.data(), 32).c_str());
  std::string m(1000, 'a');
  auto l = sha256(reinterpret_cast<const uint8_t*>(m.data()), m.size());
  TEST_ASSERT_EQUAL_STRING("41edece42d63e8d9bf515a9ba6932e1c20cbc9f5a5d134645adb5db1b9737ea3",
                           hex_lower(l.data(), 32).c_str());
  // RFC 4231 test case 2
  const char* key = "Jefe";
  const char* msg = "what do ya want for nothing?";
  auto h = hmac_sha256(reinterpret_cast<const uint8_t*>(key), 4, reinterpret_cast<const uint8_t*>(msg), strlen(msg));
  TEST_ASSERT_EQUAL_STRING("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
                           hex_lower(h.data(), 32).c_str());
  // RFC 4231 test case 6 (131-byte key)
  uint8_t k6[131];
  memset(k6, 0xaa, sizeof k6);
  const char* m6 = "Test Using Larger Than Block-Size Key - Hash Key First";
  auto h6 = hmac_sha256(k6, sizeof k6, reinterpret_cast<const uint8_t*>(m6), strlen(m6));
  TEST_ASSERT_EQUAL_STRING("60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54",
                           hex_lower(h6.data(), 32).c_str());
  uint8_t buf[3];
  TEST_ASSERT_TRUE(parse_hex("0A:bc:FF", buf, 3));
  TEST_ASSERT_EQUAL_HEX8(0x0A, buf[0]);
  TEST_ASSERT_FALSE(parse_hex("0abcf", buf, 3));
  TEST_ASSERT_FALSE(parse_hex("0abcff00", buf, 3));
}

static void key_of(uint8_t k[32], uint8_t v) {
  for (int i = 0; i < 32; ++i) k[i] = uint8_t(v + i);
}

void test_keystore_and_auth() {
  KeyStore ks;
  uint8_t k1[32], k2[32];
  key_of(k1, 1);
  key_of(k2, 100);
  std::string err;
  TEST_ASSERT_TRUE(ks.add("phone-a", k1, err));
  TEST_ASSERT_FALSE(ks.add("bad kid!", k1, err));
  TEST_ASSERT_EQUAL_STRING("bad_kid", err.c_str());
  TEST_ASSERT_TRUE(ks.add("b", k2, err));
  TEST_ASSERT_TRUE(ks.add("c", k2, err));
  TEST_ASSERT_TRUE(ks.add("d", k2, err));
  TEST_ASSERT_FALSE(ks.add("e", k2, err));
  TEST_ASSERT_EQUAL_STRING("keys_full", err.c_str());
  TEST_ASSERT_TRUE(ks.add("d", k1, err));  // replace allowed when full
  auto blob = ks.serialize();
  KeyStore ks2;
  TEST_ASSERT_TRUE(ks2.deserialize(blob.data(), blob.size()));
  TEST_ASSERT_EQUAL(4, (int)ks2.size());
  TEST_ASSERT_EQUAL_MEMORY(k1, ks2.find("d")->key, 32);
  blob.pop_back();
  TEST_ASSERT_FALSE(ks2.deserialize(blob.data(), blob.size()));
  TEST_ASSERT_EQUAL(4, (int)ks2.size());  // unchanged on failure

  std::string nonce = "0123456789abcdef";
  std::string good = hello_auth_hex(k1, "phone-a", nonce);
  TEST_ASSERT_EQUAL(64, (int)good.size());
  TEST_ASSERT_NULL(verify_hello_auth(ks, "phone-a", nonce, good));
  TEST_ASSERT_NOT_NULL(verify_hello_auth(ks, "phone-a", nonce + "x", good));
  TEST_ASSERT_NOT_NULL(verify_hello_auth(ks, "b", nonce, good));
  TEST_ASSERT_NOT_NULL(verify_hello_auth(ks, "zzz", nonce, good));
  TEST_ASSERT_NOT_NULL(verify_hello_auth(ks, "phone-a", "short", hello_auth_hex(k1, "phone-a", "short")));
  TEST_ASSERT_NOT_NULL(verify_hello_auth(ks, "phone-a", nonce, "nothex"));
  // Known answer (also checked by conformance/rtvexec.py):
  uint8_t kz[32];
  for (int i = 0; i < 32; ++i) kz[i] = uint8_t(i);
  TEST_ASSERT_EQUAL_STRING("rtv-exec-hello-v1|p1|00112233445566778899", hello_auth_message("p1", "00112233445566778899").c_str());
  TEST_ASSERT_EQUAL_STRING("12221483642b025922e5d6a2fb0853eb8e6d0068ea04d821ce6ac9655ec175f6",
                           hello_auth_hex(kz, "p1", "00112233445566778899").c_str());
  TEST_ASSERT_TRUE(ks.revoke("phone-a"));
  TEST_ASSERT_FALSE(ks.revoke("phone-a"));
  TEST_ASSERT_NOT_NULL(verify_hello_auth(ks, "phone-a", nonce, good));
}

void test_prov_payloads() {
  WifiCreds w;
  std::string err;
  TEST_ASSERT_TRUE(parse_wifi_json("{\"psk\":\"secretpw\",\"ssid\":\"Home\"}", w, err));
  TEST_ASSERT_EQUAL_STRING("Home", w.ssid.c_str());
  TEST_ASSERT_TRUE(parse_wifi_json("{\"psk\":\"\",\"ssid\":\"Open\"}", w, err));
  TEST_ASSERT_TRUE(w.psk.empty());
  TEST_ASSERT_FALSE(parse_wifi_json("{\"psk\":\"short\",\"ssid\":\"Home\"}", w, err));
  TEST_ASSERT_EQUAL_STRING("psk", err.c_str());
  TEST_ASSERT_FALSE(parse_wifi_json("{\"ssid\":\"\"}", w, err));
  TEST_ASSERT_FALSE(parse_wifi_json("{\"ssid\":\"123456789012345678901234567890123\"}", w, err));
  TEST_ASSERT_FALSE(parse_wifi_json("not json", w, err));
  TEST_ASSERT_EQUAL_STRING("bad_json", err.c_str());

  KeyStore ks;
  bool changed;
  std::string key(64, 'a');
  TEST_ASSERT_EQUAL_STRING("ok", apply_key_json(ks, "{\"kid\":\"p1\",\"key\":\"" + key + "\"}", changed).c_str());
  TEST_ASSERT_TRUE(changed);
  TEST_ASSERT_EQUAL_STRING("bad_key", apply_key_json(ks, "{\"kid\":\"p2\",\"key\":\"abc\"}", changed).c_str());
  TEST_ASSERT_EQUAL_STRING("bad_kid", apply_key_json(ks, "{\"key\":\"" + key + "\"}", changed).c_str());
  TEST_ASSERT_EQUAL_STRING("unknown_kid", apply_key_json(ks, "{\"op\":\"revoke\",\"kid\":\"zz\"}", changed).c_str());
  TEST_ASSERT_EQUAL_STRING("ok", apply_key_json(ks, "{\"op\":\"revoke\",\"kid\":\"p1\"}", changed).c_str());
  TEST_ASSERT_EQUAL(0, (int)ks.size());
  TEST_ASSERT_EQUAL_STRING("bad_op", apply_key_json(ks, "{\"op\":\"x\",\"kid\":\"p1\"}", changed).c_str());

  DeviceInfo di;
  di.id = "rtvg-3f2a9c";
  di.pin_sha256 = std::string(64, '0');
  std::string info = info_json(di);
  TEST_ASSERT_NOT_NULL(strstr(info.c_str(), "\"pin_sha256\":\"0000"));
  TEST_ASSERT_NOT_NULL(strstr(info.c_str(), "\"port\":7878"));
  TEST_ASSERT_NOT_NULL(strstr(info.c_str(), "\"proto\":[1]"));
  TEST_ASSERT_NOT_NULL(strstr(info.c_str(), "\"cec\":false"));
  ProvStatus st;
  st.state = "connected";
  st.ip = "192.168.1.40";
  TEST_ASSERT_EQUAL_STRING("{\"state\":\"connected\",\"ip\":\"192.168.1.40\",\"port\":7878}", status_json(st).c_str());
}
