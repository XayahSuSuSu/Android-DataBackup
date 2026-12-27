package com.xayah.core.service.util

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import java.io.Closeable

internal fun formatCompactSize(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) String.format("%.2fGB", mb / 1024.0) else String.format("%.1fMB", mb)
}

/**
 * The foreground backup service and the processing screen share a process.
 * Keep transient counters here so Room only receives stage and result updates.
 * A key belongs to one task detail and stage, regardless of the list order.
 */
class StreamingProgress internal constructor(
    taskId: Long,
    detailId: Long,
    stage: Int,
    private val clock: () -> Long = System::nanoTime,
) : Closeable {
    private data class Key(val taskId: Long, val detailId: Long, val stage: Int)
    private data class Sample(val content: String, val speed: Long)

    companion object {
        private val active = MutableStateFlow<Map<Key, Sample>>(emptyMap())

        fun observe(taskId: Long, detailId: Long, stage: Int): Flow<String?> {
            val key = Key(taskId, detailId, stage)
            return active.map { it[key]?.content }.distinctUntilChanged()
        }

        fun observeDetail(taskId: Long, detailId: Long): Flow<Map<Int, String>> = active.map { samples ->
            samples.filterKeys { it.taskId == taskId && it.detailId == detailId }
                .mapKeys { it.key.stage }.mapValues { it.value.content }
        }.distinctUntilChanged()

        fun observeParallel(taskId: Long): Flow<String?> = active.map { samples ->
            val current = samples.filterKeys { it.taskId == taskId }.values
            if (current.size < 2) null else "${current.size} 个归档并发 · 合计 ${formatCompactSize(current.sumOf { it.speed })}/s"
        }.distinctUntilChanged()
    }

    private val key = Key(taskId, detailId, stage)
    private var closed = false
    private var lastUpdate: Long? = null
    private var lastBytes = 0L

    // Parallel channels may report progress concurrently or out of order.
    @Synchronized
    internal fun publish(uploaded: Long, speed: Long, bufferUsed: Long, bufferMax: Long) {
        if (closed || uploaded < lastBytes) return
        val now = clock()
        lastUpdate?.let { if (now - it < 1_000_000_000L) return }
        lastUpdate = now
        lastBytes = uploaded
        val buffer = if (bufferMax <= 0L) "连续流 · 手机暂存 0 MB" else "Buf ${formatCompactSize(bufferUsed)}/${formatCompactSize(bufferMax)}"
        val content = "${formatCompactSize(uploaded)} | ${formatCompactSize(speed)}/s | $buffer"
        active.update { it + (key to Sample(content, speed)) }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        active.update { it - key }
    }
}
