package com.xayah.databackup.service.backup.rustic

import com.xayah.databackup.data.RusticRepository
import com.xayah.databackup.data.RusticSnapshotResult
import com.xayah.databackup.database.entity.App
import com.xayah.databackup.entity.BackupBackend
import com.xayah.databackup.entity.backup.BackupAppSources
import com.xayah.databackup.entity.backup.BackupCategory
import com.xayah.databackup.entity.backup.BackupEvent
import com.xayah.databackup.entity.backup.BackupOutcome
import com.xayah.databackup.entity.backup.BackupRequest
import com.xayah.databackup.entity.backup.BackupResult
import com.xayah.databackup.entity.backup.BackupSelection
import com.xayah.databackup.entity.backup.BackupSourceCategory
import com.xayah.databackup.entity.backup.BackupSourcePath
import com.xayah.databackup.entity.backup.BackupStage
import com.xayah.databackup.entity.backup.STATUS_DIRTY_DATA
import com.xayah.databackup.entity.backup.STATUS_ERROR
import com.xayah.databackup.entity.backup.toInitialState
import com.xayah.databackup.entity.rustic.RusticBackupSources
import com.xayah.databackup.entity.rustic.RusticSnapshot
import com.xayah.databackup.parcelables.RusticGuardedSourceParcelable
import com.xayah.databackup.rootservice.RemoteRootService
import com.xayah.databackup.service.backup.BackupAppSourceHelper
import com.xayah.databackup.service.backup.BackupHelper
import com.xayah.databackup.util.LogHelper
import com.xayah.databackup.util.PathHelper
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
        val stagingPath = PathHelper.getRusticStagingDir(configUuid = selection.config.uuidString, createdAt = request.createdAt)
        val isCleanupSuccessful: Boolean
        val result = try {
            onEvent(BackupEvent.StageChanged(BackupStage.PrepareDestination))
            mRusticRepo.prepareRepository(repositoryPath = repositoryPath, password = backend.password)
            BackupSession(
                request = request,
                mSelection = selection,
                mRepositoryPath = repositoryPath,
                mStagingPath = stagingPath,
                mPassword = backend.password,
                mOnEvent = onEvent,
            ).execute()
        } finally {
            isCleanupSuccessful = cleanupStagingDirectory(stagingPath)
        }
        return result.copy(hasFailures = result.hasFailures || isCleanupSuccessful.not())
    }

    private suspend fun cleanupStagingDirectory(stagingPath: String): Boolean = withContext(NonCancellable) {
        // Cleanup must not hide the original failure or a successfully created snapshot.
        runCatching {
            check(RemoteRootService.deleteRecursively(stagingPath))
        }.onFailure {
            LogHelper.w(tag = TAG, functionName = "backup", msg = "Failed to clean Rustic staging directory")
        }.isSuccess
    }

    private inner class BackupSession(
        request: BackupRequest,
        private val mSelection: BackupSelection,
        private val mRepositoryPath: String,
        private val mStagingPath: String,
        private val mPassword: String,
        private val mOnEvent: (BackupEvent) -> Unit,
    ) {
        private val mCreatedAt = request.createdAt
        private val mInitialState = request.toInitialState()
        private val mAppsByKey = mSelection.apps.orEmpty().associateBy { it.pkgUserKey }
        private val mPartsByAppKey = buildMap {
            for (progress in mInitialState.appsProgress) {
                putIfAbsent(progress.key, progress.parts)
            }
        }
        private val mExcludedAppKeys = mutableSetOf<String>()
        private val mExcludedAppSources = mutableListOf<RusticGuardedSourceParcelable>()

        suspend fun execute(): BackupResult {
            val (snapshotId, sources) = writeVerifiedSnapshot(
                collectSources = ::collectSources,
                createSnapshot = ::createSnapshot,
                onAppExcluded = ::excludeApp,
            )
            mOnEvent(BackupEvent.SnapshotCreated(snapshotId))
            currentCoroutineContext().ensureActive()
            for (appSources in sources.apps) {
                reportAppResult(app = mAppsByKey.getValue(appSources.key), appSources = appSources, failure = null)
            }
            reportCategoryResults(sources)
            return BackupResult(
                snapshotId = snapshotId,
                includedCount = sources.includedCount,
                skippedSources = sources.skippedSources,
                hasFailures = sources.hasFailures || mExcludedAppKeys.isNotEmpty(),
            )
        }

        private suspend fun collectSources(): RusticBackupSources {
            val stage = if (mExcludedAppKeys.isEmpty()) BackupStage.CollectSources else BackupStage.RetrySnapshot
            mOnEvent(BackupEvent.StageChanged(stage))
            val remainingSelection = mSelection.copy(apps = mSelection.apps?.filterNot { it.pkgUserKey in mExcludedAppKeys })
            return mSourceHelper.collectSources(
                selection = remainingSelection,
                stagingPath = mStagingPath,
                createdAt = mCreatedAt,
            ) { app, apkPaths ->
                excludeApp(app = app, apkPaths = apkPaths, appSources = null, failure = RusticAppFailure())
            }
        }

        private suspend fun createSnapshot(sources: RusticBackupSources): RusticSnapshotResult {
            val includedAppSources = sources.apps.flatMap { appSources ->
                appSources.included.map { source ->
                    source.toGuardedSource(packageName = appSources.packageName, userId = appSources.userId, isExcluded = false)
                }
            }
            if (includedAppSources.any { it.mIsApk.not() }) {
                mOnEvent(BackupEvent.ZygiskGuardChecked(RemoteRootService.isZygiskGuardAvailable()))
            }
            mOnEvent(BackupEvent.StageChanged(BackupStage.WriteBackup))
            val reads = RusticAppReads(apps = sources.apps, mOnEvent = mOnEvent)
            // All selected categories are written in the same snapshot and finish together.
            for (item in mInitialState.categoryProgress) {
                if (item.isSelected && item.totalCount > 0) {
                    mOnEvent(BackupEvent.CategoryStarted(item.category))
                }
            }
            val snapshotResult = mRusticRepo.createSnapshot(
                repositoryPath = mRepositoryPath,
                password = mPassword,
                sourcePaths = sources.sourcePaths,
                tags = RusticSnapshot.createBackupTags(mSelection.config.uuidString),
                guardedSources = includedAppSources + mExcludedAppSources,
                onSourceChanged = reads::onSourceChanged,
                onCommitting = reads::onCommitting,
            ) { bytes, speed, progress ->
                mOnEvent(BackupEvent.Progress(bytes = bytes, speed = speed, progress = progress))
            }
            if (snapshotResult.isGuardLost) {
                mOnEvent(BackupEvent.ZygiskGuardChecked(isAvailable = false))
            }
            return snapshotResult
        }

        private fun excludeApp(appSources: BackupAppSources, failure: RusticAppFailure) {
            excludeApp(
                app = mAppsByKey.getValue(appSources.key),
                apkPaths = appSources.included.filter { it.category == BackupSourceCategory.Apk }.map { it.path },
                appSources = appSources,
                failure = failure,
            )
        }

        private fun excludeApp(app: App, apkPaths: List<String>, appSources: BackupAppSources?, failure: RusticAppFailure) {
            if (mExcludedAppKeys.isEmpty()) {
                mOnEvent(BackupEvent.CategoryStarted(BackupCategory.Apps))
            }
            check(mExcludedAppKeys.add(app.pkgUserKey))
            // Prevent excluded app data from being backed up through file selections.
            mAppSourceHelper.getCandidatePaths(app = app, apkPaths = apkPaths).mapTo(mExcludedAppSources) { source ->
                source.toGuardedSource(packageName = app.packageName, userId = app.userId, isExcluded = true)
            }
            reportAppResult(app = app, appSources = appSources, failure = failure)
        }

        private fun reportAppResult(app: App, appSources: BackupAppSources?, failure: RusticAppFailure?) {
            val key = app.pkgUserKey
            val pathsByCategory = mAppSourceHelper.getCandidatePaths(app = app, apkPaths = emptyList()).groupBy { it.category }
            mOnEvent(BackupEvent.AppStarted(key))
            for ((category, index) in mPartsByAppKey.getValue(key)) {
                val path = pathsByCategory[category]?.get(index)?.path
                val isIncluded = appSources == null || appSources.included.any {
                    it.category == category && (category == BackupSourceCategory.Apk || it.path == path)
                }
                mOnEvent(
                    getPartResult(
                        key = key,
                        category = category,
                        index = index,
                        path = path,
                        isIncluded = isIncluded,
                        failure = failure,
                    )
                )
            }
            mOnEvent(BackupEvent.AppCompleted(key))
        }

        private fun reportCategoryResults(sources: RusticBackupSources) {
            for ((category) in mInitialState.categoryProgress.filter { it.isSelected }) {
                val outcome = when {
                    category == BackupCategory.Messages && sources.hasFailures -> BackupOutcome.Failed
                    category == BackupCategory.Apps && mExcludedAppKeys.isNotEmpty() -> BackupOutcome.Failed
                    else -> BackupOutcome.Completed
                }
                mOnEvent(BackupEvent.CategoryCompleted(category = category, outcome = outcome))
            }
        }
    }
}

