package com.xayah.databackup.feature.backup

import android.content.ClipData
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.xayah.databackup.R
import com.xayah.databackup.entity.BackupBackendType
import com.xayah.databackup.entity.backup.BackupCategory
import com.xayah.databackup.entity.backup.BackupOutcome
import com.xayah.databackup.entity.backup.BackupSourceCategory
import com.xayah.databackup.entity.backup.BackupStatus
import com.xayah.databackup.ui.component.DataBackupDialog
import com.xayah.databackup.ui.component.DialogActionButton
import com.xayah.databackup.ui.component.DialogDestructiveButton
import com.xayah.databackup.ui.component.DialogDismissButton
import com.xayah.databackup.ui.component.DialogIcon
import com.xayah.databackup.ui.component.InlineNotice
import com.xayah.databackup.ui.component.TaskProgressCard
import com.xayah.databackup.ui.component.TaskProgressCardState
import com.xayah.databackup.ui.component.TaskProgressScaffold
import com.xayah.databackup.ui.theme.DataBackupTheme
import kotlinx.coroutines.launch

@Composable
internal fun BackupProcessContent(
    uiState: BackupProcessUiState,
    onCancel: () -> Unit,
    onFinish: () -> Unit,
) {
    var isCancelDialogVisible by rememberSaveable { mutableStateOf(false) }
    var isProcessingNoticeVisible by rememberSaveable { mutableStateOf(false) }
    val statusLabel = stringResource(
        when (uiState.status) {
            BackupStatus.Pending -> R.string.waiting_to_start
            BackupStatus.Running -> R.string.backing_up
            BackupStatus.Canceling -> R.string.processing
            BackupStatus.Completed -> R.string.finished
            BackupStatus.PartialFailure -> R.string.backup_partial_failure
            BackupStatus.Failed -> R.string.failed
            BackupStatus.Canceled -> R.string.canceled
            BackupStatus.Interrupted -> R.string.backup_interrupted
        }
    )
    val notice = when (uiState.status) {
        BackupStatus.Failed, BackupStatus.PartialFailure, BackupStatus.Interrupted -> statusLabel
        else -> ""
    }
    TaskProgressScaffold(
        overallProgress = uiState.overallProgress,
        statusLabel = statusLabel,
        isProcessing = uiState.isProcessing,
        isCanceling = uiState.isCanceling,
        isTerminal = uiState.isTerminal,
        isBackEnabled = uiState.isBackEnabled,
        notice = notice.takeIf { uiState.dirtyApps.isEmpty() }.orEmpty(),
        onBack = {
            when {
                uiState.isTerminal -> onFinish()
                uiState.canCancel -> isCancelDialogVisible = true
                uiState.backendType == BackupBackendType.Rustic && uiState.isProcessing -> isProcessingNoticeVisible = true
            }
        },
        onFinish = onFinish,
        actions = {
            uiState.isZygiskGuardAvailable?.let { isAvailable ->
                ZygiskGuardStatusButton(isAvailable = isAvailable)
            }
        },
    ) {
        if (uiState.dirtyApps.isNotEmpty()) {
            AppDataWarning(uiState)
        }
        uiState.items.forEach { item ->
            key(item.category) {
                BackupProcessItemCard(item, uiState.backendType, uiState.isTerminal)
            }
        }
    }
    if (isCancelDialogVisible && uiState.canCancel) {
        DataBackupDialog(
            title = stringResource(R.string.prompt),
            onDismissRequest = { isCancelDialogVisible = false },
            icon = { DialogIcon(imageVector = ImageVector.vectorResource(R.drawable.ic_badge_info)) },
            content = { Text(stringResource(R.string.prompt_cancel_operation)) },
            confirmButton = {
                DialogDestructiveButton(
                    text = stringResource(R.string.confirm),
                    onClick = {
                        isCancelDialogVisible = false
                        onCancel()
                    },
                )
            },
            dismissButton = {
                DialogDismissButton(text = stringResource(R.string.cancel), onClick = { isCancelDialogVisible = false })
            },
        )
    }
    if (isProcessingNoticeVisible && uiState.backendType == BackupBackendType.Rustic && uiState.isProcessing) {
        DataBackupDialog(
            title = stringResource(R.string.backup_in_progress),
            onDismissRequest = { isProcessingNoticeVisible = false },
            icon = { DialogIcon(imageVector = ImageVector.vectorResource(R.drawable.ic_clock)) },
            content = { Text(stringResource(R.string.rustic_backup_leave_blocked)) },
            confirmButton = {
                DialogActionButton(text = stringResource(R.string.confirm), onClick = { isProcessingNoticeVisible = false })
            },
        )
    }
}

