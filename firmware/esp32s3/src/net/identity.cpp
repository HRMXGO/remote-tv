#include "net/identity.h"

#include <mbedtls/ctr_drbg.h>
#include <mbedtls/ecp.h>
#include <mbedtls/entropy.h>
#include <mbedtls/pk.h>
#include <mbedtls/x509_crt.h>
#include <mbedtls/x509_csr.h>

#include <cstring>
#include <memory>

#include "rtv/sha256.h"

namespace rtv::net {

namespace {

struct Drbg {
  mbedtls_entropy_context entropy;
  mbedtls_ctr_drbg_context ctr;
  bool ok = false;
  Drbg() {
    mbedtls_entropy_init(&entropy);
    mbedtls_ctr_drbg_init(&ctr);
    const char* pers = "rtv-identity";
    ok = mbedtls_ctr_drbg_seed(&ctr, mbedtls_entropy_func, &entropy, reinterpret_cast<const unsigned char*>(pers),
                               std::strlen(pers)) == 0;
  }
  ~Drbg() {
    mbedtls_ctr_drbg_free(&ctr);
    mbedtls_entropy_free(&entropy);
  }
};

std::string mbed_err(const char* what, int rc) {
  char buf[32];
  std::snprintf(buf, sizeof buf, " (-0x%04X)", unsigned(-rc));
  return std::string(what) + buf;
}

bool spki_of(mbedtls_pk_context* pk, std::string& hex) {
  std::vector<unsigned char> buf(512);
  int n = mbedtls_pk_write_pubkey_der(pk, buf.data(), buf.size());
  if (n <= 0) return false;
  auto h = rtv::sha256(buf.data() + buf.size() - n, size_t(n));
  hex = rtv::hex_lower(h.data(), h.size());
  return true;
}

}  // namespace

bool random_bytes(uint8_t* out, size_t n) {
  Drbg d;
  return d.ok && mbedtls_ctr_drbg_random(&d.ctr, out, n) == 0;
}

bool make_identity(const std::string& cn, Identity& out, std::string& err) {
  auto drbg = std::make_unique<Drbg>();
  if (!drbg->ok) {
    err = "rng seed failed";
    return false;
  }
  mbedtls_pk_context key;
  mbedtls_pk_init(&key);
  mbedtls_x509write_cert crt;
  mbedtls_x509write_crt_init(&crt);
  bool ok = false;
  std::vector<unsigned char> buf(2048);
  do {
    int rc = mbedtls_pk_setup(&key, mbedtls_pk_info_from_type(MBEDTLS_PK_ECKEY));
    if (rc) { err = mbed_err("pk_setup", rc); break; }
    rc = mbedtls_ecp_gen_key(MBEDTLS_ECP_DP_SECP256R1, mbedtls_pk_ec(key), mbedtls_ctr_drbg_random, &drbg->ctr);
    if (rc) { err = mbed_err("ecp_gen_key", rc); break; }
    std::string name = "CN=" + cn + ",O=Remote TV gadget";
    mbedtls_x509write_crt_set_version(&crt, MBEDTLS_X509_CRT_VERSION_3);
    mbedtls_x509write_crt_set_md_alg(&crt, MBEDTLS_MD_SHA256);
    mbedtls_x509write_crt_set_subject_key(&crt, &key);
    mbedtls_x509write_crt_set_issuer_key(&crt, &key);
    if ((rc = mbedtls_x509write_crt_set_subject_name(&crt, name.c_str()))) { err = mbed_err("subject", rc); break; }
    if ((rc = mbedtls_x509write_crt_set_issuer_name(&crt, name.c_str()))) { err = mbed_err("issuer", rc); break; }
    unsigned char serial[16];
    mbedtls_ctr_drbg_random(&drbg->ctr, serial, sizeof serial);
    serial[0] &= 0x7F;  // positive
    serial[0] |= 0x01;  // no leading zero byte
    if ((rc = mbedtls_x509write_crt_set_serial_raw(&crt, serial, sizeof serial))) { err = mbed_err("serial", rc); break; }
    if ((rc = mbedtls_x509write_crt_set_validity(&crt, "20250101000000", "20991231235959"))) { err = mbed_err("validity", rc); break; }
    if ((rc = mbedtls_x509write_crt_set_basic_constraints(&crt, 0, -1))) { err = mbed_err("constraints", rc); break; }
    int n = mbedtls_x509write_crt_der(&crt, buf.data(), buf.size(), mbedtls_ctr_drbg_random, &drbg->ctr);
    if (n <= 0) { err = mbed_err("crt_der", n); break; }
    out.cert_der.assign(buf.end() - n, buf.end());
    n = mbedtls_pk_write_key_der(&key, buf.data(), buf.size());
    if (n <= 0) { err = mbed_err("key_der", n); break; }
    out.key_der.assign(buf.end() - n, buf.end());
    std::memset(buf.data(), 0, buf.size());
    if (!spki_of(&key, out.spki_sha256)) { err = "spki"; break; }
    ok = true;
  } while (false);
  mbedtls_x509write_crt_free(&crt);
  mbedtls_pk_free(&key);
  return ok;
}

bool load_identity(Identity& id, std::string& err) {
  mbedtls_x509_crt crt;
  mbedtls_x509_crt_init(&crt);
  mbedtls_pk_context pk;
  mbedtls_pk_init(&pk);
  bool ok = false;
  do {
    int rc = mbedtls_x509_crt_parse_der(&crt, id.cert_der.data(), id.cert_der.size());
    if (rc) { err = mbed_err("cert parse", rc); break; }
    Drbg d;
    rc = mbedtls_pk_parse_key(&pk, id.key_der.data(), id.key_der.size(), nullptr, 0, mbedtls_ctr_drbg_random, &d.ctr);
    if (rc) { err = mbed_err("key parse", rc); break; }
    if ((rc = mbedtls_pk_check_pair(&crt.pk, &pk, mbedtls_ctr_drbg_random, &d.ctr))) { err = mbed_err("key mismatch", rc); break; }
    if (!spki_of(&crt.pk, id.spki_sha256)) { err = "spki"; break; }
    ok = true;
  } while (false);
  mbedtls_pk_free(&pk);
  mbedtls_x509_crt_free(&crt);
  return ok;
}

}  // namespace rtv::net
