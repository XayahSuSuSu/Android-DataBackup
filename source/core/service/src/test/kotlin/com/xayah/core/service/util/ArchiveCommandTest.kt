package com.xayah.core.service.util

import com.xayah.core.model.CompressionType
import com.xayah.core.model.util.getStreamCompressPara
import com.xayah.core.util.PathUtil
import com.xayah.core.util.command.Tar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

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
}
