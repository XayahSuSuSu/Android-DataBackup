package com.xayah.core.rootservice.impl

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class UsbTetherTuningTest {
    @get:Rule val dir = TemporaryFolder()

    private fun setting(path: String, value: String) = File(dir.root, path).apply {
        parentFile.mkdirs()
        writeText(value)
    }

    @Test
    fun optionalGuardRestoresLatestOemBaselineAndHonorsCooldown() {
        var now = 0L
        val scale = setting("proc/sys/vm/watermark_scale_factor", "10")
        val tuning = UsbTetherTuning(dir.root, { now }) { false }
        assertTrue(tuning.acquire(aggressive = true))
        scale.writeText("45")
        now = 29_999
        tuning.maybeRefreshGuard(0, 300)
        assertEquals("45", scale.readText())
        now++
        tuning.maybeRefreshGuard(0, 0)
        tuning.maybeRefreshGuard(80, 300)
        assertEquals("45", scale.readText())
        tuning.maybeRefreshGuard(0, 300)
        assertEquals("200", scale.readText())
        assertTrue(tuning.release())
        assertEquals("45", scale.readText())
    }

    @Test
    fun sharedTransfersCompactOnceAndRestoreOnlyOnLastRelease() {
        val free = setting("proc/sys/vm/min_free_kbytes", "11584")
        val scale = setting("proc/sys/vm/watermark_scale_factor", "10")
        val compact = setting("proc/sys/vm/compact_memory", "0")
        val tuning = UsbTetherTuning(dir.root) { false }
        assertTrue(tuning.acquire())
        assertEquals("65536", free.readText())
        assertEquals("200", scale.readText())
        assertEquals("1", compact.readText())
        compact.writeText("0")
        assertTrue(tuning.acquire())
        assertTrue(tuning.release())
        assertEquals("0", compact.readText())
        assertEquals("65536", free.readText())
        assertTrue(tuning.release())
        assertEquals("11584", free.readText())
        assertEquals("10", scale.readText())
    }

    @Test
    fun preservesHigherValuesExternalChangesAndUnparseableSettings() {
        val free = setting("proc/sys/vm/min_free_kbytes", "131072")
        val scale = setting("proc/sys/vm/watermark_scale_factor", "10")
        val tuning = UsbTetherTuning(dir.root) { false }
        assertTrue(tuning.acquire())
        assertEquals("131072", free.readText())
        scale.writeText("250")
        tuning.close()
        assertEquals("250", scale.readText())
        free.writeText("invalid")
        scale.delete()
        assertFalse(tuning.acquire())
        assertEquals("invalid", free.readText())
        assertFalse(scale.exists())
    }

    @Test
    fun fallsBackWithoutXtCommentAndPreservesExistingRules() {
        val commands = mutableListOf<String>()
        val tuning = UsbTetherTuning(dir.root) { cmd ->
            commands.add(cmd)
            !cmd.contains("--comment") && (!cmd.startsWith("ip6tables -C") || cmd.contains("rndis0"))
        }
        tuning.tuneInterface("ncm0")
        tuning.tuneInterface("rndis0")
        tuning.restoreInterfaces()
        val deleted = commands.single { it.startsWith("ip6tables -D") }
        assertTrue(deleted.contains("ncm0"))
        assertFalse(deleted.contains("--comment"))
    }

    @Test
    fun serviceShutdownRestoresActiveLeasesAndOnlyRemovesItsOwnRule() {
        val free = setting("proc/sys/vm/min_free_kbytes", "12345")
        val queue = setting("sys/class/net/ncm0/tx_queue_len", "1000")
        val qmult = setting("config/usb_gadget/g1/functions/ncm.gs6/qmult", "5")
        val commands = mutableListOf<String>()
        val tuning = UsbTetherTuning(dir.root) { cmd ->
            commands.add(cmd)
            !cmd.startsWith("ip6tables -C") || cmd.contains("rndis0")
        }
        assertTrue(tuning.prepareNcm())
        tuning.tuneInterface("ncm0")
        tuning.tuneInterface("rndis0")
        tuning.tuneInterface("usb0; exit")
        assertTrue(tuning.acquire())
        assertEquals("4000", queue.readText())
        assertEquals("16", qmult.readText())
        tuning.close()
        assertEquals("1000", queue.readText())
        assertEquals("5", qmult.readText())
        assertEquals("12345", free.readText())
        assertTrue(commands.none { it.contains("exit") })
        val deleted = commands.single { it.startsWith("ip6tables -D") }
        assertTrue(deleted.contains("ncm0"))
        assertTrue(deleted.contains("DataBackup-HFX"))
    }
}
