package com.xayah.core.hfx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import top.weixiansen574.hybridfilexfer.core.ContinuousStreamBlock
import top.weixiansen574.hybridfilexfer.core.FileBlock
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class NewLinkStreamSchedulerTest {
    private fun block(index: Int): ContinuousStreamBlock {
        val len = FileBlock.BLOCK_SIZE
        return ContinuousStreamBlock(index.toLong() * len, len, ByteBuffer.allocate(1))
    }

    @Test(timeout = 3000)
    fun abortReturnsPendingBuffersAndRejectsALateRead() {
        for (scheduler in listOf(
            NewLinkStreamScheduler(listOf("ncm0"), 32),
            AdaptiveStreamScheduler(listOf("USB_ADB"), 32),
        )) {
            val queued = block(0)
            assertTrue(scheduler.enqueue(queued))
            assertTrue(scheduler.abort(ContinuousStreamBlock.READ_ERROR).single() === queued.data)
            assertTrue(!scheduler.enqueue(block(1)))
            assertTrue(scheduler.abort(ContinuousStreamBlock.INTERRUPT).isEmpty())
            assertTrue(scheduler.take(0) === ContinuousStreamBlock.READ_ERROR)
        }
    }

    @Test(timeout = 3000)
    fun lastLiveGroupStillDrainsTailAfterItsSpeedDrops() {
        val now = AtomicLong(1_000_000_000L)
        val names = List(5) { "ncm0_${it + 1}" } + "wlan0"
        for (scheduler in listOf(
            NewLinkStreamScheduler(names, 32, clockNs = now::get),
            AdaptiveStreamScheduler(names, 32, clockNs = now::get),
        )) {
            repeat(7) { scheduler.enqueue(block(it)) }
            val sent = names.indices.map { scheduler.take(it) }
            scheduler.finishProducer()
            fun complete(index: Int, elapsed: Long) {
                now.addAndGet(elapsed)
                scheduler.complete(index, sent[index].offset, sent[index].length, elapsed)
            }
            complete(0, 2_000_000L)
            complete(5, 3_000_000L)
            assertTrue(scheduler.take(5) === ContinuousStreamBlock.END_POINT)
            // Four outstanding NCM writes stall after Wi-Fi has already sent EOF.
            for (i in 1..4) complete(i, 1_000_000_000L)
            assertEquals(6L * FileBlock.BLOCK_SIZE, scheduler.take(0).offset)
        }
    }

    @Test(timeout = 3000)
    fun unmeasuredLinkCannotStarveAnActiveLink() {
        val now = AtomicLong(1_000_000_000L)
        for (scheduler in listOf(
            NewLinkStreamScheduler(listOf("ncm0", "wlan0"), 32, clockNs = now::get),
            AdaptiveStreamScheduler(listOf("USB_ADB", "wlan0"), 32, clockNs = now::get),
        )) {
            repeat(3) { scheduler.enqueue(block(it)) }
            val first = scheduler.take(0)
            scheduler.take(1)
            now.addAndGet(20_000_000L)
            scheduler.complete(0, first.offset, first.length, 20_000_000L)
            assertEquals(2L * FileBlock.BLOCK_SIZE, scheduler.take(0).offset)
        }
    }

    @Test
    fun slowWifiIsProtectedAgainstBlockingFastNcmAndGets256KiBSendBuf() {
        val fakeClock = AtomicLong(1_000_000_000L)
        val scheduler = NewLinkStreamScheduler(
            channelNames = listOf("ncm0", "ncm0_2", "wlan0"),
            totalBufferCount = 64,
            maxSpanBytes = 128L * 1024 * 1024,
            probeIntervalNs = 2_000_000_000L,
            clockNs = fakeClock::get,
        )

        // Warm up: NCM ~500 MiB/s per socket (2ms/MiB), wlan0 ~4 MiB/s (250ms/MiB -> predictedSpan > 50% of 128 MiB).
        for (i in 0..11) scheduler.enqueue(block(i))
        val n1 = scheduler.take(0)
        val n2 = scheduler.take(1)
        val w1 = scheduler.take(2)
        fakeClock.addAndGet(2_000_000L)
        scheduler.complete(0, n1.offset, n1.length, 2_000_000L)
        scheduler.complete(1, n2.offset, n2.length, 2_000_000L)
        fakeClock.addAndGet(248_000_000L)
        scheduler.complete(2, w1.offset, w1.length, 250_000_000L)

        // Second wave: complete NCM first, then advance past probeIntervalNs so wlan0 takes its 2nd probe.
        val n3 = scheduler.take(0)
        val n4 = scheduler.take(1)
        fakeClock.addAndGet(2_000_000L)
        scheduler.complete(0, n3.offset, n3.length, 2_000_000L)
        scheduler.complete(1, n4.offset, n4.length, 2_000_000L)
        fakeClock.addAndGet(2_100_000_000L)
        val w2 = scheduler.take(2)
        fakeClock.addAndGet(250_000_000L)
        scheduler.complete(2, w2.offset, w2.length, 250_000_000L)

        assertEquals(4 * 1024 * 1024, scheduler.recommendedSendBufBytes(0, 4 * 1024 * 1024))
        assertEquals(256 * 1024, scheduler.recommendedSendBufBytes(2, 4 * 1024 * 1024))

        // Fill backlog >= threshold; wlan0 must wait for probeIntervalNs since it just dispatched.
        for (i in 12..20) scheduler.enqueue(block(i))
        val slowTook = CountDownLatch(1)
        val t = Thread {
            val b = scheduler.take(2)
            scheduler.complete(2, b.offset, b.length, 250_000_000L)
            slowTook.countDown()
        }.apply { start() }

        Thread.sleep(40)
        assertEquals(1L, slowTook.count)
        // Advance clock past probeIntervalNs and enqueue/trigger wake.
        fakeClock.addAndGet(2_100_000_000L)
        scheduler.enqueue(block(21))
        assertTrue("wlan0 should probe after probeIntervalNs", slowTook.await(2, TimeUnit.SECONDS))
        t.join(2000)
    }

    @Test
    fun fastWifi7AggregatesSymmetricallyWithFastNcm() {
        val fakeClock = AtomicLong(1_000_000_000L)
        val scheduler = NewLinkStreamScheduler(
            channelNames = listOf("ncm0", "wlan0_1", "wlan0_2"),
            totalBufferCount = 64,
            clockNs = fakeClock::get,
        )
        for (i in 0..2) scheduler.enqueue(block(i))
        val n0 = scheduler.take(0)
        val w1 = scheduler.take(1)
        val w2 = scheduler.take(2)

        // NCM ~500 MiB/s (2ms/MiB), Wi-Fi 7 ~286 MiB/s per socket (3.5ms/MiB -> > 50% of fastest on first measurement).
        fakeClock.addAndGet(2_000_000L)
        scheduler.complete(0, n0.offset, n0.length, 2_000_000L)
        fakeClock.addAndGet(1_500_000L)
        scheduler.complete(1, w1.offset, w1.length, 3_500_000L)
        scheduler.complete(2, w2.offset, w2.length, 3_500_000L)

        // Shallow queue (1 block): fast Wi-Fi 7 takes it immediately without throttling.
        scheduler.enqueue(block(3))
        assertEquals(3L * FileBlock.BLOCK_SIZE, scheduler.take(1).offset)
    }

    @Test
    fun tailStragglerGuardHandsFinalBlocksOnlyToFastNcm() {
        val fakeClock = AtomicLong(1_000_000_000L)
        val scheduler = NewLinkStreamScheduler(
            channelNames = listOf("ncm0", "wlan0"),
            totalBufferCount = 32,
            clockNs = fakeClock::get,
        )
        scheduler.enqueue(block(0))
        scheduler.enqueue(block(1))
        val n0 = scheduler.take(0)
        val w0 = scheduler.take(1)
        fakeClock.addAndGet(2_000_000L)
        scheduler.complete(0, n0.offset, n0.length, 2_000_000L)
        fakeClock.addAndGet(98_000_000L)
        scheduler.complete(1, w0.offset, w0.length, 100_000_000L)

        scheduler.enqueue(block(2))
        scheduler.finishProducer()

        assertTrue(scheduler.take(1) === ContinuousStreamBlock.END_POINT)
        val tail = scheduler.take(0)
        assertEquals(2L * FileBlock.BLOCK_SIZE, tail.offset)
        scheduler.complete(0, tail.offset, tail.length, 2_000_000L)
        assertTrue(scheduler.take(0) === ContinuousStreamBlock.END_POINT)
    }

    @Test(timeout = 5000)
    fun probedLinkRecoversImmediatelyWhenSpeedRestores() {
        val fakeClock = AtomicLong(1_000_000_000L)
        val scheduler = NewLinkStreamScheduler(
            channelNames = listOf("ncm0", "ncm0_2", "wlan0"),
            totalBufferCount = 64,
            maxSpanBytes = 128L * 1024 * 1024,
            probeIntervalNs = 2_000_000_000L,
            clockNs = fakeClock::get,
        )

        // Warm up: NCM ~500 MiB/s per socket (2ms/MiB), wlan0 transiently slow ~4 MiB/s (250ms/MiB).
        for (i in 0..11) scheduler.enqueue(block(i))
        val n1 = scheduler.take(0)
        val n2 = scheduler.take(1)
        val w1 = scheduler.take(2)
        fakeClock.addAndGet(2_000_000L)
        scheduler.complete(0, n1.offset, n1.length, 2_000_000L)
        scheduler.complete(1, n2.offset, n2.length, 2_000_000L)
        fakeClock.addAndGet(248_000_000L)
        scheduler.complete(2, w1.offset, w1.length, 250_000_000L)

        // Confirm wlan0 is now in probe-only mode; sleep past probeIntervalNs before probing.
        fakeClock.addAndGet(2_100_000_000L)
        val wProbe = scheduler.take(2)
        // Probe completes fast (2ms/MiB -> ~500 MiB/s); idle sleep MUST NOT pollute EWMA.
        fakeClock.addAndGet(2_000_000L)
        scheduler.complete(2, wProbe.offset, wProbe.length, 2_000_000L)

        val stats = scheduler.formatStatsSummary()
        assertTrue("Expected probe=false after fast probe, got: $stats", stats.contains("wlan0(1,in=0,") && stats.contains("probe=false"))
        // Should immediately exit probe-only mode even with a shallow backlog and no wait.
        val after = scheduler.take(2)
        assertTrue(after.offset >= 0L)
        // High-parallelism USB tether sendbuf cap test (6+ sockets -> one frame).
        val highPar = NewLinkStreamScheduler(
            channelNames = listOf("ncm0", "ncm0_2", "ncm0_3", "ncm0_4", "ncm0_5", "ncm0_6"),
            totalBufferCount = 64,
        )
        assertEquals(1024 * 1024, highPar.recommendedSendBufBytes(0, 8 * 1024 * 1024))
        assertEquals(1024 * 1024, highPar.recommendedSendBufBytes(0, 1024 * 1024))
    }

    @Test(timeout = 3000)
    fun firstBufferedWriteDoesNotPinTheRateEstimateForAnEntireWindow() {
        val now = AtomicLong(1_000_000_000L)
        val scheduler = NewLinkStreamScheduler(listOf("ncm0", "wlan0"), 64, clockNs = now::get)
        repeat(4) { scheduler.enqueue(block(it)) }
        val ncm = scheduler.take(0)
        val wifi = scheduler.take(1)
        now.addAndGet(100_000L)
        scheduler.complete(1, wifi.offset, wifi.length, 100_000L)
        val second = scheduler.take(1)
        now.addAndGet(3_900_000L)
        scheduler.complete(0, ncm.offset, ncm.length, 4_000_000L)
        now.addAndGet(46_000_000L)
        scheduler.complete(1, second.offset, second.length, 49_900_000L)
        assertEquals(3L * FileBlock.BLOCK_SIZE, scheduler.take(0).offset)
        assertTrue(scheduler.formatStatsSummary().contains("wlan0(1,in=0,ewma=40.0MiB/s"))
    }
}
