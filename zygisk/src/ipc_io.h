#pragma once

#include <cerrno>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <poll.h>
#include <sys/socket.h>
#include <unistd.h>
#include <vector>

#include "protocol.h"

namespace axiom {

inline bool wait_fd(int fd, short events, int timeout_ms) {
  struct pollfd pfd{};
  pfd.fd = fd;
  pfd.events = events;
  while (true) {
    int r = poll(&pfd, 1, timeout_ms);
    if (r > 0) {
      if (pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) {
        // Still allow POLLIN to read remaining buffered bytes before EOF.
        return (events & POLLIN) && (pfd.revents & POLLIN);
      }
      return (pfd.revents & events) != 0;
    }
    if (r == 0) return false;
    if (errno == EINTR) continue;
    return false;
  }
}

inline bool read_exact_timed(int fd, void* buf, size_t len, int timeout_ms) {
  uint8_t* p = static_cast<uint8_t*>(buf);
  size_t remaining = len;
  while (remaining > 0) {
    if (timeout_ms >= 0 && !wait_fd(fd, POLLIN, timeout_ms)) return false;
    ssize_t n = recv(fd, p, remaining, 0);
    if (n > 0) {
      p += n;
      remaining -= static_cast<size_t>(n);
    } else if (n == 0) {
      return false;  // EOF
    } else if (errno == EINTR) {
      continue;
    } else {
      return false;
    }
  }
  return true;
}

inline bool write_exact_timed(int fd, const void* buf, size_t len, int timeout_ms) {
  const uint8_t* p = static_cast<const uint8_t*>(buf);
  size_t remaining = len;
  while (remaining > 0) {
    if (timeout_ms >= 0 && !wait_fd(fd, POLLOUT, timeout_ms)) return false;
    ssize_t n = send(fd, p, remaining, MSG_NOSIGNAL);
    if (n > 0) {
      p += n;
      remaining -= static_cast<size_t>(n);
    } else if (n < 0 && errno == EINTR) {
      continue;
    } else {
      return false;
    }
  }
  return true;
}

inline bool send_ipc_frame(int fd, IpcOp op, const void* payload, uint32_t length, int timeout_ms = kIpcTimeoutMs) {
  if (length > kIpcMaxPayload) return false;
  AxiomIpcHeader hdr{};
  hdr.magic = kIpcMagic;
  hdr.version = kIpcVersion;
  hdr.op = static_cast<uint16_t>(op);
  hdr.length = length;
  if (!write_exact_timed(fd, &hdr, sizeof(hdr), timeout_ms)) return false;
  if (length > 0 && payload != nullptr) {
    if (!write_exact_timed(fd, payload, length, timeout_ms)) return false;
  }
  return true;
}

// `first_byte_timeout_ms` may be -1 (wait indefinitely until peer sends next frame or closes).
inline bool recv_ipc_frame(int fd,
                           AxiomIpcHeader* hdr_out,
                           std::vector<uint8_t>* payload_out,
                           int first_byte_timeout_ms = kIpcTimeoutMs,
                           int body_timeout_ms = kIpcTimeoutMs) {
  if (!read_exact_timed(fd, hdr_out, 1, first_byte_timeout_ms)) return false;
  if (!read_exact_timed(fd, reinterpret_cast<uint8_t*>(hdr_out) + 1, sizeof(AxiomIpcHeader) - 1, body_timeout_ms)) {
    return false;
  }
  if (hdr_out->magic != kIpcMagic || hdr_out->version != kIpcVersion || hdr_out->length > kIpcMaxPayload) {
    return false;
  }
  payload_out->resize(hdr_out->length);
  if (hdr_out->length > 0) {
    if (!read_exact_timed(fd, payload_out->data(), hdr_out->length, body_timeout_ms)) return false;
  }
  return true;
}

inline void copy_cstr(char* dst, size_t dst_size, const char* src) {
  if (dst_size == 0) return;
  if (src == nullptr) {
    dst[0] = '\0';
    return;
  }
  size_t n = std::strlen(src);
  if (n >= dst_size) n = dst_size - 1;
  std::memcpy(dst, src, n);
  dst[n] = '\0';
}

inline std::string safe_fixed_string(const char* buf, size_t max_len) {
  size_t n = 0;
  while (n < max_len && buf[n] != '\0') ++n;
  return std::string(buf, n);
}

// Sends a single byte accompanied by an optional file descriptor over a Unix domain socket.
inline bool send_fd_msg(int sock, uint8_t tag, int fd_to_send, int timeout_ms = kIpcTimeoutMs) {
  if (timeout_ms >= 0 && !wait_fd(sock, POLLOUT, timeout_ms)) return false;
  struct iovec iov{};
  iov.iov_base = &tag;
  iov.iov_len = 1;

  struct msghdr msg{};
  msg.msg_iov = &iov;
  msg.msg_iovlen = 1;

  alignas(struct cmsghdr) char cbuf[CMSG_SPACE(sizeof(int))] = {};
  if (fd_to_send >= 0) {
    msg.msg_control = cbuf;
    msg.msg_controllen = sizeof(cbuf);
    struct cmsghdr* cmsg = CMSG_FIRSTHDR(&msg);
    cmsg->cmsg_level = SOL_SOCKET;
    cmsg->cmsg_type = SCM_RIGHTS;
    cmsg->cmsg_len = CMSG_LEN(sizeof(int));
    std::memcpy(CMSG_DATA(cmsg), &fd_to_send, sizeof(int));
  }

  while (true) {
    ssize_t n = sendmsg(sock, &msg, MSG_NOSIGNAL);
    if (n == 1) return true;
    if (n < 0 && errno == EINTR) continue;
    return false;
  }
}

// Receives a single byte and an optional SCM_RIGHTS file descriptor over a Unix domain socket.
inline bool recv_fd_msg(int sock, uint8_t* tag_out, int* fd_out, int timeout_ms = kIpcTimeoutMs) {
  *fd_out = -1;
  if (timeout_ms >= 0 && !wait_fd(sock, POLLIN, timeout_ms)) return false;

  uint8_t tag = 0;
  struct iovec iov{};
  iov.iov_base = &tag;
  iov.iov_len = 1;

  alignas(struct cmsghdr) char cbuf[CMSG_SPACE(sizeof(int))] = {};
  struct msghdr msg{};
  msg.msg_iov = &iov;
  msg.msg_iovlen = 1;
  msg.msg_control = cbuf;
  msg.msg_controllen = sizeof(cbuf);

  while (true) {
    ssize_t n = recvmsg(sock, &msg, MSG_CMSG_CLOEXEC);
    if (n == 1) {
      *tag_out = tag;
      for (struct cmsghdr* cmsg = CMSG_FIRSTHDR(&msg); cmsg != nullptr;
           cmsg = CMSG_NXTHDR(&msg, cmsg)) {
        if (cmsg->cmsg_level == SOL_SOCKET && cmsg->cmsg_type == SCM_RIGHTS &&
            cmsg->cmsg_len >= CMSG_LEN(sizeof(int))) {
          int received_fd = -1;
          std::memcpy(&received_fd, CMSG_DATA(cmsg), sizeof(int));
          *fd_out = received_fd;
          break;
        }
      }
      return true;
    }
    if (n < 0 && errno == EINTR) continue;
    return false;
  }
}

}  // namespace axiom
