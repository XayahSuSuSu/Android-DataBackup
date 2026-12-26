package com.xayah.core.rootservice.impl

import java.io.File

/** Only aggregate kernel counters. Never read socket tables, addresses or user data. */
internal object UsbTetherDiagnostics {
    data class Snapshot(
        val text: String,
        val usbDropDelta: Long?,
        val order4plus: Long?,
    )

    private val usbName = Regex("(?:ncm|rndis|usb)[0-9]{1,3}")
    private val columns = Regex("\\s+")
    private val prevDrops = HashMap<String, Long>()
    private val prevErrors = HashMap<String, Long>()
    private var prevRetrans: Long? = null
    private var prevTimeouts: Long? = null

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

    private fun buddySummary(): Triple<Long, Long, String>? = runCatching {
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
        if (found) Triple(order3, higher, "order3=$order3 order4plus=$higher") else null
    }.getOrNull()

    private fun psiAvg10(path: String): String? = runCatching {
        File(path).useLines { lines ->
            val some = lines.firstOrNull { it.startsWith("some ") } ?: return@useLines null
            some.split(columns).firstOrNull { it.startsWith("avg10=") }?.removePrefix("avg10=")
        }
    }.getOrNull()

    private fun maxTempC(): Int? = runCatching {
        val dir = File("/sys/class/thermal")
        val zones = dir.listFiles()?.filter { it.name.startsWith("thermal_zone") } ?: return@runCatching null
        var maxC: Int? = null
        for (z in zones.take(40)) {
            val raw = runCatching { File(z, "temp").readText().trim().toInt() }.getOrNull() ?: continue
            val c = if (raw > 1000) raw / 1000 else raw
            if (c in 15..115 && (maxC == null || c > maxC)) maxC = c
        }
        maxC
    }.getOrNull()

    private fun fmtDelta(cur: Long?, prev: Long?): Pair<String, Long?> {
        if (cur == null) return "na" to null
        val d = if (prev != null && cur >= prev) cur - prev else null
        return (if (d != null) "$cur(+$d)" else "$cur") to d
    }

    // Lightweight absolute counters for the flow controller. Keep the previous
    // full snapshot intact so diagnostics and VM guard deltas remain meaningful.
    fun linkCounters(): String = buildString {
        val net = File("/sys/class/net")
        val names = runCatching { net.list()?.filter { usbName.matches(it) } }.getOrNull()
        names?.take(4)?.forEach { name ->
            val dropped = runCatching { File(net, "$name/statistics/tx_dropped").readText().trim().toLong() }.getOrNull()
            if (dropped != null) append("$name(tx_dropped=$dropped) ")
        }
        buddySummary()?.let { append("order4plus=${it.second}") }
    }

    @Synchronized
    fun snapshotEx(): Snapshot {
        var totalDropDelta: Long? = null
        val buddy = buddySummary()
        val text = buildString {
            val net = File("/sys/class/net")
            val names = runCatching { net.list()?.filter { usbName.matches(it) } }.getOrNull()
            if (names.isNullOrEmpty()) append("usbStats=na ")
            names?.take(4)?.forEach { name ->
                val stats = File(net, "$name/statistics")
                fun value(key: String) = runCatching { File(stats, key).readText().trim().toLong() }.getOrNull()
                val dropCur = value("tx_dropped")
                val errCur = value("tx_errors")
                val (dropStr, dropDelta) = fmtDelta(dropCur, prevDrops[name])
                val (errStr, _) = fmtDelta(errCur, prevErrors[name])
                if (dropCur != null) prevDrops[name] = dropCur
                if (errCur != null) prevErrors[name] = errCur
                if (dropDelta != null) totalDropDelta = (totalDropDelta ?: 0L) + dropDelta
                append("$name(tx_dropped=$dropStr tx_errors=$errStr) ")
            }
            val retrans = tcpCounter("/proc/net/snmp", "Tcp", "RetransSegs")
            val timeouts = tcpCounter("/proc/net/netstat", "TcpExt", "TCPTimeouts")
            val (retransStr, _) = fmtDelta(retrans, prevRetrans)
            val (timeoutsStr, _) = fmtDelta(timeouts, prevTimeouts)
            if (retrans != null) prevRetrans = retrans
            if (timeouts != null) prevTimeouts = timeouts
            append("tcpSystem(retrans=$retransStr timeouts=$timeoutsStr) ")
            append("MemAvailableKiB=${availableKiB() ?: "na"} ")
            append("buddy(${buddy?.third ?: "na"})")
            val memPsi = psiAvg10("/proc/pressure/memory")
            val ioPsi = psiAvg10("/proc/pressure/io")
            if (memPsi != null || ioPsi != null) {
                append(" psi(mem10=${memPsi ?: "na"} io10=${ioPsi ?: "na"})")
            }
            maxTempC()?.let { append(" tempC=$it") }
        }
        return Snapshot(text = text, usbDropDelta = totalDropDelta, order4plus = buddy?.second)
    }

    fun snapshot(): String = snapshotEx().text
}
