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
        requireNotNull(parentFile).mkdirs()
        writeText(value)
    }

    private fun pageTypes(blocks: Int) = """
        Node 0, zone Normal, type Unmovable  46077 39837 18028 $blocks 0 0
        Node 0, zone Normal, type Movable     2905 732 156 0 0 0
        Node 0, zone Normal, type Reclaimable 431 28 60 0 0 0
        Node 0, zone Normal, type CMA         4 5 6 64 234 126
        Node 0, zone Normal, type HighAtomic  1275 1354 1141 170 150 13
    """.trimIndent()

    private fun ncmFiles(): File {
        setting("proc/pagetypeinfo", pageTypes(0))
        setting("proc/meminfo", "MemTotal: 15363388 kB\nMemAvailable: 4185916 kB\n")
        setting("proc/sys/vm/compact_memory", "0")
        return setting("proc/sys/vm/watermark_scale_factor", "45")
    }

    @Test
    fun ordinary32kCountsSplitBlocksAndExcludesReservedPools() {
        val file = setting("proc/pagetypeinfo", pageTypes(0))
        assertEquals(0L, UsbTetherDiagnostics.normal32k(file))
        file.writeText(pageTypes(3).replace("18028 3 0 0", "18028 3 11 2"))
        assertEquals(33L, UsbTetherDiagnostics.normal32k(file))
        file.writeText("unrecognized kernel format")
        assertEquals(null, UsbTetherDiagnostics.normal32k(file))
    }

    @Test
    fun ncmPressureRecoveryDelaysCompactionAndRollsBackBothLevels() {
        var now = 0L
        val wm = ncmFiles()
        val compact = File(dir.root, "proc/sys/vm/compact_memory")
        val tuning = UsbTetherTuning(dir.root, { now }) { false }
        assertTrue(tuning.acquire())
        assertTrue(tuning.acquire())
        compact.writeText("0")
        tuning.observeNcm("ncm0", 5000)
        tuning.observeNcm("ncm0", 5010)
        assertEquals("200", wm.readText())
        assertEquals(0L, tuning.observeNcm("ncm0", 5200))
        assertEquals("450", wm.readText())
        assertTrue(tuning.release())
        now = 4_999
        tuning.observeNcm("ncm0", 5200)
        assertEquals("0", compact.readText())
        now++
        tuning.observeNcm("ncm0", 5200)
        assertEquals("1", compact.readText())
        compact.writeText("0")
        now = 42_000
        tuning.observeNcm("ncm0", 6200)
        assertEquals("200", wm.readText())
        assertEquals("0", compact.readText())
        now = 90_000
        tuning.observeNcm("ncm0", 7500)
        assertEquals("450", wm.readText())
        assertTrue(tuning.release())
        assertEquals("45", wm.readText())
        assertEquals("0", compact.readText())
    }

    @Test
    fun ncmRecoveryReclaimsAfterOemLowersWatermarkAndRestoresOemBaseline() {
        var now = 0L
        val wm = ncmFiles()
        val compact = File(dir.root, "proc/sys/vm/compact_memory")
        val tuning = UsbTetherTuning(dir.root, { now }) { false }
        assertTrue(tuning.acquire())
        assertEquals("200", wm.readText())
        compact.writeText("0")

        // Simulate HyperOS/MIUI overwriting our 200 guard down to 10 -> 45.
        wm.writeText("10")
        wm.writeText("45")
        assertTrue(tuning.status().contains("extMod=true"))

        tuning.observeNcm("ncm0", 12)
        assertEquals(0L, tuning.observeNcm("ncm0", 5000))
        assertEquals("450", wm.readText())
        val boostingStatus = tuning.status()
        assertTrue(boostingStatus.contains("extMod=false"))
        assertTrue(boostingStatus.contains("recoveries=1"))
        assertTrue(boostingStatus.contains("boosting=true"))

        now = 5_000
        tuning.observeNcm("ncm0", 5000)
        assertEquals("1", compact.readText())

        now = 42_000
        tuning.observeNcm("ncm0", 5500)
        assertEquals("200", wm.readText())

        // OEM lowers watermark again during the 90s pulse cooldown: re-apply 200 (not 450).
        wm.writeText("45")
        now = 60_000
        tuning.observeNcm("ncm0", 6000)
        assertEquals("200", wm.readText())
        val cooldownStatus = tuning.status()
        assertTrue(cooldownStatus.contains("reapply=1"))
        assertTrue(cooldownStatus.contains("recoveries=1"))

        assertTrue(tuning.release())
        assertEquals("45", wm.readText())

        // Never override an external setting raised above our 200 guard.
        assertTrue(tuning.acquire())
        wm.writeText("250")
        tuning.observeNcm("ncm0", 7000)
        now = 160_000
        tuning.observeNcm("ncm0", 8000)
        assertEquals("250", wm.readText())
        tuning.close()
        assertEquals("250", wm.readText())
    }

    @Test
    fun ncmRecoveryHonorsHeadroomPageSupplyResetAndExternalChanges() {
        var now = 0L
        val wm = ncmFiles()
        val tuning = UsbTetherTuning(dir.root, { now }) { false }
        assertTrue(tuning.acquire())
        tuning.observeNcm("ncm0", 900)
        tuning.observeNcm("ncm0", 5)
        tuning.observeNcm("rndis0", 5000)
        val mem = File(dir.root, "proc/meminfo")
        val normal = mem.readText()
        mem.writeText(normal.replace("4185916", "1000000"))
        tuning.observeNcm("ncm0", 400)
        assertEquals("200", wm.readText())
        now += 1000
        mem.writeText(normal)
        File(dir.root, "proc/pagetypeinfo").writeText(pageTypes(200))
        tuning.observeNcm("ncm0", 800)
        assertEquals("200", wm.readText())
        now += 1000
        File(dir.root, "proc/pagetypeinfo").writeText(pageTypes(0))
        tuning.observeNcm("ncm0", 900)
        assertEquals("450", wm.readText())
        wm.writeText("300")
        now += 6000
        tuning.observeNcm("ncm0", 1200)
        tuning.close()
        assertEquals("300", wm.readText())
    }

    @Test
    fun preexistingWatermarkIsNeverClaimedAndPulsesAreBounded() {
        var now = 0L
        val wm = ncmFiles()
        val tuning = UsbTetherTuning(dir.root, { now }) { false }
        setting("proc/sys/vm/min_free_kbytes", "11584")
        wm.writeText("200")
        assertTrue(tuning.acquire())
        tuning.observeNcm("ncm0", 0)
        tuning.observeNcm("ncm0", 999)
        assertEquals("200", wm.readText())
        tuning.release()
        wm.writeText("45")
        assertTrue(tuning.acquire())
        tuning.observeNcm("ncm0", 0)
        repeat(11) { round ->
            now += 90_000
            tuning.observeNcm("ncm0", (round + 1) * 999L)
            assertEquals(if (round < 10) "450" else "200", wm.readText())
        }
        tuning.close()
        assertEquals("45", wm.readText())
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
