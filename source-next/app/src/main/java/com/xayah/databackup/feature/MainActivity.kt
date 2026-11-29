package com.xayah.databackup.feature

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.ui.NavDisplay
import com.topjohnwu.superuser.Shell
import com.xayah.databackup.App
import com.xayah.databackup.R
import com.xayah.databackup.data.BackupProcessRepository
import com.xayah.databackup.data.RestoreProcessRepository
import com.xayah.databackup.data.TaskInfo
import com.xayah.databackup.data.TaskRepository
import com.xayah.databackup.data.TaskType
import com.xayah.databackup.feature.settings.AdvancedSettingsScreen
import com.xayah.databackup.feature.about.AboutScreen
import com.xayah.databackup.feature.about.TranslatorsScreen
import com.xayah.databackup.feature.backup.BackupConfigScreen
import com.xayah.databackup.feature.backup.BackupConfigViewModel
import com.xayah.databackup.feature.backup.BackupProcessViewModel
import com.xayah.databackup.feature.backup.BackupSetupScreen
import com.xayah.databackup.feature.backup.apps.BackupAppsScreen
import com.xayah.databackup.feature.backup.archive.ArchiveBackupProcessScreen
import com.xayah.databackup.feature.backup.call_logs.BackupCallLogsScreen
import com.xayah.databackup.feature.backup.contacts.BackupContactsScreen
import com.xayah.databackup.feature.backup.messages.BackupMessagesScreen
import com.xayah.databackup.feature.backup.networks.BackupNetworksScreen
import com.xayah.databackup.feature.backup.rustic.RusticBackupProcessScreen
import com.xayah.databackup.feature.restore.RestoreNavigationHost
import com.xayah.databackup.feature.restore.RestoreProcessScreen
import com.xayah.databackup.feature.restore.RestoreProcessViewModel
import com.xayah.databackup.feature.restore.RestoreViewModel
import com.xayah.databackup.feature.setup.NoPermKey
import com.xayah.databackup.feature.setup.SetupActivity
import com.xayah.databackup.feature.update.UpdatesScreen
import com.xayah.databackup.service.BackupService
import com.xayah.databackup.service.RestoreService
import com.xayah.databackup.ui.component.DataBackupDialog
import com.xayah.databackup.ui.component.DialogDestructiveButton
import com.xayah.databackup.ui.component.DialogDismissButton
import com.xayah.databackup.ui.component.DialogIcon
import com.xayah.databackup.ui.component.backwardNavigationTransition
import com.xayah.databackup.ui.component.forwardNavigationTransition
import com.xayah.databackup.ui.theme.DataBackupTheme
import com.xayah.databackup.util.FirstLaunch
import com.xayah.databackup.util.LogHelper
import com.xayah.databackup.util.Navigator
import com.xayah.databackup.util.NotificationHelper
import com.xayah.databackup.util.ProcessHelper
import com.xayah.databackup.util.ShellHelper
import com.xayah.databackup.util.popBackStackSafely
import com.xayah.databackup.util.preloadingDataStore
import com.xayah.databackup.util.readBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.koin.android.ext.android.inject
import org.koin.androidx.compose.koinViewModel
import org.koin.core.parameter.parametersOf

@Composable
fun ErrorServiceDialog(onConfirm: () -> Unit, onRetry: () -> Unit) {
    DataBackupDialog(
        title = stringResource(R.string.error),
        onDismissRequest = {},
        icon = { DialogIcon(imageVector = ImageVector.vectorResource(R.drawable.ic_circle_x)) },
        iconContainerColor = MaterialTheme.colorScheme.errorContainer,
        iconContentColor = MaterialTheme.colorScheme.onErrorContainer,
        content = { Text(text = stringResource(R.string.error_service_desc)) },
        confirmButton = {
            DialogDestructiveButton(text = stringResource(R.string.confirm), onClick = onConfirm)
        },
        dismissButton = {
            DialogDismissButton(text = stringResource(R.string.retry), onClick = onRetry)
        },
    )
}

@Composable
fun NoSpaceLeftDialog(onDismissRequest: () -> Unit) {
    DataBackupDialog(
        title = stringResource(R.string.error),
        onDismissRequest = onDismissRequest,
        icon = { DialogIcon(imageVector = ImageVector.vectorResource(R.drawable.ic_circle_x)) },
        iconContainerColor = MaterialTheme.colorScheme.errorContainer,
        iconContentColor = MaterialTheme.colorScheme.onErrorContainer,
        content = { Text(text = stringResource(R.string.error_no_space_left_desc)) },
        confirmButton = {
            DialogDestructiveButton(text = stringResource(R.string.confirm), onClick = onDismissRequest)
        },
    )
}

class MainActivity : ComponentActivity() {
    companion object {
        private const val TAG = "MainActivity"
    }

