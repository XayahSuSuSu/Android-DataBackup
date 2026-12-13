#include "zygisk_guard_protocol.h"

#include <jni.h>
#include <cerrno>
#include <chrono>
#include <cstddef>
#include <poll.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

namespace {
    using zygisk_guard::Operation;
    using zygisk_guard::Packet;
    using Clock = std::chrono::steady_clock;
    using Deadline = Clock::time_point;
    constexpr auto TIMEOUT = std::chrono::milliseconds(300);

    // Connect, send and receive share one deadline, including partial I/O and signal interruptions.
    bool wait_for(int fd, short events, Deadline deadline) {
        pollfd descriptor{fd, events, 0};
        for (;;) {
            const auto remaining = deadline - Clock::now();
            if (remaining <= Clock::duration::zero()) {
                return false;
            }
            const int timeout_ms = static_cast<int>(std::chrono::ceil<std::chrono::milliseconds>(remaining).count());
            const int result = poll(&descriptor, 1, timeout_ms);
            if (result >= 0) {
                // POLLIN can accompany POLLHUP when the peer closed after writing a reply.
                return (descriptor.revents & events) != 0;
            }
            if (errno != EINTR) {
                return false;
            }
        }
    }

    bool connect_to_guard(int fd, const sockaddr_un &address, socklen_t length, uid_t peer_uid, Deadline deadline) {
        if (connect(fd, reinterpret_cast<const sockaddr *>(&address), length) < 0) {
            // A full Unix socket backlog reports EAGAIN without starting a connection. Fail fast.
            if (errno != EINPROGRESS || !wait_for(fd, POLLOUT, deadline)) {
                return false;
            }
            int error = 0;
            socklen_t size = sizeof(error);
            if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &error, &size) < 0 || error != 0) {
                return false;
            }
        }
        ucred peer{};
        socklen_t size = sizeof(peer);
        return getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &size) == 0 && size == sizeof(peer) && peer.uid == peer_uid;
    }

    bool transfer(int fd, Packet &packet, short events, Deadline deadline) {
        auto *cursor = reinterpret_cast<unsigned char *>(&packet);
        size_t remaining = sizeof(packet);
        while (remaining > 0) {
            if (Clock::now() >= deadline) {
                return false;
            }
            const ssize_t count = events == POLLOUT ? send(fd, cursor, remaining, MSG_NOSIGNAL) : recv(fd, cursor, remaining, 0);
            if (count > 0) {
                cursor += count;
                remaining -= count;
            } else if (count == 0) {
                return false;
            } else if (errno == EAGAIN) {
                if (!wait_for(fd, events, deadline)) {
                    return false;
                }
            } else if (errno != EINTR) {
                return false;
            }
        }
        return true;
    }

    int request(JNIEnv *env, jstring name, jint peer_uid, Operation operation, uint32_t uid) {
        sockaddr_un address{};
        address.sun_family = AF_UNIX;
        const jsize length = env->GetStringUTFLength(name);
        if (length <= 0 || static_cast<size_t>(length) + 1 >= sizeof(address.sun_path) || peer_uid < 0) {
            return -1;
        }
        // Abstract addresses include the leading NUL, but no trailing terminator.
        env->GetStringUTFRegion(name, 0, env->GetStringLength(name), address.sun_path + 1);
        if (env->ExceptionCheck()) {
            return -1;
        }
        const socklen_t address_length = offsetof(sockaddr_un, sun_path) + 1 + length;
        const auto deadline = Clock::now() + TIMEOUT;
        const int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
        if (fd < 0) {
            return -1;
        }
        Packet packet = Packet::request(operation, uid);
        if (!connect_to_guard(fd, address, address_length, peer_uid, deadline) ||
            !transfer(fd, packet, POLLOUT, deadline) || !transfer(fd, packet, POLLIN, deadline) || !packet.is_success()) {
            close(fd);
            return -1;
        }
        return fd;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_xayah_libnative_ZygiskGuardClient_ping(JNIEnv *env, jobject, jstring name, jint peer_uid) {
    const int fd = request(env, name, peer_uid, Operation::Ping, 0);
    if (fd < 0) {
        return JNI_FALSE;
    }
    close(fd);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_xayah_libnative_ZygiskGuardClient_lockUid(JNIEnv *env, jobject, jstring name, jint peer_uid, jint uid) {
    return uid < 0 ? -1 : request(env, name, peer_uid, Operation::LockUid, uid);
}

extern "C" JNIEXPORT void JNICALL
Java_com_xayah_libnative_ZygiskGuardClient_unlockUid(JNIEnv *, jobject, jint fd, jint uid) {
    // Never wait on a Binder death callback. EOF releases the lock even if the unlock frame cannot be delivered.
    const Packet packet = Packet::request(Operation::UnlockUid, uid);
    send(fd, &packet, sizeof(packet), MSG_NOSIGNAL);
    close(fd);
}
