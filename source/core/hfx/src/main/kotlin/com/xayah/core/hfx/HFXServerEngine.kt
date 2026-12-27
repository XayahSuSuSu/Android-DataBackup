package com.xayah.core.hfx

import top.weixiansen574.hybridfilexfer.core.ContinuousStreamBlock
import top.weixiansen574.hybridfilexfer.core.ControllerIdentifiers
import top.weixiansen574.hybridfilexfer.core.FileBlock
import top.weixiansen574.hybridfilexfer.core.HFXService
import top.weixiansen574.hybridfilexfer.core.ReadFileCall
import top.weixiansen574.hybridfilexfer.core.SpeedMonitorThread
import top.weixiansen574.hybridfilexfer.core.TransferConnection
import top.weixiansen574.hybridfilexfer.core.TransferIdentifiers
import top.weixiansen574.hybridfilexfer.core.WriteFileCall
import top.weixiansen574.hybridfilexfer.core.bean.Directory
import top.weixiansen574.hybridfilexfer.core.bean.RemoteFile
import top.weixiansen574.hybridfilexfer.core.bean.ServerNetInterface
import top.weixiansen574.hybridfilexfer.core.bean.TrafficInfo
import top.weixiansen574.hybridfilexfer.core.callback.TransferFileCallback
import top.weixiansen574.nio.DataByteChannel
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.util.Timer
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.CRC32
import kotlin.concurrent.withLock
import kotlin.concurrent.schedule

// V401 peers which predate selective linking treat this as an opaque interface
// name and echo it back. A supporting receiver can decline individual links.
internal const val SKIP_INTERFACE = "#HFX-SKIP1"

internal class StreamBlockReader(private val input: InputStream) {
    private val channel = (input as? FileInputStream)?.channel
    private val scratch = if (channel == null) ByteArray(256 * 1024) else null

    /** Fill a whole transfer block unless EOF or cancellation intervenes. */
    fun fill(buffer: ByteBuffer, cancelled: AtomicBoolean): Int {
        buffer.clear()
        while (buffer.hasRemaining() && !cancelled.get()) {
            val n = if (channel != null) {
                channel.read(buffer)
            } else {
                val bytes = checkNotNull(scratch)
                val count = input.read(bytes, 0, minOf(bytes.size, buffer.remaining()))
                if (count > 0) buffer.put(bytes, 0, count)
                count
            }
            if (n < 0) break
            if (n == 0) throw IOException("归档输入流没有返回数据")
        }
        return buffer.position()
    }
}

data class RemoteStat(
    val exists: Boolean,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long,
)

enum class HfxLinkProfile {
    CLASSIC,
    /** Opt-in for pure USB ADB. Old receivers still get the original op 25. */
    CLASSIC_ADB,
    NEW_LINK_NCM,
}

