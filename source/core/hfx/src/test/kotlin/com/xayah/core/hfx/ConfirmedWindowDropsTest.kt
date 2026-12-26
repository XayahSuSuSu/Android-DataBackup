package com.xayah.core.hfx

import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingDeque

class ConfirmedWindowDropsTest {
    private var now = 1_000_000_000L
    private val window = ConfirmedWindow(LinkedBlockingDeque(), 128) { now }

    private fun poll(values: Map<String, Long>, cached: UsbDropSample? = null) {
        now += 1_000_000_000L
        window.tick(UsbDropSample(now, values), cached)
    }

    private fun expect(vararg fields: String) {
        val summary = window.summary()
        fields.forEach { assertTrue(summary, summary.contains(it)) }
    }

    @Test
    fun sharedUsbCountsDropsOnceAndReturnsUnusedLanes() {
        val link = UsbLinkControl()
        val owners = List(3) { Any() }
        owners.forEach { link.join(it, now) }
        fun share(i: Int) = link.update(owners[i], now, false, 8)
        assertEquals(listOf(3, 3, 2), owners.indices.map { share(it).lanes })
        link.acknowledge(1024 * 1024, now)
        assertFalse(link.update(owners[2], now, true, 8).draining)
        link.leave(owners[2], now)
        assertEquals(listOf(4, 4), (0..1).map { share(it).lanes })
        link.leave(owners[1], now)
        assertEquals(8, share(0).lanes)
        link.sample(++now, 1000, "root", false, now)
        now += 1_000_000_000
        link.acknowledge(319 * 1024 * 1024, now)
        repeat(3) { link.sample(now, 5000, "root", false, now) }
        assertEquals(288L, share(0).rate)
        assertTrue(share(0).lanes > 1)
        assertEquals(0L, link.reserve(now))
        assertTrue(link.reserve(now) > 0L)
    }

    @Test
    fun sustainedStallDrainsBrieflyAndDoesNotResetOnReconnect() {
        val link = UsbLinkControl()
        val owner = Any()
        link.join(owner, now)
        now += 1_000_000_000
        val cut = link.update(owner, now, true, 8)
        assertTrue(cut.draining)
        assertEquals(1, cut.lanes)
        assertTrue(cut.rate in 1L..96L)
        link.leave(owner, now)
        now += 100_000_000
        link.join(owner, now)
        assertEquals(cut.rate, link.update(owner, now, false, 8).rate)
        repeat(12) {
            now += 500_000_000
            link.acknowledge(128 * 1024 * 1024, now)
            link.update(owner, now, false, 8)
        }
        val recovered = link.update(owner, now, false, 8)
        assertFalse(recovered.draining)
        assertEquals(8, recovered.lanes)
        assertEquals(0L, recovered.rate)
    }

    @Test
    fun fastRecoveryReleasesLaneAndFlightCapsWhenPacingEnds() {
        val link = UsbLinkControl()
        val owner = Any()
        link.join(owner, now)
        link.sample(++now, 0L, "root", false, now)
        fun advance() {
            now += 500_000_000L
            link.acknowledge(200 * 1024 * 1024, now)
            link.update(owner, now, false, 8)
        }
        repeat(2) { advance() }
        link.sample(now, 200L, "root", false, now)
        // Apply a second cut before the first recovery step.
        advance()
        now += 300_000_000L
        link.sample(now, 400L, "root", false, now)
        assertEquals(4, link.update(owner, now, false, 8).lanes)
        // The 450 MiB/s threshold is crossed before the two-second quiet period.
        repeat(3) { advance() }
        val recovered = link.update(owner, now, false, 8)
        assertEquals(0L, recovered.rate)
        assertEquals(8, recovered.lanes)
        assertEquals(Int.MAX_VALUE, recovered.flight)
    }

