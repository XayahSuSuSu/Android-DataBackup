package com.xayah.core.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One binding, from initialization through the last archive and post-processing. */
internal class ProcessingRun {
    private val phases = Mutex()
    private var active: Job? = null
    private var closed = false

    suspend fun <T> execute(initialize: Boolean = false, block: suspend () -> T): T = phases.withLock {
        try {
            coroutineScope {
                synchronized(this@ProcessingRun) {
                    if (initialize) closed = false
                    if (closed) throw CancellationException("Processing stopped")
                    active = coroutineContext.job
                }
                coroutineContext.ensureActive()
                block()
            }
        } finally {
            synchronized(this) {
                active = null
                if (!initialize) closed = true
            }
        }
    }

    suspend fun stop(release: suspend () -> Unit) = withContext(NonCancellable) {
        val job = synchronized(this@ProcessingRun) {
            closed = true
            active
        }
        // Wait for all children, including non-cancellable packer cleanup.
        job?.cancel()
        phases.withLock { release() }
    }
}