@Composable
private fun ZygiskGuardStatusButton(isAvailable: Boolean) {
    val description = if (isAvailable) {
        stringResource(R.string.backup_zygisk_guard_available)
    } else {
        stringResource(R.string.backup_zygisk_guard_unavailable)
    }
    val iconRes = if (isAvailable) R.drawable.ic_shield_check else R.drawable.ic_shield_minus
    val tint = if (isAvailable) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    val tooltipState = rememberTooltipState(isPersistent = true)
    val scope = rememberCoroutineScope()
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text(description) } },
        state = tooltipState,
    ) {
        IconButton(onClick = { scope.launch { tooltipState.show() } }) {
            Icon(imageVector = ImageVector.vectorResource(iconRes), contentDescription = description, tint = tint)
        }
    }
}

@Composable
private fun AppDataWarning(uiState: BackupProcessUiState) {
    var isDetailsVisible by rememberSaveable { mutableStateOf(false) }
    val message = if (uiState.backendType == BackupBackendType.Archive) R.string.backup_archive_dirty_data else R.string.backup_rustic_dirty_data
    InlineNotice(
        modifier = Modifier
            .clip(MaterialTheme.shapes.large)
            .clickable(role = Role.Button, onClickLabel = stringResource(R.string.visit_details)) { isDetailsVisible = true },
        text = stringResource(message),
        icon = ImageVector.vectorResource(R.drawable.ic_circle_x),
        action = {
            Icon(
                modifier = Modifier.size(18.dp),
                imageVector = ImageVector.vectorResource(R.drawable.ic_chevron_right),
                contentDescription = null,
            )
        },
    )
    if (isDetailsVisible) {
        AppDataWarningDialog(uiState.dirtyApps, uiState.snapshotId, onDismissRequest = { isDetailsVisible = false })
    }
}

@Composable
private fun AppDataWarningDialog(dirtyApps: List<DirtyAppData>, snapshotId: String, onDismissRequest: () -> Unit) {
    DataBackupDialog(
        title = stringResource(R.string.backup_affected_apps),
        onDismissRequest = onDismissRequest,
        content = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(dirtyApps) { app ->
                    val categories = app.categories.map { stringResource(it.titleRes) }.joinToString(" · ")
                    Column {
                        Text(app.label, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurface)
                        Text("${stringResource(R.string.user)} ${app.userId} · $categories", style = MaterialTheme.typography.bodySmall)
                    }
                }
                if (snapshotId.isNotBlank()) {
                    item {
                        Text("${stringResource(R.string.snapshot_id)} · ${snapshotId.take(8)}", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        },
        confirmButton = {
            DialogActionButton(text = stringResource(R.string.close), onClick = onDismissRequest)
        },
        dismissButton = {
            if (snapshotId.isNotBlank()) {
                val clipboard = LocalClipboard.current
                val scope = rememberCoroutineScope()
                val label = stringResource(R.string.snapshot_id)
                DialogDismissButton(
                    text = stringResource(R.string.copy_full_snapshot_id),
                    onClick = {
                        scope.launch {
                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(label, snapshotId)))
                        }
                    },
                )
            }
        },
    )
}

