package com.xayah.databackup.service.backup.rustic

import com.xayah.databackup.data.RusticRepository
import com.xayah.databackup.entity.BackupBackend
import com.xayah.databackup.entity.backup.BackupAppSources
import com.xayah.databackup.entity.backup.BackupCategory
import com.xayah.databackup.entity.backup.BackupEvent
import com.xayah.databackup.entity.backup.BackupOutcome
import com.xayah.databackup.entity.backup.BackupRequest
import com.xayah.databackup.entity.backup.BackupResult
import com.xayah.databackup.entity.backup.BackupSourceCategory
import com.xayah.databackup.entity.backup.BackupStage
import com.xayah.databackup.entity.backup.STATUS_DIRTY_DATA
import com.xayah.databackup.entity.backup.toInitialState
import com.xayah.databackup.entity.rustic.RusticSnapshot
import com.xayah.databackup.rootservice.RemoteRootService
import com.xayah.databackup.service.backup.BackupAppSourceHelper
import com.xayah.databackup.service.backup.BackupHelper
import com.xayah.databackup.util.LogHelper
import com.xayah.databackup.util.PathHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class RusticBackupHelper(
    private val mSourceHelper: RusticBackupSourceHelper,
    private val mRusticRepo: RusticRepository,
    private val mAppSourceHelper: BackupAppSourceHelper,
) : BackupHelper {
    companion object {
        private const val TAG = "RusticBackupHelper"
    }

    override suspend fun backup(request: BackupRequest, onEvent: (BackupEvent) -> Unit): BackupResult {
        val selection = request.getSelection()
        RemoteRootService.requireBackupAccessForCurrentUser(selection.getSelectedRecordCategories())
        val backend = checkNotNull(selection.config.backupBackend as? BackupBackend.Rustic)
        val repositoryPath = PathHelper.getBackupRepoDir(selection.config.path)
        val stagingPath = PathHelper.getRusticStagingDir(selection.config.uuidString, request.createdAt)
        var isCleanupSuccessful = true
        val result = try {
            onEvent(BackupEvent.StageChanged(BackupStage.PrepareDestination))
            mRusticRepo.prepareRepository(repositoryPath, backend.password)
            currentCoroutineContext().ensureActive()
            onEvent(BackupEvent.StageChanged(BackupStage.CollectSources))
            val sources = mSourceHelper.collectSources(selection, stagingPath, request.createdAt)
            currentCoroutineContext().ensureActive()
            val dataApps = sources.apps.filter { app -> app.included.any { it.category != BackupSourceCategory.Apk } }
            if (dataApps.isNotEmpty()) {
                onEvent(BackupEvent.ZygiskGuardChecked(RemoteRootService.isZygiskGuardAvailable()))
            }
            val verified = RootAppSessions.createVerifiedSnapshot(
                apps = dataApps,
                snapshot = RemoteRootService::snapshotDirectoryState,
                onGuardLost = { onEvent(BackupEvent.ZygiskGuardChecked(isAvailable = false)) },
            ) {
                onEvent(BackupEvent.StageChanged(BackupStage.WriteBackup))
                val snapshotId = mRusticRepo.createSnapshot(
                    repositoryPath = repositoryPath,
                    password = backend.password,
                    sourcePaths = sources.sourcePaths,
                    tags = RusticSnapshot.createBackupTags(selection.config.uuidString)
                ) { bytes, speed, progress ->
                    onEvent(BackupEvent.Progress(bytes = bytes, speed = speed, progress = progress))
                }
                check(snapshotId.isNotBlank()) { "Rustic returned an empty snapshot ID" }
                onEvent(BackupEvent.SnapshotCreated(snapshotId))
                snapshotId
            }
            currentCoroutineContext().ensureActive()
            // Report item outcomes only after the snapshot is saved successfully.
            val initialState = request.toInitialState()
            for (app in selection.apps.orEmpty()) {
                val plan = sources.apps.first { it.packageName == app.packageName && it.userId == app.userId }
                val paths = mAppSourceHelper.getCandidatePaths(app, emptyList()).groupBy { it.category }
                onEvent(BackupEvent.AppStarted(app.pkgUserKey))
                for ((category, index) in initialState.appsProgress.first { it.key == app.pkgUserKey }.parts) {
                    val path = paths[category]?.get(index)?.path
                    val isIncluded = plan.included.any { it.category == category && (category == BackupSourceCategory.Apk || it.path == path) }
                    onEvent(
                        verified.getPartResult(
                            key = app.pkgUserKey,
                            category = category,
                            index = index,
                            path = path,
                            isIncluded = isIncluded,
                        )
                    )
                }
                onEvent(BackupEvent.AppCompleted(app.pkgUserKey))
            }
            for ((category) in initialState.categoryProgress.filter { it.isSelected }) {
                val outcome = when {
                    category == BackupCategory.Messages && sources.hasFailures -> BackupOutcome.Failed
                    category == BackupCategory.Apps && verified.dirtyPaths.isNotEmpty() -> BackupOutcome.Failed
                    else -> BackupOutcome.Completed
                }
                onEvent(BackupEvent.CategoryCompleted(category, outcome))
            }
            BackupResult(
                snapshotId = verified.snapshotId,
                includedCount = sources.includedCount,
                skippedSources = sources.skippedSources,
                hasFailures = sources.hasFailures || verified.dirtyPaths.isNotEmpty(),
            )
        } finally {
            withContext(NonCancellable) {
                runCatching {
                    check(RemoteRootService.deleteRecursively(stagingPath))
                }.onFailure {
                    isCleanupSuccessful = false
                    // Cleanup must not hide the original failure or a successfully created snapshot.
                    LogHelper.w(TAG, "backup", "Failed to clean Rustic staging directory")
                }
            }
        }
        return result.copy(hasFailures = result.hasFailures || !isCleanupSuccessful)
    }
}

