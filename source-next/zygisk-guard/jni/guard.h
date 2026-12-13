#pragma once

#include "zygisk_guard_protocol.h"
#include <cerrno>
#include <poll.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

namespace zygisk_guard {
    constexpr int QUERY_TIMEOUT_MS = 100;
    constexpr uint32_t THROTTLE_MS = 1000;

    // Android's per-user application UID range excludes system services, isolated processes and SDK sandboxes.
    inline bool is_app_uid(uint32_t uid) {
        const auto app_id = uid % 100000;
        return uid <= INT32_MAX && app_id >= 10000 && app_id <= 19999;
    }

    inline int64_t now_ms() {
        timespec ts{};
        clock_gettime(CLOCK_BOOTTIME, &ts);
        return static_cast<int64_t>(ts.tv_sec) * 1000 + ts.tv_nsec / 1000000;
    }

    // The framework supplies a blocking stream. Bound the whole exchange, including interrupted and short reads.
    inline bool transfer(int fd, Packet &packet, short events, int64_t deadline) {
        auto *cursor = reinterpret_cast<unsigned char *>(&packet);
        size_t remaining = sizeof(packet);
        while (remaining > 0) {
            const int64_t timeout = deadline - now_ms();
            if (timeout <= 0) {
                return false;
            }
            const auto count = events == POLLIN ? recv(fd, cursor, remaining, MSG_DONTWAIT)
                                                 : send(fd, cursor, remaining, MSG_NOSIGNAL | MSG_DONTWAIT);
            if (count > 0) {
                remaining -= count;
                cursor += count;
            } else if (count < 0 && errno == EAGAIN) {
                pollfd descriptor{fd, events, 0};
                const int result = poll(&descriptor, 1, static_cast<int>(timeout));
                if (result < 0 && errno == EINTR) {
                    continue;
                }
                if (result <= 0 || !(descriptor.revents & events)) {
                    return false;
                }
            } else if (count == 0 || errno != EINTR) {
                return false;
            }
        }
        return true;
    }

    void handle_query(int fd);
}