@Composable
private fun BackupProcessItemCard(item: BackupProcessItem, backendType: BackupBackendType, isTerminal: Boolean) {
    val isArchive = backendType == BackupBackendType.Archive
    val hasFailed = isTerminal && item.outcome == BackupOutcome.Failed
    val (titleRes, iconRes) = when (item.category) {
        BackupCategory.Apps -> R.string.apps to R.drawable.ic_layout_grid
        BackupCategory.Files -> R.string.files to R.drawable.ic_folder
        BackupCategory.Networks -> R.string.networks to R.drawable.ic_wifi
        BackupCategory.Contacts -> R.string.contacts to R.drawable.ic_user_round
        BackupCategory.CallLogs -> R.string.call_logs to R.drawable.ic_phone
        BackupCategory.Messages -> R.string.messages to R.drawable.ic_message_circle
    }
    TaskProgressCard(
        category = TaskProgressCardState(
            icon = ImageVector.vectorResource(iconRes),
            title = stringResource(titleRes),
            label = if (isArchive || (hasFailed && item.category == BackupCategory.Apps)) {
                "${item.completedCount}/${item.totalCount}"
            } else {
                stringResource(R.string.items_selected, item.totalCount, item.availableCount)
            },
            subtitle = if (isArchive || hasFailed) {
                stringResource(item.outcome.titleRes)
            } else {
                ""
            },
            progress = item.progress,
            isProcessing = isArchive && item.outcome == BackupOutcome.Running,
            isProgressIndeterminate = isArchive && item.progress == 0f,
        ),
        isTerminal = isTerminal,
        currentApp = item.currentApp?.takeIf { isArchive }?.let { app ->
            TaskProgressCardState(
                icon = ImageVector.vectorResource(R.drawable.ic_resource_package),
                title = app.label.ifBlank { stringResource(R.string.unknown) },
                label = stringResource(app.currentPart.titleRes),
                subtitle = stringResource(R.string.backing_up),
                progress = app.progress,
                isProcessing = true,
                isProgressIndeterminate = app.progress == 0f,
            )
        },
    )
}

private val BackupOutcome.titleRes: Int
    get() = when (this) {
        BackupOutcome.Pending -> R.string.waiting_to_start
        BackupOutcome.Running -> R.string.backing_up
        BackupOutcome.Completed -> R.string.succeed
        BackupOutcome.Skipped -> R.string.skip
        BackupOutcome.Failed -> R.string.failed
        BackupOutcome.Canceled -> R.string.canceled
        BackupOutcome.Unprocessed -> R.string.restore_result_not_processed
    }

private val BackupSourceCategory?.titleRes: Int
    get() = when (this) {
        BackupSourceCategory.Apk -> R.string.apk
        BackupSourceCategory.InternalData -> R.string.internal_data
        BackupSourceCategory.ExternalData -> R.string.external_data
        BackupSourceCategory.AdditionalData -> R.string.additional_data
        else -> R.string.apps
    }

@Preview(name = "Phone", widthDp = 400, heightDp = 800)
@Preview(name = "Foldable", widthDp = 673, heightDp = 841)
@Preview(name = "Tablet", widthDp = 840, heightDp = 900)
@Preview(name = "Desktop", widthDp = 1200, heightDp = 800)
@Preview(name = "Large text", widthDp = 360, heightDp = 800, fontScale = 1.5f)
@Composable
private fun ArchiveBackupProcessPreview() = BackupProcessPreviewContent(BackupBackendType.Archive, BackupStatus.Running)

@Preview(name = "Rustic phone", widthDp = 400, heightDp = 800)
@Preview(name = "Rustic foldable", widthDp = 673, heightDp = 841)
@Preview(name = "Rustic tablet", widthDp = 840, heightDp = 900)
@Preview(name = "Rustic desktop", widthDp = 1200, heightDp = 800)
@Preview(name = "Rustic large text", widthDp = 360, heightDp = 800, fontScale = 1.5f)
@Composable
private fun RusticBackupProcessPreview() = BackupProcessPreviewContent(BackupBackendType.Rustic, BackupStatus.Running)

