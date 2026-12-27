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

class AdaptiveStreamSchedulerTest {
    private fun block(index: Int): ContinuousStreamBlock {
        val len = FileBlock.BLOCK_SIZE
        return ContinuousStreamBlock(index.toLong() * len, len, ByteBuffer.allocate(1))
    }

    @Test
    fun channelLinkGroupNormalizesIndexedNames() {
        assertEquals("USB_ADB", channelLinkGroup("USB_ADB"))
        assertEquals("USB_ADB", channelLinkGroup("USB_ADB_1"))
        assertEquals("USB_ADB", channelLinkGroup("USB_ADB_7"))
        assertEquals("wlan0", channelLinkGroup("wlan0"))
        assertEquals("wlan0", channelLinkGroup("wlan0_4"))
        assertEquals("rndis0", channelLinkGroup("rndis0_2"))
    }

    @Test
    fun slowLinkPausesWhenQueueIsShallowAndStepsInOnBacklog() {
        val fakeClock = AtomicLong(1_000_000_000L)
        val scheduler = AdaptiveStreamScheduler(
            channelNames = listOf("USB_ADB_1", "USB_ADB_2", "wlan0"),
            totalBufferCount = 64,
            clockNs = fakeClock::get,
        )

        // Initial cold start: measure USB_ADB at ~250 MiB/s (4ms/MiB) and wlan0 at ~40 MiB/s (25ms/MiB).
        for (i in 0 until 2) scheduler.enqueue(block(i))
        scheduler.enqueue(block(2))

        val u1 = scheduler.take(0)
        val u2 = scheduler.take(1)
        val w1 = scheduler.take(2)
        fakeClock.addAndGet(4_000_000L)
        scheduler.complete(0, u1.offset, u1.length, 4_000_000L)
        scheduler.complete(1, u2.offset, u2.length, 4_000_000L)
        fakeClock.addAndGet(21_000_000L)
        scheduler.complete(2, w1.offset, w1.length, 25_000_000L)

        // Advance >200ms so EWMA throughput settles on both groups.
        fakeClock.addAndGet(250_000_000L)
        for (i in 3..7) scheduler.enqueue(block(i))
        val u3 = scheduler.take(0)
        val w2 = scheduler.take(2)
        fakeClock.addAndGet(4_000_000L)
        scheduler.complete(0, u3.offset, u3.length, 4_000_000L)
        fakeClock.addAndGet(21_000_000L)
        scheduler.complete(2, w2.offset, w2.length, 25_000_000L)

        // Drain remaining blocks (5, 6, 7) on USB_ADB before testing shallow queue.
        for (i in 0 until 3) {
            val b = scheduler.take(0)
            scheduler.complete(0, b.offset, b.length, 4_000_000L)
        }

        // Shallow queue (only 1 block): wlan0 must wait while USB_ADB drains it.
        scheduler.enqueue(block(8))
        val slowBlocked = CountDownLatch(1)
        var slowGot: ContinuousStreamBlock? = null
        val slowThread = Thread {
            slowGot = scheduler.take(2)
            slowBlocked.countDown()
        }.apply { start() }

        Thread.sleep(30)
        assertEquals(1L, slowBlocked.count)
        val fastTook = scheduler.take(0)
        assertEquals(8L * FileBlock.BLOCK_SIZE, fastTook.offset)
        scheduler.complete(0, fastTook.offset, fastTook.length, 4_000_000L)

        // Now push backlog >= threshold (totalFastSockets + 2 = 4): wlan0 wakes up and helps.
        for (i in 9..13) scheduler.enqueue(block(i))
        assertTrue("wlan0 should wake up on queue backlog", slowBlocked.await(2, TimeUnit.SECONDS))
        assertEquals(9L * FileBlock.BLOCK_SIZE, slowGot!!.offset)
        scheduler.complete(2, slowGot!!.offset, slowGot!!.length, 25_000_000L)
        slowThread.join(2000)
    }

    @Test
    fun tailStragglerGuardHandsFinalBlocksOnlyToFastLink() {
        val fakeClock = AtomicLong(1_000_000_000L)
        val scheduler = AdaptiveStreamScheduler(
            channelNames = listOf("USB_ADB_1", "wlan0"),
            totalBufferCount = 32,
            clockNs = fakeClock::get,
        )
        scheduler.enqueue(block(0))
        scheduler.enqueue(block(1))
        val u0 = scheduler.take(0)
        val w0 = scheduler.take(1)
        fakeClock.addAndGet(4_000_000L)
        scheduler.complete(0, u0.offset, u0.length, 4_000_000L)
        fakeClock.addAndGet(96_000_000L)
        scheduler.complete(1, w0.offset, w0.length, 100_000_000L)

        scheduler.enqueue(block(2))
        scheduler.finishProducer()

        val slowTail = scheduler.take(1)
        assertTrue("Slow link must receive END_POINT on tail", slowTail === ContinuousStreamBlock.END_POINT)
        val fastTail = scheduler.take(0)
        assertEquals(2L * FileBlock.BLOCK_SIZE, fastTail.offset)
        scheduler.complete(0, fastTail.offset, fastTail.length, 4_000_000L)
        assertTrue(scheduler.take(0) === ContinuousStreamBlock.END_POINT)
    }

