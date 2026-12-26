package com.xayah.core.rootservice.impl

import java.io.File

/** Changes are owned by one root service and shared by its active transfers. */
internal class UsbTetherTuning(
    private val root: File = File("/"),
    private val shell: (String) -> Boolean,
) {
    // Never lower an OEM's higher setting. Restore only a value we actually
    // changed and only if nobody else has changed it in the meantime.
    private class Setting(private val file: File, private val target: Int) {
        private var original: Int? = null

        fun read() = runCatching { file.readText().trim().toInt() }.getOrNull()

        fun raise(): Boolean {
            val value = read() ?: return false
            if (value >= target) return true
            if (runCatching { file.writeText(target.toString()) }.isFailure) return false
            original = value
            return true
        }

        fun restore(): Boolean {
            val value = original ?: return true
            val current = read() ?: return false
            if (current == target && runCatching { file.writeText(value.toString()) }.isFailure) return false
            original = null
            return true
        }
    }

    private val minFree = Setting(File(root, "proc/sys/vm/min_free_kbytes"), 65536)
    private val watermark = Setting(File(root, "proc/sys/vm/watermark_scale_factor"), 200)
    private val qmult = Setting(File(root, "config/usb_gadget/g1/functions/ncm.gs6/qmult"), 16)
    private val queues = mutableMapOf<String, Setting>()
    private val addedRaRules = mutableSetOf<String>()
    private var users = 0

    @Synchronized
    fun prepareNcm() = qmult.raise()

    @Synchronized
    fun restoreNcm() = qmult.restore()

    @Synchronized
    fun tuneInterface(iface: String) {
        if (!iface.matches(Regex("(?:ncm|rndis|usb)[a-zA-Z0-9._-]*"))) return
        queues.getOrPut(iface) { Setting(File(root, "sys/class/net/$iface/tx_queue_len"), 4000) }.raise()
        val base = "OUTPUT -o $iface -p icmpv6 --icmpv6-type 134"
        // Some Android kernels omit xt_comment. Fall back to the original
        // rule there, without taking ownership of a pre-existing rule.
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
    fun acquire(): Boolean {
        if (users == 0) {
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
        val freeOk = minFree.restore()
        val scaleOk = watermark.restore()
        return freeOk && scaleOk
    }

    @Synchronized
    fun status() = "users=$users min_free=${minFree.read()} watermark=${watermark.read()}"

    @Synchronized
    fun close() {
        users = 0
        release()
        restoreInterfaces()
        restoreNcm()
    }
}
