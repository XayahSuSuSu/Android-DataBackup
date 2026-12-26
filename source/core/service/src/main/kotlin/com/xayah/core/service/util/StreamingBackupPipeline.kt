package com.xayah.core.service.util

import android.os.ParcelFileDescriptor
import com.xayah.core.network.client.StreamingCloudClient
import com.xayah.core.rootservice.service.RemoteRootService
import com.xayah.core.util.command.Tar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32

data class StreamBackupResult(
    val isSuccess: Boolean,
    val compressedBytes: Long,
    val logs: List<String>,
)

data class NativeTarSpec(
    val srcDir: String,
    val srcName: String,
    val exclusions: List<String>,
    val followSymlinks: Boolean,
)

// Directory sizes, tar records (headers and padding), and compressed bytes
// have distinct meanings. Never persist an estimate as a fresh source size.
internal data class StreamSourceSize(val estimate: Long, val measured: Long)

internal inline fun streamSourceSize(hint: Long?, measure: () -> Long): StreamSourceSize {
    if (hint != null && hint > 0) return StreamSourceSize(hint, 0L)
    val measured = measure().coerceAtLeast(0L)
    return StreamSourceSize(measured, measured)
}

internal fun resolveEffectiveCompressor(
    compressor: String,
    fastZstdMode: Boolean,
    archives: Int = 1,
    cores: Int = Runtime.getRuntime().availableProcessors(),
): String {
    val trimmed = compressor.trim()
    if (!trimmed.startsWith("zstd ")) return compressor
    val command = if (fastZstdMode && !trimmed.contains("--format=lz4")) {
        "zstd -T0 -q --fast=8"
    } else {
        compressor
    }
    return if (archives > 1) command.replace("-T0", "-T${(cores / archives).coerceAtLeast(1)}") else command
}

// A partial or even full-length last chunk might not have passed CRC before
// disconnect. Re-send it from its start, but never append after a failed resume
// or create a hole when the receiver has lost an earlier, already-deleted chunk.
internal inline fun appendChunkWithRetry(offset: Long, length: Long, resume: () -> Long, append: () -> Unit) {
    repeat(5) { attempt ->
        if (attempt > 0) {
            val size = try {
                resume()
            } catch (e: IOException) {
                if (attempt == 4) throw e
                return@repeat
            }
            if (size !in offset..(offset + length)) {
                throw IOException("Cannot resume at $size, expected $offset..${offset + length}")
            }
        }
        try {
            append()
            return
        } catch (e: IOException) {
            if (attempt == 4) throw e
        }
    }
}

object StreamingBackupPipeline {
    private data class ChunkTask(
        val chunkFile: File,
        val offset: Long,
        val length: Long,
        val crc32: Long,
    )

    suspend fun streamArchiveToRemote(
        client: StreamingCloudClient,
        rootService: RemoteRootService,
        bufferPool: BoundedBufferPool,
        binDir: String,
        streamCommand: Tar.StreamCommand,
        remoteTargetPath: String,
        nativeTarSpec: NativeTarSpec? = null,
        onProgress: (uploadedBytes: Long, speedBytesPerSec: Long, bufferUsedBytes: Long, bufferMaxBytes: Long) -> Unit = { _, _, _, _ -> },
    ): StreamBackupResult {
        val command = streamCommand.copy(
            compressor = resolveEffectiveCompressor(streamCommand.compressor, client.fastZstdMode, client.archiveConcurrency)
        )
        val activeNative = if (client.enableNativeFastTar && nativeTarSpec != null) nativeTarSpec else null
        if (client.continuousStream) {
            return streamContinuousZeroDisk(
                client = client,
                rootService = rootService,
                binDir = binDir,
                streamCommand = command,
                remoteTargetPath = remoteTargetPath,
                nativeTarSpec = activeNative,
                prefetchThreads = client.nativeTarPrefetchThreads,
                onProgress = onProgress,
            )
        }
        return streamChunkedWithDiskBuffer(
            client = client,
            rootService = rootService,
            bufferPool = bufferPool,
            binDir = binDir,
            streamCommand = command,
            remoteTargetPath = remoteTargetPath,
            nativeTarSpec = activeNative,
            prefetchThreads = client.nativeTarPrefetchThreads,
            onProgress = onProgress,
        )
    }

