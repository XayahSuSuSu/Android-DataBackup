package com.xayah.feature.main.cloud.add

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.xayah.core.model.database.NewLinkPackingMode
import com.xayah.core.ui.component.paddingHorizontal
import com.xayah.core.ui.token.SizeTokens
import com.xayah.feature.main.cloud.R
import kotlin.math.roundToInt

@ExperimentalMaterial3Api
@Composable
internal fun HybridXferPackingOptions(
    enabled: Boolean,
    parallelAvailable: Boolean,
    packingMode: NewLinkPackingMode,
    onModeChange: (NewLinkPackingMode) -> Unit,
    parallelArchives: Int,
    onArchiveCountChange: (Int) -> Unit,
    nativeTarPrefetchThreads: Int,
    onPrefetchChange: (Int) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().paddingHorizontal(SizeTokens.Level24),
        verticalArrangement = Arrangement.spacedBy(SizeTokens.Level8),
    ) {
        Text(stringResource(R.string.newlink_packing_mode))
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            NewLinkPackingMode.entries.forEachIndexed { i, mode ->
                val label = when (mode) {
                    NewLinkPackingMode.A -> R.string.newlink_native_fast_tar
                    NewLinkPackingMode.B -> R.string.newlink_parallel_archives
                    NewLinkPackingMode.AB -> R.string.newlink_hybrid_archives
                }
                SegmentedButton(
                    enabled = enabled,
                    shape = SegmentedButtonDefaults.itemShape(i, NewLinkPackingMode.entries.size),
                    icon = {},
                    onClick = { onModeChange(mode) },
                    selected = packingMode == mode,
                ) { Text(stringResource(label)) }
            }
        }
        val description = when (packingMode) {
            NewLinkPackingMode.A -> R.string.newlink_native_fast_tar_desc
            NewLinkPackingMode.B -> R.string.newlink_parallel_archives_desc
            NewLinkPackingMode.AB -> R.string.newlink_hybrid_archives_desc
        }
        Text(stringResource(description), style = MaterialTheme.typography.bodySmall)
        if (packingMode.parallel) {
            if (!parallelAvailable) {
                Text(stringResource(R.string.newlink_parallel_requires_crc), style = MaterialTheme.typography.bodySmall)
            }
            Text("${stringResource(R.string.newlink_archive_count)}: $parallelArchives")
            Slider(
                enabled = enabled && parallelAvailable,
                value = parallelArchives.toFloat(),
                onValueChange = { onArchiveCountChange(it.roundToInt().coerceIn(1, 4)) },
                valueRange = 1f..4f,
                steps = 2,
            )
        }
        if (packingMode.prefetch) {
            Text("${stringResource(R.string.newlink_native_tar_threads)}: $nativeTarPrefetchThreads")
            Slider(
                enabled = enabled,
                value = nativeTarPrefetchThreads.toFloat(),
                onValueChange = { onPrefetchChange(it.roundToInt().coerceIn(2, 8)) },
                valueRange = 2f..8f,
                steps = 5,
            )
        }
        if (packingMode == NewLinkPackingMode.AB && parallelAvailable) {
            Text(
                stringResource(R.string.newlink_hybrid_readers, parallelArchives * nativeTarPrefetchThreads),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
