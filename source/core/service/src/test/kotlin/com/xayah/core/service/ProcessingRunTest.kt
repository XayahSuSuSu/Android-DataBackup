package com.xayah.core.service

import com.xayah.core.service.util.ArchiveScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProcessingRunTest {
    @Test
    fun stopDrainsActiveArchivesAndCancelsQueuedPartitionsBeforeRelease() = runBlocking {
        withTimeout(5_000) {
            for (width in 1..4) {
                val run = ProcessingRun()
                val ready = CompletableDeferred<Unit>()
                var started = 0
                var stopped = 0
                var released = false
                val task = launch {
                    run.execute {
                        ArchiveScheduler(width).archives {
                            if (++started == width) ready.complete(Unit)
                            try {
                                awaitCancellation()
                            } finally {
                                withContext(NonCancellable) {
                                    yield()
                                    check(!released)
                                    stopped++
                                }
                            }
                        }
                    }
                }
                ready.await()
                val queued = launch { run.execute { error("Queued run started after stop") } }
                yield()
                run.stop {
                    assertEquals(width, stopped)
                    released = true
                }
                task.join()
                queued.join()
                assertTrue(task.isCancelled && queued.isCancelled)
                assertEquals(width, started)
            }
        }
    }

    @Test
    fun stopBetweenInitializationAndProcessingRequiresANewBinding() = runBlocking {
        val run = ProcessingRun()
        run.execute(initialize = true) {}
        run.stop {}
        assertTrue(runCatching { run.execute { error("Already unbound") } }.exceptionOrNull() is CancellationException)
        run.execute(initialize = true) {}
        assertEquals(42, run.execute { 42 })
    }
}