private fun BackupSourcePath.toGuardedSource(
    packageName: String,
    userId: Int,
    isExcluded: Boolean,
): RusticGuardedSourceParcelable = RusticGuardedSourceParcelable(
    mSourcePath = path,
    mPackageName = packageName,
    mUserId = userId,
    mIsApk = category == BackupSourceCategory.Apk,
    mIsExcluded = isExcluded,
)

private val BackupAppSources.key: String get() = "$packageName-$userId"

data class RusticAppFailure(val dirtyPaths: Set<String> = emptySet())

private const val MAX_SNAPSHOT_RETRIES = 2

suspend fun writeVerifiedSnapshot(
    collectSources: suspend () -> RusticBackupSources,
    createSnapshot: suspend (RusticBackupSources) -> RusticSnapshotResult,
    onAppExcluded: (BackupAppSources, RusticAppFailure) -> Unit,
): Pair<String, RusticBackupSources> {
    repeat(MAX_SNAPSHOT_RETRIES + 1) {
        currentCoroutineContext().ensureActive()
        val sources = collectSources()
        currentCoroutineContext().ensureActive()
        val snapshotResult = createSnapshot(sources)
        val rejectedPaths = snapshotResult.failedPaths + snapshotResult.dirtyPaths
        if (snapshotResult.snapshotId.isNotBlank()) {
            check(rejectedPaths.isEmpty()) { "Rustic published an unverified snapshot" }
            return snapshotResult.snapshotId to sources
        }
        currentCoroutineContext().ensureActive()
        val owners = sources.apps.filter { app -> app.included.any { it.path in rejectedPaths } }
        val ownedPaths = owners.flatMap { it.included }.mapTo(mutableSetOf()) { it.path }
        check(owners.isNotEmpty() && ownedPaths.containsAll(rejectedPaths)) {
            "Rustic snapshot failed outside a known application source"
        }
        for (owner in owners) {
            onAppExcluded(owner, RusticAppFailure(dirtyPaths = snapshotResult.dirtyPaths))
        }
    }
    error("Rustic application exclusion retry limit reached")
}

