package com.xayah.libnative

import java.io.Closeable
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** The root service connects only to the root-owned Zygisk Guard endpoint. */
class ZygiskGuardClient internal constructor(private val mSocketName: String, private val mPeerUid: Int) {
    constructor() : this("databackup_zygisk_guard_v1", 0)

    fun isAvailable(): Boolean {
        checkInterrupted()
        val isAvailable = ping(mSocketName, mPeerUid)
        checkInterrupted()
        return isAvailable
    }

    /** The session owns the connection until close. A failed handshake leaves no lock behind. */
    fun acquireUidLock(uid: Int): Closeable? {
        checkInterrupted()
        val fd = lockUid(mSocketName, mPeerUid, uid)
        if (fd < 0) {
            checkInterrupted()
            return null
        }
        // An interrupt can arrive while JNI is waiting for the lock acknowledgement.
        return runCatching {
            checkInterrupted()
            val isClosed = AtomicBoolean()
            Closeable {
                if (isClosed.compareAndSet(false, true)) {
                    unlockUid(fd, uid)
                }
            }
        }.onFailure { unlockUid(fd, uid) }.getOrThrow()
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) {
            throw CancellationException("Interrupted Zygisk Guard handshake")
        }
    }

    private external fun ping(socketName: String, peerUid: Int): Boolean
    private external fun lockUid(socketName: String, peerUid: Int, uid: Int): Int
    private external fun unlockUid(fd: Int, uid: Int)
}
