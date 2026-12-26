#include <jni.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <fnmatch.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <sys/types.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <deque>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <utility>
#include <vector>

namespace FastTar {

constexpr size_t BLOCK_SIZE = 512;
constexpr size_t WRITE_BUF_SIZE = 1024 * 1024;
constexpr size_t SMALL_FILE_PREFETCH_MAX = 2 * 1024 * 1024;
constexpr size_t QUEUE_ENTRIES_PER_READER = 16;
constexpr size_t PREFETCH_BYTES_PER_READER = 6 * 1024 * 1024;
constexpr size_t STREAM_CHUNK = 1024 * 1024;

struct DevIno {
    uint64_t dev;
    uint64_t ino;
    bool operator==(const DevIno &o) const { return dev == o.dev && ino == o.ino; }
};

struct DevInoHash {
    size_t operator()(const DevIno &k) const {
        size_t h1 = std::hash<uint64_t>{}(k.dev);
        size_t h2 = std::hash<uint64_t>{}(k.ino);
        return h1 ^ (h2 + 0x9e3779b97f4a7c15ULL + (h1 << 6) + (h1 >> 2));
    }
};

struct ExclusionRule {
    std::string pattern;
    bool hasSlash;
};

static std::string stripQuotes(const std::string &raw) {
    std::string s = raw;
    while (!s.empty() && (s.front() == ' ' || s.front() == '\t')) s.erase(s.begin());
    while (!s.empty() && (s.back() == ' ' || s.back() == '\t')) s.pop_back();
    if (s.size() >= 2 && ((s.front() == '"' && s.back() == '"') || (s.front() == '\'' && s.back() == '\''))) {
        return s.substr(1, s.size() - 2);
    }
    std::string out;
    out.reserve(s.size());
    for (char c : s) {
        if (c != '"' && c != '\'') out.push_back(c);
    }
    return out;
}

static bool isExcluded(const std::string &relPath, const std::vector<ExclusionRule> &rules) {
    if (rules.empty()) return false;
    size_t slash = relPath.rfind('/');
    const char *base = (slash == std::string::npos) ? relPath.c_str() : relPath.c_str() + slash + 1;
    for (const auto &r : rules) {
        if (r.pattern.empty()) continue;
        if (r.hasSlash) {
            if (relPath == r.pattern) return true;
            if (relPath.size() > r.pattern.size() &&
                relPath.compare(0, r.pattern.size(), r.pattern) == 0 &&
                relPath[r.pattern.size()] == '/') {
                return true;
            }
            if (fnmatch(r.pattern.c_str(), relPath.c_str(), 0) == 0) return true;
        } else {
            if (fnmatch(r.pattern.c_str(), base, 0) == 0) return true;
        }
    }
    return false;
}

enum class EntryState : int { PENDING = 0, LOADING = 1, READY = 2 };

struct Entry {
    std::string fullPath;
    std::string tarPath;
    std::string linkTarget;
    struct stat st{};
    bool isDir = false;
    bool isSymlink = false;
    bool isRegular = false;
    bool isHardlink = false;
    std::string hardlinkTarget;

    // Prefetch & integrity state (only for regular files when !isHardlink)
    EntryState state = EntryState::PENDING;
    bool prefetched = false;
    bool vanished = false;
    std::string readError;
    int fd = -1;
    std::vector<uint8_t> data;
    size_t dataBytes = 0;

    ~Entry() {
        if (fd >= 0) close(fd);
    }
};

class BoundedWriter {
public:
    BoundedWriter(int fd, std::atomic<bool> &cancelled)
        : fd_(fd), cancelled_(cancelled), buf_(WRITE_BUF_SIZE) {}

    bool writeAll(const void *ptr, size_t len) {
        const auto *src = static_cast<const uint8_t *>(ptr);
        while (len > 0) {
            if (cancelled_.load(std::memory_order_relaxed)) return false;
            size_t space = buf_.size() - pos_;
            if (space == 0) {
                if (!flush()) return false;
                space = buf_.size();
            }
            size_t n = std::min(len, space);
            std::memcpy(buf_.data() + pos_, src, n);
            pos_ += n;
            src += n;
            len -= n;
            totalBytes_ += n;
        }
        return true;
    }

