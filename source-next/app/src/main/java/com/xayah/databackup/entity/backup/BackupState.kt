package com.xayah.databackup.entity.backup

import arrow.optics.copy
import arrow.optics.dsl.index
import arrow.optics.optics
import com.xayah.databackup.database.entity.App
import com.xayah.databackup.entity.BackupBackend
import com.xayah.databackup.entity.BackupBackendType

// Archive progress uses estimated bytes as weights. Give each selected app category a 256 KiB minimum
// so small or unsized categories still contribute to progress.
private const val MIN_APP_PART_CATEGORY_WEIGHT_BYTES = 256L * 1024

// Each non-app category gets a fixed 1 MiB weight because its serialized size is unknown up front.
// Use the same minimum for all apps combined so they weigh at least as much as one record category.
private const val RECORD_CATEGORY_WEIGHT_BYTES = 1024L * 1024

// internalDataBytes combines credential-encrypted (CE) and device-encrypted (DE) storage.
// Estimate a 95/5 split because apps typically keep most of their data in CE storage.
private const val INTERNAL_CE_PART_WEIGHT = 0.95
private const val INTERNAL_DE_PART_WEIGHT = 0.05

private const val MIN_PROGRESS_PERCENT = 0
private const val MAX_ACTIVE_PROGRESS_PERCENT = 99
private const val MAX_PROGRESS_PERCENT = 100

@optics
data class BackupPartProgress(
    val category: BackupSourceCategory,
    val index: Int,
    val outcome: BackupOutcome = BackupOutcome.Pending,
    val bytes: Long = 0,
    val speed: Long = 0,
    val exitCode: Int = 0,
    val diagnostics: String = "",
    val progress: Float = 0f,
) {
    companion object
}

@optics
data class BackupAppProgress(
    val packageName: String,
    val userId: Int,
    val label: String,
    val parts: List<BackupPartProgress>,
    val outcome: BackupOutcome = BackupOutcome.Pending,
    // Archive uses the last storage scan to weight selected categories. The minimum weight is applied during calculation.
    val storageBytesByCategory: Map<BackupSourceCategory, Long> = emptyMap(),
) {
    companion object

    val key: String = "$packageName-$userId"
}

@optics
data class BackupCategoryProgress(
    val category: BackupCategory,
    val isSelected: Boolean,
    val totalCount: Int,
    val completedCount: Int = 0,
    val outcome: BackupOutcome = BackupOutcome.Pending,
    val currentLabel: String = "",
    val availableCount: Int = totalCount,
    // Only CategoryCompleted sets this flag. An interruption can mark a running category as failed before processing finishes.
    val isCategoryProcessed: Boolean = false,
) {
    companion object
}

@optics
data class BackupState(
    val id: String,
    val backendType: BackupBackendType,
    val backupName: String = "",
    val backupPath: String = "",
    val isPasswordProtected: Boolean = false,
    val status: BackupStatus = BackupStatus.Pending,
    val stage: BackupStage = BackupStage.PrepareDestination,
    val categoryProgress: List<BackupCategoryProgress> = emptyList(),
    val appsProgress: List<BackupAppProgress> = emptyList(),
    val bytes: Long = 0,
    val speed: Long = 0,
    val progress: Float = 0f,
    val result: BackupResult = BackupResult(),
    // Null until the first check. Once false, it stays false for this backup, even after a retry.
    val isZygiskGuardAvailable: Boolean? = null,
    val snapshotRead: BackupEvent.SnapshotRead? = null,
    val currentAppIndex: Int = -1,
    val totalAppWeightBytes: Long = 0L,
    val processedAppWeightBytes: Double = 0.0,
) {
    companion object

    val isActive: Boolean
        get() = status == BackupStatus.Pending || status == BackupStatus.Running || status == BackupStatus.Canceling
}

