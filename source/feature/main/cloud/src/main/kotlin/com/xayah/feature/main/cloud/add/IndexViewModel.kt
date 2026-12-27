package com.xayah.feature.main.cloud.add

import android.content.Context
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.lifecycle.SavedStateHandle
import androidx.navigation.NavHostController
import com.xayah.core.data.repository.CloudRepository
import com.xayah.core.model.CloudType
import com.xayah.core.model.SFTPAuthMode
import com.xayah.core.model.SmbAuthMode
import com.xayah.core.model.SmbVersion
import com.xayah.core.model.database.CloudEntity
import com.xayah.core.model.database.FTPExtra
import com.xayah.core.model.database.HybridXferExtra
import com.xayah.core.model.database.HybridXferNewLinkExtra
import com.xayah.core.model.database.NewLinkPackingMode
import com.xayah.core.model.database.SFTPExtra
import com.xayah.core.model.database.SMBExtra
import com.xayah.core.model.database.WebDAVExtra
import com.xayah.core.network.client.getCloud
import com.xayah.core.ui.material3.SnackbarDuration
import com.xayah.core.ui.material3.SnackbarType
import com.xayah.core.ui.route.MainRoutes
import com.xayah.core.ui.viewmodel.BaseViewModel
import com.xayah.core.ui.viewmodel.IndexUiEffect
import com.xayah.core.ui.viewmodel.UiIntent
import com.xayah.core.ui.viewmodel.UiState
import com.xayah.core.util.GsonUtil
import com.xayah.core.util.decodeURL
import com.xayah.feature.main.cloud.R
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

data class IndexUiState(
    val currentName: String,
    val cloudEntity: CloudEntity?,
    val isProcessing: Boolean,
) : UiState

sealed class IndexUiIntent : UiIntent {
    data object Initialize : IndexUiIntent()

    data class UpdateEntity(
        val name: String,
        val remote: String,
        val type: CloudType,
        val url: String,
        val username: String,
        val password: String,
        val extra: String,
    ) : IndexUiIntent()

    data class CreateAccount(val navController: NavHostController) : IndexUiIntent()

    data object TestConnection : IndexUiIntent()
    data class DeleteAccount(val navController: NavHostController) : IndexUiIntent()
    data class SetRemotePath(val context: Context) : IndexUiIntent()
}