    bool writeZeros(size_t len) {
        static const uint8_t zeros[4096] = {0};
        while (len > 0) {
            size_t n = std::min(len, sizeof(zeros));
            if (!writeAll(zeros, n)) return false;
            len -= n;
        }
        return true;
    }

    bool padToBlock(uint64_t size) {
        size_t rem = static_cast<size_t>(size % BLOCK_SIZE);
        return rem == 0 ? true : writeZeros(BLOCK_SIZE - rem);
    }

    bool flush() {
        size_t off = 0;
        while (off < pos_) {
            if (cancelled_.load(std::memory_order_relaxed)) return false;
            ssize_t w = ::write(fd_, buf_.data() + off, pos_ - off);
            if (w < 0) {
                if (errno == EINTR) continue;
                error_ = errno;
                return false;
            }
            if (w == 0) {
                error_ = EIO;
                return false;
            }
            off += static_cast<size_t>(w);
        }
        pos_ = 0;
        return true;
    }

    uint64_t totalBytes() const { return totalBytes_; }
    int lastError() const { return error_; }

private:
    int fd_;
    std::atomic<bool> &cancelled_;
    std::vector<uint8_t> buf_;
    size_t pos_ = 0;
    uint64_t totalBytes_ = 0;
    int error_ = 0;
};

static void appendPaxRecord(std::string &out, const char *key, const std::string &val) {
    std::string body = std::string(" ") + key + "=" + val + "\n";
    size_t len = body.size() + 1;
    while (true) {
        std::string num = std::to_string(len);
        if (num.size() + body.size() == len) {
            out += num;
            out += body;
            break;
        }
        len = num.size() + body.size();
    }
}

static bool writeOctal(char *dst, size_t width, uint64_t val) {
    if (width < 2) return false;
    uint64_t maxVal = (width - 1 >= 21) ? UINT64_MAX : ((1ULL << ((width - 1) * 3)) - 1);
    if (val > maxVal) return false;
    std::snprintf(dst, width, "%0*llo", static_cast<int>(width - 1), static_cast<unsigned long long>(val));
    return true;
}

static void finalizeChecksum(char hdr[BLOCK_SIZE]) {
    std::memset(hdr + 148, ' ', 8);
    unsigned int sum = 0;
    for (size_t i = 0; i < BLOCK_SIZE; ++i) sum += static_cast<unsigned char>(hdr[i]);
    std::snprintf(hdr + 148, 7, "%06o", sum);
    hdr[154] = '\0';
    hdr[155] = ' ';
}

static bool emitPaxAndUstarHeader(
    BoundedWriter &writer,
    const std::string &tarPath,
    const std::string &linkTarget,
    const struct stat &st,
    char typeFlag,
    uint64_t declaredSize
) {
    std::string pax;
    bool needPax = false;
    if (tarPath.size() > 100) {
        appendPaxRecord(pax, "path", tarPath);
        needPax = true;
    }
    if (!linkTarget.empty() && linkTarget.size() > 100) {
        appendPaxRecord(pax, "linkpath", linkTarget);
        needPax = true;
    }
    if (declaredSize > 077777777777ULL) {
        appendPaxRecord(pax, "size", std::to_string(declaredSize));
        needPax = true;
    }
    if (static_cast<uint64_t>(st.st_uid) > 07777777ULL) {
        appendPaxRecord(pax, "uid", std::to_string(st.st_uid));
        needPax = true;
    }
    if (static_cast<uint64_t>(st.st_gid) > 07777777ULL) {
        appendPaxRecord(pax, "gid", std::to_string(st.st_gid));
        needPax = true;
    }
    if (st.st_mtime < 0 || static_cast<uint64_t>(st.st_mtime) > 077777777777ULL || st.st_mtim.tv_nsec != 0) {
        char mtimeBuf[64];
        if (st.st_mtim.tv_nsec > 0) {
            std::snprintf(mtimeBuf, sizeof(mtimeBuf), "%lld.%09ld",
                          static_cast<long long>(st.st_mtime), static_cast<long>(st.st_mtim.tv_nsec));
        } else {
            std::snprintf(mtimeBuf, sizeof(mtimeBuf), "%lld", static_cast<long long>(st.st_mtime));
        }
        appendPaxRecord(pax, "mtime", mtimeBuf);
        needPax = true;
    }

    if (needPax) {
        char ph[BLOCK_SIZE];
        std::memset(ph, 0, sizeof(ph));
        std::strncpy(ph, "PaxHeader/entry", 100);
        writeOctal(ph + 100, 8, 0644);
        writeOctal(ph + 108, 8, 0);
        writeOctal(ph + 116, 8, 0);
        writeOctal(ph + 124, 12, pax.size());
        writeOctal(ph + 136, 12, st.st_mtime > 0 ? static_cast<uint64_t>(st.st_mtime) : 0);
        ph[156] = 'x';
        std::memcpy(ph + 257, "ustar", 5);
        ph[262] = '\0';
        std::memcpy(ph + 263, "00", 2);
        finalizeChecksum(ph);
        if (!writer.writeAll(ph, BLOCK_SIZE)) return false;
        if (!writer.writeAll(pax.data(), pax.size())) return false;
        if (!writer.padToBlock(pax.size())) return false;
    }

    char h[BLOCK_SIZE];
    std::memset(h, 0, sizeof(h));
    size_t nameLen = std::min<size_t>(tarPath.size(), 100);
    std::memcpy(h, tarPath.data(), nameLen);
    writeOctal(h + 100, 8, st.st_mode & 07777);
    writeOctal(h + 108, 8, static_cast<uint64_t>(st.st_uid) <= 07777777ULL ? st.st_uid : 0);
    writeOctal(h + 116, 8, static_cast<uint64_t>(st.st_gid) <= 07777777ULL ? st.st_gid : 0);
    writeOctal(h + 124, 12, declaredSize <= 077777777777ULL ? declaredSize : 0);
    writeOctal(h + 136, 12, (st.st_mtime >= 0 && static_cast<uint64_t>(st.st_mtime) <= 077777777777ULL)
                                 ? static_cast<uint64_t>(st.st_mtime)
                                 : 0);
    h[156] = typeFlag;
    if (!linkTarget.empty()) {
        size_t linkLen = std::min<size_t>(linkTarget.size(), 100);
        std::memcpy(h + 157, linkTarget.data(), linkLen);
    }
    std::memcpy(h + 257, "ustar", 5);
    h[262] = '\0';
    std::memcpy(h + 263, "00", 2);
    if (typeFlag == '3' || typeFlag == '4') {
        writeOctal(h + 329, 8, major(st.st_rdev));
        writeOctal(h + 337, 8, minor(st.st_rdev));
    }
    finalizeChecksum(h);
    return writer.writeAll(h, BLOCK_SIZE);
}

static int openReadNoAtime(const char *path) {
    int fd = ::open(path, O_RDONLY | O_CLOEXEC | O_NOATIME);
    if (fd < 0 && errno == EPERM) {
        fd = ::open(path, O_RDONLY | O_CLOEXEC);
    }
    return fd;
}

static int openWithRetry(const char *path, int &lastErrno) {
    for (int attempt = 0; attempt < 3; ++attempt) {
        int fd = openReadNoAtime(path);
        if (fd >= 0) {
            lastErrno = 0;
            return fd;
        }
        lastErrno = errno;
        if (lastErrno == ENOENT) return -1;
        if (attempt < 2) {
            std::this_thread::sleep_for(std::chrono::milliseconds(20));
        }
    }
    return -1;
}

class Pipeline {
public:
    Pipeline(
        std::string srcDir,
        std::string srcName,
        std::vector<ExclusionRule> rules,
        bool followSymlinks,
        int outFd,
        int prefetchThreads,
        int archiveCount
    ) : srcDir_(std::move(srcDir)),
        srcName_(std::move(srcName)),
        rules_(std::move(rules)),
        followSymlinks_(followSymlinks),
        writer_(outFd, cancelled_),
        prefetchThreads_(std::max(2, std::min(8, prefetchThreads))),
        // Split the single-archive maximum (48 MiB, 128 queued entries)
        // between negotiated streams, independently of the reader count.
        budgetUnits_(std::min(std::max(4, prefetchThreads_), 8 / std::max(1, std::min(4, archiveCount)))) {}

