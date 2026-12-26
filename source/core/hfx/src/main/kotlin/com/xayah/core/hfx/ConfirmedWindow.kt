package com.xayah.core.hfx

import top.weixiansen574.hybridfilexfer.core.FileBlock
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal class StreamProtocolError(message: String) : IOException(message)

/**
 * One 1 MiB allocation per original block. A cumulative ACK is independent of
 * socket completion: a late writer may still be reading the same native data.
 * Only the last owner may return the allocation to the producer.
 */
internal class ConfirmedWindow(
    private val pool: LinkedBlockingDeque<ByteBuffer>,
    capacity: Int,
    private val clock: () -> Long = System::nanoTime,
) {
    class Frame(val offset: Long, val size: Int, val data: ByteBuffer) {
        var writers = 0
        var acknowledged = false
        var attempts = 0
        var lane = -1
        var since = 0L
    }

    private class Group(val name: String) {
        val usb = NewLinkChannelResolver.isUsbTetherInterface(name)
        val priority = usb || name == NetInterfaceDiscoverer.USB_ADB_NAME
        var count = 0
        var limit = 0
        var busy = 0
        var bytes = 0L
        var sampleBytes = 0L
        var lastCut = 0L
        var probeAfter = 0L
        var quietUntil = 0L
        var rate = 0L
    }

    private class Lane(val name: String, val group: Group) {
        var writing: Frame? = null
        var stalled = false
        var started = 0L
        var cooldown = 0L
        var latencyMs = if (group.priority) 20L else 70L
        var peakMs = 0L
        var slowWrites = 0
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val retained = ArrayDeque<Frame>()
    private val unsent = ArrayDeque<Frame>()
    private var lanes = emptyList<Lane>()
    private var groups = emptyList<Group>()
    private val ceiling = minOf(128, capacity)
    private val floor = minOf(24, ceiling)
    private var window = minOf(48, ceiling)
    private var limitChanged = 0L
    private var lastAck = 0L
    private var lastTick = 0L
    private var eofSince: Long? = null
    private var fastRescueUntil = 0L
    private var previousDrops: Long? = null
    private var dropCuts = 0
    private var running = false
    private var finished = false
    private var dispatched = 0L
    private var highWater = 0L
    private var retries = 0L
    private var rescued = 0L
    @Volatile var produced = 0L
        private set
    @Volatile var confirmed = 0L
        private set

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
    fun begin(names: List<String>, prefix: Long) = lock.withLock {
        if (prefix < confirmed || prefix > highWater || prefix % BLOCK != 0L) {
            throw StreamProtocolError("电脑续传位置无效，已停止写入")
        }
        discardThrough(prefix)
        val byName = linkedMapOf<String, Group>()
        lanes = names.map { name ->
            val base = channelLinkGroup(name)
            val group = byName.getOrPut(base) { Group(base) }
            group.count++
            Lane(name, group)
        }
        groups = byName.values.toList()
        val now = clock()
        groups.forEach {
            it.limit = minOf(it.count, if (it.priority) 6 else 2)
            it.quietUntil = now + 750 * MS
        }
        unsent.clear()
        for (frame in retained) {
            check(frame.writers == 0)
            frame.attempts = 0
            frame.lane = -1
            unsent.addLast(frame)
        }
        dispatched = prefix
        lastAck = now
        lastTick = now
        eofSince = null
        fastRescueUntil = 0L
        previousDrops = null
        limitChanged = now
        running = true
        changed.signalAll()
    }

    private fun discardThrough(prefix: Long) {
        while (retained.isNotEmpty() && retained.first().offset < prefix) {
            val frame = retained.removeFirst()
            check(frame.offset + frame.size <= prefix)
            frame.acknowledged = true
            if (frame.writers == 0) pool.add(frame.data)
        }
        confirmed = prefix
    }

    fun acknowledge(prefix: Long, final: Boolean = false) = lock.withLock {
        if (prefix < confirmed || prefix > dispatched ||
            (!final && prefix % BLOCK != 0L) || (final && (!finished || prefix != produced))) {
            throw StreamProtocolError("电脑确认的连续写入长度异常")
        }
        if (prefix > confirmed) {
            val now = clock()
            val first = retained.first()
            if (first.attempts > 1) {
                rescued++
                // Several frames can be queued behind the same stalled TCP
                // write. Avoid paying a full timeout for every adjacent gap.
                fastRescueUntil = now + 300 * MS
            }
            discardThrough(prefix)
            lastAck = now
            if (window < ceiling && now - limitChanged > 250 * MS) {
                window = minOf(ceiling, window + 8)
                limitChanged = now
            }
            changed.signalAll()
        }
    }

    private fun throttle(lane: Lane, now: Long) {
        lane.slowWrites++
        lane.cooldown = now + (250L shl minOf(lane.slowWrites, 4)) * MS
        val group = lane.group
        if (now - group.lastCut >= 400 * MS || group.lastCut == 0L) {
            group.limit = maxOf(1, (group.limit + 1) / 2)
            group.lastCut = now
            group.quietUntil = now + 1500 * MS
        }
    }

    private fun assign(lane: Lane, index: Int, frame: Frame, now: Long): Frame {
        frame.attempts++
        frame.lane = index
        frame.since = now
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
        while (running) {
            // Wait for all full-block ACKs, including the final short batch,
            // before emitting EOF. A partial tail is acknowledged by event 1.
            if (finished && unsent.isEmpty() && dispatched - confirmed < BLOCK) {
                if (eofSince == null) eofSince = clock()
                return null
            }
            val now = clock()
            val head = retained.firstOrNull()
            if (head != null && head.attempts in 1..2 && head.lane != index &&
                lane.cooldown <= now && head.size.toLong() == BLOCK) {
                val old = lanes[head.lane]
                val delay = (old.latencyMs * 3).coerceIn(180L, 800L) * head.attempts
                val adjacent = now < fastRescueUntil && head.attempts == 1
                if (now - head.since >= delay * MS && (adjacent || now - lastAck >= 120 * MS) &&
                    (group !== old.group || groups.size == 1 || now - head.since >= (delay + 60) * MS)) {
                    // Rescue the gap even when the normal send window is full.
                    throttle(old, now)
                    if (old.group !== group) old.group.probeAfter = now + 300 * MS
                    window = maxOf(floor, window / 2)
                    limitChanged = now
                    retries++
                    return assign(lane, index, head, now)
                }
            }
            if (unsent.isNotEmpty() && dispatched - confirmed < window * BLOCK &&
                lane.cooldown <= now && group.busy < group.limit && group.probeAfter <= now) {
                // Keep a low-latency lane available for small archives. A slow
                // interface must still be able to drain the entire queue alone.
                val preferPrimary = !group.priority && unsent.size < 3 && lanes.any {
                    it.group.priority && it.group.busy < it.group.limit &&
                        it.writing == null && it.cooldown <= now && it.group.probeAfter <= now
                }
                if (!preferPrimary) {
                    val frame = unsent.removeFirst()
                    check(frame.offset == dispatched)
                    if (confirmed == dispatched) lastAck = now
                    dispatched += frame.size
                    highWater = maxOf(highWater, dispatched)
                    return assign(lane, index, frame, now)
                }
            }
            // Watchdog ticks wake idle lanes for cooldown expiry and rescue.
            changed.await()
        }
        null
    }

    fun release(index: Int, frame: Frame, success: Boolean) = lock.withLock {
        val lane = lanes[index]
        check(lane.writing === frame)
        lane.writing = null
        if (!lane.stalled) lane.group.busy--
        frame.writers--
        if (frame.acknowledged && frame.writers == 0) pool.add(frame.data)
        if (success && running) {
            val now = clock()
            val spent = ((now - lane.started) / MS).coerceAtLeast(1)
            if (spent > maxOf(250L, lane.latencyMs * 4)) {
                throttle(lane, now)
            } else if (spent < 100) {
                lane.slowWrites = maxOf(0, lane.slowWrites - 1)
            }
            lane.latencyMs = (lane.latencyMs * 7 + minOf(spent, 1000L)) / 8
            lane.peakMs = maxOf(lane.peakMs, spent)
            lane.group.bytes += frame.size
            if (unsent.isNotEmpty()) changed.signalAll()
        }
    }

    /** No timeout for a quiet producer. Only time data already handed to a socket. */
    fun tick(usbDrops: Long? = null): String? = lock.withLock {
        if (!running) return null
        val now = clock()
        // Snapshot is acquired asynchronously. Never do a Binder call here.
        // Ignore counter resets on USB re-enumeration and small isolated drops.
        val baseline = previousDrops
        previousDrops = usbDrops
        if (baseline != null && usbDrops != null && usbDrops - baseline >= 128) {
            for (group in groups) if (group.usb) {
                group.limit = maxOf(1, group.limit - maxOf(1, group.limit / 3))
                group.lastCut = now
                group.quietUntil = now + 3_000 * MS
                dropCuts++
            }
        }
        eofSince?.let { if (now - it >= 30_000 * MS) return "eof_timeout" }
        for (lane in lanes) {
            if (lane.writing == null) continue
            val age = (now - lane.started) / MS
            if (age >= 12_000) return "write_timeout"
            if (!lane.stalled && age > maxOf(250L, lane.latencyMs * 4)) {
                // A blocked writer must not consume the last permitted slot.
                // Its buffer is still pinned until the actual write unwinds.
                lane.stalled = true
                lane.group.busy--
                throttle(lane, now)
            }
        }
        if (dispatched > confirmed && now - lastAck >= 20_000 * MS) return "ack_timeout"
        if (now - lastTick >= 500 * MS) {
            for (group in groups) {
                val sample = (group.bytes - group.sampleBytes) * 1_000_000_000L / (now - lastTick)
                group.sampleBytes = group.bytes
                group.rate = sample
                if (now >= group.quietUntil && sample >= 4 * BLOCK && group.limit < group.count) {
                    group.limit++
                    group.quietUntil = now + 750 * MS
                }
            }
            lastTick = now
        }
        if (unsent.isNotEmpty() || dispatched > confirmed) changed.signalAll()
        null
    }

    fun summary(): String = lock.withLock {
        val now = clock()
        val oldest = lanes.filter { it.writing != null }.minByOrNull { it.started }
        val age = if (oldest == null) 0L else (now - oldest.started) / MS
        val slowestMs = maxOf(age, lanes.maxOfOrNull { it.peakMs } ?: 0L)
        lanes.forEach { it.peakMs = 0 }
        val gap = retained.firstOrNull()?.takeIf { it.attempts != 0 }
        val groupsText = groups.joinToString(" ") {
            "${it.name}(active=${it.busy}/${it.limit}/${it.count},wireMiBs=${it.rate / BLOCK},sentMiB=${it.bytes / BLOCK})"
        }
        "ackMiB=${confirmed / BLOCK} pending=${unsent.size} windowMiB=${(dispatched - confirmed) / BLOCK}/$window " +
            "gapMs=${if (gap == null) 0 else (now - gap.since) / MS} oldest=${oldest?.name ?: "-"} " +
            "writeMs=$age maxWriteMs=$slowestMs retry=$retries recovered=$rescued dropCuts=$dropCuts $groupsText"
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
