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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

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
}