    void cancel() {
        {
            std::lock_guard<std::mutex> lk(mu_);
            cancelled_.store(true, std::memory_order_release);
        }
        cvSpace_.notify_all();
        cvReady_.notify_all();
        cvWork_.notify_all();
    }

    bool run(uint64_t &totalBytesOut, std::string &errorOut) {
        std::vector<std::thread> readers;
        readers.reserve(prefetchThreads_);
        for (int i = 0; i < prefetchThreads_; ++i) {
            readers.emplace_back([this] { readerLoop(); });
        }
        std::thread walker([this] { walkLoop(); });

        bool ok = writerLoop(errorOut);
        if (!ok) cancel();

        walker.join();
        for (auto &t : readers) t.join();

        if (fatalError_.load(std::memory_order_acquire)) {
            ok = false;
            std::lock_guard<std::mutex> lk(errMu_);
            if (!fatalErrorMsg_.empty()) errorOut = fatalErrorMsg_;
        }

        if (ok) {
            if (!writer_.writeZeros(BLOCK_SIZE * 2) || !writer_.flush()) {
                ok = false;
                if (errorOut.empty()) errorOut = "flush failed errno=" + std::to_string(writer_.lastError());
            }
        }
        totalBytesOut = writer_.totalBytes();
        return ok;
    }

private:
    void setFatalError(const std::string &msg) {
        bool expected = false;
        if (fatalError_.compare_exchange_strong(expected, true, std::memory_order_acq_rel)) {
            std::lock_guard<std::mutex> lk(errMu_);
            fatalErrorMsg_ = msg;
        }
        cancel();
    }

