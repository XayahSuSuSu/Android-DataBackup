package com.xayah.core.hfx

import top.weixiansen574.hybridfilexfer.core.ContinuousStreamBlock
import top.weixiansen574.hybridfilexfer.core.FileBlock
import java.nio.ByteBuffer
import java.util.Locale
import java.util.TreeSet
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Isolated stream scheduler for the new-link USB NCM/RNDIS profile.
 *
 * Keeps future NCM/multi-link tuning decoupled from AdaptiveStreamScheduler
 * so the classic HybridXfer mode cannot be regressed by new-link experiments.
 */
internal class NewLinkStreamScheduler(
    channelNames: List<String>,
    private val totalBufferCount: Int,
    private val maxSpanBytes: Long = 128L * 1024 * 1024,
    private val probeIntervalNs: Long = 2_000_000_000L,
    private val clockNs: () -> Long = System::nanoTime,
) : StreamScheduler {
    companion object {
        // Large per-socket queues accumulate tens of MiB across the USB
        // gadget and hide backpressure. One frame per socket is sufficient
        // with six or more parallel writers. Leave low fan-out configurable.
        fun usbBufferBytes(maxBytes: Int, parallel: Int): Int =
            minOf(maxBytes, (if (parallel >= 6) 1 else 8) * FileBlock.BLOCK_SIZE)
    }

    private data class SocketState(
        val groupIndex: Int,
        var ewmaBlockMs: Double = 10.0,
        var blocksSent: Long = 0L,
    )

    private data class GroupState(
        val name: String,
        val usbTether: Boolean = NewLinkChannelResolver.isUsbTetherInterface(name),
        var socketCount: Int = 0,
        var inFlight: Int = 0,
        var ewmaBytesPerSec: Double = 250.0 * 1024.0 * 1024.0,
        var windowBytes: Long = 0L,
        var activeWindowNs: Long = 0L,
        var lastActiveNs: Long = 0L,
        var probing: Boolean = false,
        var totalBytes: Long = 0L,
        var measured: Boolean = false,
        var warmingUp: Boolean = true,
        var retired: Boolean = false,
        var lastDispatchedNs: Long = 0L,
    )

    private val lock = ReentrantLock()
    private val cv = lock.newCondition()
    private val groups: List<GroupState>
    private val sockets: List<SocketState>

    private val pending = ArrayDeque<ContinuousStreamBlock>()
    private val inFlightOffsets = TreeSet<Long>()
    private var producerDone = false
    private var abortSentinel: ContinuousStreamBlock? = null

    init {
        val groupMap = LinkedHashMap<String, Int>()
        val groupList = mutableListOf<GroupState>()
        val socketList = ArrayList<SocketState>(channelNames.size)
        for (name in channelNames) {
            val gName = channelLinkGroup(name)
            val gIdx = groupMap.getOrPut(gName) {
                groupList.add(GroupState(name = gName))
                groupList.lastIndex
            }
            groupList[gIdx].socketCount++
            socketList.add(SocketState(groupIndex = gIdx))
        }
        groups = groupList
        sockets = socketList
    }

    override fun enqueue(block: ContinuousStreamBlock): Boolean = lock.withLock {
        if (abortSentinel != null || producerDone) return false
        pending.addLast(block)
        if (groups.size == 1) cv.signal() else cv.signalAll()
        true
    }

    override fun finishProducer() = lock.withLock {
        producerDone = true
        cv.signalAll()
    }

    override fun abort(sentinel: ContinuousStreamBlock): List<ByteBuffer> = lock.withLock {
        if (abortSentinel == null) {
            abortSentinel = sentinel
        }
        val drained = mutableListOf<ByteBuffer>()
        while (pending.isNotEmpty()) {
            val blk = pending.removeFirst()
            if (blk.data != null) drained.add(blk.data)
        }
        inFlightOffsets.clear()
        for (g in groups) {
            g.inFlight = 0
            g.lastActiveNs = 0L
            g.probing = false
        }
        cv.signalAll()
        drained
    }

    override fun complete(socketIndex: Int, offset: Long, bytes: Int, elapsedNs: Long) = lock.withLock {
        inFlightOffsets.remove(offset)
        val socket = sockets[socketIndex]
        val group = groups[socket.groupIndex]
        if (group.inFlight > 0) group.inFlight--

        val safeBytes = bytes.coerceAtLeast(1)
        val safeElapsedNs = elapsedNs.coerceAtLeast(100_000L)
        val normMs = ((safeElapsedNs / 1_000_000.0) * (FileBlock.BLOCK_SIZE.toDouble() / safeBytes))
            .coerceIn(0.1, 5000.0)

        val now = clockNs()
        // Count overlapping socket writes just once. take() starts the clock
        // on transition from idle, so time spent waiting for tar is excluded.
        group.activeWindowNs += (now - group.lastActiveNs).coerceAtLeast(0L)
        group.lastActiveNs = if (group.inFlight > 0) now else 0L
        group.windowBytes += safeBytes
        group.totalBytes += safeBytes

        socket.ewmaBlockMs = if (socket.blocksSent == 0L || group.probing) {
            normMs
        } else {
            0.7 * socket.ewmaBlockMs + 0.3 * normMs
        }
        socket.blocksSent++

        // The first write may only fill the kernel buffer. Re-estimate from
        // the growing first window instead of anchoring seconds of EWMA to it.
        if (group.probing || group.warmingUp || group.activeWindowNs >= 200_000_000L) {
            val sampleNs = group.activeWindowNs.coerceAtLeast(100_000L)
            val instBps = (group.windowBytes * 1e9 / sampleNs).coerceAtLeast(1024.0)
            group.ewmaBytesPerSec = when {
                group.probing -> 0.3 * group.ewmaBytesPerSec + 0.7 * instBps
                group.warmingUp -> instBps
                else -> 0.6 * group.ewmaBytesPerSec + 0.4 * instBps
            }
            group.measured = true
            if (group.probing || group.activeWindowNs >= 200_000_000L) {
                group.warmingUp = false
                group.windowBytes = 0L
                group.activeWindowNs = 0L
            }
            group.probing = false
        }
        if (pending.isNotEmpty()) cv.signalAll()
    }

    override fun recommendedSendBufBytes(socketIndex: Int, configuredMaxBytes: Int): Int? = lock.withLock {
        val safeMax = configuredMaxBytes.coerceIn(512 * 1024, 16 * 1024 * 1024)
        val socket = sockets[socketIndex]
        val group = groups[socket.groupIndex]
        if (group.usbTether) {
            return@withLock usbBufferBytes(safeMax, group.socketCount)
        }
        if (group.name == NetInterfaceDiscoverer.USB_ADB_NAME) {
            return@withLock minOf(safeMax, 1 * 1024 * 1024)
        }
        if (socket.blocksSent < 2) {
            return@withLock null
        }
        return@withLock when {
            socket.ewmaBlockMs > 45.0 -> 256 * 1024
            socket.ewmaBlockMs > 18.0 -> minOf(safeMax, 1 * 1024 * 1024)
            else -> safeMax.coerceAtMost(8 * 1024 * 1024)
        }
    }

    override fun formatStatsSummary(): String = lock.withLock {
        val spanMb = if (inFlightOffsets.size >= 2) {
            (inFlightOffsets.last() - inFlightOffsets.first()) / (1024.0 * 1024.0)
        } else {
            0.0
        }
        val groupParts = groups.joinToString(" ") { g ->
            val ewmaMiB = g.ewmaBytesPerSec / (1024.0 * 1024.0)
            val sentMiB = g.totalBytes / (1024.0 * 1024.0)
            String.format(
                Locale.US,
                "%s(%d,in=%d,ewma=%.1fMiB/s,sent=%.1fMiB,probe=%s)",
                g.name,
                g.socketCount,
                g.inFlight,
                ewmaMiB,
                sentMiB,
                g.probing,
            )
        }
        String.format(Locale.US, "%s pending=%d span=%.1fMiB", groupParts, pending.size, spanMb)
    }

    override fun take(socketIndex: Int): ContinuousStreamBlock {
        lock.withLock {
            val socket = sockets[socketIndex]
            val groupIdx = socket.groupIndex
            val group = groups[groupIdx]

            while (true) {
                val sentinel = abortSentinel
                if (sentinel != null) return sentinel

                if (pending.isEmpty()) {
                    if (producerDone) return ContinuousStreamBlock.END_POINT
                    cv.await()
                    continue
                }

                val head = pending.first()
                val minActive = inFlightOffsets.firstOrNull()
                if (minActive != null && head.offset - minActive >= maxSpanBytes) {
                    cv.await()
                    continue
                }

                val now = clockNs()
                if (groups.size <= 1) {
                    pending.removeFirst()
                    inFlightOffsets.add(head.offset)
                    if (group.inFlight == 0) {
                        group.lastActiveNs = now
                    }
                    group.probing = false
                    group.inFlight++
                    group.lastDispatchedNs = now
                    return head
                }

                if (group.retired) return ContinuousStreamBlock.END_POINT
                // Start Wi-Fi with two outstanding blocks. Open all configured
                // sockets once the first samples show it can keep up with USB.
                if (group.probing || (!group.usbTether && group.name != NetInterfaceDiscoverer.USB_ADB_NAME &&
                        group.totalBytes < 2L * FileBlock.BLOCK_SIZE && group.inFlight >= 2)) {
                    cv.await()
                    continue
                }
                // A group with no completed writes can probe, but its optimistic
                // startup estimate must never throttle a working link.
                val fastestBps = groups.maxOf { if (it.measured && !it.retired) it.ewmaBytesPerSec else 0.0 }
                val isFast = !group.measured || group.ewmaBytesPerSec >= fastestBps * 0.5
                var totalFastSockets = 0
                for (g in groups) {
                    if (!g.retired && (!g.measured || g.ewmaBytesPerSec >= fastestBps * 0.5)) {
                        totalFastSockets += g.socketCount
                    }
                }
                totalFastSockets = totalFastSockets.coerceAtLeast(1)

                // Tail Straggler Guard — only fast links drain the tail blocks.
                if (producerDone && !isFast && pending.size <= totalFastSockets * 2) {
                    // EOF is irreversible. Exclude this group from later rankings
                    // so a rate reversal cannot retire the last live sender.
                    group.retired = true
                    cv.signalAll()
                    return ContinuousStreamBlock.END_POINT
                }

                // Stricter slow-link protection so a slow 40 MHz Wi-Fi link cannot
                // stall a 500+ MiB/s USB NCM/RNDIS link.
                var isProbeDispatch = false
                if (!isFast) {
                    val backlogThreshold = minOf(
                        totalFastSockets + 2,
                        12,
                        (totalBufferCount / 2).coerceAtLeast(2),
                    )
                    var otherBps = 0.0
                    for (i in groups.indices) {
                        if (i != groupIdx && groups[i].measured && !groups[i].retired) otherBps += groups[i].ewmaBytesPerSec
                    }
                    val predictedSpan = (otherBps * (socket.ewmaBlockMs / 1000.0)).toLong()
                    if (predictedSpan > (maxSpanBytes * 5L) / 10L) {
                        val sinceLast = now - group.lastDispatchedNs
                        if (group.inFlight > 0 || pending.size < backlogThreshold || sinceLast < probeIntervalNs) {
                            val waitNs = if (group.inFlight == 0 && pending.size >= backlogThreshold) {
                                (probeIntervalNs - sinceLast).coerceAtLeast(1_000_000L)
                            } else {
                                0L
                            }
                            if (waitNs > 0L) {
                                cv.awaitNanos(waitNs)
                            } else {
                                cv.await()
                            }
                            continue
                        }
                        isProbeDispatch = true
                    } else {
                        val maxInFlight = when {
                            predictedSpan > (maxSpanBytes * 3L) / 10L -> 1
                            group.ewmaBytesPerSec >= fastestBps * 0.25 -> group.socketCount
                            else -> group.socketCount.coerceAtMost(2)
                        }
                        if (pending.size < backlogThreshold || group.inFlight >= maxInFlight) {
                            cv.await()
                            continue
                        }
                    }
                }

                pending.removeFirst()
                inFlightOffsets.add(head.offset)
                if (group.inFlight == 0) {
                    group.lastActiveNs = now
                }
                if (isProbeDispatch) {
                    // Measure the recovery probe independently of old slow writes.
                    group.windowBytes = 0L
                    group.activeWindowNs = 0L
                }
                group.probing = isProbeDispatch
                group.inFlight++
                group.lastDispatchedNs = now
                return head
            }
        }
    }
}

