package com.xayah.databackup.service.backup.archive

import com.xayah.databackup.App.Companion.application
import com.xayah.databackup.database.entity.App
import com.xayah.databackup.entity.backup.ApkInstallSource
import com.xayah.databackup.entity.backup.BackupEvent
import com.xayah.databackup.entity.backup.BackupOutcome
import com.xayah.databackup.entity.backup.BackupSourceCategory
import com.xayah.databackup.entity.backup.STATUS_DIRTY_DATA
import com.xayah.databackup.entity.backup.STATUS_ERROR
import com.xayah.databackup.parcelables.ArchiveOperationResultParcelable
import com.xayah.databackup.rootservice.IArchiveBackupCallback
import com.xayah.databackup.rootservice.RemoteRootService
import com.xayah.databackup.service.backup.BackupAppSourceHelper
import com.xayah.databackup.util.LogHelper
import com.xayah.databackup.util.PathHelper
import com.xayah.databackup.util.ShellHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class ArchiveBackupAppsHelper(private val mSourceHelper: BackupAppSourceHelper) {
    companion object {
        private const val TAG = "ArchiveBackupAppsHelper"
    }

    suspend fun backup(app: App, backupPath: String, onEvent: (BackupEvent) -> Unit): Boolean {
        currentCoroutineContext().ensureActive()
        onEvent(BackupEvent.AppStarted(app.pkgUserKey))
        var hasFailures = false
        if (app.option.apk) {
            val outputPath = getOutputPath(backupPath, app.packageName, app.userId, BackupSourceCategory.Apk, 0)
            hasFailures = backupPart(app, BackupSourceCategory.Apk, 0, onEvent) { callback ->
                backupApk(app, outputPath, callback)
            }
        }

        val sources = mSourceHelper.getCandidatePaths(app, emptyList()).groupBy { it.category }
        if (sources.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            var hasAcquiredSession = false
            runCatching {
                RemoteRootService.withZygiskGuardSession(packageName = app.packageName, userId = app.userId) { service, token ->
                    hasAcquiredSession = true
                    var hasLostGuard = false
                    for ((part, paths) in sources) {
                        for ((index, source) in paths.withIndex()) {
                            val outputPath = getOutputPath(backupPath, app.packageName, app.userId, part, index)
                            val isFailed = backupPart(app, part, index, onEvent) { callback ->
                                if (service.exists(source.path).not()) {
                                    check(source.path != PathHelper.getAppUserDir(app.userId, app.packageName)) { "Missing internal CE data" }
                                    return@backupPart null
                                }
                                check(service.mkdirs(PathHelper.getParentPath(outputPath))) { "Cannot create archive directory" }
                                val args = getArchiveArgs(listOf(source.path))
                                val attemptId = UUID.randomUUID().toString()
                                val pendingPath = PathHelper.getPendingArchivePath(outputPath, attemptId)
                                writeVerifiedArchive(
                                    isSessionValid = {
                                        if (hasLostGuard.not() && service.isZygiskGuardSessionValid(token).not()) {
                                            hasLostGuard = true
                                            onEvent(BackupEvent.ZygiskGuardChecked(isAvailable = false))
                                        }
                                        hasLostGuard.not()
                                    },
                                    snapshot = { service.snapshotDirectoryState(source.path) },
                                    stopAppAndWait = {
                                        LogHelper.w(TAG, "backup", "App data changed, retrying category=$part")
                                        service.stopAppAndWait(token)
                                    },
                                    write = { service.packageAndCompressArchive(pendingPath, args, callback) },
                                    commit = { service.commitAppDataArchive(outputPath, attemptId) },
                                    discard = { RemoteRootService.deleteRecursively(pendingPath) },
                                )
                            }
                            hasFailures = hasFailures || isFailed
                        }
                    }
                }
            }.getOrElse { error ->
                currentCoroutineContext().ensureActive()
                if (hasAcquiredSession || error is CancellationException || error !is Exception) {
                    throw error
                }
                LogHelper.w(TAG, "backup", "Cannot start app data session: ${error.javaClass.simpleName}")
                hasFailures = true
                for ((part, paths) in sources) {
                    for (index in paths.indices) {
                        onEvent(
                            BackupEvent.PartChanged(
                                key = app.pkgUserKey,
                                category = part,
                                index = index,
                                outcome = BackupOutcome.Failed,
                                exitCode = STATUS_ERROR,
                                diagnostics = "Cannot safely stop app for backup",
                            )
                        )
                    }
                }
            }
        }
        onEvent(BackupEvent.AppCompleted(app.pkgUserKey))
        return hasFailures
    }

    private suspend fun backupPart(
        app: App,
        part: BackupSourceCategory,
        index: Int,
        onEvent: (BackupEvent) -> Unit,
        write: suspend (IArchiveBackupCallback) -> ArchiveOperationResultParcelable?,
    ): Boolean {
        currentCoroutineContext().ensureActive()
        val running = BackupEvent.PartChanged(key = app.pkgUserKey, category = part, index = index, outcome = BackupOutcome.Running)
        onEvent(running)
        var bytes = 0L
        val result = runCatching {
            write(object : IArchiveBackupCallback.Stub() {
                override fun onProgress(bytesWritten: Long, speed: Long, progress: Float) {
                    bytes = bytesWritten
                    onEvent(running.copy(bytes = bytesWritten, speed = speed, progress = progress))
                }
            })
        }.getOrElse { error ->
            currentCoroutineContext().ensureActive()
            if (error is CancellationException || error !is Exception) {
                throw error
            }
            LogHelper.w(TAG, "backupPart", "Archive part failed: category=$part, error=${error.javaClass.simpleName}")
            RemoteRootService.checkENOSPC(error.message.orEmpty())
            ArchiveOperationResultParcelable(STATUS_ERROR, "Archive operation failed")
        }
        currentCoroutineContext().ensureActive()
        val outcome = when {
            result == null -> BackupOutcome.Skipped
            result.mExitCode != 0 -> BackupOutcome.Failed
            else -> BackupOutcome.Completed
        }
        onEvent(
            running.copy(
                outcome = outcome,
                bytes = bytes,
                exitCode = result?.mExitCode ?: 0,
                diagnostics = removeRootProcessPrefix(result?.mDiagnostics.orEmpty()),
            )
        )
        return outcome == BackupOutcome.Failed
    }

    private suspend fun backupApk(app: App, outputPath: String, callback: IArchiveBackupCallback): ArchiveOperationResultParcelable {
        val inputs = RemoteRootService.getPackageSourceDir(app.packageName, app.userId)
        check(inputs.isNotEmpty()) { "Failed to get APK sources" }
        check(RemoteRootService.mkdirs(PathHelper.getParentPath(outputPath))) { "Cannot create archive directory" }
        val directory = File(PathHelper.getCacheDir(PathHelper.CACHE_SUBDIR_APK_SOURCE), UUID.randomUUID().toString())
        check(directory.mkdir()) { "Cannot create APK metadata directory" }
        try {
            val metadata = File(directory, ApkInstallSource.FILE_NAME)
            val source = RemoteRootService.getApkInstallSource(packageName = app.packageName, userId = app.userId)
            metadata.writeText(checkNotNull(source) { "Package no longer installed" }.serialize())
            val args = getArchiveArgs(inputs + metadata.path)
            return runCatching {
                RemoteRootService.packageAndCompressArchive(outputPath, args, callback).also { currentCoroutineContext().ensureActive() }
            }.onFailure { error ->
                val isCanceled = error is CancellationException || currentCoroutineContext().job.isActive.not()
                withContext(NonCancellable) {
                    runCatching {
                        if (isCanceled.not()) {
                            ShellHelper.killRootService()
                        }
                        check(RemoteRootService.deleteRecursively(outputPath))
                    }.onFailure { LogHelper.w(TAG, "backupApk", "Failed to clean incomplete APK archive") }
                }
            }.getOrThrow()
        } finally {
            if (directory.deleteRecursively().not()) {
                LogHelper.w(TAG, "backupApk", "Failed to clean APK metadata directory")
            }
        }
    }

    private fun getArchiveArgs(paths: List<String>): Array<String> =
        paths.flatMap { listOf("-C", PathHelper.getParentPath(it), PathHelper.getChildPath(it)) }.toTypedArray()

    private fun removeRootProcessPrefix(diagnostics: String): String {
        val prefix = Regex("^${Regex.escape(application.packageName)}:root:\\d+:\\s*")
        return diagnostics.lineSequence().joinToString("\n") { it.replace(prefix, "") }
    }

    private fun getOutputPath(
        backupPath: String,
        packageName: String,
        userId: Int,
        category: BackupSourceCategory,
        index: Int,
    ): String = when (category) {
        BackupSourceCategory.Apk -> PathHelper.getBackupAppsApkFilePath(backupPath, packageName, userId)
        BackupSourceCategory.InternalData -> if (index == 0) {
            PathHelper.getBackupAppsUserFilePath(backupPath, packageName, userId)
        } else {
            PathHelper.getBackupAppsUserDeFilePath(backupPath, packageName, userId)
        }

        BackupSourceCategory.ExternalData -> PathHelper.getBackupAppsDataFilePath(backupPath, packageName, userId)
        BackupSourceCategory.AdditionalData -> if (index == 0) {
            PathHelper.getBackupAppsObbFilePath(backupPath, packageName, userId)
        } else {
            PathHelper.getBackupAppsMediaFilePath(backupPath, packageName, userId)
        }
        else -> error("Not an app part")
    }
}

