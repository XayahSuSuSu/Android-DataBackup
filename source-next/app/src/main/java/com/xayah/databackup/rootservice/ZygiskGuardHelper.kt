package com.xayah.databackup.rootservice

import android.app.ActivityManagerHidden
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.PackageManagerHidden
import android.os.IBinder
import android.os.SystemClock
import com.xayah.databackup.util.LogHelper
import com.xayah.libnative.NativeLib
import com.xayah.libnative.ZygiskGuardClient
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * VerifyOnly leaves protected apps running and relies on backup fingerprint checks.
 * PackageOnly stops the selected package without blocking other packages that share its UID.
 * ExclusiveUid also allows Zygisk Guard to block new processes for that UID.
 */
internal enum class ZygiskGuardPolicy { VerifyOnly, PackageOnly, ExclusiveUid }

internal fun getZygiskGuardPolicy(
    isSelf: Boolean,
    isPersistent: Boolean,
    hasProtectedSibling: Boolean,
    isSharedUid: Boolean,
    requireStoppable: Boolean,
): ZygiskGuardPolicy {
    // Restore replaces live data, so it must fail before writing if the app cannot be stopped safely.
    if (requireStoppable) {
        require(isSelf.not()) { "Cannot restore DataBackup while it is running" }
        check(isPersistent.not()) { "Cannot safely stop persistent package" }
        check(hasProtectedSibling.not()) { "Cannot safely stop package sharing a protected UID" }
    }
    return when {
        isSelf || isPersistent || hasProtectedSibling -> ZygiskGuardPolicy.VerifyOnly
        isSharedUid -> ZygiskGuardPolicy.PackageOnly
        else -> ZygiskGuardPolicy.ExclusiveUid
    }
}

/**
 * Prepares an app for data backup or restore in the root process.
 * Without a Zygisk Guard UID lock the app can restart after a force-stop, so backup callers still compare
 * directory fingerprints before and after reading the data.
 */
internal class ZygiskGuardHelper(
    private val mActivityManager: ActivityManagerHidden,
    private val mPackageManager: PackageManager,
    private val mPackageManagerHidden: PackageManagerHidden,
    private val mSelfPackageName: String,
) {
    private companion object {
        const val TAG = "ZygiskGuardHelper"
        const val PROCESS_EXIT_TIMEOUT_MS = 1500L
        const val POLL_INTERVAL_MS = 50L
    }

    private val mZygiskGuardClient = ZygiskGuardClient()

    fun isAvailable(): Boolean = mZygiskGuardClient.isAvailable()

    private fun getApp(packageName: String, userId: Int): ApplicationInfo =
        checkNotNull(mPackageManagerHidden.getPackageInfoAsUser(packageName, 0, userId).applicationInfo) {
            "Package is not installed for target user"
        }

    private val ApplicationInfo.isPersistent: Boolean
        get() = flags and ApplicationInfo.FLAG_PERSISTENT != 0

    /** Stops the validated restore target. Keep the session open through extraction and metadata repair. */
    fun acquireRestoreSession(packageName: String, userId: Int, expectedUid: Int): ZygiskGuardSession {
        val session = openSession(packageName, userId, requireStoppable = true, expectedUid = expectedUid)
        runCatching { session.stopAppAndWait() }.onFailure { session.close() }.getOrThrow()
        return session
    }

    /**
     * Acquires the optional UID lock before force-stop to close the restart window.
     * Backup registers its Binder owner before calling [ZygiskGuardSession.stopAppAndWait].
     *
     * @param packageName Package name of the target app.
     * @param userId Android user ID for the target app.
     * @param requireStoppable Use true for restore to require a safe stop. With false, backup still stops
     *   ordinary apps but can rely on directory fingerprints for protected apps or a shared UID that stays active.
     * @param expectedUid If provided, the app's current UID must match this value before the session opens.
     */
    fun openSession(
        packageName: String,
        userId: Int,
        requireStoppable: Boolean,
        expectedUid: Int? = null,
    ): ZygiskGuardSession {
        require(userId >= 0 && packageName.isNotBlank())
        val isSelf = packageName == mSelfPackageName
        val app = getApp(packageName, userId)
        val uid = app.uid
        check(expectedUid == null || uid == expectedUid) { "Target UID changed" }
        val packages = if (isSelf || app.isPersistent) emptyArray() else mPackageManager.getPackagesForUid(uid).orEmpty()
        // If the UID lookup omits the target, we cannot rule out a protected sibling.
        val hasProtectedSibling = packageName !in packages || packages.any {
            it != packageName && (it == mSelfPackageName || getApp(it, userId).isPersistent)
        }
        val policy = getZygiskGuardPolicy(isSelf, app.isPersistent, hasProtectedSibling, packages.size > 1, requireStoppable)
        if (policy == ZygiskGuardPolicy.VerifyOnly) {
            return ZygiskGuardSession()
        }
        if (policy == ZygiskGuardPolicy.PackageOnly) {
            LogHelper.w(TAG, "openSession", "Shared UID, stopping only the selected package")
        }
        // LOCK_UID also checks protocol compatibility. A failed handshake falls back to force-stop.
        val lock = if (policy == ZygiskGuardPolicy.ExclusiveUid) {
            mZygiskGuardClient.acquireUidLock(
                uid = uid,
                onLockLost = { LogHelper.w(tag = TAG, functionName = "openSession", msg = "Zygisk Guard UID lock lost") },
            ) {
                clearPendingLaunch(packageName = packageName, userId = userId, uid = uid)
            }
        } else {
            null
        }
        return ZygiskGuardSession(mUidLock = lock) {
            val current = getApp(packageName, userId)
            check(current.uid == uid && current.isPersistent.not()) { "Target package changed" }
            mActivityManager.forceStopPackageAsUser(packageName, userId)
            if (awaitExit(uid).not()) {
                // A sibling may keep a shared UID active. Allow read-only verification, never an unsafe restore.
                check(policy == ZygiskGuardPolicy.PackageOnly && requireStoppable.not()) { "Timed out waiting for app processes to exit" }
                LogHelper.w(TAG, "openSession", "Shared UID still active, relying on data verification")
            }
        }
    }

    // A child that exited before attaching can leave AMS waiting for PROC_START_TIMEOUT.
    // Clear only a reported pending launch, while the same exclusive UID is still locked.
    private fun clearPendingLaunch(packageName: String, userId: Int, uid: Int) {
        runCatching {
            val current = getApp(packageName = packageName, userId = userId)
            if (current.uid == uid && current.isPersistent.not() && mPackageManager.getPackagesForUid(uid)?.singleOrNull() == packageName) {
                mActivityManager.forceStopPackageAsUser(packageName, userId)
            }
        }.onFailure { error ->
            if (error is CancellationException) {
                throw error
            }
            LogHelper.w(tag = TAG, functionName = "clearPendingLaunch", msg = "Cannot clear pending launch: ${error.javaClass.simpleName}")
        }
    }

    private fun awaitExit(uid: Int): Boolean {
        val deadline = SystemClock.elapsedRealtime() + PROCESS_EXIT_TIMEOUT_MS
        while (true) {
            when (NativeLib.hasActiveProcessForUid(uid)) {
                0 -> return true
                1 -> {
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    if (remaining <= 0) {
                        return false
                    }
                    SystemClock.sleep(minOf(remaining, POLL_INTERVAL_MS))
                }
                else -> error("Cannot verify app process exit")
            }
        }
    }
}