class HFXServerEngine @JvmOverloads constructor(
    private val bufferAllocator: BufferAllocator = JvmDirectBufferAllocator,
    private val linkProfile: HfxLinkProfile = HfxLinkProfile.CLASSIC,
    private val adaptiveAdb: Boolean = false,
) : HFXService() {

    private val controlLock = ReentrantLock()
    private var allAllocatedBuffers = mutableListOf<ByteBuffer>()
    private var poolOwner = bufferAllocator
    private var serverSocketChannel: ServerSocketChannel? = null
    private class DataSocket(val channel: SocketChannel, var sendBuffer: Int)
    private val dataSockets = mutableListOf<DataSocket>()
    private var negotiatedCounts: Map<String, Int> = emptyMap()
    private var supportsConfirmedStream = false
    private var supportsLaneIsolation = false
    private var parallelPort: Int? = null
    private var usbLinks = UsbLinks()
    private var flexibleUsb = false
    private var supportsRepair = false
    private var replaceLane: ((Int, () -> Unit) -> SocketChannel)? = null
    private var usbLaneBudget = 0
    private var negotiatedWindowCap = 128
    private var configuredSocketBufferBytes: Int = 4 * 1024 * 1024
    // Only set under controlLock for the duration of one restore request.
    private var restoreDirectory: File? = null

    @Volatile
    private var connected: Boolean = false

    fun isConnected(): Boolean = connected && ctChannel?.isOpen == true
    fun usesConfirmedAdb(): Boolean = isConnected() && linkProfile == HfxLinkProfile.CLASSIC_ADB && supportsLaneIsolation
    internal fun supportsLiveRepair(): Boolean = replaceLane != null

    fun negotiatedChannels(): List<String> = controlLock.withLock {
        connections?.map { it.iName }.orEmpty()
    }

    @JvmOverloads
    fun startAndWaitClient(
        port: Int = 5740,
        interfaces: List<ServerNetInterface>,
        localBufferCount: Int = 64,
        remoteBufferCount: Int = 128,
        timeoutMs: Long = 30_000L,
        socketBufferMb: Int = 4,
        deferBuffers: Boolean = false,
        checkActive: (() -> Unit)? = null,
    ) = controlLock.withLock {
        forceCloseLocked()
        if (interfaces.isEmpty()) {
            throw IOException("至少需要启用一条传输通道（如 USB_ADB 或 Wi-Fi）")
        }

        require(localBufferCount > 0) { "传输缓冲池不能为空" }
        val handshakeTimer = Timer("HFX_handshake", true)
        try {
            val ssc = ServerSocketChannel.open()
            serverSocketChannel = ssc
            ssc.setOption(StandardSocketOptions.SO_REUSEADDR, true)
            ssc.bind(InetSocketAddress(port))
            val waitingControl = java.util.concurrent.atomic.AtomicReference<DataByteChannel?>()
            if (checkActive != null) handshakeTimer.schedule(250L, 250L) {
                try {
                    checkActive()
                } catch (_: Throwable) {
                    runCatching { ssc.close() }
                    runCatching { waitingControl.get()?.close() }
                    cancel()
                }
            }
            val deadline = System.nanoTime() + timeoutMs * 1_000_000L
            while (true) {
                checkActive?.invoke()
                val remaining = (deadline - System.nanoTime()) / 1_000_000L
                if (remaining <= 0) {
                    throw IOException("等待电脑接收端连接超时（${timeoutMs / 1000}秒），请确认电脑已启动 DataBackup.exe 并连接数据线/同一 Wi-Fi")
                }
                val ctrlSocket = acceptWithTimeout(ssc, remaining, checkActive)
                    ?: throw IOException("等待电脑接收端连接超时（${timeoutMs / 1000}秒），请确认电脑已启动 DataBackup.exe 并连接数据线/同一 Wi-Fi")

                val ct = DataByteChannel(ctrlSocket)
                ctChannel = ct
                waitingControl.set(ct)
                checkActive?.invoke()
                // SocketChannel reads ignore Socket.soTimeout. A stalled control
                // peer must not pin the listener and the native pool indefinitely.
                val timeout = handshakeTimer.schedule(((deadline - System.nanoTime()) / 1_000_000L).coerceAtLeast(1)) {
                    runCatching { ctrlSocket.close() }
                }

                val headerBytes = ByteArray(4)
                try {
                    ct.readFully(headerBytes)
                } catch (_: IOException) {
                    timeout.cancel()
                    runCatching { ct.close() }
                    continue
                }
                if (String(headerBytes, StandardCharsets.UTF_8) != CLIENT_HEADER) {
                    timeout.cancel()
                    runCatching { ct.write("protocol error\n".toByteArray(StandardCharsets.UTF_8)) }
                    runCatching { ct.close() }
                    continue
                }

                val clientVer = ct.readInt()
                if (clientVer != VERSION_CODE) {
                    ct.writeBoolean(false)
                    ct.writeInt(VERSION_CODE)
                    runCatching { ct.close() }
                    throw IOException("协议版本不一致：手机端 V$VERSION_CODE，电脑端 V$clientVer，请更新电脑端 DataBackup.exe")
                }
                ct.writeBoolean(true)

                // 下发网卡列表（始终使用 #HFX-SKIP1，确保新手机 + 旧电脑稳定协商到 HFX2）
                ct.writeInt(interfaces.size)
                for ((index, ni) in interfaces.withIndex()) {
                    ct.writeUTF(if (index == 0) ni.name + SKIP_INTERFACE else ni.name)
                    val addr = ni.address.address
                    ct.writeByte(addr.size)
                    ct.write(addr)
                    val bind = ni.clientBindAddress?.address
                    if (bind == null) {
                        ct.writeByte(0)
                    } else {
                        ct.writeByte(bind.size)
                        ct.write(bind)
                    }
                }

                // 逐条建数据通道
                val conns = ArrayList<TransferConnection>(interfaces.size)
                connections = conns
                configuredSocketBufferBytes = socketBufferMb.coerceIn(1, 16) * 1024 * 1024
                val offeredGroups = interfaces.groupingBy { channelLinkGroup(it.name) }.eachCount()
                var allChannelsOk = true
                for (i in interfaces.indices) {
                    val ok = ct.readBoolean()
                    val name = ct.readUTF()
                    if (!ok) {
                        if (name == SKIP_INTERFACE && (conns.isNotEmpty() || i < interfaces.lastIndex)) {
                            ct.writeBoolean(true)
                            continue
                        }
                        runCatching { ct.writeBoolean(false) }
                        allChannelsOk = false
                        break
                    }
                    val dc = acceptWithTimeout(ssc, minOf(15_000L, (deadline - System.nanoTime()) / 1_000_000L), checkActive)
                        ?: throw IOException("数据通道 [$name] 建链超时")
                    val cleanName = name.removeSuffix(SKIP_INTERFACE)
                    val group = channelLinkGroup(cleanName)
                    val initialSndBuf = tuneDataSocket(dc, group, socketBufferMb, offeredGroups[group] ?: 1)
                    dataSockets.add(DataSocket(dc, initialSndBuf))
                    conns.add(TransferConnection(cleanName, DataByteChannel(dc)))
                    ct.writeBoolean(true)
                }
                if (!allChannelsOk) {
                    timeout.cancel()
                    closeSocketsOnlyLocked()
                    continue
                }

                // 缓冲池协商
                ct.writeInt(remoteBufferCount)
                if (!ct.readBoolean()) {
                    throw IOException("电脑端内存不足，无法分配 ${remoteBufferCount}MB 接收缓冲")
                }
                for (i in 0 until (if (deferBuffers) 0 else localBufferCount)) {
                    val buf = bufferAllocator.allocate(FileBlock.BLOCK_SIZE)
                    if (buf == null) {
                        ct.writeBoolean(false)
                        throw IOException("手机端内存不足，仅分配了 $i/$localBufferCount MB 传输缓冲")
                    }
                    allAllocatedBuffers.add(buf)
                    buffers.add(buf)
                }
                ct.writeBoolean(true)

                // 读取对端能力字与根路径标签（旧电脑返回 "/"，新电脑在 HFX2 基础上返回 "/#HFX3"）
                val capWord = ct.readInt()
                val rootTag = ct.readUTF()
                negotiatedCounts = conns.groupingBy { channelLinkGroup(it.iName) }.eachCount()
                val caps = rootTag.split('#').drop(1).toSet()
                val confirmed = capWord == 0x48465832 || capWord == 0x48465833
                val adbPeer = linkProfile == HfxLinkProfile.CLASSIC_ADB && "ADB1" in caps &&
                    offeredGroups.keys.singleOrNull() == NetInterfaceDiscoverer.USB_ADB_NAME &&
                    negotiatedCounts.keys.singleOrNull() == NetInterfaceDiscoverer.USB_ADB_NAME
                supportsLaneIsolation = confirmed && (linkProfile == HfxLinkProfile.NEW_LINK_NCM || adbPeer) &&
                    (capWord == 0x48465833 || "HFX3" in caps)
                supportsConfirmedStream = supportsLaneIsolation || (linkProfile == HfxLinkProfile.NEW_LINK_NCM && confirmed)
                negotiatedWindowCap = if (supportsLaneIsolation) 192 else 128
                parallelPort = port.takeIf { supportsLaneIsolation && "PAR1" in caps }
                flexibleUsb = parallelPort != null && "FLEX1" in caps &&
                    (adbPeer || negotiatedCounts.keys.singleOrNull()?.let(NewLinkChannelResolver::isUsbTetherInterface) == true)
                supportsRepair = flexibleUsb && "REPAIR1" in caps
                waitingControl.set(null)
                checkActive?.invoke()
                if (!timeout.cancel()) throw IOException("电脑接收端握手超时")

                // 握手完成后关闭监听 Socket，释放端口占用
                runCatching { ssc.close() }
                serverSocketChannel = null
                connected = true
                return@withLock
            }
        } catch (e: Throwable) {
            forceCloseLocked()
            checkActive?.invoke()
            throw e
        } finally {
            handshakeTimer.cancel()
        }
    }

    private fun acceptWithTimeout(ssc: ServerSocketChannel, timeoutMs: Long, checkActive: (() -> Unit)?): SocketChannel? {
        ssc.configureBlocking(false)
        Selector.open().use { selector ->
            ssc.register(selector, SelectionKey.OP_ACCEPT)
            val end = System.nanoTime() + timeoutMs * 1_000_000L
            while (ssc.isOpen) {
                checkActive?.invoke()
                val left = (end - System.nanoTime()) / 1_000_000L
                if (left <= 0) return null
                if (selector.select(if (checkActive == null) left else minOf(left, 250L)) <= 0) continue
                selector.selectedKeys().clear()
                val client = ssc.accept() ?: continue
                client.configureBlocking(true)
                return client
            }
            return null
        }
    }

    /** Keep a small metadata pool. Archive workers split the remaining RAM. */
    fun canRepairUsbWorker(): Boolean = controlLock.withLock { supportsRepair && dataSockets.size >= 2 }

    fun prepareArchiveWorkers(requested: Int, singleRepair: Boolean = false): Int = controlLock.withLock {
        ensureConnected()
        if (parallelPort == null) return@withLock 1
        val count = minOf(requested, 4, dataSockets.size, (allAllocatedBuffers.size - METADATA_BLOCKS) / 8)
        if (count < 2 && !(count == 1 && singleRepair && canRepairUsbWorker())) return@withLock 1
        check(buffers.size == allAllocatedBuffers.size)
        buffers.clear()
        while (allAllocatedBuffers.size > METADATA_BLOCKS) {
            poolOwner.free(allAllocatedBuffers.removeAt(allAllocatedBuffers.lastIndex))
        }
        buffers.addAll(allAllocatedBuffers)
        count
    }

    // The metadata socket serializes repair handshakes with opening workers.
    // No file data or checkpoint changes hands here.
    private fun repairUsbLane(slot: Int, lane: Int, checkActive: () -> Unit): SocketChannel {
        if (!controlLock.tryLock(1500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
            throw IOException("补建通道等待超时")
        }
        try {
            checkActive()
            val ct = ctChannel ?: throw IOException("主连接已关闭")
            val port = parallelPort ?: throw IOException("并发通道已关闭")
            val nonce = UUID.randomUUID()
            ServerSocketChannel.open().use { listener ->
                listener.setOption(StandardSocketOptions.SO_REUSEADDR, true)
                listener.bind(InetSocketAddress(port))
                val timer = Timer("HFX_repair", true)
                val timeout = timer.schedule(2600L) { runCatching { ct.close() } }
                try {
                    ct.writeShort(30)
                    ct.writeByte(slot)
                    ct.writeByte(lane)
                    ct.writeLong(nonce.mostSignificantBits)
                    ct.writeLong(nonce.leastSignificantBits)
                    if (!ct.readBoolean()) throw IOException("电脑拒绝补建通道")
                } finally {
                    timeout.cancel()
                    timer.cancel()
                }
                val socket = acceptWithTimeout(listener, 750L, checkActive) ?: throw IOException("补建连接超时")
                try {
                    socket.socket().soTimeout = 1000
                    val header = DataInputStream(socket.socket().getInputStream())
                    if (UUID(header.readLong(), header.readLong()) != nonce) throw IOException("补建连接标识不匹配")
                    socket.socket().soTimeout = 0
                    tuneDataSocket(socket, channelLinkGroup(connections!![lane].iName), 1, 6)
                    return socket
                } catch (e: Throwable) {
                    socket.close()
                    throw e
                }
            }
        } finally {
            controlLock.unlock()
        }
    }

    // PAR1 uses the original port (including adb forward). The per-open nonce
    // and lane tags disambiguate late arrivals and out-of-order IP connections.
    fun openArchiveWorker(
        index: Int,
        count: Int,
        blocks: Int,
        checkActive: () -> Unit,
    ): HFXServerEngine = controlLock.withLock {
        ensureConnected()
        val port = parallelPort ?: throw IOException("接收端不支持并发归档")
        require((count in 2..4 || (count == 1 && supportsRepair)) && index in 0 until count && (blocks == 0 || blocks >= 8))
        if (dataSockets.size < count) throw IOException("重连后的通道数不足")
        // A FLEX1 worker has standby sockets on the same approved USB link.
        // Mixed links and PAR1-only receivers retain their exact original mapping.
        val lanes = if (flexibleUsb) (0 until minOf(maxOf(8, (dataSockets.size + count - 1) / count), dataSockets.size)).toList()
            else (index until dataSockets.size step count).toList()
        val worker = HFXServerEngine(bufferAllocator, linkProfile, adaptiveAdb)
        worker.usbLinks = usbLinks
        if (flexibleUsb) worker.usbLaneBudget = dataSockets.size
        if (supportsRepair) worker.replaceLane = { lane, active -> repairUsbLane(index, lane, active) }
        val token = UUID.randomUUID()
        val ct = ctChannel!!
        val accepted = mutableMapOf<Int, SocketChannel>()
        val timer = Timer("HFX_archive_open", true)
        try {
            checkActive()
            ServerSocketChannel.open().use { listener ->
                listener.setOption(StandardSocketOptions.SO_REUSEADDR, true)
                listener.bind(InetSocketAddress(port), 40)
                val deadline = System.nanoTime() + 15_000_000_000L
                val guard = timer.schedule(250L, 250L) {
                    if (System.nanoTime() >= deadline || runCatching(checkActive).isFailure) {
                        runCatching { ct.close() }
                        runCatching { listener.close() }
                        cancel()
                    }
                }
                ct.writeShort(if (flexibleUsb) 29 else 28)
                ct.writeByte(index)
                ct.writeByte(count)
                ct.writeLong(token.mostSignificantBits)
                ct.writeLong(token.leastSignificantBits)
                if (!ct.readBoolean()) throw IOException("并发连接失败: ${ct.readUTF()}")
                while (accepted.size <= lanes.size) {
                    val remaining = (deadline - System.nanoTime()) / 1_000_000L
                    val socket = acceptWithTimeout(listener, remaining, checkActive)
                        ?: throw IOException("并发连接超时")
                    try {
                        socket.socket().soTimeout = 3000
                        val header = DataInputStream(socket.socket().getInputStream())
                        val nonce = UUID(header.readLong(), header.readLong())
                        val lane = header.readUnsignedByte() - 1
                        if (nonce != token || (lane != -1 && lane !in lanes) || lane in accepted) {
                            throw IOException("并发通道标识不匹配")
                        }
                        socket.socket().soTimeout = 0
                        socket.setOption(StandardSocketOptions.TCP_NODELAY, true)
                        accepted[lane] = socket
                    } catch (e: Throwable) {
                        socket.close()
                        throw e
                    }
                }
                guard.cancel()
            }
            checkActive()
            worker.ctChannel = DataByteChannel(accepted.getValue(-1))
            worker.connections = lanes.map { lane ->
                val socket = accepted.getValue(lane)
                val name = connections!![lane].iName
                val group = channelLinkGroup(name)
                val send = tuneDataSocket(socket, group, configuredSocketBufferBytes / FileBlock.BLOCK_SIZE, negotiatedCounts[group] ?: 1)
                worker.dataSockets.add(DataSocket(socket, send))
                TransferConnection(name, DataByteChannel(socket))
            }
            worker.negotiatedCounts = worker.connections.groupingBy { channelLinkGroup(it.iName) }.eachCount()
            worker.configuredSocketBufferBytes = configuredSocketBufferBytes
            worker.supportsConfirmedStream = true
            worker.supportsLaneIsolation = true
            worker.negotiatedWindowCap = 192 / count
            repeat(blocks) {
                val buffer = bufferAllocator.allocate(FileBlock.BLOCK_SIZE) ?: throw IOException("并发归档内存不足")
                worker.allAllocatedBuffers.add(buffer)
                worker.buffers.add(buffer)
            }
            worker.connected = true
            worker
        } catch (e: Throwable) {
            accepted.values.forEach { runCatching { it.close() } }
            worker.forceClose()
            checkActive()
            throw e
        } finally {
            timer.cancel()
        }
    }

    fun stat(virtualPath: String): RemoteStat = controlLock.withLock {
        ensureConnected()
        val ct = ctChannel!!
        ct.writeShort(ControllerIdentifiers.STAT_FILE.toInt())
        ct.writeUTF(virtualPath)
        val exists = ct.readBoolean()
        val isDir = ct.readBoolean()
        val size = ct.readLong()
        val lastMod = ct.readLong()
        RemoteStat(exists, isDir, size, lastMod)
    }

    fun listFiles(virtualPath: String): List<RemoteFile> = controlLock.withLock {
        ensureConnected()
        val ct = ctChannel!!
        ct.writeShort(ControllerIdentifiers.LIST_FILES.toInt())
        ct.writeUTF(virtualPath)
        val count = ct.readInt()
        if (count < 0) return@withLock emptyList()
        val list = ArrayList<RemoteFile>(count)
        for (i in 0 until count) {
            val name = ct.readUTF()
            val path = ct.readUTF()
            val lastMod = ct.readLong()
            val size = ct.readLong()
            val isDir = ct.readBoolean()
            list.add(RemoteFile(name, path, lastMod, size, isDir))
        }
        list
    }

    fun mkdir(parentVirtualPath: String, childName: String = ""): Boolean = controlLock.withLock {
        ensureConnected()
        val ct = ctChannel!!
        ct.writeShort(ControllerIdentifiers.MKDIR.toInt())
        ct.writeUTF(parentVirtualPath)
        ct.writeUTF(childName)
        ct.readBoolean()
    }

    fun delete(virtualPath: String): Boolean = controlLock.withLock {
        ensureConnected()
        val ct = ctChannel!!
        ct.writeShort(ControllerIdentifiers.DELETE_FILE.toInt())
        ct.writeUTF(virtualPath)
        ct.readBoolean()
    }

    fun rename(srcVirtualPath: String, dstVirtualPath: String): Boolean = controlLock.withLock {
        ensureConnected()
        val ct = ctChannel!!
        ct.writeShort(ControllerIdentifiers.RENAME_FILE.toInt())
        ct.writeUTF(srcVirtualPath)
        ct.writeUTF(dstVirtualPath)
        ct.readBoolean()
    }

    fun uploadFile(
        localFile: File,
        remoteVirtualDir: String,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
        onSpeed: (List<TrafficInfo>) -> Unit = {},
    ) = controlLock.withLock {
        ensureConnected()
        val ct = ctChannel!!
        ct.writeShort(ControllerIdentifiers.REQUEST_RECEIVE.toInt())
        val localDir = Directory(localFile.parentFile?.absolutePath ?: "/", Directory.FILE_SYSTEM_UNIX)
        val remoteDir = Directory(remoteVirtualDir, Directory.FILE_SYSTEM_UNIX)
        var errorMsg: String? = null
        val cb = object : TransferFileCallback {
            override fun onFileUploading(iName: String, path: String, targetSize: Long, totalSize: Long) {
                onProgress(targetSize, totalSize)
            }

            override fun onFileDownloading(iName: String, path: String, targetSize: Long, totalSize: Long) {}
            override fun onSpeedInfo(trafficInfoList: List<TrafficInfo>) = onSpeed(trafficInfoList)
            override fun onChannelComplete(iName: String, traffic: Long, time: Long) {}
            override fun onChannelError(iName: String, errorType: Int, message: String?) {
                if (errorMsg == null) errorMsg = "Channel $iName error ($errorType): $message"
            }

            override fun onReadFileError(message: String?) {
                errorMsg = "Read error: $message"
            }

            override fun onWriteFileError(message: String?) {
                errorMsg = "PC write error: $message"
            }

            override fun onComplete(isUpload: Boolean, traffic: Long, time: Long) {
                onProgress(localFile.length(), localFile.length())
            }

            override fun onIncomplete() {
                connected = false
                errorMsg = "Transfer interrupted"
            }
        }
        val ok = sendFiles(listOf(RemoteFile(localFile)), localDir, remoteDir, cb)
        if (!ok || errorMsg != null) {
            if (!ok) connected = false
            throw IOException(errorMsg ?: "Upload failed: ${localFile.name}")
        }
    }

    fun downloadFile(
        remoteVirtualFile: String,
        localDstDir: File,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
        onSpeed: (List<TrafficInfo>) -> Unit = {},
    ) = controlLock.withLock {
        ensureConnected()
        if (!localDstDir.exists()) localDstDir.mkdirs()
        val parentVirtual = remoteVirtualFile.substringBeforeLast('/', "/")
            .ifEmpty { "/" }
        val ct = ctChannel!!
        ct.writeShort(ControllerIdentifiers.REQUEST_SEND.toInt())
        ct.writeInt(1)
        ct.writeUTF(remoteVirtualFile)
        ct.writeUTF(localDstDir.absolutePath)
        ct.writeInt(Directory.FILE_SYSTEM_UNIX)
        ct.writeUTF(parentVirtual)

        var errorMsg: String? = null
        val cb = object : TransferFileCallback {
            override fun onFileUploading(iName: String, path: String, targetSize: Long, totalSize: Long) {}
            override fun onFileDownloading(iName: String, path: String, targetSize: Long, totalSize: Long) {
                onProgress(targetSize, totalSize)
            }

            override fun onSpeedInfo(trafficInfoList: List<TrafficInfo>) = onSpeed(trafficInfoList)
            override fun onChannelComplete(iName: String, traffic: Long, time: Long) {}
            override fun onChannelError(iName: String, errorType: Int, message: String?) {
                if (errorMsg == null) errorMsg = "Channel $iName error ($errorType): $message"
            }

            override fun onReadFileError(message: String?) {
                errorMsg = "PC read error: $message"
            }

            override fun onWriteFileError(message: String?) {
                errorMsg = "Phone write error: $message"
            }

            override fun onComplete(isUpload: Boolean, traffic: Long, time: Long) {
                onProgress(traffic, traffic)
            }

            override fun onIncomplete() {
                connected = false
                errorMsg = "Download interrupted"
            }
        }
        restoreDirectory = localDstDir.canonicalFile
        val ok = try {
            receiveFiles(cb)
        } finally {
            restoreDirectory = null
        }
        if (!ok || errorMsg != null) {
            if (!ok) connected = false
            throw IOException(errorMsg ?: "Download failed: $remoteVirtualFile")
        }
    }

    fun streamBegin(streamId: String, targetVirtualPath: String, lastModified: Long) = controlLock.withLock {
        ensureConnected()
        val ct = ctChannel!!
        ct.writeShort(ControllerIdentifiers.STREAM_BEGIN.toInt())
        ct.writeUTF(streamId)
        ct.writeUTF(targetVirtualPath)
        ct.writeLong(lastModified)
        if (!ct.readBoolean()) {
            throw IOException("STREAM_BEGIN failed: ${ct.readUTF()}")
        }
    }

    fun streamResume(streamId: String, targetVirtualPath: String, lastModified: Long): Long = controlLock.withLock {
        ensureConnected()
        val ct = ctChannel!!
        ct.writeShort(ControllerIdentifiers.STREAM_RESUME.toInt())
        ct.writeUTF(streamId)
        ct.writeUTF(targetVirtualPath)
        ct.writeLong(lastModified)
        val ok = ct.readBoolean()
        val size = ct.readLong()
        if (!ok) {
            throw IOException("STREAM_RESUME failed: ${ct.readUTF()}")
        }
        size
    }

    fun streamAppendChunk(
        streamId: String,
        chunkFile: File,
        chunkOffset: Long,
        chunkCrc32: Long,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
        onSpeed: (List<TrafficInfo>) -> Unit = {},
    ) = controlLock.withLock {
        ensureConnected()
        val chunkLen = chunkFile.length()
        val ct = ctChannel!!
        ct.writeShort(ControllerIdentifiers.STREAM_APPEND_CHUNK.toInt())
        ct.writeUTF(streamId)
        ct.writeLong(chunkOffset)
        ct.writeLong(chunkLen)
        ct.writeLong(chunkCrc32)

        var errorMsg: String? = null
        val readCall = ChunkReadFileCall(buffers, chunkFile, streamId, chunkLen, connections.size)
        val cb = object : TransferFileCallback {
            override fun onFileUploading(iName: String, path: String, targetSize: Long, totalSize: Long) {
                onProgress(targetSize, totalSize)
            }

            override fun onFileDownloading(iName: String, path: String, targetSize: Long, totalSize: Long) {}
            override fun onSpeedInfo(trafficInfoList: List<TrafficInfo>) = onSpeed(trafficInfoList)
            override fun onChannelComplete(iName: String, traffic: Long, time: Long) {}
            override fun onChannelError(iName: String, errorType: Int, message: String?) {
                if (errorMsg == null) errorMsg = "Channel $iName error ($errorType): $message"
            }

            override fun onReadFileError(message: String?) {
                errorMsg = "Phone read chunk error: $message"
            }

            override fun onWriteFileError(message: String?) {
                errorMsg = "PC write/CRC32 error: $message"
            }

            override fun onComplete(isUpload: Boolean, traffic: Long, time: Long) {
                onProgress(chunkLen, chunkLen)
            }

            override fun onIncomplete() {
                connected = false
                errorMsg = "Chunk transfer interrupted"
            }
        }
        val ok = sendWithReadCall(readCall, cb)
        if (!ok || errorMsg != null) {
            if (!ok) connected = false
            throw IOException(errorMsg ?: "STREAM_APPEND_CHUNK failed at offset $chunkOffset")
        }
    }

    fun streamCommit(streamId: String, expectedTotalSize: Long) = controlLock.withLock {
        ensureConnected()
        val ct = ctChannel!!
        ct.writeShort(ControllerIdentifiers.STREAM_COMMIT.toInt())
        ct.writeUTF(streamId)
        ct.writeLong(expectedTotalSize)
        if (!ct.readBoolean()) {
            throw IOException("STREAM_COMMIT failed: ${ct.readUTF()}")
        }
    }

    private fun tuneDataSocket(
        sc: SocketChannel,
        group: String,
        socketBufferMb: Int,
        parallel: Int,
    ): Int {
        val rcvBytes = socketBufferMb.coerceIn(1, 16) * 1024 * 1024
        val sndBytes = when {
            group == NetInterfaceDiscoverer.USB_ADB_NAME -> minOf(rcvBytes, 1 * 1024 * 1024)
            linkProfile == HfxLinkProfile.NEW_LINK_NCM && NewLinkChannelResolver.isUsbTetherInterface(group) ->
                minOf(rcvBytes, if (parallel >= 4) 1 * FileBlock.BLOCK_SIZE else 2 * FileBlock.BLOCK_SIZE)
            else -> 512 * 1024
        }
        runCatching { sc.setOption(StandardSocketOptions.TCP_NODELAY, true) }
        val applied = runCatching { sc.setOption(StandardSocketOptions.SO_SNDBUF, sndBytes) }.isSuccess
        runCatching { sc.setOption(StandardSocketOptions.SO_RCVBUF, rcvBytes) }
        return if (applied) sndBytes else 0
    }

    @JvmOverloads
    fun streamContinuousFromInputStream(
        inputStream: InputStream,
        targetVirtualPath: String,
        lastModified: Long,
        verifyInlineCrc32: Boolean,
        validatePackResult: () -> Pair<Boolean, String>,
        onProgress: (uploadedBytes: Long, speedBytesPerSec: Long) -> Unit = { _, _ -> },
        onDiagnostics: ((String) -> Unit)? = null,
        reconnect: (() -> HFXServerEngine)? = null,
        checkActive: (() -> Unit)? = null,
        usbDrops: (() -> UsbDropSample?)? = null,
    ): Long = controlLock.withLock {
        ensureConnected()
        if (supportsConfirmedStream &&
            verifyInlineCrc32 && allAllocatedBuffers.size >= 8) {
            return@withLock transferConfirmed(
                inputStream, targetVirtualPath, lastModified, validatePackResult,
                onProgress, onDiagnostics, reconnect, checkActive, usbDrops,
            )
        }
        if (linkProfile != HfxLinkProfile.CLASSIC) {
            onDiagnostics?.invoke("mode=legacy ackPeer=$supportsConfirmedStream crc=$verifyInlineCrc32")
        }
        val ct = ctChannel!!
        val conns = connections!!
        ct.writeShort(ControllerIdentifiers.STREAM_CONTINUOUS.toInt())
        ct.writeUTF(targetVirtualPath)
        ct.writeLong(lastModified)
        ct.writeBoolean(verifyInlineCrc32)

        if (!ct.readBoolean()) {
            throw IOException("PC rejected continuous stream: ${ct.readUTF()}")
        }

        val poolSize = allAllocatedBuffers.size.coerceAtLeast(buffers.size).coerceAtLeast(8)
        val channelNames = conns.map { it.iName }
        val scheduler: StreamScheduler = when (linkProfile) {
            HfxLinkProfile.CLASSIC, HfxLinkProfile.CLASSIC_ADB -> AdaptiveStreamScheduler(
                channelNames = channelNames,
                totalBufferCount = poolSize,
            )
            HfxLinkProfile.NEW_LINK_NCM -> NewLinkStreamScheduler(
                channelNames = channelNames,
                totalBufferCount = poolSize,
            )
        }
        val cancelled = AtomicBoolean(false)
        val totalSentBytes = AtomicLong(0L)
        val totalProducedBytes = AtomicLong(0L)
        val lastSpeed = AtomicLong(0L)

        fun drainAndRecycleQueue(sentinel: ContinuousStreamBlock = ContinuousStreamBlock.INTERRUPT) {
            for (buf in scheduler.abort(sentinel)) {
                buffers.add(buf)
            }
        }

        val streamStartNs = System.nanoTime()
        val speedCb = object : TransferFileCallback {
            private var lastSampleNs = streamStartNs
            private var lastDiagNs = streamStartNs
            private var lastSampleBytes = 0L
            override fun onFileUploading(iName: String, path: String, targetSize: Long, totalSize: Long) {}
            override fun onFileDownloading(iName: String, path: String, targetSize: Long, totalSize: Long) {}
            override fun onSpeedInfo(trafficInfoList: List<TrafficInfo>) {
                // Connection counters can include the previous archive's final
                // partial second. Sample this stream alone at the actual interval.
                val now = System.nanoTime()
                val sent = totalSentBytes.get()
                val sum = ((sent - lastSampleBytes) * 1e9 / (now - lastSampleNs).coerceAtLeast(1L)).toLong()
                lastSampleNs = now
                lastSampleBytes = sent
                lastSpeed.set(sum)
                onProgress(sent, sum)
                if (linkProfile != HfxLinkProfile.CLASSIC && onDiagnostics != null) {
                    if (now - lastDiagNs >= 5_000_000_000L) {
                        lastDiagNs = now
                        val summary = scheduler.formatStatsSummary()
                        if (summary != null) {
                            val speedMiB = sum / (1024.0 * 1024.0)
                            onDiagnostics(String.format(java.util.Locale.US, "speed=%.1fMiB/s %s", speedMiB, summary))
                        }
                    }
                }
            }
            override fun onChannelComplete(iName: String, traffic: Long, time: Long) {}
            override fun onChannelError(iName: String, errorType: Int, message: String?) {}
            override fun onReadFileError(message: String?) {}
            override fun onWriteFileError(message: String?) {}
            override fun onComplete(isUpload: Boolean, traffic: Long, time: Long) {}
            override fun onIncomplete() {}
        }
        val speedMonitor = SpeedMonitorThread(conns, speedCb).apply {
            name = "SpeedMonitor_CS"
        }

        // AutoCloseInputStream is a FileInputStream. Its channel reads straight
        // into the pooled direct buffer, even when its FD is a non-seekable pipe.
        val readerTask = FutureTask(Callable<Void> {
            var offset = 0L
            try {
                val source = StreamBlockReader(inputStream)
                while (!cancelled.get()) {
                    val buf = buffers.take()
                    var enqueued = false
                    try {
                        val blkLen = source.fill(buf, cancelled)
                        if (blkLen == 0 || cancelled.get()) break
                        enqueued = scheduler.enqueue(ContinuousStreamBlock(offset, blkLen, buf))
                        if (!enqueued) break
                        offset += blkLen
                        totalProducedBytes.set(offset)
                    } finally {
                        if (!enqueued) buffers.add(buf)
                    }
                }
                if (!cancelled.get()) {
                    scheduler.finishProducer()
                }
            } catch (e: Throwable) {
                if (!cancelled.get()) {
                    cancelled.set(true)
                    drainAndRecycleQueue(ContinuousStreamBlock.READ_ERROR)
                    throw e
                }
            }
            null
        })
        val readerThread = Thread(readerTask, "StreamRead_CS")

        // Each sender owns a CRC accumulator and an iovec. No duplicate
        // ByteBuffer object or per-frame checksum object on the producer.
        val sendTasks = ArrayList<FutureTask<Void>>(conns.size)
        val sendThreads = ArrayList<Thread>(conns.size)
        for ((connIndex, conn) in conns.withIndex()) {
            val socket = dataSockets[connIndex]
            val dynamicBuffer = channelLinkGroup(conn.iName) != NetInterfaceDiscoverer.USB_ADB_NAME &&
                !(linkProfile == HfxLinkProfile.NEW_LINK_NCM && NewLinkChannelResolver.isUsbTetherInterface(conn.iName))
            conn.resetTotalTrafficInfo()
            conn.resetCurrentTrafficInfo()
            val task = FutureTask(Callable<Void> {
                val ch = conn.channel
                var blk: ContinuousStreamBlock? = null
                var recycled = false
                try {
                    val crc = if (verifyInlineCrc32) CRC32() else null
                    val headerBuf = ByteBuffer.allocateDirect(18).order(ByteOrder.BIG_ENDIAN)
                    val frame = arrayOf(headerBuf, headerBuf)
                    var firstFrame = true
                    while (true) {
                        // Old PCs need an EOF on every negotiated socket, including
                        // the two standby lanes reserved for automatic ADB probing.
                        blk = if (linkProfile == HfxLinkProfile.CLASSIC_ADB && adaptiveAdb && connIndex >= 2)
                            ContinuousStreamBlock.END_POINT else scheduler.take(connIndex)
                        recycled = false
                        if (blk.offset < 0L) {
                            when {
                                blk === ContinuousStreamBlock.END_POINT -> ch.writeShort(TransferIdentifiers.EOF.toInt())
                                blk === ContinuousStreamBlock.READ_ERROR -> ch.writeShort(TransferIdentifiers.END_OF_READ_ERROR.toInt())
                                blk === ContinuousStreamBlock.WRITE_ERROR -> ch.writeShort(TransferIdentifiers.END_OF_WRITE_ERROR.toInt())
                                else -> ch.writeShort(TransferIdentifiers.END_OF_INTERRUPTED.toInt())
                            }
                            break
                        }
                        val payload = blk.data
                        payload.flip()
                        crc?.let {
                            it.reset()
                            it.update(payload)
                            payload.rewind()
                        }
                        headerBuf.clear()
                        headerBuf.putShort(TransferIdentifiers.STREAM_BLOCK)
                        headerBuf.putLong(blk.offset)
                        headerBuf.putInt(blk.length)
                        headerBuf.putInt(crc?.value?.toInt() ?: 0)
                        headerBuf.flip()
                        frame[1] = payload
                        val sendStart = System.nanoTime()
                        ch.writeFrame(frame)
                        val sendElapsed = System.nanoTime() - sendStart
                        val len = blk.length
                        scheduler.complete(connIndex, blk.offset, len, sendElapsed)
                        // Only Wi-Fi / direct channels have a varying recommendation.
                        // Keep the applied value with the socket across archives.
                        if (dynamicBuffer || firstFrame) {
                            firstFrame = false
                            val rec = scheduler.recommendedSendBufBytes(connIndex, configuredSocketBufferBytes)
                            if (rec != null && rec != socket.sendBuffer) {
                                runCatching {
                                    socket.channel.setOption(StandardSocketOptions.SO_SNDBUF, rec)
                                    socket.sendBuffer = rec
                                }
                            }
                        }
                        buffers.add(blk.data)
                        recycled = true
                        conn.addUploadedBytes(len.toLong())
                        totalSentBytes.addAndGet(len.toLong())
                    }
                } catch (e: Throwable) {
                    if (!recycled && blk != null && blk.data != null) {
                        buffers.add(blk.data)
                    }
                    cancelled.set(true)
                    runCatching { ch.close() }
                    readerThread.interrupt()
                    runCatching { inputStream.close() }
                    drainAndRecycleQueue(ContinuousStreamBlock.INTERRUPT)
                    throw e
                }
                null
            })
            sendTasks.add(task)
            sendThreads += Thread(task, "UL_CS_${conn.iName}")
        }

        fun abortStream() {
            connected = false
            cancelled.set(true)
            readerThread.interrupt()
            runCatching { inputStream.close() }
            closeSocketsOnlyLocked()
            sendThreads.forEach { it.interrupt() }
            // A cancelled Future is not evidence that a native read has
            // returned. Never free or reuse the JNI pool while a task owns it.
            var interrupted = false
            for (worker in sendThreads + readerThread) {
                while (worker.isAlive) {
                    try { worker.join() } catch (_: InterruptedException) { interrupted = true }
                }
            }
            drainAndRecycleQueue()
            if (interrupted) Thread.currentThread().interrupt()
        }

        // 阶段 1：等待 PC 端接收落盘状态
        try {
            // Register every owner before starting workers. Even a partial
            // Thread.start failure must join all owners before native free.
            speedMonitor.start()
            readerThread.start()
            sendThreads.forEach { it.start() }
            if (!ct.readBoolean()) throw IOException("电脑端写入或 CRC32 校验失败: ${ct.readUTF()}")
        } catch (e: Throwable) {
            abortStream()
            if (e !is IOException) throw e
            throw IOException("连续流传输连接中断: ${e.message}", e)
        } finally {
            speedMonitor.cancel()
        }

        for (task in sendTasks) {
            try {
                task.get()
            } catch (e: Exception) {
                abortStream()
                throw IOException("传输通道异常: ${e.cause?.message ?: e.message}", e)
            }
        }

        // Always reply to the PC, including when the root service dies during
        // validation. A missing commit decision would stall the next request.
        val (packOk, packMsg) = try {
            readerTask.get()
            if (totalSentBytes.get() != totalProducedBytes.get()) {
                throw IOException("连续流发送不完整，已阻止提交")
            }
            validatePackResult()
        } catch (e: InterruptedException) {
            abortStream()
            Thread.currentThread().interrupt()
            throw IOException("打包校验已中断", e)
        } catch (e: Exception) {
            false to (e.cause?.message ?: e.toString())
        }

        // 阶段 2：核对 Root 打包命令退出码并通知 PC 提交或中止
        val finalTotalSize = totalProducedBytes.get()
        ct.writeBoolean(packOk)
        ct.writeLong(finalTotalSize)
        if (!packOk) {
            // v401 has a 16-bit UTF-8 byte count, not a character count.
            ct.writeUTF(packMsg.take(16_000))
            ct.readBoolean()
            throw IOException("手机端打包失败: $packMsg")
        }

        // 阶段 3：等待 PC 原子重命名完成确认
        val commitOk = ct.readBoolean()
        if (!commitOk) {
            throw IOException("电脑端提交归档失败: ${ct.readUTF()}")
        }
        onProgress(finalTotalSize, lastSpeed.get())
        finalTotalSize
    }

    private fun transferConfirmed(
        input: InputStream,
        destination: String,
        modified: Long,
        validatePack: () -> Pair<Boolean, String>,
        progress: (Long, Long) -> Unit,
        diagnostic: ((String) -> Unit)?,
        reconnect: (() -> HFXServerEngine)?,
        checkActive: (() -> Unit)?,
        usbDrops: (() -> UsbDropSample?)?,
    ): Long {
        var owner = this
        fun HFXServerEngine.peer(): StreamPeer {
            ensureConnected()
            if (!supportsConfirmedStream) throw StreamProtocolError("重连后的电脑端不支持连续流续传")
            val sockets = dataSockets.toMutableList()
            val live = connections!!.toMutableList()
            return StreamPeer(
                control = ctChannel!!,
                lanes = live.toList(),
                repair = replaceLane?.let { rebuild -> { lane -> rebuild(lane) { checkActive?.invoke() } } },
                onRepair = { index, conn, socket ->
                    // The owner lock is held by transferConfirmed. Only sender
                    // threads touch these per-lane slots until they are joined.
                    synchronized(live) {
                        live[index] = conn
                        connections = live
                        val data = DataSocket(socket, FileBlock.BLOCK_SIZE)
                        sockets[index] = data
                        dataSockets[index] = data
                    }
                },
                rawSockets = sockets.map { it.channel },
                initialSendBufs = sockets.map { it.sendBuffer }.toIntArray(),
                onSendBufferChanged = { index, bytes -> sockets[index].sendBuffer = bytes },
                negotiatedCounts = negotiatedCounts,
                configuredSocketBufferBytes = configuredSocketBufferBytes,
                supportsLaneIsolation = supportsLaneIsolation,
                adaptiveAdb = adaptiveAdb && usesConfirmedAdb(),
                maxWindowBlocks = negotiatedWindowCap,
                usbLaneBudget = usbLaneBudget,
            )
        }
        fun releaseConnection() {
            owner.connected = false
            owner.closeSocketsOnlyLocked()
        }
        val next = reconnect?.let { connect ->
            {
                releaseConnection()
                val candidate = connect()
                require(candidate !== owner && candidate !== this)
                candidate.controlLock.lock()
                if (owner !== this) owner.controlLock.unlock()
                owner = candidate
                check(candidate.allAllocatedBuffers.isEmpty()) { "重连不得重复分配缓冲池" }
                candidate.peer()
            }
        }
        try {
            check(buffers.size == allAllocatedBuffers.size)
            val stream = ConfirmedStream(input, buffers, destination, modified, validatePack, progress, diagnostic, checkActive, usbDrops, usbLinks)
            val result = stream.run(peer(), next)
            val retired = stream.lastRetiredLanes()
            if (retired.isNotEmpty()) {
                owner.connections = owner.connections?.filterIndexed { idx, _ -> !retired.contains(idx) }
                val remainingSockets = owner.dataSockets.filterIndexed { idx, _ -> !retired.contains(idx) }
                owner.dataSockets.clear()
                owner.dataSockets.addAll(remainingSockets)
            }
            check(buffers.size == allAllocatedBuffers.size)
            if (owner !== this) {
                // Only after the reader and all duplicate writers have exited.
                // The deferred engine becomes the client for the next archive.
                owner.buffers.addAll(allAllocatedBuffers)
                val empty = owner.allAllocatedBuffers
                owner.allAllocatedBuffers = allAllocatedBuffers
                owner.poolOwner = poolOwner
                allAllocatedBuffers = empty
                buffers.clear()
            }
            return result
        } catch (e: Throwable) {
            releaseConnection()
            if (owner !== this) owner.forceCloseLocked()
            forceCloseLocked()
            throw e
        } finally {
            if (owner !== this) owner.controlLock.unlock()
        }
    }

    fun streamAbort(streamId: String) = controlLock.withLock {
        if (!isConnected()) return@withLock
        val ct = ctChannel!!
        runCatching {
            ct.writeShort(ControllerIdentifiers.STREAM_ABORT.toInt())
            ct.writeUTF(streamId)
            ct.readBoolean()
        }
    }

    fun detach() = controlLock.withLock {
        val ct = ctChannel
        try {
            if (connected && ct?.isOpen == true) {
                val timer = Timer("HFX_detach", true)
                try {
                    timer.schedule(3_000L) { runCatching { ct.close() } }
                    runCatching {
                        ct.writeShort(ControllerIdentifiers.DETACH.toInt())
                        ct.readBoolean()
                    }
                } finally {
                    timer.cancel()
                }
            }
        } finally {
            forceCloseLocked()
        }
    }

    fun forceClose() = controlLock.withLock {
        forceCloseLocked()
    }

    private fun ensureConnected() {
        if (!isConnected()) {
            throw IOException("双轨快传未连接或已断开")
        }
    }

    private fun closeSocketsOnlyLocked() {
        runCatching { ctChannel?.close() }
        ctChannel = null
        connections?.forEach { runCatching { it.close() } }
        connections = null
        dataSockets.clear()
        negotiatedCounts = emptyMap()
    }

    private fun forceCloseLocked() {
        supportsConfirmedStream = false
        supportsLaneIsolation = false
        parallelPort = null
        flexibleUsb = false
        supportsRepair = false
        replaceLane = null
        usbLaneBudget = 0
        connected = false
        closeSocketsOnlyLocked()
        runCatching { serverSocketChannel?.close() }
        serverSocketChannel = null
        buffers.clear()
        for (buf in allAllocatedBuffers) {
            runCatching { poolOwner.free(buf) }
        }
        allAllocatedBuffers.clear()
        poolOwner = bufferAllocator
    }

    companion object {
        const val METADATA_BLOCKS = 8
    }

    override fun createWriteFileCall(buffers: LinkedBlockingDeque<ByteBuffer>, dequeCount: Int): WriteFileCall {
        return LocalWriteFileCall(buffers, dequeCount, checkNotNull(restoreDirectory))
    }

    override fun createReadFileCall(
        buffers: LinkedBlockingDeque<ByteBuffer>,
        files: List<RemoteFile>,
        localDir: Directory,
        remoteDir: Directory,
        operateThreadCount: Int,
    ): ReadFileCall {
        return LocalReadFileCall(buffers, files, localDir, remoteDir, operateThreadCount)
    }
}

