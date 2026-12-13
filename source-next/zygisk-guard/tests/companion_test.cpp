// Integration test against an installed module. Use an emulator without user 2000.
#include "guard.h"
#include <cassert>
#include <cstddef>
#include <cstdio>
#include <cstring>
#include <signal.h>
#include <sys/un.h>
#include <sys/wait.h>

using namespace zygisk_guard;

namespace {
    constexpr char CONTROL[] = "databackup_zygisk_guard_v1";
    constexpr char QUERY[] = "databackup_zygisk_guard_query_v1";
    constexpr uint32_t TEST_UID = 200012345;

    int connect_to(const char *name) {
        const int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
        assert(fd >= 0);
        sockaddr_un address{};
        address.sun_family = AF_UNIX;
        memcpy(address.sun_path + 1, name, strlen(name));
        const auto length = offsetof(sockaddr_un, sun_path) + 1 + strlen(name);
        assert(connect(fd, reinterpret_cast<sockaddr *>(&address), length) == 0);
        ucred credentials{};
        socklen_t size = sizeof(credentials);
        assert(getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &credentials, &size) == 0 && credentials.uid == 0);
        return fd;
    }

    Packet receive(int fd, uint16_t status) {
        Packet reply{};
        assert(transfer(fd, reply, POLLIN, now_ms() + 500));
        assert(reply.is_valid() && le16toh(reply.operation_or_status) == status);
        return reply;
    }

    int request(const char *name, Packet packet, uint16_t status) {
        const int fd = connect_to(name);
        assert(transfer(fd, packet, POLLOUT, now_ms() + 500));
        receive(fd, status);
        return fd;
    }

    void query(uint32_t uid, uint16_t status) {
        close(request(QUERY, Packet::request(Operation::QueryUid, uid), status));
    }

    void verify_rejection(const char *name, Operation operation) {
        const int fd = connect_to(name);
        auto packet = Packet::request(operation, TEST_UID);
        transfer(fd, packet, POLLOUT, now_ms() + 500);
        pollfd descriptor{fd, POLLIN, 0};
        assert(poll(&descriptor, 1, 500) == 1);
        assert(recv(fd, &packet, sizeof(packet), 0) <= 0);
        close(fd);
    }

    void verify_owner_death() {
        int ready[2];
        assert(pipe(ready) == 0);
        const pid_t owner = fork();
        assert(owner >= 0);
        if (owner == 0) {
            close(ready[0]);
            request(CONTROL, Packet::request(Operation::LockUid, TEST_UID), STATUS_OK);
            assert(write(ready[1], "1", 1) == 1);
            sleep(3);
            _exit(1);
        }
        close(ready[1]);
        char byte;
        assert(read(ready[0], &byte, 1) == 1);
        close(ready[0]);
        query(TEST_UID, STATUS_LOCKED);
        const auto start = now_ms();
        assert(kill(owner, SIGKILL) == 0);
        int status;
        assert(waitpid(owner, &status, 0) == owner && WIFSIGNALED(status));
        query(TEST_UID, STATUS_NOT_LOCKED);
        const auto elapsed = now_ms() - start;
        assert(elapsed < 1000);
        printf("SIGKILL to confirmed unlock: %lld ms\n", static_cast<long long>(elapsed));
    }
}

int main() {
    if (getuid() != 0) {
        verify_rejection(CONTROL, Operation::LockUid);
        verify_rejection(QUERY, Operation::QueryUid);
        puts("Non-root rejection passed");
        return 0;
    }
    assert(access("/data/user/2000", F_OK) != 0 && errno == ENOENT);
    const auto lock = Packet::request(Operation::LockUid, TEST_UID);
    close(request(CONTROL, Packet::request(Operation::Ping, 0), STATUS_OK));
    close(request(CONTROL, Packet::request(Operation::LockUid, 1000), STATUS_ERROR));
    close(request(CONTROL, Packet::request(Operation::QueryUid, TEST_UID), STATUS_ERROR));
    close(request(QUERY, lock, STATUS_ERROR));
    auto invalid = lock;
    invalid.version = 0;
    close(request(CONTROL, invalid, STATUS_ERROR));
    query(TEST_UID, STATUS_NOT_LOCKED);

    const int first = request(CONTROL, lock, STATUS_OK);
    const int second = request(CONTROL, lock, STATUS_OK);
    auto renewal = Packet::request(Operation::KeepAlive, TEST_UID);
    assert(transfer(first, renewal, POLLOUT, now_ms() + 500));
    receive(first, STATUS_OK);
    query(TEST_UID, STATUS_LOCKED);
    query(TEST_UID + 100000, STATUS_NOT_LOCKED);
    close(first);
    query(TEST_UID, STATUS_LOCKED);
    assert(le32toh(receive(second, STATUS_LOCKED).value) == TEST_UID);
    auto unlock = Packet::request(Operation::UnlockUid, TEST_UID);
    assert(transfer(second, unlock, POLLOUT, now_ms() + 500));
    receive(second, STATUS_OK);
    query(TEST_UID, STATUS_NOT_LOCKED);
    close(second);
    verify_owner_death();
    puts("Companion protocol passed");
    return 0;
}