    private suspend fun streamContinuousZeroDisk(
        client: StreamingCloudClient,
        rootService: RemoteRootService,
        binDir: String,
        streamCommand: Tar.StreamCommand,
        remoteTargetPath: String,
        nativeTarSpec: NativeTarSpec?,
        prefetchThreads: Int,
        onProgress: (uploadedBytes: Long, speedBytesPerSec: Long, bufferUsedBytes: Long, bufferMaxBytes: Long) -> Unit,
    ): StreamBackupResult = withContext(Dispatchers.IO) {
        val sessionId = "cstream_${UUID.randomUUID()}"
        val lastModified = System.currentTimeMillis()
        var rootProcessStarted = false
        var stderrCollected = ""
        val transferContext = currentCoroutineContext()
        // Binder waitForExit and blocking pipe reads are not coroutine
        // suspension points. Kill only this job's packer on cancellation.
        val cancelPack = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!transferContext.isActive) withContext(NonCancellable + Dispatchers.IO) {
                    runCatching { rootService.killStreamingCommand(sessionId) }
                }
            }
        }
        try {
            transferContext.ensureActive()
            val pfd = if (nativeTarSpec != null) {
                rootService.startNativeTarCommand(
                    sessionId = sessionId,
                    binDir = binDir,
                    srcDir = nativeTarSpec.srcDir,
                    srcName = nativeTarSpec.srcName,
                    exclusions = nativeTarSpec.exclusions,
                    followSymlinks = nativeTarSpec.followSymlinks,
                    compressor = streamCommand.compressor,
                    prefetchThreads = prefetchThreads,
                    archiveCount = client.archiveConcurrency,
                )
            } else {
                rootService.startStreamingCommand(sessionId, binDir, streamCommand.pack, streamCommand.compressor)
            }
            rootProcessStarted = true
            val totalCompressed = ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                transferContext.ensureActive()
                client.streamContinuous(
                    inputStream = input,
                    targetVirtualPath = remoteTargetPath,
                    lastModified = lastModified,
                    checkActive = { transferContext.ensureActive() },
                    validatePackResult = {
                        transferContext.ensureActive()
                        val exitCode = runBlocking { rootService.waitStreamingCommand(sessionId) }
                        stderrCollected = runBlocking { rootService.getStreamingCommandStderr(sessionId) }
                        rootProcessStarted = false
                        transferContext.ensureActive()
                        if (exitCode == 0) {
                            true to ""
                        } else {
                            false to "Pack command exited with code $exitCode: $stderrCollected"
                        }
                    },
                    onProgress = { uploaded, speed ->
                        // 连续流模式下手机磁盘缓冲占用为 0
                        onProgress(uploaded, speed, 0L, 0L)
                    },
                )
            }
            StreamBackupResult(
                isSuccess = true,
                compressedBytes = totalCompressed,
                logs = if (stderrCollected.isNotBlank()) listOf(stderrCollected) else emptyList(),
            )
        } catch (e: Throwable) {
            if (rootProcessStarted) {
                stderrCollected = withContext(NonCancellable) { rootService.killStreamingCommand(sessionId) }
            }
            if (e is CancellationException) throw e
            currentCoroutineContext().ensureActive()
            val logs = mutableListOf("Continuous stream error: ${e.message ?: e}")
            if (stderrCollected.isNotBlank()) logs.add(stderrCollected)
            StreamBackupResult(
                isSuccess = false,
                compressedBytes = 0L,
                logs = logs,
            )
        } finally {
            cancelPack.cancel()
        }
    }

    private suspend fun streamChunkedWithDiskBuffer(
        client: StreamingCloudClient,
        rootService: RemoteRootService,
        bufferPool: BoundedBufferPool,
        binDir: String,
        streamCommand: Tar.StreamCommand,
        remoteTargetPath: String,
        nativeTarSpec: NativeTarSpec?,
        prefetchThreads: Int,
        onProgress: (uploadedBytes: Long, speedBytesPerSec: Long, bufferUsedBytes: Long, bufferMaxBytes: Long) -> Unit,
    ): StreamBackupResult {
        val streamId = UUID.randomUUID().toString()
        val sessionId = "stream_$streamId"
        val lastModified = System.currentTimeMillis()
        val jobDir = File(bufferPool.streamRootDir, streamId).apply { mkdirs() }
        val failure = AtomicReference<Throwable?>(null)
        val totalProducedBytes = AtomicLong(0L)
        val uploadedTotalBytes = AtomicLong(0L)
        val lastSpeedBytesPerSec = AtomicLong(0L)
        val abortStderr = AtomicReference("")
        val chunkQueue = Channel<ChunkTask>(Channel.UNLIMITED, onUndeliveredElement = { bufferPool.release(it.length) })
        var streamStartedOnRemote = false
        var rootProcessStarted = false
        var readEnd: ParcelFileDescriptor? = null

        suspend fun abortPack() = withContext(NonCancellable) {
            val stderr = rootService.killStreamingCommand(sessionId)
            if (stderr.isNotBlank()) abortStderr.set(stderr)
        }

        try {
            client.streamBegin(streamId, remoteTargetPath, lastModified)
            streamStartedOnRemote = true

            val pfd = if (nativeTarSpec != null) {
                rootService.startNativeTarCommand(
                    sessionId = sessionId,
                    binDir = binDir,
                    srcDir = nativeTarSpec.srcDir,
                    srcName = nativeTarSpec.srcName,
                    exclusions = nativeTarSpec.exclusions,
                    followSymlinks = nativeTarSpec.followSymlinks,
                    compressor = streamCommand.compressor,
                    prefetchThreads = prefetchThreads,
                )
            } else {
                rootService.startStreamingCommand(sessionId, binDir, streamCommand.pack, streamCommand.compressor)
            }
            readEnd = pfd
            rootProcessStarted = true

            val chunkSize = bufferPool.effectiveChunkBytes

            coroutineScope {
                val producer = launch(Dispatchers.IO) {
                    val readBuf = ByteArray(256 * 1024)
                    var chunkIndex = 0
                    var totalOffset = 0L
                    try {
                        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                            val firstRead = input.read(readBuf)
                            if (firstRead == -1) {
                                // 0 字节空流：直接结束，后续 STREAM_COMMIT(0)
                                return@use
                            }

                            var pendingLen = firstRead
                            while (pendingLen > 0 && failure.get() == null) {
                                bufferPool.acquire(chunkSize) { !isActive || failure.get() != null }
                                val chunkFile = File(jobDir, "chunk_%06d.part".format(chunkIndex))
                                val crc = CRC32()
                                var writtenInChunk = 0L
                                var transferredToQueue = false
                                try {
                                    FileOutputStream(chunkFile).use { fos ->
                                        // 先写入上次预读的缓冲
                                        val firstToWrite = minOf(pendingLen.toLong(), chunkSize - writtenInChunk).toInt()
                                        fos.write(readBuf, 0, firstToWrite)
                                        crc.update(readBuf, 0, firstToWrite)
                                        writtenInChunk += firstToWrite
                                        pendingLen = 0

                                        while (writtenInChunk < chunkSize && failure.get() == null) {
                                            ensureActive()
                                            val maxRead = minOf(readBuf.size.toLong(), chunkSize - writtenInChunk).toInt()
                                            val n = input.read(readBuf, 0, maxRead)
                                            if (n == -1) {
                                                break
                                            }
                                            if (n > 0) {
                                                fos.write(readBuf, 0, n)
                                                crc.update(readBuf, 0, n)
                                                writtenInChunk += n
                                            }
                                        }
                                        fos.flush()
                                    }
                                    ensureActive()
                                    if (failure.get() != null) break
                                    bufferPool.adjustAndReleaseDelta(chunkSize, writtenInChunk)
                                    // send() hands ownership to the receiver or onUndeliveredElement.
                                    transferredToQueue = true
                                    chunkQueue.send(
                                        ChunkTask(
                                            chunkFile = chunkFile,
                                            offset = totalOffset,
                                            length = writtenInChunk,
                                            crc32 = crc.value,
                                        )
                                    )
                                    totalOffset += writtenInChunk
                                    totalProducedBytes.set(totalOffset)
                                    chunkIndex++

                                    // 预读下一片首块以判断是否已到流尾 EOF
                                    if (failure.get() == null) {
                                        val nextRead = input.read(readBuf)
                                        pendingLen = if (nextRead == -1) 0 else nextRead
                                    }
                                } finally {
                                    if (!transferredToQueue) {
                                        chunkFile.delete()
                                        bufferPool.release(chunkSize)
                                    }
                                }
                            }
                        }
                    } catch (e: Throwable) {
                        failure.compareAndSet(null, e)
                        abortPack()
                        if (e is CancellationException) throw e
                    } finally {
                        chunkQueue.close()
                    }
                }

                val consumer = launch(Dispatchers.IO) {
                    try {
                        for (task in chunkQueue) {
                            try {
                                if (failure.get() != null) break
                                appendChunkWithRetry(task.offset, task.length, resume = {
                                    ensureActive()
                                    client.reconnectTransport()
                                    client.streamResume(streamId, remoteTargetPath, lastModified)
                                }) {
                                    ensureActive()
                                    client.streamAppendChunk(
                                        streamId = streamId,
                                        chunkFilePath = task.chunkFile.absolutePath,
                                        chunkOffset = task.offset,
                                        chunkCrc32 = task.crc32,
                                        onProgress = { sent, _ ->
                                            onProgress(
                                                task.offset + sent,
                                                lastSpeedBytesPerSec.get(),
                                                bufferPool.usedBytes.get(),
                                                bufferPool.effectiveMaxBytes,
                                            )
                                        },
                                        onSpeedBytesPerSec = lastSpeedBytesPerSec::set,
                                    )
                                }
                            } finally {
                                task.chunkFile.delete()
                                bufferPool.release(task.length)
                            }
                            val doneBytes = uploadedTotalBytes.addAndGet(task.length)
                            onProgress(
                                doneBytes,
                                lastSpeedBytesPerSec.get(),
                                bufferPool.usedBytes.get(),
                                bufferPool.effectiveMaxBytes,
                            )
                        }
                    } catch (e: Throwable) {
                        failure.compareAndSet(null, e)
                        abortPack()
                        if (e is CancellationException) throw e
                    }
                }

                producer.join()
                consumer.join()
            }

            val exitCode = rootService.waitStreamingCommand(sessionId)
            val stderrLog = rootService.getStreamingCommandStderr(sessionId).ifBlank { abortStderr.get() }
            rootProcessStarted = false
            val err = failure.get()

            currentCoroutineContext().ensureActive()
            if (err is CancellationException) throw err
            return if (err == null && exitCode == 0) {
                val finalSize = totalProducedBytes.get()
                check(uploadedTotalBytes.get() == finalSize) { "Some archive chunks were not uploaded" }
                client.streamCommit(streamId, finalSize)
                StreamBackupResult(
                    isSuccess = true,
                    compressedBytes = finalSize,
                    logs = if (stderrLog.isNotBlank()) listOf(stderrLog) else emptyList(),
                )
            } else {
                if (streamStartedOnRemote) {
                    runCatching { client.streamAbort(streamId) }
                }
                val logs = mutableListOf<String>()
                if (err != null) logs.add("Streaming error: ${err.message ?: err}")
                if (exitCode != 0) logs.add("Pack command exited with code $exitCode")
                if (stderrLog.isNotBlank()) logs.add(stderrLog)
                StreamBackupResult(
                    isSuccess = false,
                    compressedBytes = 0L,
                    logs = logs,
                )
            }
        } catch (e: Throwable) {
            if (rootProcessStarted) {
                abortPack()
            }
            if (streamStartedOnRemote) {
                runCatching { client.streamAbort(streamId) }
            }
            if (e is CancellationException) throw e
            currentCoroutineContext().ensureActive()
            return StreamBackupResult(
                isSuccess = false,
                compressedBytes = 0L,
                logs = listOf("Streaming pipeline exception: ${e.message ?: e}", abortStderr.get()).filter { it.isNotBlank() },
            )
        } finally {
            chunkQueue.cancel()
            runCatching { readEnd?.close() }
            // 兜底清理该任务目录，确保绝不残留本地垃圾分片
            runCatching { jobDir.deleteRecursively() }
        }
    }
}

