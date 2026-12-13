package com.xayah.databackup.service.backup.archive

import com.xayah.databackup.entity.backup.STATUS_DIRTY_DATA
import com.xayah.databackup.entity.backup.STATUS_ERROR
import com.xayah.databackup.parcelables.ArchiveOperationResultParcelable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ArchiveConsistencyTest {
    private val mOperations = mutableListOf<String>()

    private fun runBackup(
        vararg states: Int?,
        result: ArchiveOperationResultParcelable = ArchiveOperationResultParcelable(0, ""),
        canDiscard: Boolean = true,
        isSessionValid: () -> Boolean = { true },
        onWrite: (Job) -> Unit = {},
    ): Int = runBlocking {
        val samples = states.iterator()
        val job = currentCoroutineContext().job
        writeVerifiedArchive(
            isSessionValid = isSessionValid,
            snapshot = {
                mOperations += "sample"
                samples.next()?.let { byteArrayOf(it.toByte()) }
            },
            stopAppAndWait = { mOperations += "stopAppAndWait" },
            write = {
                mOperations += "write"
                onWrite(job)
                result
            },
            commit = { mOperations += "commit" },
            discard = {
                assertTrue(currentCoroutineContext().job.isActive)
                mOperations += "discard"
                canDiscard
            },
        ).mExitCode
    }

    @Test
    fun lossDuringWriteDiscardsEvenWithMatchingFingerprints() {
        var isHeld = true
        val status = runBackup(1, 1, isSessionValid = { isHeld }) { isHeld = false }
        assertEquals(STATUS_DIRTY_DATA, status)
        assertEquals("sample write sample discard", mOperations.joinToString(" "))
    }

    @Test
    fun changedFirstAttemptIsDiscardedBeforeRetryAndStableReplacement() {
        assertEquals(0, runBackup(1, 2, 3, 3))
        assertEquals("sample write sample discard stopAppAndWait sample write sample commit", mOperations.joinToString(" "))
    }

    @Test
    fun successfulTarCannotOverrideChangedOrUnreadableData() {
        assertEquals(STATUS_DIRTY_DATA, runBackup(1, 2, 3, null))
        assertEquals("sample write sample discard stopAppAndWait sample write sample discard", mOperations.joinToString(" "))
    }

    @Test
    fun tarChangeWarningsOverrideStableMetadata() {
        for (message in listOf("file changed as we read it", "file removed before we read it")) {
            mOperations.clear()
            assertEquals(STATUS_DIRTY_DATA, runBackup(1, 1, 2, 2, result = ArchiveOperationResultParcelable(1, "tar: $message")))
            assertEquals(2, mOperations.count { it == "discard" })
            assertTrue("commit" !in mOperations)
        }
    }

    @Test
    fun missingBaselineDoesNotStartArchive() {
        assertEquals(STATUS_ERROR, runBackup(null))
        assertEquals(listOf("sample"), mOperations)
    }

    @Test
    fun unrelatedTarFailureIsNotRetried() {
        assertEquals(1, runBackup(1, 1, result = ArchiveOperationResultParcelable(1, "other warning")))
        assertEquals("sample write sample discard", mOperations.joinToString(" "))
    }

    @Test
    fun failedCleanupPreventsRetryOrPublication() {
        assertThrows(IllegalStateException::class.java) { runBackup(1, 2, canDiscard = false) }
        assertEquals("sample write sample discard", mOperations.joinToString(" "))
    }

    @Test
    fun cleanupFailureDoesNotReplaceCancellation() {
        val error = assertThrows(CancellationException::class.java) {
            runBackup(1, canDiscard = false) { throw CancellationException("stop") }
        }
        assertEquals("stop", error.message)
        assertEquals(1, error.suppressed.size)
    }

    @Test
    fun cancellationDuringWriteStillDiscardsStagingFile() {
        assertThrows(CancellationException::class.java) { runBackup(1) { it.cancel() } }
        assertEquals("sample write discard", mOperations.joinToString(" "))
    }
}