    @Test
    fun spanGuardPreventsFastLinkFromExceedingMaxSpanPastInFlightSlowBlock() {
        val scheduler = AdaptiveStreamScheduler(
            channelNames = listOf("USB_ADB_1", "wlan0"),
            totalBufferCount = 32,
            maxSpanBytes = 3L * FileBlock.BLOCK_SIZE,
        )
        for (i in 0 until 5) scheduler.enqueue(block(i))

        val slow = scheduler.take(1) // offset 0
        assertEquals(0L, slow.offset)
        assertEquals(1L * FileBlock.BLOCK_SIZE, scheduler.take(0).offset)
        assertEquals(2L * FileBlock.BLOCK_SIZE, scheduler.take(0).offset)

        // Offset 3 would exceed maxSpanBytes (3 - 0 >= 3), so fast link must block until slow completes.
        val fastDone = CountDownLatch(1)
        val fastThread = Thread {
            val b = scheduler.take(0)
            assertEquals(3L * FileBlock.BLOCK_SIZE, b.offset)
            scheduler.complete(0, b.offset, b.length, 1_000_000L)
            fastDone.countDown()
        }.apply { start() }

        Thread.sleep(30)
        assertEquals(1L, fastDone.count)
        scheduler.complete(1, slow.offset, slow.length, 50_000_000L)
        assertTrue("Fast link should resume immediately after slow block completes", fastDone.await(2, TimeUnit.SECONDS))
        fastThread.join(2000)
    }

    @Test
    fun fastWifiIsNotThrottledWhenFasterThanUsbAdb() {
        val fakeClock = AtomicLong(1_000_000_000L)
        val scheduler = AdaptiveStreamScheduler(
            channelNames = listOf("USB_ADB_1", "wlan0_1", "wlan0_2"),
            totalBufferCount = 64,
            clockNs = fakeClock::get,
        )
        for (i in 0 until 3) scheduler.enqueue(block(i))
        val u0 = scheduler.take(0)
        val w1 = scheduler.take(1)
        val w2 = scheduler.take(2)

        // Wi-Fi 7 finishes in 2ms (500 MiB/s), USB_ADB in 6ms (166 MiB/s).
        fakeClock.addAndGet(2_000_000L)
        scheduler.complete(1, w1.offset, w1.length, 2_000_000L)
        scheduler.complete(2, w2.offset, w2.length, 2_000_000L)
        fakeClock.addAndGet(4_000_000L)
        scheduler.complete(0, u0.offset, u0.length, 6_000_000L)

        // Even with only 1 block in queue, fast Wi-Fi takes it immediately without blocking.
        scheduler.enqueue(block(3))
        assertEquals(3L * FileBlock.BLOCK_SIZE, scheduler.take(1).offset)
    }

    @Test
    fun recommendedSendBufTightensSlowWifiPromotesFastWifiAndCapsAdb() {
        val fakeClock = AtomicLong(1_000_000_000L)
        val scheduler = AdaptiveStreamScheduler(
            channelNames = listOf("USB_ADB_1", "wlan0_1", "wlan0_2"),
            totalBufferCount = 64,
            clockNs = fakeClock::get,
        )
        // USB_ADB always capped to 1 MiB.
        assertEquals(1 * 1024 * 1024, scheduler.recommendedSendBufBytes(0, 4 * 1024 * 1024))
        // Before 2 measured blocks, direct links keep initial buffer (null).
        assertEquals(null, scheduler.recommendedSendBufBytes(1, 4 * 1024 * 1024))

        // Enqueue enough blocks so pending.size stays >= backlogThreshold (3) after w1a/w2a drain 2 blocks.
        for (i in 0 until 8) scheduler.enqueue(block(i))
        val w1a = scheduler.take(1)
        val w2a = scheduler.take(2)
        // Slow Wi-Fi socket: 60 ms/MiB (> 45 ms) -> 256 KiB.
        scheduler.complete(1, w1a.offset, w1a.length, 60_000_000L)
        assertEquals(null, scheduler.recommendedSendBufBytes(1, 4 * 1024 * 1024))
        // Fast Wi-Fi 7 socket: 5 ms/MiB (<= 18 ms) -> 4 MiB.
        scheduler.complete(2, w2a.offset, w2a.length, 5_000_000L)

        val w1b = scheduler.take(1)
        val w2b = scheduler.take(2)
        scheduler.complete(1, w1b.offset, w1b.length, 60_000_000L)
        scheduler.complete(2, w2b.offset, w2b.length, 5_000_000L)

        assertEquals(256 * 1024, scheduler.recommendedSendBufBytes(1, 4 * 1024 * 1024))
        assertEquals(4 * 1024 * 1024, scheduler.recommendedSendBufBytes(2, 4 * 1024 * 1024))
        assertEquals(2 * 1024 * 1024, scheduler.recommendedSendBufBytes(2, 1 * 1024 * 1024))
    }

