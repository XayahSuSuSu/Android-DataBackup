#pragma once

#include <cstdint>
#include <endian.h>

namespace zygisk_guard {
    constexpr uint32_t MAGIC = 0x44425131;
    constexpr uint16_t VERSION = 1;
    constexpr uint16_t STATUS_OK = 0;
    constexpr uint16_t STATUS_ERROR = 1;
    constexpr uint16_t STATUS_NOT_LOCKED = 2;
    constexpr uint16_t STATUS_LOCKED = 3;

    enum class Operation : uint16_t { Ping = 1, LockUid = 2, UnlockUid = 3, KeepAlive = 4, QueryUid = 5 };

    // The same field carries the operation in requests and the status in replies.
    struct Packet {
        uint32_t magic;
        uint16_t version;
        uint16_t operation_or_status;
        uint32_t value;

        static Packet request(Operation operation, uint32_t value) {
            return {htole32(MAGIC), htole16(VERSION), htole16(static_cast<uint16_t>(operation)), htole32(value)};
        }

        static Packet reply(uint16_t status, uint32_t value = 0) {
            return {htole32(MAGIC), htole16(VERSION), htole16(status), htole32(value)};
        }

        bool is_valid() const {
            return le32toh(magic) == MAGIC && le16toh(version) == VERSION;
        }

        bool is_success() const {
            return is_valid() && le16toh(operation_or_status) == STATUS_OK;
        }
    };
    static_assert(sizeof(Packet) == 12, "Unexpected Zygisk Guard packet layout");
}
