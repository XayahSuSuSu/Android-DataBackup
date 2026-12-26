package com.xayah.core.hfx

import top.weixiansen574.hybridfilexfer.core.ContinuousStreamBlock
import java.nio.ByteBuffer

internal fun channelLinkGroup(name: String): String {
    if (name == NetInterfaceDiscoverer.USB_ADB_NAME || name.startsWith("${NetInterfaceDiscoverer.USB_ADB_NAME}_")) {
        return NetInterfaceDiscoverer.USB_ADB_NAME
    }
    val idx = name.lastIndexOf('_')
    if (idx > 0 && idx < name.lastIndex && name.substring(idx + 1).all { it.isDigit() }) {
        return name.substring(0, idx)
    }
    return name
}

internal interface StreamScheduler {
    /** Ownership transfers only on success. An abort can race the producer's last read. */
    fun enqueue(block: ContinuousStreamBlock): Boolean
    fun finishProducer()
    fun abort(sentinel: ContinuousStreamBlock): List<ByteBuffer>
    fun take(socketIndex: Int): ContinuousStreamBlock
    fun complete(socketIndex: Int, offset: Long, bytes: Int, elapsedNs: Long)
    fun recommendedSendBufBytes(socketIndex: Int, configuredMaxBytes: Int): Int? = null
    fun formatStatsSummary(): String? = null
}

