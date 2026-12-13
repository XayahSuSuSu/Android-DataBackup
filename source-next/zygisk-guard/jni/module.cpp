#include "guard.h"
#include "zygisk.hpp"

namespace {
    class DataBackupGuard : public zygisk::ModuleBase {
        zygisk::Api *api = nullptr;

    public:
        void onLoad(zygisk::Api *zygisk_api, JNIEnv *) override {
            api = zygisk_api;
        }

        void preServerSpecialize(zygisk::ServerSpecializeArgs *) override {
            api->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
        }

        void preAppSpecialize(zygisk::AppSpecializeArgs *args) override {
            using namespace zygisk_guard;
            api->setOption(zygisk::DLCLOSE_MODULE_LIBRARY);
            const auto uid = static_cast<uint32_t>(args->uid);
            if (!is_app_uid(uid)) {
                return;
            }
            const int fd = api->connectCompanion();
            if (fd < 0) {
                return;
            }
            const auto deadline = now_ms() + QUERY_TIMEOUT_MS;
            Packet packet = Packet::request(Operation::QueryUid, uid);
            const bool received = transfer(fd, packet, POLLOUT, deadline) && transfer(fd, packet, POLLIN, deadline);
            close(fd);
            if (!received || !packet.is_valid() || le16toh(packet.operation_or_status) != STATUS_LOCKED ||
                le32toh(packet.value) != THROTTLE_MS) {
                return;
            }

            // Only the newly forked app child reaches this point. Bound repeated launch attempts during a backup.
            timespec remaining{THROTTLE_MS / 1000, (THROTTLE_MS % 1000) * 1000000};
            while (nanosleep(&remaining, &remaining) != 0 && errno == EINTR) {
            }
            _exit(0);
        }
    };
}

REGISTER_ZYGISK_MODULE(DataBackupGuard)
REGISTER_ZYGISK_COMPANION(zygisk_guard::handle_query)
