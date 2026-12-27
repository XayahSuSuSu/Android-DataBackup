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

/** One snapshot of cumulative kernel counters, timestamped with System.nanoTime(). */
data class UsbDropSample(val sampledAtNs: Long, val counters: Map<String, Long>, val lowMemory: Boolean = false)

/**
 * One 1 MiB allocation per original block. A cumulative ACK is independent of
 * socket completion: a late writer may still be reading the same native data.
 * Only the last owner may return the allocation to the producer.
 */
internal class ConfirmedWindow(
    private val pool: LinkedBlockingDeque<ByteBuffer>,
    private val capacity: Int,
    private val usbLinks: UsbLinks = UsbLinks(),
    private val clock: () -> Long = System::nanoTime,
) {
    class Frame(val offset: Long, val size: Int, val data: ByteBuffer) {
        var writers = 0
        var acknowledged = false
        var attempts = 0
        var replay = false
        var lane = -1
        var since = 0L
        var sentNs = 0L
        @Volatile var crc32 = 0
        @Volatile var hasCrc32 = false
    }

    data class TickResult(
        val fatalReason: String? = null,
        val retiredLanes: List<Int> = emptyList(),
        val repairLanes: List<Int> = emptyList(),
    )

    private class Group(val name: String) {
        val usb = NewLinkChannelResolver.isUsbTetherInterface(name)
        val priority = usb || name == NetInterfaceDiscoverer.USB_ADB_NAME
        var count = 0
        var minKeep = 1
        var aliveCount = 0
        var limit = 0
        val minLimit: Int
            get() = if (usb && aliveCount >= 4) maxOf(3, aliveCount / 2) else minOf(2, aliveCount)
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
        var dropSampleNs = 0L
        var dropCounter = -1L
        var dropSource = "none"
        var observedDrops = 0L
        var ackBytes = 0L
        var recentAckRate = 0L
        var paceRate = 0L
        var control: UsbLinkControl? = null
        var laneBudget = 0
        var share = UsbLinkControl.Share(Int.MAX_VALUE, 0L, Int.MAX_VALUE, false)
        var adbShare: AdbLinkControl.Share? = null
        val activeLimit: Int get() = minOf(limit, adbShare?.lanes ?: share.lanes)
        var stallCount = 0L
        val recentStallLanes = LinkedHashMap<Int, Long>()
    }

    private class Lane(val index: Int, val name: String, val group: Group) {
        var writing: Frame? = null
        var stalled = false
        var alive = true
        var retired = false
        var replacing = false
        var lastRepair: Long? = null
        var repairs = 0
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
    private var repairable = false
    private var lastRepairRequest: Long? = null
    private var replayPending = false
    private var ceiling = minOf(128, capacity)
    private var floor = minOf(32, ceiling)
    private var window = minOf(64, ceiling)
    private var limitChanged = 0L
    private var lastAck = 0L
    private var lastTick = 0L
    private var eofSince: Long? = null
    private var fastRescueUntil = 0L
    private var dropCuts = 0
    private var laneDrops = 0
    private var running = false
    private var finished = false
    // A short block is only held in PC memory until EOF. Never include it in
    // the resumable, block-aligned checkpoint sent on the next connection.
    private var tailReceived = false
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
    val crcNs = java.util.concurrent.atomic.AtomicLong()
    val sendNs = java.util.concurrent.atomic.AtomicLong()
    // All lanes share one send window. Overlapping waits count once.
    private var windowBlockedSince: Long? = null
    @Volatile var produced = 0L
        private set
    @Volatile var confirmed = 0L
        private set

    fun addProducerWait(poolNs: Long, readNs: Long) = lock.withLock {
        waitPoolNs += poolNs
        waitReadNs += readNs
    }

    fun offer(data: ByteBuffer, size: Int) = lock.withLock {
        check(!finished && size in 1..FileBlock.BLOCK_SIZE)
        val frame = Frame(produced, size, data)
        retained.addLast(frame)
        unsent.addLast(frame)
        produced += size
        // StreamBlockReader only returns a short block at EOF. Publish both
        // facts under the same lock, before a fast peer can acknowledge it.
        if (size < FileBlock.BLOCK_SIZE) finished = true
        if (running) {
            groups.singleOrNull()?.adbShare?.let { if (it.lanes == 0) usbLinks.adb.activate(it, clock()) }
            changed.signalAll()
        }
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
        negotiatedCounts: Map<String, Int> = emptyMap(),
        usbLaneBudget: Int = 0,
        repairable: Boolean = false,
        adaptiveAdb: Boolean = false,
    ) = lock.withLock {
        if (prefix < confirmed || prefix > highWater || prefix % BLOCK != 0L) {
            throw StreamProtocolError("电脑续传位置无效，已停止写入")
        }
        discardThrough(prefix)
        supportsLaneIsolation = laneIsolation
        this.repairable = repairable
        lastRepairRequest = null
        replayPending = false
        tailReceived = false
        ceiling = minOf(maxWindowBlocks.coerceIn(32, 192), capacity)
        floor = minOf(32, ceiling)
        window = window.coerceIn(floor, ceiling)
        if (window < minOf(64, ceiling)) {
            window = minOf(64, ceiling)
        }
        leaveLinks()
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
            // Keep the handshake baseline even after earlier archives pruned
            // sockets. A secondary link must not take down a healthy primary.
            val original = negotiatedCounts[it.name] ?: it.count
            it.minKeep = if (!it.priority && groups.any { g -> g.priority }) 0
                else minOf(original, maxOf(2, (original + 1) / 2))
            it.limit = minOf(it.count, if (it.priority) 6 else 3)
            if (groups.size == 1 && it.name == NetInterfaceDiscoverer.USB_ADB_NAME &&
                (adaptiveAdb || usbLaneBudget > 0)) {
                it.laneBudget = usbLaneBudget.takeIf { budget -> budget > 0 } ?: original
                it.limit = it.count
                it.adbShare = usbLinks.adb.join(now, adaptiveAdb, it.laneBudget, it.count)
            }
            if (it.usb) {
                val link = usbLinks.get(it.name)
                it.control = link
                it.laneBudget = usbLaneBudget
                link.join(it, now)
                it.share = link.update(it, now, false, usbLaneBudget)
                it.paceRate = it.share.rate
            }
            it.dropSampleNs = now
            it.quietUntil = now + 750 * MS
        }
        unsent.clear()
        for (frame in retained) {
            check(frame.writers == 0)
            frame.attempts = 0
            frame.replay = false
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
        limitChanged = now
        running = true
        changed.signalAll()
    }

    private fun discardThrough(prefix: Long, now: Long? = null) {
        while (retained.isNotEmpty() && retained.first().offset < prefix) {
            val frame = retained.removeFirst()
            check(frame.offset + frame.size <= prefix)
            if (now != null && frame.lane >= 0) {
                val group = lanes[frame.lane].group
                if (group.adbShare != null) usbLinks.adb.acknowledge(frame.size, now)
                // A cumulative ACK credits this frame exactly once. After a
                // replay we still know the interface on a USB-only link, but
                // neither the winning socket nor a reliable RTT.
                if (frame.attempts == 1 || (groups.size == 1 && group.usb)) {
                    group.ackBytes += frame.size
                    group.control?.acknowledge(frame.size, now)
                }
                if (frame.attempts == 1 && frame.sentNs > 0L) {
                    val rttMs = ((now - frame.sentNs) / MS).coerceIn(1L, 5000L)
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
        val shortReceipt = !final && prefix % BLOCK != 0L
        if (prefix < confirmed || prefix > dispatched ||
            (shortReceipt && !supportsLaneIsolation) ||
            ((shortReceipt || final) && (!finished || prefix != produced))) {
            throw StreamProtocolError("电脑确认的连续写入长度异常")
        }
        val checkpoint = if (shortReceipt) prefix - prefix % BLOCK else prefix
        if (shortReceipt && !tailReceived) {
            tailReceived = true
            lastAck = clock()
            changed.signalAll()
        }
        if (checkpoint > confirmed) {
            val now = clock()
            val first = retained.first()
            if (first.attempts > 1) {
                rescued++
                fastRescueUntil = now + 250 * MS
            }
            discardThrough(checkpoint, now)
            lastAck = now
            if (window < ceiling && now - limitChanged > 250 * MS) {
                window = minOf(ceiling, window + 8)
                limitChanged = now
            }
            if (dispatched - confirmed < window * BLOCK) finishWindowWait(now)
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
            group.lastCut = now
            if (group.limit > group.minLimit) {
                group.limit--
                group.lastCutReason = reason
                group.quietUntil = maxOf(group.quietUntil, now + 1_200 * MS)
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

    fun beginRepair(index: Int): Boolean = lock.withLock {
        val lane = lanes[index]
        if (!running || !repairable || lane.retired || eofSince != null || lane.repairs >= 16) return@withLock false
        lane.replacing = true
        lane.stalled = true
        lane.repairs++
        // A successful kernel write need not have reached the peer. Requeue
        // only still unconfirmed frames from this socket, in offset order.
        for (frame in retained) if (frame.lane == index) {
            frame.replay = true
            replayPending = true
        }
        changed.signalAll()
        true
    }

    fun finishRepair(index: Int) = lock.withLock {
        val lane = lanes[index]
        lane.stalled = false
        lane.replacing = false
        lane.cooldown = 0
        lane.slowWrites = 0
        lane.lastRepair = clock()
        lane.group.lastCutReason = "rebuilt:${lane.name}"
        changed.signalAll()
    }

    fun shouldSendEof(index: Int): Boolean = lock.withLock {
        running && eofSince != null && !lanes[index].retired
    }

    fun retiredLaneIndices(): Set<Int> = lock.withLock {
        lanes.filter { it.retired }.map { it.index }.toSet()
    }

    private fun canRetire(lane: Lane): Boolean =
        lane.group.aliveCount > lane.group.minKeep &&
            lanes.any { it !== lane && it.alive && !it.retired && !it.stalled }

    fun tryRetireFailedLane(index: Int): Boolean = lock.withLock {
        if (!running || !supportsLaneIsolation) return@withLock false
        val lane = lanes.getOrNull(index) ?: return@withLock false
        if (lane.retired) return@withLock true
        if (!canRetire(lane)) return@withLock false
        retireLaneLocked(lane, clock())
        true
    }

    private fun assign(lane: Lane, index: Int, frame: Frame, now: Long): Frame {
        frame.replay = false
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
            if (lane.replacing) throw IOException("补建阻塞的数据通道")
            if (finished && unsent.isEmpty()) {
                val readyForEof = if (supportsLaneIsolation) {
                    // HFX3 PC emits event 2 after receiving & CRC-checking a short tail.
                    // Wait until the tail is acknowledged so surviving lanes can rescue it.
                    confirmed == produced || tailReceived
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
            val laneReady = lane.cooldown <= now || lanes.none {
                it !== lane && it.alive && !it.retired && it.cooldown <= now &&
                    !it.replacing && it.writing == null && it.group.busy < it.group.activeLimit
            }
            val head = retained.firstOrNull()
            if (!tailReceived && head != null && head.replay && laneReady) {
                retries++
                return assign(lane, index, head, now)
            }
            if (!tailReceived && head != null && head.attempts in 1..3 && head.lane != index && laneReady) {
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
            val flight = if (groups.size == 1) minOf(window, group.share.flight) else window
            val windowFull = dispatched - confirmed >= flight * BLOCK
            // Park spare sockets, rather than filling every socket's kernel queue
            // in rotation. A stalled lane can still be bypassed or rescued above.
            val eligible = (group.laneBudget == 0 && !group.share.draining) || lanes.count {
                it.index < index && it.group === group && !it.retired && !it.stalled && it.cooldown <= now
            } < group.activeLimit
            if (replayPending && laneReady && eligible && group.busy < group.activeLimit && !tailReceived) {
                val missing = retained.firstOrNull { it.replay }
                if (missing != null) {
                    retries++
                    return assign(lane, index, missing, now)
                }
                replayPending = false
            }
            if (unsent.isNotEmpty() && !windowFull && laneReady && eligible && group.busy < group.activeLimit) {
                val preferPrimary = !group.priority && unsent.size < 3 && lanes.any {
                    it.alive && !it.retired && it.group.priority &&
                        it.group.busy < it.group.activeLimit && it.writing == null && it.cooldown <= now
                }
                if (!preferPrimary) {
                    val wait = group.control?.reserve(now) ?: 0L
                    if (wait > 0L) {
                        changed.awaitNanos(wait)
                        continue
                    }
                    val frame = unsent.removeFirst()
                    check(frame.offset == dispatched)
                    if (confirmed == dispatched) lastAck = now
                    dispatched += frame.size
                    highWater = maxOf(highWater, dispatched)
                    return assign(lane, index, frame, now)
                }
            }
            if (windowFull && unsent.isNotEmpty() && windowBlockedSince == null) {
                windowBlockedSince = now
            }
            changed.await()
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
                group.share.draining -> 256 * 1024
                now < group.dropHoldUntil || group.writeEwmaMs > 30L -> 512 * 1024
                group.writeEwmaMs < 12L && group.rate >= 150L * BLOCK -> minOf(safeMax, 2 * 1024 * 1024)
                else -> 1 * 1024 * 1024
            }
        }
        if (group.name == NetInterfaceDiscoverer.USB_ADB_NAME) {
            return@withLock minOf(safeMax, 1 * 1024 * 1024)
        }
        return@withLock if (lane.latencyMs > 60L) 512 * 1024 else minOf(safeMax, 2 * 1024 * 1024)
    }

    private fun observeDrops(group: Group, direct: UsbDropSample, fallback: UsbDropSample?, now: Long) {
        // The same cached root sample can be returned for several seconds. Never mix
        // interfaces, move the counter backwards in time, or replay a previous archive.
        val local = direct.counters[group.name]
        val sample = if (local != null) direct else fallback ?: return
        if (sample.sampledAtNs <= group.dropSampleNs) return
        val count = local ?: sample.counters[group.name] ?: return
        if (count < 0) return
        val source = if (local != null) "sysfs" else "root"
        group.control?.sample(sample.sampledAtNs, count, source, sample.lowMemory, now)
        val baseline = group.dropCounter
        val reset = group.dropSource != source || count < baseline
        group.dropSampleNs = sample.sampledAtNs
        group.dropCounter = count
        group.dropSource = source
        if (reset) return

        val delta = count - baseline
        group.observedDrops += delta
        if (delta < 32) {
            if (now >= group.dropHoldUntil && group.dropStreak > 0) group.dropStreak--
            return
        }
        val severe = delta >= 128
        group.dropStreak = minOf(group.dropStreak + 1, 5)
        val holdMs = 8_000L + if (severe) group.dropStreak * 1_000L else 0L
        group.dropHoldUntil = maxOf(group.dropHoldUntil, now + holdMs * MS)
        if (severe) {
            // Keep healthy USB connections available while a replacement
            // is being negotiated. Congestion is paced at the interface.
            if (repairable) {
                group.lastCutReason = "usb_drop+$delta"
                dropCuts++
                return
            }
            if (group.limit > group.minLimit) {
                group.limit = maxOf(group.minLimit, group.limit - maxOf(1, group.limit / 4))
            }
            group.lastCut = now
            group.lastCutReason = "usb_drop+$delta"
            group.quietUntil = maxOf(group.quietUntil, now + 2_000 * MS)
            dropCuts++
        }
    }

    /** No timeout for a quiet producer. Only time data already handed to a socket. */
    fun tick(direct: UsbDropSample? = null, fallback: UsbDropSample? = null): TickResult = lock.withLock {
        if (!running) return TickResult()
        val now = clock()
        if (direct != null) {
            for (group in groups) if (group.usb && group.aliveCount > 0) {
                observeDrops(group, direct, fallback, now)
            }
        }
        for (group in groups) {
            group.adbShare?.let { share ->
                usbLinks.adb.update(share, now, produced > confirmed,
                    unsent.isNotEmpty() || dispatched - confirmed >= 2 * BLOCK,
                    dispatched > confirmed && now - lastAck >= 1_000 * MS)
            }
            val link = group.control ?: continue
            // A slow packer or a quiet connection is not a transport stall.
            val stalled = now - lastAck >= 800 * MS && dispatched > confirmed && lanes.any {
                it.group === group && !it.retired && it.writing != null && now - it.started >= 800 * MS
            }
            group.share = link.update(group, now, stalled, group.laneBudget)
            group.paceRate = group.share.rate
        }
        eofSince?.let { if (now - it >= 30_000 * MS) return TickResult(fatalReason = "eof_timeout") }
        val newlyRetired = mutableListOf<Int>()
        val repairs = mutableListOf<Int>()
        for (lane in lanes) {
            if (lane.retired || lane.writing == null) continue
            val age = (now - lane.started) / MS
            // A stalled 1 MiB write should not strand the other lanes. Replace
            // one connection at a time and let spare senders carry the traffic.
            if (repairable && !lane.replacing && age >= 1_200 && eofSince == null &&
                lane.lastRepair?.let { now - it >= 3_000 * MS } != false &&
                lastRepairRequest?.let { now - it >= 350 * MS } != false &&
                lane.repairs < 16 && lanes.any { it !== lane && !it.retired && !it.replacing }) {
                lane.replacing = true
                lastRepairRequest = now
                repairs.add(lane.index)
                continue
            }
            if (age >= 12_000) {
                return TickResult(fatalReason = "write_timeout", retiredLanes = newlyRetired)
            }
            if (supportsLaneIsolation && !repairable && age >= 10_000) {
                if (canRetire(lane) && now - lastAck < 1_000 * MS) {
                    retireLaneLocked(lane, now)
                    newlyRetired.add(lane.index)
                    continue
                }
                if (lane.group.aliveCount <= lane.group.minKeep &&
                    !tailReceived && dispatched > confirmed && now - lastAck >= 3_000 * MS) {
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
        if (!tailReceived && dispatched > confirmed && now - lastAck >= 6_000 * MS) {
            val usbLanes = lanes.filter { it.group.usb && it.alive && !it.retired }
            val stuckUsb = usbLanes.count { it.writing != null && (now - it.started) / MS >= 4_500L }
            val allStalled = usbLanes.isNotEmpty() && usbLanes.all { it.writing != null && it.stalled }
            if (stuckUsb >= 2 || allStalled) {
                return TickResult(fatalReason = "group_stalled", retiredLanes = newlyRetired)
            }
        }
        if (!tailReceived && dispatched > confirmed && now - lastAck >= 20_000 * MS) {
            return TickResult(fatalReason = "ack_timeout", retiredLanes = newlyRetired)
        }
        if (now - lastTick >= 500 * MS) {
            val dt = (now - lastTick).coerceAtLeast(1L)
            for (group in groups) {
                val sample = (group.bytes - group.sampleBytes) * 1_000_000_000L / dt
                group.sampleBytes = group.bytes
                group.rate = sample
                if (group.usb) {
                    val ackRate = (group.ackBytes / BLOCK) * 1_000_000_000L / dt
                    group.ackBytes = 0L
                    val backlogged = unsent.isNotEmpty() || group.busy >= group.limit
                    val faster = ackRate > group.recentAckRate && (group.recentAckRate > 0 || ackRate >= 128)
                    if (ackRate > 0 && (backlogged || faster)) {
                        group.recentAckRate = maxOf(ackRate, group.recentAckRate * 31 / 32)
                    }
                }
                if (now >= group.quietUntil && group.limit < group.aliveCount &&
                    (sample >= 4 * BLOCK || unsent.size >= group.limit)) {
                    group.limit++
                    group.quietUntil = now + 500 * MS
                }
            }
            lastTick = now
        }
        if (unsent.isNotEmpty() || dispatched > confirmed) changed.signalAll()
        TickResult(retiredLanes = newlyRetired, repairLanes = repairs)
    }

    private fun finishWindowWait(now: Long) {
        val since = windowBlockedSince ?: return
        waitWindowNs += (now - since).coerceAtLeast(0L)
        windowBlockedSince = null
    }

    fun summary(): String = lock.withLock {
        val now = clock()
        val prodDt = (now - lastProducedSampleNs).coerceAtLeast(1L)
        val prodMiBs = (produced - lastProducedSample) * 1e9 / prodDt / BLOCK
        lastProducedSample = produced
        lastProducedSampleNs = now
        val wpMs = waitPoolNs / MS
        val wrMs = waitReadNs / MS
        if (windowBlockedSince != null) {
            finishWindowWait(now)
            windowBlockedSince = now
        }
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
            val paceUs = if (it.paceRate > 0) 1_000_000L / it.paceRate else 0L
            val drops = if (it.usb) ",dropSrc=${it.dropSource},txDrops=${it.observedDrops}" else ""
            "${it.name}(act=${it.busy}/${it.activeLimit}/${it.aliveCount}/${it.count},minKeep=${it.minKeep},wireMiBs=${it.rate / BLOCK},rtt=${it.ackEwmaMs}ms,paceUs=$paceUs,paceMiBs=${it.paceRate},ackRefMiBs=${it.recentAckRate}$drops,stalls=${it.stallCount},drain=${it.share.draining},cut=${it.lastCutReason})"
        }
        val adbStats = if (groups.any { it.adbShare != null }) {
            " ${usbLinks.adb.summary()} crcWorkerMs=${crcNs.getAndSet(0L) / MS} sendWorkerMs=${sendNs.getAndSet(0L) / MS}"
        } else ""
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
            groupsText + adbStats,
        )
    }

    private fun leaveLinks() {
        groups.forEach { group ->
            group.control?.leave(group, clock())
            group.adbShare?.let { usbLinks.adb.leave(it, clock()) }
        }
    }

    fun stop() = lock.withLock {
        finishWindowWait(clock())
        leaveLinks()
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
