package com.xayah.core.model.database

import androidx.room.Entity
import androidx.room.PrimaryKey
import com.xayah.core.model.CloudType
import com.xayah.core.model.SFTPAuthMode
import com.xayah.core.model.SmbAuthMode
import com.xayah.core.model.SmbVersion

data class FTPExtra(
    val port: Int,
)

data class SMBExtra(
    val share: String,
    val port: Int,
    val domain: String,
    val version: List<SmbVersion>,
    val mode: SmbAuthMode = SmbAuthMode.PASSWORD,
)

data class SFTPExtra(
    val port: Int,
    val privateKey: String,
    val mode: SFTPAuthMode = SFTPAuthMode.PASSWORD,
)

data class WebDAVExtra(
    val insecure: Boolean,
)

data class HybridXferExtra(
    val port: Int = 5740,
    val enabledInterfaces: List<String> = listOf("USB_ADB", "wlan0"),
    val maxBufferMb: Int = 1024,
    val chunkSizeMb: Int = 64,
    val localBufferCount: Int = 64,
    val remoteBufferCount: Int = 128,
    val connectTimeoutSec: Int = 30,
    val continuousStream: Boolean = true,
    val usbParallelChannels: Int = 2,
    val socketBufferMb: Int = 4,
    val inlineCrc32: Boolean = true,
    val autoAdbParallel: Boolean? = null,
    val packingMode: NewLinkPackingMode? = null,
    val nativeTarPrefetchThreads: Int = 3,
    val parallelArchives: Int = 2,
) {
    fun isPureAdb(): Boolean = enabledInterfaces.isNotEmpty() && enabledInterfaces.all { it == "USB_ADB" }

    fun adbAccelerationAvailable(): Boolean = isPureAdb() && continuousStream && inlineCrc32

    // Older profiles have no auto flag. Preserve any non-default channel count.
    fun adbAutoPreference(): Boolean = autoAdbParallel ?: (usbParallelChannels == 2)

    fun useAutoAdbParallel(): Boolean = adbAccelerationAvailable() && adbAutoPreference()

    fun effectivePackingMode(): NewLinkPackingMode = packingMode ?: NewLinkPackingMode.B

    fun archiveConcurrency(): Int = when {
        !adbAccelerationAvailable() || !effectivePackingMode().parallel -> 1
        else -> parallelArchives.coerceIn(1, 4)
    }
}

enum class NewLinkPackingMode(val prefetch: Boolean, val parallel: Boolean) {
    A(true, false),
    B(false, true),
    AB(true, true),
}

data class HybridXferNewLinkExtra(
    val port: Int = 5740,
    val ncmParallelChannels: Int = 8,
    val includeWifiAggregation: Boolean = true,
    val enabledWifiInterfaces: List<String> = emptyList(),
    val wifiParallelChannels: Int = 4,
    val fallbackToAdb: Boolean = true,
    val adbFallbackChannels: Int = 4,
    val maxBufferMb: Int = 1024,
    val chunkSizeMb: Int = 64,
    val localBufferCount: Int = 128,
    val remoteBufferCount: Int = 256,
    val connectTimeoutSec: Int = 30,
    val continuousStream: Boolean = true,
    val socketBufferMb: Int = 4,
    val inlineCrc32: Boolean = true,
    val disableAutoUsbTether: Boolean = false,
    val preferRndisOverNcm: Boolean = false,
    val disableFastZstd: Boolean = false,
    /** "TAR_DIRECT" | "FAST_ZSTD" | "FOLLOW_GLOBAL" | "" (legacy fallback) */
    val archiveMode: String = "",
    val enableNativeFastTar: Boolean = false,
    val nativeTarPrefetchThreads: Int = 3,
    val aggressiveVmGuard: Boolean = false,
    val parallelArchives: Int = 2,
    // Older profiles only have enableNativeFastTar. Keep their explicit A/B choice.
    val packingMode: NewLinkPackingMode? = null,
) {
    fun effectivePackingMode(): NewLinkPackingMode =
        packingMode ?: if (enableNativeFastTar) NewLinkPackingMode.A else NewLinkPackingMode.B

    fun archiveConcurrency(): Int = when {
        !effectivePackingMode().parallel || !continuousStream || !inlineCrc32 -> 1
        else -> parallelArchives.coerceIn(1, 4)
    }

    fun effectiveArchiveMode(): String = when (archiveMode) {
        ARCHIVE_MODE_TAR_DIRECT, ARCHIVE_MODE_FAST_ZSTD, ARCHIVE_MODE_FOLLOW_GLOBAL -> archiveMode
        else -> if (!disableFastZstd) ARCHIVE_MODE_FAST_ZSTD else ARCHIVE_MODE_FOLLOW_GLOBAL
    }

    companion object {
        const val ARCHIVE_MODE_TAR_DIRECT = "TAR_DIRECT"
        const val ARCHIVE_MODE_FAST_ZSTD = "FAST_ZSTD"
        const val ARCHIVE_MODE_FOLLOW_GLOBAL = "FOLLOW_GLOBAL"
    }
}

@Entity
data class CloudEntity(
    @PrimaryKey var name: String,
    val type: CloudType,
    val host: String,
    val user: String,
    val pass: String,
    val remote: String,
    val extra: String,
    val activated: Boolean,
)