    void pushEntry(std::shared_ptr<Entry> e) {
        std::unique_lock<std::mutex> lk(mu_);
        cvSpace_.wait(lk, [&] {
            return cancelled_.load(std::memory_order_relaxed) ||
                   queue_.size() < budgetUnits_ * QUEUE_ENTRIES_PER_READER;
        });
        if (cancelled_.load(std::memory_order_relaxed)) return;
        if (!e->isRegular || e->isHardlink || e->st.st_size == 0) {
            e->state = EntryState::READY;
        }
        queue_.push_back(std::move(e));
        cvWork_.notify_one();
        cvReady_.notify_one();
    }

    void walkDir(const std::string &fullPath, const std::string &relPath, bool isRoot) {
        if (cancelled_.load(std::memory_order_relaxed)) return;
        if (!isRoot && isExcluded(relPath, rules_)) return;

        struct stat st{};
        int rc = followSymlinks_ ? ::stat(fullPath.c_str(), &st) : ::lstat(fullPath.c_str(), &st);
        if (rc != 0) {
            int err = errno;
            if (isRoot || err != ENOENT) {
                setFatalError("stat failed errno=" + std::to_string(err) + " path=" + relPath);
            }
            return;
        }

        auto e = std::make_shared<Entry>();
        e->fullPath = fullPath;
        e->st = st;
        if (S_ISDIR(st.st_mode)) {
            e->isDir = true;
            e->tarPath = (!relPath.empty() && relPath.back() == '/') ? relPath : (relPath + "/");
            pushEntry(e);

            DIR *dir = ::opendir(fullPath.c_str());
            if (!dir) {
                int err = errno;
                if (isRoot || err != ENOENT) {
                    setFatalError("opendir failed errno=" + std::to_string(err) + " path=" + relPath);
                }
                return;
            }
            std::vector<std::string> names;
            while (!cancelled_.load(std::memory_order_relaxed)) {
                errno = 0;
                struct dirent *de = ::readdir(dir);
                if (!de) {
                    if (errno != 0) {
                        int err = errno;
                        ::closedir(dir);
                        setFatalError("readdir failed errno=" + std::to_string(err) + " path=" + relPath);
                        return;
                    }
                    break;
                }
                if (de->d_name[0] == '.' &&
                    (de->d_name[1] == '\0' || (de->d_name[1] == '.' && de->d_name[2] == '\0'))) {
                    continue;
                }
                names.emplace_back(de->d_name);
            }
            ::closedir(dir);
            for (const auto &name : names) {
                if (cancelled_.load(std::memory_order_relaxed)) break;
                walkDir(fullPath + "/" + name, relPath + "/" + name, false);
            }
            return;
        }

        e->tarPath = relPath;
        if (S_ISLNK(st.st_mode)) {
            e->isSymlink = true;
            size_t cap = (st.st_size > 0 && st.st_size < 65536) ? static_cast<size_t>(st.st_size) + 1 : 1024;
            std::vector<char> buf(cap);
            ssize_t len = ::readlink(fullPath.c_str(), buf.data(), buf.size());
            if (len < 0) {
                int err = errno;
                if (err != ENOENT) {
                    setFatalError("readlink failed errno=" + std::to_string(err) + " path=" + relPath);
                }
                return;
            }
            e->linkTarget.assign(buf.data(), static_cast<size_t>(len));
        } else if (S_ISREG(st.st_mode)) {
            e->isRegular = true;
            if (st.st_nlink > 1) {
                DevIno key{static_cast<uint64_t>(st.st_dev), static_cast<uint64_t>(st.st_ino)};
                auto it = hardlinks_.find(key);
                if (it != hardlinks_.end()) {
                    e->isHardlink = true;
                    e->hardlinkTarget = it->second;
                } else {
                    hardlinks_.emplace(key, relPath);
                }
            }
        }
        pushEntry(e);
    }

