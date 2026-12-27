package com.xayah.core.network.client

import android.content.Context
import com.xayah.core.common.util.toPathString
import com.xayah.core.hfx.BufferAllocator
import com.xayah.core.hfx.HFXServerEngine
import com.xayah.core.hfx.HfxLinkProfile
import com.xayah.core.hfx.JvmDirectBufferAllocator
import com.xayah.core.hfx.NetInterfaceDiscoverer
import com.xayah.core.hfx.NewLinkChannelResolver
import com.xayah.core.hfx.UsbDropSample
import com.xayah.core.model.CompressionType
import com.xayah.core.model.database.CloudEntity
import com.xayah.core.model.database.HybridXferExtra
import com.xayah.core.model.database.HybridXferNewLinkExtra
import com.xayah.core.network.R
import com.xayah.core.network.util.getExtraEntity
import com.xayah.core.rootservice.parcelables.PathParcelable
import com.xayah.core.rootservice.service.RemoteRootService
import com.xayah.core.util.GsonUtil
import com.xayah.core.util.LogUtil
import com.xayah.core.util.toPathList
import com.xayah.core.util.withMainContext
import com.xayah.libnative.NativeLib
import com.xayah.libpickyou.PickYouLauncher
import com.xayah.libpickyou.parcelables.DirChildrenParcelable
import com.xayah.libpickyou.parcelables.FileParcelable
import com.xayah.libpickyou.ui.model.PickerType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private class NewLinkBufferAllocator : BufferAllocator {
    private val native = NativeLib.ensureLoaded()
    override fun allocate(size: Int): ByteBuffer? {
        return if (native) {
            NativeLib.allocateLargeBuffer(size)
        } else {
            JvmDirectBufferAllocator.allocate(size)
        }
    }

    override fun free(buffer: ByteBuffer) {
        if (native) {
            NativeLib.freeBuffer(buffer)
        }
    }
}