fun BackupRequest.toInitialState(): BackupState {
    val selection = getSelection()
    val rusticBackend = selection.config.backupBackend as? BackupBackend.Rustic
    val appsProgress = selection.apps.orEmpty().map { it.toInitialBackupProgress(backendType) }
    val totalAppWeightBytes = if (backendType == BackupBackendType.Archive) {
        appsProgress.sumOf { it.calculateWeightBytes() }
    } else {
        0L
    }
    return BackupState(
        id = id,
        backendType = backendType,
        backupName = selection.config.name,
        backupPath = selection.config.path,
        isPasswordProtected = rusticBackend != null && rusticBackend.password.isNotBlank() && rusticBackend.password != BackupBackend.DEFAULT_PASSWORD,
        categoryProgress = listOf(
            BackupCategoryProgress(BackupCategory.Apps, selection.apps != null, appsProgress.size),
            BackupCategoryProgress(BackupCategory.Files, selection.files != null, selection.files.orEmpty().size),
            BackupCategoryProgress(BackupCategory.Networks, selection.networks != null, selection.networks.orEmpty().size),
            BackupCategoryProgress(BackupCategory.Contacts, selection.contacts != null, selection.contacts.orEmpty().size),
            BackupCategoryProgress(BackupCategory.CallLogs, selection.callLogs != null, selection.callLogs.orEmpty().size),
            BackupCategoryProgress(
                category = BackupCategory.Messages,
                isSelected = selection.sms != null || selection.mms != null,
                totalCount = selection.sms.orEmpty().size + selection.mms.orEmpty().size,
            ),
        ).map { it.copy(availableCount = selection.totalCounts[it.category] ?: it.totalCount) },
        appsProgress = appsProgress,
        totalAppWeightBytes = totalAppWeightBytes,
    )
}

private fun App.toInitialBackupProgress(backendType: BackupBackendType): BackupAppProgress {
    return BackupAppProgress(
        packageName = packageName,
        userId = userId,
        label = info.label,
        parts = buildList {
            if (option.apk) {
                add(BackupPartProgress(BackupSourceCategory.Apk, 0))
            }
            if (option.internalData) {
                add(BackupPartProgress(BackupSourceCategory.InternalData, 0))
                add(BackupPartProgress(BackupSourceCategory.InternalData, 1))
            }
            if (option.externalData) {
                add(BackupPartProgress(BackupSourceCategory.ExternalData, 0))
            }
            if (option.additionalData) {
                add(BackupPartProgress(BackupSourceCategory.AdditionalData, 0))
                add(BackupPartProgress(BackupSourceCategory.AdditionalData, 1))
            }
        },
        storageBytesByCategory = buildMap {
            if (backendType != BackupBackendType.Archive) {
                return@buildMap
            }
            if (option.apk) {
                put(BackupSourceCategory.Apk, storage.apkBytes.coerceAtLeast(0L))
            }
            if (option.internalData) {
                put(BackupSourceCategory.InternalData, storage.internalDataBytes.coerceAtLeast(0L))
            }
            if (option.externalData) {
                put(BackupSourceCategory.ExternalData, storage.externalDataBytes.coerceAtLeast(0L))
            }
            if (option.additionalData) {
                put(BackupSourceCategory.AdditionalData, storage.additionalDataBytes.coerceAtLeast(0L))
            }
        },
    )
}