/** Holds the optional UID lock across retries. Closing releases the lock without relaunching the app. */
internal class ZygiskGuardSession(
    private val mUidLock: ZygiskGuardClient.UidLock? = null,
    private val mStopAppAndWait: (() -> Unit)? = null,
) : Closeable {
    private val mIsClosed = AtomicBoolean()

    /**
     * Sessions without a UID lock remain valid until closed.
     * Once a UID lock is lost, the session is permanently invalid.
     */
    val isValid: Boolean get() = mIsClosed.get().not() && mUidLock?.isHeld != false

    fun validate() {
        check(isValid) { "App data protection interrupted. Zygisk Guard session ended." }
    }

    /** Stops the app and waits for exit. Call again before a retry or restore write. Verify-only sessions skip both. */
    fun stopAppAndWait() {
        validate()
        mStopAppAndWait?.invoke()
        validate()
    }

    override fun close() {
        if (mIsClosed.compareAndSet(false, true)) {
            mUidLock?.close()
        }
    }
}

/**
 * Ties backup sessions to their Binder owners so a client crash releases its locks.
 * Restores run within a single Binder call and close their sessions locally.
 */
internal class ZygiskGuardSessions : Closeable {
    private data class ActiveSession(val owner: IBinder, val death: IBinder.DeathRecipient, val session: ZygiskGuardSession)

    private val mLock = Any()
    private val mSessions = mutableMapOf<String, ActiveSession>()
    private var mIsClosed = false

    fun acquire(owner: IBinder, acquireSession: () -> ZygiskGuardSession): String {
        val token = UUID.randomUUID().toString()
        val death = IBinder.DeathRecipient { release(token) }
        val session = acquireSession()
        runCatching {
            synchronized(mLock) {
                check(mIsClosed.not()) { "Root service stopped" }
                owner.linkToDeath(death, 0)
                mSessions[token] = ActiveSession(owner, death, session)
            }
        }.onFailure { session.close() }.getOrThrow()
        // Owner death must close the socket immediately even while force-stop or /proc polling blocks.
        runCatching { session.stopAppAndWait() }.onFailure { release(token) }.getOrThrow()
        return token
    }

    fun isValid(token: String): Boolean = synchronized(mLock) { mSessions[token] }?.session?.isValid == true

    fun stopAppAndWait(token: String) {
        val active = synchronized(mLock) { mSessions[token] }
        checkNotNull(active) { "Unknown app session" }.session.stopAppAndWait()
    }

    fun release(token: String) {
        val active = synchronized(mLock) { mSessions.remove(token) } ?: return
        active.session.close()
        runCatching { active.owner.unlinkToDeath(active.death, 0) }
    }

    override fun close() {
        val tokens = synchronized(mLock) {
            mIsClosed = true
            mSessions.keys.toList()
        }
        tokens.forEach(::release)
    }
}
