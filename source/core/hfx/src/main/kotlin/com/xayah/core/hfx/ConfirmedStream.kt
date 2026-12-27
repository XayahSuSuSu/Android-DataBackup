package com.xayah.core.hfx

import top.weixiansen574.hybridfilexfer.core.TransferConnection
import top.weixiansen574.hybridfilexfer.core.TransferIdentifiers
import top.weixiansen574.nio.DataByteChannel
import java.io.IOException
import java.io.InputStream
import java.net.StandardSocketOptions
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.util.Locale
import java.util.Timer
import java.util.UUID
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import kotlin.concurrent.schedule

internal class StreamPeer(
    val control: DataByteChannel,
    val lanes: List<TransferConnection>,
    val rawSockets: List<SocketChannel> = emptyList(),
    val initialSendBufs: IntArray = IntArray(0),
    val configuredSocketBufferBytes: Int = 4 * 1024 * 1024,
    val supportsLaneIsolation: Boolean = false,
    val maxWindowBlocks: Int = 128,
    val usbLaneBudget: Int = 0,
    val repair: ((Int) -> SocketChannel)? = null,
    val onRepair: (Int, TransferConnection, SocketChannel) -> Unit = { _, _, _ -> },
    val negotiatedCounts: Map<String, Int> = emptyMap(),
    val onSendBufferChanged: (Int, Int) -> Unit = { _, _ -> },
    val adaptiveAdb: Boolean = false,
) {
    private val live = java.util.concurrent.atomic.AtomicReferenceArray(lanes.toTypedArray())
    private val closed = AtomicBoolean()

    fun closeLane(index: Int) = runCatching { live.get(index).close() }

    fun replace(index: Int): Pair<TransferConnection, SocketChannel> {
        val socket = checkNotNull(repair)(index)
        try {
            val conn = TransferConnection(lanes[index].iName, DataByteChannel(socket))
            live.set(index, conn)
            if (closed.get()) throw IOException("归档已关闭")
            onRepair(index, conn, socket)
            return conn to socket
        } catch (e: Throwable) {
            socket.close()
            throw e
        }
    }

    fun close() {
        closed.set(true)
        runCatching { control.close() }
        lanes.indices.forEach { closeLane(it) }
    }
}