fun BackupState.reduce(event: BackupEvent): BackupState {
    if (isActive.not()) {
        return this
    }
    return when (event) {
        is BackupEvent.ZygiskGuardChecked -> copy(isZygiskGuardAvailable = isZygiskGuardAvailable != false && event.isAvailable)
        is BackupEvent.StageChanged -> if (event.stage == BackupStage.RetrySnapshot) {
            copy(stage = event.stage, snapshotRead = null, bytes = 0L, speed = 0L, progress = 0f)
        } else {
            copy(stage = event.stage)
        }
        is BackupEvent.SnapshotRead -> copy(snapshotRead = event)
        is BackupEvent.Progress -> copy(
            bytes = event.bytes.coerceAtLeast(0),
            speed = event.speed.coerceAtLeast(0),
            progress = if (event.progress.isFinite()) {
                event.progress.coerceIn(0f, 1f)
            } else {
                progress
            }
        )
        is BackupEvent.SnapshotCreated -> copy(result = result.copy(snapshotId = event.id), speed = 0L)
        is BackupEvent.CategoryStarted -> copy(categoryProgress = categoryProgress.map {
            if (it.category == event.category) {
                it.copy(outcome = BackupOutcome.Running)
            } else {
                it
            }
        })
        is BackupEvent.CategoryCompleted -> copy(categoryProgress = categoryProgress.map {
            if (it.category == event.category) {
                it.copy(
                    outcome = event.outcome,
                    isCategoryProcessed = event.outcome.isProcessed,
                    completedCount = if (event.category != BackupCategory.Apps && event.outcome == BackupOutcome.Completed) {
                        it.totalCount
                    } else {
                        it.completedCount
                    }
                )
            } else {
                it
            }
        })
        is BackupEvent.AppStarted -> {
            val appIndex = getAppIndex(event.key)
            val app = appsProgress[appIndex]
            copy {
                BackupState.currentAppIndex set appIndex
                BackupState.appsProgress.index(appIndex) set app.copy(outcome = BackupOutcome.Running)
                BackupState.categoryProgress transform { categories ->
                    categories.map {
                        if (it.category == BackupCategory.Apps) {
                            it.copy(currentLabel = app.label)
                        } else {
                            it
                        }
                    }
                }
            }
        }
        is BackupEvent.PartChanged -> {
            val appIndex = getAppIndex(event.key)
            val app = appsProgress[appIndex]
            val partIndex = app.parts.indexOfFirst { it.category == event.category && it.index == event.index }
            check(partIndex >= 0) { "Backend reported an unselected app part" }
            val part = app.parts[partIndex]
            val partProgress = when {
                event.outcome == BackupOutcome.Completed || event.outcome == BackupOutcome.Failed -> 1f
                event.outcome == BackupOutcome.Running && event.progress.isFinite() -> maxOf(part.progress, event.progress.coerceIn(0f, 0.99f))
                else -> part.progress
            }
            val updatedApp = app.copy {
                BackupAppProgress.parts.index(partIndex) set part.copy(
                    outcome = event.outcome,
                    bytes = maxOf(part.bytes, event.bytes),
                    speed = event.speed.coerceAtLeast(0),
                    exitCode = event.exitCode,
                    diagnostics = event.diagnostics,
                    progress = partProgress,
                )
            }
            updateApp(appIndex, updatedApp)
        }
        is BackupEvent.AppCompleted -> {
            val appIndex = getAppIndex(event.key)
            val app = appsProgress[appIndex]
            val outcome = when {
                app.parts.any { it.outcome == BackupOutcome.Failed } -> BackupOutcome.Failed
                app.parts.all { it.outcome == BackupOutcome.Skipped } -> BackupOutcome.Skipped
                app.parts.all { it.outcome == BackupOutcome.Completed || it.outcome == BackupOutcome.Skipped } -> BackupOutcome.Completed
                else -> BackupOutcome.Unprocessed
            }
            val updated = updateApp(appIndex, app.copy(outcome = outcome))
            if (outcome == BackupOutcome.Completed && app.outcome != BackupOutcome.Completed) {
                updated.copy(categoryProgress = categoryProgress.map {
                    if (it.category == BackupCategory.Apps) {
                        it.copy(completedCount = (it.completedCount + 1).coerceAtMost(it.totalCount))
                    } else {
                        it
                    }
                })
            } else {
                updated
            }
        }
    }
}

private fun BackupState.getAppIndex(key: String): Int {
    // Both backends emit events for one app at a time, normally in selection order.
    if (appsProgress.getOrNull(currentAppIndex)?.key == key) {
        return currentAppIndex
    }
    if (appsProgress.getOrNull(currentAppIndex + 1)?.key == key) {
        return currentAppIndex + 1
    }
    val index = appsProgress.indexOfFirst { it.key == key }
    check(index >= 0) { "Backend reported an unknown app" }
    return index
}

private fun BackupState.updateApp(index: Int, updatedApp: BackupAppProgress): BackupState = copy {
    BackupState.appsProgress.index(index) set updatedApp
    val previous = appsProgress[index]
    if (totalAppWeightBytes > 0 && (previous.parts !== updatedApp.parts || previous.parts.isEmpty())) {
        val delta = updatedApp.calculateProcessedWeightBytes() - previous.calculateProcessedWeightBytes()
        BackupState.processedAppWeightBytes set (processedAppWeightBytes + delta).coerceIn(0.0, totalAppWeightBytes.toDouble())
    }
}

fun BackupState.finish(status: BackupStatus): BackupState = copy(
    status = status,
    snapshotRead = null,
    progress = if (status == BackupStatus.Completed) {
        1f
    } else {
        progress
    },
    appsProgress = appsProgress.map { app ->
        app.copy(
            outcome = app.outcome.toTerminalOutcome(status),
            parts = app.parts.map { it.copy(outcome = it.outcome.toTerminalOutcome(status)) }
        )
    },
    categoryProgress = categoryProgress.map { it.copy(outcome = it.outcome.toTerminalOutcome(status)) },
)

private fun BackupOutcome.toTerminalOutcome(status: BackupStatus): BackupOutcome = when (this) {
    BackupOutcome.Pending -> BackupOutcome.Unprocessed
    BackupOutcome.Running -> if (status == BackupStatus.Canceled) {
        BackupOutcome.Canceled
    } else {
        BackupOutcome.Failed
    }
    else -> this
}

