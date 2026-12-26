package com.xayah.core.service.util

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class StreamingProgressTest {
    private val mib = 1024L * 1024

    @Test
    fun samplesAtMostOncePerSecondAndIgnoresOutOfOrderUpdates() = runBlocking {
        var now = 0L
        val stream = StreamingProgress.observe(1, 7, 1)
        StreamingProgress(1, 7, 1) { now }.use { progress ->
            progress.publish(mib, 0, 0, 0)
            val initial = stream.first()
            assertNotNull(initial)
            assertTrue(initial!!.contains("连续流 · 手机暂存 0 MB"))
            now = 999_999_999
            progress.publish(2 * mib, mib, 0, 0)
            assertEquals(initial, stream.first())
            now++
            progress.publish(3 * mib, mib, 0, 0)
            val second = stream.first()
            assertNotEquals(initial, second)
            now += 1_000_000_000
            progress.publish(2 * mib, mib, 0, 0)
            assertEquals(second, stream.first())
        }
        assertNull(stream.first())
    }

    @Test
    fun parallelSpeedsAndRowsAreIsolatedByTaskAndDetail() = runBlocking {
        StreamingProgress(101, 7, 3).use { first ->
            first.publish(mib, mib, 0, 0)
            StreamingProgress(101, 7, 1).use { second ->
                second.publish(2 * mib, 2 * mib, 0, 0)
                StreamingProgress(102, 7, 3).use { other ->
                    other.publish(8 * mib, 8 * mib, 0, 0)
                    assertEquals(setOf(1, 3), StreamingProgress.observeDetail(101, 7).first().keys)
                    assertTrue(StreamingProgress.observeParallel(101).first()!!.contains(formatCompactSize(3 * mib)))
                }
            }
            assertNull(StreamingProgress.observeParallel(101).first())
            assertEquals(setOf(3), StreamingProgress.observeDetail(101, 7).first().keys)
        }
    }

    @Test
    fun isolatesDetailAndStageAndClearsOnFailure() = runBlocking {
        StreamingProgress(3, 4, 0).use { other ->
            other.publish(2 * mib, mib, mib, 3 * mib)
            val progress = StreamingProgress(2, 4, 0)
            progress.publish(mib, mib, 0, 0)
            assertNotNull(StreamingProgress.observe(2, 4, 0).first())
            assertNull(StreamingProgress.observe(2, 5, 0).first())
            assertNull(StreamingProgress.observe(2, 4, 1).first())
            assertThrows(IOException::class.java) {
                progress.use { throw IOException("interrupted") }
            }
            assertNull(StreamingProgress.observe(2, 4, 0).first())
            assertTrue(StreamingProgress.observe(3, 4, 0).first()!!.contains("Buf"))
        }
        assertNull(StreamingProgress.observe(3, 4, 0).first())
    }

    @Test(timeout = 5000)
    fun closingWhileSendersAreActiveRejectsLateCallbacks() = runBlocking {
        val progress = StreamingProgress(4, 9, 2)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val workers = List(8) {
                pool.submit {
                    start.await()
                    repeat(1000) { progress.publish(it * mib, mib, 0, 0) }
                }
            }
            start.countDown()
            progress.close()
            workers.forEach { it.get(2, TimeUnit.SECONDS) }
            progress.publish(1001 * mib, mib, 0, 0)
            assertNull(StreamingProgress.observe(4, 9, 2).first())
        } finally {
            progress.close()
            pool.shutdownNow()
        }
    }
}
