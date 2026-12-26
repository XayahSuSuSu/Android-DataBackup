package com.xayah.core.rootservice.impl

import java.io.File

/** Only aggregate kernel counters. Never read socket tables, addresses or user data. */
internal object UsbTetherDiagnostics {
    private val usbName = Regex("(?:ncm|rndis|usb)[0-9]{1,3}")
    private val columns = Regex("\\s+")

    // Kernel versions add or remove columns. Match each value to its own header.
    private fun tcpCounter(path: String, section: String, key: String): Long? = runCatching {
        File(path).useLines { lines ->
            val rows = lines.filter { it.startsWith("$section:") }.take(2).iterator()
            if (!rows.hasNext()) return@useLines null
            val index = rows.next().split(columns).indexOf(key)
            if (index < 0 || !rows.hasNext()) return@useLines null
            rows.next().split(columns).getOrNull(index)?.toLongOrNull()
        }
    }.getOrNull()

    private fun availableKiB() = runCatching {
        File("/proc/meminfo").useLines { lines ->
            lines.firstOrNull { it.startsWith("MemAvailable:") }
                ?.split(columns)?.getOrNull(1)?.toLongOrNull()
        }
    }.getOrNull()

    // Keep order-3 blocks separate from larger free blocks that can be split.
    // These counts span all zones and do not guarantee a particular allocation.
    private fun buddySummary() = runCatching {
        var order3 = 0L
        var higher = 0L
        var found = false
        File("/proc/buddyinfo").forEachLine { line ->
            val row = line.trim().split(columns)
            if (row.size < 8 || row[0] != "Node" || row[2] != "zone") return@forEachLine
            order3 += row[7].toLong()
            for (i in 8 until row.size) higher += row[i].toLong()
            found = true
        }
        if (found) "order3=$order3 order4plus=$higher" else null
    }.getOrNull()

    fun snapshot(): String = buildString {
        val net = File("/sys/class/net")
        val names = runCatching { net.list()?.filter { usbName.matches(it) } }.getOrNull()
        if (names.isNullOrEmpty()) append("usbStats=na ")
        names?.take(4)?.forEach { name ->
            val stats = File(net, "$name/statistics")
            fun value(key: String) = runCatching { File(stats, key).readText().trim().toLong() }.getOrNull()
            append("$name(tx_dropped=${value("tx_dropped") ?: "na"} tx_errors=${value("tx_errors") ?: "na"}) ")
        }
        val retrans = tcpCounter("/proc/net/snmp", "Tcp", "RetransSegs")
        val timeouts = tcpCounter("/proc/net/netstat", "TcpExt", "TCPTimeouts")
        append("tcpSystem(retrans=${retrans ?: "na"} timeouts=${timeouts ?: "na"}) ")
        append("MemAvailableKiB=${availableKiB() ?: "na"} ")
        append("buddy(${buddySummary() ?: "na"})")
    }
}
