package com.xayah.core.hfx

import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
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
    fun blockedWriterRequestsRepairWhileQuietInputDoesNot() {
        window.begin(listOf("ncm0", "ncm0_2"), 0, laneIsolation = true, usbLaneBudget = 2, repairable = true)
        now += 10_000_000_000L
        assertTrue(window.tick().repairLanes.isEmpty())
        val bytes = java.nio.ByteBuffer.allocate(1024 * 1024)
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
