package com.xayah.core.rootservice.impl

import java.io.File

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
            val after = read()
            lastAfter = after
            externalModified = (after != target)
            return after == target
        }

        fun checkExternal(): Int? {
            val current = read() ?: return null
            if (original != null && current != target) {
                externalModified = true
            }
            return current
        }

        fun restore(): Boolean {
            val value = original ?: return true
            val current = read() ?: return false
            if (current == target && runCatching { file.writeText(value.toString()) }.isFailure) return false
            original = null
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
        if (!aggressiveGuard || curWm == null || curWm >= 200 || reapplyCount >= 10) return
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
        return "users=$users min_free=$mf watermark=$wm extMod=$extMod aggr=$aggressiveGuard reapply=$reapplyCount qmult=${qmult.lastBefore}->${qmult.lastAfter} txq=[$qStr]"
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