private const val MAX_CONSISTENCY_ATTEMPTS = 2
private const val TAR_FILE_CHANGED = "file changed as we read it"
private const val TAR_FILE_REMOVED = "file removed before we read it"

private fun ArchiveOperationResultParcelable.hasTarFileChangeWarning(): Boolean =
    mExitCode == 1 && (TAR_FILE_CHANGED in mDiagnostics || TAR_FILE_REMOVED in mDiagnostics)

/** Only a successful and verified stream may replace the final archive. */
internal suspend fun writeVerifiedArchive(
    isSessionValid: () -> Boolean,
    snapshot: () -> ByteArray?,
    stopAppAndWait: () -> Unit,
    write: () -> ArchiveOperationResultParcelable,
    commit: () -> Unit,
    discard: suspend () -> Boolean,
): ArchiveOperationResultParcelable {
    fun getInterruptedResult() = ArchiveOperationResultParcelable(
        mExitCode = STATUS_DIRTY_DATA,
        mDiagnostics = "Zygisk Guard session lost. Archive discarded.",
    )
    repeat(MAX_CONSISTENCY_ATTEMPTS) { attempt ->
        currentCoroutineContext().ensureActive()
        if (isSessionValid().not()) {
            return getInterruptedResult()
        }
        if (attempt > 0) {
            stopAppAndWait()
        }
        val before = snapshot() ?: return ArchiveOperationResultParcelable(STATUS_ERROR, "Cannot verify app data before backup")
        currentCoroutineContext().ensureActive()
        var isCommitted = false
        var failure: Throwable? = null
        try {
            val result = write()
            currentCoroutineContext().ensureActive()
            val after = snapshot()
            currentCoroutineContext().ensureActive()
            if (isSessionValid().not()) {
                return getInterruptedResult()
            }
            if (before.contentEquals(after) && result.hasTarFileChangeWarning().not()) {
                if (result.mExitCode == 0) {
                    commit()
                    isCommitted = true
                }
                return result
            }
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            if (isCommitted.not()) {
                withContext(NonCancellable) {
                    runCatching { check(discard()) { "Cannot remove unverified archive" } }.onFailure { cleanupError ->
                        failure?.addSuppressed(cleanupError) ?: throw cleanupError
                    }
                }
            }
        }
    }
    return ArchiveOperationResultParcelable(STATUS_DIRTY_DATA, "App data changed or could not be verified during backup. Archive discarded.")
}
