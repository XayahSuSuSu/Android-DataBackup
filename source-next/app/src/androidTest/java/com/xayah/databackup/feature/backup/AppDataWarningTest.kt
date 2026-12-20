package com.xayah.databackup.feature.backup

import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.espresso.Espresso.pressBack
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xayah.databackup.R
import com.xayah.databackup.entity.BackupBackendType
import com.xayah.databackup.entity.backup.BackupCategory
import com.xayah.databackup.entity.backup.BackupOutcome
import com.xayah.databackup.entity.backup.BackupSourceCategory
import com.xayah.databackup.entity.backup.BackupStatus
import com.xayah.databackup.ui.theme.DataBackupTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppDataWarningTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun archiveShowsDiscardedWarning() {
        checkWarning(BackupBackendType.Archive, isAvailable = false, warning = R.string.backup_archive_dirty_data)
    }

    @Test
    fun rusticShowsSnapshotWarningAndId() {
        checkWarning(BackupBackendType.Rustic, isAvailable = true, warning = R.string.backup_rustic_dirty_data)
    }

    @Test
    fun noZygiskGuardIndicatorWhenStatusWasNotChecked() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val state = BackupProcessUiState(BackupBackendType.Archive, BackupStatus.Pending, "0", emptyList())
        compose.setContent {
            DataBackupTheme(dynamicColor = false) { BackupProcessContent(state, {}, {}) }
        }
        compose.onNodeWithText(context.getString(R.string.backup_zygisk_guard_available_title)).assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.backup_zygisk_guard_unavailable_title)).assertDoesNotExist()
    }

    private fun checkWarning(backend: BackupBackendType, isAvailable: Boolean, warning: Int) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val guardTitle = if (isAvailable) {
            context.getString(R.string.backup_zygisk_guard_available_title)
        } else {
            context.getString(R.string.backup_zygisk_guard_unavailable_title)
        }
        val guardBody = if (isAvailable) {
            context.getString(R.string.backup_zygisk_guard_available_desc)
        } else {
            context.getString(R.string.backup_zygisk_guard_unavailable_desc)
        }
        val state = BackupProcessUiState(
            backendType = backend,
            status = BackupStatus.PartialFailure,
            overallProgress = "100",
            items = listOf(
                BackupProcessItem(
                    category = BackupCategory.Apps,
                    totalCount = 2,
                    completedCount = 2,
                    outcome = BackupOutcome.Failed,
                    progress = 1f,
                )
            ),
            isZygiskGuardAvailable = isAvailable,
            dirtyApps = listOf(DirtyAppData("Calendar", 10, listOf(BackupSourceCategory.InternalData))),
            snapshotId = if (backend == BackupBackendType.Rustic) "a".repeat(64) else "",
        )
        compose.setContent {
            DataBackupTheme(dynamicColor = false) { BackupProcessContent(state, {}, {}) }
        }
        val notice = compose.onNodeWithText(context.getString(warning))
        val app = compose.onNodeWithText("Calendar", substring = true)
        val snapshot = compose.onNodeWithText(context.getString(R.string.snapshot_id), substring = true)
        val copyId = compose.onNodeWithText(context.getString(R.string.copy_full_snapshot_id))
        notice.assertIsDisplayed()
        app.assertDoesNotExist()
        snapshot.assertDoesNotExist()
        notice.performClick()
        app.assertIsDisplayed()
        compose.onNodeWithText("${context.getString(R.string.user)} 10 · ${context.getString(R.string.internal_data)}").assertIsDisplayed()
        if (backend == BackupBackendType.Rustic) {
            snapshot.assertIsDisplayed()
            compose.onNodeWithText("aaaaaaaa").assertIsDisplayed()
            compose.onNodeWithText("a".repeat(64), substring = true).assertDoesNotExist()
            copyId.assertIsDisplayed().assertHasClickAction()
        } else {
            snapshot.assertDoesNotExist()
            copyId.assertDoesNotExist()
        }
        pressBack()
        app.assertDoesNotExist()
        compose.onNodeWithText(context.getString(R.string.failed)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(guardBody).assertDoesNotExist()
        compose.onNodeWithText(guardTitle).assertIsDisplayed().assertHasClickAction().performClick()
        compose.onNodeWithText(guardBody).assertIsDisplayed()
    }
}
