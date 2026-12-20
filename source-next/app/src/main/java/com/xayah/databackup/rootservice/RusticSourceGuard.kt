package com.xayah.databackup.rootservice

import android.os.RemoteException
import com.xayah.databackup.util.LogHelper
import com.xayah.databackup.util.PathHelper.BACKING_STORAGE_ROOT
import com.xayah.databackup.util.PathHelper.EMULATED_STORAGE_ROOT
import com.xayah.databackup.util.PathHelper.LEGACY_APP_DATA_ROOT
import com.xayah.databackup.util.PathHelper.USER_ZERO_DATA_ROOT
import com.xayah.libnative.RusticWrapper
import java.io.Closeable
import java.io.File
import java.util.concurrent.CancellationException

/**
 * Prevent selected files or directories from including excluded app data.
 */
fun validateRusticExclusions(sourcePaths: Set<String>, excludedPaths: List<String>) {
    if (excludedPaths.isEmpty()) {
        return
    }
    fun resolveDirectoryPrefix(path: String): String {
        // Add a trailing slash to avoid matching directories with similar names.
        val prefix = File(path).canonicalPath.trimEnd('/') + "/"
        return when {
            // On internal storage, vold exposes /data/media as /storage/emulated.
            // https://cs.android.com/android/platform/superproject/+/android-17.0.0_r1:system/vold/VolumeManager.cpp;l=401
            // https://cs.android.com/android/platform/superproject/+/android-17.0.0_r1:system/vold/model/EmulatedVolume.cpp;l=366
            prefix.startsWith("$EMULATED_STORAGE_ROOT/") -> BACKING_STORAGE_ROOT + prefix.removePrefix(EMULATED_STORAGE_ROOT)

            // canonicalPath resolves symlinks but not the bind mount used for user 0 since Android 11.
            // https://cs.android.com/android/platform/superproject/+/android-11.0.0_r1:system/core/rootdir/init.rc;l=722
            // https://cs.android.com/android/platform/superproject/+/android-17.0.0_r1:system/vold/FsCrypt.cpp;l=622
            prefix.startsWith("$LEGACY_APP_DATA_ROOT/") -> USER_ZERO_DATA_ROOT + prefix.removePrefix(LEGACY_APP_DATA_ROOT)

            else -> prefix
        }
    }
    val excluded = excludedPaths.map(::resolveDirectoryPrefix)
    for (path in sourcePaths) {
        val source = resolveDirectoryPrefix(path)
        check(excluded.none { source.startsWith(it) || it.startsWith(source) }) {
            "Rustic source overlaps an excluded application"
        }
    }
}

data class GuardedAppTarget(val packageName: String, val userId: Int)

/**
 * Guards each Rustic app data source strictly around its own read window inside the root process.
 * Sessions for sibling paths of the same app are shared via reference counting while overlapping,
 * and closed immediately once the last open reader for that app leaves.
 */
