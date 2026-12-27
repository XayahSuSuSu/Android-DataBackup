package com.xayah.core.service.util

import com.xayah.core.model.DataType
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.yield
import java.util.concurrent.atomic.AtomicInteger

// Same order as the six rows of an application processing card. The stage
// identity does not change when a different archive finishes first.
internal val packageStages = listOf(
    DataType.PACKAGE_APK, DataType.PACKAGE_USER, DataType.PACKAGE_USER_DE,
    DataType.PACKAGE_DATA, DataType.PACKAGE_OBB, DataType.PACKAGE_MEDIA,
)

internal class ArchiveScheduler(private val width: Int) {
    private val permits = Semaphore(width)
    private val submit = Mutex()
    private val partitions = listOf(
        DataType.PACKAGE_USER, DataType.PACKAGE_DATA, DataType.PACKAGE_MEDIA,
        DataType.PACKAGE_OBB, DataType.PACKAGE_USER_DE, DataType.PACKAGE_APK,
    )

    // Submit one app's partitions together to the FIFO semaphore. A permit
    // belongs to a single archive, never to the entire application. Other
    // apps can fill idle slots without waiting for this app's longest stream.
    suspend fun archives(backup: suspend (DataType) -> Unit) {
        if (width == 1) {
            for (type in packageStages) {
                currentCoroutineContext().ensureActive()
                backup(type)
            }
            return
        }
        coroutineScope {
            val jobs = submit.withLock {
                partitions.map { type ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        permits.withPermit {
                            // Enqueue before dispatching blocking root/transport work.
                            yield()
                            backup(type)
                        }
                    }
                }
            }
            jobs.awaitAll()
        }
    }

    // Bound the number of prepared apps (and outstanding partition jobs).
    suspend fun <T> forEachPackage(items: List<T>, action: suspend (T) -> Unit) {
        if (width == 1) {
            for (item in items) {
                currentCoroutineContext().ensureActive()
                action(item)
            }
            return
        }
        coroutineScope {
            val next = AtomicInteger()
            // Await explicitly so a cancelled packer cannot look like a
            // successfully joined package with an unfinished stage.
            List(minOf(width, items.size)) {
                async {
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val index = next.getAndIncrement()
                        if (index >= items.size) break
                        action(items[index])
                    }
                }
            }.awaitAll()
        }
    }
}
