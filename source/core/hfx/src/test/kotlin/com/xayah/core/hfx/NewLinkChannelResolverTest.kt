package com.xayah.core.hfx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NewLinkChannelResolverTest {
    private val sampleDiscovered = listOf(
        NetInterfaceDiscoverer.DiscoveredInterface("USB_ADB", "127.0.0.1", true),
        NetInterfaceDiscoverer.DiscoveredInterface("wlan0", "192.168.137.229", true),
        NetInterfaceDiscoverer.DiscoveredInterface("ncm0", "192.168.42.129", true),
        NetInterfaceDiscoverer.DiscoveredInterface("rndis0", "192.168.43.10", true),
    )

    @Test
    fun virtualAdaptersDoNotCrowdOutTheWifiChannels() {
        val virtual = List(12) { NetInterfaceDiscoverer.DiscoveredInterface("veth$it", "10.2.0.1", true) }
        val channels = NewLinkChannelResolver.resolveChannels(
            discovered = virtual + sampleDiscovered,
            fallbackToAdb = false,
        )
        assertEquals(4, channels.count { it.name.startsWith("wlan0") })
        assertFalse(channels.any { it.name.startsWith("veth") })
    }

    @Test
    fun usbTetherAdvertisedBeforeWifiAndAdbFallback() {
        val status = NewLinkChannelResolver.detectUsbTether(sampleDiscovered)
        assertTrue(status.active)
        assertEquals(listOf("ncm0", "rndis0"), status.interfaces.map { it.name })

        val resolved = NewLinkChannelResolver.resolveChannels(
            ncmParallelChannels = 2,
            includeWifiAggregation = true,
            enabledWifiInterfaces = listOf("wlan0"),
            wifiParallelChannels = 2,
            fallbackToAdb = true,
            adbFallbackChannels = 2,
            discovered = sampleDiscovered,
        )
        assertEquals(
            listOf(
                "ncm0", "ncm0_2",
                "rndis0", "rndis0_2",
                "wlan0", "wlan0_2",
                "USB_ADB_1", "USB_ADB_2",
            ),
            resolved.map { it.name },
        )
    }

    @Test
    fun returnsEmptyWhenNoTetherNoWifiAndAdbFallbackDisabled() {
        val onlyAdb = listOf(
            NetInterfaceDiscoverer.DiscoveredInterface("USB_ADB", "127.0.0.1", true),
        )
        assertFalse(NewLinkChannelResolver.detectUsbTether(onlyAdb).active)
        val resolved = NewLinkChannelResolver.resolveChannels(
            ncmParallelChannels = 8,
            includeWifiAggregation = true,
            fallbackToAdb = false,
            discovered = onlyAdb,
        )
        assertTrue(resolved.isEmpty())
    }

    @Test
    fun capsTotalChannelsAt32WhileReservingAdbFallbackSlots() {
        val many = listOf(
            NetInterfaceDiscoverer.DiscoveredInterface("USB_ADB", "127.0.0.1", true),
            NetInterfaceDiscoverer.DiscoveredInterface("ncm0", "192.168.42.1", true),
            NetInterfaceDiscoverer.DiscoveredInterface("rndis0", "192.168.43.1", true),
            NetInterfaceDiscoverer.DiscoveredInterface("wlan0", "192.168.1.2", true),
        )
        val resolved = NewLinkChannelResolver.resolveChannels(
            ncmParallelChannels = 16,
            includeWifiAggregation = true,
            wifiParallelChannels = 8,
            fallbackToAdb = true,
            adbFallbackChannels = 4,
            discovered = many,
        )
        assertEquals(32, resolved.size)
        val tail = resolved.takeLast(4).map { it.name }
        assertEquals(listOf("USB_ADB_1", "USB_ADB_2", "USB_ADB_3", "USB_ADB_4"), tail)
    }
}

