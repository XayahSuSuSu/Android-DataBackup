package com.xayah.core.hfx

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import top.weixiansen574.hybridfilexfer.core.FileBlock
import top.weixiansen574.hybridfilexfer.core.bean.ServerNetInterface
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import kotlin.random.Random

/** Set HFX_TEST_EXE to the Rust unit-test binary and rerun :core:hfx:test to exercise both peers. */
class RustReceiverInteropTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun restoreStaysInRequestedDirectory() {
        val root = temp.newFolder("restore").canonicalFile
        val writer = LocalWriteFileCall(java.util.concurrent.LinkedBlockingDeque(), 1, root)
        val outside = File(root, "../restore-other/test.bin")
        assertThrows(IOException::class.java) { writer.destination(outside.path) }
        assertThrows(IOException::class.java) { writer.destination(root.path) }
        val valid = File(root, "subdir/test.bin")
        assertEquals(valid, writer.destination(valid.path))
        assertFalse(outside.parentFile!!.exists())
    }

    // Opt in with a release-mode Rust test executable and the old Java receiver
    // classpath. Include durable storage time for both, then verify every byte.
    @Test(timeout = 180_000)
    fun compareContinuousReceivers() {
        val exe = System.getenv("HFX_TEST_EXE").orEmpty()
        val legacy = System.getenv("HFX_LEGACY_CP").orEmpty()
        assumeTrue("Optional loopback benchmark", exe.isNotBlank() && legacy.isNotBlank())
        val payload = Random(42).nextBytes(64 * 1024 * 1024)
        val engines = listOf(HFXServerEngine(), HFXServerEngine())
        val peers = mutableListOf<Process>()
        val folders = listOf(temp.newFolder("java"), temp.newFolder("rust"))
        val elapsed = LongArray(2)
        val interfaces = NetInterfaceDiscoverer.resolveEnabled(listOf(NetInterfaceDiscoverer.USB_ADB_NAME), 2)
        try {
            engines.forEachIndexed { index, engine ->
                val port = ServerSocket(0).use { it.localPort }
                val dir = folders[index].absolutePath
                val builder = if (index == 0) {
                    ProcessBuilder(
                        File(System.getProperty("java.home"), "bin/java").absolutePath,
                        "-cp", legacy, "top.weixiansen574.hybridfilexfer.Main",
                        "--connect", "127.0.0.1", "--port", "$port", "--dir", dir, "--once",
                    )
                } else {
                    ProcessBuilder(exe, "--ignored", "--exact", "hfx::tests::jvm_peer").apply {
                        environment()["HFX_TEST_PORT"] = port.toString()
                        environment()["HFX_TEST_ROOT"] = dir
                    }
                }
                peers += builder.inheritIO().start()
                engine.startAndWaitClient(
                    port = port, localBufferCount = 64, remoteBufferCount = 128, timeoutMs = 15_000,
                    interfaces = interfaces,
                )
            }
            for (round in -1..8) {
                for (index in if (round % 2 == 0) listOf(1, 0) else listOf(0, 1)) {
                    val file = File(folders[index], "sample.bin")
                    val start = System.nanoTime()
                    engines[index].streamContinuousFromInputStream(
                        payload.inputStream(), "/sample.bin", 0L, true, { true to "" },
                    )
                    val ack = System.nanoTime() - start
                    RandomAccessFile(file, "rw").use { it.fd.sync() }
                    val synced = System.nanoTime() - start
                    if (round > 0) elapsed[index] += synced
                    assertTrue(file.inputStream().buffered().use { stream ->
                        val chunk = ByteArray(1024 * 1024)
                        var pos = 0
                        while (pos < payload.size) {
                            val n = stream.readNBytes(chunk, 0, chunk.size)
                            if (n != chunk.size || !java.util.Arrays.equals(payload, pos, pos + n, chunk, 0, n)) return@use false
                            pos += n
                        }
                        stream.read() == -1
                    })
                    println("bench ${folders[index].name} round=$round ack_ns=$ack synced_ns=$synced pid=${peers[index].pid()}")
                    assertTrue(file.delete())
                    Thread.sleep(500)
                }
            }
            elapsed.forEachIndexed { i, ns -> println("bench ${folders[i].name} MiB/s=${512e9 / ns}") }
        } finally {
            engines.forEach { runCatching { it.detach() } }
            peers.forEach { if (!it.waitFor(3, TimeUnit.SECONDS)) it.destroyForcibly() }
        }
    }

    // Both groups use loopback. This exercises the 8+4 scheduler, protocol, CRC
    // and durable commit; it cannot measure the phone's USB or Wi-Fi bandwidth.
    @Test(timeout = 120_000)
    fun newLinkContinuousAcrossTwelveSockets() {
        val exe = System.getenv("HFX_TEST_EXE").orEmpty()
        assumeTrue("HFX_TEST_EXE is not set", exe.isNotBlank())
        val root = temp.newFolder("new-link")
        val loopback = InetAddress.getByName("127.0.0.1")
        val links = List(8) { ServerNetInterface("ncm0_${it + 1}", loopback, null) } +
            List(4) { ServerNetInterface("wlan0_${it + 1}", loopback, null) }
        val rounds = System.getenv("HFX_BENCH_ROUNDS")?.toIntOrNull()?.coerceIn(1, 50) ?: 1
        val payload = Random(42).nextBytes((if (rounds > 1) 128 else 16) * FileBlock.BLOCK_SIZE + 313)
        val source = temp.newFile("input").apply { writeBytes(payload) }
        val target = File(root, "archive")
        withReceiver(exe, root, links) {
            for (round in 0..rounds) {
                val start = System.nanoTime()
                val size = source.inputStream().use { input ->
                    streamContinuousFromInputStream(input, "/archive", 0L, true, { true to "" })
                }
                val elapsed = System.nanoTime() - start
                assertEquals(payload.size.toLong(), size)
                assertEquals(-1L, java.nio.file.Files.mismatch(source.toPath(), target.toPath()))
                println("new-link round=$round bytes=$size elapsed_ns=$elapsed")
            }
        }
    }

    private fun withReceiver(
        exe: String,
        root: File,
        newLinks: List<ServerNetInterface>? = null,
        run: HFXServerEngine.() -> Unit,
    ) {
        val port = ServerSocket(0).use { it.localPort }
        val engine = if (newLinks == null) HFXServerEngine() else HFXServerEngine(linkProfile = HfxLinkProfile.NEW_LINK_NCM)
        // Announce a TEST-NET address only as metadata. The test peer has
        // neither an ADB device nor a secondary endpoint configured.
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val offered = newLinks ?: listOf(
            ServerNetInterface("USB_ADB_1", loopback, null),
            ServerNetInterface("wlan0", InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1)), null),
            ServerNetInterface("USB_ADB_2", loopback, null),
        )
        val process = ProcessBuilder(exe, "--ignored", "--exact", "hfx::tests::jvm_peer", "--nocapture")
            .apply {
                environment()["HFX_TEST_PORT"] = port.toString()
                environment()["HFX_TEST_ROOT"] = root.absolutePath
            }
            .inheritIO()
            .start()
        try {
            engine.startAndWaitClient(
                port = port,
                interfaces = offered,
                localBufferCount = if (newLinks == null) 8 else 128,
                timeoutMs = 15_000,
            )
            // A successful transfer alone would also pass if all three
            // advertised interfaces were silently mapped to loopback.
            assertEquals(newLinks?.map { it.name } ?: listOf("USB_ADB_1", "USB_ADB_2"), engine.negotiatedChannels())
            engine.run()
            engine.detach()
            assertTrue("Rust peer did not exit after DETACH", process.waitFor(15, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue())
        } finally {
            process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            engine.forceClose()
        }
    }

    @Test(timeout = 120_000)
    fun backupRestoreAndResumeAcrossSessions() {
        val exe = System.getenv("HFX_TEST_EXE").orEmpty()
        assumeTrue("HFX_TEST_EXE is not set", exe.isNotBlank())
        val root = temp.newFolder("pc")
        val restored = temp.newFolder("restored")
        val payload = Random(42).nextBytes(10 * 1024 * 1024 + 313)
        val chunk = temp.newFile("chunk").apply { writeBytes(payload) }
        val crc = CRC32().apply { update(payload) }.value
        val modified = 1_726_123_456_000L
        val directory = "/照片 📁"
        val archive = "$directory/应用.tar"
        val id = "7f22ccd0-0f95-408e-ba3e-2e275e2bddb9"

        withReceiver(exe, root) {
            assertFalse(mkdir("/../outside"))
            assertFalse(delete("/"))
            assertTrue(mkdir("/", directory.drop(1)))
            assertTrue(stat(directory).isDirectory)
            for ((name, data) in listOf("空文件" to byteArrayOf(), "sample.bin" to payload)) {
                val file = temp.newFile(name).apply { writeBytes(data) }
                uploadFile(file, directory)
                // A host JVM may sanitize its Windows drive prefix into the Android-style transfer name.
                val item = listFiles(directory).single { it.name.endsWith(name) }
                val target = "$directory/renamed-$name"
                assertTrue(rename("$directory/${item.name}", target))
                assertEquals(data.size.toLong(), stat(target).size)
                downloadFile(target, restored)
                assertArrayEquals(data, File(restored, "renamed-$name").readBytes())
                assertTrue(delete(target))
                assertFalse(stat(target).exists)
            }
            streamBegin(id, archive, modified)
            streamAppendChunk(id, chunk, 0L, crc)
            assertFalse(stat(archive).exists)
        }

        withReceiver(exe, root) {
            val offset = streamResume(id, archive, modified)
            assertEquals(chunk.length(), offset)
            streamAppendChunk(id, chunk, offset, crc)
            streamCommit(id, 2 * offset)
            val saved = File(root, archive.drop(1))
            assertArrayEquals(payload + payload, saved.readBytes())
            assertEquals(modified, stat(archive).lastModified)
            streamBegin(id, "$directory/cancelled", modified)
            streamAbort(id)
            assertFalse(stat("$directory/cancelled").exists)

            // A mismatched final size must not replace the original backup.
            streamBegin(id, archive, modified)
            assertThrows(IOException::class.java) { streamCommit(id, 1) }
            assertArrayEquals(payload + payload, saved.readBytes())

            // A failed pack after a direct-channel read must preserve the old archive.
            assertThrows(IOException::class.java) {
                FileInputStream(chunk).use { input ->
                    streamContinuousFromInputStream(input, archive, modified, true, { false to "test" })
                }
            }
            assertArrayEquals(payload + payload, saved.readBytes())
            val block = FileBlock.BLOCK_SIZE
            assertThrows(IOException::class.java) {
                streamContinuousFromInputStream(ByteArrayInputStream(byteArrayOf(1)), archive, modified, true, {
                    throw IOException("失败".repeat(30_000))
                })
            }
            assertArrayEquals(payload + payload, saved.readBytes())
            val source = temp.newFile("direct-stream")
            for ((size, verify) in listOf(0 to true, 1 to false, block - 1 to true, block to false, block + 1 to true)) {
                val expected = payload.copyOf(size)
                source.writeBytes(expected)
                val sent = FileInputStream(source).use { input ->
                    streamContinuousFromInputStream(input, archive, modified, verify, { true to "" })
                }
                assertEquals(size.toLong(), sent)
                assertArrayEquals(expected, saved.readBytes())
            }
            // A generic source can return short reads even before EOF.
            val expected = payload.copyOf(block + 313)
            val shortReads = object : ByteArrayInputStream(expected) {
                override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(4093, len))
            }
            val sent = streamContinuousFromInputStream(shortReads, archive, modified, false, { true to "" })
            assertEquals(expected.size.toLong(), sent)
            assertArrayEquals(expected, saved.readBytes())
            assertTrue(delete(directory))
            assertFalse(stat(directory).exists)
        }
    }
}