@ExperimentalMaterial3Api
@HiltViewModel
class IndexViewModel @Inject constructor(
    private val cloudRepo: CloudRepository,
    args: SavedStateHandle,
) : BaseViewModel<IndexUiState, IndexUiIntent, IndexUiEffect>(
    IndexUiState(
        currentName = args.get<String>(MainRoutes.ARG_ACCOUNT_NAME)?.decodeURL()?.trim() ?: "",
        cloudEntity = null,
        isProcessing = false,
    )
) {

    suspend fun updateFTPEntity(name: String, remote: String, url: String, username: String, password: String, port: String) {
        val extra = GsonUtil().toJson(FTPExtra(port = port.toIntOrNull() ?: 21))
        emitIntent(
            IndexUiIntent.UpdateEntity(
                name = name,
                type = CloudType.FTP,
                url = url,
                username = username,
                password = password,
                extra = extra,
                remote = remote,
            )
        )
    }

    suspend fun updateSFTPEntity(name: String, remote: String, url: String, username: String, password: String, port: String, mode: SFTPAuthMode, privateKey: String) {
        val extra = GsonUtil().toJson(
            SFTPExtra(
                port = port.toIntOrNull() ?: 22,
                privateKey = privateKey,
                mode = mode,
            )
        )
        emitIntent(
            IndexUiIntent.UpdateEntity(
                name = name,
                type = CloudType.SFTP,
                url = url,
                username = username,
                password = password,
                extra = extra,
                remote = remote,
            )
        )
    }

    suspend fun updateWebDAVEntity(name: String, remote: String, url: String, username: String, password: String, insecure: Boolean) {
        val extra = GsonUtil().toJson(WebDAVExtra(insecure = insecure))
        emitIntent(
            IndexUiIntent.UpdateEntity(
                name = name,
                type = CloudType.WEBDAV,
                url = url,
                username = username,
                password = password,
                extra = extra,
                remote = remote,
            )
        )
    }

    suspend fun updateSMBEntity(name: String, remote: String, url: String, username: String, password: String, share: String, port: String, domain: String, mode: SmbAuthMode) {
        val extra = GsonUtil().toJson(
            SMBExtra(
                share = share,
                port = port.toIntOrNull() ?: 445,
                domain = domain,
                version = listOf(SmbVersion.SMB_2_0_2, SmbVersion.SMB_2_1, SmbVersion.SMB_3_0, SmbVersion.SMB_3_0_2, SmbVersion.SMB_3_1_1),
                mode = mode,
            )
        )
        emitIntent(
            IndexUiIntent.UpdateEntity(
                name = name,
                type = CloudType.SMB,
                url = url,
                username = username,
                password = password,
                extra = extra,
                remote = remote,
            )
        )
    }

    suspend fun updateHybridXferEntity(
        name: String,
        remote: String,
        port: String,
        enabledInterfaces: List<String>,
        maxBufferMb: String,
        chunkSizeMb: Int,
        continuousStream: Boolean,
        usbParallelChannels: Int,
        socketBufferMb: Int,
        localBufferCount: Int,
        inlineCrc32: Boolean,
        autoAdbParallel: Boolean,
        packingMode: NewLinkPackingMode,
        nativeTarPrefetchThreads: Int,
        parallelArchives: Int,
    ) {
        val parsedPort = port.toIntOrNull() ?: 5740
        val parsedMaxBuffer = (maxBufferMb.toIntOrNull() ?: 1024).coerceIn(64, 16384)
        val parsedChunk = chunkSizeMb.coerceIn(16, (parsedMaxBuffer / 2).coerceAtLeast(16))
        val parsedUsb = usbParallelChannels.coerceIn(1, 24)
        val parsedSockBuf = socketBufferMb.coerceIn(1, 16)
        val parsedLocalBuf = localBufferCount.coerceIn(32, 1024)
        val ifaces = enabledInterfaces.ifEmpty { listOf("USB_ADB") }
        val extraObj = HybridXferExtra(
            port = parsedPort,
            enabledInterfaces = ifaces,
            maxBufferMb = parsedMaxBuffer,
            chunkSizeMb = parsedChunk,
            localBufferCount = parsedLocalBuf,
            remoteBufferCount = maxOf(256, parsedLocalBuf).coerceIn(128, 1024),
            continuousStream = continuousStream,
            usbParallelChannels = parsedUsb,
            socketBufferMb = parsedSockBuf,
            inlineCrc32 = inlineCrc32,
            autoAdbParallel = autoAdbParallel,
            packingMode = packingMode,
            nativeTarPrefetchThreads = nativeTarPrefetchThreads.coerceIn(2, 8),
            parallelArchives = parallelArchives.coerceIn(1, 4),
        )
        val modeSummary = if (extraObj.adbAccelerationAvailable()) {
            val lanes = if (extraObj.useAutoAdbParallel()) "自动 1–4 路" else "$parsedUsb 路"
            val mode = if (packingMode == NewLinkPackingMode.AB) "A+B" else packingMode.name
            "ADB $lanes | $mode · 归档×${extraObj.archiveConcurrency()} | RAM ${parsedLocalBuf}MB"
        } else if (continuousStream) {
            "极速连续流 | USB×$parsedUsb | RAM ${parsedLocalBuf}MB | 磁盘上限 ${parsedMaxBuffer}MB"
        } else {
            "分片缓冲 ≤${parsedMaxBuffer}MB/${parsedChunk}MB | USB×$parsedUsb | RAM ${parsedLocalBuf}MB"
        }
        emitIntent(
            IndexUiIntent.UpdateEntity(
                name = name,
                type = CloudType.HYBRID_XFER,
                url = ifaces.joinToString("+") + ":$parsedPort",
                username = modeSummary,
                password = "none",
                extra = GsonUtil().toJson(extraObj),
                remote = remote.ifEmpty { "/DataBackup" },
            )
        )
    }

    suspend fun updateHybridXferNewLinkEntity(
        name: String,
        remote: String,
        port: String,
        ncmParallelChannels: Int,
        includeWifiAggregation: Boolean,
        enabledWifiInterfaces: List<String>,
        wifiParallelChannels: Int,
        fallbackToAdb: Boolean,
        adbFallbackChannels: Int,
        maxBufferMb: String,
        chunkSizeMb: Int,
        continuousStream: Boolean,
        socketBufferMb: Int,
        localBufferCount: Int,
        inlineCrc32: Boolean,
        disableAutoUsbTether: Boolean = false,
        preferRndisOverNcm: Boolean = false,
        disableFastZstd: Boolean = false,
        archiveMode: String = HybridXferNewLinkExtra.ARCHIVE_MODE_FAST_ZSTD,
        packingMode: NewLinkPackingMode = NewLinkPackingMode.B,
        nativeTarPrefetchThreads: Int = 3,
        parallelArchives: Int = 2,
        aggressiveVmGuard: Boolean = false,
    ) {
        val parsedPort = port.toIntOrNull() ?: 5740
        val parsedMaxBuffer = (maxBufferMb.toIntOrNull() ?: 1024).coerceIn(64, 16384)
        val parsedChunk = chunkSizeMb.coerceIn(16, (parsedMaxBuffer / 2).coerceAtLeast(16))
        val parsedNcm = ncmParallelChannels.coerceIn(1, 16)
        val parsedWifi = wifiParallelChannels.coerceIn(1, 8)
        val parsedAdb = adbFallbackChannels.coerceIn(1, 8)
        val parsedSockBuf = socketBufferMb.coerceIn(1, 16)
        val parsedLocalBuf = localBufferCount.coerceIn(32, 1024)
        val extraObj = HybridXferNewLinkExtra(
            port = parsedPort,
            ncmParallelChannels = parsedNcm,
            includeWifiAggregation = includeWifiAggregation,
            enabledWifiInterfaces = enabledWifiInterfaces,
            wifiParallelChannels = parsedWifi,
            fallbackToAdb = fallbackToAdb,
            adbFallbackChannels = parsedAdb,
            maxBufferMb = parsedMaxBuffer,
            chunkSizeMb = parsedChunk,
            localBufferCount = parsedLocalBuf,
            remoteBufferCount = maxOf(256, parsedLocalBuf).coerceIn(128, 1024),
            continuousStream = continuousStream,
            socketBufferMb = parsedSockBuf,
            inlineCrc32 = inlineCrc32,
            disableAutoUsbTether = disableAutoUsbTether,
            preferRndisOverNcm = preferRndisOverNcm,
            disableFastZstd = disableFastZstd,
            archiveMode = archiveMode,
            packingMode = packingMode,
            enableNativeFastTar = packingMode.prefetch,
            nativeTarPrefetchThreads = nativeTarPrefetchThreads.coerceIn(2, 8),
            parallelArchives = parallelArchives.coerceIn(1, 4),
            aggressiveVmGuard = aggressiveVmGuard,
        )
        val summaryParts = buildList {
            add("NCM新链路×$parsedNcm")
            if (!disableAutoUsbTether) add("自动共享")
            if (includeWifiAggregation) add("Wi-Fi叠加")
            when (archiveMode) {
                HybridXferNewLinkExtra.ARCHIVE_MODE_TAR_DIRECT -> add("TAR直通")
                HybridXferNewLinkExtra.ARCHIVE_MODE_FAST_ZSTD -> add("ZSTD极速")
                else -> add("全局压缩")
            }
            add(when (packingMode) {
                NewLinkPackingMode.A -> "A 预读×${extraObj.nativeTarPrefetchThreads}"
                NewLinkPackingMode.B -> "B 分区×${extraObj.archiveConcurrency()}"
                NewLinkPackingMode.AB -> "A+B 分区×${extraObj.archiveConcurrency()} · 每档预读×${extraObj.nativeTarPrefetchThreads}"
            })
            if (fallbackToAdb) add("ADB回退")
            add("RAM ${parsedLocalBuf}MB")
        }
        val hostParts = buildList {
            add("NCM")
            if (includeWifiAggregation) add("WiFi")
            if (fallbackToAdb) add("ADB")
        }
        emitIntent(
            IndexUiIntent.UpdateEntity(
                name = name,
                type = CloudType.HYBRID_XFER_NCM,
                url = hostParts.joinToString("+") + ":$parsedPort",
                username = summaryParts.joinToString(" | "),
                password = "none",
                extra = GsonUtil().toJson(extraObj),
                remote = remote.ifEmpty { "/DataBackup" },
            )
        )
    }

    override suspend fun onEvent(state: IndexUiState, intent: IndexUiIntent) {
        when (intent) {
            is IndexUiIntent.Initialize -> {
                if (uiState.value.currentName.isNotEmpty()) {
                    emitState(state.copy(cloudEntity = cloudRepo.queryByName(uiState.value.currentName)))
                }
            }

            is IndexUiIntent.CreateAccount -> {
                cloudRepo.upsert(state.cloudEntity!!)
                withMainContext {
                    intent.navController.popBackStack()
                    if (state.currentName.isEmpty()) {
                        intent.navController.popBackStack()
                    }
                }
            }

            is IndexUiIntent.UpdateEntity -> {
                emitState(
                    state.copy(
                        cloudEntity = CloudEntity(
                            name = intent.name,
                            type = intent.type,
                            host = intent.url,
                            user = intent.username,
                            pass = intent.password,
                            remote = intent.remote,
                            extra = intent.extra,
                            activated = false,
                        )
                    )
                )
            }

            is IndexUiIntent.TestConnection -> {
                emitState(state.copy(isProcessing = true))
                emitEffect(IndexUiEffect.DismissSnackbar)
                emitEffectOnIO(
                    IndexUiEffect.ShowSnackbar(
                        type = SnackbarType.Loading,
                        message = cloudRepo.getString(R.string.processing),
                        duration = SnackbarDuration.Indefinite,
                    )
                )
                runCatching {
                    val client = state.cloudEntity!!.getCloud()
                    client.testConnection()
                    emitEffect(IndexUiEffect.DismissSnackbar)
                    emitEffectOnIO(IndexUiEffect.ShowSnackbar(type = SnackbarType.Success, message = cloudRepo.getString(R.string.connection_established)))
                }.onFailure {
                    emitEffect(IndexUiEffect.DismissSnackbar)
                    if (it.localizedMessage != null)
                        emitEffectOnIO(IndexUiEffect.ShowSnackbar(type = SnackbarType.Error, message = it.localizedMessage!!, duration = SnackbarDuration.Long))
                }
                emitState(state.copy(isProcessing = false))
            }

            is IndexUiIntent.DeleteAccount -> {
                cloudRepo.delete(cloudRepo.queryByName(uiState.value.currentName)!!)
                withMainContext {
                    intent.navController.popBackStack()
                }
            }

            is IndexUiIntent.SetRemotePath -> {
                emitState(uiState.value.copy(isProcessing = true))
                val context = intent.context
                emitEffect(IndexUiEffect.DismissSnackbar)
                emitEffectOnIO(
                    IndexUiEffect.ShowSnackbar(
                        message = cloudRepo.getString(R.string.processing),
                        duration = SnackbarDuration.Indefinite,
                        type = SnackbarType.Loading,
                    )
                )
                runCatching {
                    val client = uiState.value.cloudEntity!!.getCloud()
                    client.setRemote(
                        context = context,
                        onSet = { remote, extraString ->
                            emitState(uiState.value.copy(cloudEntity = uiState.value.cloudEntity!!.copy(remote = remote, extra = extraString)))
                            emitEffect(IndexUiEffect.DismissSnackbar)
                        }
                    )
                }.onFailure {
                    emitEffect(IndexUiEffect.DismissSnackbar)
                    if (it.localizedMessage != null)
                        emitEffectOnIO(IndexUiEffect.ShowSnackbar(type = SnackbarType.Error, message = it.localizedMessage!!, duration = SnackbarDuration.Long))
                }
                emitState(uiState.value.copy(isProcessing = false))
            }
        }
    }
}
