#include <jni.h>
#include <cerrno>
#include <climits>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
#include <endian.h>
#include <fcntl.h>
#include <memory>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>
#include <utility>
#include <vector>

namespace {
    using Directory = std::unique_ptr<DIR, decltype(&closedir)>;

    // SplitMix64 finalizer. Use separate lanes for the two halves of each entry hash.
    uint64_t mix(uint64_t value) {
        value = (value ^ (value >> 30)) * 0xbf58476d1ce4e5b9ULL;
        value = (value ^ (value >> 27)) * 0x94d049bb133111ebULL;
        return value ^ (value >> 31);
    }

    struct EntryHash {
        uint64_t first = 0xcbf29ce484222325ULL;
        uint64_t second = 0x9e3779b97f4a7c15ULL;

        EntryHash child(const char *name) const {
            EntryHash path = *this;
            // Delimit components so that a/bc and ab/c have different path hashes.
            path.add('/');
            while (*name) {
                path.add(static_cast<unsigned char>(*name++));
            }
            return path;
        }

        void add(uint64_t value) {
            first = mix(first ^ value);
            second = mix(second + value);
        }
    };

    struct Fingerprint {
        uint64_t count = 0, bytes = 0;
        uint64_t xor1 = 0, xor2 = 0, sum1 = 0, sum2 = 0;
        timespec latest_change{};

        void include(EntryHash hash, const struct stat &info) {
            // Reading the tree can update atime, so only include mtime and ctime.
            hash.add(info.st_ino);
            hash.add(info.st_mode);
            hash.add(info.st_size);
            hash.add(info.st_mtim.tv_sec);
            hash.add(info.st_mtim.tv_nsec);
            hash.add(info.st_ctim.tv_sec);
            hash.add(info.st_ctim.tv_nsec);
            if (info.st_ctim.tv_sec > latest_change.tv_sec ||
                (info.st_ctim.tv_sec == latest_change.tv_sec && info.st_ctim.tv_nsec > latest_change.tv_nsec)) {
                latest_change = info.st_ctim;
            }
            ++count;
            if (S_ISREG(info.st_mode)) {
                bytes += info.st_size;
            }
            xor1 ^= hash.first;
            xor2 ^= hash.second;
            sum1 += hash.first;
            sum2 += hash.second;
        }

        // Linux can stamp two same-size writes in one coarse clock tick identically. Only a freshly
        // changed tree needs to cross that tick before backup reads start. Never spin on a stuck clock.
        bool wait_for_distinct_ctime() const {
            constexpr int max_waits = 20;
            for (int attempt = 0; ; ++attempt) {
                timespec now{};
                if (clock_gettime(CLOCK_REALTIME_COARSE, &now) != 0) {
                    return false;
                }
                if (now.tv_sec != latest_change.tv_sec || now.tv_nsec != latest_change.tv_nsec) {
                    return true;
                }
                if (attempt >= max_waits) {
                    return false;
                }
                usleep(1000);
            }
        }

        jbyteArray to_bytes(JNIEnv *env) const {
            const uint64_t words[] = {htole64(count), htole64(bytes), htole64(xor1), htole64(xor2), htole64(sum1), htole64(sum2)};
            jbyteArray result = env->NewByteArray(sizeof(words));
            if (result) {
                env->SetByteArrayRegion(result, 0, sizeof(words), reinterpret_cast<const jbyte *>(words));
            }
            return result;
        }
    };

    constexpr int DIRECTORY_FLAGS = O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW;

    int open_root(JNIEnv *env, jstring path) {
        if (!path) {
            return -1;
        }
        const jsize length = env->GetStringUTFLength(path);
        if (length <= 0 || length >= PATH_MAX) {
            return -1;
        }
        const char *utf = env->GetStringUTFChars(path, nullptr);
        if (!utf) {
            return -1;
        }
        char buffer[PATH_MAX];
        memcpy(buffer, utf, length + 1);
        env->ReleaseStringUTFChars(path, utf);
        // JNI modified UTF-8 encodes a Java NUL as C0 80.
        if (memchr(buffer, 0, length) || strstr(buffer, "\xc0\x80")) {
            return -1;
        }

        // Android may expose /data/user/0 as an alias in the caller's mount namespace.
        // Only substitute the known platform prefix, never open a link-provided path.
        constexpr char user_prefix[] = "/data/user/0/";
        constexpr char data_root[] = "/data/data";
        char target[sizeof(data_root)];
        char *relative = buffer;
        const char *base = buffer[0] == '/' ? "/" : ".";
        if (strncmp(buffer, user_prefix, sizeof(user_prefix) - 1) == 0 &&
            readlink("/data/user/0", target, sizeof(target)) == sizeof(data_root) - 1 &&
            memcmp(target, data_root, sizeof(data_root) - 1) == 0) {
            base = data_root;
            relative += sizeof(user_prefix) - 1;
        }

        // O_NOFOLLOW only protects the final component of each individual open.
        int parent = open(base, O_PATH | DIRECTORY_FLAGS);
        char *cursor = nullptr;
        for (char *name = strtok_r(relative, "/", &cursor); parent >= 0 && name; name = strtok_r(nullptr, "/", &cursor)) {
            const int child = openat(parent, name, O_PATH | DIRECTORY_FLAGS);
            close(parent);
            parent = child;
        }
        if (parent < 0) {
            return -1;
        }
        const int root = openat(parent, ".", O_RDONLY | DIRECTORY_FLAGS);
        close(parent);
        return root;
    }

