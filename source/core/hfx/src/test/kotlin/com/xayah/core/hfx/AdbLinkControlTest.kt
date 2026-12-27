package com.xayah.core.hfx

import org.junit.Assert.assertEquals
import org.junit.Test

class AdbLinkControlTest {
    private val link = AdbLinkControl()
    private val second = 1_000_000_000L

    @Test
    fun probeNeedsUsefulConfirmedThroughputAndRollsBackOnPressure() {
        val a = link.join(0, true, 4, 4)
        fun sample(t: Int, mib: Int) {
            val now = t * second
            link.acknowledge(mib * 1024 * 1024, now)
            link.update(a, now, pending = true, backlogged = true, stalled = false)
        }
        assertEquals(2, a.lanes)
        for (t in 1..4) sample(t, 400)
        assertEquals(2, a.lanes)
        sample(5, 400)
        assertEquals(3, a.lanes)
        sample(6, 440)
        sample(7, 405)
        assertEquals(2, a.lanes)
        sample(8, 410)
        sample(9, 410)
        assertEquals(2, a.lanes)
        link.update(a, 11 * second, pending = true, backlogged = true, stalled = true)
        assertEquals(1, a.lanes)
        sample(12, 220)
        assertEquals(2, a.lanes)
    }

    @Test
    fun siblingsShareAndReturnLanesWhenPackerIsIdle() {
        val a = link.join(0, true, 4, 4)
        val b = link.join(0, true, 4, 4)
        assertEquals(1, a.lanes)
        assertEquals(1, b.lanes)
        link.update(b, second, pending = false, backlogged = false, stalled = false)
        assertEquals(2, a.lanes)
        assertEquals(0, b.lanes)
        link.activate(b, second + 1)
        assertEquals(1, a.lanes)
        assertEquals(1, b.lanes)
        link.leave(a, second + 2)
        assertEquals(2, b.lanes)
    }

    @Test
    fun keepsOnlyLastingGainsAndNeverOpensAFifthChannel() {
        val a = link.join(0, true, 4, 4)
        fun ack(t: Int, rate: Int) {
            link.acknowledge(rate * 1024 * 1024, t * second)
            link.update(a, t * second, true, true, false)
        }
        for (t in 1..5) ack(t, 300)
        for (t in 6..8) ack(t, 400)
        assertEquals(3, a.lanes)
        for (t in 9..11) ack(t, 310)
        assertEquals(2, a.lanes)
        val shares = listOf(a) + List(3) { link.join(12 * second, true, 4, 4) }
        for (t in 13..36) {
            ack(t, 400)
            assertEquals(4, shares.sumOf { it.lanes })
        }
    }

    @Test
    fun manualSettingIsSharedAndDoesNotProbe() {
        val a = link.join(0, false, 8, 8)
        val b = link.join(0, false, 8, 8)
        repeat(5) { link.update(a, (it + 1) * second, true, true, true) }
        assertEquals(4, a.lanes)
        assertEquals(4, b.lanes)
        link.leave(a, 6 * second)
        assertEquals(8, b.lanes)
    }
}
