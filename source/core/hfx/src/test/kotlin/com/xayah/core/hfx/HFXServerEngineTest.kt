package com.xayah.core.hfx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import top.weixiansen574.hybridfilexfer.core.ControllerIdentifiers
import top.weixiansen574.hybridfilexfer.core.FileBlock
import top.weixiansen574.hybridfilexfer.core.TransferIdentifiers
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class HFXServerEngineTest {
    @get:Rule val temp = TemporaryFolder()

    private fun withPeer(
        peer: (DataInputStream, DataOutputStream) -> Unit,
        transfer: HFXServerEngine.() -> Unit,
    ) {
        val engine = HFXServerEngine()
        val port = ServerSocket(0).use { it.localPort }
        val client = FutureTask {
            val socket = (1..100).firstNotNullOf {
                runCatching { Socket("127.0.0.1", port) }.getOrElse { Thread.sleep(10); null }
            }
            socket.use {
                it.soTimeout = 3000
                val input = DataInputStream(it.getInputStream())
                val output = DataOutputStream(it.getOutputStream())
                output.writeBytes("HFXC")
                output.writeInt(401)
                assertTrue(input.readBoolean())
                assertEquals(1, input.readInt())
                val name = input.readUTF()
                repeat(2) { input.readFully(ByteArray(input.readUnsignedByte())) }
                Socket("127.0.0.1", port).use { data ->
                    output.writeBoolean(true)
                    output.writeUTF(name)
                    assertTrue(input.readBoolean())
                    input.readInt()
                    output.writeBoolean(true)
                    assertTrue(input.readBoolean())
                    output.writeInt(0)
                    output.writeUTF("/")
                    peer(input, DataOutputStream(data.getOutputStream()))
                }
            }
        }
        thread(isDaemon = true) { client.run() }
        try {
            val links = NetInterfaceDiscoverer.resolveEnabled(listOf(NetInterfaceDiscoverer.USB_ADB_NAME), 1)
            engine.startAndWaitClient(port, links, localBufferCount = 1, timeoutMs = 3000)
            engine.transfer()
            client.get(4, TimeUnit.SECONDS)
            assertFalse(engine.isConnected())
        } finally {
            engine.forceClose()
        }
    }

    @Test(timeout = 8000)
    fun oldHfx3PeerDoesNotReceiveWorkerCommands() =
        checkLegacyPeer(HfxLinkProfile.NEW_LINK_NCM, "/#HFX3")

    @Test(timeout = 8000)
    fun classicNeedsExactAdbCapabilityBeforeOpeningWorkers() =
        checkLegacyPeer(HfxLinkProfile.CLASSIC_ADB, "/#HFX3#PAR1#FLEX1#REPAIR1#ADB10")

    @Test(timeout = 8000)
    fun classicNeedsHfx3BeforeSwitchingToConfirmedAdb() =
        checkLegacyPeer(HfxLinkProfile.CLASSIC_ADB, "/#PAR1#FLEX1#REPAIR1#ADB1")

    private fun checkLegacyPeer(profile: HfxLinkProfile, capabilities: String) {
        val port = ServerSocket(0).use { it.localPort }
        val engine = HFXServerEngine(linkProfile = profile)
        val peer = FutureTask {
            val control = (1..100).firstNotNullOf {
                runCatching { Socket("127.0.0.1", port) }.getOrElse { Thread.sleep(10); null }
            }
            control.use {
                it.soTimeout = 3000
                val input = DataInputStream(it.getInputStream())
                val output = DataOutputStream(it.getOutputStream())
                output.writeBytes("HFXC")
                output.writeInt(401)
                assertTrue(input.readBoolean())
                assertEquals(2, input.readInt())
                val names = List(2) {
                    val name = input.readUTF().removeSuffix(SKIP_INTERFACE)
                    repeat(2) { input.readFully(ByteArray(input.readUnsignedByte())) }
                    name
                }
                val sockets = names.map { name ->
                    Socket("127.0.0.1", port).apply {
                        output.writeBoolean(true)
                        output.writeUTF(name)
                        assertTrue(input.readBoolean())
                    }
                }
                try {
                    input.readInt()
                    output.writeBoolean(true)
                    assertTrue(input.readBoolean())
                    output.writeInt(0x48465832)
                    output.writeUTF(capabilities)
                    assertEquals(ControllerIdentifiers.DETACH, input.readShort())
                    output.writeBoolean(true)
                } finally {
                    sockets.forEach { socket -> socket.close() }
                }
            }
        }
        thread(isDaemon = true) { peer.run() }
        try {
            val links = NetInterfaceDiscoverer.resolveEnabled(listOf(NetInterfaceDiscoverer.USB_ADB_NAME), 2)
            engine.startAndWaitClient(port, links, localBufferCount = 32, timeoutMs = 3000)
            assertFalse(engine.usesConfirmedAdb())
            assertEquals(1, engine.prepareArchiveWorkers(2))
            engine.detach()
            peer.get(3, TimeUnit.SECONDS)
        } finally {
            engine.forceClose()
        }
    }

    @Test(timeout = 8000)
    fun failedSenderWakesControllerWithoutPeerAck() {
        val src = temp.newFile("upload").apply { writeBytes(byteArrayOf(1)) }
        withPeer({ input, _ ->
            assertEquals(ControllerIdentifiers.REQUEST_RECEIVE, input.readShort())
            assertEquals(-1, input.read())
        }) {
            assertThrows(IOException::class.java) {
                uploadFile(src, "/", onProgress = { _, _ -> error("injected failure") })
            }
        }
    }

    @Test(timeout = 8000)
    fun disconnectWaitsForBufferOwnerToExit() {
        val src = temp.newFile("chunk").apply { writeBytes(byteArrayOf(1)) }
        val held = CountDownLatch(1)
        val released = AtomicBoolean()
        withPeer({ input, _ ->
            assertEquals(ControllerIdentifiers.STREAM_APPEND_CHUNK, input.readShort())
            input.readUTF()
            repeat(3) { input.readLong() }
            assertTrue(held.await(2, TimeUnit.SECONDS))
        }) {
            assertThrows(IOException::class.java) {
                streamAppendChunk("id", src, 0, 0, onProgress = { _, _ ->
                    held.countDown()
                    try {
                        Thread.sleep(5000)
                    } catch (_: InterruptedException) {
                        Thread.sleep(50) // Simulate cleanup while the caller still owns a direct buffer.
                        released.set(true)
                    }
                })
            }
            assertTrue(released.get())
        }
    }

    @Test(timeout = 8000)
    fun invalidRestoreBlockDoesNotLeaveWriterWaiting() {
        val dir = temp.newFolder("restore")
        withPeer({ input, data ->
            assertEquals(ControllerIdentifiers.REQUEST_SEND, input.readShort())
            input.readInt()
            input.readUTF()
            input.readUTF()
            input.readInt()
            input.readUTF()
            data.writeShort(TransferIdentifiers.FILE.toInt())
            data.writeInt(0)
            data.writeUTF("bad")
            data.writeLong(0)
            data.writeLong(1)
            data.writeInt(0)
            data.writeInt(FileBlock.BLOCK_SIZE + 1)
            assertEquals(-1, input.read())
        }) {
            assertThrows(IOException::class.java) { downloadFile("/bad", dir) }
            assertTrue(dir.listFiles()!!.isEmpty())
        }
    }

    @Test
    fun restoreOpenErrorReturnsTheOnlyBuffer() {
        val dir = temp.newFolder("restore").canonicalFile
        val buffer = ByteBuffer.allocateDirect(1)
        val buffers = LinkedBlockingDeque<ByteBuffer>()
        val writer = LocalWriteFileCall(buffers, 1, dir)
        writer.putBlock(FileBlock(true, 0, dir.path, 0L, 1L, 0, buffer), 0)
        writer.finishChannel(0)
        assertThrows(IOException::class.java) { writer.call() }
        assertTrue(buffers.single() === buffer)
    }

    @Test(timeout = 5000)
    fun stalledPeerCannotHoldHandshakeOpenPastDeadline() {
        val engine = HFXServerEngine()
        val port = ServerSocket(0).use { it.localPort }
        val connected = java.util.concurrent.CountDownLatch(1)
        val peer = thread(isDaemon = true) {
            repeat(100) {
                val socket = runCatching { Socket("127.0.0.1", port) }.getOrNull()
                if (socket != null) {
                    socket.use {
                        it.soTimeout = 3000
                        it.getOutputStream().write('H'.code)
                        connected.countDown()
                        runCatching { it.getInputStream().read() }
                    }
                    return@thread
                }
                Thread.sleep(10)
            }
        }
        val links = NetInterfaceDiscoverer.resolveEnabled(listOf(NetInterfaceDiscoverer.USB_ADB_NAME))
        val start = System.nanoTime()
        assertThrows(IOException::class.java) {
            engine.startAndWaitClient(port, links, timeoutMs = 600)
        }
        assertEquals(0L, connected.count)
        assertTrue(System.nanoTime() - start < 2_500_000_000L)
        assertFalse(engine.isConnected())
        peer.join(1000)
        assertFalse(peer.isAlive)
    }

    @Test
    fun discoverInterfacesAlwaysContainsUsbAdb() {
        val list = NetInterfaceDiscoverer.discoverAll()
        assertTrue(list.any { it.name == NetInterfaceDiscoverer.USB_ADB_NAME && it.ipAddress == "127.0.0.1" })
    }

    @Test
    fun resolveEnabledFallsBackToUsbAdbWhenOffline() {
        val resolved = NetInterfaceDiscoverer.resolveEnabled(listOf("nonexistent_wlan99"), usbParallelChannels = 2)
        assertTrue(resolved.size == 2 && resolved[0].name == "USB_ADB_1" && resolved[1].name == "USB_ADB_2")
    }

    @Test
    fun resolveEnabledExpandsDiscoveredDirectInterfaceToMultipleChannels() {
        val nonUsb = NetInterfaceDiscoverer.discoverAll()
            .firstOrNull { it.name != NetInterfaceDiscoverer.USB_ADB_NAME }
        if (nonUsb != null) {
            val resolved = NetInterfaceDiscoverer.resolveEnabled(
                enabledNames = listOf(nonUsb.name),
                usbParallelChannels = 2,
                directParallelChannels = 4,
            )
            assertEquals(
                listOf(nonUsb.name, "${nonUsb.name}_2", "${nonUsb.name}_3", "${nonUsb.name}_4"),
                resolved.map { it.name },
            )
        }
    }
}

