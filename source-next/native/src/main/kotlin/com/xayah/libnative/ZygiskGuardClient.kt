package com.xayah.libnative

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.io.Closeable
import java.util.concurrent.CancellationException
import kotlin.concurrent.thread

/** The root service connects only to the root-owned Zygisk Guard endpoint. */
class ZygiskGuardClient internal constructor(
    private val mSocketName: String,
    private val mPeerUid: Int,
    private val mRenewIntervalMs: Int = 10 * 60 * 1000,
) {
    constructor() : this(mSocketName = "databackup_zygisk_guard_v1", mPeerUid = 0)

    private companion object {
        const val LEASE_MS = 30 * 60 * 1000L
    }

    init {
        require(mRenewIntervalMs > 0 && mRenewIntervalMs < LEASE_MS)
    }

    fun isAvailable(): Boolean {
        checkInterrupted()
        val isAvailable = ping(socketName = mSocketName, peerUid = mPeerUid)
        checkInterrupted()
        return isAvailable
    }

    /** Allow fallback if the module is unavailable. Losing an acquired lock invalidates the session. */
    fun acquireUidLock(uid: Int, onLockLost: () -> Unit = {}, onBlockedLaunch: () -> Unit = {}): UidLock? {
        checkInterrupted()
        val startedAt = SystemClock.elapsedRealtime()
        val fd = lockUid(socketName = mSocketName, peerUid = mPeerUid, uid = uid)
        if (fd < 0) {
            checkInterrupted()
            return null
        }
        return runCatching {
            checkInterrupted()
            SocketUidLock(
                mFd = fd,
                mUid = uid,
                mLastRenewal = startedAt,
                mOnLockLost = onLockLost,
                mOnBlockedLaunch = onBlockedLaunch,
            ).also { it.start() }
        }.onFailure { unlockUid(fd = fd, uid = uid) }.getOrThrow()
    }

    interface UidLock : Closeable {
        val isHeld: Boolean
    }

    private inner class SocketUidLock(
        private val mFd: Int,
        private val mUid: Int,
        private var mLastRenewal: Long,
        private val mOnLockLost: () -> Unit,
        private val mOnBlockedLaunch: () -> Unit,
    ) : UidLock {
        private val mLock = Any()
        private var mIsClosed = false
        private var mHasBlockedLaunch = false

        // A synchronous check also catches a disconnect before the monitor gets scheduled.
        override val isHeld: Boolean
            get() = synchronized(mLock) {
                mIsClosed.not() && SystemClock.elapsedRealtime() - mLastRenewal < LEASE_MS && isConnected(fd = mFd, timeoutMs = 0)
            }

        fun start() {
            // The monitor polls its own descriptor so concurrent close cannot make it observe a reused FD.
            val monitor = ParcelFileDescriptor.fromFd(mFd)
            runCatching {
                thread(start = true, isDaemon = true, name = "ZygiskGuard-$mUid") {
                    monitor.use { watch(it.fd) }
                }
            }.onFailure { monitor.close() }.getOrThrow()
        }

        private fun watch(fd: Int) {
            while (true) {
                val remaining = mLastRenewal + mRenewIntervalMs - SystemClock.elapsedRealtime()
                val hasConnection = isConnected(fd = fd, timeoutMs = remaining.coerceAtLeast(0).toInt())
                val hasRenewed = synchronized(mLock) {
                    if (mIsClosed) {
                        return
                    }
                    val now = SystemClock.elapsedRealtime()
                    val isRenewed = hasConnection && now - mLastRenewal < LEASE_MS && renew(now)
                    if (isRenewed.not()) {
                        mIsClosed = true
                        unlockUid(fd = mFd, uid = mUid)
                    }
                    isRenewed
                }
                if (hasRenewed.not()) {
                    mOnLockLost()
                    return
                }
            }
        }

        private fun renew(now: Long): Boolean {
            // Hold mLock so close() cannot read from the socket during renewal.
            // A blocked launch notification may arrive before the renewal reply.
            val status = renewUidLock(fd = mFd, uid = mUid)
            if (status < 0) {
                return false
            }
            mLastRenewal = now
            mHasBlockedLaunch = mHasBlockedLaunch || status == 1
            return true
        }

        override fun close() {
            val hasPendingLaunch = synchronized(mLock) {
                if (mIsClosed) {
                    return
                }
                val wasHeld = isHeld
                mIsClosed = true
                wasHeld && (mHasBlockedLaunch || consumeBlockedLaunch(fd = mFd, uid = mUid))
            }
            try {
                if (hasPendingLaunch) {
                    mOnBlockedLaunch()
                }
            } finally {
                unlockUid(fd = mFd, uid = mUid)
            }
        }
    }

    private fun checkInterrupted() {
        if (Thread.currentThread().isInterrupted) {
            throw CancellationException("Interrupted Zygisk Guard handshake")
        }
    }

    private external fun ping(socketName: String, peerUid: Int): Boolean
    private external fun lockUid(socketName: String, peerUid: Int, uid: Int): Int
    private external fun isConnected(fd: Int, timeoutMs: Int): Boolean
    private external fun renewUidLock(fd: Int, uid: Int): Int
    private external fun consumeBlockedLaunch(fd: Int, uid: Int): Boolean
    private external fun unlockUid(fd: Int, uid: Int)
}
