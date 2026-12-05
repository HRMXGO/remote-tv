#include "rtv/framing.h"

namespace rtv {

void FrameDecoder::feed(const uint8_t* data, size_t n) {
  if (failed_ || n == 0) return;
  // Compact consumed bytes before growing.
  if (off_ > 0 && off_ >= buf_.size() / 2) {
    buf_.erase(0, off_);
    off_ = 0;
  }
  buf_.append(reinterpret_cast<const char*>(data), n);
}

FrameDecoder::Status FrameDecoder::next(std::string& out, std::string& err) {
  if (failed_) {
    err = err_;
    return Status::ERROR;
  }
  size_t avail = buf_.size() - off_;
  if (avail < 4) return Status::NEED_MORE;
  const auto* p = reinterpret_cast<const uint8_t*>(buf_.data() + off_);
  uint32_t n = (uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8) | p[3];
  if (n == 0 || n > MAX_FRAME) {
    failed_ = true;
    err_ = "bad frame length " + std::to_string(n);
    err = err_;
    return Status::ERROR;
  }
  if (avail < 4 + size_t(n)) return Status::NEED_MORE;
  out.assign(buf_.data() + off_ + 4, n);
  off_ += 4 + n;
  if (off_ == buf_.size()) {
    buf_.clear();
    off_ = 0;
  }
  return Status::FRAME;
}

bool encode_frame(const std::string& body, std::string& out) {
  if (body.size() > MAX_FRAME) return false;
  uint32_t n = static_cast<uint32_t>(body.size());
  out.push_back(char((n >> 24) & 0xFF));
  out.push_back(char((n >> 16) & 0xFF));
  out.push_back(char((n >> 8) & 0xFF));
  out.push_back(char(n & 0xFF));
  out.append(body);
  return true;
}

}  // namespace rtv