    void walkLoop() {
        std::string rootFull = srcDir_;
        if (!rootFull.empty() && rootFull.back() != '/') rootFull.push_back('/');
        rootFull += srcName_;
        walkDir(rootFull, srcName_, true);
        std::lock_guard<std::mutex> lk(mu_);
        walkDone_ = true;
        cvWork_.notify_all();
        cvReady_.notify_all();
    }

    bool readExactUntilEof(int fd, std::vector<uint8_t> &out, size_t initialCap, int &errOut) {
        out.clear();
        out.resize(initialCap);
        size_t got = 0;
        while (!cancelled_.load(std::memory_order_relaxed)) {
            if (got == out.size()) {
                // Probe EOF without growing every buffer beyond its reservation.
                uint8_t extra;
                const ssize_t more = ::read(fd, &extra, 1);
                if (more < 0 && errno == EINTR) continue;
                errOut = more < 0 ? errno : (more > 0 ? EFBIG : 0);
                return more == 0;
            }
            ssize_t r = ::read(fd, out.data() + got, out.size() - got);
            if (r < 0) {
                if (errno == EINTR) continue;
                errOut = errno;
                return false;
            }
            if (r == 0) {
                out.resize(got);
                errOut = 0;
                return true;
            }
            got += static_cast<size_t>(r);
        }
        errOut = ECANCELED;
        return false;
    }

