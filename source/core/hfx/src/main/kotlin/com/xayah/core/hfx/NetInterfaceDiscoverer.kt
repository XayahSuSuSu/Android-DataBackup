package com.xayah.core.hfx

import top.weixiansen574.hybridfilexfer.core.bean.ServerNetInterface
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

object NetInterfaceDiscoverer {
    const val USB_ADB_NAME = "USB_ADB"
    internal const val DIRECT_PARALLEL_CHANNELS = 4
    private const val MAX_TOTAL_CHANNELS = 32
    private val IGNORED_PREFIXES = listOf("rmnet", "ccmni", "pdp", "wwan", "dummy", "lo")

    data class DiscoveredInterface(
        val name: String,
        val ipAddress: String,
        val defaultEnabled: Boolean,
    )

    fun discoverAll(): List<DiscoveredInterface> {
        val result = mutableListOf<DiscoveredInterface>()
        result.add(DiscoveredInterface(USB_ADB_NAME, "127.0.0.1", true))

        val enumIfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return result
        val seenNames = mutableSetOf(USB_ADB_NAME)

        while (enumIfaces.hasMoreElements()) {
            val ni = enumIfaces.nextElement() ?: continue
            val isUp = runCatching { ni.isUp }.getOrDefault(false)
            if (!isUp) continue
            // The receiver matches the name printed by "ip addr", not a
            // localized display label supplied by the platform.
            val name = ni.name ?: continue
            val lower = name.lowercase()
            if (IGNORED_PREFIXES.any { lower.startsWith(it) }) continue
            if (seenNames.contains(name)) continue

            val addrs = ni.inetAddresses ?: continue
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (!addr.isLoopbackAddress && addr is Inet4Address) {
                    val hostAddr = addr.hostAddress ?: continue
                    seenNames.add(name)
                    result.add(
                        DiscoveredInterface(
                            name = name,
                            ipAddress = hostAddr,
                            defaultEnabled = !lower.startsWith("tun"),
                        )
                    )
                    break
                }
            }
        }
        return result
    }

    fun resolveEnabled(
        enabledNames: List<String>,
        usbParallelChannels: Int = 2,
        directParallelChannels: Int = DIRECT_PARALLEL_CHANNELS,
    ): List<ServerNetInterface> {
        val discovered = discoverAll().associateBy { it.name }
        val resolved = mutableListOf<ServerNetInterface>()
        val addedDirect = mutableSetOf<String>()
        val usbCount = usbParallelChannels.coerceIn(1, 24)
        val directCount = directParallelChannels.coerceIn(1, 8)
        var remainingAdb = if (USB_ADB_NAME in enabledNames) usbCount else 0

        fun addDirect(item: DiscoveredInterface, count: Int) {
            if (!addedDirect.add(item.name)) return
            val addr = InetAddress.getByName(item.ipAddress)
            for (idx in 1..count) {
                if (resolved.size + remainingAdb >= MAX_TOTAL_CHANNELS) break
                val channelName = if (idx == 1) item.name else "${item.name}_$idx"
                resolved.add(ServerNetInterface(channelName, addr, null))
            }
        }

        for (name in enabledNames.distinct()) {
            if (name == USB_ADB_NAME) {
                val lo = InetAddress.getByName("127.0.0.1")
                if (usbCount == 1) {
                    if (resolved.size < MAX_TOTAL_CHANNELS) {
                        resolved.add(ServerNetInterface(USB_ADB_NAME, lo, null))
                    }
                } else {
                    for (idx in 1..usbCount) {
                        if (resolved.size >= MAX_TOTAL_CHANNELS) break
                        resolved.add(ServerNetInterface("${USB_ADB_NAME}_$idx", lo, null))
                    }
                }
                remainingAdb = 0
                continue
            }
            val item = discovered[name] ?: continue
            addDirect(item, directCount)
        }
        if (resolved.isEmpty()) {
            val lo = InetAddress.getByName("127.0.0.1")
            for (idx in 1..usbCount) {
                val n = if (usbCount == 1) USB_ADB_NAME else "${USB_ADB_NAME}_$idx"
                resolved.add(ServerNetInterface(n, lo, null))
            }
        }
        return resolved
    }
}
