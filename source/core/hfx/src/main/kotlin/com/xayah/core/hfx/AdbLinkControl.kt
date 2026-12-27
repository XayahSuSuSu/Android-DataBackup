package com.xayah.core.hfx

/**
 * All adb forwards to one phone share one transport. Count cumulative, useful
 * ACKs across its archives, not bytes queued into the loopback sockets.
 * Called while holding a window lock. Never call back into another window.
 */
internal class AdbLinkControl {
    class Share(val capacity: Int) {
        @Volatile var lanes = 0
        var lastWork = 0L
        var backlogged = false
    }

    private val owners = linkedSetOf<Share>()
    private var automatic = false
    private var maximum = 0
    private var target = 2
    private var lastAck: Long? = null
    private var sampleStart = 0L
    private var sampleBytes = 0L
    private var ackMiBs = 0L
    private var polls = 0
    private var saturated = 0
    private var probeBase = 0L
    private var probeSamples = 0
    private var probeTotal = 0L
    private var beforeProbe = 2
    private var retainedRate = 0L
    private var slowSamples = 0
    private var nextProbe = 0L
    private var steadySamples = 0
    private var previousRate = 0L

    @Synchronized
    fun join(now: Long, adaptive: Boolean, budget: Int, capacity: Int): Share {
        if (owners.isEmpty()) {
            automatic = adaptive
            maximum = if (adaptive) budget.coerceIn(1, 4) else budget.coerceAtLeast(1)
            target = if (automatic) minOf(2, maximum) else maximum
            lastAck = null
            ackMiBs = 0
            // Let the source, USB queues and receiver settle before measuring
            // a baseline. Startup throughput is often well below steady state.
            nextProbe = now + 4 * SECOND
        }
        val share = Share(capacity)
        owners.add(share)
        activate(share, now)
        return share
    }

    @Synchronized
    fun leave(share: Share, now: Long) {
        if (owners.remove(share)) {
            share.lanes = 0
            membershipChanged(now)
        }
    }

    /** Return an idle packer's share immediately when it produces its next block. */
    @Synchronized
    fun activate(share: Share, now: Long) {
        if (share.lanes != 0 || share !in owners) return
        share.lanes = 1
        share.lastWork = now
        membershipChanged(now)
    }

    private fun membershipChanged(now: Long) {
        // A different number of producers invalidates a before/after comparison.
        if (automatic && target > 2) target = 2
        probeBase = 0
        retainedRate = 0
        slowSamples = 0
        steadySamples = 0
        resetSample(now)
        distribute()
    }

    private fun distribute() {
        val active = owners.count { it.lanes > 0 }
        if (active == 0) return
        var rank = 0
        for (share in owners) if (share.lanes > 0) {
            // A live archive always needs one lane to finish. FLEX1 lets the
            // survivors borrow idle siblings' sockets up to their own capacity.
            val fair = target / active + if (rank++ < target % active) 1 else 0
            share.lanes = fair.coerceIn(1, share.capacity)
        }
    }

    @Synchronized
    fun acknowledge(bytes: Int, now: Long) {
        sampleBytes += bytes
        lastAck = now
    }

    @Synchronized
    fun update(share: Share, now: Long, pending: Boolean, backlogged: Boolean, stalled: Boolean) {
        if (share !in owners) return
        share.backlogged = backlogged
        if (pending) {
            if (share.lanes == 0) activate(share, now)
            share.lastWork = now
        } else if (share.lanes > 0 && now - share.lastWork >= SECOND / 2) {
            share.lanes = 0
            membershipChanged(now)
        }
        // A blocked writer on one archive is not a transport-wide stall if
        // another archive is still getting ACKs. Never pace ADB on NCM drops.
        if (automatic && target > 1 && stalled && lastAck?.let { now - it >= SECOND } != false) {
            target = 1
            probeBase = 0
            retainedRate = 0
            slowSamples = 0
            steadySamples = 0
            resetSample(now)
            distribute()
            return
        }
        polls++
        if (owners.any { it.lanes > 0 && it.backlogged }) saturated++
        val elapsed = now - sampleStart
        if (elapsed < SECOND) return
        ackMiBs = sampleBytes * SECOND / elapsed / (1024 * 1024)
        val busy = saturated * 2 >= polls && elapsed < 3 * SECOND && ackMiBs > 0
        resetSample(now)
        if (!automatic) return
        val active = owners.count { it.lanes > 0 }
        when {
            // Recover the second stream as soon as useful delivery returns.
            target == 1 && maximum >= 2 && ackMiBs > 0 -> {
                target = 2
                nextProbe = now + 4 * SECOND
            }
            probeBase > 0 -> {
                // Retain an extra socket only for a measurable gain. A quiet
                // producer or an inconclusive trial should not pin extra lanes.
                probeSamples++
                probeTotal += ackMiBs
                if (!busy || ackMiBs * 100 < probeBase * 105) {
                    target = beforeProbe
                    nextProbe = now + 30 * SECOND
                } else if (probeSamples >= 3) {
                    retainedRate = probeTotal / probeSamples
                } else {
                    // A single favourable second can just be a queue draining.
                    return
                }
                slowSamples = 0
                probeBase = 0
                steadySamples = 0
            }
            // A short burst after probing must not pin a slower configuration
            // for the rest of a large transfer.
            retainedRate > 0 && (!busy || ackMiBs * 100 < retainedRate * 95) -> {
                steadySamples = 0
                if (++slowSamples >= 3) {
                    target = 2
                    retainedRate = 0
                    nextProbe = now + 15 * SECOND
                }
            }
            !busy || now < nextProbe || maxOf(target, active) >= maximum ||
                owners.sumOf { if (it.lanes > 0) it.capacity else 0 } <= maxOf(target, active) -> {
                steadySamples = 0
                slowSamples = 0
            }
            else -> {
                slowSamples = 0
                // Two full, backlogged seconds are required before a trial.
                if (++steadySamples >= 2) {
                    probeBase = maxOf(previousRate, ackMiBs)
                    probeSamples = 0
                    probeTotal = 0
                    beforeProbe = target
                    target = maxOf(target, active) + 1
                    steadySamples = 0
                }
                previousRate = ackMiBs
            }
        }
        distribute()
    }

    private fun resetSample(now: Long) {
        sampleStart = now
        sampleBytes = 0
        polls = 0
        saturated = 0
    }

    @Synchronized
    fun summary(): String =
        "adbAuto=$automatic,adbLanes=${owners.sumOf { it.lanes }}/$maximum,adbAckMiBs=$ackMiBs,adbProbe=${probeBase > 0}"

    private companion object {
        const val SECOND = 1_000_000_000L
    }
}