    void readerLoop() {
        while (true) {
            std::shared_ptr<Entry> target;
            bool needMemWait = false;
            {
                std::unique_lock<std::mutex> lk(mu_);
                while (!cancelled_.load(std::memory_order_relaxed)) {
                    for (auto &e : queue_) {
                        if (e->state == EntryState::PENDING) {
                            size_t est = (e->st.st_size > 0 &&
                                          static_cast<uint64_t>(e->st.st_size) <= SMALL_FILE_PREFETCH_MAX)
                                             ? static_cast<size_t>(e->st.st_size)
                                             : 0;
                            const size_t limit = budgetUnits_ * PREFETCH_BYTES_PER_READER;
                            if (est > 0 && prefetchMem_ + est > limit && prefetchMem_ > 0) {
                                needMemWait = true;
                                break;
                            }
                            e->state = EntryState::LOADING;
                            prefetchMem_ += est;
                            target = e;
                            target->dataBytes = est;
                            break;
                        }
                    }
                    if (target) break;
                    if (walkDone_ && !needMemWait) return;
                    if (needMemWait) {
                        needMemWait = false;
                        cvSpace_.wait(lk);
                    } else {
                        cvWork_.wait(lk);
                    }
                }
                if (cancelled_.load(std::memory_order_relaxed)) return;
            }

            int openErr = 0;
            int fd = openWithRetry(target->fullPath.c_str(), openErr);
            if (fd < 0) {
                if (openErr == ENOENT) {
                    target->vanished = true;
                } else {
                    target->readError = "open failed errno=" + std::to_string(openErr) + " path=" + target->tarPath;
                }
            } else if (target->dataBytes > 0) {
                int readErr = 0;
                bool readOk = readExactUntilEof(fd, target->data, target->dataBytes, readErr);
                ::close(fd);
                if (!readOk && readErr != ECANCELED && readErr != EFBIG) {
                    // One retry for transient read failure
                    int retryOpenErr = 0;
                    int fd2 = openWithRetry(target->fullPath.c_str(), retryOpenErr);
                    if (fd2 < 0) {
                        if (retryOpenErr == ENOENT) {
                            target->vanished = true;
                        } else {
                            target->readError = "reopen failed errno=" + std::to_string(retryOpenErr) + " path=" + target->tarPath;
                        }
                    } else {
                        readOk = readExactUntilEof(fd2, target->data, target->dataBytes, readErr);
                        ::close(fd2);
                    }
                }
                if (!target->vanished && target->readError.empty()) {
                    if (readOk) {
                        // Writer emits exact e.data.size() as declaredSize (never zero-pads).
                        target->prefetched = true;
                    } else if (readErr == EFBIG) {
                        // The file outgrew the reserved buffer. Reopen it for streaming.
                        int fdLargeErr = 0;
                        int fdLarge = openWithRetry(target->fullPath.c_str(), fdLargeErr);
                        if (fdLarge < 0) {
                            if (fdLargeErr == ENOENT) {
                                target->vanished = true;
                            } else {
                                target->readError = "large fallback open failed errno=" + std::to_string(fdLargeErr) + " path=" + target->tarPath;
                            }
                        } else {
                            struct stat stNow{};
                            if (::fstat(fdLarge, &stNow) == 0) {
                                target->st = stNow;
                            }
                            std::vector<uint8_t>().swap(target->data);
                            target->fd = fdLarge;
                        }
                    } else if (!cancelled_.load(std::memory_order_relaxed)) {
                        target->readError = "read failed errno=" + std::to_string(readErr) + " path=" + target->tarPath;
                    }
                }
            } else {
                ::posix_fadvise(fd, 0, 0, POSIX_FADV_SEQUENTIAL);
                ::posix_fadvise(fd, 0, 0, POSIX_FADV_WILLNEED);
                target->fd = fd;
            }

            {
                std::lock_guard<std::mutex> lk(mu_);
                target->state = EntryState::READY;
                cvReady_.notify_one();
            }
        }
    }

