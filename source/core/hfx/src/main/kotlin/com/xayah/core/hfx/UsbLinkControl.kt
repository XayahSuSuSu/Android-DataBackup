package com.xayah.core.hfx

import java.util.concurrent.ConcurrentHashMap

/** One controller per physical interface, shared by the archives of a connection. */
internal class UsbLinks {
    val adb = AdbLinkControl()
    private val links = ConcurrentHashMap<String, UsbLinkControl>()
    fun get(name: String): UsbLinkControl = links.getOrPut(name) { UsbLinkControl() }
}

/** Never call back into a window here. Each window owns its lock before entering this one. */
internal class UsbLinkControl {
    data class Share(val lanes: Int, val rate: Long, val flight: Int, val draining: Boolean)

    private val active = linkedSetOf<Any>()
    private var emptySince: Long? = null
    private var measuredAt = 0L
    private var ackBytes = 0L
    private var ackRate = 0L
    private var lastAck: Long? = null
    private var lastSample = 0L
    private var counter = 0L
    private var source = ""
    private var lastCut: Long? = null
    private var rate = 0L
    private var pressure = 0
    private var nextSend = 0L

    @Synchronized
    fun join(owner: Any, now: Long) {
        if (active.isEmpty()) {
            // A short reconnect must not turn a congested link back into an
            // unpaced one. A genuinely new transfer starts with a fresh baseline.
            if (emptySince?.let { now - it >= 30 * SECOND } != false) {
                source = ""
                rate = 0
                pressure = 0
                ackRate = 0
                lastAck = null
                lastCut = null
                nextSend = now
            }
            measuredAt = now
            ackBytes = 0
            lastSample = now
        }
        active.add(owner)
    }

    @Synchronized
    fun leave(owner: Any, now: Long) {
        if (active.remove(owner) && active.isEmpty()) emptySince = now
    }

    @Synchronized
    fun acknowledge(bytes: Int, now: Long) {
        ackBytes += bytes
        lastAck = now
    }

    // The kernel reports one cumulative counter for the whole interface.
    // Multiple watchdogs may observe the identical root snapshot.
    @Synchronized
    fun sample(at: Long, value: Long, origin: String, memoryPressure: Boolean, now: Long) {
        if (at <= lastSample || value < 0) return
        val delta = if (origin == source && value >= counter) value - counter else 0L
        lastSample = at
        source = origin
        counter = value
        if (delta >= 32) {
            val stalled = lastAck?.let { now - it > SECOND } == true
            // High throughput can coexist with small transient drop bursts.
            // Only drain when useful delivery itself has stopped.
            cut(now, delta >= 128 || memoryPressure, stalled)
        }
    }

    private fun cut(now: Long, severe: Boolean, forceDrain: Boolean) {
        val since = lastCut?.let { now - it } ?: Long.MAX_VALUE
        if (since < SECOND * 3 / 4) return
        if (since > 8 * SECOND) pressure = 0
        pressure = when {
            forceDrain -> 3
            severe -> (pressure + 1).coerceAtMost(2)
            else -> minOf(pressure, 2)
        }
        val measured = ackRate.takeIf { it > 0 } ?: 320L
        val base = if (rate == 0L) measured else minOf(rate, measured)
        // Repeated loss must be able to drain well below the old 120 MiB/s
        // minimum. A retry of the missing head block still bypasses pacing.
        val target = when {
            forceDrain -> (base / 2).coerceIn(24L, 96L)
            severe -> (base * 9 / 10).coerceAtLeast(maxOf(64L, measured * 4 / 5))
            else -> (base * 19 / 20).coerceAtLeast(96L)
        }
        if (rate == 0L) nextSend = now
        rate = if (rate == 0L) target else minOf(rate, target)
        lastCut = now
    }

    @Synchronized
    fun update(owner: Any, now: Long, stalled: Boolean, laneBudget: Int): Share {
        val dt = now - measuredAt
        if (dt >= SECOND / 2) {
            val current = (ackBytes * SECOND / dt) / (1024 * 1024)
            ackBytes = 0
            measuredAt = now
            if (current > 0) ackRate = if (ackRate == 0L) current else (ackRate * 3 + current) / 4
            val quiet = lastCut?.let { now - it } ?: Long.MAX_VALUE
            if (rate > 0 && quiet >= SECOND && current > 0 &&
                lastAck?.let { now - it < SECOND / 3 } == true && !stalled) {
                // Grow only on new ACKs. A silent sender cannot earn burst credit.
                rate += maxOf(24L, rate / 5)
                if (rate >= 450) rate = 0
                // Unpaced links skip this branch on future ticks. Release
                // the lane and flight caps together with the final rate cap.
                if (rate == 0L || quiet >= 2 * SECOND) pressure = 0
            }
        }
        // An isolated slow archive must not stall the healthy siblings.
        if (stalled && lastAck?.let { now - it >= 800_000_000L } != false) {
            cut(now, severe = true, forceDrain = true)
        }
        val n = active.size.coerceAtLeast(1)
        val rank = active.indexOf(owner).coerceAtLeast(0)
        val fair = if (laneBudget > 0) (laneBudget / n + if (rank < laneBudget % n) 1 else 0).coerceAtLeast(1)
            else Int.MAX_VALUE
        val draining = pressure == 3 && lastCut?.let { now - it < SECOND } == true
        val lanes = when {
            draining -> 1
            pressure >= 2 -> minOf(fair, 4)
            else -> fair
        }
        val flight = when {
            draining -> (rate / (n * 8)).toInt().coerceIn(3, 12)
            pressure >= 2 -> (rate / (n * 5)).toInt().coerceIn(8, 48)
            else -> Int.MAX_VALUE
        }
        return Share(lanes, rate, flight, draining)
    }

    /** A single dispatch clock. Idle siblings consume no bandwidth. */
    @Synchronized
    fun reserve(now: Long): Long {
        if (rate == 0L) return 0L
        val wait = nextSend - now
        if (wait > 0) return wait
        nextSend = now + SECOND / rate
        return 0L
    }

    private companion object {
        const val SECOND = 1_000_000_000L
    }
}
