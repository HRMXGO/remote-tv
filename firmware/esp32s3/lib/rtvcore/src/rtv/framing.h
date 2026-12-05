// 8.4 framing: 4-byte big-endian length + UTF-8 JSON body, 1..16 KiB.
#pragma once
#include <cstddef>
#include <cstdint>
#include <string>

namespace rtv {

inline constexpr size_t MAX_FRAME = 16 * 1024;

class FrameDecoder {
 public:
  enum class Status { NEED_MORE, FRAME, ERROR };

  // Append received bytes. Cheap; frames are extracted by next().
  void feed(const uint8_t* data, size_t n);
  // Pull the next complete frame body into `out`. After ERROR the decoder is
  // poisoned (the stream can't be resynchronised) and keeps returning ERROR.
  Status next(std::string& out, std::string& err);
  size_t buffered() const { return buf_.size() - off_; }
  bool failed() const { return failed_; }

 private:
  std::string buf_;
  size_t off_ = 0;
  bool failed_ = false;
  std::string err_;
};

// Returns false (and leaves out untouched) if the body exceeds MAX_FRAME.
bool encode_frame(const std::string& body, std::string& out);

}  // namespace rtv
