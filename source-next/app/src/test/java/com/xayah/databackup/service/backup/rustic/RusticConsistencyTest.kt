package com.xayah.databackup.service.backup.rustic

import android.util.Log
import com.xayah.databackup.data.RusticSnapshotResult
import com.xayah.databackup.database.entity.Info
import com.xayah.databackup.database.entity.Option
import com.xayah.databackup.database.entity.Storage
import com.xayah.databackup.entity.BackupBackendType
import com.xayah.databackup.entity.backup.BackupAppSources
import com.xayah.databackup.entity.backup.BackupAppProgress
import com.xayah.databackup.entity.backup.BackupEvent
import com.xayah.databackup.entity.backup.BackupOutcome
import com.xayah.databackup.entity.backup.BackupPartProgress
import com.xayah.databackup.entity.backup.BackupSourceCategory
import com.xayah.databackup.entity.backup.BackupSourcePath
import com.xayah.databackup.entity.backup.BackupState
import com.xayah.databackup.entity.backup.BackupStatus
import com.xayah.databackup.entity.backup.STATUS_DIRTY_DATA
import com.xayah.databackup.entity.backup.finish
import com.xayah.databackup.entity.backup.reduce
import com.xayah.databackup.entity.rustic.RusticBackupSources
import com.xayah.databackup.feature.backup.toBackupProcessUiState
import com.xayah.databackup.rootservice.GuardedAppTarget
import com.xayah.databackup.rootservice.RusticSourceGuard
import com.xayah.databackup.rootservice.ZygiskGuardSession
import com.xayah.databackup.rootservice.validateRusticExclusions
import com.xayah.libnative.ZygiskGuardClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mockStatic

class RusticConsistencyTest {
    private val mInternal = BackupSourceCategory.InternalData
    private val mApk = BackupSourceCategory.Apk
    private val mOperations = mutableListOf<String>()

    private fun sourcesForUsers(users: List<Int>): RusticBackupSources {
        val appSources = users.map { userId ->
            BackupAppSources(
                packageName = "example",
                userId = userId,
                info = Info(),
                option = Option(),
                storage = Storage(),
                included = listOf(
                    BackupSourcePath(path = "data$userId", category = mInternal),
                    BackupSourcePath(path = "shared.apk", category = mApk),
                ),
                skipped = emptyList(),
            )
        }
        val paths = appSources.flatMap { it.included }.associate { it.path to it.path }
        return RusticBackupSources(sourcePaths = paths, includedCount = paths.size, skippedSources = emptyList(), apps = appSources)
    }

    @Test
    fun dirtyAndUnreadableAppsAreExcludedTogetherWhileAnotherUserKeepsSharedApk() = runBlocking {
        val users = mutableListOf(0, 10, 11)
        var attempts = 0
        val (id, saved) = writeVerifiedSnapshot(
            collectSources = { sourcesForUsers(users) },
            createSnapshot = {
                if (++attempts == 1) {
                    RusticSnapshotResult(snapshotId = "", dirtyPaths = setOf("data0"), isGuardLost = false, failedPaths = setOf("data10"))
                } else {
                    RusticSnapshotResult(snapshotId = "saved", dirtyPaths = emptySet(), isGuardLost = false, failedPaths = emptySet())
                }
            },
            onAppExcluded = { appSources, _ -> check(users.remove(appSources.userId)) },
        )
        assertEquals("saved", id)
        assertEquals(2, attempts)
        assertEquals(11, saved.apps.single().userId)
        assertEquals(setOf("data11", "shared.apk"), saved.sourcePaths.keys)
    }

