package com.xayah.core.service.util

import com.xayah.core.model.CompressionType
import com.xayah.core.model.util.getStreamCompressPara
import com.xayah.core.util.PathUtil
import com.xayah.core.util.command.Tar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ArchiveCommandTest {
    @Test
    fun preservesRepeatedPathComponentsAndShellMetacharacters() {
        assertEquals("/pictures/pictures", PathUtil.getParentPath("/pictures/pictures/pictures"))
        assertEquals("/", PathUtil.getParentPath("/pictures"))
        val cmd = Tar.buildCompressStreamCmd(
            emptyList(), "", "/相册/it's", "-${'$'}HOME `test`", "", 0L,
        )
        assertTrue(cmd.pack.contains("-C '/相册/it'\\''s' -- '-${'$'}HOME `test`'"))
        assertFalse(cmd.pack.contains("--blocking-factor"))
        assertEquals("", cmd.compressor)
    }

    @Test
    fun largeArchivesUseLargerRecordsWithoutChangingTheSelectedFormat() {
        val compressor = CompressionType.ZSTD.getStreamCompressPara(1)
        val cmd = Tar.buildCompressInCurStreamCmd("/app/apks", "./*.apk", compressor, 64L * 1024 * 1024)
        assertTrue(cmd.pack.contains("--blocking-factor=512"))
        assertTrue(cmd.pack.endsWith(" -cpf - ./*.apk"))
        assertFalse(cmd.pack.contains("zstd"))
        assertEquals("zstd -T0 -q -1", cmd.compressor)
        assertTrue(CompressionType.ZSTD.getStreamCompressPara(20).contains("--ultra"))
        assertTrue(CompressionType.LZ4.getStreamCompressPara(1).contains("--format=lz4"))
        assertEquals("", CompressionType.TAR.getStreamCompressPara(1))
    }

    @Test
    fun parsesTarTotalBytesWrittenFromStderrLogs() {
        assertEquals(null, Tar.parseTotalBytesWritten(emptyList()))
        assertEquals(null, Tar.parseTotalBytesWritten(listOf("tar: file changed as we read it")))
        assertEquals(null, Tar.parseTotalBytesWritten(listOf("tar: /Total bytes written: 999 changed")))
        assertEquals(null, Tar.parseTotalBytesWritten(listOf("Total bytes written: 999xyz")))
        assertEquals(4294967296L, Tar.parseTotalBytesWritten(listOf("Total bytes written: 1\nTotal bytes written: 4294967296\r\n")))
        assertEquals(
            20715520L,
            Tar.parseTotalBytesWritten(
                listOf("tar: file changed\nTotal bytes written: 20715520 (20MiB, 172MiB/s)")
            ),
        )
    }

    @Test
    fun cachedSizesSkipTraversalWithoutPretendingToBeMeasured() {
        assertEquals(StreamSourceSize(4096L, 0L), streamSourceSize(4096L) { error("Unexpected traversal") })
        assertEquals(StreamSourceSize(8192L, 8192L), streamSourceSize(null) { 8192L })
        assertEquals(StreamSourceSize(8192L, 8192L), streamSourceSize(0L) { 8192L })
    }

    @Test
    fun resolvesFastZstdOnlyWhenNewLinkFastModeEnabled() {
        assertEquals("zstd -T0 -q -1", resolveEffectiveCompressor("zstd -T0 -q -1", false))
        assertEquals("zstd -T0 -q --fast=8", resolveEffectiveCompressor("zstd -T0 -q -1", true))
        assertEquals("zstd -T0 -q -3", resolveEffectiveCompressor("zstd -T0 -q -3", false))
        assertEquals("zstd -T0 -q --fast=8", resolveEffectiveCompressor("zstd -T0 -q -3", true))
        assertEquals("zstd -T0 -q --format=lz4 -1", resolveEffectiveCompressor("zstd -T0 -q --format=lz4 -1", true))
        assertEquals("", resolveEffectiveCompressor("", true))
    }

    @Test
    fun concurrentPackersShareCoresWithoutChangingFormat() {
        assertEquals("zstd -T4 -q --fast=8", resolveEffectiveCompressor("zstd -T0 -q -3", true, 2, 8))
        assertEquals("zstd -T2 -q -3", resolveEffectiveCompressor("zstd -T0 -q -3", false, 4, 8))
        assertEquals("zstd -T1 -q --format=lz4 -1", resolveEffectiveCompressor("zstd -T0 -q --format=lz4 -1", false, 4, 2))
        assertEquals("", resolveEffectiveCompressor("", false, 4, 8))
    }

    @Test
    fun failedResumeNeverAppendsToAnUninitializedSession() {
        var resumes = 0
        var appends = 0
        appendChunkWithRetry(8192, 1024, resume = {
            if (++resumes == 1) throw IOException("receiver restarting")
            9216L
        }) {
            if (++appends == 1) throw IOException("lost acknowledgement")
        }
        assertEquals(2, resumes)
        assertEquals(2, appends)
    }

    @Test
    fun rejectsMissingOrUnexpectedRemoteChunksAndBoundsRetries() {
        for (size in listOf(8191L, 9217L)) {
            var appends = 0
            assertThrows(IOException::class.java) {
                appendChunkWithRetry(8192, 1024, resume = { size }) {
                    appends++
                    throw IOException("interrupted")
                }
            }
            assertEquals(1, appends)
        }
        var appends = 0
        assertThrows(IOException::class.java) {
            appendChunkWithRetry(8192, 1024, resume = { 8704L }) {
                appends++
                throw IOException("interrupted")
            }
        }
        assertEquals(5, appends)
    }
}
