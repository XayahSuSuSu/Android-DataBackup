#include "guard.h"
#include <cstddef>
#include <cstring>
#include <initializer_list>
#include <pthread.h>
#include <sys/un.h>

namespace zygisk_guard {
    namespace {
        // RemoteRootService manages locks on the control socket. Both companion ABIs query the same broker.
        constexpr char CONTROL_NAME[] = "databackup_zygisk_guard_v1";
        constexpr char QUERY_NAME[] = "databackup_zygisk_guard_query_v1";
        constexpr int64_t HANDSHAKE_MS = 1000;
        constexpr int64_t LEASE_MS = 30 * 60 * 1000;
        constexpr int MAX_CLIENTS = 64;
        constexpr int CONTROL = 0;
        constexpr int QUERY = 1;
        constexpr int FIRST_CLIENT = 2;
        // Never let control connections exhaust the slots needed to check existing locks.
        constexpr int FIRST_QUERY = FIRST_CLIENT + MAX_CLIENTS;
        constexpr int CAPACITY = FIRST_QUERY + 16;

        // Abstract sockets have no filesystem permissions. Check the peer's kernel-reported UID on both ends.
        bool is_root_peer(int fd) {
            ucred peer{};
            socklen_t size = sizeof(peer);
            return getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &size) == 0 && size == sizeof(peer) && peer.uid == 0;
        }

        template<size_t N>
        int open_socket(const char (&name)[N], bool server) {
            const int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
            if (fd < 0) {
                return -1;
            }
            sockaddr_un address{};
            address.sun_family = AF_UNIX;
            static_assert(N <= sizeof(address.sun_path));
            // An abstract address includes the leading NUL but excludes the string terminator.
            memcpy(address.sun_path + 1, name, N - 1);
            const auto *endpoint = reinterpret_cast<const sockaddr *>(&address);
            const socklen_t length = offsetof(sockaddr_un, sun_path) + N;
            if (server ? (bind(fd, endpoint, length) == 0 && listen(fd, MAX_CLIENTS) == 0)
                       : (connect(fd, endpoint, length) == 0 && is_root_peer(fd))) {
                return fd;
            }
            close(fd);
            return -1;
        }

        struct Client {
            Packet packet{};
            size_t received = 0;
            uint32_t uid = 0; // Zero means this connection holds no lock.
            int64_t expires = 0; // The handshake deadline becomes the lease deadline on lock acquisition.
            bool notified = false;
        };

        // One poll thread owns both arrays. Each control slot holds at most one UID lock.
        // A UID stays locked while any connection holds an unexpired lock for it.
        struct Broker {
            pollfd sockets[CAPACITY]{};
            Client clients[CAPACITY]{};

            // Clearing the slot releases this connection's lock even if the owner crashed without unlocking.
            void drop(int index) {
                close(sockets[index].fd);
                sockets[index] = {-1, 0, 0};
                clients[index] = {};
            }

            void accept_client(int listener) {
                const int fd = accept4(sockets[listener].fd, nullptr, nullptr, SOCK_CLOEXEC | SOCK_NONBLOCK);
                if (fd < 0) {
                    return;
                }
                if (is_root_peer(fd)) {
                    const int begin = listener == CONTROL ? FIRST_CLIENT : FIRST_QUERY;
                    const int end = listener == CONTROL ? FIRST_QUERY : CAPACITY;
                    for (int i = begin; i < end; ++i) {
                        if (sockets[i].fd < 0) {
                            clients[i].expires = now_ms() + HANDSHAKE_MS;
                            sockets[i] = {fd, POLLIN, 0};
                            return;
                        }
                    }
                }
                close(fd);
            }

            Packet process(int index, int64_t now) {
                auto &client = clients[index];
                if (!client.packet.is_valid()) {
                    return Packet::reply(STATUS_ERROR);
                }
                const auto op = static_cast<Operation>(le16toh(client.packet.operation_or_status));
                const uint32_t uid = le32toh(client.packet.value);
                if (index >= FIRST_QUERY) {
                    if (op != Operation::QueryUid || !is_app_uid(uid)) {
                        return Packet::reply(STATUS_ERROR);
                    }
                    for (int i = FIRST_CLIENT; i < FIRST_QUERY; ++i) {
                        auto &owner = clients[i];
                        if (owner.uid == uid && now < owner.expires) {
                            // AMS can retain a pending launch for 10 s after the forked child exits.
                            // Notify the owner once so it can clear that record before releasing the lock.
                            if (!owner.notified) {
                                const Packet event = Packet::reply(STATUS_LOCKED, uid);
                                owner.notified = send(sockets[i].fd, &event, sizeof(event), MSG_NOSIGNAL) == sizeof(event);
                            }
                            return Packet::reply(STATUS_LOCKED, THROTTLE_MS);
                        }
                    }
                    return Packet::reply(STATUS_NOT_LOCKED);
                }
                if (op == Operation::Ping && client.uid == 0 && uid == 0) {
                    return Packet::reply(STATUS_OK, VERSION);
                }
                if (!is_app_uid(uid)) {
                    return Packet::reply(STATUS_ERROR);
                }
                if ((op == Operation::LockUid && client.uid == 0) || (op == Operation::KeepAlive && client.uid == uid)) {
                    client.uid = uid;
                    client.expires = now + LEASE_MS;
                    return Packet::reply(STATUS_OK);
                }
                if (op == Operation::UnlockUid && client.uid == uid) {
                    client.uid = 0;
                    return Packet::reply(STATUS_OK);
                }
                return Packet::reply(STATUS_ERROR);
            }