// Every selected category has exactly one part at index zero, including split CE/DE and OBB/media pairs.
private inline fun BackupAppProgress.forEachCategory(action: (BackupSourceCategory, Long) -> Unit) {
    for (part in parts) {
        if (part.index == 0) {
            val storageBytes = storageBytesByCategory[part.category] ?: 0L
            action(part.category, storageBytes.coerceAtLeast(MIN_APP_PART_CATEGORY_WEIGHT_BYTES))
        }
    }
}

fun BackupAppProgress.calculateWeightBytes(): Long {
    var weight = 0L
    forEachCategory { _, weightBytes -> weight += weightBytes }
    return weight.coerceAtLeast(MIN_APP_PART_CATEGORY_WEIGHT_BYTES)
}

private fun BackupAppProgress.calculateProcessedWeightBytes(): Double {
    if (parts.isEmpty() && outcome.isProcessed) {
        return MIN_APP_PART_CATEGORY_WEIGHT_BYTES.toDouble()
    }
    var processed = 0.0
    forEachCategory { category, weightBytes ->
        processed += weightBytes * calculatePartCategoryProgress(category)
    }
    return processed
}

fun BackupAppProgress.calculateProgress(): Float = (calculateProcessedWeightBytes() / calculateWeightBytes()).toFloat().coerceIn(0f, 1f)

fun BackupState.calculateCategoryProgress(item: BackupCategoryProgress): Float {
    if (item.category == BackupCategory.Apps && totalAppWeightBytes > 0) {
        return (processedAppWeightBytes / totalAppWeightBytes).toFloat().coerceIn(0f, 1f)
    }
    if (item.totalCount <= 0) {
        return 0f
    }
    // A processed category contributes its full weight even if no records were written.
    if (item.isCategoryProcessed) {
        return 1f
    }
    return (item.completedCount.toFloat() / item.totalCount).coerceIn(0f, 1f)
}

fun BackupState.calculateOverallProgress(): Float {
    if (backendType != BackupBackendType.Archive) {
        return if (progress.isFinite()) {
            progress.coerceIn(0f, 1f)
        } else {
            0f
        }
    }
    var totalWeight = 0.0
    var weightedProgress = 0.0
    for (item in categoryProgress) {
        if (item.isSelected.not() || item.totalCount <= 0) {
            continue
        }
        val weight = if (item.category == BackupCategory.Apps) {
            totalAppWeightBytes.coerceAtLeast(RECORD_CATEGORY_WEIGHT_BYTES).toDouble()
        } else {
            RECORD_CATEGORY_WEIGHT_BYTES.toDouble()
        }
        totalWeight += weight
        weightedProgress += weight * calculateCategoryProgress(item)
    }
    return when {
        totalWeight > 0.0 -> (weightedProgress / totalWeight).toFloat().coerceIn(0f, 1f)
        status == BackupStatus.Completed -> 1f
        else -> 0f
    }
}

fun BackupState.calculateOverallProgressPercent(): Int {
    if (status == BackupStatus.Completed) {
        return MAX_PROGRESS_PERCENT
    }
    val hasNoSnapshot = backendType == BackupBackendType.Rustic && result.snapshotId.isBlank()
    val maximum = if (isActive || hasNoSnapshot) MAX_ACTIVE_PROGRESS_PERCENT else MAX_PROGRESS_PERCENT
    return (calculateOverallProgress() * MAX_PROGRESS_PERCENT).toInt().coerceIn(MIN_PROGRESS_PERCENT, maximum)
}

private fun BackupAppProgress.calculatePartCategoryProgress(category: BackupSourceCategory): Double {
    var totalWeight = 0.0
    var weightedProgress = 0.0
    for (part in parts) {
        if (part.category != category || part.outcome == BackupOutcome.Skipped) {
            continue
        }
        val weight = getPartWeightWithinCategory(category, part.index)
        val partProgress = if (part.progress.isFinite()) part.progress.toDouble().coerceIn(0.0, 1.0) else 0.0
        totalWeight += weight
        weightedProgress += weight * partProgress
    }
    return if (totalWeight > 0.0) {
        weightedProgress / totalWeight
    } else {
        1.0
    }
}

private fun getPartWeightWithinCategory(category: BackupSourceCategory, index: Int): Double {
    if (category == BackupSourceCategory.InternalData) {
        // BackupAppSourceHelper lists the CE directory first, followed by DE.
        return if (index == 0) {
            INTERNAL_CE_PART_WEIGHT
        } else {
            INTERNAL_DE_PART_WEIGHT
        }
    }
    return 1.0
}

private val BackupOutcome.isProcessed: Boolean
    get() = this == BackupOutcome.Completed || this == BackupOutcome.Skipped || this == BackupOutcome.Failed