@Preview(name = "Waiting", widthDp = 400, heightDp = 800)
@Composable
private fun BackupPendingPreview() = BackupProcessPreviewContent(BackupBackendType.Archive, BackupStatus.Pending)

@Preview(name = "Canceling", widthDp = 400, heightDp = 800)
@Composable
private fun BackupCancelingPreview() = BackupProcessPreviewContent(BackupBackendType.Archive, BackupStatus.Canceling)

@Preview(name = "Canceled", widthDp = 400, heightDp = 800)
@Composable
private fun BackupCanceledPreview() = BackupProcessPreviewContent(BackupBackendType.Archive, BackupStatus.Canceled)

@Preview(name = "Finished", widthDp = 400, heightDp = 800)
@Composable
private fun BackupFinishedPreview() = BackupProcessPreviewContent(BackupBackendType.Archive, BackupStatus.Completed)

@Preview(name = "Partial failure", widthDp = 400, heightDp = 800)
@Composable
private fun BackupPartialFailurePreview() = BackupProcessPreviewContent(BackupBackendType.Archive, BackupStatus.PartialFailure)

@Preview(name = "Rustic data changed", widthDp = 360, heightDp = 800, fontScale = 1.5f)
@Composable
private fun RusticDirtyDataPreview() = BackupProcessPreviewContent(BackupBackendType.Rustic, BackupStatus.PartialFailure)

@Preview(name = "Failed", widthDp = 400, heightDp = 800)
@Composable
private fun BackupFailedPreview() = BackupProcessPreviewContent(BackupBackendType.Rustic, BackupStatus.Failed)

@Preview(name = "Interrupted", widthDp = 400, heightDp = 800)
@Composable
private fun BackupInterruptedPreview() = BackupProcessPreviewContent(BackupBackendType.Rustic, BackupStatus.Interrupted)

@Composable
private fun BackupProcessPreviewContent(backendType: BackupBackendType, status: BackupStatus) {
    val outcome = when (status) {
        BackupStatus.Pending -> BackupOutcome.Pending
        BackupStatus.Running, BackupStatus.Canceling -> BackupOutcome.Running
        BackupStatus.Completed -> BackupOutcome.Completed
        BackupStatus.PartialFailure, BackupStatus.Failed -> BackupOutcome.Failed
        BackupStatus.Canceled -> BackupOutcome.Canceled
        BackupStatus.Interrupted -> BackupOutcome.Unprocessed
    }
    DataBackupTheme(dynamicColor = false) {
        BackupProcessContent(
            uiState = BackupProcessUiState(
                backendType = backendType,
                status = status,
                overallProgress = if (status == BackupStatus.Completed) "100" else "30",
                isZygiskGuardAvailable = backendType == BackupBackendType.Archive,
                dirtyApps = if (status == BackupStatus.PartialFailure) {
                    listOf(DirtyAppData("Calendar", 0, listOf(BackupSourceCategory.InternalData)))
                } else {
                    emptyList()
                },
                snapshotId = if (backendType == BackupBackendType.Rustic && status == BackupStatus.PartialFailure) "a".repeat(64) else "",
                items = BackupCategory.entries.map { category ->
                    BackupProcessItem(
                        category = category,
                        totalCount = 10,
                        availableCount = 20,
                        completedCount = if (status == BackupStatus.Completed) 10 else 3,
                        outcome = outcome,
                        progress = if (status == BackupStatus.Completed) 1f else 0.3f,
                        currentApp = if (category == BackupCategory.Apps && status == BackupStatus.Running) {
                            BackupCurrentApp("com.example.calendar", 0, "Calendar", BackupSourceCategory.InternalData, 0.25f)
                        } else {
                            null
                        },
                    )
                },
            ),
            onCancel = {},
            onFinish = {},
        )
    }
}