internal class RusticSourceGuard(
    private val mSourcesByPath: Map<String, GuardedAppTarget>,
    private val mOpenSession: (String, Int) -> ZygiskGuardSession,
    private val mGetFingerprint: (String) -> ByteArray?,
    private val mApkPaths: Set<String>,
) : RusticWrapper.SourceLifecycleCallback, Closeable {

    private companion object {
        const val TAG = "RusticSourceGuard"
    }

    private class ActiveAppSession(val session: ZygiskGuardSession, var activeCount: Int)

    private class ActivePathState(
        val appTarget: GuardedAppTarget,
        val appSession: ActiveAppSession,
        val beforeFingerprint: ByteArray,
    )

    private val mLock = Any()
    private val mActiveApps = mutableMapOf<GuardedAppTarget, ActiveAppSession>()
    private val mActivePaths = mutableMapOf<String, ActivePathState>()
    private val mPathCountByApp = mSourcesByPath.values.groupingBy { it }.eachCount()
    private val mFingerprintsByApp = mutableMapOf<GuardedAppTarget, MutableMap<String, ByteArray>>()
    private val mFailedPaths = mutableSetOf<String>()
    private var mIsRetryRequested = false
    private val mDirtyPaths = mutableSetOf<String>()
    private val mVerifiedPaths = mutableSetOf<String>()
    private var mIsGuardLost = false
    private var mIsAborted = false

    val isRetryRequested: Boolean get() = synchronized(mLock) { mIsRetryRequested }
    val isGuardLost: Boolean get() = synchronized(mLock) { mIsGuardLost }
    val isAborted: Boolean get() = synchronized(mLock) { mIsAborted }

    val failedPaths: Set<String> get() = synchronized(mLock) { mFailedPaths.toSet() }
    val dirtyPaths: Set<String> get() = synchronized(mLock) { mDirtyPaths.toSet() }

    override fun tryEnterSource(sourcePath: String): Boolean {
        check(isAborted.not()) { "Rustic snapshot aborted" }
        // APK files have owners for error attribution but do not need a UID lock or a directory fingerprint.
        if (sourcePath in mApkPaths) {
            return true
        }
        require(sourcePath in mSourcesByPath)
        return try {
            onEnterSource(sourcePath)
            true
        } catch (error: Exception) {
            if (error is CancellationException || error is RemoteException || isAborted) {
                throw error
            }
            LogHelper.w(tag = TAG, functionName = "tryEnterSource", msg = "Cannot prepare app source: ${error.javaClass.simpleName}")
            false
        }
    }

    override fun onSourceReadError(sourcePath: String) {
        require(sourcePath in mSourcesByPath || sourcePath in mApkPaths)
        synchronized(mLock) {
            mFailedPaths += sourcePath
        }
    }

    private fun onEnterSource(sourcePath: String) {
        val target = requireNotNull(mSourcesByPath[sourcePath]) { "Unknown guarded Rustic source" }
        val appSession = acquireAppSession(target)
        var isRegistered = false
        try {
            appSession.session.stopAppAndWait()
            val beforeFingerprint = mGetFingerprint(sourcePath) ?: error("Cannot verify app data before snapshot")
            val isSessionValid = appSession.session.isValid
            if (isSessionValid.not()) {
                markGuardLost()
                error("Zygisk Guard session lost before snapshot")
            }
            synchronized(mLock) {
                check(mIsAborted.not()) { "Rustic snapshot aborted" }
                mActivePaths[sourcePath] = ActivePathState(
                    appTarget = target,
                    appSession = appSession,
                    beforeFingerprint = beforeFingerprint,
                )
                isRegistered = true
            }
        } catch (error: Throwable) {
            if (error !is CancellationException && isRegistered.not() && appSession.session.isValid.not()) {
                markGuardLost()
            }
            throw error
        } finally {
            if (isRegistered.not()) {
                releaseAppSession(target = target, appSession = appSession)
            }
        }
    }

    override fun onLeaveSource(sourcePath: String) {
        val state = synchronized(mLock) { mActivePaths.remove(sourcePath) } ?: return
        try {
            val fingerprints = collectAppFingerprints(sourcePath = sourcePath, state = state) ?: return
            val dirtyPaths = verifyAppFingerprints(fingerprints) ?: return
            val isSessionValid = runVerification { state.appSession.session.isValid }.getOrDefault(false)

            synchronized(mLock) {
                mDirtyPaths += dirtyPaths
                mVerifiedPaths += fingerprints.keys
                if (isSessionValid.not()) {
                    mDirtyPaths += sourcePath
                    mIsGuardLost = true
                }
            }
        } finally {
            releaseAppSession(target = state.appTarget, appSession = state.appSession)
        }
    }

    /**
     * Verify all directories together. Until the last one finishes, only check the current session.
     */
    private fun collectAppFingerprints(sourcePath: String, state: ActivePathState): Map<String, ByteArray>? = synchronized(mLock) {
        if (mIsAborted) {
            return@synchronized null
        }
        val target = state.appTarget
        val fingerprints = mFingerprintsByApp.getOrPut(target) { mutableMapOf() }
        fingerprints[sourcePath] = state.beforeFingerprint
        if (fingerprints.size == mPathCountByApp.getValue(target)) {
            mFingerprintsByApp.remove(target)
            fingerprints
        } else {
            emptyMap()
        }
    }

    /**
     * Scan outside mLock so other readers can enter and leave while verification runs.
     */
    private fun verifyAppFingerprints(fingerprints: Map<String, ByteArray>): Set<String>? {
        val dirtyPaths = mutableSetOf<String>()
        for ((path, beforeFingerprint) in fingerprints) {
            if (isAborted) {
                return null
            }
            val afterFingerprint = runVerification { mGetFingerprint(path) }.getOrElse {
                LogHelper.w(tag = TAG, functionName = "onLeaveSource", msg = "Cannot verify app data after snapshot")
                null
            }
            if (beforeFingerprint.contentEquals(afterFingerprint).not()) {
                dirtyPaths += path
            }
        }
        return dirtyPaths
    }

    private inline fun <T> runVerification(block: () -> T): Result<T> = runCatching(block).onFailure { error ->
        if (error is CancellationException || error is RemoteException || error !is Exception) {
            throw error
        }
    }

    override fun validateBeforeCommit() {
        synchronized(mLock) {
            check(mIsAborted.not()) { "Rustic snapshot aborted" }
            val failedApps = mFailedPaths.mapNotNullTo(mutableSetOf()) { mSourcesByPath[it] }
            check(mSourcesByPath.all { (path, app) -> path in mVerifiedPaths || app in failedApps }) {
                "Incomplete Rustic source verification"
            }
            // Retry only when app data verification fails before saving the snapshot.
            if (mFailedPaths.isNotEmpty() || mDirtyPaths.isNotEmpty()) {
                mIsRetryRequested = true
                error("Rustic snapshot contains failed app sources")
            }
        }
    }

    fun abort() {
        val sessionsToClose = synchronized(mLock) {
            mIsAborted = true
            drainSessionsLocked()
        }
        closeSessions(sessionsToClose)
    }

    override fun close() {
        val sessionsToClose = synchronized(mLock) {
            drainSessionsLocked()
        }
        closeSessions(sessionsToClose)
    }

    private fun acquireAppSession(target: GuardedAppTarget): ActiveAppSession {
        synchronized(mLock) {
            check(mIsAborted.not()) { "Rustic snapshot aborted" }
            mActiveApps[target]?.let { existing ->
                existing.activeCount += 1
                return existing
            }
        }
        val openedSession = mOpenSession(target.packageName, target.userId)
        // Another thread may have opened a session for the same app while we were acquiring the lock.
        var extraSessionToClose: ZygiskGuardSession? = null
        val acquired = runCatching {
            synchronized(mLock) {
                check(mIsAborted.not()) { "Rustic snapshot aborted" }
                val existing = mActiveApps[target]
                if (existing != null) {
                    extraSessionToClose = openedSession
                    existing.activeCount += 1
                    existing
                } else {
                    ActiveAppSession(session = openedSession, activeCount = 1).also { created ->
                        mActiveApps[target] = created
                    }
                }
            }
        }.onFailure {
            openedSession.close()
        }.getOrThrow()
        extraSessionToClose?.close()
        return acquired
    }

    private fun releaseAppSession(target: GuardedAppTarget, appSession: ActiveAppSession) {
        synchronized(mLock) {
            if (mActiveApps[target] !== appSession) {
                return
            }
            appSession.activeCount -= 1
            if (appSession.activeCount > 0) {
                return
            }
            mActiveApps.remove(target)
        }
        appSession.session.close()
    }

    private fun markGuardLost() {
        synchronized(mLock) {
            mIsGuardLost = true
        }
    }

    private fun drainSessionsLocked(): List<ZygiskGuardSession> {
        val sessions = mActiveApps.values.map { it.session }
        mActiveApps.clear()
        mActivePaths.clear()
        mFingerprintsByApp.clear()
        return sessions
    }

    private fun closeSessions(sessions: List<ZygiskGuardSession>) {
        sessions.forEach { session ->
            runCatching { session.close() }.onFailure { error ->
                LogHelper.w(tag = TAG, functionName = "closeSessions", msg = "Unable to close app session: ${error.javaClass.simpleName}")
            }
        }
    }
}

// Keep UI notifications outside guard locks and signal commit only after verification succeeds.
internal fun RusticSourceGuard.observeReads(callback: IRusticBackupCallback): RusticWrapper.SourceLifecycleCallback {
    val guard = this
    return object : RusticWrapper.SourceLifecycleCallback by guard {
        override fun tryEnterSource(sourcePath: String): Boolean {
            val entered = guard.tryEnterSource(sourcePath)
            if (entered) {
                callback.onSourceChanged(sourcePath, true)
            }
            return entered
        }

        override fun onLeaveSource(sourcePath: String) {
            guard.onLeaveSource(sourcePath)
            callback.onSourceChanged(sourcePath, false)
        }

        override fun validateBeforeCommit() {
            guard.validateBeforeCommit()
            callback.onCommitting()
        }
    }
}
