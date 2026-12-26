package com.xayah.core.hfx

import top.weixiansen574.hybridfilexfer.core.FileBlock
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs

internal class StreamProtocolError(message: String) : IOException(message)

data class UsbDropSample(val seq: Long, val totalDrops: Long)

/**
 * One 1 MiB allocation per original block. A cumulative ACK is independent of
 * socket completion: a late writer may still be reading the same native data.
 * Only the last owner may return the allocation to the producer.
 */
internal class ConfirmedWindow(
    private val pool: LinkedBlockingDeque<ByteBuffer>,
    private val capacity: Int,
    private val clock: () -> Long = System::nanoTime,
) {
    class Frame(val offset: Long, val size: Int, val data: ByteBuffer) {
        var writers = 0
        var acknowledged = false
        var attempts = 0
        var lane = -1
        var since = 0L
        var sentNs = 0L
        @Volatile var crc32 = 0
        @Volatile var hasCrc32 = false
    }

    data class TickResult(
        val fatalReason: String? = null,
        val retiredLanes: List<Int> = emptyList(),
    )

    private class Group(val name: String) {
        val usb = NewLinkChannelResolver.isUsbTetherInterface(name)
        val priority = usb || name == NetInterfaceDiscoverer.USB_ADB_NAME
        var count = 0
        var aliveCount = 0
        var limit = 0
        var busy = 0
        var bytes = 0L
        var sampleBytes = 0L
        var lastCut = 0L
        var lastCutReason = "none"
        var quietUntil = 0L
        var rate = 0L
        var ackEwmaMs = if (priority) 60L else 180L
        var ackDevMs = if (priority) 30L else 90L
        var writeEwmaMs = if (priority) 15L else 60L
        var dropStreak = 0
        var dropHoldUntil = 0L
        var paceIntervalNs = 0L
        var lastDispatchNs = 0L
        var stallCount = 0L
        val recentStallLanes = LinkedHashMap<Int, Long>()
    }

    private class Lane(val index: Int, val name: String, val group: Group) {
        var writing: Frame? = null
        var stalled = false
        var alive = true
        var retired = false
        var started = 0L
        var cooldown = 0L
        var latencyMs = if (group.priority) 20L else 70L
        var latencyDevMs = if (group.priority) 10L else 35L
        var peakMs = 0L
        var slowWrites = 0
        var stallCount = 0L
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val retained = ArrayDeque<Frame>()
    private val unsent = ArrayDeque<Frame>()
    private var lanes = emptyList<Lane>()
    private var groups = emptyList<Group>()
    private var supportsLaneIsolation = false
    private var ceiling = minOf(128, capacity)
    private var floor = minOf(32, ceiling)
    private var window = minOf(64, ceiling)
    private var limitChanged = 0L
    private var lastAck = 0L
    private var lastTick = 0L
    private var eofSince: Long? = null
    private var fastRescueUntil = 0L
    private var previousDrops: Long? = null
    private var previousDropSeq = -1L
    private var dropCuts = 0
    private var laneDrops = 0
    private var running = false
    private var finished = false
    private var dispatched = 0L
    private var highWater = 0L
    private var retries = 0L
    private var lastSampleRetries = 0L
    private var rescued = 0L
    private var lastProducedSample = 0L
    private var lastProducedSampleNs = 0L
    private var waitPoolNs = 0L
    private var waitReadNs = 0L
    private var waitWindowNs = 0L
    @Volatile var produced = 0L
        private set
    @Volatile var confirmed = 0L
        private set

    fun addProducerWait(poolNs: Long, readNs: Long) = lock.withLock {
        waitPoolNs += poolNs
        waitReadNs += readNs
    }

    fun offer(data: ByteBuffer, size: Int) = lock.withLock {
        val frame = Frame(produced, size, data)
        retained.addLast(frame)
        unsent.addLast(frame)
        produced += size
        if (running) changed.signalAll()
    }

    fun finish() = lock.withLock {
        finished = true
        changed.signalAll()
    }

    /** Called with all previous socket workers joined. The producer may be ahead. */
    fun begin(
        names: List<String>,
        prefix: Long,
        laneIsolation: Boolean = false,
        maxWindowBlocks: Int = 128,
    ) = lock.withLock {
        if (prefix < confirmed || prefix > highWater || prefix % BLOCK != 0L) {
            throw StreamProtocolError("电脑续传位置无效，已停止写入")
        }
        discardThrough(prefix)
        supportsLaneIsolation = laneIsolation
        ceiling = minOf(maxWindowBlocks.coerceIn(32, 192), capacity)
        floor = minOf(32, ceiling)
        window = window.coerceIn(floor, ceiling)
        if (window < minOf(64, ceiling)) {
            window = minOf(64, ceiling)
        }
        val byName = linkedMapOf<String, Group>()
        lanes = names.mapIndexed { idx, name ->
            val base = channelLinkGroup(name)
            val group = byName.getOrPut(base) { Group(base) }
            group.count++
            group.aliveCount++
            Lane(idx, name, group)
        }
        groups = byName.values.toList()
        val now = clock()
        groups.forEach {
            it.limit = minOf(it.count, if (it.priority) 6 else 3)
            it.quietUntil = now + 750 * MS
        }
        unsent.clear()
        for (frame in retained) {
            check(frame.writers == 0)
            frame.attempts = 0
            frame.lane = -1
            frame.sentNs = 0L
            unsent.addLast(frame)
        }
        dispatched = prefix
        lastAck = now
        lastTick = now
        lastProducedSampleNs = now
        lastProducedSample = produced
        eofSince = null
        fastRescueUntil = 0L
        previousDrops = null
        previousDropSeq = -1L
        limitChanged = now
        running = true
        changed.signalAll()
    }

    private fun discardThrough(prefix: Long, now: Long? = null) {
        while (retained.isNotEmpty() && retained.first().offset < prefix) {
            val frame = retained.removeFirst()
            check(frame.offset + frame.size <= prefix)
            if (now != null && frame.attempts == 1 && frame.lane >= 0 && frame.sentNs > 0L) {
                val lane = lanes.getOrNull(frame.lane)
                if (lane != null) {
                    val rttMs = ((now - frame.sentNs) / MS).coerceIn(1L, 5000L)
                    val group = lane.group
                    val err = rttMs - group.ackEwmaMs
                    group.ackEwmaMs = (group.ackEwmaMs * 7 + rttMs) / 8
                    group.ackDevMs = (group.ackDevMs * 3 + abs(err)) / 4
                }
            }
            frame.acknowledged = true
            if (frame.writers == 0) pool.add(frame.data)
        }
        confirmed = prefix
    }

    fun acknowledge(prefix: Long, final: Boolean = false) = lock.withLock {
        val validTailAck = finished && prefix == produced
        if (prefix < confirmed || prefix > dispatched ||
            (!final && !validTailAck && prefix % BLOCK != 0L) || (final && (!finished || prefix != produced))) {
            throw StreamProtocolError("电脑确认的连续写入长度异常")
        }
        if (prefix > confirmed) {
            val now = clock()
            val first = retained.first()
            if (first.attempts > 1) {
                rescued++
                fastRescueUntil = now + 250 * MS
            }
            discardThrough(prefix, now)
            lastAck = now
            if (window < ceiling && now - limitChanged > 250 * MS) {
                window = minOf(ceiling, window + 8)
                limitChanged = now
            }
            changed.signalAll()
        }
    }

    /**
     * Isolate a single slow lane first. Only cut group concurrency when
     * multiple distinct lanes in the same group stall within 1 second.
     */
    private fun isolateLane(lane: Lane, now: Long, reason: String) {
        lane.slowWrites++
        lane.stallCount++
        val totalAlive = lanes.count { it.alive && !it.retired }
        // Never force the sole surviving lane into a multi-second sleep.
        lane.cooldown = if (totalAlive <= 1) {
            0L
        } else {
            now + minOf(1_200L, 150L shl minOf(lane.slowWrites, 3)) * MS
        }
        val group = lane.group
        group.stallCount++
        group.recentStallLanes[lane.index] = now
        val iter = group.recentStallLanes.entries.iterator()
        while (iter.hasNext()) {
            if (now - iter.next().value > 1_000 * MS) iter.remove()
        }
        if (group.recentStallLanes.size >= 2 && (now - group.lastCut >= 600 * MS || group.lastCut == 0L)) {
            val minLimit = if (group.aliveCount >= 2) 2 else 1
            if (group.limit > minLimit) {
                group.limit = maxOf(minLimit, group.limit - 1)
                group.lastCut = now
                group.lastCutReason = reason
                group.quietUntil = now + 1_200 * MS
            }
            if (group.priority && window > floor && now - limitChanged >= 500 * MS) {
                window = maxOf(floor, window - 8)
                limitChanged = now
            }
        }
    }

    private fun retireLaneLocked(lane: Lane, now: Long) {
        if (lane.retired) return
        lane.retired = true
        lane.alive = false
        val group = lane.group
        group.aliveCount = maxOf(0, group.aliveCount - 1)
        group.limit = minOf(group.limit, group.aliveCount)
        if (lane.writing != null && !lane.stalled) {
            lane.stalled = true
            group.busy = maxOf(0, group.busy - 1)
        }
        group.lastCutReason = "lane_retired:${lane.name}"
        group.quietUntil = now + 1_000 * MS
        laneDrops++
        changed.signalAll()
    }

    fun isLaneRetired(index: Int): Boolean = lock.withLock {
        lanes.getOrNull(index)?.retired == true
    }

    fun retiredLaneIndices(): Set<Int> = lock.withLock {
        lanes.filter { it.retired }.map { it.index }.toSet()
    }

    fun tryRetireFailedLane(index: Int): Boolean = lock.withLock {
        if (!supportsLaneIsolation) return@withLock false
        val lane = lanes.getOrNull(index) ?: return@withLock false
        if (lane.retired) return@withLock true
        val otherAlive = lanes.any { it.index != index && it.alive && !it.retired }
        if (!otherAlive) return@withLock false
        retireLaneLocked(lane, clock())
        true
    }

    private fun assign(lane: Lane, index: Int, frame: Frame, now: Long): Frame {
        frame.attempts++
        frame.lane = index
        frame.since = now
        if (frame.sentNs == 0L) frame.sentNs = now
        frame.writers++
        lane.writing = frame
        lane.stalled = false
        lane.started = now
        lane.group.busy++
        return frame
    }

    fun take(index: Int): Frame? = lock.withLock {
        val lane = lanes[index]
        val group = lane.group
        while (running && lane.alive && !lane.retired) {
            if (finished && unsent.isEmpty()) {
                val readyForEof = if (supportsLaneIsolation) {
                    // HFX3 PC emits event 2 after receiving & CRC-checking a short tail.
                    // Wait until the tail is acknowledged so surviving lanes can rescue it.
                    confirmed == produced
                } else {
                    retained.none { it.size.toLong() == BLOCK } &&
                        (retained.isEmpty() || retained.first().let { head ->
                            head.attempts > 0 && head.writers == 0 &&
                                lanes.getOrNull(head.lane)?.retired != true
                        })
                }
                if (readyForEof) {
                    if (eofSince == null) eofSince = clock()
                    return null
                }
            }
            val now = clock()
            val canBypassCooldown = lanes.none { it.index != index && it.alive && !it.retired && it.cooldown <= now }
            val laneReady = lane.cooldown <= now || canBypassCooldown
            val head = retained.firstOrNull()
            if (head != null && head.attempts in 1..3 && head.lane != index && laneReady) {
                val old = lanes.getOrNull(head.lane)
                if (old != null) {
                    val oldGroup = old.group
                    val immediate = old.retired
                    val baseRto = (oldGroup.ackEwmaMs + 4L * oldGroup.ackDevMs)
                        .coerceIn(if (oldGroup.priority) 240L else 650L, if (oldGroup.priority) 1500L else 3000L)
                    val delayMs = if (immediate) 0L else baseRto * head.attempts
                    val ackStallReqMs = if (oldGroup.priority) 180L else 350L
                    val adjacent = old.stalled && now < fastRescueUntil && head.attempts == 1
                    val groupReady = immediate || (group !== oldGroup) || groups.size == 1 ||
                        (now - head.since >= (delayMs + 80L) * MS)
                    if (immediate || (now - head.since >= delayMs * MS &&
                            (adjacent || now - lastAck >= ackStallReqMs * MS) && groupReady)) {
                        if (!immediate) {
                            // Isolate only the stalled lane; never let a Wi-Fi
                            // retry cut USB concurrency or halve the global window.
                            isolateLane(old, now, "rescue:${old.name}")
                            if (oldGroup.priority && group.priority && window > floor &&
                                now - limitChanged >= 1_000 * MS && oldGroup.recentStallLanes.size >= 2) {
                                window = maxOf(floor, window - 8)
                                limitChanged = now
                            }
                        }
                        retries++
                        return assign(lane, index, head, now)
                    }
                }
            }
            val windowFull = dispatched - confirmed >= window * BLOCK
            if (unsent.isNotEmpty() && !windowFull && laneReady && group.busy < group.limit) {
                val preferPrimary = !group.priority && unsent.size < 3 && lanes.any {
                    it.alive && !it.retired && it.group.priority &&
                        it.group.busy < it.group.limit && it.writing == null && it.cooldown <= now
                }
                if (!preferPrimary) {
                    if (group.paceIntervalNs > 0L) {
                        val elapsed = now - group.lastDispatchNs
                        if (elapsed < group.paceIntervalNs) {
                            changed.awaitNanos((group.paceIntervalNs - elapsed).coerceAtLeast(100_000L))
                            continue
                        }
                    }
                    val frame = unsent.removeFirst()
                    check(frame.offset == dispatched)
                    if (confirmed == dispatched) lastAck = now
                    group.lastDispatchNs = now
                    dispatched += frame.size
                    highWater = maxOf(highWater, dispatched)
                    return assign(lane, index, frame, now)
                }
            }
            val waitStart = now
            changed.await()
            if (windowFull && unsent.isNotEmpty() && group.priority) {
                waitWindowNs += (clock() - waitStart).coerceAtLeast(0L)
            }
        }
        null
    }

    fun release(index: Int, frame: Frame, success: Boolean) = lock.withLock {
        val lane = lanes[index]
        check(lane.writing === frame)
        lane.writing = null
        if (!lane.stalled && lane.group.busy > 0) lane.group.busy--
        frame.writers--
        if (frame.acknowledged && frame.writers == 0) pool.add(frame.data)
        if (success && running && !lane.retired) {
            val now = clock()
            val spent = ((now - lane.started) / MS).coerceAtLeast(1)
            val laneThreshold = maxOf(if (lane.group.priority) 260L else 600L, lane.latencyMs + 4L * lane.latencyDevMs)
            if (spent > laneThreshold) {
                isolateLane(lane, now, "slow_write:${lane.name}")
            } else if (spent < if (lane.group.priority) 120L else 300L) {
                lane.slowWrites = maxOf(0, lane.slowWrites - 1)
            }
            val err = minOf(spent, 1500L) - lane.latencyMs
            lane.latencyMs = (lane.latencyMs * 7 + minOf(spent, 1500L)) / 8
            lane.latencyDevMs = (lane.latencyDevMs * 3 + abs(err)) / 4
            lane.group.writeEwmaMs = (lane.group.writeEwmaMs * 7 + minOf(spent, 1500L)) / 8
            lane.peakMs = maxOf(lane.peakMs, spent)
            lane.group.bytes += frame.size
            if (unsent.isNotEmpty()) changed.signalAll()
        }
    }

    fun recommendedSendBufBytes(index: Int, configuredMaxBytes: Int): Int = lock.withLock {
        val safeMax = configuredMaxBytes.coerceIn(1 * 1024 * 1024, 16 * 1024 * 1024)
        val lane = lanes.getOrNull(index) ?: return@withLock safeMax
        val group = lane.group
        if (group.usb) {
            val now = clock()
            return@withLock when {
                group.dropStreak > 0 || now < group.dropHoldUntil || group.writeEwmaMs > 30L -> 512 * 1024
                group.writeEwmaMs < 12L && group.rate >= 150L * BLOCK -> minOf(safeMax, 2 * 1024 * 1024)
                else -> 1 * 1024 * 1024
            }
        }
        if (group.name == NetInterfaceDiscoverer.USB_ADB_NAME) {
            return@withLock minOf(safeMax, 1 * 1024 * 1024)
        }
        return@withLock if (lane.latencyMs > 60L) 512 * 1024 else minOf(safeMax, 2 * 1024 * 1024)
    }

    /** No timeout for a quiet producer. Only time data already handed to a socket. */
    fun tick(usbDropSample: UsbDropSample? = null): TickResult = lock.withLock {
        if (!running) return TickResult()
        val now = clock()
        if (usbDropSample != null && usbDropSample.seq != previousDropSeq) {
            previousDropSeq = usbDropSample.seq
            val baseline = previousDrops
            val currentDrops = usbDropSample.totalDrops
            previousDrops = currentDrops
            if (baseline != null) {
                val delta = currentDrops - baseline
                when {
                    delta >= 256 -> {
                        for (group in groups) if (group.usb) {
                            val minLimit = if (group.aliveCount >= 2) 2 else 1
                            group.limit = maxOf(minLimit, group.limit - maxOf(1, group.limit / 4))
                            group.dropStreak = minOf(group.dropStreak + 1, 5)
                            group.dropHoldUntil = now + 12_000 * MS
                            group.paceIntervalNs = (group.paceIntervalNs + 1_000_000L).coerceAtMost(3_500_000L)
                            group.lastCut = now
                            group.lastCutReason = "usb_drop+$delta"
                            group.quietUntil = now + 2_000 * MS
                            dropCuts++
                        }
                    }
                    delta in 64..255 -> {
                        for (group in groups) if (group.usb) {
                            group.dropStreak = minOf(group.dropStreak + 1, 5)
                            group.dropHoldUntil = now + 8_000 * MS
                            group.paceIntervalNs = maxOf(group.paceIntervalNs, 1_500_000L)
                        }
                    }
                    delta >= 0 -> {
                        for (group in groups) if (group.usb && now >= group.dropHoldUntil) {
                            if (group.dropStreak > 0) group.dropStreak--
                            group.paceIntervalNs = maxOf(0L, group.paceIntervalNs - 500_000L)
                        }
                    }
                }
            }
        }
        eofSince?.let { if (now - it >= 30_000 * MS) return TickResult(fatalReason = "eof_timeout") }
        val newlyRetired = mutableListOf<Int>()
        for (lane in lanes) {
            if (lane.retired || lane.writing == null) continue
            val age = (now - lane.started) / MS
            if (age >= 12_000) {
                return TickResult(fatalReason = "write_timeout", retiredLanes = newlyRetired)
            }
            if (supportsLaneIsolation && age >= 8_000) {
                val minKeep = maxOf(2, lane.group.count / 2)
                val otherHealthy = lanes.any { it.index != lane.index && it.alive && !it.retired && !it.stalled }
                if (lane.group.aliveCount > minKeep && otherHealthy) {
                    retireLaneLocked(lane, now)
                    newlyRetired.add(lane.index)
                    continue
                }
                if (lane.group.aliveCount <= minKeep && laneDrops > 0) {
                    // Too many lanes in this group have been lost; do a fast
                    // reconnect to restore full multi-channel capacity.
                    return TickResult(fatalReason = "group_degraded", retiredLanes = newlyRetired)
                }
            }
            val stallThresh = maxOf(if (lane.group.priority) 300L else 700L, lane.latencyMs + 4L * lane.latencyDevMs)
            if (!lane.stalled && age > stallThresh) {
                lane.stalled = true
                if (lane.group.busy > 0) lane.group.busy--
                isolateLane(lane, now, "stall:${lane.name}")
            }
        }
        if (dispatched > confirmed && now - lastAck >= 20_000 * MS) {
            return TickResult(fatalReason = "ack_timeout", retiredLanes = newlyRetired)
        }
        if (now - lastTick >= 500 * MS) {
            val dt = (now - lastTick).coerceAtLeast(1L)
            for (group in groups) {
                val sample = (group.bytes - group.sampleBytes) * 1_000_000_000L / dt
                group.sampleBytes = group.bytes
                group.rate = sample
                if (now >= group.quietUntil && group.limit < group.aliveCount &&
                    (sample >= 4 * BLOCK || unsent.size >= group.limit)) {
                    group.limit++
                    group.quietUntil = now + 500 * MS
                }
            }
            lastTick = now
        }
        if (unsent.isNotEmpty() || dispatched > confirmed) changed.signalAll()
        TickResult(retiredLanes = newlyRetired)
    }

    fun summary(): String = lock.withLock {
        val now = clock()
        val prodDt = (now - lastProducedSampleNs).coerceAtLeast(1L)
        val prodMiBs = (produced - lastProducedSample) * 1e9 / prodDt / BLOCK
        lastProducedSample = produced
        lastProducedSampleNs = now
        val wpMs = waitPoolNs / MS
        val wrMs = waitReadNs / MS
        val wwMs = waitWindowNs / MS
        waitPoolNs = 0L
        waitReadNs = 0L
        waitWindowNs = 0L

        val oldest = lanes.filter { !it.retired && it.writing != null }.minByOrNull { it.started }
        val age = if (oldest == null) 0L else (now - oldest.started) / MS
        val intMaxWriteMs = maxOf(age, lanes.maxOfOrNull { it.peakMs } ?: 0L)
        lanes.forEach { it.peakMs = 0 }

        val gap = retained.firstOrNull()?.takeIf { it.attempts != 0 }
        val gapLane = gap?.let { lanes.getOrNull(it.lane)?.name ?: "-" } ?: "-"
        val gapOff = gap?.offset ?: -1L
        val retryDelta = retries - lastSampleRetries
        lastSampleRetries = retries

        val groupsText = groups.joinToString(" ") {
            "${it.name}(act=${it.busy}/${it.limit}/${it.aliveCount}/${it.count},wireMiBs=${it.rate / BLOCK},rtt=${it.ackEwmaMs}ms,paceUs=${it.paceIntervalNs / 1000},stalls=${it.stallCount},cut=${it.lastCutReason})"
        }
        String.format(
            Locale.US,
            "prodMiBs=%.1f waitPoolMs=%d waitReadMs=%d waitWinMs=%d ackMiB=%d pending=%d windowMiB=%d/%d gapOff=%d gapLane=%s gapMs=%d oldest=%s writeMs=%d intMaxWriteMs=%d retry=%d(+%d) recovered=%d laneDrops=%d dropCuts=%d %s",
            prodMiBs,
            wpMs,
            wrMs,
            wwMs,
            confirmed / BLOCK,
            unsent.size,
            (dispatched - confirmed) / BLOCK,
            window,
            gapOff,
            gapLane,
            if (gap == null) 0L else (now - gap.since) / MS,
            oldest?.name ?: "-",
            age,
            intMaxWriteMs,
            retries,
            retryDelta,
            rescued,
            laneDrops,
            dropCuts,
            groupsText,
        )
    }

    fun stop() = lock.withLock {
        running = false
        changed.signalAll()
    }

    /** Only after the reader and every sender have exited. */
    fun recycle() = lock.withLock {
        unsent.clear()
        for (frame in retained) {
            check(frame.writers == 0)
            pool.add(frame.data)
        }
        retained.clear()
    }

    private companion object {
        const val BLOCK = FileBlock.BLOCK_SIZE.toLong()
        const val MS = 1_000_000L
    }
}
