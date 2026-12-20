package com.xayah.databackup.feature.backup

import androidx.lifecycle.viewModelScope
import com.xayah.databackup.App
import com.xayah.databackup.data.BackupProcessRepository
import com.xayah.databackup.entity.BackupBackendType
import com.xayah.databackup.entity.backup.BackupCategory
import com.xayah.databackup.entity.backup.BackupOutcome
import com.xayah.databackup.entity.backup.BackupSourceCategory
import com.xayah.databackup.entity.backup.BackupStage
import com.xayah.databackup.entity.backup.BackupState
import com.xayah.databackup.entity.backup.BackupStatus
import com.xayah.databackup.entity.backup.STATUS_DIRTY_DATA
import com.xayah.databackup.entity.backup.calculateCategoryProgress
import com.xayah.databackup.entity.backup.calculateOverallProgressPercent
import com.xayah.databackup.entity.backup.calculateProgress
import com.xayah.databackup.service.BackupService
import com.xayah.databackup.util.BaseViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

internal data class BackupCurrentApp(
    val packageName: String,
    val userId: Int,
    val label: String,
    val currentPart: BackupSourceCategory?,
    val progress: Float,
)

internal data class BackupProcessItem(
    val category: BackupCategory,
    val totalCount: Int,
    val completedCount: Int,
    val outcome: BackupOutcome,
    val progress: Float,
    val currentApp: BackupCurrentApp? = null,
)

internal data class DirtyAppData(
    val label: String,
    val userId: Int,
    val categories: List<BackupSourceCategory>,
    val packageName: String = "",
)

internal data class BackupProcessUiState(
    val backendType: BackupBackendType,
    val status: BackupStatus,
    val overallProgress: String,
    val items: List<BackupProcessItem>,
    val isZygiskGuardAvailable: Boolean? = null,
    val dirtyApps: List<DirtyAppData> = emptyList(),
    val snapshotId: String = "",
    val speed: Long = 0L,
    val isCommitting: Boolean = false,
    val isRetrying: Boolean = false,
) {
    val isProcessing: Boolean get() = status == BackupStatus.Pending || status == BackupStatus.Running
    val isCanceling: Boolean get() = status == BackupStatus.Canceling
    val isTerminal: Boolean get() = !isProcessing && !isCanceling
    val canCancel: Boolean get() = backendType == BackupBackendType.Archive && status == BackupStatus.Running
    val isBackEnabled: Boolean
        get() = isTerminal || canCancel || (backendType == BackupBackendType.Rustic && isProcessing)
}

internal class BackupProcessViewModel(private val mProcessRepo: BackupProcessRepository, private val mTaskId: String) : BaseViewModel() {
    private val mState = mProcessRepo.getState(mTaskId)
    val uiState: StateFlow<BackupProcessUiState> = mState.map { it.toBackupProcessUiState() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), mState.value.toBackupProcessUiState())

    fun cancel() {
        // Read the task directly: a dialog or a stopped collector can outlive the displayed running state.
        val state = mState.value
        if (state.backendType == BackupBackendType.Archive && state.status == BackupStatus.Running) {
            BackupService.cancel(App.application, mTaskId)
        }
    }
}

internal fun BackupState.toBackupProcessUiState(): BackupProcessUiState {
    val appsCategory = categoryProgress.firstOrNull { it.category == BackupCategory.Apps }
    val isBackingUpApps = status == BackupStatus.Running && appsCategory?.outcome == BackupOutcome.Running
    val read = snapshotRead?.takeIf { isBackingUpApps }
    val activeApp = when {
        isBackingUpApps.not() -> null
        backendType == BackupBackendType.Archive -> appsProgress.getOrNull(currentAppIndex) ?: appsProgress.firstOrNull()
        read?.appKey != null -> appsProgress.firstOrNull { it.key == read.appKey }
        else -> null
    }
    val runningPart = activeApp?.parts?.firstOrNull { it.outcome == BackupOutcome.Running }
    val currentApp = activeApp?.let { app ->
        val currentPart = read?.category
            ?: runningPart?.category
            ?: app.parts.lastOrNull { it.outcome != BackupOutcome.Pending && it.outcome != BackupOutcome.Unprocessed }?.category
            ?: app.parts.firstOrNull()?.category
        BackupCurrentApp(
            packageName = app.packageName,
            userId = app.userId,
            label = app.label,
            currentPart = currentPart,
            progress = read?.appProgress ?: app.calculateProgress(),
        )
    }
    return BackupProcessUiState(
        backendType = backendType,
        status = status,
        overallProgress = calculateOverallProgressPercent().toString(),
        isZygiskGuardAvailable = isZygiskGuardAvailable,
        snapshotId = result.snapshotId,
        speed = when {
            status != BackupStatus.Running || read?.isCommitting == true -> 0L
            else -> runningPart?.speed ?: speed
        },
        isCommitting = read?.isCommitting == true && result.snapshotId.isEmpty(),
        isRetrying = stage == BackupStage.RetrySnapshot && status == BackupStatus.Running,
        dirtyApps = if (isActive) {
            emptyList()
        } else {
            appsProgress.mapNotNull { app ->
                val categories = app.parts.filter { it.exitCode == STATUS_DIRTY_DATA }.map { it.category }.distinct()
                if (categories.isEmpty()) {
                    null
                } else {
                    DirtyAppData(
                        label = app.label.ifBlank { app.packageName },
                        userId = app.userId,
                        categories = categories,
                        packageName = app.packageName,
                    )
                }
            }
        },
        items = categoryProgress.filter { it.isSelected && it.totalCount > 0 }.map { item ->
            // Keep the original selection as denominator, including apps excluded on retry.
            val appRead = read?.takeIf { item.category == BackupCategory.Apps }
            BackupProcessItem(
                category = item.category,
                totalCount = item.totalCount,
                completedCount = appRead?.readCount ?: item.completedCount,
                outcome = item.outcome,
                progress = if (appRead == null) calculateCategoryProgress(item) else appRead.readCount.toFloat() / item.totalCount,
                currentApp = currentApp.takeIf { item.category == BackupCategory.Apps },
            )
        },
    )
}
