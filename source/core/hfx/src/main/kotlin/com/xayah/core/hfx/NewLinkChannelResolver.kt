package com.xayah.core.hfx

import top.weixiansen574.hybridfilexfer.core.bean.ServerNetInterface
import java.net.InetAddress

object NewLinkChannelResolver {
    const val DEFAULT_NCM_PARALLEL = 8
    const val DEFAULT_WIFI_PARALLEL = 4
    const val DEFAULT_ADB_FALLBACK_PARALLEL = 4
    private const val MAX_TOTAL_CHANNELS = 32
    private val USB_TETHER_PREFIXES = listOf("ncm", "rndis", "usb")
    // Keep in sync with verified_lans on the PC. Advertising every virtual
    // adapter can exhaust the 32 slots before a real Wi-Fi link is offered.
    private val DIRECT_PREFIXES = listOf("wlan", "wifi", "swlan", "ap_br_wlan", "ap0", "eth")

    data class UsbTetherStatus(
        val active: Boolean,
        val interfaces: List<NetInterfaceDiscoverer.DiscoveredInterface>,
    )

    fun isUsbTetherInterface(name: String): Boolean {
        val lower = name.lowercase()
        if (lower == NetInterfaceDiscoverer.USB_ADB_NAME.lowercase() || lower.startsWith("usb_adb_")) {
            return false
        }
        return USB_TETHER_PREFIXES.any { lower.startsWith(it) }
    }

    fun detectUsbTether(
        discovered: List<NetInterfaceDiscoverer.DiscoveredInterface> = NetInterfaceDiscoverer.discoverAll(),
    ): UsbTetherStatus {
        val matches = discovered.filter {
            it.name != NetInterfaceDiscoverer.USB_ADB_NAME && isUsbTetherInterface(it.name)
        }
        return UsbTetherStatus(active = matches.isNotEmpty(), interfaces = matches)
    }

    fun discoverWifiInterfaces(
        discovered: List<NetInterfaceDiscoverer.DiscoveredInterface> = NetInterfaceDiscoverer.discoverAll(),
    ): List<NetInterfaceDiscoverer.DiscoveredInterface> {
        return discovered.filter { iface ->
            DIRECT_PREFIXES.any { iface.name.startsWith(it, ignoreCase = true) }
        }
    }

    fun resolveChannels(
        ncmParallelChannels: Int = DEFAULT_NCM_PARALLEL,
        includeWifiAggregation: Boolean = true,
        enabledWifiInterfaces: List<String> = emptyList(),
        wifiParallelChannels: Int = DEFAULT_WIFI_PARALLEL,
        fallbackToAdb: Boolean = true,
        adbFallbackChannels: Int = DEFAULT_ADB_FALLBACK_PARALLEL,
        discovered: List<NetInterfaceDiscoverer.DiscoveredInterface> = NetInterfaceDiscoverer.discoverAll(),
    ): List<ServerNetInterface> {
        val resolved = mutableListOf<ServerNetInterface>()
        val ncmCount = ncmParallelChannels.coerceIn(1, 16)
        val wifiCount = wifiParallelChannels.coerceIn(1, 8)
        val adbCount = adbFallbackChannels.coerceIn(1, 8)
        val adbReserve = if (fallbackToAdb) adbCount else 0
        val nonAdbLimit = (MAX_TOTAL_CHANNELS - adbReserve).coerceAtLeast(0)

        fun expandDirect(item: NetInterfaceDiscoverer.DiscoveredInterface, count: Int) {
            val addr = InetAddress.getByName(item.ipAddress)
            for (idx in 1..count) {
                if (resolved.size >= nonAdbLimit) break
                val channelName = if (idx == 1) item.name else "${item.name}_$idx"
                resolved.add(ServerNetInterface(channelName, addr, null))
            }
        }

        // Advertise USB NCM/RNDIS first so PC receiver connects over USB tether
        // and skips redundant USB_ADB fallback channels via #HFX-SKIP1.
        for (item in detectUsbTether(discovered).interfaces) {
            expandDirect(item, ncmCount)
        }

        if (includeWifiAggregation) {
            val wifiCandidates = discoverWifiInterfaces(discovered)
            val selectedWifi = if (enabledWifiInterfaces.isNotEmpty()) {
                val allowed = enabledWifiInterfaces.toSet()
                wifiCandidates.filter { it.name in allowed }
            } else {
                wifiCandidates.filter { it.defaultEnabled }
            }
            for (item in selectedWifi) {
                expandDirect(item, wifiCount)
            }
        }

        if (fallbackToAdb) {
            val lo = InetAddress.getByName("127.0.0.1")
            for (idx in 1..adbCount) {
                if (resolved.size >= MAX_TOTAL_CHANNELS) break
                resolved.add(ServerNetInterface("${NetInterfaceDiscoverer.USB_ADB_NAME}_$idx", lo, null))
            }
        }

        return resolved
    }
}

