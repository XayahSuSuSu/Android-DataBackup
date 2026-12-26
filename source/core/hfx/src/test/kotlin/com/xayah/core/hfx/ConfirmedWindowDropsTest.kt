package com.xayah.core.hfx

import org.junit.Assert.assertTrue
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
        expect("dropCuts=1", "txDrops=200,", "paceMiBs=240,")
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
        expect("paceMiBs=120,", "act=0/3/6/6,")
        poll(mapOf("ncm0" to 840L))
        expect("paceMiBs=120,", "dropCuts=4")
    }
}
