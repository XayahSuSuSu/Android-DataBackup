package com.xayah.libnative

import android.os.Process
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@RunWith(AndroidJUnit4::class)
class AppDataConsistencyTest {
    private val mFixtureDir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, UUID.randomUUID().toString())
    private val mDataDir = File(mFixtureDir, "数据")
    private val mDatabase = File(mDataDir, "test.db")

    @Before
    fun createFixture() {
        System.loadLibrary("nativelib")
        assertTrue(mDataDir.mkdirs())
    }

    @After
    fun deleteFixture() {
        assertTrue(mFixtureDir.deleteRecursively())
    }

    private fun snapshot(): ByteArray = requireNotNull(NativeLib.snapshotDirectoryState(mDataDir.path))

    private fun assertTotals(state: ByteArray, entryCount: Long, fileBytes: Long) {
        assertEquals(48, state.size)
        val words = ByteBuffer.wrap(state).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(entryCount, words.long)
        assertEquals(fileBytes, words.long)
    }

    private fun assertFingerprintChanges(operation: String, action: () -> Unit) {
        val before = snapshot()
        action()
        val after = snapshot()
        assertFalse("Fingerprint did not change after $operation", before.contentEquals(after))
        assertArrayEquals("Unstable fingerprint after $operation", after, snapshot())
    }

    @Test
    fun emptyDirectoryIncludesRootAndUsesLittleEndianWords() {
        val state = snapshot()
        assertTotals(state, entryCount = 1, fileBytes = 0)
        val words = ByteBuffer.wrap(state).order(ByteOrder.LITTLE_ENDIAN)
        // With only the root, each XOR and its corresponding sum equal the same entry hash.
        assertEquals(words.getLong(16), words.getLong(32))
        assertEquals(words.getLong(24), words.getLong(40))
        assertArrayEquals(state, NativeLib.snapshotDirectoryState(mDataDir.path + "///"))
    }

    @Test
    fun readingFilesDoesNotChangeNestedDirectoryFingerprint() {
        mDatabase.writeText("abc")
        val nestedDir = File(mDataDir, "sub")
        assertTrue(nestedDir.mkdir())
        File(nestedDir, "名字").writeText("12345")
        val state = snapshot()
        assertTotals(state, entryCount = 4, fileBytes = 8)
        assertEquals("abc", mDatabase.readText())
        assertArrayEquals(state, snapshot())
    }

    @Test
    fun immediateSameSizeOverwritesChangeFingerprint() {
        val wal = File(mDataDir, "test.db-wal")
        RandomAccessFile(wal, "rw").use { file ->
            file.setLength(65536)
            var previous = snapshot()
            // No sleeps or forced timestamps between the baseline and each in-place write.
            repeat(16) { index ->
                file.seek(32768)
                file.write(index + 1)
                val current = snapshot()
                assertFalse("Missed same-size overwrite $index", previous.contentEquals(current))
                previous = current
            }
            assertArrayEquals(previous, snapshot())
        }
    }

    @Test
    fun sameSizeOverwriteChangesFingerprint() {
        mDatabase.writeText("abc")
        // Give the baseline a distinct mtime even on filesystems with coarse timestamp resolution.
        assertTrue(mDatabase.setLastModified(946684800000L))
        assertFingerprintChanges("one-byte overwrite") {
            RandomAccessFile(mDatabase, "rw").use { database ->
                database.seek(1)
                database.write(42)
            }
        }
        assertEquals("a*c", mDatabase.readText())
    }

    @Test
    fun truncationAndPermissionChangesAreDetected() {
        mDatabase.writeText("abc")
        assertFingerprintChanges("truncation") {
            RandomAccessFile(mDatabase, "rw").use { it.setLength(1) }
        }
        assertFingerprintChanges("permission change") { Os.chmod(mDatabase.path, OsConstants.S_IRUSR) }
    }

    @Test
    fun creatingRenamingAndDeletingFilesChangesFingerprint() {
        assertFingerprintChanges("creation") { mDatabase.writeText("abc") }
        val renamedFile = File(mDataDir, "renamed.db")
        assertFingerprintChanges("rename") { Os.rename(mDatabase.path, renamedFile.path) }
        assertFingerprintChanges("deletion") { assertTrue(renamedFile.delete()) }
    }

    @Test
    fun atomicReplacementWithSameSizeAndMtimeChangesFingerprint() {
        mDatabase.writeText("abc")
        val replacement = File(mFixtureDir, "replacement")
        replacement.writeText("xyz")
        assertTrue(mDatabase.setLastModified(946684800000L))
        assertTrue(replacement.setLastModified(mDatabase.lastModified()))
        assertFingerprintChanges("atomic replacement") { Os.rename(replacement.path, mDatabase.path) }
    }

    @Test
    fun walAppendChangesFingerprintWithoutChangingDatabase() {
        mDatabase.writeText("abc")
        val wal = File(mDataDir, "test.db-wal")
        wal.writeText("frame")
        assertFingerprintChanges("WAL append") { wal.appendText("more") }
        assertEquals("abc", mDatabase.readText())
        assertTotals(snapshot(), entryCount = 3, fileBytes = 12)
    }

    @Test
    fun invalidMissingAndNonDirectoryPathsReturnNull() {
        assertNull(NativeLib.snapshotDirectoryState(""))
        assertNull(NativeLib.snapshotDirectoryState(mDataDir.path + "\u0000suffix"))
        assertNull(NativeLib.snapshotDirectoryState(mDatabase.path))
        mDatabase.writeText("abc")
        assertNull(NativeLib.snapshotDirectoryState(mDatabase.path))
    }

    @Test
    fun unreadableDescendantFailsWholeScanAndReleasesDirectoryHandles() {
        var nestedDir = mDataDir
        repeat(48) {
            nestedDir = File(nestedDir, "sub")
            assertTrue(nestedDir.mkdir())
        }
        assertTotals(snapshot(), entryCount = 49, fileBytes = 0)
        val originalMode = Os.stat(nestedDir.path).st_mode and OsConstants.S_IRWXU
        Os.chmod(nestedDir.path, 0)
        try {
            repeat(40) { assertNull(NativeLib.snapshotDirectoryState(mDataDir.path)) }
        } finally {
            Os.chmod(nestedDir.path, originalMode)
        }
        assertTotals(snapshot(), entryCount = 49, fileBytes = 0)
    }

    @Test
    fun symlinksAreCountedWithoutTraversingTargets() {
        val outsideDir = File(mFixtureDir, "outside")
        assertTrue(File(outsideDir, "child").mkdirs())
        val link = File(mDataDir, "link")
        val loop = File(mDataDir, "loop")
        val broken = File(mDataDir, "broken")
        try {
            Os.symlink(outsideDir.path, link.path)
            Os.symlink(mDataDir.path, loop.path)
            Os.symlink("missing", broken.path)
            val state = snapshot()
            assertTotals(state, entryCount = 4, fileBytes = 0)
            File(outsideDir, "new").writeText("abc")
            assertArrayEquals(state, snapshot())
            assertNull(NativeLib.snapshotDirectoryState(link.path + "/"))
            assertNull(NativeLib.snapshotDirectoryState(link.path + "/child"))
        } finally {
            // Remove links before recursive fixture cleanup, especially the cycle.
            loop.delete()
            link.delete()
            broken.delete()
        }
    }

    @Test
    fun wideDirectoryHasStableFingerprintAcrossPlatformPathAliases() {
        repeat(2000) { index ->
            assertTrue(File(mDataDir, "child-$index").createNewFile())
        }
        val state = snapshot()
        assertTotals(state, entryCount = 2001, fileBytes = 0)
        assertArrayEquals(state, NativeLib.snapshotDirectoryState(mDataDir.canonicalPath))
        assertArrayEquals(state, snapshot())
    }

    @Test
    fun uidScanExcludesCallerAndTracksLiveChildUntilExit() {
        val uid = Process.myUid()
        assertEquals(-1, NativeLib.hasActiveProcessForUid(-1))
        assertEquals(0, NativeLib.hasActiveProcessForUid(Int.MAX_VALUE))
        assertEquals(0, NativeLib.hasActiveProcessForUid(uid))
        val child = ProcessBuilder("/system/bin/sleep", "10").start()
        try {
            assertEquals(1, NativeLib.hasActiveProcessForUid(uid))
            assertEquals(0, NativeLib.hasActiveProcessForUid(uid + 100000))
        } finally {
            child.destroy()
            child.waitFor()
        }
        assertEquals(0, NativeLib.hasActiveProcessForUid(uid))
    }

    @Test
    fun rusticLifecycleCallbacksGuardEachRootAcrossJni() {
        System.loadLibrary("rustic")
        val repoDir = File(mFixtureDir, "repo")
        val app1Dir = File(mFixtureDir, "app1").apply { assertTrue(mkdirs()) }
        val app2Dir = File(mFixtureDir, "app2").apply { assertTrue(mkdirs()) }
        val sharedDir = File(mFixtureDir, "shared").apply { assertTrue(mkdirs()) }
        val restoreDir = File(mFixtureDir, "restore")
        val app1File = File(app1Dir, "db.wal").apply { writeText("initial") }
        File(app2Dir, "prefs.xml").writeText("prefs")
        File(sharedDir, "note.txt").writeText("shared")
        RusticWrapper.initRepository(repositoryPath = repoDir.path, password = "password")

        val events = Collections.synchronizedList(mutableListOf<String>())
        val baselines = ConcurrentHashMap<String, ByteArray>()
        val mismatches = ConcurrentHashMap.newKeySet<String>()
        val snapshotId = RusticWrapper.createSnapshot(
            repositoryPath = repoDir.path,
            password = "password",
            sourcePaths = mapOf(
                app1Dir.path to "1-app1",
                sharedDir.path to "2-shared",
                app2Dir.path to "3-app2",
            ),
            guardedPaths = listOf(app1Dir.path, app2Dir.path),
            lifecycleCallback = object : RusticWrapper.SourceLifecycleCallback {
                override fun tryEnterSource(sourcePath: String): Boolean {
                    events += "enter:$sourcePath"
                    baselines[sourcePath] = requireNotNull(NativeLib.snapshotDirectoryState(sourcePath))
                    if (sourcePath == app1Dir.path) {
                        app1File.writeText("changed")
                    }
                    return true
                }

                override fun onSourceReadError(sourcePath: String) {
                    error("Unexpected source read error")
                }

                override fun onLeaveSource(sourcePath: String) {
                    events += "leave:$sourcePath"
                    val before = requireNotNull(baselines[sourcePath])
                    val after = NativeLib.snapshotDirectoryState(sourcePath)
                    if (before.contentEquals(after).not()) {
                        mismatches += sourcePath
                    }
                }

                override fun validateBeforeCommit() {
                    events += "validate"
                }
            },
        )

        assertTrue(snapshotId.isNotBlank())
        assertEquals("validate", events.last())
        assertFalse(events.any { it.contains(sharedDir.path) })
        assertTrue(events.indexOf("enter:${app1Dir.path}") in 0 until events.indexOf("leave:${app1Dir.path}"))
        assertTrue(events.indexOf("enter:${app2Dir.path}") in 0 until events.indexOf("leave:${app2Dir.path}"))
        assertEquals(setOf(app1Dir.path), mismatches)

        RusticWrapper.restoreSnapshot(
            repositoryPath = repoDir.path,
            password = "password",
            snapshotId = snapshotId,
            destinationPath = restoreDir.path,
        )
        assertEquals("changed", File(restoreDir, "1-app1/db.wal").readText())
        assertEquals("prefs", File(restoreDir, "3-app2/prefs.xml").readText())
        assertEquals("shared", File(restoreDir, "2-shared/note.txt").readText())
    }

    @Test
    fun unreadableFileWithStableMetadataPreventsSnapshotPublication() {
        System.loadLibrary("rustic")
        val repo = File(mFixtureDir, "repo-unreadable").path
        RusticWrapper.initRepository(repositoryPath = repo, password = "password")
        mDatabase.writeText("private")
        Os.chmod(mDatabase.path, OsConstants.S_IWUSR)
        try {
            val failed = mutableListOf<String>()
            val before = requireNotNull(NativeLib.snapshotDirectoryState(mDataDir.path))
            assertThrows(RuntimeException::class.java) {
                RusticWrapper.createSnapshot(
                    repositoryPath = repo,
                    password = "password",
                    sourcePaths = mapOf(mDataDir.path to "data"),
                    guardedPaths = listOf(mDataDir.path),
                    lifecycleCallback = object : RusticWrapper.SourceLifecycleCallback {
                        override fun tryEnterSource(sourcePath: String): Boolean = true
                        override fun onSourceReadError(sourcePath: String) {
                            failed += sourcePath
                        }
                        override fun onLeaveSource(sourcePath: String) = Unit
                        override fun validateBeforeCommit() = Unit
                    },
                )
            }
            assertEquals(listOf(mDataDir.path), failed)
            assertArrayEquals(before, NativeLib.snapshotDirectoryState(mDataDir.path))
            assertEquals("[]", RusticWrapper.listSnapshots(repositoryPath = repo, password = "password"))
        } finally {
            Os.chmod(mDatabase.path, OsConstants.S_IRUSR or OsConstants.S_IWUSR)
        }
    }

    @Test
    fun cancellationAfterLastReaderVetoesPublicationAcrossJni() {
        System.loadLibrary("rustic")
        val repo = File(mFixtureDir, "repo-veto").path
        RusticWrapper.initRepository(repositoryPath = repo, password = "password")
        mDatabase.writeText("content")
        val events = Collections.synchronizedList(mutableListOf<String>())
        val error = assertThrows(RuntimeException::class.java) {
            RusticWrapper.createSnapshot(
                repositoryPath = repo,
                password = "password",
                sourcePaths = mapOf(mDataDir.path to "data"),
                guardedPaths = listOf(mDataDir.path),
                lifecycleCallback = object : RusticWrapper.SourceLifecycleCallback {
                    override fun tryEnterSource(sourcePath: String): Boolean {
                        events += "enter"
                        return true
                    }

                    override fun onSourceReadError(sourcePath: String) {
                        error("Unexpected source read error")
                    }

                    override fun onLeaveSource(sourcePath: String) {
                        events += "leave"
                    }

                    override fun validateBeforeCommit() {
                        events += "validate"
                        error("owner died")
                    }
                },
            )
        }
        assertEquals(listOf("enter", "leave", "validate"), events)
        assertTrue(error.message.orEmpty().contains("owner died"))
        assertEquals("[]", RusticWrapper.listSnapshots(repositoryPath = repo, password = "password"))
    }

    @Test
    fun rusticLifecycleEnterExceptionPreventsSnapshotPublication() {
        System.loadLibrary("rustic")
        val repoDir = File(mFixtureDir, "repo-abort")
        val app1Dir = File(mFixtureDir, "abort-app1").apply { assertTrue(mkdirs()) }
        val app2Dir = File(mFixtureDir, "abort-app2").apply { assertTrue(mkdirs()) }
        File(app1Dir, "data").writeText("one")
        File(app2Dir, "data").writeText("two")
        RusticWrapper.initRepository(repositoryPath = repoDir.path, password = "password")

        val events = Collections.synchronizedList(mutableListOf<String>())
        val error = assertThrows(RuntimeException::class.java) {
            RusticWrapper.createSnapshot(
                repositoryPath = repoDir.path,
                password = "password",
                sourcePaths = mapOf(
                    app1Dir.path to "1-app1",
                    app2Dir.path to "2-app2",
                ),
                guardedPaths = listOf(app1Dir.path, app2Dir.path),
                lifecycleCallback = object : RusticWrapper.SourceLifecycleCallback {
                    override fun tryEnterSource(sourcePath: String): Boolean {
                        events += "enter:$sourcePath"
                        if (sourcePath == app2Dir.path) {
                            throw IllegalStateException("baseline failed")
                        }
                        return true
                    }

                    override fun onSourceReadError(sourcePath: String) {
                        error("Unexpected source read error")
                    }

                    override fun onLeaveSource(sourcePath: String) {
                        events += "leave:$sourcePath"
                    }

                    override fun validateBeforeCommit() {
                        error("Commit after failed entry")
                    }
                },
            )
        }

        assertTrue(error.message.orEmpty().contains("baseline failed"))
        assertEquals(1, events.count { it == "enter:${app1Dir.path}" })
        assertEquals(1, events.count { it == "leave:${app1Dir.path}" })
        assertEquals(1, events.count { it == "enter:${app2Dir.path}" })
        assertEquals(0, events.count { it == "leave:${app2Dir.path}" })
        assertEquals("[]", RusticWrapper.listSnapshots(repositoryPath = repoDir.path, password = "password"))
    }
}
