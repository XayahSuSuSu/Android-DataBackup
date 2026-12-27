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
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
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

    @Test(timeout = 90_000)
    fun sameAppPartitionsCommitIndependentlyAndReuseWorkers() {
        val exe = System.getenv("HFX_TEST_EXE").orEmpty()
        assumeTrue("HFX_TEST_EXE is not set", exe.isNotBlank())
        val root = temp.newFolder("parallel")
        val links = List(8) { ServerNetInterface("ncm0_${it + 1}", InetAddress.getByName("127.0.0.1"), null) }
        withReceiver(exe, root, links) {
            val count = prepareArchiveWorkers(4)
            assertEquals(4, count)
            val workers = List(count) { openArchiveWorker(it, count, 30) {} }.toMutableList()
            val pool = Executors.newFixedThreadPool(count)
            try {
                val partitions = listOf("user", "data", "media", "obb")
                repeat(2) { round ->
                    val directory = "app-$round"
                    assertTrue(mkdir("/$directory"))
                    val barrier = CyclicBarrier(count)
                    val jobs = workers.mapIndexed { index, worker ->
                        pool.submit {
                            assertEquals(if (worker.supportsLiveRepair()) 8 else 2, worker.negotiatedChannels().size)
                            val bytes = Random(index + round * count).nextBytes(5 * FileBlock.BLOCK_SIZE + 31 + index)
                            val path = "$directory/${partitions[index]}.tar"
                            val target = File(root, path)
                            val abort = round == 0 && index == 1
                            if (abort) target.writeText("original")
                            fun send() = worker.streamContinuousFromInputStream(
                                bytes.inputStream(), "/$path", 42, true, {
                                    // Serial transfers cannot reach this barrier before commit.
                                    barrier.await(15, TimeUnit.SECONDS)
                                    !abort to "packer failure"
                                },
                            )
                            if (abort) {
                                assertThrows(IOException::class.java) { send() }
                                assertEquals("original", target.readText())
                            } else {
                                assertEquals(bytes.size.toLong(), send())
                                assertArrayEquals(bytes, target.readBytes())
                            }
                        }
                    }
                    jobs.forEach { it.get(30, TimeUnit.SECONDS) }
                    if (round == 0) workers[1] = openArchiveWorker(1, count, 30) {}
                }
                assertTrue(mkdir("/metadata"))
            } finally {
                pool.shutdownNow()
                workers.forEach { it.detach() }
            }
        }
    }

    @Test(timeout = 45_000)
    fun singleArchiveCanUseRepairWithoutRequiringParallelBackup() {
        val exe = System.getenv("HFX_TEST_EXE").orEmpty()
        assumeTrue(exe.isNotBlank())
        val root = temp.newFolder("single-repair")
        val links = List(4) { ServerNetInterface("ncm0_${it + 1}", InetAddress.getByName("127.0.0.1"), null) }
        withReceiver(exe, root, links) {
            assertEquals(1, prepareArchiveWorkers(1, singleRepair = true))
            val worker = if (canRepairUsbWorker()) openArchiveWorker(0, 1, 48) {} else this
            try {
                assertEquals(canRepairUsbWorker(), worker.supportsLiveRepair())
                val bytes = Random(1024).nextBytes(4 * FileBlock.BLOCK_SIZE + 147)
                worker.streamContinuousFromInputStream(bytes.inputStream(), "/single.tar", 42, true, { true to "" })
                assertArrayEquals(bytes, File(root, "single.tar").readBytes())
            } finally {
                if (worker !== this) worker.detach()
            }
        }
    }

    @Test(timeout = 45_000)
    fun twoLostUsbSocketsRebuildWithoutRestartingArchive() = rebuildLanes(false)

    @Test(timeout = 45_000)
    fun classicAdbRebuildsLostSocketsAndReusesTheWorker() = rebuildLanes(true)

    private fun rebuildLanes(adb: Boolean) {
        val exe = System.getenv("HFX_TEST_EXE").orEmpty()
        assumeTrue(exe.isNotBlank())
        val root = temp.newFolder("repair")
        val links = if (adb) adbLinks() else List(6) { ServerNetInterface("ncm0_${it + 1}", InetAddress.getByName("127.0.0.1"), null) }
        withReceiver(exe, root, links, adb) {
            assertEquals(adb, usesConfirmedAdb())
            assertEquals(2, prepareArchiveWorkers(2))
            val worker = openArchiveWorker(0, 2, 40) {}
            try {
                if (adb) assertTrue(worker.supportsLiveRepair())
                assumeTrue("Peer lacks REPAIR1", worker.supportsLiveRepair())
                val events = java.util.concurrent.ConcurrentLinkedQueue<String>()
                val bytes = Random(827).nextBytes(24 * FileBlock.BLOCK_SIZE + 711)
                val field = worker.javaClass.superclass.getDeclaredField("connections").apply { isAccessible = true }
                val wires = (field.get(worker) as List<*>).take(2).map {
                    it as top.weixiansen574.hybridfilexfer.core.TransferConnection
                }
                val input = object : ByteArrayInputStream(bytes) {
                    var dropped = false
                    override fun read(dst: ByteArray, off: Int, len: Int): Int {
                        if (!dropped && pos >= 4 * FileBlock.BLOCK_SIZE) {
                            dropped = true
                            wires.forEach { it.close() }
                        }
                        return super.read(dst, off, len)
                    }
                }
                worker.streamContinuousFromInputStream(
                    input, "/user.tar", 42, true, { true to "" },
                    onDiagnostics = { events.add(it) },
                    reconnect = { error("Healthy lanes must keep running") },
                )
                assertEquals(events.toString(), 2, events.count { it.startsWith("state=lane_rebuilt") })
                assertArrayEquals(bytes, File(root, "user.tar").readBytes())
                val next = Random(97).nextBytes(2 * FileBlock.BLOCK_SIZE + 1)
                worker.streamContinuousFromInputStream(next.inputStream(), "/data.tar", 43, true, { true to "" })
                assertArrayEquals(next, File(root, "data.tar").readBytes())
            } finally {
                worker.detach()
            }
        }
    }

    @Test(timeout = 60_000)
    fun interruptedWorkerResumesWhileSiblingCommits() = resumeWorker(false)

    @Test(timeout = 60_000)
    fun classicAdbResumesWhileSiblingCommits() = resumeWorker(true)

    private fun resumeWorker(adb: Boolean) {
        val exe = System.getenv("HFX_TEST_EXE").orEmpty()
        assumeTrue("HFX_TEST_EXE is not set", exe.isNotBlank())
        val root = temp.newFolder("resume-parallel")
        val links = if (adb) adbLinks() else List(4) { ServerNetInterface("ncm0_${it + 1}", InetAddress.getByName("127.0.0.1"), null) }
        withReceiver(exe, root, links, adb) {
            assertEquals(adb, usesConfirmedAdb())
            assertEquals(2, prepareArchiveWorkers(2))
            val first = openArchiveWorker(0, 2, 60) {}
            val sibling = openArchiveWorker(1, 2, 60) {}
            val replacement = CompletableFuture<HFXServerEngine>()
            val ack = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val bytes = Random(124).nextBytes(7 * FileBlock.BLOCK_SIZE + 563)
            val input = object : ByteArrayInputStream(bytes) {
                override fun read(dst: ByteArray, off: Int, len: Int): Int {
                    if (pos >= 3 * FileBlock.BLOCK_SIZE) check(resume.await(15, TimeUnit.SECONDS))
                    return super.read(dst, off, len)
                }
            }
            val pool = Executors.newSingleThreadExecutor()
            try {
                val task = pool.submit<Long> {
                    first.streamContinuousFromInputStream(
                        input, "/first.tar", 42, true, { true to "" },
                        onProgress = { confirmed, _ -> if (confirmed > 0) ack.countDown() },
                        reconnect = { replacement.get(10, TimeUnit.SECONDS) },
                    )
                }
                assertTrue(ack.await(10, TimeUnit.SECONDS))
                // Replacing only slot 0 forces a transport failure while the
                // packer is still alive. Its replay pool must move exactly once.
                replacement.complete(openArchiveWorker(0, 2, 0) {})
                val second = Random(345).nextBytes(FileBlock.BLOCK_SIZE + 74)
                sibling.streamContinuousFromInputStream(second.inputStream(), "/second.tar", 42, true, { true to "" })
                assertArrayEquals(second, File(root, "second.tar").readBytes())
                // A finished app publishes its restore metadata without
                // stealing or invalidating a sibling's pending checkpoint.
                val config = temp.newFile("config.json").apply { writeText("""{"version":1}""") }
                assertTrue(mkdir("/finished-app"))
                uploadFile(config, "/finished-app")
                val uploaded = File(root, "finished-app").walk().single { it.name.endsWith("config.json") }
                assertEquals(config.readText(), uploaded.readText())
                resume.countDown()
                assertEquals(bytes.size.toLong(), task.get(15, TimeUnit.SECONDS))
                assertArrayEquals(bytes, File(root, "first.tar").readBytes())
            } finally {
                resume.countDown()
                pool.shutdownNow()
                first.forceClose()
                replacement.getNow(null)?.detach()
                sibling.detach()
            }
        }
    }

    private fun adbLinks() = List(4) {
        ServerNetInterface("USB_ADB_${it + 1}", InetAddress.getByName("127.0.0.1"), null)
    }

    @Test(timeout = 30_000)
    fun classicAdbMixedOfferStaysLegacyAndFailedPackPreservesTarget() {
        val exe = System.getenv("HFX_TEST_EXE").orEmpty()
        assumeTrue(exe.isNotBlank())
        val root = temp.newFolder("mixed")
        withReceiver(exe, root, adb = true) {
            assertFalse(usesConfirmedAdb())
            assertEquals(1, prepareArchiveWorkers(2))
            val bytes = Random(42).nextBytes(3 * FileBlock.BLOCK_SIZE + 37)
            val file = File(root, "keep.tar").apply { writeText("original") }
            assertThrows(IOException::class.java) {
                streamContinuousFromInputStream(bytes.inputStream(), "/keep.tar", 42, true, { false to "bad pack" })
            }
            assertEquals("original", file.readText())
        }
    }

    private fun withReceiver(
        exe: String,
        root: File,
        newLinks: List<ServerNetInterface>? = null,
        adb: Boolean = false,
        run: HFXServerEngine.() -> Unit,
    ) {
        val port = ServerSocket(0).use { it.localPort }
        val engine = when {
            adb -> HFXServerEngine(linkProfile = HfxLinkProfile.CLASSIC_ADB, adaptiveAdb = true)
            newLinks == null -> HFXServerEngine()
            else -> HFXServerEngine(linkProfile = HfxLinkProfile.NEW_LINK_NCM)
        }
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
                if (adb) environment()["HFX_TEST_ADB"] = "1"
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
