package com.xayah.libnative

import java.nio.ByteBuffer

object NativeLib {
    @Volatile
    private var loaded: Boolean = false

    fun ensureLoaded(): Boolean {
        if (loaded) return true
        synchronized(this) {
            if (loaded) return true
            return try {
                System.loadLibrary("nativelib")
                loaded = true
                true
            } catch (_: Throwable) {
                false
            }
        }
    }

    external fun calculateSize(path: String): Long
    external fun getUidGid(path: String): IntArray
    external fun allocateLargeBuffer(size: Int): ByteBuffer?
    external fun freeBuffer(buffer: ByteBuffer)
    external fun growBackupPipe(fd: Int): Int
    external fun packDirectoryToFd(
        sessionId: String,
        srcDir: String,
        srcName: String,
        exclusions: Array<String>,
        followSymlinks: Boolean,
        outFd: Int,
        prefetchThreads: Int,
        archiveCount: Int,
    ): String
    external fun cancelPackSession(sessionId: String)
}
