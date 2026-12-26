package com.xayah.feature.main.cloud.add

import android.content.Intent
import android.os.StatFs
import android.provider.Settings
import androidx.compose.animation.ExperimentalAnimationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.xayah.core.hfx.NetInterfaceDiscoverer
import com.xayah.core.hfx.NewLinkChannelResolver
import com.xayah.core.model.database.HybridXferNewLinkExtra
import com.xayah.core.model.database.NewLinkPackingMode
import com.xayah.core.network.util.getExtraEntity
import com.xayah.core.rootservice.service.RemoteRootService
import com.xayah.core.ui.component.Clickable
import com.xayah.core.ui.component.LocalSlotScope
import com.xayah.core.ui.component.Title
import com.xayah.core.ui.component.confirm
import com.xayah.core.ui.component.paddingHorizontal
import com.xayah.core.ui.theme.ThemedColorSchemeKeyTokens
import com.xayah.core.ui.theme.value
import com.xayah.core.ui.theme.withState
import com.xayah.core.ui.token.SizeTokens
import com.xayah.core.ui.util.LocalNavController
import com.xayah.feature.main.cloud.AccountSetupScaffold
import com.xayah.feature.main.cloud.FileBrowserDialog
import com.xayah.feature.main.cloud.R
import com.xayah.feature.main.cloud.SetupTextField
import kotlin.math.roundToInt