    bool writerLoop(std::string &errorOut) {
        std::vector<uint8_t> streamBuf(STREAM_CHUNK);
        while (true) {
            std::shared_ptr<Entry> e;
            {
                std::unique_lock<std::mutex> lk(mu_);
                cvReady_.wait(lk, [&] {
                    if (cancelled_.load(std::memory_order_relaxed)) return true;
                    if (!queue_.empty() && queue_.front()->state == EntryState::READY) return true;
                    return walkDone_ && queue_.empty();
                });
                if (cancelled_.load(std::memory_order_relaxed)) return false;
                if (queue_.empty()) return true;
                e = std::move(queue_.front());
                queue_.pop_front();
                cvSpace_.notify_all();
                cvWork_.notify_one();
            }

            if (!emitEntry(*e, streamBuf, errorOut)) {
                return false;
            }

            if (e->dataBytes > 0) {
                std::lock_guard<std::mutex> lk(mu_);
                prefetchMem_ = prefetchMem_ >= e->dataBytes ? prefetchMem_ - e->dataBytes : 0;
                cvSpace_.notify_all();
                cvWork_.notify_all();
            }
        }
    }

    bool emitEntry(Entry &e, std::vector<uint8_t> &streamBuf, std::string &errorOut) {
        if (e.vanished) {
            return true;
        }
        if (!e.readError.empty()) {
            errorOut = e.readError;
            return false;
        }

        char typeFlag = '0';
        uint64_t declaredSize = 0;
        std::string linkTarget;

        if (e.isDir) {
            typeFlag = '5';
        } else if (e.isSymlink) {
            typeFlag = '2';
            linkTarget = e.linkTarget;
        } else if (e.isHardlink) {
            typeFlag = '1';
            linkTarget = e.hardlinkTarget;
        } else if (e.isRegular) {
            typeFlag = '0';
            declaredSize = e.prefetched
                               ? static_cast<uint64_t>(e.data.size())
                               : (e.st.st_size > 0 ? static_cast<uint64_t>(e.st.st_size) : 0);
        } else if (S_ISFIFO(e.st.st_mode)) {
            typeFlag = '6';
        } else if (S_ISCHR(e.st.st_mode)) {
            typeFlag = '3';
        } else if (S_ISBLK(e.st.st_mode)) {
            typeFlag = '4';
        } else {
            return true; // Skip sockets / unknown special files (same as GNU tar)
        }

        if (!emitPaxAndUstarHeader(writer_, e.tarPath, linkTarget, e.st, typeFlag, declaredSize)) {
            errorOut = "write header failed errno=" + std::to_string(writer_.lastError());
            return false;
        }
        if (typeFlag != '0' || declaredSize == 0) {
            return true;
        }

        uint64_t written = 0;
        if (e.prefetched) {
            if (!writer_.writeAll(e.data.data(), e.data.size())) {
                errorOut = "write body failed errno=" + std::to_string(writer_.lastError());
                return false;
            }
            written = static_cast<uint64_t>(e.data.size());
        } else {
            if (e.fd < 0) {
                errorOut = "large file fd missing path=" + e.tarPath;
                return false;
            }
            while (written < declaredSize && !cancelled_.load(std::memory_order_relaxed)) {
                size_t want = static_cast<size_t>(std::min<uint64_t>(streamBuf.size(), declaredSize - written));
                ssize_t r = ::read(e.fd, streamBuf.data(), want);
                if (r < 0) {
                    if (errno == EINTR) continue;
                    errorOut = "read stream body failed errno=" + std::to_string(errno) + " path=" + e.tarPath;
                    ::close(e.fd);
                    e.fd = -1;
                    return false;
                }
                if (r == 0) break;
                if (!writer_.writeAll(streamBuf.data(), static_cast<size_t>(r))) {
                    errorOut = "write stream body failed errno=" + std::to_string(writer_.lastError());
                    ::close(e.fd);
                    e.fd = -1;
                    return false;
                }
                written += static_cast<uint64_t>(r);
            }
            ::close(e.fd);
            e.fd = -1;
            if (written != declaredSize) {
                // Never zero-pad missing bytes: abort so PC cannot commit a corrupted archive.
                errorOut = "file size changed during read path=" + e.tarPath +
                           " expected=" + std::to_string(declaredSize) +
                           " got=" + std::to_string(written);
                return false;
            }
        }

        if (!writer_.padToBlock(declaredSize)) {
            errorOut = "pad block failed errno=" + std::to_string(writer_.lastError());
            return false;
        }
        return true;
    }