/** Shared confirmed-stream lifecycle. ADB never enters tether discovery or changes USB mode. */
class HybridXferNewLinkClientImpl private constructor(
    private val entity: CloudEntity,
    private val extra: HybridXferNewLinkExtra,
    private val adb: HybridXferExtra?,
) : StreamingCloudClient {
    constructor(entity: CloudEntity, extra: HybridXferNewLinkExtra) : this(entity, extra, null)

    internal constructor(entity: CloudEntity, adb: HybridXferExtra) : this(
        entity,
        HybridXferNewLinkExtra(
            port = adb.port, maxBufferMb = adb.maxBufferMb, chunkSizeMb = adb.chunkSizeMb,
            localBufferCount = adb.localBufferCount, remoteBufferCount = adb.remoteBufferCount,
            connectTimeoutSec = adb.connectTimeoutSec, socketBufferMb = adb.socketBufferMb,
            continuousStream = adb.continuousStream, inlineCrc32 = adb.inlineCrc32,
            archiveMode = HybridXferNewLinkExtra.ARCHIVE_MODE_FOLLOW_GLOBAL,
            packingMode = adb.effectivePackingMode(), parallelArchives = adb.parallelArchives,
            nativeTarPrefetchThreads = adb.nativeTarPrefetchThreads,
            disableAutoUsbTether = true, includeWifiAggregation = false,
        ),
        adb,
    ) {
        require(adb.adbAccelerationAvailable())
    }

    private val lifecycle = Any()
    @Volatile private var engine: HFXServerEngine? = null
    @Volatile private var disconnectRequested = false
    private var runningStreams = 0
    private val streamRunning get() = runningStreams > 0
    @Volatile private var archivePool: ArchivePool? = null
    private var recoverAtNextArchive = false
    private val guardOwner = AtomicReference<RemoteRootService?>(null)
    private val diagnosticsBusy = AtomicBoolean()
    private val dropCounter = Regex("""(\S+)\(tx_dropped=(\d+)""")
    @Volatile private var sampledDrops: UsbDropSample? = null
    private val pollingDrops = AtomicBoolean()
    private val highOrderCounter = Regex("""order4plus=(\d+)""")
    private val regularBlocks = Regex("""normal32k=(\d+)""")
    private var lastSampleNs: Long? = null

    // A single asynchronous Binder poll serves all archives when SELinux
    // prevents direct sysfs reads. Never block a transport watchdog on root.
    private fun usbSample(): UsbDropSample? {
        val cached = sampledDrops
        val now = System.nanoTime()
        if (cached != null && now - cached.sampledAtNs < 850_000_000L) return cached
        if (!pollingDrops.compareAndSet(false, true)) return cached
        runCatching {
            Dispatchers.IO.asExecutor().execute {
                try {
                    val raw = RemoteRootService.current()?.usbLinkCounters().orEmpty()
                    val counters = dropCounter.findAll(raw).mapNotNull { m ->
                        m.groupValues[2].toLongOrNull()?.let { m.groupValues[1] to it }
                    }.toMap()
                    val higher = highOrderCounter.find(raw)?.groupValues?.get(1)?.toLongOrNull()
                    val blocks = regularBlocks.find(raw)?.groupValues?.get(1)?.toLongOrNull()
                    val underPressure = blocks?.let { it < 128 } ?: (higher != null && higher < 32)
                    sampledDrops = UsbDropSample(now, counters, underPressure)
                } finally {
                    pollingDrops.set(false)
                }
            }
        }.onFailure { pollingDrops.set(false) }
        return cached
    }

    private fun diagnostics(message: String) {
        val sample = message.startsWith("speed=")
        if (sample) {
            if (!diagnosticsBusy.compareAndSet(false, true)) return
            val now = System.nanoTime()
            val last = lastSampleNs
            // The monitor schedules samples five seconds apart. Allow for
            // small variations between the sampling and logging timestamps.
            if (last != null && now - last < 4_800_000_000L) {
                diagnosticsBusy.set(false)
                return
            }
            lastSampleNs = now
        }
        // Never block the stream watchdog on Binder, procfs or persistent logs.
        // Skip a slow sample instead of growing an unbounded diagnostics queue.
        runCatching {
            Dispatchers.IO.asExecutor().execute {
                try {
                    val line = if (sample && adb == null) {
                        val snapshot = runCatching { RemoteRootService.current()?.usbTetherDiagnostics() }.getOrNull()
                        "$message ${snapshot ?: "kernelStats=na"}"
                    } else message
                    runCatching {
                        val tag = if (adb != null) "HFXAdb" else "HFXNewLink"
                        android.util.Log.i(tag, line)
                        LogUtil.log { "${tag}Stats" to line }
                    }
                } finally {
                    if (sample) diagnosticsBusy.set(false)
                }
            }
        }.onFailure { if (sample) diagnosticsBusy.set(false) }
    }

    private fun log(msg: () -> String): String = run {
        val message = msg()
        LogUtil.log { (if (adb != null) "HFXAdb" else "HybridXferNewLinkClientImpl") to message }
        message
    }

    private fun requireEngine(): HFXServerEngine {
        return engine ?: throw IOException("HybridXfer 新链路未连接")
    }

    private fun normalizeVirtualPath(path: String): String {
        val cleaned = path.replace('\\', '/').trim()
        if (cleaned.isEmpty() || cleaned == "/") return "/"
        val noLeading = cleaned.trimStart('/')
        return "/$noLeading"
    }

    override val maxBufferBytes: Long
        get() = extra.maxBufferMb.coerceIn(64, 16384).toLong() * 1024L * 1024L

    override val chunkSizeBytes: Long
        get() = extra.chunkSizeMb.coerceIn(16, 256).toLong() * 1024L * 1024L

    override val continuousStream: Boolean
        get() = extra.continuousStream

    override val inlineCrc32: Boolean
        get() = extra.inlineCrc32

    override val fastZstdMode: Boolean
        get() = extra.effectiveArchiveMode() == HybridXferNewLinkExtra.ARCHIVE_MODE_FAST_ZSTD

    override val archiveCompressionOverride: CompressionType?
        get() = when (extra.effectiveArchiveMode()) {
            HybridXferNewLinkExtra.ARCHIVE_MODE_TAR_DIRECT -> CompressionType.TAR
            HybridXferNewLinkExtra.ARCHIVE_MODE_FAST_ZSTD -> CompressionType.ZSTD
            else -> null
        }

    override val enableNativeFastTar: Boolean
        get() = extra.effectivePackingMode().prefetch

    override val nativeTarPrefetchThreads: Int
        get() = extra.nativeTarPrefetchThreads.coerceIn(2, 8)

    override val archiveConcurrency: Int get() = archivePool?.count ?: 1

    override fun prepareArchiveWorkers(): Int = synchronized(lifecycle) {
        archivePool?.let { return it.count }
        check(!streamRunning && !disconnectRequested)
        val current = requireEngine()
        val singleRepair = extra.continuousStream && extra.inlineCrc32 && current.canRepairUsbWorker()
        val count = current.prepareArchiveWorkers(adb?.archiveConcurrency() ?: extra.archiveConcurrency(), singleRepair)
        if (count > 1 || singleRepair) archivePool = ArchivePool(count)
        log { "Packing mode=${extra.effectivePackingMode()} requested=${extra.parallelArchives} concurrent=$count prefetchPerArchive=${if (enableNativeFastTar) nativeTarPrefetchThreads else 0}" }
        count
    }

    // Slot identity, replay buffers and PC checkpoints stay paired for the
    // lifetime of an archive. Only handshakes share the listening port.
    private inner class ArchivePool(val count: Int) {
        val available = ArrayBlockingQueue<Int>(count).apply { repeat(count) { add(it) } }
        val workers = arrayOfNulls<HFXServerEngine>(count)
        private val blocks = (extra.localBufferCount.coerceIn(32, 1024) - HFXServerEngine.METADATA_BLOCKS) / count

        @Synchronized
        fun open(index: Int, resume: Boolean, active: () -> Unit): HFXServerEngine {
            active()
            val parent = engine
            val size = if (resume) 0 else blocks
            val worker = try {
                requireEngine().openArchiveWorker(index, count, size, active)
            } catch (failure: IOException) {
                active()
                if (parent?.isConnected() == true && failure !is java.io.EOFException &&
                    failure !is java.net.SocketException) throw failure
                // Re-establish the metadata connection once. Other streams
                // reconnect their own slots and keep their original buffers.
                parent?.forceClose()
                engine = null
                openConnection(checkActive = active, metadataOnly = true)
                    .openArchiveWorker(index, count, size, active)
            }
            workers[index] = worker
            return worker
        }

        fun close() = workers.filterNotNull().forEach { runCatching { it.detach() } }
    }

    override fun isTransportConnected(): Boolean = engine?.isConnected() == true

    override fun reconnectTransport() {
        synchronized(lifecycle) { check(!streamRunning) { "Continuous stream owns the transport" } }
        log { "Reconnecting HybridXfer NewLink transport..." }
        runCatching { engine?.forceClose() }
        engine = null
        releaseVmGuardIfActive()
        connect()
    }

    private fun enableVmGuardIfNeeded() {
        if (guardOwner.get() != null) return
        val root = RemoteRootService.current() ?: return
        val ok = runCatching {
            runBlocking { root.setUsbTetherMemoryGuardEx(true, extra.aggressiveVmGuard) }
        }.getOrDefault(false)
        if (ok && !guardOwner.compareAndSet(null, root)) {
            runCatching { runBlocking { root.setUsbTetherMemoryGuardEx(false, false) } }
        }
    }

    private fun releaseVmGuardIfActive() {
        val root = guardOwner.getAndSet(null) ?: return
        val released = runCatching { runBlocking { root.setUsbTetherMemoryGuardEx(false, false) } }.getOrDefault(false)
        if (!released) log { "USB memory guard could not be restored" }
    }

    private fun hasNegotiatedUsbTether(channels: List<String>): Boolean {
        return channels.any { NewLinkChannelResolver.isUsbTetherInterface(it) }
    }

    override fun connect() {
        synchronized(lifecycle) { check(!streamRunning) { "Continuous stream owns the transport" } }
        if (isTransportConnected()) return
        if (engine != null) disconnect()
        synchronized(lifecycle) {
            disconnectRequested = false
            recoverAtNextArchive = false
        }
        try {
            openConnection()
        } catch (e: Throwable) {
            releaseVmGuardIfActive()
            throw e
        }
    }

    private fun openConnection(
        deferBuffers: Boolean = false,
        checkActive: (() -> Unit)? = null,
        metadataOnly: Boolean = false,
    ): HFXServerEngine {
        checkActive?.invoke()
        if (adb != null) return openAdbConnection(adb, deferBuffers, checkActive, metadataOnly)
        var discovered = NetInterfaceDiscoverer.discoverAll()
        var tether = NewLinkChannelResolver.detectUsbTether(discovered)
        if (!tether.active && !extra.disableAutoUsbTether) {
            val preferNcm = !extra.preferRndisOverNcm
            log { "No USB tether active; auto-enabling via Root (preferNcm=$preferNcm)..." }
            val autoRes = runCatching {
                runBlocking {
                    RemoteRootService.current()?.ensureUsbHighSpeedTether(preferNcm) ?: "err:no_root_service"
                }
            }.getOrElse { e -> "err:${e.message ?: e.javaClass.simpleName}" }
            log { "Auto USB tether result: ${autoRes.substringBefore(':')}" }
            checkActive?.invoke()
            discovered = NetInterfaceDiscoverer.discoverAll()
            tether = NewLinkChannelResolver.detectUsbTether(discovered)
        }
        fun channels() = NewLinkChannelResolver.resolveChannels(
            ncmParallelChannels = extra.ncmParallelChannels,
            includeWifiAggregation = extra.includeWifiAggregation,
            enabledWifiInterfaces = extra.enabledWifiInterfaces,
            wifiParallelChannels = extra.wifiParallelChannels,
            fallbackToAdb = extra.fallbackToAdb,
            adbFallbackChannels = extra.adbFallbackChannels,
            discovered = discovered,
        )
        val resolvedInterfaces = channels()
        if (resolvedInterfaces.isEmpty()) {
            throw IOException("未检测到 USB 网络共享网卡 (ncm/rndis/usb)，请在系统设置中开启「USB 网络共享」或启用 ADB 自动回退")
        }
        val localBuf = if (metadataOnly) HFXServerEngine.METADATA_BLOCKS else extra.localBufferCount.coerceIn(32, 1024)
        val remoteBuf = extra.remoteBufferCount.coerceIn(128, 1024)
        val timeoutMs = maxOf(extra.connectTimeoutSec, 45).toLong() * 1000L
        log {
            "Starting HybridXfer NewLink server on port ${extra.port}, " +
                "tether=${tether.interfaces.map { it.name }}, " +
                "autoTether=${!extra.disableAutoUsbTether}, preferNcm=${!extra.preferRndisOverNcm}, " +
                "fastZstd=$fastZstdMode, wifiAgg=${extra.includeWifiAggregation}, " +
                "wifiIfaces=${extra.enabledWifiInterfaces}, " +
                "fallbackAdb=${extra.fallbackToAdb}(${extra.adbFallbackChannels}), " +
                "resolved=${resolvedInterfaces.map { it.name }}, " +
                "continuous=${extra.continuousStream}, sockBuf=${extra.socketBufferMb}MB, " +
                "ramBuf=${localBuf}MB, maxDiskBuf=${extra.maxBufferMb}MB, inlineCrc32=${extra.inlineCrc32}"
        }
        val newEngine = HFXServerEngine(NewLinkBufferAllocator(), HfxLinkProfile.NEW_LINK_NCM)
        try {
            if (tether.active) {
                enableVmGuardIfNeeded()
            }
            checkActive?.invoke()
            newEngine.startAndWaitClient(
                port = extra.port,
                interfaces = resolvedInterfaces,
                localBufferCount = localBuf,
                remoteBufferCount = remoteBuf,
                timeoutMs = timeoutMs,
                socketBufferMb = extra.socketBufferMb.coerceIn(1, 16),
                deferBuffers = deferBuffers,
                checkActive = checkActive,
            )
            checkActive?.invoke()
            var negotiated = newEngine.negotiatedChannels()
            // Mid-stream recovery must keep the first working transport. A
            // gadget mode switch would tear down that just-negotiated session.
            if (!deferBuffers && !metadataOnly && !extra.disableAutoUsbTether &&
                !extra.preferRndisOverNcm &&
                tether.interfaces.any { it.name.lowercase().startsWith("ncm") } &&
                !hasNegotiatedUsbTether(negotiated)
            ) {
                log { "PC did not connect over NCM ($negotiated); auto-switching to USB RNDIS..." }
                newEngine.detach()
                val fallbackRes = runCatching {
                    runBlocking {
                        val root = RemoteRootService.current() ?: return@runBlocking "err:no_root_service"
                        if (!root.stopUsbHighSpeedTether()) return@runBlocking "err:stop_ncm_failed"
                        root.ensureUsbHighSpeedTether(preferNcm = false)
                    }
                }.getOrElse { e -> "err:${e.message ?: e.javaClass.simpleName}" }
                log { "Auto USB RNDIS fallback result: ${fallbackRes.substringBefore(':')}" }
                checkActive?.invoke()
                discovered = NetInterfaceDiscoverer.discoverAll()
                val retryTether = NewLinkChannelResolver.detectUsbTether(discovered)
                if (retryTether.active) {
                    enableVmGuardIfNeeded()
                }
                val retryInterfaces = channels()
                if (retryInterfaces.isEmpty()) {
                    throw IOException("NCM 切换到 RNDIS 后没有可用的数据通道")
                }
                newEngine.startAndWaitClient(
                    port = extra.port,
                    interfaces = retryInterfaces,
                    localBufferCount = localBuf,
                    remoteBufferCount = remoteBuf,
                    timeoutMs = timeoutMs,
                    socketBufferMb = extra.socketBufferMb.coerceIn(1, 16),
                    checkActive = checkActive,
                )
                negotiated = newEngine.negotiatedChannels()
            }
            if (!deferBuffers && !hasNegotiatedUsbTether(negotiated)) releaseVmGuardIfActive()
            log { "HybridXfer NewLink negotiated channels: $negotiated" }
            checkActive?.invoke()
            synchronized(lifecycle) {
                if (disconnectRequested) throw CancellationException("NewLink disconnected")
                engine = newEngine
            }
            return newEngine
        } catch (e: Throwable) {
            // Only the unhanded candidate belongs to this call. During a
            // reconnect the old engine still owns its native replay buffers.
            runCatching { newEngine.forceClose() }
            throw e
        }
    }

    private fun openAdbConnection(
        settings: HybridXferExtra,
        deferBuffers: Boolean,
        checkActive: (() -> Unit)?,
        metadataOnly: Boolean,
    ): HFXServerEngine {
        val auto = settings.useAutoAdbParallel()
        val lanes = if (auto) 4 else settings.usbParallelChannels.coerceIn(1, 24)
        val links = NetInterfaceDiscoverer.resolveEnabled(settings.enabledInterfaces, lanes)
        val candidate = HFXServerEngine(NewLinkBufferAllocator(), HfxLinkProfile.CLASSIC_ADB, auto)
        try {
            candidate.startAndWaitClient(
                port = settings.port, interfaces = links,
                localBufferCount = if (metadataOnly) HFXServerEngine.METADATA_BLOCKS else settings.localBufferCount.coerceIn(32, 1024),
                remoteBufferCount = settings.remoteBufferCount.coerceIn(128, 1024),
                timeoutMs = settings.connectTimeoutSec.coerceAtLeast(5) * 1000L,
                socketBufferMb = settings.socketBufferMb.coerceIn(1, 16),
                deferBuffers = deferBuffers, checkActive = checkActive,
            )
            if ((deferBuffers || metadataOnly) && !candidate.usesConfirmedAdb()) {
                throw IOException("重连的电脑端不支持 ADB 确认流，已阻止不安全的续传")
            }
            checkActive?.invoke()
            log { "ADB port=${settings.port} auto=$auto hfx3=${candidate.usesConfirmedAdb()} channels=${candidate.negotiatedChannels()}" }
            synchronized(lifecycle) {
                if (disconnectRequested) throw CancellationException("ADB disconnected")
                engine = candidate
            }
            return candidate
        } catch (e: Throwable) {
            candidate.forceClose()
            throw e
        }
    }

    override fun disconnect() {
        val current = synchronized(lifecycle) {
            disconnectRequested = true
            recoverAtNextArchive = false
            // The engine's watchdog observes the flag. Let the transfer
            // unwind and relinquish native buffers before closing anything.
            if (streamRunning) return
            (engine to archivePool).also {
                engine = null
                archivePool = null
            }
        }
        log { "Detaching HybridXfer NewLink session." }
        current.second?.close()
        runCatching { current.first?.detach() }
        releaseVmGuardIfActive()
    }

    private fun recoverForNextArchive(checkActive: (() -> Unit)? = null) {
        synchronized(lifecycle) {
            if (!recoverAtNextArchive || disconnectRequested) return
            recoverAtNextArchive = false
        }
        checkActive?.invoke()
        log { "Restoring NewLink for the next archive" }
        try {
            openConnection(checkActive = checkActive)
        } catch (e: Throwable) {
            releaseVmGuardIfActive()
            throw e
        }
    }

    override fun mkdir(dst: String) {
        recoverForNextArchive()
        val vPath = normalizeVirtualPath(dst)
        log { "mkdir: $vPath" }
        if (!requireEngine().mkdir(vPath, "")) {
            throw IOException("Failed to mkdir on PC: $vPath")
        }
    }

    override fun mkdirRecursively(dst: String) {
        mkdir(dst)
    }

    override fun renameTo(src: String, dst: String) {
        val vSrc = normalizeVirtualPath(src)
        val vDst = normalizeVirtualPath(dst)
        log { "renameTo: $vSrc -> $vDst" }
        if (!requireEngine().rename(vSrc, vDst)) {
            throw IOException("Failed to rename on PC: $vSrc -> $vDst")
        }
    }

    override fun upload(src: String, dst: String, onUploading: (read: Long, total: Long) -> Unit) {
        recoverForNextArchive()
        val srcFile = File(src)
        val vDstDir = normalizeVirtualPath(dst)
        log { "upload: $src -> $vDstDir" }
        requireEngine().uploadFile(
            localFile = srcFile,
            remoteVirtualDir = vDstDir,
            onProgress = onUploading,
        )
    }

    override fun download(src: String, dst: String, onDownloading: (written: Long, total: Long) -> Unit) {
        val vSrc = normalizeVirtualPath(src)
        val dstDir = File(dst)
        log { "download: $vSrc -> $dst" }
        requireEngine().downloadFile(
            remoteVirtualFile = vSrc,
            localDstDir = dstDir,
            onProgress = onDownloading,
        )
    }

    override fun deleteFile(src: String) {
        val vSrc = normalizeVirtualPath(src)
        log { "deleteFile: $vSrc" }
        requireEngine().delete(vSrc)
    }

    override fun removeDirectory(src: String) {
        deleteFile(src)
    }

    override fun clearEmptyDirectoriesRecursively(src: String) {
        // Optional cleanup
    }

    override fun deleteRecursively(src: String) {
        deleteFile(src)
    }

    override fun listFiles(src: String): DirChildrenParcelable {
        val vSrc = normalizeVirtualPath(src)
        val files = mutableListOf<FileParcelable>()
        val directories = mutableListOf<FileParcelable>()
        val list = requireEngine().listFiles(vSrc)
        for (item in list) {
            val fp = FileParcelable(item.name, item.lastModified())
            if (item.isDirectory) {
                directories.add(fp)
            } else {
                files.add(fp)
            }
        }
        files.sortBy { it.name }
        directories.sortBy { it.name }
        return DirChildrenParcelable(files = files, directories = directories)
    }

    override fun walkFileTree(src: String): List<PathParcelable> {
        val vSrc = normalizeVirtualPath(src)
        val result = mutableListOf<PathParcelable>()
        val stat = requireEngine().stat(vSrc)
        if (!stat.exists) return result
        if (!stat.isDirectory) {
            result.add(PathParcelable(vSrc))
            return result
        }
        val children = listFiles(vSrc)
        val base = if (vSrc == "/") "" else vSrc
        for (f in children.files) {
            result.add(PathParcelable("$base/${f.name}"))
        }
        for (d in children.directories) {
            result.addAll(walkFileTree("$base/${d.name}"))
        }
        return result
    }

    override fun exists(src: String): Boolean {
        val vSrc = normalizeVirtualPath(src)
        return requireEngine().stat(vSrc).exists
    }

    override fun size(src: String): Long {
        val vSrc = normalizeVirtualPath(src)
        val stat = requireEngine().stat(vSrc)
        if (!stat.exists) return 0L
        if (!stat.isDirectory) return stat.size
        var total = 0L
        val children = listFiles(vSrc)
        val base = if (vSrc == "/") "" else vSrc
        for (f in children.files) {
            total += requireEngine().stat("$base/${f.name}").size
        }
        for (d in children.directories) {
            total += size("$base/${d.name}")
        }
        return total
    }

    override suspend fun testConnection() {
        connect()
        try {
            exists("/")
        } finally {
            disconnect()
        }
    }

    private fun handleOriginalPath(path: String): String {
        val pathSplit = path.toPathList().toMutableList()
        pathSplit.removeFirstOrNull()
        val res = pathSplit.toPathString()
        return if (res.isEmpty()) "/" else res
    }

    override suspend fun setRemote(context: Context, onSet: suspend (remote: String, extra: String) -> Unit) {
        // Never serialize the internal session options into a Classic account.
        val currentExtra = adb ?: entity.getExtraEntity<HybridXferNewLinkExtra>() ?: extra
        connect()
        try {
            val prefix = "${context.getString(R.string.cloud)}:"
            val pickYou = PickYouLauncher(
                checkPermission = false,
                traverseBackend = { listFiles(it.replaceFirst(prefix, "").ifEmpty { "/" }) },
                mkdirsBackend = { parent, child ->
                    runCatching { mkdirRecursively(handleOriginalPath("$parent/$child")) }.isSuccess
                },
                title = context.getString(R.string.select_target_directory),
                pickerType = PickerType.DIRECTORY,
                rootPathList = listOf(prefix),
                defaultPathList = listOf(prefix),
            )
            withMainContext {
                val pathString = pickYou.awaitLaunch(context)
                onSet(handleOriginalPath(pathString), GsonUtil().toJson(currentExtra))
            }
        } finally {
            disconnect()
        }
    }

    override fun streamBegin(streamId: String, targetVirtualPath: String, lastModified: Long) {
        requireEngine().streamBegin(streamId, normalizeVirtualPath(targetVirtualPath), lastModified)
    }

    override fun streamResume(streamId: String, targetVirtualPath: String, lastModified: Long): Long {
        return requireEngine().streamResume(streamId, normalizeVirtualPath(targetVirtualPath), lastModified)
    }

    override fun streamAppendChunk(
        streamId: String,
        chunkFilePath: String,
        chunkOffset: Long,
        chunkCrc32: Long,
        onProgress: (sent: Long, total: Long) -> Unit,
        onSpeedBytesPerSec: (Long) -> Unit,
    ) {
        requireEngine().streamAppendChunk(
            streamId = streamId,
            chunkFile = File(chunkFilePath),
            chunkOffset = chunkOffset,
            chunkCrc32 = chunkCrc32,
            onProgress = onProgress,
            onSpeed = { list ->
                val sum = list.sumOf { it.uploadTraffic }
                onSpeedBytesPerSec(sum)
            },
        )
    }

    override fun streamCommit(streamId: String, expectedTotalSize: Long) {
        requireEngine().streamCommit(streamId, expectedTotalSize)
    }

    override fun streamAbort(streamId: String) {
        engine?.streamAbort(streamId)
    }

    override fun streamContinuous(
        inputStream: InputStream,
        targetVirtualPath: String,
        lastModified: Long,
        validatePackResult: () -> Pair<Boolean, String>,
        onProgress: (uploadedBytes: Long, speedBytesPerSec: Long) -> Unit,
    ): Long = streamContinuous(inputStream, targetVirtualPath, lastModified, validatePackResult, {}, onProgress)

    override fun streamContinuous(
        inputStream: InputStream,
        targetVirtualPath: String,
        lastModified: Long,
        validatePackResult: () -> Pair<Boolean, String>,
        checkActive: () -> Unit,
        onProgress: (uploadedBytes: Long, speedBytesPerSec: Long) -> Unit,
    ): Long {
        val active: () -> Unit = {
            checkActive()
            if (disconnectRequested) throw CancellationException("NewLink disconnected")
        }
        active()
        val pool = synchronized(lifecycle) {
            active()
            archivePool?.also { runningStreams++ }
        }
        if (pool != null) {
            val slot = pool.available.poll()
            try {
                checkNotNull(slot) { "Archive concurrency exceeded" }
                val worker = pool.workers[slot]?.takeIf { it.isConnected() }
                    ?: pool.open(slot, resume = false, active)
                return worker.streamContinuousFromInputStream(
                    inputStream, normalizeVirtualPath(targetVirtualPath), lastModified, true,
                    validatePackResult, onProgress,
                    onDiagnostics = { diagnostics("$it slot=${slot + 1}") },
                    reconnect = { pool.open(slot, resume = true, active) },
                    checkActive = active,
                    usbDrops = if (adb == null) ::usbSample else null,
                )
            } finally {
                if (slot != null) {
                    pool.workers[slot]?.takeUnless { it.isConnected() }?.forceClose()
                    pool.available.add(slot)
                }
                val closing = synchronized(lifecycle) {
                    runningStreams--
                    disconnectRequested && !streamRunning
                }
                if (closing) disconnect()
            }
        }
        recoverForNextArchive(active)
        val initial = synchronized(lifecycle) {
            active()
            check(!streamRunning) { "Continuous stream already running" }
            requireEngine().also { runningStreams++ }
        }
        try {
            return initial.streamContinuousFromInputStream(
                inputStream = inputStream,
                targetVirtualPath = normalizeVirtualPath(targetVirtualPath),
                lastModified = lastModified,
                verifyInlineCrc32 = extra.inlineCrc32,
                validatePackResult = validatePackResult,
                onProgress = onProgress,
                onDiagnostics = ::diagnostics,
                reconnect = {
                    // The engine owns the previous connection until its workers
                    // and replay pool have been handed off. Never detach it here.
                    synchronized(lifecycle) { engine = null }
                    active()
                    openConnection(deferBuffers = true, checkActive = active)
                },
                checkActive = active,
                usbDrops = if (adb == null) ::usbSample else null,
            )
        } finally {
            // All engine-owned stream work has finished or failed. The next
            // archive may open a fresh transport but cannot retry this input.
            val current = engine
            val connected = current?.isConnected() == true
            if (!connected) runCatching { current?.forceClose() }
            if (!connected || (current !== initial && !hasNegotiatedUsbTether(current!!.negotiatedChannels()))) {
                releaseVmGuardIfActive()
            }
            val closing = synchronized(lifecycle) {
                runningStreams--
                if (!connected) {
                    engine = null
                    recoverAtNextArchive = !disconnectRequested
                }
                disconnectRequested
            }
            if (closing) disconnect()
        }
    }
}