    private lateinit var mMainViewModel: MainViewModel
    private val mBackupProcessRepo: BackupProcessRepository by inject()
    private val mRestoreProcessRepo: RestoreProcessRepository by inject()
    private val mTaskRepo: TaskRepository by inject()
    private val _taskToOpen = MutableStateFlow<TaskInfo?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        loadTaskToOpen(intent)
    }

    private fun loadTaskToOpen(intent: Intent) {
        val restoreId = intent.getStringExtra(RestoreService.EXTRA_TASK_ID)?.takeIf { it.isNotBlank() }
        val backupId = intent.getStringExtra(BackupService.EXTRA_TASK_ID)?.takeIf { it.isNotBlank() }
        _taskToOpen.value = when {
            restoreId != null -> TaskInfo(
                restoreId, TaskType.Restore, mRestoreProcessRepo.getState(restoreId).value.backendType,
            )
            backupId != null -> TaskInfo(
                backupId, TaskType.Backup, mBackupProcessRepo.getState(backupId).value.backendType,
            )
            else -> mTaskRepo.activeTask.value
        }
        // A later activity recreation must not reopen a task already dismissed by the user.
        intent.removeExtra(RestoreService.EXTRA_TASK_ID)
        intent.removeExtra(BackupService.EXTRA_TASK_ID)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        super.onCreate(savedInstanceState)

        lifecycleScope.launch {
            // Asynchronously preloading the data from DataStore
            preloadingDataStore()
        }

        splashScreen.setKeepOnScreenCondition { true }
        if (runBlocking { readBoolean(FirstLaunch).first() }) {
            // First launch
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
        } else {
            runCatching {
                runBlocking { ShellHelper.initMainShell(context = App.application) }
            }.onFailure {
                if (it is CancellationException) throw it
                LogHelper.e(TAG, "onCreate", "Failed to init main shell.", it)
            }
            val isRoot = runCatching {
                Shell.getShell().isRoot
            }.getOrNull() ?: false
            if (isRoot.not()) {
                // Permissions are denied
                startActivity(Intent(this, SetupActivity::class.java).putExtra(NoPermKey, true))
                finish()
            }
        }
        NotificationHelper.createChannelIfNecessary(this)
        loadTaskToOpen(intent)
        splashScreen.setKeepOnScreenCondition { false }

        enableEdgeToEdge()
        setContent {
            mMainViewModel = viewModel()
            mMainViewModel.initialize()

            DataBackupTheme {
                val uiState by mMainViewModel.uiState.collectAsStateWithLifecycle()
                val backStack = rememberNavBackStack(MainNavigationRoute)
                val navigator = remember(backStack) { Navigator(backStack) }
                val taskToOpen by _taskToOpen.collectAsStateWithLifecycle()
                LaunchedEffect(taskToOpen) {
                    taskToOpen?.let { task ->
                        val route = task.toProcessRoute()
                        val existingIndex = backStack.indexOf(route)
                        if (existingIndex >= 0) {
                            while (backStack.lastIndex > existingIndex) {
                                backStack.removeLastOrNull()
                            }
                        } else {
                            backStack.add(route)
                        }
                        _taskToOpen.value = null
                    }
                }

                if (uiState.showErrorServiceDialog) {
                    ErrorServiceDialog(onConfirm = { ProcessHelper.killSelf(this) }, onRetry = { mMainViewModel.checkRootService() })
                }

                if (uiState.showNoSpaceLeftDialog) {
                    NoSpaceLeftDialog {
                        mMainViewModel.dismissNoSpaceLeftDialog()
                    }
                }

                Surface {
                    NavDisplay(
                        backStack = backStack,
                        onBack = navigator::goBack,
                        entryDecorators = listOf(
                            rememberSaveableStateHolderNavEntryDecorator(),
                            rememberViewModelStoreNavEntryDecorator(),
                        ),
                        transitionSpec = { forwardNavigationTransition() },
                        popTransitionSpec = { backwardNavigationTransition() },
                        predictivePopTransitionSpec = { backwardNavigationTransition() },
                        entryProvider = entryProvider {
                            entry<MainNavigationRoute> {
                                MainNavigationHost(navigator)
                            }

                            entry<UpdatesRoute> {
                                UpdatesScreen(navigator)
                            }

                            entry<AdvancedSettingsRoute> {
                                AdvancedSettingsScreen(navigator)
                            }
                            entry<AboutRoute> {
                                AboutScreen(navigator)
                            }

                            entry<TranslatorsRoute> {
                                TranslatorsScreen(navigator)
                            }

                            entry<BackupSetupRoute> {
                                BackupSetupScreen(navigator)
                            }

                            entry<BackupProcessRoute> { route ->
                                val processViewModel = koinViewModel<BackupProcessViewModel> {
                                    parametersOf(route.taskId)
                                }
                                ArchiveBackupProcessScreen(navigator, processViewModel)
                            }

                            entry<RusticBackupProcessRoute> { route ->
                                val processViewModel = koinViewModel<BackupProcessViewModel> {
                                    parametersOf(route.taskId)
                                }
                                RusticBackupProcessScreen(navigator, processViewModel)
                            }

                            entry<BackupConfigRoute> { route ->
                                val viewModel = koinViewModel<BackupConfigViewModel> {
                                    parametersOf(route)
                                }
                                BackupConfigScreen(navigator, viewModel)
                            }

                            entry<RestoreProcessRoute> { route ->
                                val processViewModel = koinViewModel<RestoreProcessViewModel> { parametersOf(route.taskId) }
                                RestoreProcessScreen(processViewModel, onFinish = navigator::popBackStackSafely)
                            }

                            entry<RestoreRoute> { route ->
                                val viewModel = koinViewModel<RestoreViewModel> { parametersOf(route) }
                                RestoreNavigationHost(
                                    navigator = navigator,
                                    viewModel = viewModel,
                                    onStarted = { taskId ->
                                        if (backStack.lastOrNull() == route) {
                                            backStack.removeLastOrNull()
                                        }
                                        backStack.add(RestoreProcessRoute(taskId))
                                    },
                                    onOpenTask = { _taskToOpen.value = it },
                                )
                            }

                            entry<BackupAppsRoute> {
                                BackupAppsScreen(navigator)
                            }

                            entry<BackupNetworksRoute> {
                                BackupNetworksScreen(navigator)
                            }

                            entry<BackupContactsRoute> {
                                BackupContactsScreen(navigator)
                            }

                            entry<BackupCallLogsRoute> {
                                BackupCallLogsScreen(navigator)
                            }

                            entry<BackupMessagesRoute> {
                                BackupMessagesScreen(navigator)
                            }
                        }
                    )
                }
            }
        }
    }
}
