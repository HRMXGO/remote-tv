#include <unity.h>

void setUp() {}
void tearDown() {}

void test_framing_roundtrip_and_split();
void test_framing_errors();
void test_samsung32_matches_python_oracle();
void test_samsung_code_parse();
void test_rmt_packing();
void test_hid_reports_match_python_oracle();
void test_sha256_and_hmac_vectors();
void test_keystore_and_auth();
void test_prov_payloads();
void test_engine_protocol_violations();
void test_engine_tap_timing_and_usb_down();
void test_engine_key_pacing();
void test_engine_ttl_expiry_and_busy();
void test_engine_long_press_cap_and_release();
void test_engine_remote_silence_rules();
void test_engine_flush();
void test_engine_mouse_click();
void test_engine_cec_rules();
void test_engine_ir();
void test_engine_events_and_overflow();
void test_engine_ctl_ops_and_status();
void test_engine_hid_seq_partial_failure();
void test_engine_auth();

int main() {
  UNITY_BEGIN();
  RUN_TEST(test_framing_roundtrip_and_split);
  RUN_TEST(test_framing_errors);
  RUN_TEST(test_samsung32_matches_python_oracle);
  RUN_TEST(test_samsung_code_parse);
  RUN_TEST(test_rmt_packing);
  RUN_TEST(test_hid_reports_match_python_oracle);
  RUN_TEST(test_sha256_and_hmac_vectors);
  RUN_TEST(test_keystore_and_auth);
  RUN_TEST(test_prov_payloads);
  RUN_TEST(test_engine_protocol_violations);
  RUN_TEST(test_engine_tap_timing_and_usb_down);
  RUN_TEST(test_engine_key_pacing);
  RUN_TEST(test_engine_ttl_expiry_and_busy);
  RUN_TEST(test_engine_long_press_cap_and_release);
  RUN_TEST(test_engine_remote_silence_rules);
  RUN_TEST(test_engine_flush);
  RUN_TEST(test_engine_mouse_click);
  RUN_TEST(test_engine_cec_rules);
  RUN_TEST(test_engine_ir);
  RUN_TEST(test_engine_events_and_overflow);
  RUN_TEST(test_engine_ctl_ops_and_status);
  RUN_TEST(test_engine_hid_seq_partial_failure);
  RUN_TEST(test_engine_auth);
  return UNITY_END();
}