internal fun getPartResult(
    key: String,
    category: BackupSourceCategory,
    index: Int,
    path: String?,
    isIncluded: Boolean,
    failure: RusticAppFailure?,
): BackupEvent.PartChanged = when {
    isIncluded.not() -> BackupEvent.PartChanged(key = key, category = category, index = index, outcome = BackupOutcome.Skipped)
    failure == null -> BackupEvent.PartChanged(key = key, category = category, index = index, outcome = BackupOutcome.Completed)
    else -> {
        val isDirty = path in failure.dirtyPaths
        BackupEvent.PartChanged(
            key = key,
            category = category,
            index = index,
            outcome = BackupOutcome.Failed,
            exitCode = if (isDirty) STATUS_DIRTY_DATA else STATUS_ERROR,
            diagnostics = if (isDirty) {
                "App excluded because its data changed or could not be verified."
            } else {
                "App excluded because an application source failed."
            },
        )
    }
}

// One tracker per attempt. Readers can overlap and one APK may belong to several Android users.
class RusticAppReads(apps: List<BackupAppSources>, private val mOnEvent: (BackupEvent) -> Unit) {
    private class AppRead(val key: String, val total: Int) {
        var remaining = total
    }

    private class Source(val category: BackupSourceCategory) {
        val owners = mutableListOf<AppRead>()
    }

    private val mSources = mutableMapOf<String, Source>()
    private val mActive = linkedMapOf<String, Source>()
    private var mReadCount = 0

    init {
        for (app in apps) {
            val paths = app.included.distinctBy { it.path }
            val owner = AppRead(key = app.key, total = paths.size)
            for ((path1, category) in paths) {
                mSources.getOrPut(path1) { Source(category) }.owners.add(owner)
            }
        }
    }

    @Synchronized
    fun onSourceChanged(path: String, isReading: Boolean) {
        if (isReading) {
            mActive[path] = mSources[path] ?: return
        } else {
            val source = mActive.remove(path) ?: return
            mSources.remove(path)
            for (owner in source.owners) {
                owner.remaining--
                if (owner.remaining == 0) {
                    mReadCount++
                }
            }
        }
        reportProgress()
    }

    @Synchronized
    fun onCommitting() {
        mOnEvent(BackupEvent.SnapshotRead(readCount = mReadCount, isCommitting = true))
    }

    private fun reportProgress() {
        val source = mActive.values.lastOrNull()
        val app = source?.owners?.first()
        mOnEvent(
            BackupEvent.SnapshotRead(
                readCount = mReadCount,
                appKey = app?.key,
                category = source?.category,
                appProgress = if (app == null) 0f else (app.total - app.remaining).toFloat() / app.total,
            )
        )
    }
}