    std::string srcDir_;
    std::string srcName_;
    std::vector<ExclusionRule> rules_;
    bool followSymlinks_;
    std::atomic<bool> cancelled_{false};
    BoundedWriter writer_;
    const int prefetchThreads_;
    const size_t budgetUnits_;

    std::atomic<bool> fatalError_{false};
    std::mutex errMu_;
    std::string fatalErrorMsg_;

    std::unordered_map<DevIno, std::string, DevInoHash> hardlinks_;

    std::mutex mu_;
    std::condition_variable cvSpace_;
    std::condition_variable cvWork_;
    std::condition_variable cvReady_;
    std::deque<std::shared_ptr<Entry>> queue_;
    size_t prefetchMem_ = 0;
    bool walkDone_ = false;
};

} // namespace FastTar

static std::mutex gCancelMu;
// A pipeline is registered only while running. Cancellation holds the same
// mutex as removal so no callback can outlive its stack-owned pipeline.
static std::unordered_map<std::string, FastTar::Pipeline *> gPipelines;

extern "C" JNIEXPORT void JNICALL
Java_com_xayah_libnative_NativeLib_cancelPackSession(JNIEnv *env, jobject, jstring sessionId) {
    if (sessionId == nullptr) return;
    const char *raw = env->GetStringUTFChars(sessionId, nullptr);
    if (raw == nullptr) return;
    std::string id(raw);
    env->ReleaseStringUTFChars(sessionId, raw);
    std::lock_guard<std::mutex> lk(gCancelMu);
    auto it = gPipelines.find(id);
    if (it != gPipelines.end()) {
        it->second->cancel();
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_xayah_libnative_NativeLib_packDirectoryToFd(
    JNIEnv *env,
    jobject,
    jstring sessionId,
    jstring srcDir,
    jstring srcName,
    jobjectArray exclusions,
    jboolean followSymlinks,
    jint outFd,
    jint prefetchThreads,
    jint archiveCount
) {
    auto getStr = [&](jstring js) -> std::string {
        if (js == nullptr) return "";
        const char *p = env->GetStringUTFChars(js, nullptr);
        if (p == nullptr) return "";
        std::string s(p);
        env->ReleaseStringUTFChars(js, p);
        return s;
    };

    std::string id = getStr(sessionId);
    std::string dir = getStr(srcDir);
    std::string name = getStr(srcName);

    std::vector<FastTar::ExclusionRule> rules;
    if (exclusions != nullptr) {
        jsize count = env->GetArrayLength(exclusions);
        for (jsize i = 0; i < count; ++i) {
            auto js = static_cast<jstring>(env->GetObjectArrayElement(exclusions, i));
            std::string cleaned = FastTar::stripQuotes(getStr(js));
            env->DeleteLocalRef(js);
            if (!cleaned.empty()) {
                rules.push_back({cleaned, cleaned.find('/') != std::string::npos});
            }
        }
    }

    FastTar::Pipeline pipeline(
        std::move(dir), std::move(name), std::move(rules),
        followSymlinks == JNI_TRUE, outFd, prefetchThreads, archiveCount
    );
    {
        std::lock_guard<std::mutex> lk(gCancelMu);
        if (!gPipelines.emplace(id, &pipeline).second) {
            return env->NewStringUTF("ERR:duplicate native pack session");
        }
    }

    uint64_t totalBytes = 0;
    std::string error;
    const bool ok = pipeline.run(totalBytes, error);

    {
        std::lock_guard<std::mutex> lk(gCancelMu);
        gPipelines.erase(id);
    }

    std::string result = ok
        ? ("OK:Total bytes written: " + std::to_string(totalBytes))
        : ("ERR:" + (error.empty() ? "cancelled" : error));
    return env->NewStringUTF(result.c_str());
}
