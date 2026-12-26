package com.xayah.feature.main.list

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.xayah.core.data.repository.BackupFolder
import com.xayah.core.data.repository.BackupFolderStatus

@Composable
internal fun FolderPickerDialog(state: FolderPickerState, viewModel: ListActionsViewModel) {
    val choices = state.choices
    Dialog(onDismissRequest = viewModel::dismissFolders) {
        Surface(shape = MaterialTheme.shapes.extraLarge, tonalElevation = 6.dp) {
            Column(Modifier.fillMaxWidth().heightIn(max = 620.dp).padding(vertical = 16.dp)) {
                Text(
                    text = stringResource(R.string.backup_folder_title),
                    modifier = Modifier.padding(horizontal = 20.dp),
                    style = MaterialTheme.typography.titleLarge,
                )
                LazyColumn(Modifier.weight(1f, fill = false)) {
                    item {
                        Column(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(state.path, style = MaterialTheme.typography.bodyMedium)
                            if (choices == null) {
                                if (state.failed) {
                                    Text(stringResource(R.string.backup_folder_read_failed), color = MaterialTheme.colorScheme.error)
                                    TextButton(onClick = { viewModel.showFolders(state.path) }) {
                                        Text(stringResource(R.string.refresh))
                                    }
                                } else {
                                    LinearProgressIndicator(Modifier.fillMaxWidth())
                                }
                            } else {
                                if (choices.parent.canAdd) {
                                    OutlinedButton(
                                        onClick = { viewModel.saveFolders(parentOnly = true) },
                                        modifier = Modifier.fillMaxWidth(),
                                        enabled = !state.saving,
                                    ) {
                                        Text(stringResource(R.string.backup_folder_parent_only))
                                    }
                                } else if (choices.parent.status == BackupFolderStatus.BLOCKED) {
                                    Text(stringResource(R.string.backup_folder_parent_blocked))
                                }
                                choices.selectedAncestor?.let {
                                    Text(
                                        stringResource(R.string.backup_folder_overlap, it),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                Text(
                                    stringResource(if (choices.children.isEmpty()) R.string.backup_folder_empty else R.string.backup_folder_hint),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }
                    if (choices != null && state.selectable.isNotEmpty()) {
                        item {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.End) {
                                TextButton(
                                    onClick = { viewModel.selectFolders(true) },
                                    enabled = !state.saving && state.selected.size < state.selectable.size,
                                ) { Text(stringResource(R.string.select_all)) }
                                TextButton(
                                    onClick = { viewModel.selectFolders(false) },
                                    enabled = !state.saving && state.selected.isNotEmpty(),
                                ) { Text(stringResource(R.string.unselect_all)) }
                            }
                        }
                    }
                    if (choices != null) {
                        items(choices.children, key = { it.path }) { folder ->
                            FolderRow(folder, folder.path in state.selected, state.saving, viewModel::toggleFolder)
                        }
                    }
                }
                if (state.saving) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (state.failed && choices != null) {
                    Text(
                        stringResource(R.string.backup_folder_save_failed),
                        Modifier.padding(horizontal = 20.dp),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = viewModel::dismissFolders, enabled = !state.saving) {
                        Text(stringResource(com.xayah.core.ui.R.string.cancel))
                    }
                    if (state.selectable.isNotEmpty()) {
                        Button(onClick = { viewModel.saveFolders(parentOnly = false) }, enabled = !state.saving && state.selected.isNotEmpty()) {
                            val label = if (state.selected.size == state.selectable.size) R.string.backup_folder_add_all else R.string.backup_folder_add_selected
                            Text(stringResource(label, state.selected.size))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FolderRow(folder: BackupFolder, selected: Boolean, saving: Boolean, toggle: (String) -> Unit) {
    val checked = selected || folder.status == BackupFolderStatus.SELECTED
    val enabled = folder.canAdd && !saving
    Row(
        Modifier.fillMaxWidth()
            .toggleable(checked, enabled, Role.Checkbox) { toggle(folder.path) }
            .heightIn(min = 48.dp)
            .padding(horizontal = 20.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = null, enabled = enabled)
        Column(Modifier.weight(1f)) {
            Text(folder.path.substringAfterLast('/'), maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (folder.containsLocalOutput) {
                Text(stringResource(R.string.backup_folder_output), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
            if (folder.status != BackupFolderStatus.NEW) {
                val label = if (folder.status == BackupFolderStatus.BLOCKED) R.string.backup_folder_blocked else R.string.backup_folder_existing
                Text(stringResource(label), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
