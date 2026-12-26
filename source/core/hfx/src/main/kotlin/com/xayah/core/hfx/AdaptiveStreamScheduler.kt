package com.xayah.core.hfx

import top.weixiansen574.hybridfilexfer.core.ContinuousStreamBlock
import top.weixiansen574.hybridfilexfer.core.FileBlock
import java.nio.ByteBuffer
import java.util.TreeSet
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Heterogeneous multi-link scheduler for continuous backup streams.
 *
 * Keeps fast links saturated while gating slower links on queue pressure and
 * a bounded reorder-span budget so slow links add bandwidth when helpful and
 * never stall the PC's sequential coalescing window or tail completion.
 */
internal class AdaptiveStreamScheduler(
    channelNames: List<String>,
    private val totalBufferCount: Int,
    private val maxSpanBytes: Long = 80L * 1024 * 1024,
    private val probeIntervalNs: Long = 2_000_000_000L,
    private val clockNs: () -> Long = System::nanoTime,
) : StreamScheduler {
    private data class SocketState(
        val groupIndex: Int,
        var ewmaBlockMs: Double = 10.0,
        var blocksSent: Long = 0L,
    )

    private data class GroupState(
        val name: String,
        var socketCount: Int = 0,
        var inFlight: Int = 0,
        // Optimistic cold start so all links probe immediately until measured.
        var ewmaBytesPerSec: Double = 200.0 * 1024.0 * 1024.0,
        var windowBytes: Long = 0L,
        var windowStartNs: Long = 0L,
        var measured: Boolean = false,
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
        for (g in groups) g.inFlight = 0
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
        socket.ewmaBlockMs = if (socket.blocksSent == 0L) {
            normMs
        } else {
            0.7 * socket.ewmaBlockMs + 0.3 * normMs
        }
        socket.blocksSent++

        val now = clockNs()
        if (group.windowStartNs == 0L) {
            group.windowStartNs = (now - safeElapsedNs).coerceAtLeast(1L)
        }
        group.windowBytes += safeBytes
        val windowNs = now - group.windowStartNs
        if (!group.measured || windowNs >= 200_000_000L) {
            val dtSec = if (!group.measured && windowNs < 1_000_000L) {
                safeElapsedNs / 1_000_000_000.0
            } else {
                windowNs.coerceAtLeast(1_000_000L) / 1_000_000_000.0
            }
            val instBps = (group.windowBytes / dtSec).coerceAtLeast(1024.0)
            group.ewmaBytesPerSec = if (!group.measured) {
                instBps
            } else {
                0.6 * group.ewmaBytesPerSec + 0.4 * instBps
            }
            group.measured = true
            group.windowBytes = 0L
            group.windowStartNs = now
        }
        if (pending.isNotEmpty()) cv.signalAll()
    }

    override fun recommendedSendBufBytes(socketIndex: Int, configuredMaxBytes: Int): Int? = lock.withLock {
        val safeMax = configuredMaxBytes.coerceIn(512 * 1024, 16 * 1024 * 1024)
        val socket = sockets[socketIndex]
        val group = groups[socket.groupIndex]
        if (group.name == NetInterfaceDiscoverer.USB_ADB_NAME) {
            return@withLock minOf(safeMax, 1 * 1024 * 1024)
        }
        if (socket.blocksSent < 2) {
            return@withLock null
        }
        return@withLock when {
            socket.ewmaBlockMs > 45.0 -> 256 * 1024
            socket.ewmaBlockMs > 18.0 -> minOf(safeMax, 1 * 1024 * 1024)
            else -> safeMax.coerceAtLeast(2 * 1024 * 1024).coerceAtMost(8 * 1024 * 1024)
        }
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

                if (groups.size <= 1) {
                    pending.removeFirst()
                    inFlightOffsets.add(head.offset)
                    group.inFlight++
                    return head
                }

                val now = clockNs()
                if (group.retired) return ContinuousStreamBlock.END_POINT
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

                // Rule A: Tail Straggler Guard — let fast links drain the tail.
                if (producerDone && !isFast && pending.size <= totalFastSockets * 2) {
                    // EOF is irreversible. Exclude this group from later rankings
                    // so a rate reversal cannot retire the last live sender.
                    group.retired = true
                    cv.signalAll()
                    return ContinuousStreamBlock.END_POINT
                }

                // Rule B: Queue-Pressure + Span-Budget Gate for slower link groups.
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
                    if (predictedSpan > (maxSpanBytes * 7L) / 10L) {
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
                    } else {
                        val maxInFlight = when {
                            predictedSpan > (maxSpanBytes * 4L) / 10L -> 1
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
                group.inFlight++
                if (group.windowStartNs == 0L) {
                    group.windowStartNs = now
                }
                group.lastDispatchedNs = now
                return head
            }
        }
    }
}
