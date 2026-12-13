#pragma once

#include <cstdint>
#include <endian.h>

namespace zygisk_guard {
    constexpr uint32_t MAGIC = 0x44425131;
    constexpr uint16_t VERSION = 1;
    constexpr uint16_t STATUS_OK = 0;

    enum class Operation : uint16_t { Ping = 1, LockUid = 2, UnlockUid = 3 };

    // The same field carries the operation in requests and the status in replies.
    struct Packet {
        uint32_t magic;
        uint16_t version;
        uint16_t operation_or_status;
        uint32_t value;

        static Packet request(Operation operation, uint32_t value) {
            return {htole32(MAGIC), htole16(VERSION), htole16(static_cast<uint16_t>(operation)), htole32(value)};
        }

        bool is_success() const {
            return le32toh(magic) == MAGIC && le16toh(version) == VERSION && le16toh(operation_or_status) == STATUS_OK;
        }
    };
    static_assert(sizeof(Packet) == 12, "Unexpected Zygisk Guard packet layout");
}
