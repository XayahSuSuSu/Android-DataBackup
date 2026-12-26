#include <jni.h>
#include <string>
#include <ftw.h>
#include <sys/stat.h>
#include <climits>
#include <cstdlib>
#include <fcntl.h>

namespace NativeNS {
    thread_local size_t total_size{0};

    int on_walking(const char *path, const struct stat *p_stat, int flag) {
        total_size += p_stat->st_size;
        return 0;
    }
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_xayah_libnative_NativeLib_calculateSize(JNIEnv *env, jobject, jstring path) {
    NativeNS::total_size = 0;
    const char *p_path = env->GetStringUTFChars(path, nullptr);
    if (p_path == nullptr) return 0;
    ftw(p_path, &NativeNS::on_walking, 1024);
    env->ReleaseStringUTFChars(path, p_path);
    return NativeNS::total_size;
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_xayah_libnative_NativeLib_getUidGid(JNIEnv *env, jobject, jstring path) {
    struct stat file_stat{};
    jintArray result = env->NewIntArray(2); // result[0] - uid, result[1] - gid
    if (result == nullptr) return nullptr;
    jint p_result[2];
    const char *p_path = env->GetStringUTFChars(path, nullptr);
    if (p_path == nullptr) return nullptr;
    if (stat(p_path, &file_stat) == -1) {
        p_result[0] = UINT_MAX;
        p_result[1] = UINT_MAX;
    } else {
        p_result[0] = (int) file_stat.st_uid;
        p_result[1] = (int) file_stat.st_gid;
    }
    env->ReleaseStringUTFChars(path, p_path);
    env->SetIntArrayRegion(result, 0, 2, p_result);
    return result;
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_xayah_libnative_NativeLib_allocateLargeBuffer(JNIEnv *env, jobject, jint size) {
    if (size <= 0) {
        return nullptr;
    }
    void *buffer = malloc(static_cast<size_t>(size));
    if (buffer == nullptr) {
        return nullptr;
    }
    jobject result = env->NewDirectByteBuffer(buffer, size);
    if (result == nullptr) free(buffer);
    return result;
}

// Request local pipe capacity only. Leave kernel limits and sysctls untouched.
extern "C" JNIEXPORT jint JNICALL
Java_com_xayah_libnative_NativeLib_growBackupPipe(JNIEnv *, jobject, jint fd) {
    const int current = fcntl(fd, F_GETPIPE_SZ);
    if (current < 0) return -1;
    for (int target = 4 << 20; target > current && target >= (256 << 10); target /= 2) {
        const int actual = fcntl(fd, F_SETPIPE_SZ, target);
        if (actual > 0) return actual;
    }
    return current;
}

extern "C" JNIEXPORT void JNICALL
Java_com_xayah_libnative_NativeLib_freeBuffer(JNIEnv *env, jobject, jobject byteBuffer) {
    if (byteBuffer == nullptr) {
        return;
    }
    void *buffer = env->GetDirectBufferAddress(byteBuffer);
    if (buffer != nullptr) {
        free(buffer);
    }
}