    @Test
    fun moderateWifiRunsTwoConcurrentSocketsUnderTunedSpanThreshold() {
        val fakeClock = AtomicLong(1_000_000_000L)
        val scheduler = AdaptiveStreamScheduler(
            channelNames = listOf("USB_ADB_1", "USB_ADB_2", "wlan0_1", "wlan0_2", "wlan0_3"),
            totalBufferCount = 64,
            maxSpanBytes = 80L * 1024 * 1024,
            clockNs = fakeClock::get,
        )
        // USB_ADB ~1000 MiB/s total (2ms/MiB x2), wlan0 ~80 MiB/s (25ms/MiB x2) -> predictedSpan ~25 MiB = 31.25% of 80 MiB.
        for (i in 0..3) scheduler.enqueue(block(i))
        val u1 = scheduler.take(0)
        val u2 = scheduler.take(1)
        val w1 = scheduler.take(2)
        val w2 = scheduler.take(3)
        fakeClock.addAndGet(2_000_000L)
        scheduler.complete(0, u1.offset, u1.length, 2_000_000L)
        scheduler.complete(1, u2.offset, u2.length, 2_000_000L)
        fakeClock.addAndGet(23_000_000L)
        scheduler.complete(2, w1.offset, w1.length, 25_000_000L)
        scheduler.complete(3, w2.offset, w2.length, 25_000_000L)

        // Advance >200ms and send one more wave to settle EWMA (enqueue enough blocks to stay >= backlogThreshold=4).
        fakeClock.addAndGet(250_000_000L)
        for (i in 4..11) scheduler.enqueue(block(i))
        val u3 = scheduler.take(0)
        val u4 = scheduler.take(1)
        val w3 = scheduler.take(2)
        val w4 = scheduler.take(3)
        fakeClock.addAndGet(2_000_000L)
        scheduler.complete(0, u3.offset, u3.length, 2_000_000L)
        scheduler.complete(1, u4.offset, u4.length, 2_000_000L)
        fakeClock.addAndGet(23_000_000L)
        scheduler.complete(2, w3.offset, w3.length, 25_000_000L)
        scheduler.complete(3, w4.offset, w4.length, 25_000_000L)

        // Enqueue plenty of blocks (>= backlogThreshold = 4) and verify 2 wlan0 sockets run concurrently,
        // while the 3rd wlan0 socket waits (since predictedSpan 31.25% is between 20% and 40%, allowing 2).
        for (i in 12..18) scheduler.enqueue(block(i))
        val gotW1 = scheduler.take(2)
        assertEquals(8L * FileBlock.BLOCK_SIZE, gotW1.offset)
        val secondTaken = CountDownLatch(1)
        val thirdTaken = CountDownLatch(1)
        val t2 = Thread {
            val gotW2 = scheduler.take(3)
            assertEquals(9L * FileBlock.BLOCK_SIZE, gotW2.offset)
            secondTaken.countDown()
            val t3 = Thread {
                val gotW3 = scheduler.take(4)
                scheduler.complete(4, gotW3.offset, gotW3.length, 25_000_000L)
                thirdTaken.countDown()
            }.apply { start() }
            Thread.sleep(30)
            assertEquals("3rd wlan0 socket should be capped while 2 are in flight", 1L, thirdTaken.count)
            scheduler.complete(3, gotW2.offset, gotW2.length, 25_000_000L)
            assertTrue("3rd wlan0 socket should proceed after one finishes", thirdTaken.await(2, TimeUnit.SECONDS))
            t3.join(2000)
        }.apply { start() }
        assertTrue("Second wlan0 socket should run concurrently when predictedSpan is 31.25%", secondTaken.await(2, TimeUnit.SECONDS))
        t2.join(2000)
        scheduler.complete(2, gotW1.offset, gotW1.length, 25_000_000L)
    }
}