    @Test
    fun retryLimitLeavesRemainingAppsUnprocessed() {
        val users = mutableListOf(0, 1, 2, 3)
        var attempts = 0
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                writeVerifiedSnapshot(
                    collectSources = { sourcesForUsers(users) },
                    createSnapshot = {
                        attempts++
                        RusticSnapshotResult(
                            snapshotId = "",
                            dirtyPaths = setOf("data${users.first()}"),
                            isGuardLost = false,
                            failedPaths = emptySet(),
                        )
                    },
                    onAppExcluded = { appSources, _ -> check(users.remove(appSources.userId)) },
                )
            }
        }
        assertEquals(3, attempts)
        assertEquals(listOf(3), users)
    }

    @Test
    fun failedSharedApkExcludesAllOwnersAndDoesNotPublishEmptyBackup() {
        val users = mutableListOf(0, 10)
        var writes = 0
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                writeVerifiedSnapshot(
                    collectSources = {
                        check(users.isNotEmpty())
                        sourcesForUsers(users)
                    },
                    createSnapshot = {
                        writes++
                        RusticSnapshotResult(snapshotId = "", dirtyPaths = emptySet(), isGuardLost = false, failedPaths = setOf("shared.apk"))
                    },
                    onAppExcluded = { appSources, _ -> check(users.remove(appSources.userId)) },
                )
            }
        }
        assertTrue(users.isEmpty())
        assertEquals(1, writes)
    }

    @Test
    fun cancellationAndRepositoryErrorsNeverTriggerRetries() {
        for (error in listOf(CancellationException(), IllegalStateException())) {
            var attempts = 0
            val failure = assertThrows(error.javaClass) {
                runBlocking {
                    writeVerifiedSnapshot(
                        collectSources = { sourcesForUsers(listOf(0)) },
                        createSnapshot = {
                            attempts++
                            throw error
                        },
                        onAppExcluded = { _, _ -> throw AssertionError() },
                    )
                }
            }
            assertEquals(error, failure)
            assertEquals(1, attempts)
        }
    }

    @Test
    fun standalonePathsCannotBringExcludedAppDataBack() {
        val excluded = listOf("/data/user/0/example", "/data/media/0/Android/data/example")
        for (path in listOf("/data/data/example/db", "/data/user/0", "/storage/emulated/0/Android/data", "/data/user/0/example")) {
            assertThrows(IllegalStateException::class.java) {
                validateRusticExclusions(sourcePaths = setOf(path), excludedPaths = excluded)
            }
        }
        validateRusticExclusions(sourcePaths = setOf("/data/user/0/example.other", "/data/user/10/example"), excludedPaths = excluded)
    }

    private class FakeUidLock(private val mOnClose: () -> Unit) : ZygiskGuardClient.UidLock {
        var isLockHeld = true
        override val isHeld: Boolean get() = isLockHeld
        override fun close() {
            mOnClose()
        }
    }

    private fun createGuard(
        sourcesByPath: Map<String, GuardedAppTarget>,
        getFingerprint: (String) -> ByteArray?,
        locksByApp: MutableMap<GuardedAppTarget, FakeUidLock> = mutableMapOf(),
    ): RusticSourceGuard = RusticSourceGuard(
        mSourcesByPath = sourcesByPath,
        mApkPaths = emptySet(),
        mOpenSession = { packageName, userId ->
            val target = GuardedAppTarget(packageName = packageName, userId = userId)
            mOperations += "open:$packageName:$userId"
            val lock = FakeUidLock { mOperations += "close:$packageName:$userId" }
            locksByApp[target] = lock
            ZygiskGuardSession(
                mUidLock = lock,
                mStopAppAndWait = { mOperations += "stop:$packageName:$userId" },
            )
        },
        mGetFingerprint = { path ->
            mOperations += "snap:$path"
            getFingerprint(path)
        },
    )

    @Test
    fun unavailableModuleIsDistinctFromAnUncheckedModule() {
        val initial = BackupState("test", BackupBackendType.Rustic)
        assertNull(initial.toBackupProcessUiState().isZygiskGuardAvailable)
        val checked = initial.reduce(BackupEvent.ZygiskGuardChecked(isAvailable = false))
        assertEquals(false, checked.toBackupProcessUiState().isZygiskGuardAvailable)
    }

    @Test
    fun sequentialAppsUnlockBeforeNextAppEnters() {
        val sources = mapOf(
            "data0" to GuardedAppTarget(packageName = "app0", userId = 0),
            "data10" to GuardedAppTarget(packageName = "app10", userId = 10),
        )
        val guard = createGuard(sourcesByPath = sources, getFingerprint = { byteArrayOf(1) })
        assertTrue(guard.tryEnterSource("data0"))
        guard.onLeaveSource("data0")
        assertTrue(guard.tryEnterSource("data10"))
        guard.onLeaveSource("data10")
        guard.validateBeforeCommit()
        guard.close()

        assertEquals(
            listOf(
                "open:app0:0",
                "stop:app0:0",
                "snap:data0",
                "snap:data0",
                "close:app0:0",
                "open:app10:10",
                "stop:app10:10",
                "snap:data10",
                "snap:data10",
                "close:app10:10",
            ),
            mOperations,
        )
        assertTrue(guard.dirtyPaths.isEmpty())
        assertFalse(guard.isGuardLost)
    }

    @Test
    fun separatedSiblingPathsRecheckEarlierDataBeforeLastUnlock() {
        val target = GuardedAppTarget(packageName = "example", userId = 0)
        var version: Byte = 1
        val guard = createGuard(
            sourcesByPath = mapOf("ce" to target, "de" to target),
            getFingerprint = { byteArrayOf(version) },
        )
        assertTrue(guard.tryEnterSource("ce"))
        guard.onLeaveSource("ce")
        assertThrows(IllegalStateException::class.java) { guard.validateBeforeCommit() }
        assertFalse(guard.isRetryRequested)
        assertEquals("close:example:0", mOperations.last())
        version = 2
        assertTrue(guard.tryEnterSource("de"))
        guard.onLeaveSource("de")
        assertThrows(IllegalStateException::class.java) { guard.validateBeforeCommit() }
        assertTrue(guard.isRetryRequested)
        assertEquals(setOf("ce"), guard.dirtyPaths)
        assertTrue(mOperations.lastIndexOf("snap:ce") > mOperations.lastIndexOf("stop:example:0"))
        assertEquals("close:example:0", mOperations.last())
        guard.abort()
        assertThrows(IllegalStateException::class.java) { guard.validateBeforeCommit() }
    }

    @Test
    fun overlappingSiblingPathsReuseSessionAndCloseAfterLastLeaves() {
        val target = GuardedAppTarget(packageName = "example", userId = 0)
        val sources = mapOf("ce" to target, "de" to target)
        val guard = createGuard(sourcesByPath = sources, getFingerprint = { byteArrayOf(1) })

        assertTrue(guard.tryEnterSource("ce"))
        assertTrue(guard.tryEnterSource("de"))
        guard.onLeaveSource("ce")
        assertFalse(mOperations.contains("close:example:0"))
        guard.onLeaveSource("de")
        guard.close()

        assertEquals(1, mOperations.count { it == "open:example:0" })
        assertEquals(2, mOperations.count { it == "stop:example:0" })
        assertEquals(1, mOperations.count { it == "close:example:0" })
        assertTrue(guard.dirtyPaths.isEmpty())
    }

    @Test
    fun dirtyWriteFailsWholeAppAndIdentifiesChangedPartInUiState() {
        var reads = 0
        val sources = mapOf(
            "data0" to GuardedAppTarget(packageName = "clean", userId = 0),
            "data10" to GuardedAppTarget(packageName = "example", userId = 10),
        )
        val guard = createGuard(
            sourcesByPath = sources,
            getFingerprint = { path ->
                if (path == "data10") {
                    byteArrayOf((++reads).toByte())
                } else {
                    byteArrayOf(1)
                }
            },
        )
        assertTrue(guard.tryEnterSource("data0"))
        guard.onLeaveSource("data0")
        assertTrue(guard.tryEnterSource("data10"))
        guard.onLeaveSource("data10")
        guard.close()

        val result = RusticAppFailure(dirtyPaths = guard.dirtyPaths)
        assertEquals(setOf("data10"), result.dirtyPaths)
        val part = getPartResult(failure = result, key = "example-10", category = mInternal, index = 0, path = "data10", isIncluded = true)
        assertEquals(STATUS_DIRTY_DATA, part.exitCode)
        assertEquals(BackupOutcome.Failed, part.outcome)
        assertEquals(
            BackupOutcome.Failed,
            getPartResult(failure = result, key = "example-10", category = mApk, index = 0, path = null, isIncluded = true).outcome,
        )
        assertEquals(
            BackupOutcome.Skipped,
            getPartResult(failure = result, key = "example-10", category = mInternal, index = 1, path = "missing", isIncluded = false).outcome,
        )
        val app = BackupAppProgress("example", 10, "Calendar", listOf(BackupPartProgress(mInternal, 0)))
        val state = BackupState("test", BackupBackendType.Rustic, appsProgress = listOf(app))
            .reduce(BackupEvent.ZygiskGuardChecked(isAvailable = true))
            .reduce(BackupEvent.SnapshotCreated("snapshot"))
            .reduce(BackupEvent.AppStarted(app.key))
            .reduce(part)
            .reduce(BackupEvent.AppCompleted(app.key))
            .finish(BackupStatus.PartialFailure)
        assertEquals(BackupOutcome.Failed, state.appsProgress.single().outcome)
        val ui = state.toBackupProcessUiState()
        assertEquals(true, ui.isZygiskGuardAvailable)
        assertEquals(10, ui.dirtyApps.single().userId)
        assertEquals(listOf(mInternal), ui.dirtyApps.single().categories)
        assertEquals("snapshot", ui.snapshotId)
    }

    @Test
    fun losingProtectionDuringRootMarksPathDirtyAndRecordsLoss() {
        val target = GuardedAppTarget(packageName = "example", userId = 10)
        val locks = mutableMapOf<GuardedAppTarget, FakeUidLock>()
        val guard = createGuard(
            sourcesByPath = mapOf("data10" to target),
            getFingerprint = { byteArrayOf(1) },
            locksByApp = locks,
        )
        assertTrue(guard.tryEnterSource("data10"))
        locks.getValue(target).isLockHeld = false
        guard.onLeaveSource("data10")
        guard.close()

        assertTrue(guard.isGuardLost)
        assertEquals(setOf("data10"), guard.dirtyPaths)
        assertEquals(1, mOperations.count { it == "close:example:10" })
    }

    @Test
    fun unreadableAfterSnapshotMarksOnlyThatPathDirtyAndClosesSession() {
        var isAfter = false
        val guard = createGuard(
            sourcesByPath = mapOf("data10" to GuardedAppTarget(packageName = "example", userId = 10)),
            getFingerprint = {
                if (isAfter) {
                    error("unreadable")
                }
                byteArrayOf(1)
            },
        )
        assertTrue(guard.tryEnterSource("data10"))
        isAfter = true
        mockStatic(Log::class.java).use {
            guard.onLeaveSource("data10")
        }
        assertThrows(IllegalStateException::class.java) { guard.validateBeforeCommit() }
        assertTrue(guard.isRetryRequested)
        guard.close()

        assertEquals(setOf("data10"), guard.dirtyPaths)
        assertEquals(1, mOperations.count { it == "close:example:10" })
    }

    @Test
    fun guardLostDuringEnterRejectsSourceAndClosesSession() {
        val target = GuardedAppTarget(packageName = "example", userId = 0)
        val locks = mutableMapOf<GuardedAppTarget, FakeUidLock>()
        val guard = createGuard(
            sourcesByPath = mapOf("data0" to target),
            getFingerprint = {
                locks.getValue(target).isLockHeld = false
                byteArrayOf(1)
            },
            locksByApp = locks,
        )

        mockStatic(Log::class.java).use {
            assertFalse(guard.tryEnterSource("data0"))
        }
        assertTrue(guard.isGuardLost)
        assertEquals(listOf("open:example:0", "stop:example:0", "snap:data0", "close:example:0"), mOperations)
    }

    @Test
    fun unavailableBaselineRejectsSourceAndClosesSessionImmediately() {
        val guard = createGuard(
            sourcesByPath = mapOf("data0" to GuardedAppTarget(packageName = "example", userId = 0)),
            getFingerprint = { null },
        )
        mockStatic(Log::class.java).use {
            assertFalse(guard.tryEnterSource("data0"))
        }
        assertEquals(listOf("open:example:0", "stop:example:0", "snap:data0", "close:example:0"), mOperations)
    }

    @Test
    fun missingBaselineVetoesOnlyItsAppEvenWhenSiblingCannotFinishGroupVerification() {
        val target = GuardedAppTarget(packageName = "example", userId = 0)
        val guard = createGuard(
            sourcesByPath = mapOf("ce" to target, "de" to target),
            getFingerprint = { path ->
                if (path == "ce") {
                    null
                } else {
                    byteArrayOf(1)
                }
            },
        )
        mockStatic(Log::class.java).use {
            assertFalse(guard.tryEnterSource("ce"))
        }
        assertTrue(guard.tryEnterSource("de"))
        guard.onLeaveSource("de")
        guard.onSourceReadError("ce")
        assertThrows(IllegalStateException::class.java) { guard.validateBeforeCommit() }
        assertTrue(guard.isRetryRequested)
        assertEquals(setOf("ce"), guard.failedPaths)
        assertEquals(2, mOperations.count { it == "close:example:0" })
    }

    @Test
    fun abortClosesActiveSessionsAndRejectsSubsequentEntries() {
        val guard = createGuard(
            sourcesByPath = mapOf(
                "data0" to GuardedAppTarget(packageName = "app0", userId = 0),
                "data10" to GuardedAppTarget(packageName = "app10", userId = 10),
            ),
            getFingerprint = { byteArrayOf(1) },
        )
        assertTrue(guard.tryEnterSource("data0"))
        guard.abort()
        assertTrue(guard.isAborted)
        assertEquals(1, mOperations.count { it == "close:app0:0" })
        assertThrows(IllegalStateException::class.java) {
            guard.tryEnterSource("data10")
        }
        // Leaving after abort is a safe no-op.
        guard.onLeaveSource("data0")
        assertEquals(1, mOperations.count { it == "close:app0:0" })
    }
}
