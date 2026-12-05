// Executor error codes (plan v4 8.4). Pure C++, no platform headers.
#pragma once
#include <cstring>
#include <string>

namespace rtv {

// nullptr means success; anything else is one of the codes below.
using Err = const char*;

inline constexpr char E_PROTO[] = "E_PROTO";
inline constexpr char E_BAD_ARG[] = "E_BAD_ARG";
inline constexpr char E_EXPIRED[] = "E_EXPIRED";
inline constexpr char E_SEQ[] = "E_SEQ";
inline constexpr char E_BUSY[] = "E_BUSY";
inline constexpr char E_RATE[] = "E_RATE";
inline constexpr char E_UNSUPPORTED[] = "E_UNSUPPORTED";
inline constexpr char E_USB_DOWN[] = "E_USB_DOWN";
inline constexpr char E_USB_TIMEOUT[] = "E_USB_TIMEOUT";
inline constexpr char E_CEC_NACK[] = "E_CEC_NACK";
inline constexpr char E_CEC_BUSY[] = "E_CEC_BUSY";
inline constexpr char E_CEC_UNCONFIGURED[] = "E_CEC_UNCONFIGURED";
inline constexpr char E_IR[] = "E_IR";
inline constexpr char E_PRIV[] = "E_PRIV";
inline constexpr char E_INTERNAL[] = "E_INTERNAL";

// Delivery provably did not happen (plan 4.6): another channel may be tried.
inline bool not_delivered(const char* code) {
  static const char* const kList[] = {E_PROTO, E_BAD_ARG, E_EXPIRED, E_SEQ, E_BUSY,
                                      E_RATE, E_UNSUPPORTED, E_USB_DOWN,
                                      E_CEC_UNCONFIGURED, E_PRIV};
  if (!code) return false;
  for (const char* c : kList)
    if (std::strcmp(c, code) == 0) return true;
  return false;
}

// Thrown inside the engine; becomes an error reply.
struct ExecError {
  Err code;
  std::string msg;
  std::string r_json;  // optional partial result, e.g. {"sent":2}
};

}  // namespace rtv