@ExperimentalLayoutApi
@ExperimentalAnimationApi
@ExperimentalMaterial3Api
@Composable
fun PageHybridXferNewLinkSetup() {
    val dialogState = LocalSlotScope.current!!.dialogSlot
    val context = LocalContext.current
    val navController = LocalNavController.current!!
    val viewModel = hiltViewModel<IndexViewModel>()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    var browsing by remember { mutableStateOf(false) }
    if (browsing) FileBrowserDialog { browsing = false }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())

    val savedExtra = uiState.cloudEntity?.getExtraEntity<HybridXferNewLinkExtra>()
    var name by rememberSaveable { mutableStateOf(uiState.currentName.ifEmpty { "PC-HybridXfer-NCM" }) }
    var remote by rememberSaveable(uiState.cloudEntity) { mutableStateOf(uiState.cloudEntity?.remote ?: "/DataBackup") }
    var port by rememberSaveable(uiState.cloudEntity) { mutableStateOf((savedExtra?.port ?: 5740).toString()) }
    var maxBufferMb by rememberSaveable(uiState.cloudEntity) { mutableStateOf((savedExtra?.maxBufferMb ?: 1024).toString()) }

    val availableStorageText = remember {
        runCatching {
            val availBytes = StatFs(context.cacheDir.absolutePath).availableBytes
            val gb = availBytes / (1024.0 * 1024.0 * 1024.0)
            val mb = availBytes / (1024L * 1024L)
            String.format("当前手机剩余存储: %.2f GB (%d MB)", gb, mb)
        }.getOrDefault("")
    }

    var ncmParallelChannels by rememberSaveable(uiState.cloudEntity) {
        mutableIntStateOf((savedExtra?.ncmParallelChannels ?: NewLinkChannelResolver.DEFAULT_NCM_PARALLEL).coerceIn(1, 16))
    }
    var fallbackToAdb by rememberSaveable(uiState.cloudEntity) {
        mutableStateOf(savedExtra?.fallbackToAdb ?: true)
    }
    var adbFallbackChannels by rememberSaveable(uiState.cloudEntity) {
        mutableIntStateOf((savedExtra?.adbFallbackChannels ?: NewLinkChannelResolver.DEFAULT_ADB_FALLBACK_PARALLEL).coerceIn(1, 8))
    }
    var includeWifiAggregation by rememberSaveable(uiState.cloudEntity) {
        mutableStateOf(savedExtra?.includeWifiAggregation ?: true)
    }
    var wifiParallelChannels by rememberSaveable(uiState.cloudEntity) {
        mutableIntStateOf((savedExtra?.wifiParallelChannels ?: NewLinkChannelResolver.DEFAULT_WIFI_PARALLEL).coerceIn(1, 8))
    }

    val chunkOptions = listOf(32, 64, 128)
    var chunkIndex by rememberSaveable(uiState.cloudEntity) {
        val savedChunk = savedExtra?.chunkSizeMb ?: 64
        mutableIntStateOf(chunkOptions.indexOf(savedChunk).takeIf { it >= 0 } ?: 1)
    }
    var continuousStream by rememberSaveable(uiState.cloudEntity) {
        mutableStateOf(savedExtra?.continuousStream ?: true)
    }
    val sockBufOptions = listOf(1, 2, 4, 8)
    var sockBufIndex by rememberSaveable(uiState.cloudEntity) {
        val saved = savedExtra?.socketBufferMb ?: 4
        mutableIntStateOf(sockBufOptions.indexOf(saved).takeIf { it >= 0 } ?: 2)
    }
    val ramBufPresets = listOf(64, 128, 256, 512, 1024)
    var ramBufferMb by rememberSaveable(uiState.cloudEntity) {
        mutableIntStateOf((savedExtra?.localBufferCount ?: 128).coerceIn(32, 1024))
    }
    var inlineCrc32 by rememberSaveable(uiState.cloudEntity) {
        mutableStateOf(savedExtra?.inlineCrc32 ?: true)
    }
    var autoEnableUsbTether by rememberSaveable(uiState.cloudEntity) {
        mutableStateOf(!(savedExtra?.disableAutoUsbTether ?: false))
    }
    var preferNcm by rememberSaveable(uiState.cloudEntity) {
        mutableStateOf(!(savedExtra?.preferRndisOverNcm ?: false))
    }
    val archiveModes = listOf(
        HybridXferNewLinkExtra.ARCHIVE_MODE_TAR_DIRECT,
        HybridXferNewLinkExtra.ARCHIVE_MODE_FAST_ZSTD,
        HybridXferNewLinkExtra.ARCHIVE_MODE_FOLLOW_GLOBAL,
    )
    var archiveModeIndex by rememberSaveable(uiState.cloudEntity) {
        val current = savedExtra?.effectiveArchiveMode() ?: HybridXferNewLinkExtra.ARCHIVE_MODE_FAST_ZSTD
        mutableIntStateOf(archiveModes.indexOf(current).takeIf { it >= 0 } ?: 1)
    }
    var packingMode by rememberSaveable(uiState.cloudEntity) {
        mutableStateOf(savedExtra?.effectivePackingMode() ?: NewLinkPackingMode.B)
    }
    var nativeTarPrefetchThreads by rememberSaveable(uiState.cloudEntity) {
        mutableIntStateOf((savedExtra?.nativeTarPrefetchThreads ?: 3).coerceIn(2, 8))
    }
    var parallelArchives by rememberSaveable(uiState.cloudEntity) {
        mutableIntStateOf((savedExtra?.parallelArchives ?: 2).coerceIn(1, 4))
    }
    var aggressiveVmGuard by rememberSaveable(uiState.cloudEntity) {
        mutableStateOf(savedExtra?.aggressiveVmGuard ?: false)
    }

    var discoveredInterfaces by remember { mutableStateOf(NetInterfaceDiscoverer.discoverAll()) }
    val tetherStatus = remember(discoveredInterfaces) {
        NewLinkChannelResolver.detectUsbTether(discoveredInterfaces)
    }
    val wifiInterfaces = remember(discoveredInterfaces) {
        NewLinkChannelResolver.discoverWifiInterfaces(discoveredInterfaces)
    }
    var selectedWifiInterfaces by remember(uiState.cloudEntity) {
        mutableStateOf(
            savedExtra?.enabledWifiInterfaces?.takeIf { it.isNotEmpty() }?.toSet()
                ?: wifiInterfaces.filter { it.defaultEnabled }.map { it.name }.toSet()
        )
    }

    val allFilled = name.isNotEmpty() &&
        (port.toIntOrNull() ?: 0) in 1..65535 &&
        (maxBufferMb.toIntOrNull() ?: 0) >= 64

    suspend fun syncEntity() {
        viewModel.updateHybridXferNewLinkEntity(
            name = name,
            remote = remote,
            port = port,
            ncmParallelChannels = ncmParallelChannels,
            // An empty configured list means automatic discovery. Preserve an
            // explicit deselection of every visible adapter instead.
            includeWifiAggregation = includeWifiAggregation && (wifiInterfaces.isEmpty() || selectedWifiInterfaces.isNotEmpty()),
            enabledWifiInterfaces = selectedWifiInterfaces.toList(),
            wifiParallelChannels = wifiParallelChannels,
            fallbackToAdb = fallbackToAdb,
            adbFallbackChannels = adbFallbackChannels,
            maxBufferMb = maxBufferMb,
            chunkSizeMb = chunkOptions[chunkIndex],
            continuousStream = continuousStream,
            socketBufferMb = sockBufOptions[sockBufIndex],
            localBufferCount = ramBufferMb,
            inlineCrc32 = inlineCrc32,
            disableAutoUsbTether = !autoEnableUsbTether,
            preferRndisOverNcm = !preferNcm,
            disableFastZstd = archiveModes[archiveModeIndex] != HybridXferNewLinkExtra.ARCHIVE_MODE_FAST_ZSTD,
            archiveMode = archiveModes[archiveModeIndex],
            packingMode = packingMode,
            nativeTarPrefetchThreads = nativeTarPrefetchThreads,
            parallelArchives = parallelArchives,
            aggressiveVmGuard = aggressiveVmGuard,
        )
    }

    LaunchedEffect(null) {
        viewModel.emitIntentOnIO(IndexUiIntent.Initialize)
    }

    AccountSetupScaffold(
        scrollBehavior = scrollBehavior,
        snackbarHostState = viewModel.snackbarHostState,
        title = stringResource(id = R.string.newlink_setup),
        actions = {
            TextButton(
                enabled = allFilled && uiState.isProcessing.not(),
                onClick = {
                    viewModel.launchOnIO {
                        syncEntity()
                        viewModel.emitIntent(IndexUiIntent.TestConnection)
                    }
                }
            ) {
                Text(text = stringResource(id = R.string.test_connection))
            }

            Button(
                enabled = allFilled && remote.isNotEmpty() && uiState.isProcessing.not(),
                onClick = {
                    viewModel.launchOnIO {
                        syncEntity()
                        viewModel.emitIntent(IndexUiIntent.CreateAccount(navController = navController))
                    }
                }
            ) {
                Text(text = stringResource(id = R.string._continue))
            }
        }
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(SizeTokens.Level24)
        ) {
            Text(
                modifier = Modifier.paddingHorizontal(SizeTokens.Level24),
                text = stringResource(id = R.string.newlink_isolation_note),
                style = MaterialTheme.typography.bodySmall,
                color = ThemedColorSchemeKeyTokens.Primary.value,
            )

            Button(
                modifier = Modifier.fillMaxWidth().paddingHorizontal(SizeTokens.Level24),
                enabled = !uiState.isProcessing,
                onClick = { browsing = true },
            ) {
                Text(stringResource(R.string.dbf_title))
            }

            Title(
                enabled = uiState.isProcessing.not(),
                title = stringResource(id = R.string.server),
                verticalArrangement = Arrangement.spacedBy(SizeTokens.Level24)
            ) {
                SetupTextField(
                    modifier = Modifier
                        .fillMaxWidth()
                        .paddingHorizontal(SizeTokens.Level24),
                    enabled = uiState.currentName.isEmpty() && uiState.isProcessing.not(),
                    value = name,
                    leadingIcon = ImageVector.vectorResource(id = R.drawable.ic_rounded_badge),
                    onValueChange = { name = it },
                    label = stringResource(id = R.string.name)
                )

                SetupTextField(
                    modifier = Modifier
                        .fillMaxWidth()
                        .paddingHorizontal(SizeTokens.Level24),
                    enabled = uiState.isProcessing.not(),
                    value = port,
                    leadingIcon = ImageVector.vectorResource(id = R.drawable.ic_rounded_lan),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    onValueChange = { port = it.filter { ch -> ch.isDigit() } },
                    label = stringResource(id = R.string.port)
                )
            }

            Title(
                enabled = uiState.isProcessing.not(),
                title = stringResource(id = R.string.newlink_tether_status),
                verticalArrangement = Arrangement.spacedBy(SizeTokens.Level12)
            ) {
                Text(
                    modifier = Modifier.paddingHorizontal(SizeTokens.Level24),
                    text = if (tetherStatus.active) {
                        stringResource(
                            id = R.string.newlink_tether_active,
                            tetherStatus.interfaces.joinToString(", ") { "${it.name} (${it.ipAddress})" }
                        )
                    } else {
                        stringResource(id = R.string.newlink_tether_missing)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (tetherStatus.active) {
                        ThemedColorSchemeKeyTokens.Primary.value
                    } else {
                        ThemedColorSchemeKeyTokens.Error.value
                    },
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .paddingHorizontal(SizeTokens.Level24),
                    horizontalArrangement = Arrangement.spacedBy(SizeTokens.Level12),
                ) {
                    OutlinedButton(
                        enabled = uiState.isProcessing.not(),
                        onClick = { discoveredInterfaces = NetInterfaceDiscoverer.discoverAll() },
                    ) {
                        Text(text = stringResource(id = R.string.hybridxfer_refresh_channels))
                    }
                    OutlinedButton(
                        enabled = uiState.isProcessing.not(),
                        onClick = {
                            runCatching {
                                val intent = Intent().setClassName(
                                    "com.android.settings",
                                    "com.android.settings.TetherSettings"
                                )
                                context.startActivity(intent)
                            }.onFailure {
                                runCatching {
                                    context.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
                                }
                            }
                        },
                    ) {
                        Text(text = stringResource(id = R.string.newlink_open_tether_settings))
                    }
                }

                if (tetherStatus.active) {
                    OutlinedButton(
                        modifier = Modifier.paddingHorizontal(SizeTokens.Level24),
                        enabled = uiState.isProcessing.not(),
                        onClick = {
                            viewModel.launchOnIO {
                                runCatching { RemoteRootService.current()?.stopUsbHighSpeedTether() }
                                discoveredInterfaces = NetInterfaceDiscoverer.discoverAll()
                            }
                        },
                    ) {
                        Text(text = stringResource(id = R.string.newlink_stop_tether))
                    }
                } else {
                    OutlinedButton(
                        modifier = Modifier.paddingHorizontal(SizeTokens.Level24),
                        enabled = uiState.isProcessing.not(),
                        onClick = {
                            viewModel.launchOnIO {
                                runCatching { RemoteRootService.current()?.ensureUsbHighSpeedTether(preferNcm) }
                                discoveredInterfaces = NetInterfaceDiscoverer.discoverAll()
                            }
                        },
                    ) {
                        Text(text = stringResource(id = R.string.newlink_one_tap_enable))
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .paddingHorizontal(SizeTokens.Level24),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = stringResource(id = R.string.newlink_auto_tether))
                        Text(
                            text = stringResource(id = R.string.newlink_auto_tether_desc),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(
                        enabled = uiState.isProcessing.not(),
                        checked = autoEnableUsbTether,
                        onCheckedChange = { autoEnableUsbTether = it },
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .paddingHorizontal(SizeTokens.Level24),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = stringResource(id = R.string.newlink_prefer_ncm))
                        Text(
                            text = stringResource(id = R.string.newlink_prefer_ncm_desc),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(
                        enabled = uiState.isProcessing.not(),
                        checked = preferNcm,
                        onCheckedChange = { preferNcm = it },
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .paddingHorizontal(SizeTokens.Level24)
                ) {
                    Text(text = "${stringResource(id = R.string.newlink_ncm_parallel)}: $ncmParallelChannels")
                    Text(
                        text = stringResource(id = R.string.newlink_ncm_parallel_desc),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Slider(
                        enabled = uiState.isProcessing.not(),
                        value = ncmParallelChannels.toFloat(),
                        onValueChange = { ncmParallelChannels = it.roundToInt().coerceIn(1, 16) },
                        valueRange = 1f..16f,
                        steps = 14,
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .paddingHorizontal(SizeTokens.Level24),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = stringResource(id = R.string.newlink_fallback_adb))
                        Text(
                            text = stringResource(id = R.string.newlink_fallback_adb_desc),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(
                        enabled = uiState.isProcessing.not(),
                        checked = fallbackToAdb,
                        onCheckedChange = { fallbackToAdb = it },
                    )
                }

                if (fallbackToAdb) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .paddingHorizontal(SizeTokens.Level24)
                    ) {
                        Text(text = "${stringResource(id = R.string.newlink_adb_fallback_parallel)}: $adbFallbackChannels")
                        Slider(
                            enabled = uiState.isProcessing.not(),
                            value = adbFallbackChannels.toFloat(),
                            onValueChange = { adbFallbackChannels = it.roundToInt().coerceIn(1, 8) },
                            valueRange = 1f..8f,
                            steps = 6,
                        )
                    }
                }
            }

            Title(
                enabled = uiState.isProcessing.not(),
                title = stringResource(id = R.string.newlink_wifi_agg),
                verticalArrangement = Arrangement.spacedBy(SizeTokens.Level12)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .paddingHorizontal(SizeTokens.Level24),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = stringResource(id = R.string.newlink_wifi_agg))
                        Text(
                            text = stringResource(id = R.string.newlink_wifi_agg_desc),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(
                        enabled = uiState.isProcessing.not(),
                        checked = includeWifiAggregation,
                        onCheckedChange = { includeWifiAggregation = it },
                    )
                }

                if (includeWifiAggregation) {
                    if (wifiInterfaces.isEmpty()) {
                        Text(
                            modifier = Modifier.paddingHorizontal(SizeTokens.Level24),
                            text = stringResource(id = R.string.newlink_no_wifi_found),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else {
                        wifiInterfaces.forEach { iface ->
                            val checked = selectedWifiInterfaces.contains(iface.name)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .paddingHorizontal(SizeTokens.Level24),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(text = "${iface.name} (${iface.ipAddress})")
                                Checkbox(
                                    enabled = uiState.isProcessing.not(),
                                    checked = checked,
                                    onCheckedChange = { isChecked ->
                                        selectedWifiInterfaces = if (isChecked) {
                                            selectedWifiInterfaces + iface.name
                                        } else {
                                            selectedWifiInterfaces - iface.name
                                        }
                                    }
                                )
                            }
                        }
                    }

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .paddingHorizontal(SizeTokens.Level24)
                    ) {
                        Text(text = "${stringResource(id = R.string.newlink_wifi_parallel)}: $wifiParallelChannels")
                        Slider(
                            enabled = uiState.isProcessing.not(),
                            value = wifiParallelChannels.toFloat(),
                            onValueChange = { wifiParallelChannels = it.roundToInt().coerceIn(1, 8) },
                            valueRange = 1f..8f,
                            steps = 6,
                        )
                    }
                }
            }

            Title(
                enabled = uiState.isProcessing.not(),
                title = stringResource(id = R.string.hybridxfer_perf_settings),
                verticalArrangement = Arrangement.spacedBy(SizeTokens.Level16)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .paddingHorizontal(SizeTokens.Level24),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = stringResource(id = R.string.hybridxfer_continuous_stream))
                        Text(
                            text = stringResource(id = R.string.newlink_confirmed_desc),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(
                        enabled = uiState.isProcessing.not(),
                        checked = continuousStream,
                        onCheckedChange = { continuousStream = it },
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .paddingHorizontal(SizeTokens.Level24),
                    verticalArrangement = Arrangement.spacedBy(SizeTokens.Level8)
                ) {
                    Text(text = stringResource(id = R.string.hybridxfer_socket_buffer_mb))
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        sockBufOptions.forEachIndexed { idx, mb ->
                            SegmentedButton(
                                enabled = uiState.isProcessing.not(),
                                shape = SegmentedButtonDefaults.itemShape(index = idx, count = sockBufOptions.size),
                                onClick = { sockBufIndex = idx },
                                selected = idx == sockBufIndex,
                            ) {
                                Text(text = "${mb} MB")
                            }
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .paddingHorizontal(SizeTokens.Level24),
                    verticalArrangement = Arrangement.spacedBy(SizeTokens.Level8)
                ) {
                    val ramDisplay = if (ramBufferMb >= 1024) "1 GB (1024 MB)" else "$ramBufferMb MB"
                    Text(text = "${stringResource(id = R.string.hybridxfer_ram_buffer_mb)}: $ramDisplay")
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        ramBufPresets.forEachIndexed { idx, mb ->
                            val label = if (mb >= 1024) "1G" else "${mb}M"
                            SegmentedButton(
                                enabled = uiState.isProcessing.not(),
                                shape = SegmentedButtonDefaults.itemShape(index = idx, count = ramBufPresets.size),
                                onClick = { ramBufferMb = mb },
                                selected = ramBufferMb == mb,
                            ) {
                                Text(text = label)
                            }
                        }
                    }
                    Slider(
                        enabled = uiState.isProcessing.not(),
                        value = ramBufferMb.toFloat(),
                        onValueChange = { raw ->
                            val snapped = ((raw / 32f).roundToInt() * 32).coerceIn(32, 1024)
                            ramBufferMb = snapped
                        },
                        valueRange = 32f..1024f,
                        steps = 30,
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .paddingHorizontal(SizeTokens.Level24),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = stringResource(id = R.string.hybridxfer_inline_crc32))
                        Text(
                            text = stringResource(id = R.string.newlink_crc_desc),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(
                        enabled = uiState.isProcessing.not(),
                        checked = inlineCrc32,
                        onCheckedChange = { inlineCrc32 = it },
                    )
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .paddingHorizontal(SizeTokens.Level24),
                    verticalArrangement = Arrangement.spacedBy(SizeTokens.Level8)
                ) {
                    Text(text = stringResource(id = R.string.newlink_archive_mode))
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        val labels = listOf(
                            R.string.newlink_archive_mode_tar,
                            R.string.newlink_archive_mode_fast_zstd,
                            R.string.newlink_archive_mode_global,
                        )
                        labels.forEachIndexed { idx, resId ->
                            SegmentedButton(
                                enabled = uiState.isProcessing.not(),
                                shape = SegmentedButtonDefaults.itemShape(index = idx, count = labels.size),
                                onClick = { archiveModeIndex = idx },
                                selected = archiveModeIndex == idx,
                            ) {
                                Text(text = stringResource(id = resId))
                            }
                        }
                    }
                    val descId = when (archiveModes[archiveModeIndex]) {
                        HybridXferNewLinkExtra.ARCHIVE_MODE_TAR_DIRECT -> R.string.newlink_archive_mode_tar_desc
                        HybridXferNewLinkExtra.ARCHIVE_MODE_FAST_ZSTD -> R.string.newlink_archive_mode_fast_zstd_desc
                        else -> R.string.newlink_archive_mode_global_desc
                    }
                    Text(
                        text = stringResource(id = descId),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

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
                                enabled = !uiState.isProcessing,
                                shape = SegmentedButtonDefaults.itemShape(i, NewLinkPackingMode.entries.size),
                                icon = {},
                                onClick = { packingMode = mode },
                                selected = packingMode == mode,
                            ) { Text(stringResource(label)) }
                        }
                    }
                    val available = continuousStream && inlineCrc32
                    val description = when (packingMode) {
                        NewLinkPackingMode.A -> R.string.newlink_native_fast_tar_desc
                        NewLinkPackingMode.B -> R.string.newlink_parallel_archives_desc
                        NewLinkPackingMode.AB -> R.string.newlink_hybrid_archives_desc
                    }
                    Text(stringResource(description), style = MaterialTheme.typography.bodySmall)
                    if (packingMode.parallel) {
                        if (!available) {
                            Text(stringResource(R.string.newlink_parallel_requires_crc), style = MaterialTheme.typography.bodySmall)
                        }
                        Text("${stringResource(R.string.newlink_archive_count)}: $parallelArchives")
                        Slider(
                            enabled = !uiState.isProcessing && available,
                            value = parallelArchives.toFloat(),
                            onValueChange = { parallelArchives = it.roundToInt().coerceIn(1, 4) },
                            valueRange = 1f..4f,
                            steps = 2,
                        )
                    }
                    if (packingMode.prefetch) {
                        Text("${stringResource(R.string.newlink_native_tar_threads)}: $nativeTarPrefetchThreads")
                        Slider(
                            enabled = !uiState.isProcessing,
                            value = nativeTarPrefetchThreads.toFloat(),
                            onValueChange = { nativeTarPrefetchThreads = it.roundToInt().coerceIn(2, 8) },
                            valueRange = 2f..8f,
                            steps = 5,
                        )
                    }
                    if (packingMode == NewLinkPackingMode.AB && available) {
                        Text(
                            stringResource(R.string.newlink_hybrid_readers, parallelArchives * nativeTarPrefetchThreads),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .paddingHorizontal(SizeTokens.Level24),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = stringResource(id = R.string.newlink_aggressive_vm_guard))
                        Text(
                            text = stringResource(id = R.string.newlink_aggressive_vm_guard_desc),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(
                        enabled = uiState.isProcessing.not(),
                        checked = aggressiveVmGuard,
                        onCheckedChange = { aggressiveVmGuard = it },
                    )
                }
            }

            Title(
                enabled = uiState.isProcessing.not(),
                title = stringResource(id = R.string.hybridxfer_buffer_settings),
                verticalArrangement = Arrangement.spacedBy(SizeTokens.Level12)
            ) {
                if (availableStorageText.isNotEmpty()) {
                    Text(
                        modifier = Modifier.paddingHorizontal(SizeTokens.Level24),
                        text = availableStorageText,
                        style = MaterialTheme.typography.bodySmall,
                        color = ThemedColorSchemeKeyTokens.Primary.value,
                    )
                }
                Text(
                    modifier = Modifier.paddingHorizontal(SizeTokens.Level24),
                    text = stringResource(id = R.string.hybridxfer_max_buffer_desc),
                    style = MaterialTheme.typography.bodySmall,
                )
                SetupTextField(
                    modifier = Modifier
                        .fillMaxWidth()
                        .paddingHorizontal(SizeTokens.Level24),
                    enabled = uiState.isProcessing.not(),
                    value = maxBufferMb,
                    leadingIcon = ImageVector.vectorResource(id = R.drawable.ic_rounded_deployed_code),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    onValueChange = { maxBufferMb = it.filter { ch -> ch.isDigit() } },
                    label = stringResource(id = R.string.hybridxfer_max_buffer_mb)
                )

                if (!continuousStream) {
                    SingleChoiceSegmentedButtonRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .paddingHorizontal(SizeTokens.Level24)
                    ) {
                        chunkOptions.forEachIndexed { idx, mb ->
                            SegmentedButton(
                                enabled = uiState.isProcessing.not(),
                                shape = SegmentedButtonDefaults.itemShape(index = idx, count = chunkOptions.size),
                                onClick = { chunkIndex = idx },
                                selected = idx == chunkIndex,
                            ) {
                                Text(text = "${mb} MB")
                            }
                        }
                    }
                }
            }

            Title(
                enabled = uiState.isProcessing.not(),
                title = stringResource(id = R.string.advanced),
                verticalArrangement = Arrangement.spacedBy(SizeTokens.Level16)
            ) {
                Clickable(
                    enabled = allFilled && uiState.isProcessing.not(),
                    title = stringResource(id = R.string.remote_path),
                    value = remote.ifEmpty { stringResource(id = R.string.not_selected) },
                    desc = stringResource(id = R.string.remote_path_desc),
                ) {
                    viewModel.launchOnIO {
                        syncEntity()
                        viewModel.emitIntent(IndexUiIntent.SetRemotePath(context = context))
                    }
                }

                if (uiState.currentName.isNotEmpty()) {
                    TextButton(
                        modifier = Modifier
                            .paddingHorizontal(SizeTokens.Level24)
                            .fillMaxWidth(),
                        enabled = uiState.isProcessing.not(),
                        onClick = {
                            viewModel.launchOnIO {
                                if (dialogState.confirm(
                                        title = context.getString(R.string.delete_account),
                                        text = context.getString(R.string.delete_account_desc)
                                    )
                                ) {
                                    viewModel.emitIntent(IndexUiIntent.DeleteAccount(navController = navController))
                                }
                            }
                        }
                    ) {
                        Text(
                            text = stringResource(id = R.string.delete_account),
                            color = ThemedColorSchemeKeyTokens.Error.value.withState(uiState.isProcessing.not())
                        )
                    }
                }
            }
        }
    }
}