/** One producer and one replay window survive transport replacement. */
internal class ConfirmedStream(
    private val input: InputStream,
    private val pool: LinkedBlockingDeque<ByteBuffer>,
    private val destination: String,
    private val modified: Long,
    private val validatePack: () -> Pair<Boolean, String>,
    private val progress: (Long, Long) -> Unit,
    private val diagnostic: ((String) -> Unit)?,
    private val checkActive: (() -> Unit)?,
    private val usbDrops: (() -> UsbDropSample?)?,
    usbLinks: UsbLinks = UsbLinks(),
) {
    private val id = UUID.randomUUID().toString()
    private val window = ConfirmedWindow(pool, pool.size, usbLinks)
    fun lastRetiredLanes(): Set<Int> = window.retiredLaneIndices()
    private val cancelled = AtomicBoolean()
    private val sourceError = AtomicReference<Throwable?>()
    private val current = AtomicReference<StreamPeer?>()
    private val lastSpeed = AtomicLong()
    private val reader = Thread(::readSource, "HFX_pack")
    private var started = false
    private var finalReceived = false
    private val streamStartNs = System.nanoTime()
    private var lastSampleNs = streamStartNs
    private var lastSampleBytes = 0L
    private var lastDiagNs = lastSampleNs

    fun run(initial: StreamPeer, reconnect: (() -> StreamPeer)?): Long {
        var peer = initial
        var reconnects = 0
        var noProgress = 0
        var previous = 0L
        val recentFailures = ArrayDeque<Long>()
        var needConnection = false
        try {
            while (true) {
                checkActive?.invoke()
                try {
                    if (needConnection) {
                        sourceError.get()?.let { throw it }
                        peer = checkNotNull(reconnect).invoke()
                    }
                    current.set(peer)
                    attempt(peer)
                    break
                } catch (e: IOException) {
                    peer.close()
                    checkActive?.invoke()
                    sourceError.get()?.let { throw it }
                    if (e is StreamProtocolError || finalReceived || reconnect == null) throw e
                    val position = window.confirmed
                    val now = System.nanoTime()
                    while (recentFailures.isNotEmpty() && now - recentFailures.first() >= 60_000_000_000L) {
                        recentFailures.removeFirst()
                    }
                    noProgress = if (position > previous) 0 else noProgress + 1
                    if (noProgress >= 3 || recentFailures.size >= 8) {
                        log("state=reconnect_limit ackBytes=$position noProgress=$noProgress recent=${recentFailures.size}")
                        throw IOException("连续流重连无进展或一分钟内重连过于频繁，已停止传输", e)
                    }
                    recentFailures.addLast(now)
                    previous = position
                    reconnects++
                    log("state=reconnecting attempt=$reconnects ackBytes=$position noProgress=$noProgress recent=${recentFailures.size}")
                    current.set(null)
                    needConnection = true
                    val backoff = maxOf(noProgress * 3, (recentFailures.size - 3) * 2)
                    repeat(backoff) {
                        checkActive?.invoke()
                        Thread.sleep(100L)
                    }
                }
            }
            val xferEndNs = System.nanoTime()
            joinOwners(listOf(reader))
            sourceError.get()?.let { throw it }
            checkActive?.invoke()
            if (!started || window.confirmed != window.produced) {
                throw StreamProtocolError("电脑接收长度与归档长度不一致")
            }
            val result = try {
                validatePack()
            } catch (e: Exception) {
                false to e.toString()
            }
            checkActive?.invoke()
            val commitStartNs = System.nanoTime()
            finishCommit(peer.control, result)
            val endNs = System.nanoTime()
            val xferMs = (xferEndNs - streamStartNs) / 1_000_000L
            val commitMs = (endNs - commitStartNs) / 1_000_000L
            val totalMs = (endNs - streamStartNs) / 1_000_000L
            val avgMiBs = if (totalMs > 0) window.produced / 1048576.0 / (totalMs / 1000.0) else 0.0
            progress(window.produced, lastSpeed.get())
            log(
                String.format(
                    Locale.US,
                    "state=committed bytes=%d reconnects=%d totalMs=%d xferMs=%d commitMs=%d avgMiBs=%.1f %s",
                    window.produced, reconnects, totalMs, xferMs, commitMs, avgMiBs, window.summary(),
                )
            )
            return window.produced
        } finally {
            current.set(null)
            cancelled.set(true)
            window.stop()
            if (reader.isAlive) {
                reader.interrupt()
                runCatching { input.close() }
                joinOwners(listOf(reader))
            }
            window.recycle()
        }
    }

    private fun finishCommit(ct: DataByteChannel, result: Pair<Boolean, String>) {
        val timer = Timer("HFX_commit", true)
        val waiting = AtomicBoolean(true)
        val until = System.nanoTime() + 120_000_000_000L
        try {
            timer.schedule(250L, 250L) {
                val aborted = runCatching { checkActive?.invoke() }.isFailure
                if ((aborted || System.nanoTime() >= until) && waiting.compareAndSet(true, false)) {
                    runCatching { ct.close() }
                }
            }
            ct.writeBoolean(result.first)
            ct.writeLong(window.produced)
            if (!result.first) {
                ct.writeUTF(result.second.take(16_000))
                ct.readBoolean()
                throw StreamProtocolError("手机端打包失败: ${result.second}")
            }
            when (ct.readUnsignedByte()) {
                1 -> Unit
                0 -> throw StreamProtocolError("电脑提交归档失败: ${ct.readUTF()}")
                else -> throw IOException("未知提交回执")
            }
        } catch (e: IOException) {
            if (e is StreamProtocolError) throw e
            if (!result.first) throw IOException("手机端打包失败: ${result.second}", e)
            throw IOException("提交回执丢失，请核对电脑端归档，未自动重传", e)
        } finally {
            waiting.set(false)
            timer.cancel()
        }
    }

    private fun readSource() {
        try {
            val source = StreamBlockReader(input)
            while (!cancelled.get()) {
                val poolStart = System.nanoTime()
                val data = pool.take()
                val poolWait = (System.nanoTime() - poolStart).coerceAtLeast(0L)
                var retained = false
                try {
                    val readStart = System.nanoTime()
                    val n = source.fill(data, cancelled)
                    val readWait = (System.nanoTime() - readStart).coerceAtLeast(0L)
                    window.addProducerWait(poolWait, readWait)
                    if (n == 0 || cancelled.get()) break
                    window.offer(data, n)
                    retained = true
                    if (n < data.capacity()) break
                } finally {
                    if (!retained) pool.add(data)
                }
            }
            if (!cancelled.get()) window.finish()
        } catch (e: Throwable) {
            if (!cancelled.get()) {
                sourceError.set(e)
                window.stop()
                current.get()?.close()
            }
        }
    }

    private fun pollUsbDrops(usbIfaces: List<String>, now: Long): UsbDropSample {
        val counters = usbIfaces.mapNotNull { iface ->
            val value = runCatching {
                java.io.File("/sys/class/net/$iface/statistics/tx_dropped")
                    .readText().trim().toLongOrNull()
            }.getOrNull()
            value?.let { iface to it }
        }.toMap()
        return UsbDropSample(now, counters)
    }

    private fun attempt(peer: StreamPeer) {
        val ct = peer.control
        val failure = AtomicReference<Throwable?>()
        val done = AtomicBoolean()
        val deadline = AtomicLong(System.nanoTime() + 30_000_000_000L)
        val workers = ArrayList<Thread>(peer.lanes.size + 1)
        val usbIfaces = peer.lanes.map { channelLinkGroup(it.iName) }
            .filter { NewLinkChannelResolver.isUsbTetherInterface(it) }
            .distinct()
        fun fail(error: Throwable) {
            if (!done.get() && failure.compareAndSet(null, error)) {
                window.stop()
                peer.close()
            }
        }
        val monitor = Thread({
            var direct: UsbDropSample? = null
            var nextDirectNs = System.nanoTime()
            try {
                while (!done.get()) {
                    Thread.sleep(100)
                    if (done.get()) break
                    checkActive?.invoke()
                    val now = System.nanoTime()
                    if (now > deadline.get()) {
                        log("state=response_timeout ${window.summary()}")
                        fail(IOException("电脑或传输通道长时间无响应 (response_timeout)"))
                        break
                    }
                    val tick = if (usbIfaces.isNotEmpty()) {
                        // The root supplier only schedules an asynchronous poll. Consume its
                        // result on the next tick, not a full second later. It also monitors
                        // NCM page pressure on ROMs that allow unprivileged sysfs reads.
                        val fallback = usbDrops?.invoke()
                        if (direct == null || now >= nextDirectNs) {
                            direct = pollUsbDrops(usbIfaces, now)
                            val denied = direct.counters.isEmpty() && usbDrops != null
                            nextDirectNs = now + if (denied) 30_000_000_000L else 1_000_000_000L
                        }
                        window.tick(direct, fallback)
                    } else {
                        window.tick()
                    }
                    for (idx in tick.repairLanes) {
                        log("state=lane_repairing lane=${peer.lanes[idx].iName} reason=write_stall")
                        peer.closeLane(idx)
                    }
                    for (idx in tick.retiredLanes) {
                        val name = peer.lanes.getOrNull(idx)?.iName ?: idx.toString()
                        peer.closeLane(idx)
                        log("state=lane_isolated lane=$name")
                    }
                    if (tick.fatalReason != null) {
                        log("state=${tick.fatalReason} ${window.summary()}")
                        fail(IOException("电脑或传输通道长时间无响应 (${tick.fatalReason})"))
                        break
                    }
                    if (now - lastSampleNs >= 1_000_000_000L) sample(now)
                }
            } catch (e: Throwable) {
                fail(e)
            }
        }, "HFX_watch")
        workers.add(monitor)
        try {
            sourceError.get()?.let { throw it }
            monitor.start()
            val resume = if (started) window.confirmed else -1L
            ct.writeShort(if (peer.supportsLaneIsolation) 27 else 26)
            ct.writeUTF(destination)
            ct.writeLong(modified)
            ct.writeBoolean(true)
            ct.writeUTF(id)
            ct.writeLong(resume)
            when (ct.readUnsignedByte()) {
                1 -> Unit
                0 -> throw StreamProtocolError("电脑拒绝接收归档: ${ct.readUTF()}")
                else -> throw StreamProtocolError("无效的连续流握手响应")
            }
            val prefix = ct.readLong()
            window.begin(
                names = peer.lanes.map { it.iName },
                prefix = prefix,
                laneIsolation = peer.supportsLaneIsolation,
                maxWindowBlocks = peer.maxWindowBlocks,
                negotiatedCounts = peer.negotiatedCounts,
                usbLaneBudget = peer.usbLaneBudget,
                repairable = peer.repair != null,
                adaptiveAdb = peer.adaptiveAdb,
            )
            deadline.set(Long.MAX_VALUE)
            log(
                "mode=${if (peer.supportsLaneIsolation) "hfx3" else "hfx2"} " +
                    "startBytes=$prefix resumed=$started lanes=${peer.lanes.size} maxWin=${peer.maxWindowBlocks} usbBudget=${peer.usbLaneBudget}"
            )
            if (!started) {
                started = true
                reader.start()
            }
            for ((index, conn) in peer.lanes.withIndex()) {
                val worker = Thread({
                    try {
                        var active = conn
                        var socket = peer.rawSockets.getOrNull(index)
                        while (!done.get()) {
                            try {
                                send(index, active, peer, socket)
                                break
                            } catch (e: IOException) {
                                if (done.get() || peer.repair == null || !window.beginRepair(index)) throw e
                                peer.closeLane(index)
                                val replacement = peer.replace(index)
                                active = replacement.first
                                socket = replacement.second
                                window.finishRepair(index)
                                log("state=lane_rebuilt lane=${conn.iName}")
                            }
                        }
                    } catch (e: Throwable) {
                        if (done.get() || failure.get() != null || window.isLaneRetired(index)) {
                            // Teardown closes all sockets. These are not new lane failures.
                        } else if (peer.repair == null && e is IOException && window.tryRetireFailedLane(index)) {
                            runCatching { conn.close() }
                            log("state=lane_isolated lane=${conn.iName} reason=io")
                        } else {
                            fail(e)
                        }
                    }
                }, "HFX_send_${conn.iName}")
                workers.add(worker)
                worker.start()
            }
            while (true) {
                when (ct.readUnsignedByte()) {
                    0 -> throw StreamProtocolError("电脑接收失败: ${ct.readUTF()}")
                    1 -> {
                        val total = ct.readLong()
                        finalReceived = true
                        window.acknowledge(total, final = true)
                        break
                    }
                    2 -> window.acknowledge(ct.readLong())
                    else -> throw StreamProtocolError("未知连续流确认消息")
                }
            }
        } catch (e: Throwable) {
            val reason = if (e is StreamProtocolError) e else sourceError.get() ?: failure.get() ?: e
            done.set(true)
            peer.close()
            throw reason
        } finally {
            done.set(true)
            window.stop()
            monitor.interrupt()
            joinOwners(workers)
        }
        failure.get()?.let { throw it }
    }

    private fun send(index: Int, conn: TransferConnection, peer: StreamPeer, rawSocket: SocketChannel?) {
        val crc = CRC32()
        val header = ByteBuffer.allocateDirect(18)
        val parts = arrayOf(header, header)
        val measure = peer.adaptiveAdb || (peer.usbLaneBudget > 0 &&
            channelLinkGroup(conn.iName) == NetInterfaceDiscoverer.USB_ADB_NAME)
        var currentSndBuf = if (conn !== peer.lanes[index]) 1024 * 1024
            else peer.initialSendBufs.getOrElse(index) { peer.configuredSocketBufferBytes }
        var lastBufCheckNs = System.nanoTime()
        while (true) {
            val frame = window.take(index) ?: break
            var success = false
            try {
                val bytes = frame.data.duplicate()
                bytes.flip()
                val frameCrc: Int
                if (frame.hasCrc32) {
                    frameCrc = frame.crc32
                } else {
                    val crcStart = if (measure) System.nanoTime() else 0L
                    crc.reset()
                    crc.update(bytes)
                    if (measure) window.crcNs.addAndGet(System.nanoTime() - crcStart)
                    bytes.rewind()
                    frameCrc = crc.value.toInt()
                    frame.crc32 = frameCrc
                    frame.hasCrc32 = true
                }
                header.clear()
                header.putShort(TransferIdentifiers.STREAM_BLOCK)
                header.putLong(frame.offset)
                header.putInt(frame.size)
                header.putInt(frameCrc)
                header.flip()
                parts[1] = bytes
                val writeStart = if (measure) System.nanoTime() else 0L
                conn.channel.writeFrame(parts)
                if (measure) window.sendNs.addAndGet(System.nanoTime() - writeStart)
                success = true
            } finally {
                window.release(index, frame, success)
            }
            if (rawSocket != null) {
                val now = System.nanoTime()
                if (now - lastBufCheckNs >= 2_000_000_000L) {
                    lastBufCheckNs = now
                    val rec = window.recommendedSendBufBytes(index, peer.configuredSocketBufferBytes)
                    if (rec != currentSndBuf) {
                        runCatching {
                            rawSocket.setOption(StandardSocketOptions.SO_SNDBUF, rec)
                            currentSndBuf = rec
                            peer.onSendBufferChanged(index, rec)
                        }
                    }
                }
            }
        }
        if (window.shouldSendEof(index)) {
            conn.channel.writeShort(TransferIdentifiers.EOF.toInt())
        }
    }

    private fun sample(now: Long) {
        val bytes = window.confirmed
        val rate = ((bytes - lastSampleBytes) * 1e9 / (now - lastSampleNs)).toLong()
        lastSampleBytes = bytes
        lastSampleNs = now
        lastSpeed.set(rate)
        progress(bytes, rate)
        if (now - lastDiagNs >= 5_000_000_000L) {
            lastDiagNs = now
            log(String.format(Locale.US, "speed=%.1fMiB/s %s", rate / 1048576.0, window.summary()))
        }
    }

    private fun log(message: String) {
        runCatching { diagnostic?.invoke(message) }
    }

    private fun joinOwners(threads: List<Thread>) {
        var interrupted = false
        for (thread in threads) {
            while (thread.isAlive) {
                try { thread.join() } catch (_: InterruptedException) { interrupted = true }
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }
}