internal data class VerifiedSnapshot(val snapshotId: String, val dirtyPaths: Set<String>) {
    fun getPartResult(
        key: String,
        category: BackupSourceCategory,
        index: Int,
        path: String?,
        isIncluded: Boolean,
    ): BackupEvent.PartChanged = when {
        isIncluded.not() -> BackupEvent.PartChanged(key = key, category = category, index = index, outcome = BackupOutcome.Skipped)
        path in dirtyPaths -> BackupEvent.PartChanged(
            key = key,
            category = category,
            index = index,
            outcome = BackupOutcome.Failed,
            exitCode = STATUS_DIRTY_DATA,
            diagnostics = "App data changed or could not be verified during the Rustic snapshot. The saved data may be inconsistent."
        )
        else -> BackupEvent.PartChanged(key = key, category = category, index = index, outcome = BackupOutcome.Completed)
    }
}

internal interface RusticAppSessions {
    suspend fun <T> withSession(app: BackupAppSources, block: suspend (isValid: () -> Boolean) -> T): T
}

private object RootAppSessions : RusticAppSessions {
    override suspend fun <T> withSession(app: BackupAppSources, block: suspend (isValid: () -> Boolean) -> T): T =
        RemoteRootService.withZygiskGuardSession(packageName = app.packageName, userId = app.userId) { service, token ->
            block { service.isZygiskGuardSessionValid(token) }
        }
}

internal suspend fun RusticAppSessions.createVerifiedSnapshot(
    apps: List<BackupAppSources>,
    snapshot: suspend (String) -> ByteArray?,
    onGuardLost: () -> Unit = {},
    write: suspend () -> String,
): VerifiedSnapshot {
    val beforeByPath = mutableMapOf<String, ByteArray>()

    suspend fun sample(app: BackupAppSources, isValid: () -> Boolean) {
        for (source in app.included) {
            if (source.category != BackupSourceCategory.Apk) {
                currentCoroutineContext().ensureActive()
                beforeByPath[source.path] = checkNotNull(snapshot(source.path)) { "Cannot verify app data before snapshot" }
            }
        }
        currentCoroutineContext().ensureActive()
        if (isValid().not()) {
            onGuardLost()
            error("Zygisk Guard session lost before snapshot")
        }
    }

    suspend fun writeAndVerify(isValid: () -> Boolean = { true }): VerifiedSnapshot {
        currentCoroutineContext().ensureActive()
        val snapshotId = write()
        val dirtyPaths = mutableSetOf<String>()
        for ((path, before) in beforeByPath) {
            currentCoroutineContext().ensureActive()
            // A saved snapshot cannot be rolled back per part. Retain its ID and fail each unverifiable part.
            val after = runCatching { snapshot(path) }.getOrElse { error ->
                if (error is CancellationException || error !is Exception) {
                    throw error
                }
                currentCoroutineContext().ensureActive()
                null
            }
            if (before.contentEquals(after).not()) {
                dirtyPaths += path
            }
        }
        currentCoroutineContext().ensureActive()
        // Keep the saved snapshot ID even if the session check fails.
        val isSessionValid = runCatching { isValid() }.getOrElse { error ->
            if (error is CancellationException || error !is Exception) {
                throw error
            }
            currentCoroutineContext().ensureActive()
            false
        }
        if (isSessionValid.not()) {
            onGuardLost()
            dirtyPaths += beforeByPath.keys
        }
        return VerifiedSnapshot(snapshotId = snapshotId, dirtyPaths = dirtyPaths)
    }

    // Keep a single app locked through verification. For batches, release each app after sampling.
    if (apps.size == 1) {
        val app = apps.single()
        return withSession(app = app) { isValid ->
            sample(app = app, isValid = isValid)
            writeAndVerify(isValid)
        }
    }
    for (app in apps) {
        currentCoroutineContext().ensureActive()
        withSession(app = app) { isValid -> sample(app = app, isValid = isValid) }
    }
    return writeAndVerify()
}