    Directory read_directory(int fd) {
        Directory directory(fdopendir(fd), closedir);
        if (!directory) {
            close(fd);
        }
        return directory;
    }

    struct ScanFrame {
        Directory directory;
        EntryHash path;
        timespec ctime;
    };

    bool scan_tree(Directory root, Fingerprint &result) {
        struct stat root_info{};
        if (!root || fstat(dirfd(root.get()), &root_info) != 0) {
            return false;
        }
        result.include({}, root_info);
        // Keep one frame per depth, never a list of all children or a recursive call stack.
        std::vector<ScanFrame> stack;
        stack.push_back({std::move(root), {}, root_info.st_ctim});
        while (!stack.empty()) {
            const auto &frame = stack.back();
            const int parent = dirfd(frame.directory.get());
            errno = 0;
            const dirent *entry = readdir(frame.directory.get());
            struct stat info{};
            if (!entry) {
                // Detect directory edits that may have invalidated enumeration.
                if (errno || fstat(parent, &info) != 0 || info.st_ctim.tv_sec != frame.ctime.tv_sec ||
                    info.st_ctim.tv_nsec != frame.ctime.tv_nsec) {
                    return false;
                }
                stack.pop_back();
                continue;
            }
            const char *name = entry->d_name;
            if (strcmp(name, ".") == 0 || strcmp(name, "..") == 0) {
                continue;
            }
            if (fstatat(parent, name, &info, AT_SYMLINK_NOFOLLOW) != 0) {
                return false;
            }
            if (info.st_dev != root_info.st_dev) {
                continue;
            }
            const EntryHash path = frame.path.child(name);
            result.include(path, info);
            if (S_ISDIR(info.st_mode)) {
                const int fd = openat(parent, name, O_RDONLY | DIRECTORY_FLAGS);
                if (fd < 0) {
                    return false;
                }
                Directory child = read_directory(fd);
                struct stat opened{};
                if (!child || fstat(fd, &opened) != 0 || opened.st_dev != info.st_dev || opened.st_ino != info.st_ino) {
                    return false;
                }
                stack.push_back({std::move(child), path, info.st_ctim});
            }
        }
        return true;
    }

    int process_error() {
        return errno == ENOENT || errno == ESRCH ? 0 : -1;
    }

    int check_process(int proc_fd, const char *pid, uid_t uid) {
        struct stat info{};
        if (fstatat(proc_fd, pid, &info, AT_SYMLINK_NOFOLLOW) != 0) {
            return process_error();
        }
        if (info.st_uid != uid || !S_ISDIR(info.st_mode)) {
            return 0;
        }
        char path[32];
        snprintf(path, sizeof(path), "%s/status", pid);
        const int fd = openat(proc_fd, path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
        if (fd < 0) {
            return process_error();
        }
        std::unique_ptr<FILE, decltype(&fclose)> status(fdopen(fd, "r"), fclose);
        if (!status) {
            close(fd);
            return -1;
        }
        char line[512];
        char state = 0;
        unsigned real, effective, saved;
        bool has_uid = false;
        while (fgets(line, sizeof(line), status.get())) {
            if (strncmp(line, "State:", 6) == 0) {
                if (sscanf(line + 6, " %c", &state) != 1) {
                    return -1;
                }
            } else if (strncmp(line, "Uid:", 4) == 0) {
                if (sscanf(line + 4, "%u %u %u", &real, &effective, &saved) != 3) {
                    return -1;
                }
                has_uid = true;
            }
            if (state && has_uid) {
                return state != 'Z' && state != 'X' && (real == uid || effective == uid || saved == uid);
            }
        }
        return ferror(status.get()) ? process_error() : -1;
    }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_xayah_libnative_NativeLib_snapshotDirectoryState(JNIEnv *env, jobject, jstring path) {
    const int fd = open_root(env, path);
    if (fd < 0) {
        return nullptr;
    }
    Fingerprint result;
    if (!scan_tree(read_directory(fd), result) || !result.wait_for_distinct_ctime()) {
        return nullptr;
    }
    return result.to_bytes(env);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_xayah_libnative_NativeLib_hasActiveProcessForUid(JNIEnv *, jobject, jint uid) {
    if (uid < 0) {
        return -1;
    }
    Directory proc(opendir("/proc"), closedir);
    if (!proc) {
        return -1;
    }
    const pid_t self = getpid();
    for (;;) {
        errno = 0;
        const dirent *entry = readdir(proc.get());
        if (!entry) {
            return errno ? -1 : 0;
        }
        const char *name = entry->d_name;
        if (name[0] < '0' || name[0] > '9') {
            continue;
        }
        char *end = nullptr;
        const long pid = strtol(name, &end, 10);
        if (*end || pid <= 0 || pid > INT_MAX || pid == self) {
            continue;
        }
        const int result = check_process(dirfd(proc.get()), name, static_cast<uid_t>(uid));
        if (result != 0) {
            return result;
        }
    }
}
