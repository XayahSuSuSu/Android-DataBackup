package com.xayah.core.network.client

import com.xayah.core.model.CompressionType
import java.io.InputStream

interface StreamingCloudClient : CloudClient {
    val maxBufferBytes: Long
    val chunkSizeBytes: Long
    val continuousStream: Boolean
    val inlineCrc32: Boolean
    val fastZstdMode: Boolean
        get() = false
    val archiveCompressionOverride: CompressionType?
        get() = null
    val enableNativeFastTar: Boolean
        get() = false
    val nativeTarPrefetchThreads: Int
        get() = 3
    /** Only package backups opt into independent confirmed streams. */
    fun prepareArchiveWorkers(): Int = 1
    val archiveConcurrency: Int
        get() = 1
    fun isTransportConnected(): Boolean
    fun reconnectTransport()
    fun streamBegin(streamId: String, targetVirtualPath: String, lastModified: Long)
    fun streamResume(streamId: String, targetVirtualPath: String, lastModified: Long): Long
    fun streamAppendChunk(
        streamId: String,
        chunkFilePath: String,
        chunkOffset: Long,
        chunkCrc32: Long,
        onProgress: (sent: Long, total: Long) -> Unit,
        onSpeedBytesPerSec: (Long) -> Unit = {},
    )
    fun streamCommit(streamId: String, expectedTotalSize: Long)
    fun streamAbort(streamId: String)
    fun streamContinuous(
        inputStream: InputStream,
        targetVirtualPath: String,
        lastModified: Long,
        validatePackResult: () -> Pair<Boolean, String>,
        onProgress: (uploadedBytes: Long, speedBytesPerSec: Long) -> Unit = { _, _ -> },
    ): Long

    // Existing transports keep the original stream operation. NewLink also
    // checks the parent job while its blocking I/O and recovery are in flight.
    fun streamContinuous(
        inputStream: InputStream,
        targetVirtualPath: String,
        lastModified: Long,
        validatePackResult: () -> Pair<Boolean, String>,
        checkActive: () -> Unit,
        onProgress: (uploadedBytes: Long, speedBytesPerSec: Long) -> Unit,
    ): Long {
        checkActive()
        return streamContinuous(inputStream, targetVirtualPath, lastModified, validatePackResult, onProgress)
    }
}