            // Return false to let the poll loop close the connection and release its lock.
            bool update(int index, int64_t now) {
                auto &client = clients[index];
                const auto &socket = sockets[index];
                if (now >= client.expires || (socket.revents & (POLLERR | POLLHUP | POLLNVAL))) {
                    return false;
                }
                if (!(socket.revents & POLLIN)) {
                    return true;
                }
                // A stream read may deliver only part of a packet. Resume at the saved offset on the next poll.
                auto *data = reinterpret_cast<unsigned char *>(&client.packet);
                const auto count = recv(socket.fd, data + client.received, sizeof(Packet) - client.received, 0);
                if (count <= 0) {
                    return count < 0 && (errno == EAGAIN || errno == EINTR);
                }
                client.received += count;
                if (client.received != sizeof(Packet)) {
                    return true;
                }
                client.received = 0;
                const Packet reply = process(index, now);
                // Only a fully acknowledged lock or renewal keeps the connection open.
                return send(socket.fd, &reply, sizeof(reply), MSG_NOSIGNAL) == sizeof(reply) && reply.is_success() && client.uid != 0;
            }

            void run() {
                for (;;) {
                    // Sleep until the nearest deadline or a socket event. With no clients, wait indefinitely.
                    int timeout = -1;
                    const auto start = now_ms();
                    for (int i = FIRST_CLIENT; i < CAPACITY; ++i) {
                        if (sockets[i].fd >= 0) {
                            const auto remaining = clients[i].expires - start;
                            if (timeout < 0 || remaining < timeout) {
                                timeout = remaining > 0 ? static_cast<int>(remaining) : 0;
                            }
                        }
                    }
                    if (poll(sockets, CAPACITY, timeout) < 0) {
                        if (errno == EINTR) {
                            continue;
                        }
                        break;
                    }
                    const auto now = now_ms();
                    // Consume disconnects and control frames before answering queries in this batch.
                    for (int i = FIRST_CLIENT; i < CAPACITY; ++i) {
                        if (sockets[i].fd >= 0 && !update(i, now)) {
                            drop(i);
                        }
                    }
                    for (int listener : {CONTROL, QUERY}) {
                        if (sockets[listener].revents & POLLIN) {
                            accept_client(listener);
                        }
                    }
                }
                for (int i = 0; i < CAPACITY; ++i) {
                    if (sockets[i].fd >= 0) {
                        drop(i);
                    }
                }
            }
        };

        // Reuse the running broker or start one on the first app query.
        int connect_broker() {
            int fd = open_socket(QUERY_NAME, false);
            if (fd >= 0) {
                return fd;
            }
            // The mutex serializes threads in this process. Only one of the 32- and 64-bit companions
            // can bind the control socket, so both use the same in-memory lock table.
            static pthread_mutex_t startup = PTHREAD_MUTEX_INITIALIZER;
            pthread_mutex_lock(&startup);
            const int control = open_socket(CONTROL_NAME, true);
            if (control >= 0) {
                const int query = open_socket(QUERY_NAME, true);
                if (query >= 0) {
                    static Broker broker;
                    for (auto &socket : broker.sockets) {
                        socket = {-1, 0, 0};
                    }
                    broker.sockets[CONTROL] = {control, POLLIN, 0};
                    broker.sockets[QUERY] = {query, POLLIN, 0};
                    pthread_t thread;
                    if (pthread_create(&thread, nullptr, [](void *) -> void * {
                        broker.run();
                        return nullptr;
                    }, nullptr) == 0) {
                        pthread_detach(thread);
                    } else {
                        close(control);
                        close(query);
                    }
                } else {
                    close(control);
                }
            }
            pthread_mutex_unlock(&startup);
            return open_socket(QUERY_NAME, false);
        }
    }

    // Invoked by Zygisk. The child can only ask about a UID, never create or release a lock.
    void handle_query(int fd) {
        // All reads and writes share one deadline to limit the delay on app startup.
        const auto deadline = now_ms() + QUERY_TIMEOUT_MS;
        Packet packet{};
        if (!transfer(fd, packet, POLLIN, deadline) || !packet.is_valid() ||
            le16toh(packet.operation_or_status) != static_cast<uint16_t>(Operation::QueryUid) || !is_app_uid(le32toh(packet.value))) {
            return;
        }
        const int broker = connect_broker();
        if (broker < 0) {
            return;
        }
        if (transfer(broker, packet, POLLOUT, deadline) && transfer(broker, packet, POLLIN, deadline)) {
            transfer(fd, packet, POLLOUT, deadline);
        }
        close(broker);
    }
}
