package com.xayah.databackup.service.backup.rustic

import com.xayah.databackup.database.entity.Info
import com.xayah.databackup.database.entity.Option
import com.xayah.databackup.database.entity.Storage
import com.xayah.databackup.entity.BackupBackendType
import com.xayah.databackup.entity.backup.BackupAppProgress
import com.xayah.databackup.entity.backup.BackupAppSources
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
import com.xayah.databackup.feature.backup.toBackupProcessUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class RusticConsistencyTest {
    private val mInternal = BackupSourceCategory.InternalData
    private val mApk = BackupSourceCategory.Apk
    private val mOperations = mutableListOf<String>()

    private fun getApp(user: Int) = BackupAppSources(
        "example", user, Info(), Option(), Storage(),
        listOf(BackupSourcePath("app.apk", mApk), BackupSourcePath("data$user", mInternal)),
        emptyList(),
    )

    private var mIsSessionValid = true
    private val mSessions = object : RusticAppSessions {
        override suspend fun <T> withSession(app: BackupAppSources, block: suspend (isValid: () -> Boolean) -> T): T {
            mOperations += "open${app.userId}"
            return try {
                block { mIsSessionValid }
            } finally {
                mOperations += "close${app.userId}"
            }
        }
    }

    @Test
    fun losingProtectionDuringSnapshotRetainsIdButFailsProtectedData() = runBlocking {
        var hasReportedLoss = false
        val result = mSessions.createVerifiedSnapshot(
            apps = listOf(getApp(10)),
            snapshot = { byteArrayOf(1) },
            onGuardLost = { hasReportedLoss = true },
        ) {
            mIsSessionValid = false
            "saved"
        }
        assertEquals(true, hasReportedLoss)
        assertEquals("saved", result.snapshotId)
        assertEquals(setOf("data10"), result.dirtyPaths)
        assertEquals(listOf("open10", "close10"), mOperations)
    }

    @Test
    fun unavailableModuleIsDistinctFromAnUncheckedModule() {
        val initial = BackupState("test", BackupBackendType.Rustic)
        assertNull(initial.toBackupProcessUiState().isZygiskGuardAvailable)
        val checked = initial.reduce(BackupEvent.ZygiskGuardChecked(isAvailable = false))
        assertEquals(false, checked.toBackupProcessUiState().isZygiskGuardAvailable)
    }

    @Test
    fun singleAppStaysLockedUntilFinalVerificationAndDirtyStatusReachesUi() = runBlocking {
        val result = mSessions.createVerifiedSnapshot(
            apps = listOf(getApp(10)),
            snapshot = { path ->
                mOperations += path
                byteArrayOf(mOperations.size.toByte())
            },
        ) {
            mOperations += "write"
            "snapshot"
        }
        assertEquals("open10 data10 write data10 close10", mOperations.joinToString(" "))
        val part = result.getPartResult(key = "example-10", category = mInternal, index = 0, path = "data10", isIncluded = true)
        assertEquals(STATUS_DIRTY_DATA, part.exitCode)
        assertEquals(BackupOutcome.Failed, part.outcome)
        assertEquals(
            BackupOutcome.Completed,
            result.getPartResult(key = "example-10", category = mApk, index = 0, path = null, isIncluded = true).outcome,
        )
        assertEquals(
            BackupOutcome.Skipped,
            result.getPartResult(key = "example-10", category = mInternal, index = 1, path = "missing", isIncluded = false).outcome,
        )
        val app = BackupAppProgress("example", 10, "Calendar", listOf(BackupPartProgress(mInternal, 0)))
        val state = BackupState("test", BackupBackendType.Rustic, appsProgress = listOf(app))
            .reduce(BackupEvent.ZygiskGuardChecked(isAvailable = true))
            .reduce(BackupEvent.SnapshotCreated(result.snapshotId))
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
    fun batchReleasesEachAppBeforeWritingAndFailsOnlyUnreadablePaths() = runBlocking {
        var isSaved = false
        val result = mSessions.createVerifiedSnapshot(
            apps = listOf(getApp(0), getApp(10)),
            snapshot = { path ->
                mOperations += path
                if (isSaved && path == "data10") {
                    error("unreadable")
                }
                byteArrayOf(1)
            },
        ) {
            mOperations += "write"
            isSaved = true
            "saved"
        }
        assertEquals("open0 data0 close0 open10 data10 close10 write data0 data10", mOperations.joinToString(" "))
        assertEquals(setOf("data10"), result.dirtyPaths)
        assertEquals("saved", result.snapshotId)
    }

    @Test
    fun unavailableBaselinePreventsWrite() {
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                mSessions.createVerifiedSnapshot(apps = listOf(getApp(0)), snapshot = { null }) { throw AssertionError() }
            }
        }
        assertEquals(listOf("open0", "close0"), mOperations)
    }

    @Test
    fun canceledVerificationReleasesSession() {
        var isSaved = false
        assertThrows(CancellationException::class.java) {
            runBlocking {
                mSessions.createVerifiedSnapshot(
                    apps = listOf(getApp(0)),
                    snapshot = {
                        if (isSaved) {
                            throw CancellationException()
                        }
                        byteArrayOf(1)
                    },
                ) {
                    isSaved = true
                    "saved"
                }
            }
        }
        assertEquals(listOf("open0", "close0"), mOperations)
    }
}
