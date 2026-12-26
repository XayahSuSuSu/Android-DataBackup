package com.xayah.core.hfx

import top.weixiansen574.hybridfilexfer.core.TransferConnection
import top.weixiansen574.hybridfilexfer.core.TransferIdentifiers
import top.weixiansen574.nio.DataByteChannel
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.Locale
import java.util.Timer
import java.util.UUID
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import kotlin.concurrent.schedule

internal class StreamPeer(val control: DataByteChannel, val lanes: List<TransferConnection>) {
    fun close() {
        runCatching { control.close() }
        lanes.forEach { runCatching { it.close() } }
    }
}

/** One producer and one replay window survive transport replacement. */
internal class ConfirmedStream(
    private val input: InputStream,
    private val pool: LinkedBlockingDeque<ByteBuffer>,
    private val destination: String,
    private val modified: Long,
    private val validatePack: () -> Pair<Boolean, String>,
    private val progress: (Long, Long) -> Unit,
    private val diagnostic: ((String) -> Unit)?,
    private val checkActive: (() -> Unit)?,
    private val usbDrops: (() -> Long?)?,
) {
    private val id = UUID.randomUUID().toString()
    private val window = ConfirmedWindow(pool, pool.size)
    private val cancelled = AtomicBoolean()
    private val sourceError = AtomicReference<Throwable?>()
    private val current = AtomicReference<StreamPeer?>()
    private val lastSpeed = AtomicLong()
    private val reader = Thread(::readSource, "HFX_pack")
    private var started = false
    private var finalReceived = false
    private var lastSampleNs = System.nanoTime()
    private var lastSampleBytes = 0L
    private var lastDiagNs = lastSampleNs

    fun run(initial: StreamPeer, reconnect: (() -> StreamPeer)?): Long {
        var peer = initial
        var reconnects = 0
        var noProgress = 0
        var previous = 0L
        var needConnection = false
        try {
            while (true) {
                checkActive?.invoke()
                try {
                    if (needConnection) {
                        sourceError.get()?.let { throw it }
                        peer = checkNotNull(reconnect).invoke()
                    }
                    current.set(peer)
                    attempt(peer)
                    break
                } catch (e: IOException) {
                    peer.close()
                    checkActive?.invoke()
                    sourceError.get()?.let { throw it }
                    if (e is StreamProtocolError || finalReceived || reconnect == null) throw e
                    val position = window.confirmed
                    if (position > previous) noProgress = 1 else noProgress++
                    if (reconnects >= 6 || noProgress > 2) {
                        throw IOException("连续流多次重连仍未恢复，已停止传输", e)
                    }
                    previous = position
                    reconnects++
                    log("state=reconnecting attempt=$reconnects ackBytes=$position")
                    current.set(null)
                    needConnection = true
                    if (noProgress > 1) {
                        repeat(5) {
                            checkActive?.invoke()
                            Thread.sleep(100L)
                        }
                    }
                }
            }
            joinOwners(listOf(reader))
            sourceError.get()?.let { throw it }
            checkActive?.invoke()
            if (!started || window.confirmed != window.produced) {
                throw StreamProtocolError("电脑接收长度与归档长度不一致")
            }
            val result = try {
                validatePack()
            } catch (e: Exception) {
                false to e.toString()
            }
            checkActive?.invoke()
            finishCommit(peer.control, result)
            progress(window.produced, lastSpeed.get())
            log("state=committed bytes=${window.produced} reconnects=$reconnects ${window.summary()}")
            return window.produced
        } finally {
            current.set(null)
            cancelled.set(true)
            window.stop()
            if (reader.isAlive) {
                reader.interrupt()
                runCatching { input.close() }
                joinOwners(listOf(reader))
            }
            window.recycle()
        }
    }

    private fun finishCommit(ct: DataByteChannel, result: Pair<Boolean, String>) {
        // File sync can take much longer than one data write. Keep a separate
        // deadline and never replay an archive whose commit may have succeeded.
        val timer = Timer("HFX_commit", true)
        val waiting = AtomicBoolean(true)
        val until = System.nanoTime() + 120_000_000_000L
        try {
            timer.schedule(250L, 250L) {
                val aborted = runCatching { checkActive?.invoke() }.isFailure
                if ((aborted || System.nanoTime() >= until) && waiting.compareAndSet(true, false)) {
                    runCatching { ct.close() }
                }
            }
            ct.writeBoolean(result.first)
            ct.writeLong(window.produced)
            if (!result.first) {
                ct.writeUTF(result.second.take(16_000))
                ct.readBoolean()
                throw StreamProtocolError("手机端打包失败: ${result.second}")
            }
            when (ct.readUnsignedByte()) {
                1 -> Unit
                0 -> throw StreamProtocolError("电脑提交归档失败: ${ct.readUTF()}")
                else -> throw IOException("未知提交回执")
            }
        } catch (e: IOException) {
            if (e is StreamProtocolError) throw e
            if (!result.first) throw IOException("手机端打包失败: ${result.second}", e)
            throw IOException("提交回执丢失，请核对电脑端归档，未自动重传", e)
        } finally {
            waiting.set(false)
            timer.cancel()
        }
    }

    private fun readSource() {
        try {
            val source = StreamBlockReader(input)
            while (!cancelled.get()) {
                val data = pool.take()
                var retained = false
                try {
                    val n = source.fill(data, cancelled)
                    if (n == 0 || cancelled.get()) break
                    window.offer(data, n)
                    retained = true
                } finally {
                    if (!retained) pool.add(data)
                }
            }
            if (!cancelled.get()) window.finish()
        } catch (e: Throwable) {
            if (!cancelled.get()) {
                sourceError.set(e)
                window.stop()
                current.get()?.close()
            }
        }
    }

    private fun attempt(peer: StreamPeer) {
        val ct = peer.control
        val failure = AtomicReference<Throwable?>()
        val done = AtomicBoolean()
        val deadline = AtomicLong(System.nanoTime() + 30_000_000_000L)
        val workers = ArrayList<Thread>(peer.lanes.size + 1)
        fun fail(error: Throwable) {
            if (!done.get() && failure.compareAndSet(null, error)) {
                peer.close()
                window.stop()
            }
        }
        val monitor = Thread({
            try {
                while (!done.get()) {
                    Thread.sleep(100)
                    if (done.get()) break
                    checkActive?.invoke()
                    val now = System.nanoTime()
                    val timeout = if (now > deadline.get()) "response_timeout" else window.tick(usbDrops?.invoke())
                    if (timeout != null) {
                        log("state=$timeout ${window.summary()}")
                        fail(IOException("电脑或传输通道长时间无响应 ($timeout)"))
                        break
                    }
                    if (now - lastSampleNs >= 1_000_000_000L) sample(now)
                }
            } catch (e: Throwable) {
                fail(e)
            }
        }, "HFX_watch")
        workers.add(monitor)
        try {
            sourceError.get()?.let { throw it }
            monitor.start()
            val resume = if (started) window.confirmed else -1L
            ct.writeShort(26)
            ct.writeUTF(destination)
            ct.writeLong(modified)
            ct.writeBoolean(true)
            ct.writeUTF(id)
            ct.writeLong(resume)
            when (ct.readUnsignedByte()) {
                1 -> Unit
                0 -> throw StreamProtocolError("电脑拒绝接收归档: ${ct.readUTF()}")
                else -> throw StreamProtocolError("无效的连续流握手响应")
            }
            val prefix = ct.readLong()
            window.begin(peer.lanes.map { it.iName }, prefix)
            deadline.set(Long.MAX_VALUE)
            log("mode=confirmed startBytes=$prefix resumed=$started lanes=${peer.lanes.size}")
            if (!started) {
                started = true
                reader.start()
            }
            for ((index, conn) in peer.lanes.withIndex()) {
                val worker = Thread({
                    try {
                        send(index, conn)
                    } catch (e: Throwable) {
                        fail(e)
                    }
                }, "HFX_send_${conn.iName}")
                workers.add(worker)
                worker.start()
            }
            while (true) {
                when (ct.readUnsignedByte()) {
                    0 -> throw StreamProtocolError("电脑接收失败: ${ct.readUTF()}")
                    1 -> {
                        val total = ct.readLong()
                        finalReceived = true
                        window.acknowledge(total, final = true)
                        break
                    }
                    2 -> window.acknowledge(ct.readLong())
                    else -> throw StreamProtocolError("未知连续流确认消息")
                }
            }
        } catch (e: Throwable) {
            // Closing sibling sockets also makes their writes fail. Preserve
            // a definitive rejection instead of treating it as a link loss.
            val reason = if (e is StreamProtocolError) e else sourceError.get() ?: failure.get() ?: e
            done.set(true)
            peer.close()
            throw reason
        } finally {
            done.set(true)
            window.stop()
            monitor.interrupt()
            joinOwners(workers)
        }
        failure.get()?.let { throw it }
    }

    private fun send(index: Int, conn: TransferConnection) {
        val crc = CRC32()
        val header = ByteBuffer.allocateDirect(18)
        val parts = arrayOf(header, header)
        while (true) {
            val frame = window.take(index) ?: break
            var success = false
            try {
                // A rescue may overlap its original write. Never mutate the
                // shared position/limit or recycle before both writes exit.
                val bytes = frame.data.duplicate()
                bytes.flip()
                crc.reset()
                crc.update(bytes)
                bytes.rewind()
                header.clear()
                header.putShort(TransferIdentifiers.STREAM_BLOCK)
                header.putLong(frame.offset)
                header.putInt(frame.size)
                header.putInt(crc.value.toInt())
                header.flip()
                parts[1] = bytes
                conn.channel.writeFrame(parts)
                success = true
            } finally {
                window.release(index, frame, success)
            }
        }
        conn.channel.writeShort(TransferIdentifiers.EOF.toInt())
    }

    private fun sample(now: Long) {
        val bytes = window.confirmed
        val rate = ((bytes - lastSampleBytes) * 1e9 / (now - lastSampleNs)).toLong()
        lastSampleBytes = bytes
        lastSampleNs = now
        lastSpeed.set(rate)
        progress(bytes, rate)
        if (now - lastDiagNs >= 5_000_000_000L) {
            lastDiagNs = now
            log(String.format(Locale.US, "speed=%.1fMiB/s %s", rate / 1048576.0, window.summary()))
        }
    }

    private fun log(message: String) {
        runCatching { diagnostic?.invoke(message) }
    }

    private fun joinOwners(threads: List<Thread>) {
        var interrupted = false
        for (thread in threads) {
            while (thread.isAlive) {
                try { thread.join() } catch (_: InterruptedException) { interrupted = true }
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }
}