    @Test
    fun replayCreditsUsefulUsbBytesOnceWithoutSamplingRttOrGuessingAcrossLinks() {
        for (source in listOf("ncm0", "rndis0")) {
            val links = UsbLinks()
            val transfer = ConfirmedWindow(LinkedBlockingDeque(), 128, links) { now }
            transfer.begin(listOf(source, "ncm0_2"), 0L, laneIsolation = true, repairable = true)
            val link = links.get("ncm0")
            val sibling = Any()
            link.join(sibling, now)
            val bytes = ByteBuffer.allocate(1024 * 1024)
            transfer.offer(bytes, bytes.capacity())
            transfer.offer(ByteBuffer.allocate(1), 1) // Keep the producer backlogged.
            val original = checkNotNull(transfer.take(0))
            now += 500_000_000L
            transfer.release(0, original, false)
            assertTrue(transfer.beginRepair(0))
            val replay = checkNotNull(transfer.take(1))
            assertEquals(original, replay)
            transfer.finishRepair(0)
            transfer.release(1, replay, true)
            repeat(2) { transfer.acknowledge(bytes.capacity().toLong()) }
            transfer.tick()
            val summary = transfer.summary().substringAfter("ncm0(").substringBefore(')')
            assertTrue(summary, summary.contains("rtt=60ms,"))
            val sameLink = source == "ncm0"
            assertTrue(summary, summary.contains(if (sameLink) "ackRefMiBs=2," else "ackRefMiBs=0,"))
            assertEquals(!sameLink, link.update(sibling, now, true, 8).draining)
            link.leave(sibling, now)
            transfer.stop()
            transfer.recycle()
        }
    }

    @Test
    fun blockedWriterRequestsRepairWhileQuietInputDoesNot() {
        window.begin(listOf("ncm0", "ncm0_2"), 0, laneIsolation = true, usbLaneBudget = 2, repairable = true)
        now += 10_000_000_000L
        assertTrue(window.tick().repairLanes.isEmpty())
        val bytes = ByteBuffer.allocate(1024 * 1024)
        window.offer(bytes, bytes.capacity())
        val frame = checkNotNull(window.take(0))
        now += 1_250_000_000L
        assertEquals(listOf(0), window.tick().repairLanes)
        window.release(0, frame, false)
        assertTrue(window.beginRepair(0))
        val rescued = checkNotNull(window.take(1))
        assertEquals(frame, rescued)
        window.finishRepair(0)
        window.release(1, rescued, true)
        window.acknowledge(bytes.capacity().toLong())
        assertEquals(bytes.capacity().toLong(), window.confirmed)
        window.stop()
        window.recycle()
    }

    @Test
    fun staleCacheAndCounterResetCannotReplayDrops() {
        window.begin(listOf("ncm0", "ncm0_1"), 0L)
        val stale = UsbDropSample(now + 1L, mapOf("ncm0" to 800L))
        poll(mapOf("ncm0" to 1000L))
        poll(emptyMap(), stale)
        repeat(9) { window.tick() }
        poll(mapOf("ncm0" to 1000L))
        expect("dropCuts=0", "dropSrc=sysfs,txDrops=0", "paceMiBs=0,")
        poll(mapOf("ncm0" to 1200L))
        poll(mapOf("ncm0" to 0L))
        expect("dropCuts=1", "txDrops=200,", "paceMiBs=288,")
    }

    @Test
    fun partialLocalReadUsesOnlyFreshCountersForMissingInterfaces() {
        window.begin(listOf("ncm0", "rndis0"), 0L)
        val direct = mapOf("ncm0" to 10L)
        val initial = UsbDropSample(now + 1L, mapOf("ncm0" to 999L, "rndis0" to 300L))
        poll(direct, initial)
        val next = UsbDropSample(now + 1L, mapOf("rndis0" to 500L))
        poll(direct, next)
        poll(direct, next)
        poll(direct, initial)
        expect("dropCuts=1", "dropSrc=sysfs,txDrops=0,", "dropSrc=root,txDrops=200,")
        poll(mapOf("ncm0" to 10L, "rndis0" to 1000L))
        expect("dropCuts=1", "dropSrc=sysfs,txDrops=200,")
        window.stop()
        window.begin(listOf("rndis0"), 0L)
        poll(emptyMap(), next)
        expect("dropSrc=none,txDrops=0,")
    }

    @Test
    fun mildPressureNeverRaisesAnExistingPacingLimit() {
        window.begin(List(6) { "ncm0_$it" }, 0L)
        repeat(5) { poll(mapOf("ncm0" to it * 200L)) }
        expect("paceMiBs=256,", "act=0/3/6/6,")
        poll(mapOf("ncm0" to 840L))
        expect("paceMiBs=243,", "dropCuts=4")
    }
}
