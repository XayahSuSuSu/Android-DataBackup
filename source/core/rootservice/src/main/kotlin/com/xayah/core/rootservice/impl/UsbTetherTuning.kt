package com.xayah.core.rootservice.impl

import java.io.File
import java.util.Timer
import kotlin.concurrent.schedule

/** Changes are owned by one root service and shared by its active transfers. */
internal class UsbTetherTuning(
    private val root: File = File("/"),
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val shell: (String) -> Boolean,
) {
    // Never lower an OEM's higher setting. Restore only a value we actually
    // changed and only if nobody else has changed it in the meantime.
    private class Setting(private val file: File, private val target: Int) {
        private var original: Int? = null
        private var owned = target
        var lastBefore: Int? = null
            private set
        var lastAfter: Int? = null
            private set
        var externalModified: Boolean = false
            private set

        fun read() = runCatching { file.readText().trim().toInt() }.getOrNull()

        fun raise(): Boolean {
            val value = read() ?: return false
            lastBefore = value
            if (value >= target) {
                lastAfter = value
                externalModified = false
                return true
            }
            if (runCatching { file.writeText(target.toString()) }.isFailure) {
                lastAfter = read()
                return false
            }
            // On a bounded re-apply, restore the last OEM value we replaced.
            // A third party may have selected a new baseline since acquisition.
            original = value
            owned = target
            val after = read()
            lastAfter = after
            externalModified = (after != target)
            return after == target
        }

        fun checkExternal(): Int? {
            val current = read() ?: return null
            if (original != null && current != owned) {
                externalModified = true
            }
            return current
        }

        // Never take ownership of a pre-existing system setting, or undo an
        // external adjustment. Keep the pre-transfer baseline across the pulse.
        fun moveOwned(from: Int, to: Int): Boolean {
            if (original == null || owned != from || checkExternal() != from || externalModified) return false
            if (runCatching { file.writeText(to.toString()) }.isFailure) return false
            // A successful write must always have a scheduled rollback, even
            // if the next procfs read fails transiently.
            owned = to
            return true
        }

        fun isOwned(): Boolean = original != null

        // Start a bounded recovery pulse from our own guard value or after an
        // OEM daemon lowered it below target. Never claim a pre-existing system
        // baseline (original == null) or override a higher external setting.
        fun pulseTo(peak: Int): Boolean {
            if (original == null) return false
            val current = read() ?: return false
            if (current > target) {
                externalModified = true
                return false
            }
            if (current != owned) {
                original = current
            }
            if (runCatching { file.writeText(peak.toString()) }.isFailure) return false
            owned = peak
            externalModified = false
            return true
        }

        fun restore(): Boolean {
            val value = original ?: return true
            val current = read() ?: return false
            if (current == owned && runCatching { file.writeText(value.toString()) }.isFailure) return false
            original = null
            owned = target
            externalModified = false
            return true
        }
    }

    private fun resolveNcmQmultFile(): File {
        for (rel in listOf("config/usb_gadget/g1/functions", "sys/kernel/config/usb_gadget/g1/functions")) {
            val funcsDir = File(root, rel)
            val found = runCatching {
                funcsDir.listFiles()?.firstOrNull { it.isDirectory && it.name.startsWith("ncm") }
                    ?.let { File(it, "qmult") }
                    ?.takeIf { it.exists() }
            }.getOrNull()
            if (found != null) return found
        }
        return File(root, "config/usb_gadget/g1/functions/ncm.gs6/qmult")
    }

    private val minFree = Setting(File(root, "proc/sys/vm/min_free_kbytes"), 65536)
    private val watermark = Setting(File(root, "proc/sys/vm/watermark_scale_factor"), 200)
    private var qmult = Setting(resolveNcmQmultFile(), 16)
    private val queues = mutableMapOf<String, Setting>()
    private val addedRaRules = mutableSetOf<String>()
    private var users = 0
    private var aggressiveGuard = false
    private var lastReapplyMs = 0L
    private var reapplyCount = 0
    private val ncmDrops = mutableMapOf<String, Long>()
    private var recoveryTimer: Timer? = null
    private var lastRecoveryMs: Long? = null
    private var lastProbeMs: Long? = null
    private var normal32k: Long? = null
    private var recoveryCount = 0
    private var compactions = 0
    private var compactPending = false

    // Driven by the shared root poll, never by an individual sender. A daemon
    // timer restores the baseline even when all data sockets stop responding.
    @Synchronized
    fun observeNcm(iface: String, dropped: Long): Long? {
        if (users == 0 || !iface.startsWith("ncm") || dropped < 0) return null
        val now = elapsedMs()
        advanceRecovery(now)
        val previous = ncmDrops.put(iface, dropped) ?: return null
        if (dropped - previous < 32 || lastProbeMs?.let { now - it < 800 } == true) return null
        lastProbeMs = now
        val blocks = UsbTetherDiagnostics.normal32k(File(root, "proc/pagetypeinfo"))
        normal32k = blocks
        if (blocks == null || blocks >= 128 || recoveryTimer != null) return blocks
        val canPulse = recoveryCount < 10 &&
            lastRecoveryMs?.let { now - it < 90_000 } != true &&
            UsbTetherDiagnostics.enoughHeadroom(File(root, "proc/meminfo"))
        if (canPulse) {
            val timer = Timer("HFX_NcmRecovery", true)
            if (!watermark.pulseTo(450)) {
                timer.cancel()
                return blocks
            }
            recoveryTimer = timer
            lastRecoveryMs = now
            compactPending = true
            recoveryCount++
            timer.schedule(5_000L) { onRecoveryTimer(timer, 5_000L) }
            timer.schedule(42_000L) { onRecoveryTimer(timer, 42_000L) }
            return blocks
        }
        if (watermark.isOwned()) {
            val curWm = watermark.checkExternal()
            if (curWm != null && curWm < 200 && reapplyCount < 10 && now - lastReapplyMs >= 15_000L) {
                if (watermark.raise()) {
                    reapplyCount++
                    lastReapplyMs = now
                }
            }
        }
        return blocks
    }

    @Synchronized
    private fun onRecoveryTimer(timer: Timer, due: Long) {
        if (recoveryTimer !== timer) return
        val start = lastRecoveryMs ?: return
        advanceRecovery(maxOf(elapsedMs(), start + due))
    }

    private fun advanceRecovery(now: Long) {
        val timer = recoveryTimer ?: return
        val age = now - (lastRecoveryMs ?: return)
        val current = watermark.checkExternal()
        if (age >= 42_000 || (current != null && current != 450)) {
            if (current == null || (current == 450 && !watermark.moveOwned(450, 200))) {
                // A transient I/O failure must not disarm rollback while the
                // transfer remains live. Final release also retries restoration.
                timer.schedule(2_000L) { onRecoveryTimer(timer, 42_000L) }
                return
            }
            timer.cancel()
            recoveryTimer = null
            compactPending = false
        } else if (compactPending && age >= 5_000 && current == 450) {
            // Give kswapd time to reclaim first. Compacting a fragmented zone
            // immediately, without first making space, failed on the device.
            compactPending = false
            if (runCatching { File(root, "proc/sys/vm/compact_memory").writeText("1") }.isSuccess) compactions++
        }
    }

    @Synchronized
    fun prepareNcm(): Boolean {
        qmult = Setting(resolveNcmQmultFile(), 16)
        return qmult.raise()
    }

    @Synchronized
    fun restoreNcm() = qmult.restore()

    @Synchronized
    fun tuneInterface(iface: String) {
        if (!iface.matches(Regex("(?:ncm|rndis|usb)[a-zA-Z0-9._-]*"))) return
        queues.getOrPut(iface) { Setting(File(root, "sys/class/net/$iface/tx_queue_len"), 4000) }.raise()
        val base = "OUTPUT -o $iface -p icmpv6 --icmpv6-type 134"
        for (rule in listOf("$base -m comment --comment DataBackup-HFX -j DROP", "$base -j DROP")) {
            if (shell("ip6tables -C $rule")) return
            if (shell("ip6tables -I $rule")) {
                addedRaRules.add(rule)
                return
            }
        }
    }

    @Synchronized
    fun restoreInterfaces() {
        queues.values.removeAll { it.restore() }
        addedRaRules.removeAll { shell("ip6tables -D $it") }
    }

    @Synchronized
    fun acquire(aggressive: Boolean = false): Boolean {
        if (aggressive) aggressiveGuard = true
        if (users == 0) {
            reapplyCount = 0
            recoveryCount = 0
            compactions = 0
            lastRecoveryMs = null
            lastProbeMs = null
            normal32k = null
            ncmDrops.clear()
            lastReapplyMs = elapsedMs()
            val freeOk = minFree.raise()
            val scaleOk = watermark.raise()
            if (!freeOk && !scaleOk) return false
            runCatching { File(root, "proc/sys/vm/compact_memory").writeText("1") }
        }
        users++
        return true
    }

    @Synchronized
    fun release(): Boolean {
        if (users > 0) users--
        if (users > 0) return true
        recoveryTimer?.cancel()
        recoveryTimer = null
        compactPending = false
        aggressiveGuard = false
        val freeOk = minFree.restore()
        val scaleOk = watermark.restore()
        return freeOk && scaleOk
    }

    /**
     * Bounded, low-frequency watermark re-apply ONLY when explicitly enabled
     * (aggressiveGuard=true) and kernel shows real order-4+ pressure + drops.
     */
    @Synchronized
    fun maybeRefreshGuard(order4plus: Long?, usbDropDelta: Long?) {
        if (users <= 0) return
        val curWm = watermark.checkExternal()
        minFree.checkExternal()
        if (recoveryTimer != null || !aggressiveGuard || curWm == null || curWm >= 200 || reapplyCount >= 10) return
        val now = elapsedMs()
        if (now - lastReapplyMs < 30_000L) return
        val memoryPressure = (order4plus != null && order4plus < 32L)
        val dropPressure = (usbDropDelta != null && usbDropDelta > 0L)
        if (memoryPressure && dropPressure) {
            if (watermark.raise()) {
                reapplyCount++
                lastReapplyMs = now
            }
        }
    }

    @Synchronized
    fun status(): String {
        val wm = watermark.checkExternal()
        val mf = minFree.checkExternal()
        val qStr = queues.entries.joinToString(",") { (k, s) -> "$k=${s.read()}" }.ifEmpty { "na" }
        val extMod = watermark.externalModified || minFree.externalModified
        return "users=$users min_free=$mf watermark=$wm extMod=$extMod aggr=$aggressiveGuard reapply=$reapplyCount " +
            "lastNormal32k=${normal32k ?: "na"} recoveries=$recoveryCount boosting=${recoveryTimer != null} compactions=$compactions " +
            "qmult=${qmult.lastBefore}->${qmult.lastAfter} txq=[$qStr]"
    }

    @Synchronized
    fun close() {
        users = 0
        aggressiveGuard = false
        release()
        restoreInterfaces()
        restoreNcm()
    }
}
